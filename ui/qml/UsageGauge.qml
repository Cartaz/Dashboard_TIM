import QtQuick
import "."

Item {
    id: root
    property real percent: 0.0
    property bool overLimit: false
    property string primaryValue: "600,00 GB"
    property string caption: "rimasti su 600 GB"
    property string percentText: "0,0%"

    property real animatedPercent: Math.max(0, Math.min(100, percent))
    Behavior on animatedPercent { NumberAnimation { duration: 420; easing.type: Easing.OutCubic } }

    onAnimatedPercentChanged: canvas.requestPaint()
    onOverLimitChanged: canvas.requestPaint()
    onWidthChanged: canvas.requestPaint()
    onHeightChanged: canvas.requestPaint()

    Canvas {
        id: canvas
        anchors.fill: parent
        antialiasing: true
        onPaint: {
            const ctx = getContext("2d")
            ctx.reset()
            const w = width
            const h = height
            const cx = w / 2
            const cy = h / 2 + 8
            const strokeW = Math.max(11, Math.min(14, Math.min(w, h) * 0.068))
            const radius = Math.max(20, Math.min(w, h) * 0.45 - strokeW * 0.5)

            // Arco aperto a 260 gradi (da 140° a 400°) stile tachimetro neumorfico
            const startAngle = (140 * Math.PI) / 180
            const sweepAngle = (260 * Math.PI) / 180
            const endAngle = startAngle + sweepAngle

            // Traccia incassata (ombra scura + bordo luce)
            ctx.lineCap = "round"
            ctx.beginPath()
            ctx.arc(cx, cy, radius, startAngle, endAngle, false)
            ctx.lineWidth = strokeW + 3
            ctx.strokeStyle = "rgba(0, 0, 0, 0.58)"
            ctx.stroke()

            ctx.beginPath()
            ctx.arc(cx, cy, radius, startAngle, endAngle, false)
            ctx.lineWidth = strokeW
            ctx.strokeStyle = "#1c1c1c"
            ctx.stroke()

            // Tacche di riferimento 25%, 50%, 75%
            ctx.lineWidth = 1.5
            ctx.strokeStyle = "rgba(255, 255, 255, 0.12)"
            for (let t = 1; t <= 3; t++) {
                const a = startAngle + sweepAngle * (t * 0.25)
                const rIn = radius - strokeW * 0.5 - 6
                const rOut = radius - strokeW * 0.5 - 11
                ctx.beginPath()
                ctx.moveTo(cx + Math.cos(a) * rIn, cy + Math.sin(a) * rIn)
                ctx.lineTo(cx + Math.cos(a) * rOut, cy + Math.sin(a) * rOut)
                ctx.stroke()
            }

            // Arco consumato
            const clamped = Math.max(0, Math.min(100, root.animatedPercent))
            if (clamped > 0.2) {
                const activeEnd = startAngle + sweepAngle * (clamped / 100.0)
                const arcColor = root.overLimit
                    ? "#ff4d3d"
                    : (clamped >= 85 ? "#ff8826" : "#ff6600")

                // Glow morbido
                ctx.beginPath()
                ctx.arc(cx, cy, radius, startAngle, activeEnd, false)
                ctx.lineWidth = strokeW + 6
                ctx.strokeStyle = root.overLimit
                    ? "rgba(255, 77, 61, 0.18)"
                    : "rgba(255, 102, 0, 0.18)"
                ctx.stroke()

                // Arco principale
                ctx.beginPath()
                ctx.arc(cx, cy, radius, startAngle, activeEnd, false)
                ctx.lineWidth = strokeW
                ctx.strokeStyle = arcColor
                ctx.stroke()
            }
        }
    }

    Column {
        anchors.centerIn: parent
        anchors.verticalCenterOffset: 8
        spacing: 3

        Text {
            anchors.horizontalCenter: parent.horizontalCenter
            textFormat: Text.PlainText
            text: root.overLimit ? "OLTRE SOGLIA" : "DISPONIBILI"
            color: root.overLimit ? Theme.danger : Theme.textMuted
            font.family: Theme.fontFamily
            font.pixelSize: Math.round(10 * Theme.fontScale)
            font.bold: true
            font.letterSpacing: 1.3
        }
        Text {
            anchors.horizontalCenter: parent.horizontalCenter
            textFormat: Text.PlainText
            text: root.primaryValue
            color: root.overLimit ? Theme.danger : Theme.textPrimary
            font.family: Theme.fontFamily
            font.pixelSize: Math.round(24 * Theme.fontScale)
            font.bold: true
        }
        Text {
            anchors.horizontalCenter: parent.horizontalCenter
            textFormat: Text.PlainText
            text: root.caption
            color: Theme.textSecondary
            font.family: Theme.fontFamily
            font.pixelSize: Math.round(12 * Theme.fontScale)
        }
        Item { width: 1; height: 4 }
        InsetSurface {
            anchors.horizontalCenter: parent.horizontalCenter
            width: pctLabel.implicitWidth + 22
            height: 24
            cornerRadius: 12
            depth: 4.5
            active: root.overLimit
            Text {
                id: pctLabel
                anchors.centerIn: parent
                textFormat: Text.PlainText
                text: root.percentText + " usato"
                color: root.overLimit ? Theme.danger : Theme.accent
                font.family: Theme.fontFamily
                font.pixelSize: Math.round(11 * Theme.fontScale)
                font.weight: Font.DemiBold
            }
        }
    }
}
