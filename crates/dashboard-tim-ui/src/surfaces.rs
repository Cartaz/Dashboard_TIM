//! Pixel-faithful Dark Neumorphism surfaces matching `RaisedSurface.qml` and
//! `InsetSurface.qml` + `shaders/neumorphic_inset.frag` with 0.5x LRU raster caching.

use std::cell::RefCell;
use std::collections::HashMap;

use iced::advanced::image as adv_image;
use iced::advanced::layout::{self, Layout};
use iced::advanced::renderer::{self, Quad};
use iced::advanced::widget::{Operation, Tree};
use iced::advanced::{Clipboard, Shell, Widget};
use iced::widget::{button, container, text};
use iced::{
    Alignment, Background, Border, Color, Element, Event, Length, Padding, Rectangle, Shadow, Size,
    Vector, mouse,
};

use crate::theme_ext::Palette;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub enum SurfaceKind {
    RaisedStrong,
    RaisedSoft,
    Inset,
}

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
struct CacheKey {
    w: u32,
    h: u32,
    radius_tenths: u16,
    depth_tenths: u16,
    kind: SurfaceKind,
    selected: bool,
    active: bool,
}

struct SurfaceCache {
    map: HashMap<CacheKey, (u64, adv_image::Handle)>,
    tick: u64,
    max_entries: usize,
}

impl SurfaceCache {
    fn new(max_entries: usize) -> Self {
        Self {
            map: HashMap::new(),
            tick: 0,
            max_entries,
        }
    }

    fn get_or_build(
        &mut self,
        key: CacheKey,
        builder: impl FnOnce() -> adv_image::Handle,
    ) -> adv_image::Handle {
        self.tick = self.tick.wrapping_add(1);
        if let Some((used, handle)) = self.map.get_mut(&key) {
            *used = self.tick;
            return handle.clone();
        }
        if self.map.len() >= self.max_entries
            && let Some(oldest) = self
                .map
                .iter()
                .min_by_key(|(_, (t, _))| *t)
                .map(|(k, _)| *k)
        {
            self.map.remove(&oldest);
        }
        let handle = builder();
        self.map.insert(key, (self.tick, handle.clone()));
        handle
    }
}

thread_local! {
    static SURFACE_CACHE: RefCell<SurfaceCache> = RefCell::new(SurfaceCache::new(64));
}

#[inline]
fn sd_round_rect(px: f32, py: f32, bx: f32, by: f32, r: f32) -> f32 {
    let qx = px.abs() - bx + r;
    let qy = py.abs() - by + r;
    qx.max(0.0).hypot(qy.max(0.0)) + qx.max(qy).min(0.0) - r
}

#[inline]
fn erf_approx(x: f32) -> f32 {
    let sign = if x < 0.0 { -1.0 } else { 1.0 };
    let ax = x.abs();
    let t = 1.0 / (1.0 + 0.327_591_1 * ax);
    let poly = (((((1.061_405_4 * t - 1.453_152_1) * t) + 1.421_413_8) * t - 0.284_496_72) * t
        + 0.254_829_6)
        * t;
    sign * (1.0 - poly * (-ax * ax).exp())
}

#[inline]
fn shadow_coverage(sd: f32, blur: f32) -> f32 {
    let sigma = (blur * 0.5).max(0.5);
    let x = -sd / (sigma * std::f32::consts::SQRT_2);
    0.5 * (1.0 + erf_approx(x))
}

#[inline]
fn smoothstep(edge0: f32, edge1: f32, x: f32) -> f32 {
    let t = ((x - edge0) / (edge1 - edge0)).clamp(0.0, 1.0);
    t * t * (3.0 - 2.0 * t)
}

fn raised_pad(kind: SurfaceKind) -> u32 {
    match kind {
        SurfaceKind::RaisedStrong => 22,
        SurfaceKind::RaisedSoft => 14,
        SurfaceKind::Inset => 0,
    }
}

/// Rasterizes dual Gaussian outer shadows (+ optional orange accent glow) at 0.5x scale,
/// faithfully reproducing `RaisedSurface.qml`.
fn rasterize_raised_shadow(
    w: u32,
    h: u32,
    radius: f32,
    kind: SurfaceKind,
    selected: bool,
) -> adv_image::Handle {
    let (dark_off, dark_blur, dark_alpha, light_off, light_blur, light_alpha, pad) = match kind {
        SurfaceKind::RaisedStrong => (
            (8.0_f32, 8.0_f32),
            18.0_f32,
            0.64_f32,
            (-6.0_f32, -6.0_f32),
            14.0_f32,
            0.11_f32,
            22u32,
        ),
        SurfaceKind::RaisedSoft => ((4.0, 4.0), 10.0, 0.52, (-4.0, -4.0), 9.0, 0.09, 14u32),
        SurfaceKind::Inset => unreachable!(),
    };

    let full_w = w.saturating_add(pad * 2).max(2);
    let full_h = h.saturating_add(pad * 2).max(2);
    let img_w = full_w.div_ceil(2).max(1);
    let img_h = full_h.div_ceil(2).max(1);
    let mut rgba = vec![0u8; (img_w as usize) * (img_h as usize) * 4];

    let bx = w as f32 * 0.5;
    let by = h as f32 * 0.5;
    let r = radius.min(bx).min(by);
    let cx = pad as f32 + bx;
    let cy = pad as f32 + by;

    let inner_skip_x = (bx - r - 3.0).max(0.0);
    let inner_skip_y = (by - r - 3.0).max(0.0);

    // Theme.raisedLight rgb = 0.294 (75/255)
    let light_rgb = 0.294_f32;

    for y in 0..img_h {
        let py = (y as f32 * 2.0 + 1.0) - cy;
        let row_offset = (y as usize) * (img_w as usize) * 4;
        let skip_row = py.abs() < inner_skip_y;
        for x in 0..img_w {
            let px = (x as f32 * 2.0 + 1.0) - cx;
            if skip_row && px.abs() < inner_skip_x {
                continue;
            }
            let plate_sd = sd_round_rect(px, py, bx, by, r);
            if plate_sd < -2.5 {
                continue;
            }

            let dark_sd = sd_round_rect(px - dark_off.0, py - dark_off.1, bx, by, r);
            let light_sd = sd_round_rect(px - light_off.0, py - light_off.1, bx, by, r);

            let a_dark = (dark_alpha * shadow_coverage(dark_sd, dark_blur)).clamp(0.0, 1.0);
            let a_light = (light_alpha * shadow_coverage(light_sd, light_blur)).clamp(0.0, 1.0);

            // Composite light over dark
            let mut pr = light_rgb * a_light;
            let mut pg = light_rgb * a_light;
            let mut pb = light_rgb * a_light;
            let mut pa = a_light + a_dark * (1.0 - a_light);

            if selected {
                let a_glow = (0.075 * shadow_coverage(plate_sd, 7.0)
                    + 0.035 * shadow_coverage(plate_sd, 14.0))
                .clamp(0.0, 1.0);
                // Accent (#ff6600) over current
                pr = 1.0 * a_glow + pr * (1.0 - a_glow);
                pg = 0.4 * a_glow + pg * (1.0 - a_glow);
                pb *= 1.0 - a_glow;
                pa = a_glow + pa * (1.0 - a_glow);
            }

            if pa <= 0.002 {
                continue;
            }
            let idx = row_offset + (x as usize) * 4;
            rgba[idx] = ((pr / pa).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            rgba[idx + 1] = ((pg / pa).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            rgba[idx + 2] = ((pb / pa).clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            rgba[idx + 3] = (pa.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
        }
    }

    adv_image::Handle::from_rgba(img_w, img_h, rgba)
}

/// Exact 1:1 port of `ui/qml/shaders/neumorphic_inset.frag` into a cached RGBA pixmap!
/// Rasterizes at 0.5x scale for larger panels/rows (4x less RAM, drawn with `FilterMethod::Linear`),
/// keeping 1x for small pills/buttons so corners remain razor sharp.
fn rasterize_inset_surface(
    w: u32,
    h: u32,
    radius: f32,
    depth: f32,
    active: bool,
    selected: bool,
) -> adv_image::Handle {
    let downscale = w > 180 || h > 80;
    let step: f32 = if downscale { 2.0 } else { 1.0 };
    let img_w = if downscale {
        w.div_ceil(2).max(2)
    } else {
        w.max(2)
    };
    let img_h = if downscale {
        h.div_ceil(2).max(2)
    } else {
        h.max(2)
    };
    let mut rgba = vec![0u8; (img_w as usize) * (img_h as usize) * 4];

    let wf = w as f32;
    let hf = h as f32;
    let half_w = (wf * 0.5 - 0.75).max(1.0);
    let half_h = (hf * 0.5 - 0.75).max(1.0);
    let r = radius.min(half_w).min(half_h);
    let edge_scale = (depth * 0.88).max(1.0);
    let state_active = if active || selected { 1.0_f32 } else { 0.0_f32 };
    let accent_a = if selected { 0.075_f32 } else { 0.035_f32 };

    let surf = 20.0_f32 / 255.0;
    let inv_sqrt2 = std::f32::consts::FRAC_1_SQRT_2;
    let eps = 0.8_f32;

    let flat_margin = (depth * 4.5).max(r + 2.0);
    let inner_x = (half_w - flat_margin).max(0.0);
    let inner_y = (half_h - flat_margin).max(0.0);
    let surf_u8 = 20u8;

    for y in 0..img_h {
        let py = (y as f32 * step + step * 0.5) - hf * 0.5;
        let row_offset = (y as usize) * (img_w as usize) * 4;
        let in_flat_y = py.abs() < inner_y;

        for x in 0..img_w {
            let px = (x as f32 * step + step * 0.5) - wf * 0.5;
            let idx = row_offset + (x as usize) * 4;

            if in_flat_y && px.abs() < inner_x {
                rgba[idx] = surf_u8;
                rgba[idx + 1] = surf_u8;
                rgba[idx + 2] = surf_u8;
                rgba[idx + 3] = 255;
                continue;
            }

            let sd = sd_round_rect(px, py, half_w, half_h, r);
            let cov = smoothstep(1.1, -0.8, sd);
            if cov <= 0.002 {
                continue;
            }

            let inside = (-sd).max(0.0);
            let sx = sd_round_rect(px + eps, py, half_w, half_h, r)
                - sd_round_rect(px - eps, py, half_w, half_h, r);
            let sy = sd_round_rect(px, py + eps, half_w, half_h, r)
                - sd_round_rect(px, py - eps, half_w, half_h, r);
            let nx_raw = sx + 0.0001;
            let ny_raw = sy + 0.0001;
            let nlen = nx_raw.hypot(ny_raw).max(1e-6);
            let nx = nx_raw / nlen;
            let ny = ny_raw / nlen;

            let dot_dark = (-nx * inv_sqrt2 - ny * inv_sqrt2).max(0.0);
            let dot_light = (nx * inv_sqrt2 + ny * inv_sqrt2).max(0.0);
            let edge = (-inside / edge_scale).exp();
            let dark_w = dot_dark.powf(1.18) * edge;
            let light_w = dot_light.powf(1.18) * edge;

            let mut cr = surf * (1.0 - 0.60 * dark_w) + 0.09 * light_w;
            let mut cg = cr;
            let cb = cr;

            if state_active > 0.0 {
                let accent_band = (-inside / 1.85).exp() * state_active * accent_a * 0.52;
                cr += 1.0 * accent_band;
                cg += 0.4 * accent_band;
            }

            rgba[idx] = (cr.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            rgba[idx + 1] = (cg.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            rgba[idx + 2] = (cb.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
            rgba[idx + 3] = (cov.clamp(0.0, 1.0) * 255.0 + 0.5) as u8;
        }
    }

    adv_image::Handle::from_rgba(img_w, img_h, rgba)
}

pub struct TimSurface<'a, Message> {
    content: Element<'a, Message>,
    kind: SurfaceKind,
    radius: f32,
    depth: f32,
    padding: Padding,
    width: Length,
    height: Length,
    selected: bool,
    active: bool,
    border_override: Option<Color>,
    opacity: f32,
}

impl<'a, Message> TimSurface<'a, Message> {
    pub fn new(content: impl Into<Element<'a, Message>>, kind: SurfaceKind) -> Self {
        let radius = match kind {
            SurfaceKind::RaisedStrong => Palette::RADIUS_XL,
            SurfaceKind::RaisedSoft | SurfaceKind::Inset => Palette::RADIUS_MD,
        };
        Self {
            content: content.into(),
            kind,
            radius,
            depth: 6.0,
            padding: Padding::ZERO,
            width: Length::Shrink,
            height: Length::Shrink,
            selected: false,
            active: false,
            border_override: None,
            opacity: 1.0,
        }
    }

    pub fn radius(mut self, radius: f32) -> Self {
        self.radius = radius;
        self
    }

    pub fn depth(mut self, depth: f32) -> Self {
        self.depth = depth;
        self
    }

    pub fn padding(mut self, padding: impl Into<Padding>) -> Self {
        self.padding = padding.into();
        self
    }

    pub fn width(mut self, width: impl Into<Length>) -> Self {
        self.width = width.into();
        self
    }

    pub fn height(mut self, height: impl Into<Length>) -> Self {
        self.height = height.into();
        self
    }

    pub fn selected(mut self, selected: bool) -> Self {
        self.selected = selected;
        self
    }

    pub fn active(mut self, active: bool) -> Self {
        self.active = active;
        self
    }

    pub fn border_color(mut self, color: Color) -> Self {
        self.border_override = Some(color);
        self
    }

    pub fn opacity(mut self, opacity: f32) -> Self {
        self.opacity = opacity.clamp(0.0, 1.0);
        self
    }
}

pub fn raised_strong<'a, Message>(
    content: impl Into<Element<'a, Message>>,
) -> TimSurface<'a, Message> {
    TimSurface::new(content, SurfaceKind::RaisedStrong)
}

pub fn raised_soft<'a, Message>(
    content: impl Into<Element<'a, Message>>,
) -> TimSurface<'a, Message> {
    TimSurface::new(content, SurfaceKind::RaisedSoft)
}

pub fn inset_surface<'a, Message>(
    content: impl Into<Element<'a, Message>>,
) -> TimSurface<'a, Message> {
    TimSurface::new(content, SurfaceKind::Inset)
}

impl<'a, Message> Widget<Message, iced::Theme, iced::Renderer> for TimSurface<'a, Message> {
    fn tag(&self) -> iced::advanced::widget::tree::Tag {
        self.content.as_widget().tag()
    }

    fn state(&self) -> iced::advanced::widget::tree::State {
        self.content.as_widget().state()
    }

    fn children(&self) -> Vec<Tree> {
        vec![Tree::new(&self.content)]
    }

    fn diff(&self, tree: &mut Tree) {
        tree.diff_children(std::slice::from_ref(&self.content));
    }

    fn size(&self) -> Size<Length> {
        Size::new(self.width, self.height)
    }

    fn layout(
        &self,
        tree: &mut Tree,
        renderer: &iced::Renderer,
        limits: &layout::Limits,
    ) -> layout::Node {
        layout::padded(limits, self.width, self.height, self.padding, |inner| {
            self.content
                .as_widget()
                .layout(&mut tree.children[0], renderer, inner)
        })
    }

    fn operate(
        &self,
        tree: &mut Tree,
        layout: Layout<'_>,
        renderer: &iced::Renderer,
        operation: &mut dyn Operation,
    ) {
        if let Some(child_layout) = layout.children().next() {
            self.content.as_widget().operate(
                &mut tree.children[0],
                child_layout,
                renderer,
                operation,
            );
        }
    }

    fn on_event(
        &mut self,
        tree: &mut Tree,
        event: Event,
        layout: Layout<'_>,
        cursor: mouse::Cursor,
        renderer: &iced::Renderer,
        clipboard: &mut dyn Clipboard,
        shell: &mut Shell<'_, Message>,
        viewport: &Rectangle,
    ) -> iced::event::Status {
        if let Some(child_layout) = layout.children().next() {
            self.content.as_widget_mut().on_event(
                &mut tree.children[0],
                event,
                child_layout,
                cursor,
                renderer,
                clipboard,
                shell,
                viewport,
            )
        } else {
            iced::event::Status::Ignored
        }
    }

    fn mouse_interaction(
        &self,
        tree: &Tree,
        layout: Layout<'_>,
        cursor: mouse::Cursor,
        viewport: &Rectangle,
        renderer: &iced::Renderer,
    ) -> mouse::Interaction {
        if let Some(child_layout) = layout.children().next() {
            self.content.as_widget().mouse_interaction(
                &tree.children[0],
                child_layout,
                cursor,
                viewport,
                renderer,
            )
        } else {
            mouse::Interaction::default()
        }
    }

    fn draw(
        &self,
        tree: &Tree,
        renderer: &mut iced::Renderer,
        theme: &iced::Theme,
        style: &renderer::Style,
        layout: Layout<'_>,
        cursor: mouse::Cursor,
        viewport: &Rectangle,
    ) {
        use iced::advanced::Renderer as _;
        use iced::advanced::image::Renderer as ImageRenderer;

        let bounds = layout.bounds();
        let w_px = bounds.width.round().max(2.0) as u32;
        let h_px = bounds.height.round().max(2.0) as u32;

        match self.kind {
            SurfaceKind::RaisedStrong | SurfaceKind::RaisedSoft => {
                let key = CacheKey {
                    w: w_px,
                    h: h_px,
                    radius_tenths: (self.radius * 10.0).round() as u16,
                    depth_tenths: 0,
                    kind: self.kind,
                    selected: self.selected,
                    active: false,
                };
                let handle = SURFACE_CACHE.with(|cache| {
                    cache.borrow_mut().get_or_build(key, || {
                        rasterize_raised_shadow(w_px, h_px, self.radius, self.kind, self.selected)
                    })
                });
                let pad = raised_pad(self.kind) as f32;
                let shadow_bounds = Rectangle {
                    x: bounds.x - pad,
                    y: bounds.y - pad,
                    width: w_px as f32 + pad * 2.0,
                    height: h_px as f32 + pad * 2.0,
                };
                renderer.draw_image(
                    adv_image::Image {
                        handle,
                        filter_method: adv_image::FilterMethod::Linear,
                        rotation: iced::Radians(0.0),
                        opacity: self.opacity,
                        snap: false,
                    },
                    shadow_bounds,
                );

                let (border_w, border_col) = if let Some(c) = self.border_override {
                    (1.0, c)
                } else if self.selected {
                    (1.0, Palette::ACCENT_BORDER)
                } else {
                    (0.0, Color::TRANSPARENT)
                };

                renderer.fill_quad(
                    Quad {
                        bounds,
                        border: Border {
                            color: border_col,
                            width: border_w,
                            radius: self.radius.into(),
                        },
                        shadow: Shadow::default(),
                    },
                    Background::Color(Palette::SURFACE),
                );
            }
            SurfaceKind::Inset => {
                let key = CacheKey {
                    w: w_px,
                    h: h_px,
                    radius_tenths: (self.radius * 10.0).round() as u16,
                    depth_tenths: (self.depth * 10.0).round() as u16,
                    kind: SurfaceKind::Inset,
                    selected: self.selected,
                    active: self.active,
                };
                let handle = SURFACE_CACHE.with(|cache| {
                    cache.borrow_mut().get_or_build(key, || {
                        rasterize_inset_surface(
                            w_px,
                            h_px,
                            self.radius,
                            self.depth,
                            self.active,
                            self.selected,
                        )
                    })
                });
                renderer.draw_image(
                    adv_image::Image {
                        handle,
                        filter_method: adv_image::FilterMethod::Linear,
                        rotation: iced::Radians(0.0),
                        opacity: self.opacity,
                        snap: false,
                    },
                    bounds,
                );

                if let Some(c) = self.border_override {
                    renderer.fill_quad(
                        Quad {
                            bounds,
                            border: Border {
                                color: c,
                                width: 1.0,
                                radius: self.radius.into(),
                            },
                            shadow: Shadow::default(),
                        },
                        Background::Color(Color::TRANSPARENT),
                    );
                } else if self.selected {
                    renderer.fill_quad(
                        Quad {
                            bounds,
                            border: Border {
                                color: Palette::ACCENT_BORDER,
                                width: 1.0,
                                radius: self.radius.into(),
                            },
                            shadow: Shadow::default(),
                        },
                        Background::Color(Color::TRANSPARENT),
                    );
                }
            }
        }

        if let Some(child_layout) = layout.children().next() {
            // Only Inset surfaces need a child layer (so child quads/images draw strictly
            // above the opaque inset image). Intersect with `viewport` so scrolled rows
            // never paint outside their scrollable container!
            if self.kind == SurfaceKind::Inset {
                if let Some(clipped) = bounds.intersection(viewport) {
                    renderer.with_layer(clipped, |renderer| {
                        self.content.as_widget().draw(
                            &tree.children[0],
                            renderer,
                            theme,
                            style,
                            child_layout,
                            cursor,
                            &clipped,
                        );
                    });
                }
            } else {
                self.content.as_widget().draw(
                    &tree.children[0],
                    renderer,
                    theme,
                    style,
                    child_layout,
                    cursor,
                    viewport,
                );
            }
        }
    }

    fn overlay<'b>(
        &'b mut self,
        tree: &'b mut Tree,
        layout: Layout<'_>,
        renderer: &iced::Renderer,
        translation: Vector,
    ) -> Option<iced::advanced::overlay::Element<'b, Message, iced::Theme, iced::Renderer>> {
        let child_layout = layout.children().next()?;
        self.content.as_widget_mut().overlay(
            &mut tree.children[0],
            child_layout,
            renderer,
            translation,
        )
    }
}

impl<'a, Message: 'a> From<TimSurface<'a, Message>> for Element<'a, Message> {
    fn from(surface: TimSurface<'a, Message>) -> Self {
        Self::new(surface)
    }
}

/// Configuration for `neu_button` matching `NeuButton.qml`.
#[derive(Debug, Clone, Copy)]
pub struct NeuButtonOpts {
    pub accent: bool,
    pub selected: bool,
    pub danger: bool,
    pub enabled: bool,
    pub radius: f32,
    pub text_size: f32,
    pub width: Length,
    pub height: f32,
    pub h_pad: f32,
}

impl Default for NeuButtonOpts {
    fn default() -> Self {
        Self {
            accent: false,
            selected: false,
            danger: false,
            enabled: true,
            radius: Palette::RADIUS_MD,
            text_size: 13.0,
            width: Length::Shrink,
            height: 36.0,
            h_pad: 14.0,
        }
    }
}

pub fn neu_button<'a, Message: Clone + 'a>(
    label: impl Into<String>,
    on_press: Option<Message>,
    opts: NeuButtonOpts,
) -> Element<'a, Message> {
    let label_str: String = label.into();
    let content = text(label_str)
        .size(opts.text_size)
        .font(Palette::FONT_SEMIBOLD)
        .align_x(Alignment::Center)
        .align_y(Alignment::Center);
    neu_button_custom(content, on_press, opts)
}

pub fn neu_button_custom<'a, Message: Clone + 'a>(
    inner: impl Into<Element<'a, Message>>,
    on_press: Option<Message>,
    opts: NeuButtonOpts,
) -> Element<'a, Message> {
    let enabled = opts.enabled && on_press.is_some();

    let inner_width = match opts.width {
        Length::Shrink => Length::Shrink,
        _ => Length::Fill,
    };

    let btn_content = container(inner)
        .width(inner_width)
        .height(Length::Fill)
        .align_x(Alignment::Center)
        .align_y(Alignment::Center)
        .padding(Padding {
            top: 0.0,
            right: opts.h_pad,
            bottom: 0.0,
            left: opts.h_pad,
        });

    let mut btn = button(btn_content)
        .width(opts.width)
        .height(Length::Fixed(opts.height))
        .padding(0)
        .style(move |_theme, status| {
            let hovered = matches!(status, button::Status::Hovered) && enabled;
            let mut color = if opts.danger {
                Palette::DANGER
            } else if opts.accent || opts.selected {
                Palette::ACCENT
            } else if hovered {
                Palette::TEXT_PRIMARY
            } else {
                Palette::TEXT_SECONDARY
            };
            if !enabled {
                color.a *= 0.42;
            }
            button::Style {
                background: None,
                text_color: color,
                border: Border::default(),
                shadow: Shadow::default(),
            }
        });

    if let Some(msg) = on_press
        && opts.enabled
    {
        btn = btn.on_press(msg);
    }

    let opacity = if enabled { 1.0 } else { 0.42 };
    if opts.selected {
        inset_surface(btn)
            .radius(opts.radius)
            .depth(6.0)
            .active(true)
            .selected(true)
            .width(opts.width)
            .height(Length::Fixed(opts.height))
            .opacity(opacity)
            .into()
    } else {
        raised_soft(btn)
            .radius(opts.radius)
            .selected(opts.accent)
            .width(opts.width)
            .height(Length::Fixed(opts.height))
            .opacity(opacity)
            .into()
    }
}

/// Neumorphic toggle switch matching `NeuToggle.qml` (46x26 track, 18x18 raised thumb, 9x9 dot).
pub fn neu_toggle<'a, Message: Clone + 'a>(
    checked: bool,
    on_toggle: Message,
) -> Element<'a, Message> {
    let dot_color = if checked {
        Palette::ACCENT
    } else {
        Palette::TEXT_MUTED
    };

    let dot = container(iced::widget::Space::new(9, 9)).style(move |_| container::Style {
        background: Some(Background::Color(dot_color)),
        border: Border {
            radius: 4.5.into(),
            ..Default::default()
        },
        ..Default::default()
    });

    let thumb = raised_soft(
        container(dot)
            .width(Length::Fill)
            .height(Length::Fill)
            .center_x(Length::Fill)
            .center_y(Length::Fill),
    )
    .radius(9.0)
    .width(Length::Fixed(18.0))
    .height(Length::Fixed(18.0));

    let track_inner = container(thumb)
        .width(Length::Fixed(46.0))
        .height(Length::Fixed(26.0))
        .padding(Padding {
            top: 4.0,
            right: 4.0,
            bottom: 4.0,
            left: if checked { 24.0 } else { 4.0 },
        });

    let surface = inset_surface(track_inner)
        .radius(13.0)
        .depth(6.0)
        .active(checked)
        .width(Length::Fixed(46.0))
        .height(Length::Fixed(26.0));

    button(surface)
        .padding(0)
        .style(|_, _| button::Style {
            background: None,
            ..Default::default()
        })
        .on_press(on_toggle)
        .into()
}
