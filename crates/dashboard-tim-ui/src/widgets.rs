//! Pixel-faithful custom widgets (`UsageGauge`, `DailyBarChart`, `RowBar`) rendered directly
//! via `tiny-skia` into single-entry cached RGBA pixmaps + native vector quads.
//! Completely immune to `iced_tiny_skia` Canvas `clip_bounds` bugs and 0-height stroke culling.

use std::cell::RefCell;
use std::collections::hash_map::DefaultHasher;
use std::hash::{Hash, Hasher};

use dashboard_tim_core::models::ChartPoint;
use iced::advanced::image as adv_image;
use iced::advanced::layout::{self, Layout};
use iced::advanced::renderer::{self, Quad};
use iced::advanced::text as adv_text;
use iced::advanced::widget::{Tree, tree};
use iced::advanced::{Clipboard, Shell, Widget};
use iced::{
    Background, Border, Color, Element, Event, Length, Pixels, Point, Rectangle, Shadow, Size,
    mouse,
};

use crate::theme_ext::Palette;

// ============================================================================
// Shared tiny-skia helpers (un-premultiply premultiplied RGBA -> straight RGBA)
// ============================================================================

fn pixmap_to_handle(pixmap: tiny_skia::Pixmap) -> adv_image::Handle {
    let w = pixmap.width();
    let h = pixmap.height();
    let mut rgba = pixmap.take();
    for px in rgba.as_chunks_mut::<4>().0 {
        let a = px[3];
        if a > 0 && a < 255 {
            let inv = 255.0 / (a as f32);
            px[0] = ((px[0] as f32 * inv).min(255.0) + 0.5) as u8;
            px[1] = ((px[1] as f32 * inv).min(255.0) + 0.5) as u8;
            px[2] = ((px[2] as f32 * inv).min(255.0) + 0.5) as u8;
        }
    }
    adv_image::Handle::from_rgba(w, h, rgba)
}

#[inline]
fn skia_paint(color: Color) -> tiny_skia::Paint<'static> {
    let mut p = tiny_skia::Paint::default();
    p.set_color(
        tiny_skia::Color::from_rgba(color.r, color.g, color.b, color.a)
            .unwrap_or(tiny_skia::Color::TRANSPARENT),
    );
    p.anti_alias = true;
    p
}

fn build_arc_path(
    cx: f32,
    cy: f32,
    radius: f32,
    start_rad: f32,
    end_rad: f32,
) -> Option<tiny_skia::Path> {
    let sweep = end_rad - start_rad;
    if sweep.abs() < 1e-4 {
        return None;
    }
    // Smooth polyline approximation with 1.5° step — rock-solid, zero bezier artifacts.
    let steps = ((sweep.abs().to_degrees() / 1.5).ceil() as usize).max(8);
    let mut pb = tiny_skia::PathBuilder::new();
    for i in 0..=steps {
        let a = start_rad + sweep * (i as f32 / steps as f32);
        let x = cx + a.cos() * radius;
        let y = cy + a.sin() * radius;
        if i == 0 {
            pb.move_to(x, y);
        } else {
            pb.line_to(x, y);
        }
    }
    pb.finish()
}

fn build_top_rounded_bar(x: f32, y: f32, w: f32, h: f32, r: f32) -> Option<tiny_skia::Path> {
    let r = r.min(w * 0.5).min(h * 0.5).max(0.0);
    let bottom = y + h;
    let mut pb = tiny_skia::PathBuilder::new();
    pb.move_to(x, bottom);
    pb.line_to(x, y + r);
    if r > 0.0 {
        pb.quad_to(x, y, x + r, y);
    }
    pb.line_to(x + w - r, y);
    if r > 0.0 {
        pb.quad_to(x + w, y, x + w, y + r);
    }
    pb.line_to(x + w, bottom);
    pb.close();
    pb.finish()
}

fn build_rounded_rect(x: f32, y: f32, w: f32, h: f32, r: f32) -> Option<tiny_skia::Path> {
    let r = r.min(w * 0.5).min(h * 0.5).max(0.0);
    let mut pb = tiny_skia::PathBuilder::new();
    pb.move_to(x + r, y);
    pb.line_to(x + w - r, y);
    pb.quad_to(x + w, y, x + w, y + r);
    pb.line_to(x + w, y + h - r);
    pb.quad_to(x + w, y + h, x + w - r, y + h);
    pb.line_to(x + r, y + h);
    pb.quad_to(x, y + h, x, y + h - r);
    pb.line_to(x, y + r);
    pb.quad_to(x, y, x + r, y);
    pb.close();
    pb.finish()
}

// ============================================================================
// UsageGaugeWidget (260° open speedometer arc matching `UsageGauge.qml`)
// ============================================================================

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct GaugeKey {
    w: u32,
    h: u32,
    percent_tenths: u32,
    over_limit: bool,
}

thread_local! {
    static GAUGE_CACHE: RefCell<Option<(GaugeKey, adv_image::Handle)>> = const { RefCell::new(None) };
}

fn rasterize_gauge(w: u32, h: u32, percent: f32, over_limit: bool) -> adv_image::Handle {
    let Some(mut pixmap) = tiny_skia::Pixmap::new(w.max(2), h.max(2)) else {
        return adv_image::Handle::from_rgba(1, 1, vec![0, 0, 0, 0]);
    };

    let wf = w as f32;
    let hf = h as f32;
    let min_dim = wf.min(hf);
    if min_dim < 20.0 {
        return pixmap_to_handle(pixmap);
    }

    let cx = wf * 0.5;
    let cy = hf * 0.5 + 8.0;
    let stroke_w = (min_dim * 0.068).clamp(11.0, 14.0);
    let radius = (min_dim * 0.45 - stroke_w * 0.5).max(20.0);

    let start_angle = 140.0_f32.to_radians();
    let sweep_angle = 260.0_f32.to_radians();
    let end_angle = start_angle + sweep_angle;

    if let Some(full_arc) = build_arc_path(cx, cy, radius, start_angle, end_angle) {
        let shadow_stroke = tiny_skia::Stroke {
            width: stroke_w + 3.0,
            line_cap: tiny_skia::LineCap::Round,
            ..Default::default()
        };
        pixmap.stroke_path(
            &full_arc,
            &skia_paint(Color::from_rgba(0.0, 0.0, 0.0, 0.58)),
            &shadow_stroke,
            tiny_skia::Transform::identity(),
            None,
        );

        let track_stroke = tiny_skia::Stroke {
            width: stroke_w,
            line_cap: tiny_skia::LineCap::Round,
            ..Default::default()
        };
        pixmap.stroke_path(
            &full_arc,
            &skia_paint(Palette::GAUGE_TRACK),
            &track_stroke,
            tiny_skia::Transform::identity(),
            None,
        );
    }

    // 25%, 50%, 75% tick marks
    let tick_stroke = tiny_skia::Stroke {
        width: 1.5,
        ..Default::default()
    };
    let tick_paint = skia_paint(Color::from_rgba(1.0, 1.0, 1.0, 0.12));
    for t in 1..=3 {
        let a = start_angle + sweep_angle * (t as f32 * 0.25);
        let r_in = radius - stroke_w * 0.5 - 6.0;
        let r_out = radius - stroke_w * 0.5 - 11.0;
        let mut pb = tiny_skia::PathBuilder::new();
        pb.move_to(cx + a.cos() * r_in, cy + a.sin() * r_in);
        pb.line_to(cx + a.cos() * r_out, cy + a.sin() * r_out);
        if let Some(tick) = pb.finish() {
            pixmap.stroke_path(
                &tick,
                &tick_paint,
                &tick_stroke,
                tiny_skia::Transform::identity(),
                None,
            );
        }
    }

    // Active consumed arc + soft outer glow
    let clamped = percent.clamp(0.0, 100.0);
    if clamped > 0.2 {
        let active_end = start_angle + sweep_angle * (clamped / 100.0);
        if let Some(active_arc) = build_arc_path(cx, cy, radius, start_angle, active_end) {
            let arc_color = if over_limit {
                Palette::DANGER
            } else if clamped >= 85.0 {
                Palette::GAUGE_WARN
            } else {
                Palette::ACCENT
            };
            let glow_color = if over_limit {
                Color::from_rgba(1.0, 77.0 / 255.0, 61.0 / 255.0, 0.18)
            } else {
                Color::from_rgba(1.0, 102.0 / 255.0, 0.0, 0.18)
            };

            let glow_stroke = tiny_skia::Stroke {
                width: stroke_w + 6.0,
                line_cap: tiny_skia::LineCap::Round,
                ..Default::default()
            };
            pixmap.stroke_path(
                &active_arc,
                &skia_paint(glow_color),
                &glow_stroke,
                tiny_skia::Transform::identity(),
                None,
            );

            let main_stroke = tiny_skia::Stroke {
                width: stroke_w,
                line_cap: tiny_skia::LineCap::Round,
                ..Default::default()
            };
            pixmap.stroke_path(
                &active_arc,
                &skia_paint(arc_color),
                &main_stroke,
                tiny_skia::Transform::identity(),
                None,
            );
        }
    }

    pixmap_to_handle(pixmap)
}

pub struct UsageGaugeWidget {
    percent: f32,
    over_limit: bool,
}

impl<Message> Widget<Message, iced::Theme, iced::Renderer> for UsageGaugeWidget {
    fn size(&self) -> Size<Length> {
        Size::new(Length::Fill, Length::Fill)
    }

    fn layout(
        &self,
        _tree: &mut Tree,
        _renderer: &iced::Renderer,
        limits: &layout::Limits,
    ) -> layout::Node {
        layout::Node::new(limits.max())
    }

    fn draw(
        &self,
        _tree: &Tree,
        renderer: &mut iced::Renderer,
        _theme: &iced::Theme,
        _style: &renderer::Style,
        layout: Layout<'_>,
        _cursor: mouse::Cursor,
        _viewport: &Rectangle,
    ) {
        use iced::advanced::image::Renderer as ImageRenderer;

        let bounds = layout.bounds();
        let w = bounds.width.round().max(2.0) as u32;
        let h = bounds.height.round().max(2.0) as u32;
        let key = GaugeKey {
            w,
            h,
            percent_tenths: (self.percent.clamp(0.0, 100.0) * 10.0).round() as u32,
            over_limit: self.over_limit,
        };

        let handle = GAUGE_CACHE.with(|cell| {
            let mut slot = cell.borrow_mut();
            if let Some((cached_key, cached_handle)) = slot.as_ref()
                && *cached_key == key
            {
                return cached_handle.clone();
            }
            let built = rasterize_gauge(w, h, self.percent, self.over_limit);
            *slot = Some((key, built.clone()));
            built
        });

        renderer.draw_image(
            adv_image::Image {
                handle,
                filter_method: adv_image::FilterMethod::Linear,
                rotation: iced::Radians(0.0),
                opacity: 1.0,
                snap: false,
            },
            bounds,
        );
    }
}

impl<'a, Message: 'a> From<UsageGaugeWidget> for Element<'a, Message> {
    fn from(w: UsageGaugeWidget) -> Self {
        Self::new(w)
    }
}

pub fn usage_gauge_canvas<'a, Message: 'a>(percent: f32, over_limit: bool) -> Element<'a, Message> {
    UsageGaugeWidget {
        percent,
        over_limit,
    }
    .into()
}

// ============================================================================
// DailyBarChartWidget (direct tiny-skia bars + dashed budget + hover tooltip)
// ============================================================================

const PAD_LEFT: f32 = 44.0;
const PAD_RIGHT: f32 = 14.0;
const PAD_TOP: f32 = 18.0;
const PAD_BOTTOM: f32 = 28.0;

#[derive(Default)]
struct BarChartState {
    hovered_index: Option<usize>,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
struct ChartKey {
    w: u32,
    h: u32,
    points_hash: u64,
    budget_cents: u32,
    selected_hash: u64,
    hovered_index: Option<usize>,
}

thread_local! {
    static CHART_CACHE: RefCell<Option<(ChartKey, adv_image::Handle)>> = const { RefCell::new(None) };
}

fn compute_max_scale(points: &[ChartPoint], daily_budget_gb: f64) -> f64 {
    let mut max_val = if daily_budget_gb > 0.0 {
        daily_budget_gb * 1.15
    } else {
        10.0
    };
    for pt in points {
        if pt.gb > max_val {
            max_val = pt.gb;
        }
    }
    if max_val <= 10.0 {
        (max_val / 2.0).ceil() * 2.0
    } else if max_val <= 40.0 {
        (max_val / 5.0).ceil() * 5.0
    } else {
        (max_val / 10.0).ceil() * 10.0
    }
}

fn hash_str(s: &str) -> u64 {
    let mut h = DefaultHasher::new();
    s.hash(&mut h);
    h.finish()
}

fn hash_points(points: &[ChartPoint]) -> u64 {
    let mut h = DefaultHasher::new();
    points.len().hash(&mut h);
    for pt in points {
        pt.iso_date.hash(&mut h);
        ((pt.gb * 1000.0).round() as i64).hash(&mut h);
        pt.is_today.hash(&mut h);
        pt.is_peak.hash(&mut h);
    }
    h.finish()
}

fn rasterize_bar_chart(
    w: u32,
    h: u32,
    points: &[ChartPoint],
    daily_budget_gb: f64,
    selected_iso: &str,
    hovered_index: Option<usize>,
) -> adv_image::Handle {
    let Some(mut pixmap) = tiny_skia::Pixmap::new(w.max(2), h.max(2)) else {
        return adv_image::Handle::from_rgba(1, 1, vec![0, 0, 0, 0]);
    };

    let wf = w as f32;
    let hf = h as f32;
    let plot_w = (wf - PAD_LEFT - PAD_RIGHT).max(20.0);
    let plot_h = (hf - PAD_TOP - PAD_BOTTOM).max(20.0);
    let max_y = compute_max_scale(points, daily_budget_gb);

    // 4 horizontal gridlines
    let ticks = 4usize;
    for t in 0..=ticks {
        let frac = t as f32 / ticks as f32;
        let y = PAD_TOP + plot_h * (1.0 - frac);
        let line_color = if t == 0 {
            Color::from_rgba(1.0, 1.0, 1.0, 0.10)
        } else {
            Color::from_rgba(1.0, 1.0, 1.0, 0.045)
        };
        if let Some(rect) = tiny_skia::Rect::from_xywh(PAD_LEFT, y - 0.5, plot_w, 1.0) {
            pixmap.fill_rect(
                rect,
                &skia_paint(line_color),
                tiny_skia::Transform::identity(),
                None,
            );
        }
    }

    if points.is_empty() {
        return pixmap_to_handle(pixmap);
    }

    // Dashed horizontal budget line (4px dash, 4px gap)
    if daily_budget_gb > 0.0 && daily_budget_gb <= max_y {
        let budget_y = PAD_TOP + plot_h * (1.0 - (daily_budget_gb / max_y) as f32);
        let dash_paint = skia_paint(Color::from_rgba(1.0, 102.0 / 255.0, 0.0, 0.42));
        let mut x = PAD_LEFT;
        while x < PAD_LEFT + plot_w {
            let seg_w = (PAD_LEFT + plot_w - x).min(4.0);
            if let Some(rect) = tiny_skia::Rect::from_xywh(x, budget_y - 0.6, seg_w, 1.2) {
                pixmap.fill_rect(rect, &dash_paint, tiny_skia::Transform::identity(), None);
            }
            x += 8.0;
        }
    }

    let n = points.len();
    let step = plot_w / (n as f32);
    let bar_w = (step * 0.66).clamp(4.0, 26.0);

    for (i, pt) in points.iter().enumerate() {
        let center_x = PAD_LEFT + step * (i as f32 + 0.5);
        let x = center_x - bar_w * 0.5;
        let ratio = ((pt.gb / max_y) as f32).clamp(0.0, 1.0);
        let bar_h = if pt.gb > 0.0 {
            (ratio * plot_h).max(3.0)
        } else {
            2.0
        };
        let y = PAD_TOP + plot_h - bar_h;

        let is_hovered = hovered_index == Some(i);
        let is_selected = pt.iso_date == selected_iso;
        let over_budget = daily_budget_gb > 0.0 && pt.gb > daily_budget_gb;

        if is_hovered || is_selected {
            let col = if is_selected {
                Color::from_rgba(1.0, 102.0 / 255.0, 0.0, 0.11)
            } else {
                Color::from_rgba(1.0, 1.0, 1.0, 0.035)
            };
            if let Some(rect) = tiny_skia::Rect::from_xywh(
                PAD_LEFT + step * (i as f32) + 1.0,
                PAD_TOP,
                (step - 2.0).max(2.0),
                plot_h,
            ) {
                pixmap.fill_rect(
                    rect,
                    &skia_paint(col),
                    tiny_skia::Transform::identity(),
                    None,
                );
            }
        }

        let bar_color = if pt.gb > 0.0 {
            if is_selected || is_hovered {
                Palette::BAR_HOVER
            } else if over_budget {
                Palette::DANGER
            } else if pt.is_today {
                Palette::BAR_TODAY
            } else {
                Palette::BAR_NORMAL
            }
        } else {
            Palette::BAR_EMPTY
        };

        let r = 5.0_f32.min(bar_w * 0.5).min(bar_h * 0.5);
        if let Some(path) = build_top_rounded_bar(x, y, bar_w, bar_h, r) {
            pixmap.fill_path(
                &path,
                &skia_paint(bar_color),
                tiny_skia::FillRule::Winding,
                tiny_skia::Transform::identity(),
                None,
            );
        }
    }

    // Floating tooltip box background & orange border when hovered
    if let Some(idx) = hovered_index
        && let Some(pt) = points.get(idx)
    {
        let (tip_x, tip_y, tip_w, tip_h) = tooltip_rect(wf, step, idx, pt);
        if let Some(card) = build_rounded_rect(tip_x, tip_y, tip_w, tip_h, Palette::RADIUS_SM) {
            pixmap.fill_path(
                &card,
                &skia_paint(Palette::SURFACE),
                tiny_skia::FillRule::Winding,
                tiny_skia::Transform::identity(),
                None,
            );
            let border_stroke = tiny_skia::Stroke {
                width: 1.0,
                ..Default::default()
            };
            pixmap.stroke_path(
                &card,
                &skia_paint(Palette::ACCENT_BORDER),
                &border_stroke,
                tiny_skia::Transform::identity(),
                None,
            );
        }
    }

    pixmap_to_handle(pixmap)
}

fn tooltip_rect(w: f32, step: f32, idx: usize, pt: &ChartPoint) -> (f32, f32, f32, f32) {
    let gb_str = format!("{:.2}", pt.gb).replace('.', ",");
    let blk_word = if pt.blocks == 1 { "blocco" } else { "blocchi" };
    let line2_len = gb_str.len() + 6 + pt.blocks.to_string().len() + 1 + blk_word.len();
    let max_chars = pt.full_label.chars().count().max(line2_len);
    let tip_w = (max_chars as f32 * 7.2 + 24.0).max(136.0);
    let tip_h = 44.0_f32;
    let anchor_x = PAD_LEFT + step * (idx as f32 + 0.5) - tip_w * 0.5;
    let tip_x = anchor_x.clamp(PAD_LEFT, (w - tip_w - 8.0).max(PAD_LEFT));
    (tip_x, 2.0, tip_w, tip_h)
}

pub struct DailyBarChartWidget<'a, Message> {
    points: &'a [ChartPoint],
    daily_budget_gb: f64,
    selected_iso: &'a str,
    font_scale: f32,
    on_day_clicked: fn(String) -> Message,
}

impl<'a, Message> DailyBarChartWidget<'a, Message> {
    fn index_at_x(&self, width: f32, mouse_x: f32) -> Option<usize> {
        if self.points.is_empty() {
            return None;
        }
        let plot_w = width - PAD_LEFT - PAD_RIGHT;
        if plot_w <= 0.0 || mouse_x < PAD_LEFT || mouse_x > PAD_LEFT + plot_w {
            return None;
        }
        let raw = (((mouse_x - PAD_LEFT) / plot_w) * (self.points.len() as f32)).floor() as isize;
        Some(raw.clamp(0, (self.points.len() - 1) as isize) as usize)
    }
}

impl<'a, Message> Widget<Message, iced::Theme, iced::Renderer>
    for DailyBarChartWidget<'a, Message>
{
    fn tag(&self) -> tree::Tag {
        tree::Tag::of::<BarChartState>()
    }

    fn state(&self) -> tree::State {
        tree::State::new(BarChartState::default())
    }

    fn size(&self) -> Size<Length> {
        Size::new(Length::Fill, Length::Fill)
    }

    fn layout(
        &self,
        _tree: &mut Tree,
        _renderer: &iced::Renderer,
        limits: &layout::Limits,
    ) -> layout::Node {
        layout::Node::new(limits.max())
    }

    fn on_event(
        &mut self,
        tree: &mut Tree,
        event: Event,
        layout: Layout<'_>,
        cursor: mouse::Cursor,
        _renderer: &iced::Renderer,
        _clipboard: &mut dyn Clipboard,
        shell: &mut Shell<'_, Message>,
        _viewport: &Rectangle,
    ) -> iced::event::Status {
        let state = tree.state.downcast_mut::<BarChartState>();
        let bounds = layout.bounds();

        match event {
            Event::Mouse(mouse::Event::CursorMoved { .. }) => {
                let next = cursor
                    .position_in(bounds)
                    .and_then(|pos| self.index_at_x(bounds.width, pos.x));
                state.hovered_index = next;
                iced::event::Status::Ignored
            }
            Event::Mouse(mouse::Event::CursorLeft) => {
                state.hovered_index = None;
                iced::event::Status::Ignored
            }
            Event::Mouse(mouse::Event::ButtonPressed(mouse::Button::Left)) => {
                if let Some(pos) = cursor.position_in(bounds)
                    && let Some(idx) = self.index_at_x(bounds.width, pos.x)
                    && let Some(pt) = self.points.get(idx)
                {
                    shell.publish((self.on_day_clicked)(pt.iso_date.clone()));
                    return iced::event::Status::Captured;
                }
                iced::event::Status::Ignored
            }
            _ => iced::event::Status::Ignored,
        }
    }

    fn mouse_interaction(
        &self,
        tree: &Tree,
        layout: Layout<'_>,
        cursor: mouse::Cursor,
        _viewport: &Rectangle,
        _renderer: &iced::Renderer,
    ) -> mouse::Interaction {
        let state = tree.state.downcast_ref::<BarChartState>();
        if cursor.is_over(layout.bounds()) && state.hovered_index.is_some() {
            mouse::Interaction::Pointer
        } else {
            mouse::Interaction::default()
        }
    }

    fn draw(
        &self,
        tree: &Tree,
        renderer: &mut iced::Renderer,
        _theme: &iced::Theme,
        _style: &renderer::Style,
        layout: Layout<'_>,
        _cursor: mouse::Cursor,
        _viewport: &Rectangle,
    ) {
        use iced::advanced::image::Renderer as ImageRenderer;
        use iced::advanced::text::Renderer as TextRenderer;

        let state = tree.state.downcast_ref::<BarChartState>();
        let bounds = layout.bounds();
        let w = bounds.width.round().max(2.0) as u32;
        let h = bounds.height.round().max(2.0) as u32;

        let key = ChartKey {
            w,
            h,
            points_hash: hash_points(self.points),
            budget_cents: (self.daily_budget_gb * 100.0).round() as u32,
            selected_hash: hash_str(self.selected_iso),
            hovered_index: state.hovered_index,
        };

        let handle = CHART_CACHE.with(|cell| {
            let mut slot = cell.borrow_mut();
            if let Some((cached_key, cached_handle)) = slot.as_ref()
                && *cached_key == key
            {
                return cached_handle.clone();
            }
            let built = rasterize_bar_chart(
                w,
                h,
                self.points,
                self.daily_budget_gb,
                self.selected_iso,
                state.hovered_index,
            );
            *slot = Some((key, built.clone()));
            built
        });

        renderer.draw_image(
            adv_image::Image {
                handle,
                filter_method: adv_image::FilterMethod::Nearest,
                rotation: iced::Radians(0.0),
                opacity: 1.0,
                snap: true,
            },
            bounds,
        );

        // Draw crisp Noto Sans labels for Y-axis, X-axis, and hover tooltip
        let plot_w = (bounds.width - PAD_LEFT - PAD_RIGHT).max(20.0);
        let plot_h = (bounds.height - PAD_TOP - PAD_BOTTOM).max(20.0);
        let max_y = compute_max_scale(self.points, self.daily_budget_gb);
        let axis_size = Pixels((10.0 * self.font_scale).round());
        let axis_color = Color::from_rgb(108.0 / 255.0, 108.0 / 255.0, 108.0 / 255.0);

        let ticks = 4usize;
        for t in 0..=ticks {
            let frac = t as f32 / ticks as f32;
            let y = bounds.y + PAD_TOP + plot_h * (1.0 - frac);
            let val = max_y * (frac as f64);
            renderer.fill_text(
                adv_text::Text {
                    content: format!("{} GB", val.round() as i64),
                    bounds: Size::new(PAD_LEFT - 6.0, 16.0),
                    size: axis_size,
                    line_height: adv_text::LineHeight::default(),
                    font: Palette::FONT_MEDIUM,
                    horizontal_alignment: iced::alignment::Horizontal::Right,
                    vertical_alignment: iced::alignment::Vertical::Center,
                    shaping: adv_text::Shaping::Basic,
                    wrapping: adv_text::Wrapping::None,
                },
                Point::new(bounds.x + PAD_LEFT - 8.0, y),
                axis_color,
                bounds,
            );
        }

        if self.points.is_empty() {
            return;
        }

        let n = self.points.len();
        let step = plot_w / (n as f32);
        let label_stride = if n > 24 {
            n.div_ceil(10)
        } else if n > 14 {
            2
        } else {
            1
        };

        for (i, pt) in self.points.iter().enumerate() {
            let is_hovered = state.hovered_index == Some(i);
            let is_selected = pt.iso_date == self.selected_iso;
            if i % label_stride == 0 || i == n - 1 || is_hovered || is_selected {
                let center_x = bounds.x + PAD_LEFT + step * (i as f32 + 0.5);
                let col = if is_hovered || is_selected || pt.is_today {
                    Palette::TEXT_PRIMARY
                } else {
                    axis_color
                };
                renderer.fill_text(
                    adv_text::Text {
                        content: pt.day_num.clone(),
                        bounds: Size::new(28.0, 16.0),
                        size: axis_size,
                        line_height: adv_text::LineHeight::default(),
                        font: Palette::FONT_MEDIUM,
                        horizontal_alignment: iced::alignment::Horizontal::Center,
                        vertical_alignment: iced::alignment::Vertical::Top,
                        shaping: adv_text::Shaping::Basic,
                        wrapping: adv_text::Wrapping::None,
                    },
                    Point::new(center_x, bounds.y + PAD_TOP + plot_h + 8.0),
                    col,
                    bounds,
                );
            }
        }

        // Tooltip text
        if let Some(idx) = state.hovered_index
            && let Some(pt) = self.points.get(idx)
        {
            let (tip_x, tip_y, tip_w, _tip_h) = tooltip_rect(bounds.width, step, idx, pt);
            let gb_str = format!("{:.2}", pt.gb).replace('.', ",");
            let blk_word = if pt.blocks == 1 { "blocco" } else { "blocchi" };
            let line2 = format!("{gb_str} GB · {} {blk_word}", pt.blocks);

            renderer.fill_text(
                adv_text::Text {
                    content: pt.full_label.clone(),
                    bounds: Size::new(tip_w - 16.0, 16.0),
                    size: Pixels((10.0 * self.font_scale).round()),
                    line_height: adv_text::LineHeight::default(),
                    font: Palette::FONT_REGULAR,
                    horizontal_alignment: iced::alignment::Horizontal::Left,
                    vertical_alignment: iced::alignment::Vertical::Top,
                    shaping: adv_text::Shaping::Basic,
                    wrapping: adv_text::Wrapping::None,
                },
                Point::new(bounds.x + tip_x + 11.0, bounds.y + tip_y + 8.0),
                Palette::TEXT_SECONDARY,
                bounds,
            );
            renderer.fill_text(
                adv_text::Text {
                    content: line2,
                    bounds: Size::new(tip_w - 16.0, 18.0),
                    size: Pixels((12.0 * self.font_scale).round()),
                    line_height: adv_text::LineHeight::default(),
                    font: Palette::FONT_BOLD,
                    horizontal_alignment: iced::alignment::Horizontal::Left,
                    vertical_alignment: iced::alignment::Vertical::Top,
                    shaping: adv_text::Shaping::Basic,
                    wrapping: adv_text::Wrapping::None,
                },
                Point::new(bounds.x + tip_x + 11.0, bounds.y + tip_y + 22.0),
                Palette::ACCENT,
                bounds,
            );
        }
    }
}

impl<'a, Message: 'a> From<DailyBarChartWidget<'a, Message>> for Element<'a, Message> {
    fn from(w: DailyBarChartWidget<'a, Message>) -> Self {
        Self::new(w)
    }
}

pub fn daily_bar_chart<'a, Message: 'a>(
    points: &'a [ChartPoint],
    daily_budget_gb: f64,
    selected_iso: &'a str,
    font_scale: f32,
    on_day_clicked: fn(String) -> Message,
) -> Element<'a, Message> {
    DailyBarChartWidget {
        points,
        daily_budget_gb,
        selected_iso,
        font_scale,
        on_day_clicked,
    }
    .into()
}

// ============================================================================
// RowBarWidget (crisp zero-allocation vector quads for daily list progress bar)
// ============================================================================

pub struct RowBarWidget {
    ratio: f32,
    over_budget: bool,
}

impl<Message> Widget<Message, iced::Theme, iced::Renderer> for RowBarWidget {
    fn size(&self) -> Size<Length> {
        Size::new(Length::Fill, Length::Fixed(10.0))
    }

    fn layout(
        &self,
        _tree: &mut Tree,
        _renderer: &iced::Renderer,
        limits: &layout::Limits,
    ) -> layout::Node {
        layout::Node::new(Size::new(limits.max().width, 10.0))
    }

    fn draw(
        &self,
        _tree: &Tree,
        renderer: &mut iced::Renderer,
        _theme: &iced::Theme,
        _style: &renderer::Style,
        layout: Layout<'_>,
        _cursor: mouse::Cursor,
        _viewport: &Rectangle,
    ) {
        use iced::advanced::Renderer as _;

        let bounds = layout.bounds();
        let radius = 5.0_f32;

        renderer.fill_quad(
            Quad {
                bounds,
                border: Border {
                    color: Color::TRANSPARENT,
                    width: 0.0,
                    radius: radius.into(),
                },
                shadow: Shadow::default(),
            },
            Background::Color(Color::from_rgba(0.0, 0.0, 0.0, 0.45)),
        );

        if self.ratio > 0.0 {
            let fill_w = (bounds.width * self.ratio.clamp(0.0, 1.0))
                .max(6.0)
                .min(bounds.width);
            let fill_bounds = Rectangle {
                width: fill_w,
                ..bounds
            };
            let color = if self.over_budget {
                Palette::DANGER
            } else {
                Palette::ACCENT
            };
            renderer.fill_quad(
                Quad {
                    bounds: fill_bounds,
                    border: Border {
                        color: Color::TRANSPARENT,
                        width: 0.0,
                        radius: radius.into(),
                    },
                    shadow: Shadow::default(),
                },
                Background::Color(color),
            );
        }
    }
}

impl<'a, Message: 'a> From<RowBarWidget> for Element<'a, Message> {
    fn from(w: RowBarWidget) -> Self {
        Self::new(w)
    }
}

pub fn row_usage_bar<'a, Message: 'a>(ratio: f32, over_budget: bool) -> Element<'a, Message> {
    RowBarWidget { ratio, over_budget }.into()
}
