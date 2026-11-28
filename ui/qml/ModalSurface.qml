import QtQuick
import "."

Item {
    id: root
    property string eyebrow: ""
    property string title: ""
    property real modalWidth: 600
    property real modalHeight: 620
    z: 10
    signal closeRequested()
    default property alias content: body.data

    Rectangle { anchors.fill: parent; color: Qt.rgba(0, 0, 0, 0.58) }
    focus: visible
    Accessible.role: Accessible.Dialog
    Accessible.name: root.title

    TapHandler {
        onTapped: (eventPoint, button) => {
            const local = root.mapToItem(panel, eventPoint.position.x, eventPoint.position.y)
            if (local.x < 0 || local.y < 0 || local.x > panel.width || local.y > panel.height)
                root.closeRequested()
        }
    }

    RaisedSurface {
        id: panel
        width: Math.min(root.modalWidth, parent.width - 70)
        height: Math.min(root.modalHeight, parent.height - 70)
        anchors.centerIn: parent
        cornerRadius: Theme.radiusXL
        Column {
            anchors.fill: parent
            anchors.margins: 26
            spacing: 16

            Item {
                width: parent.width
                height: 50
                Column {
                    anchors.left: parent.left
                    anchors.verticalCenter: parent.verticalCenter
                    spacing: 2
                    Text {
                        textFormat: Text.PlainText
                        text: root.eyebrow.toUpperCase()
                        color: Theme.textMuted
                        font.family: Theme.fontFamily
                        font.pixelSize: Math.round(10 * Theme.fontScale)
                        font.bold: true
                        font.letterSpacing: 1.2
                    }
                    Text {
                        textFormat: Text.PlainText
                        text: root.title
                        color: Theme.textPrimary
                        font.family: Theme.fontFamily
                        font.pixelSize: Math.round(20 * Theme.fontScale)
                        font.weight: Font.DemiBold
                    }
                }
                NeuButton {
                    anchors.right: parent.right
                    anchors.verticalCenter: parent.verticalCenter
                    width: 38
                    height: 38
                    label: "×"
                    textSize: 17
                    onClicked: root.closeRequested()
                }
            }

            Item {
                id: body
                width: parent.width
                height: parent.height - 66
            }
        }
    }
}
