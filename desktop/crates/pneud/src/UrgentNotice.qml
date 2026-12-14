import QtQuick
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
    width: Math.min(430, Screen.width - 32)
    height: message.y + message.height + 14 + (linked ? 48 : 0)
    LayerShell.Window.margins: inset
    LayerShell.Window.scope: "notification"
    LayerShell.Window.layer: LayerShell.Window.LayerOverlay
    LayerShell.Window.anchors: LayerShell.Window.AnchorRight | LayerShell.Window.AnchorBottom
    LayerShell.Window.exclusionZone: 0
    LayerShell.Window.activateOnShow: false
    LayerShell.Window.keyboardInteractivity: LayerShell.Window.KeyboardInteractivityNone
    LayerShell.Window.wantsToBeOnActiveScreen: true

    component Label: Text {
        textFormat: Text.PlainText
        wrapMode: Text.Wrap
        color: "white"
        font.family: "Noto Sans"
        font.pixelSize: 18
        font.weight: Font.DemiBold
    }

    Rectangle {
        anchors.fill: parent
        radius: 11
        color: "#e0b50c20"
        border.color: "#90ffb2ad"

        MouseArea {
            anchors.fill: parent
            enabled: notice.linked
            cursorShape: Qt.PointingHandCursor
            onClicked: notice.done(true)
        }
        Label {
            x: 16
            height: 36
            verticalAlignment: Text.AlignVCenter
            text: "Pneu"
            font.pixelSize: 14
        }
        Rectangle {
            anchors.right: parent.right
            anchors.rightMargin: 4
            width: 36
            height: 36
            radius: 8
            color: closeMouse.containsMouse ? "#35ffffff" : "transparent"
            Accessible.role: Accessible.Button
            Accessible.name: "Cerrar"
            Accessible.onPressAction: notice.done(false)
            Label {
                anchors.centerIn: parent
                text: "×"
                font.pixelSize: 24
            }
            MouseArea {
                id: closeMouse
                anchors.fill: parent
                hoverEnabled: true
                cursorShape: Qt.PointingHandCursor
                onClicked: notice.done(false)
            }
        }
        Rectangle { y: 36; width: parent.width; height: 1; color: "#40ffffff" }
        Image {
            anchors.right: parent.right
            anchors.rightMargin: 15
            y: 46
            source: notice.warning
            sourceSize: Qt.size(56, 56)
        }
        Item {
            id: message
            x: 16
            y: 45
            // The content item has no width until mapped. Measure wrapping before that.
            width: notice.width - 32
            height: detail.visible ? detail.y + detail.height : factText.y + factText.height

            // Keep cool-toned project icons legible on the red background.
            Rectangle {
                width: 32
                height: 32
                radius: 8
                color: "#fff5f2"
                Label {
                    anchors.fill: parent
                    text: notice.emoji
                    Accessible.ignored: true
                    color: "#33121a"
                    font.pixelSize: 23
                    horizontalAlignment: Text.AlignHCenter
                    verticalAlignment: Text.AlignVCenter
                    wrapMode: Text.NoWrap
                    elide: Text.ElideRight
                }
            }
            Label {
                id: titleText
                x: 39
                width: parent.width - x - 66
                text: notice.heading
                Accessible.name: notice.emoji + " " + text
                font.pixelSize: 22
                font.weight: Font.ExtraBold
            }
            Label {
                id: factText
                y: Math.max(32, titleText.height) + 5
                width: parent.width - (y < 58 ? 66 : 0)
                text: notice.fact
            }
            Label {
                id: detail
                y: factText.y + factText.height + 5
                visible: text.length > 0
                width: parent.width
                text: notice.action
                font.weight: Font.Bold
            }
        }
        Rectangle {
            visible: notice.linked
            anchors.right: parent.right
            anchors.bottom: parent.bottom
            anchors.margins: 14
            width: openLabel.implicitWidth + 30
            height: 36
            radius: 7
            color: openMouse.containsMouse ? "#ffebad" : "#fff5f2"
            Accessible.role: Accessible.Button
            Accessible.name: openLabel.text
            Accessible.onPressAction: notice.done(true)
            Label {
                id: openLabel
                anchors.centerIn: parent
                text: "Abrir en T3"
                color: "#821321"
                font.pixelSize: 16
                font.weight: Font.Bold
            }
            MouseArea {
                id: openMouse
                anchors.fill: parent
                hoverEnabled: true
                cursorShape: Qt.PointingHandCursor
                onClicked: notice.done(true)
            }
        }
    }
}
