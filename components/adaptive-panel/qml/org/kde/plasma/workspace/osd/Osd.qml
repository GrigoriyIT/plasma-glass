import QtQuick
import org.kde.kirigami as Kirigami

OsdWindow {
    id: window

    LayoutMirroring.enabled: Application.layoutDirection === Qt.RightToLeft
    LayoutMirroring.childrenInherit: true

    property alias timeout: osd.timeout
    property alias osdValue: osd.osdValue
    property alias osdMaxValue: osd.osdMaxValue
    property alias osdAdditionalText: osd.osdAdditionalText
    property alias icon: osd.icon
    property alias showingProgress: osd.showingProgress

    width: Math.max(Math.min(Screen.desktopAvailableWidth / 2, 420), Kirigami.Units.gridUnit * 15) + leftPadding + rightPadding
    height: mainItem.implicitHeight + topPadding + bottomPadding

    mainItem: Item {
        implicitWidth: 420
        implicitHeight: osd.implicitHeight

        OsdItem {
            id: osd
            anchors.fill: parent
        }
    }
}
