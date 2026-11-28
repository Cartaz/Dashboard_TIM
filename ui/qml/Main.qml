import QtQuick
import QtQuick.Window
import QtQuick.Layouts
import "."

Window {
    id: root
    width: 1280
    height: 820
    minimumWidth: 980
    minimumHeight: 660
    visible: false
    color: Theme.surface
    title: backend.appName

    readonly property bool compactLayout: width < 1160
    readonly property real shellMargin: compactLayout ? 14 : 20
    readonly property real panelGap: compactLayout ? 12 : 16
    property bool settingsOpen: false

    function updateResponsiveTypography() {
        Theme.viewportTextScale = Math.max(0.93, Math.min(1.14, 1.0 + (root.width - 1280) / 4200.0))
    }

    Component.onCompleted: {
        Theme.userFontScale = backend.fontScaleFactor
        updateResponsiveTypography()
        fromDateInput.text = backend.startDateText
        toDateInput.text = backend.endDateText
    }
    onWidthChanged: updateResponsiveTypography()

    Shortcut { sequence: "Ctrl+R"; enabled: !root.settingsOpen && !backend.syncing; onActivated: backend.syncNow() }
    Shortcut { sequence: "Ctrl+E"; enabled: !root.settingsOpen; onActivated: backend.exportCsv() }
    Shortcut { sequence: "Ctrl+,"; onActivated: root.settingsOpen = !root.settingsOpen }
    Shortcut { sequence: "Ctrl+Q"; onActivated: backend.quitApp() }
    Shortcut { sequence: "Escape"; enabled: root.settingsOpen; onActivated: root.settingsOpen = false }

    Connections {
        target: backend
        function onToastRequested(title, message, error) { toast.show(title, message, error) }
        function onSettingsChanged() { Theme.userFontScale = backend.fontScaleFactor }
        function onSummaryChanged() {
            fromDateInput.text = backend.startDateText
            toDateInput.text = backend.endDateText
        }
        function onSelectionChanged() {
            if (backend.selectedDayIso.length > 0) {
                const idx = backend.rowForDate(backend.selectedDayIso)
                if (idx >= 0) dailyListView.positionViewAtIndex(idx, ListView.Contain)
            }
        }
    }

    Item {
        id: appShell
        anchors.fill: parent
        anchors.margins: root.shellMargin
        enabled: !root.settingsOpen

        ColumnLayout {
            anchors.fill: parent
            spacing: root.compactLayout ? 12 : 16

            // --- TOP HEADER BAR (stile News Aggregator) ---
            Item {
                Layout.fillWidth: true
                Layout.preferredHeight: 76
                RaisedSurface { anchors.fill: parent; cornerRadius: Theme.radiusLG }

                RowLayout {
                    anchors.fill: parent
                    anchors.leftMargin: root.compactLayout ? 14 : 20
                    anchors.rightMargin: root.compactLayout ? 14 : 18
                    spacing: root.compactLayout ? 10 : 14

                    // Brand + linea attiva
                    RowLayout {
                        Layout.preferredWidth: root.compactLayout ? 230 : 285
                        Layout.minimumWidth: 210
                        spacing: 12

                        Item {
                            Layout.preferredWidth: 42
                            Layout.preferredHeight: 42
                            InsetSurface { anchors.fill: parent; cornerRadius: Theme.radiusMD; depth: 5.2 }
                            Rectangle {
                                anchors.fill: parent
                                radius: Theme.radiusMD
                                color: "transparent"
                                border.width: 1
                                border.color: Theme.accentLine
                            }
                            Image {
                                anchors.centerIn: parent
                                width: 28
                                height: 28
                                source: Qt.resolvedUrl("../../assets/icons/dashboard-tim.svg")
                                smooth: true
                            }
                        }

                        Column {
                            Layout.fillWidth: true
                            spacing: 1
                            Text {
                                textFormat: Text.PlainText
                                width: parent.width
                                text: backend.appName
                                color: Theme.textPrimary
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(16 * Theme.fontScale)
                                font.weight: Font.DemiBold
                                elide: Text.ElideRight
                            }
                            Text {
                                textFormat: Text.PlainText
                                width: parent.width
                                text: backend.syncing && backend.syncStatusText.length > 0
                                    ? backend.syncStatusText
                                    : backend.headerSubtitle
                                color: backend.syncing ? Theme.accent : Theme.textSecondary
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(11 * Theme.fontScale)
                                elide: Text.ElideRight
                            }
                        }
                    }

                    // Preset rapidi periodo
                    RowLayout {
                        Layout.fillWidth: true
                        spacing: 7

                        NeuButton {
                            Layout.preferredHeight: 36
                            label: "Ciclo attivo"
                            textSize: 12
                            selected: backend.presetMode === "cycle" && backend.cycleOffset === 0
                            onClicked: backend.selectPreset("cycle")
                        }
                        NeuButton {
                            Layout.preferredHeight: 36
                            label: "Ciclo prec."
                            textSize: 12
                            selected: backend.presetMode === "cycle" && backend.cycleOffset === -1
                            onClicked: backend.selectPreset("cycle_prev")
                        }
                        NeuButton {
                            Layout.preferredHeight: 36
                            label: "Ultimi 30 gg"
                            textSize: 12
                            selected: backend.presetMode === "last30"
                            onClicked: backend.selectPreset("last30")
                        }
                        NeuButton {
                            visible: !root.compactLayout
                            Layout.preferredHeight: 36
                            label: "Mese corr."
                            textSize: 12
                            selected: backend.presetMode === "month_curr"
                            onClicked: backend.selectPreset("month_curr")
                        }
                        NeuButton {
                            visible: !root.compactLayout
                            Layout.preferredHeight: 36
                            label: "Mese scorso"
                            textSize: 12
                            selected: backend.presetMode === "month_prev"
                            onClicked: backend.selectPreset("month_prev")
                        }

                        Item { Layout.fillWidth: true }
                    }

                    // Azioni principali
                    NeuButton {
                        Layout.preferredHeight: 40
                        Layout.preferredWidth: backend.hasData ? 116 : 148
                        label: backend.syncing
                            ? "Sincronizzo…"
                            : (backend.hasData ? "↻ Aggiorna" : "Accedi a MyTIM")
                        accent: !backend.hasData
                        enabled: !backend.syncing
                        textSize: 12
                        onClicked: backend.hasData ? backend.syncNow() : backend.loginAndSync()
                    }
                    NeuButton {
                        Layout.preferredWidth: 42
                        Layout.preferredHeight: 40
                        label: "CSV"
                        textSize: 11
                        enabled: backend.hasData
                        onClicked: backend.exportCsv()
                    }
                    NeuButton {
                        Layout.preferredWidth: 42
                        Layout.preferredHeight: 40
                        label: "⚙"
                        textSize: 16
                        accent: true
                        onClicked: root.settingsOpen = true
                    }
                }

                // Barra progresso animata durante sync
                Item {
                    visible: backend.syncing
                    anchors.left: parent.left
                    anchors.right: parent.right
                    anchors.bottom: parent.bottom
                    anchors.leftMargin: 22
                    anchors.rightMargin: 22
                    anchors.bottomMargin: 5
                    height: 3
                    clip: true

                    Rectangle { anchors.fill: parent; radius: 2; color: Qt.rgba(0, 0, 0, 0.45) }
                    Rectangle {
                        id: syncPulse
                        width: parent.width * 0.28
                        height: parent.height
                        radius: 2
                        color: Theme.accent
                        SequentialAnimation on x {
                            running: backend.syncing
                            loops: Animation.Infinite
                            NumberAnimation { from: -syncPulse.width; to: syncPulse.parent.width; duration: 1350; easing.type: Easing.InOutQuad }
                        }
                    }
                }
            }

            // --- BARRA INTERVALLO PERSONALIZZATO & NAVIGAZIONE CICLO ---
            Item {
                Layout.fillWidth: true
                Layout.preferredHeight: 58
                RaisedSurface { anchors.fill: parent; cornerRadius: Theme.radiusMD; soft: true }

                RowLayout {
                    anchors.fill: parent
                    anchors.leftMargin: 16
                    anchors.rightMargin: 16
                    spacing: 10

                    // Stepper ciclo mensile
                    NeuButton {
                        Layout.preferredWidth: 34
                        Layout.preferredHeight: 34
                        label: "◀"
                        textSize: 11
                        onClicked: backend.stepCycle(-1)
                    }

                    InsetSurface {
                        Layout.preferredWidth: Math.max(190, rangeTitle.implicitWidth + 28)
                        Layout.preferredHeight: 34
                        cornerRadius: Theme.radiusSM
                        depth: 4.5
                        Text {
                            id: rangeTitle
                            anchors.centerIn: parent
                            textFormat: Text.PlainText
                            text: backend.periodRangeLabel
                            color: Theme.textPrimary
                            font.family: Theme.fontFamily
                            font.pixelSize: Math.round(13 * Theme.fontScale)
                            font.weight: Font.DemiBold
                        }
                    }

                    NeuButton {
                        Layout.preferredWidth: 34
                        Layout.preferredHeight: 34
                        label: "▶"
                        textSize: 11
                        onClicked: backend.stepCycle(1)
                    }

                    // Badge giorno rinnovo
                    InsetSurface {
                        visible: !root.compactLayout
                        Layout.preferredWidth: renLabel.implicitWidth + 22
                        Layout.preferredHeight: 30
                        cornerRadius: 15
                        depth: 4.0
                        Text {
                            id: renLabel
                            anchors.centerIn: parent
                            textFormat: Text.PlainText
                            text: "Rinnovo giorno " + backend.renewalDay
                            color: Theme.textSecondary
                            font.family: Theme.fontFamily
                            font.pixelSize: Math.round(11 * Theme.fontScale)
                        }
                    }

                    Item { Layout.fillWidth: true }

                    // Intervallo personalizzato Dal -> Al
                    Text {
                        textFormat: Text.PlainText
                        text: "DAL"
                        color: Theme.textMuted
                        font.family: Theme.fontFamily
                        font.pixelSize: Math.round(10 * Theme.fontScale)
                        font.bold: true
                        font.letterSpacing: 0.9
                    }
                    NeuTextField {
                        id: fromDateInput
                        Layout.preferredWidth: 112
                        Layout.preferredHeight: 34
                        placeholderText: "15/11/2026"
                        label: "Data inizio periodo"
                        horizontalAlignment: TextInput.AlignHCenter
                        onAccepted: backend.applyCustomRange(fromDateInput.text, toDateInput.text)
                    }
                    Text {
                        textFormat: Text.PlainText
                        text: "AL"
                        color: Theme.textMuted
                        font.family: Theme.fontFamily
                        font.pixelSize: Math.round(10 * Theme.fontScale)
                        font.bold: true
                        font.letterSpacing: 0.9
                    }
                    NeuTextField {
                        id: toDateInput
                        Layout.preferredWidth: 112
                        Layout.preferredHeight: 34
                        placeholderText: "14/12/2026"
                        label: "Data fine periodo"
                        horizontalAlignment: TextInput.AlignHCenter
                        onAccepted: backend.applyCustomRange(fromDateInput.text, toDateInput.text)
                    }
                    NeuButton {
                        Layout.preferredWidth: 78
                        Layout.preferredHeight: 34
                        label: "Applica"
                        textSize: 12
                        accent: backend.presetMode === "custom"
                        onClicked: backend.applyCustomRange(fromDateInput.text, toDateInput.text)
                    }
                }
            }

            // --- WORKSPACE PRINCIPALE A 2 COLONNE ---
            RowLayout {
                Layout.fillWidth: true
                Layout.fillHeight: true
                spacing: root.panelGap

                // COLONNA SINISTRA: Gauge 600 GB + KPI + Info archivio
                ColumnLayout {
                    Layout.preferredWidth: root.compactLayout ? 330 : 376
                    Layout.minimumWidth: 315
                    Layout.maximumWidth: 400
                    Layout.fillHeight: true
                    spacing: root.panelGap

                    // Card Gauge Quota 600 GB
                    Item {
                        Layout.fillWidth: true
                        Layout.preferredHeight: 300
                        RaisedSurface { anchors.fill: parent; cornerRadius: Theme.radiusXL }

                        ColumnLayout {
                            anchors.fill: parent
                            anchors.margins: 18
                            spacing: 6

                            RowLayout {
                                Layout.fillWidth: true
                                Column {
                                    spacing: 1
                                    Text {
                                        textFormat: Text.PlainText
                                        text: "SOGLIA GIGA"
                                        color: Theme.textMuted
                                        font.family: Theme.fontFamily
                                        font.pixelSize: Math.round(10 * Theme.fontScale)
                                        font.bold: true
                                        font.letterSpacing: 1.2
                                    }
                                    Text {
                                        textFormat: Text.PlainText
                                        text: "Consumo periodo"
                                        color: Theme.textPrimary
                                        font.family: Theme.fontFamily
                                        font.pixelSize: Math.round(16 * Theme.fontScale)
                                        font.weight: Font.DemiBold
                                    }
                                }
                                Item { Layout.fillWidth: true }
                                Text {
                                    textFormat: Text.PlainText
                                    text: backend.usedGbLabel
                                    color: backend.isOverLimit ? Theme.danger : Theme.accent
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(16 * Theme.fontScale)
                                    font.bold: true
                                }
                            }

                            UsageGauge {
                                Layout.fillWidth: true
                                Layout.fillHeight: true
                                percent: backend.usagePercent
                                overLimit: backend.isOverLimit
                                primaryValue: backend.remainingGbLabel
                                caption: backend.remainingCaption
                                percentText: backend.usagePercent.toFixed(1).replace(".", ",") + "%"
                            }
                        }
                    }

                    // Card 4 Metriche Smart (2x2 Inset tiles)
                    Item {
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        RaisedSurface { anchors.fill: parent; cornerRadius: Theme.radiusXL }

                        ColumnLayout {
                            anchors.fill: parent
                            anchors.margins: 16
                            spacing: 12

                            GridLayout {
                                Layout.fillWidth: true
                                Layout.fillHeight: true
                                columns: 2
                                columnSpacing: 10
                                rowSpacing: 10

                                // Tile 1: Media giornaliera
                                InsetSurface {
                                    Layout.fillWidth: true
                                    Layout.fillHeight: true
                                    cornerRadius: Theme.radiusMD
                                    depth: 5.5
                                    Column {
                                        anchors.fill: parent
                                        anchors.margins: 12
                                        spacing: 4
                                        Text {
                                            textFormat: Text.PlainText
                                            text: "MEDIA / GIORNO"
                                            color: Theme.textMuted
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(9.5 * Theme.fontScale)
                                            font.bold: true
                                            font.letterSpacing: 0.9
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: backend.avgDailyLabel
                                            color: Theme.textPrimary
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(17 * Theme.fontScale)
                                            font.bold: true
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: "Budget: " + backend.dailyBudgetLabel
                                            color: Theme.textSecondary
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(10.5 * Theme.fontScale)
                                        }
                                    }
                                }

                                // Tile 2: Disponibile al giorno
                                InsetSurface {
                                    Layout.fillWidth: true
                                    Layout.fillHeight: true
                                    cornerRadius: Theme.radiusMD
                                    depth: 5.5
                                    active: backend.isOverLimit
                                    Column {
                                        anchors.fill: parent
                                        anchors.margins: 12
                                        spacing: 4
                                        Text {
                                            textFormat: Text.PlainText
                                            text: "MARGINE / GIORNO"
                                            color: Theme.textMuted
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(9.5 * Theme.fontScale)
                                            font.bold: true
                                            font.letterSpacing: 0.9
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: backend.dailyAllowanceLabel
                                            color: backend.isOverLimit ? Theme.danger : Theme.accent
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(17 * Theme.fontScale)
                                            font.bold: true
                                            elide: Text.ElideRight
                                            width: parent.width
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: backend.dailyAllowanceSubtext
                                            color: Theme.textSecondary
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(10.5 * Theme.fontScale)
                                            elide: Text.ElideRight
                                            width: parent.width
                                        }
                                    }
                                }

                                // Tile 3: Proiezione fine ciclo
                                InsetSurface {
                                    Layout.fillWidth: true
                                    Layout.fillHeight: true
                                    cornerRadius: Theme.radiusMD
                                    depth: 5.5
                                    active: backend.projectionOverLimit
                                    Column {
                                        anchors.fill: parent
                                        anchors.margins: 12
                                        spacing: 4
                                        Text {
                                            textFormat: Text.PlainText
                                            text: "PROIEZIONE CICLO"
                                            color: Theme.textMuted
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(9.5 * Theme.fontScale)
                                            font.bold: true
                                            font.letterSpacing: 0.9
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: backend.projectedTotalLabel
                                            color: backend.projectionOverLimit ? Theme.danger : Theme.textPrimary
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(17 * Theme.fontScale)
                                            font.bold: true
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: backend.projectionOverLimit ? "Ritmo sopra soglia" : "Entro i " + backend.limitGbLabel
                                            color: backend.projectionOverLimit ? Theme.danger : Theme.success
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(10.5 * Theme.fontScale)
                                        }
                                    }
                                }

                                // Tile 4: Giorno di picco
                                InsetSurface {
                                    Layout.fillWidth: true
                                    Layout.fillHeight: true
                                    cornerRadius: Theme.radiusMD
                                    depth: 5.5
                                    Column {
                                        anchors.fill: parent
                                        anchors.margins: 12
                                        spacing: 4
                                        Text {
                                            textFormat: Text.PlainText
                                            text: "PICCO GIORNALIERO"
                                            color: Theme.textMuted
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(9.5 * Theme.fontScale)
                                            font.bold: true
                                            font.letterSpacing: 0.9
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: backend.peakDayLabel
                                            color: Theme.textPrimary
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(17 * Theme.fontScale)
                                            font.bold: true
                                        }
                                        Text {
                                            textFormat: Text.PlainText
                                            text: backend.peakDaySubtext
                                            color: Theme.textSecondary
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(10.5 * Theme.fontScale)
                                        }
                                    }
                                }
                            }

                            // Info archivio locale & rinnovo rilevato
                            Column {
                                Layout.fillWidth: true
                                spacing: 2
                                Text {
                                    textFormat: Text.PlainText
                                    width: parent.width
                                    text: backend.archiveInfoText
                                    color: Theme.textMuted
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(10.5 * Theme.fontScale)
                                    elide: Text.ElideRight
                                }
                                Text {
                                    visible: backend.lastRenewalText.length > 0
                                    textFormat: Text.PlainText
                                    width: parent.width
                                    text: "Ultimo rinnovo: " + backend.lastRenewalText
                                    color: Theme.textMuted
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(10.5 * Theme.fontScale)
                                    elide: Text.ElideRight
                                }
                            }
                        }
                    }
                }

                // COLONNA DESTRA: Grafico giornaliero + Elenco giornaliero raggruppato
                ColumnLayout {
                    Layout.fillWidth: true
                    Layout.fillHeight: true
                    spacing: root.panelGap

                    // Stato vuoto di benvenuto se l'archivio non ha ancora dati
                    Item {
                        visible: !backend.hasData
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        RaisedSurface { anchors.fill: parent; cornerRadius: Theme.radiusXL }

                        ColumnLayout {
                            anchors.centerIn: parent
                            width: Math.min(460, parent.width - 60)
                            spacing: 14

                            InsetSurface {
                                Layout.alignment: Qt.AlignHCenter
                                Layout.preferredWidth: 74
                                Layout.preferredHeight: 74
                                cornerRadius: 22
                                depth: 6.0
                                active: true
                                Image {
                                    anchors.centerIn: parent
                                    width: 46
                                    height: 46
                                    source: Qt.resolvedUrl("../../assets/icons/dashboard-tim.svg")
                                    smooth: true
                                }
                            }

                            Text {
                                Layout.fillWidth: true
                                horizontalAlignment: Text.AlignHCenter
                                textFormat: Text.PlainText
                                text: "Collega il tuo account MyTIM"
                                color: Theme.textPrimary
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(21 * Theme.fontScale)
                                font.weight: Font.DemiBold
                            }

                            Text {
                                Layout.fillWidth: true
                                horizontalAlignment: Text.AlignHCenter
                                wrapMode: Text.WordWrap
                                textFormat: Text.PlainText
                                text: "Si aprirà una finestra Chromium su mytim.tim.it dove potrai effettuare l'accesso in sicurezza. L'app raggrupperà automaticamente tutti i blocchi da 192 MB per giorno e salverà lo storico in locale."
                                color: Theme.textSecondary
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(13 * Theme.fontScale)
                                lineHeight: 1.4
                            }

                            Item { height: 6; width: 1 }

                            NeuButton {
                                Layout.alignment: Qt.AlignHCenter
                                Layout.preferredWidth: 260
                                Layout.preferredHeight: 46
                                label: backend.syncing ? "Accesso in corso…" : "Accedi a MyTIM e sincronizza"
                                accent: true
                                textSize: 14
                                enabled: !backend.syncing
                                onClicked: backend.loginAndSync()
                            }
                        }
                    }

                    // GRAFICO A BARRE GIORNALIERO
                    Item {
                        visible: backend.hasData
                        Layout.fillWidth: true
                        Layout.preferredHeight: 256
                        RaisedSurface { anchors.fill: parent; cornerRadius: Theme.radiusXL }

                        ColumnLayout {
                            anchors.fill: parent
                            anchors.margins: 18
                            spacing: 8

                            RowLayout {
                                Layout.fillWidth: true
                                Column {
                                    spacing: 1
                                    Text {
                                        textFormat: Text.PlainText
                                        text: "ANDAMENTO GIORNALIERO"
                                        color: Theme.textMuted
                                        font.family: Theme.fontFamily
                                        font.pixelSize: Math.round(10 * Theme.fontScale)
                                        font.bold: true
                                        font.letterSpacing: 1.2
                                    }
                                    Text {
                                        textFormat: Text.PlainText
                                        text: "Consumo giorno per giorno"
                                        color: Theme.textPrimary
                                        font.family: Theme.fontFamily
                                        font.pixelSize: Math.round(16 * Theme.fontScale)
                                        font.weight: Font.DemiBold
                                    }
                                }
                                Item { Layout.fillWidth: true }
                                Row {
                                    spacing: 12
                                    Row {
                                        spacing: 5
                                        Rectangle { width: 10; height: 10; radius: 3; anchors.verticalCenter: parent.verticalCenter; color: Theme.accent }
                                        Text { textFormat: Text.PlainText; text: "GB / giorno"; color: Theme.textSecondary; font.family: Theme.fontFamily; font.pixelSize: Math.round(11 * Theme.fontScale) }
                                    }
                                    Row {
                                        spacing: 5
                                        Rectangle { width: 12; height: 2; anchors.verticalCenter: parent.verticalCenter; color: Theme.accent; opacity: 0.7 }
                                        Text { textFormat: Text.PlainText; text: "Budget " + backend.dailyBudgetLabel; color: Theme.textSecondary; font.family: Theme.fontFamily; font.pixelSize: Math.round(11 * Theme.fontScale) }
                                    }
                                }
                            }

                            DailyBarChart {
                                Layout.fillWidth: true
                                Layout.fillHeight: true
                                points: backend.chartPoints
                                dailyBudgetGb: backend.dailyBudgetGb
                                selectedIso: backend.selectedDayIso
                                onDayClicked: (isoDate) => backend.selectDay(isoDate)
                            }
                        }
                    }

                    // TABELLA CONSUMI GIORNALIERI RAGGRUPPATI
                    Item {
                        visible: backend.hasData
                        Layout.fillWidth: true
                        Layout.fillHeight: true
                        RaisedSurface { anchors.fill: parent; cornerRadius: Theme.radiusXL }

                        ColumnLayout {
                            anchors.fill: parent
                            anchors.margins: 18
                            spacing: 10

                            RowLayout {
                                Layout.fillWidth: true
                                spacing: 8

                                Column {
                                    spacing: 1
                                    Text {
                                        textFormat: Text.PlainText
                                        text: "DETTAGLIO GIORNALIERO"
                                        color: Theme.textMuted
                                        font.family: Theme.fontFamily
                                        font.pixelSize: Math.round(10 * Theme.fontScale)
                                        font.bold: true
                                        font.letterSpacing: 1.2
                                    }
                                    Text {
                                        textFormat: Text.PlainText
                                        text: backend.periodMetaText
                                        color: Theme.textSecondary
                                        font.family: Theme.fontFamily
                                        font.pixelSize: Math.round(12 * Theme.fontScale)
                                    }
                                }

                                Item { Layout.fillWidth: true }

                                NeuButton {
                                    Layout.preferredHeight: 32
                                    label: "Recenti"
                                    textSize: 11
                                    selected: backend.sortMode === "date_desc"
                                    onClicked: backend.setSortMode("date_desc")
                                }
                                NeuButton {
                                    Layout.preferredHeight: 32
                                    label: "Cronologico"
                                    textSize: 11
                                    selected: backend.sortMode === "date_asc"
                                    onClicked: backend.setSortMode("date_asc")
                                }
                                NeuButton {
                                    Layout.preferredHeight: 32
                                    label: "Più alti"
                                    textSize: 11
                                    selected: backend.sortMode === "usage_desc"
                                    onClicked: backend.setSortMode("usage_desc")
                                }
                                NeuButton {
                                    Layout.preferredHeight: 32
                                    label: backend.hideZeroDays ? "Mostra 0 GB" : "Solo attivi"
                                    textSize: 11
                                    selected: backend.hideZeroDays
                                    onClicked: backend.setHideZeroDays(!backend.hideZeroDays)
                                }
                            }

                            ListView {
                                id: dailyListView
                                Layout.fillWidth: true
                                Layout.fillHeight: true
                                clip: true
                                spacing: 6
                                boundsBehavior: Flickable.StopAtBounds
                                model: backend.dailyModel

                                delegate: Item {
                                    id: rowItem
                                    required property string isoDate
                                    required property string dateLabel
                                    required property string formattedVolume
                                    required property string blocksLabel
                                    required property string timeSpan
                                    required property real ratio
                                    required property bool isToday
                                    required property bool isPeak
                                    required property bool overBudget

                                    readonly property bool rowSelected: backend.selectedDayIso === isoDate

                                    width: ListView.view.width
                                    height: 46

                                    InsetSurface {
                                        anchors.fill: parent
                                        cornerRadius: Theme.radiusSM
                                        depth: 4.5
                                        selected: rowItem.rowSelected
                                        active: rowHover.hovered || rowItem.isToday
                                    }

                                    RowLayout {
                                        anchors.fill: parent
                                        anchors.leftMargin: 14
                                        anchors.rightMargin: 14
                                        spacing: 12

                                        // Data + badge oggi/picco
                                        RowLayout {
                                            Layout.preferredWidth: 168
                                            spacing: 6
                                            Text {
                                                textFormat: Text.PlainText
                                                text: rowItem.dateLabel
                                                color: rowItem.isToday || rowItem.rowSelected ? Theme.accent : Theme.textPrimary
                                                font.family: Theme.fontFamily
                                                font.pixelSize: Math.round(12.5 * Theme.fontScale)
                                                font.weight: (rowItem.isToday || rowItem.rowSelected) ? Font.DemiBold : Font.Normal
                                            }
                                            Rectangle {
                                                visible: rowItem.isPeak
                                                width: 6; height: 6; radius: 3
                                                color: Theme.danger
                                            }
                                        }

                                        // Barra orizzontale proporzionale
                                        Item {
                                            Layout.fillWidth: true
                                            Layout.preferredHeight: 10
                                            Rectangle {
                                                anchors.fill: parent
                                                radius: 5
                                                color: Qt.rgba(0, 0, 0, 0.45)
                                            }
                                            Rectangle {
                                                width: Math.max(rowItem.ratio > 0 ? 6 : 0, parent.width * rowItem.ratio)
                                                height: parent.height
                                                radius: 5
                                                color: rowItem.overBudget ? Theme.danger : Theme.accent
                                                Behavior on width { NumberAnimation { duration: 220; easing.type: Easing.OutCubic } }
                                            }
                                        }

                                        // Numero blocchi TIM accorpati
                                        Text {
                                            Layout.preferredWidth: 94
                                            horizontalAlignment: Text.AlignRight
                                            textFormat: Text.PlainText
                                            text: rowItem.blocksLabel
                                            color: Theme.textMuted
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(11 * Theme.fontScale)
                                        }

                                        // Consumo totale giornata
                                        Text {
                                            Layout.preferredWidth: 82
                                            horizontalAlignment: Text.AlignRight
                                            textFormat: Text.PlainText
                                            text: rowItem.formattedVolume
                                            color: rowItem.ratio > 0
                                                ? (rowItem.overBudget ? Theme.danger : Theme.textPrimary)
                                                : Theme.textMuted
                                            font.family: Theme.fontFamily
                                            font.pixelSize: Math.round(13 * Theme.fontScale)
                                            font.bold: rowItem.ratio > 0
                                        }
                                    }

                                    HoverHandler { id: rowHover }
                                    TapHandler {
                                        cursorShape: Qt.PointingHandCursor
                                        onTapped: backend.selectDay(rowItem.isoDate)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    // --- MODALE IMPOSTAZIONI ---
    SettingsDialog {
        anchors.fill: parent
        visible: root.settingsOpen
        onCloseRequested: root.settingsOpen = false
    }

    // --- TOAST NOTIFICHE ---
    Toast {
        id: toast
        anchors.right: parent.right
        anchors.bottom: parent.bottom
        anchors.rightMargin: 22
        anchors.bottomMargin: 22
        z: 20
    }
}
