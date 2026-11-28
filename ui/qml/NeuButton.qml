import QtQuick
import "."

Item {
    id: root
    property string label: ""
    property bool accent: false
    property bool selected: false
    property bool danger: false
    property real cornerRadius: Theme.radiusMD
    property int textSize: 13
    signal clicked()

    implicitWidth: Math.max(40, labelItem.implicitWidth + 24)
    implicitHeight: 38
    activeFocusOnTab: root.enabled
    Accessible.role: Accessible.Button
    Accessible.name: root.label
    Accessible.focusable: root.enabled
    Accessible.pressed: tap.pressed
    Accessible.onPressAction: if (root.enabled) root.clicked()
    opacity: root.enabled ? 1.0 : 0.42
    scale: tap.pressed ? 0.985 : 1.0
    Behavior on scale { NumberAnimation { duration: 85; easing.type: Easing.OutCubic } }

    readonly property bool depressed: tap.pressed || root.selected

    RaisedSurface {
        anchors.fill: parent
        soft: true
        hovered: hover.hovered && root.enabled
        selected: root.accent && !root.depressed
        cornerRadius: root.cornerRadius
        visible: !root.depressed
    }
    InsetSurface {
        anchors.fill: parent
        cornerRadius: root.cornerRadius
        active: root.accent || root.selected || root.activeFocus
        selected: root.selected
        depth: 6.0
        visible: root.depressed
    }
    Rectangle {
        anchors.fill: parent
        anchors.margins: 2
        radius: Math.max(1, root.cornerRadius - 2)
        color: "transparent"
        border.width: root.activeFocus ? 1 : 0
        border.color: root.activeFocus ? Theme.accentLine : "transparent"
    }
    Text {
        id: labelItem
        textFormat: Text.PlainText
        anchors.centerIn: parent
        width: Math.max(0, parent.width - 14)
        y: tap.pressed ? 1 : 0
        text: root.label
        color: root.danger
            ? Theme.danger
            : ((root.accent || root.selected)
                ? Theme.accent
                : (hover.hovered ? Theme.textPrimary : Theme.textSecondary))
        font.family: Theme.fontFamily
        font.pixelSize: Math.round(root.textSize * Theme.fontScale)
        font.weight: Font.DemiBold
        horizontalAlignment: Text.AlignHCenter
        elide: Text.ElideRight
        Behavior on color { ColorAnimation { duration: 110 } }
    }
    HoverHandler { id: hover; enabled: root.enabled }
    TapHandler { id: tap; enabled: root.enabled; cursorShape: Qt.PointingHandCursor; onTapped: root.clicked() }
    Keys.onSpacePressed: if (root.enabled) root.clicked()
    Keys.onReturnPressed: if (root.enabled) root.clicked()
}
