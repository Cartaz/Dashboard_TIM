import QtQuick
import "."

Item {
    id: root
    property var points: []
    property real dailyBudgetGb: 20.0
    property string selectedIso: ""
    property int hoveredIndex: -1

    signal dayClicked(string isoDate)

    onPointsChanged: { hoveredIndex = -1; chartCanvas.requestPaint() }
    onDailyBudgetGbChanged: chartCanvas.requestPaint()
    onSelectedIsoChanged: chartCanvas.requestPaint()
    onHoveredIndexChanged: chartCanvas.requestPaint()
    onWidthChanged: chartCanvas.requestPaint()
    onHeightChanged: chartCanvas.requestPaint()

    readonly property real padLeft: 44
    readonly property real padRight: 14
    readonly property real padTop: 18
    readonly property real padBottom: 28

    function computeMaxScale() {
        let maxVal = dailyBudgetGb > 0 ? dailyBudgetGb * 1.15 : 10.0
        if (points && points.length) {
            for (let i = 0; i < points.length; i++) {
                if (points[i].gb > maxVal) maxVal = points[i].gb
            }
        }
        if (maxVal <= 10) return Math.ceil(maxVal / 2) * 2
        if (maxVal <= 40) return Math.ceil(maxVal / 5) * 5
        return Math.ceil(maxVal / 10) * 10
    }

    function indexAtX(mouseX) {
        if (!points || points.length === 0) return -1
        const plotW = width - padLeft - padRight
        if (mouseX < padLeft || mouseX > padLeft + plotW) return -1
        const idx = Math.floor(((mouseX - padLeft) / plotW) * points.length)
        return Math.max(0, Math.min(points.length - 1, idx))
    }

    Canvas {
        id: chartCanvas
        anchors.fill: parent
        antialiasing: true
        onPaint: {
            const ctx = getContext("2d")
            ctx.reset()
            const w = width
            const h = height
            const plotW = Math.max(20, w - root.padLeft - root.padRight)
            const plotH = Math.max(20, h - root.padTop - root.padBottom)
            const maxY = root.computeMaxScale()

            // Griglia orizzontale + etichette asse Y
            ctx.font = "500 " + Math.round(10 * Theme.fontScale) + "px 'Noto Sans'"
            ctx.textAlign = "right"
            ctx.textBaseline = "middle"
            const ticks = 4
            for (let t = 0; t <= ticks; t++) {
                const frac = t / ticks
                const y = root.padTop + plotH * (1.0 - frac)
                const val = maxY * frac

                ctx.strokeStyle = t === 0 ? "rgba(255, 255, 255, 0.10)" : "rgba(255, 255, 255, 0.045)"
                ctx.lineWidth = 1
                ctx.beginPath()
                ctx.moveTo(root.padLeft, y)
                ctx.lineTo(root.padLeft + plotW, y)
                ctx.stroke()

                ctx.fillStyle = "#6c6c6c"
                ctx.fillText(Math.round(val) + " GB", root.padLeft - 8, y)
            }

            if (!root.points || root.points.length === 0) {
                return
            }

            // Linea tratteggiata del budget giornaliero ideale (es. 600 / 30 = 20 GB/g)
            if (root.dailyBudgetGb > 0 && root.dailyBudgetGb <= maxY) {
                const budgetY = root.padTop + plotH * (1.0 - root.dailyBudgetGb / maxY)
                ctx.save()
                ctx.setLineDash([4, 4])
                ctx.strokeStyle = "rgba(255, 102, 0, 0.42)"
                ctx.lineWidth = 1.2
                ctx.beginPath()
                ctx.moveTo(root.padLeft, budgetY)
                ctx.lineTo(root.padLeft + plotW, budgetY)
                ctx.stroke()
                ctx.restore()
            }

            const n = root.points.length
            const step = plotW / n
            const barW = Math.max(4, Math.min(26, step * 0.66))
            const labelStride = n > 24 ? Math.ceil(n / 10) : (n > 14 ? 2 : 1)

            for (let i = 0; i < n; i++) {
                const pt = root.points[i]
                const centerX = root.padLeft + step * (i + 0.5)
                const x = centerX - barW / 2
                const ratio = Math.max(0, Math.min(1, pt.gb / maxY))
                const barH = pt.gb > 0 ? Math.max(3, ratio * plotH) : 2
                const y = root.padTop + plotH - barH

                const isHovered = (i === root.hoveredIndex)
                const isSelected = (pt.isoDate === root.selectedIso)
                const overBudget = (root.dailyBudgetGb > 0 && pt.gb > root.dailyBudgetGb)

                // Colonna di evidenziazione hover/selezione
                if (isHovered || isSelected) {
                    ctx.fillStyle = isSelected
                        ? "rgba(255, 102, 0, 0.11)"
                        : "rgba(255, 255, 255, 0.035)"
                    ctx.fillRect(root.padLeft + step * i + 1, root.padTop, Math.max(2, step - 2), plotH)
                }

                // Barra con angoli superiori arrotondati
                let barColor = "#2a2a2a"
                if (pt.gb > 0) {
                    if (isSelected || isHovered) {
                        barColor = "#ff7b24"
                    } else if (overBudget) {
                        barColor = "#ff4d3d"
                    } else if (pt.isToday) {
                        barColor = "#ff9147"
                    } else {
                        barColor = "#d95700"
                    }
                }

                const r = Math.min(5, barW / 2, barH / 2)
                ctx.fillStyle = barColor
                ctx.beginPath()
                ctx.moveTo(x, root.padTop + plotH)
                ctx.lineTo(x, y + r)
                ctx.quadraticCurveTo(x, y, x + r, y)
                ctx.lineTo(x + barW - r, y)
                ctx.quadraticCurveTo(x + barW, y, x + barW, y + r)
                ctx.lineTo(x + barW, root.padTop + plotH)
                ctx.closePath()
                ctx.fill()

                // Etichette asse X
                if (i % labelStride === 0 || i === n - 1 || isHovered || isSelected) {
                    ctx.fillStyle = (isHovered || isSelected || pt.isToday) ? "#e1e1e1" : "#6c6c6c"
                    ctx.textAlign = "center"
                    ctx.textBaseline = "top"
                    ctx.fillText(pt.dayNum, centerX, root.padTop + plotH + 8)
                }
            }
        }
    }

    MouseArea {
        anchors.fill: parent
        hoverEnabled: true
        cursorShape: root.hoveredIndex >= 0 ? Qt.PointingHandCursor : Qt.ArrowCursor
        onPositionChanged: (mouse) => {
            root.hoveredIndex = root.indexAtX(mouse.x)
        }
        onExited: root.hoveredIndex = -1
        onClicked: (mouse) => {
            const idx = root.indexAtX(mouse.x)
            if (idx >= 0 && root.points && idx < root.points.length) {
                root.dayClicked(root.points[idx].isoDate)
            }
        }
    }

    // Tooltip flottante neumorfico sul giorno puntato
    RaisedSurface {
        id: tooltip
        visible: root.hoveredIndex >= 0 && root.points && root.hoveredIndex < root.points.length
        soft: true
        selected: true
        cornerRadius: Theme.radiusSM
        width: tooltipCol.implicitWidth + 22
        height: tooltipCol.implicitHeight + 14
        z: 5
        y: 4
        x: {
            if (!root.points || root.points.length === 0 || root.hoveredIndex < 0) return 0
            const plotW = Math.max(20, root.width - root.padLeft - root.padRight)
            const step = plotW / root.points.length
            const anchorX = root.padLeft + step * (root.hoveredIndex + 0.5) - width / 2
            return Math.max(root.padLeft, Math.min(root.width - width - 8, anchorX))
        }

        Column {
            id: tooltipCol
            anchors.centerIn: parent
            spacing: 1
            Text {
                textFormat: Text.PlainText
                text: (root.hoveredIndex >= 0 && root.points && root.hoveredIndex < root.points.length)
                    ? root.points[root.hoveredIndex].fullLabel
                    : ""
                color: Theme.textSecondary
                font.family: Theme.fontFamily
                font.pixelSize: Math.round(10 * Theme.fontScale)
            }
            Text {
                textFormat: Text.PlainText
                text: {
                    if (root.hoveredIndex < 0 || !root.points || root.hoveredIndex >= root.points.length)
                        return ""
                    const p = root.points[root.hoveredIndex]
                    const gbStr = p.gb.toFixed(2).replace(".", ",")
                    return gbStr + " GB · " + p.blocks + (p.blocks === 1 ? " blocco" : " blocchi")
                }
                color: Theme.accent
                font.family: Theme.fontFamily
                font.pixelSize: Math.round(12 * Theme.fontScale)
                font.bold: true
            }
        }
    }
}
