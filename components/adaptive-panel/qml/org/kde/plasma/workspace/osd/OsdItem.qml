import QtQuick
import QtQuick.Layouts
import org.kde.kirigami as Kirigami

ColumnLayout {
    id: root

    property int timeout: 1800
    property var osdValue
    property int osdMaxValue: 100
    property string osdAdditionalText: ""
    property string icon
    property bool showingProgress: false

    readonly property real numericValue: Number(osdValue)
    readonly property real progress: showingProgress
        ? Math.max(0, Math.min(1, numericValue / Math.max(1, osdMaxValue)))
        : 0
    readonly property bool brightness: icon.startsWith("brightness")
        || icon.startsWith("video-display-brightness")
        || icon.startsWith("input-keyboard-brightness")
    readonly property bool microphone: icon.startsWith("microphone")
    readonly property color accent: numericValue > 125
        ? Kirigami.Theme.negativeTextColor
        : numericValue > 100 ? Kirigami.Theme.neutralTextColor : "#ffffff"
    readonly property string title: osdAdditionalText.length > 0
        ? osdAdditionalText
        : brightness ? "Яркость"
        : microphone ? "Микрофон"
        : "Громкость"

    implicitWidth: 420
    implicitHeight: showingProgress
        ? 84
        : Math.max(70, 34 + String(osdValue ?? "").split("\n").length * 22)
    spacing: 10

    function percentText() {
        return Math.round(numericValue) + "%"
    }

    RowLayout {
        visible: root.showingProgress
        Layout.fillWidth: true
        Layout.leftMargin: 16
        Layout.rightMargin: 16
        Layout.topMargin: 10
        spacing: 12

        Text {
            Layout.fillWidth: true
            text: root.title
            color: "#ffffff"
            font.pixelSize: 15
            font.weight: Font.Medium
            elide: Text.ElideRight
            textFormat: Text.PlainText
        }

        Text {
            text: root.percentText()
            color: root.accent
            font.pixelSize: 15
            font.weight: Font.DemiBold
            textFormat: Text.PlainText
        }
    }

    RowLayout {
        visible: root.showingProgress
        Layout.fillWidth: true
        Layout.leftMargin: 16
        Layout.rightMargin: 16
        Layout.bottomMargin: 12
        spacing: 12

        Kirigami.Icon {
            source: root.brightness ? "brightness-low"
                : root.microphone ? "microphone-sensitivity-low"
                : "audio-volume-low"
            Layout.preferredWidth: 22
            Layout.preferredHeight: 22
            color: "#ffffff"
            opacity: 0.75
        }

        Item {
            Layout.fillWidth: true
            Layout.preferredHeight: 6
            Layout.alignment: Qt.AlignVCenter

            Rectangle {
                anchors.fill: parent
                radius: height / 2
                color: Qt.rgba(1, 1, 1, 0.2)
            }

            Rectangle {
                width: Math.max(height, parent.width * root.progress)
                height: parent.height
                radius: height / 2
                color: root.accent
            }
        }

        Kirigami.Icon {
            source: root.brightness ? "brightness-high"
                : root.microphone ? "microphone-sensitivity-high"
                : "audio-volume-high"
            Layout.preferredWidth: 22
            Layout.preferredHeight: 22
            color: "#ffffff"
            opacity: 0.75
        }
    }

    RowLayout {
        visible: !root.showingProgress
        Layout.fillWidth: true
        Layout.fillHeight: true
        Layout.leftMargin: 20
        Layout.rightMargin: 20
        Layout.topMargin: 8
        Layout.bottomMargin: 10
        Layout.alignment: Qt.AlignHCenter
        spacing: 14

        Kirigami.Icon {
            visible: root.icon.length > 0
            source: root.icon
            Layout.preferredWidth: 28
            Layout.preferredHeight: 28
            color: "#ffffff"
            opacity: 0.9
        }

        Text {
            Layout.maximumWidth: 360
            text: root.osdValue ?? ""
            color: "#ffffff"
            font.pixelSize: 16
            font.weight: Font.Medium
            horizontalAlignment: root.icon.length > 0 ? Text.AlignLeft : Text.AlignHCenter
            elide: Text.ElideRight
            wrapMode: Text.Wrap
            maximumLineCount: 3
            textFormat: Text.PlainText
        }
    }
}
