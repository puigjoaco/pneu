import QtQuick
import org.kde.kirigami as Kirigami
import org.kde.plasma.components as PlasmaComponents
import org.kde.layershell as LayerShell

Window {
    id: notice
    required property string emoji
    required property string heading
    required property string fact
    required property string action
    required property string warning
    required property bool linked
    required property var inset
    signal done(bool openThread)

    color: "transparent"
    flags: Qt.FramelessWindowHint | Qt.WindowDoesNotAcceptFocus
    title: "Pneu"
    // Use Plasma's notification measurements in logical units.
    readonly property int gap: Kirigami.Units.smallSpacing
    readonly property int popupMargin: 2 * Kirigami.Units.gridUnit
    width: Math.min(18 * Kirigami.Units.gridUnit + 2 * gap, Screen.width - 2 * popupMargin)
    height: message.y + message.height + gap + (linked ? openButton.height + gap : 0)
    LayerShell.Window.margins: inset
    LayerShell.Window.scope: "notification"
    LayerShell.Window.layer: LayerShell.Window.LayerOverlay
    LayerShell.Window.anchors: LayerShell.Window.AnchorRight | LayerShell.Window.AnchorBottom
    LayerShell.Window.exclusionZone: 0
    LayerShell.Window.activateOnShow: false
    LayerShell.Window.keyboardInteractivity: LayerShell.Window.KeyboardInteractivityNone
    LayerShell.Window.wantsToBeOnActiveScreen: true

    component Label: PlasmaComponents.Label {
        textFormat: Text.PlainText
        wrapMode: Text.Wrap
        color: "white"
    }

    Rectangle {
        anchors.fill: parent
        radius: 3
        color: "#e0b50c20"

        MouseArea {
            anchors.fill: parent
            enabled: notice.linked
            cursorShape: Qt.PointingHandCursor
            onClicked: notice.done(true)
        }
        Label {
            x: notice.gap
            height: closeButton.height
            verticalAlignment: Text.AlignVCenter
            text: "Pneu"
        }
        PlasmaComponents.ToolButton {
            id: closeButton
            anchors.right: parent.right
            icon.name: "window-close"
            icon.color: "white"
            display: PlasmaComponents.ToolButton.IconOnly
            text: "Cerrar"
            onClicked: notice.done(false)
        }
        Rectangle {
            y: closeButton.height - 1
            width: parent.width
            height: 1
            color: "#40ffffff"
        }
        Rectangle {
            y: closeButton.height
            width: notice.gap
            height: message.height + 2 * notice.gap
            color: Kirigami.Theme.neutralTextColor
        }
        Image {
            id: triangle
            anchors.right: parent.right
            anchors.rightMargin: notice.gap
            y: message.y
            source: notice.warning
            width: Kirigami.Units.iconSizes.large
            height: width
            sourceSize: Qt.size(width, height)
        }
        Item {
            id: message
            x: 2 * notice.gap
            y: closeButton.height + notice.gap
            // The content item has no width until mapped. Measure wrapping before that.
            width: notice.width - x - triangle.width - 2 * notice.gap
            height: Math.max(triangle.height, summary.height + body.height)

            Label {
                id: summary
                width: parent.width
                text: notice.emoji + " " + notice.heading
                font.pointSize: Kirigami.Theme.defaultFont.pointSize + 1
                font.weight: Font.DemiBold
            }
            Label {
                id: body
                y: summary.height
                width: parent.width
                text: notice.action ? notice.fact + "\n" + notice.action : notice.fact
            }
        }
        PlasmaComponents.Button {
            id: openButton
            visible: notice.linked
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            anchors.margins: notice.gap
            text: "Abrir en T3"
            onClicked: notice.done(true)
        }
    }
}
