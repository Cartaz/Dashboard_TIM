import QtQuick
import QtQuick.Layouts
import "."

ModalSurface {
    id: root
    eyebrow: "Preferenze"
    title: "Impostazioni Dashboard TIM"
    modalWidth: 590
    modalHeight: 620

    property real draftFontScale: backend.fontScaleFactor
    property bool draftAutoRenewal: backend.autoDetectRenewalDay
    property bool draftSyncHistory: backend.syncHistoryMonths

    function loadFromBackend() {
        limitInput.text = String(backend.monthlyLimitGb)
        renewalInput.text = String(backend.renewalDay)
        draftAutoRenewal = backend.autoDetectRenewalDay
        draftSyncHistory = backend.syncHistoryMonths
        draftFontScale = backend.fontScaleFactor
    }

    onVisibleChanged: {
        if (visible) loadFromBackend()
    }

    ColumnLayout {
        anchors.fill: parent
        spacing: 14

        Flickable {
            Layout.fillWidth: true
            Layout.fillHeight: true
            contentWidth: width
            contentHeight: formCol.implicitHeight
            clip: true
            boundsBehavior: Flickable.StopAtBounds

            ColumnLayout {
                id: formCol
                width: parent.width
                spacing: 14

                // Soglia e giorno di rinnovo
                InsetSurface {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 102
                    cornerRadius: Theme.radiusMD
                    depth: 5.5

                    RowLayout {
                        anchors.fill: parent
                        anchors.margins: 16
                        spacing: 16

                        ColumnLayout {
                            Layout.fillWidth: true
                            spacing: 6
                            Text {
                                textFormat: Text.PlainText
                                text: "SOGLIA MENSILE (GB)"
                                color: Theme.textMuted
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(10 * Theme.fontScale)
                                font.bold: true
                                font.letterSpacing: 1.0
                            }
                            NeuTextField {
                                id: limitInput
                                Layout.fillWidth: true
                                placeholderText: "600"
                                label: "Soglia mensile in GB"
                            }
                        }

                        ColumnLayout {
                            Layout.fillWidth: true
                            spacing: 6
                            Text {
                                textFormat: Text.PlainText
                                text: "GIORNO RINNOVO (1–31)"
                                color: Theme.textMuted
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(10 * Theme.fontScale)
                                font.bold: true
                                font.letterSpacing: 1.0
                            }
                            NeuTextField {
                                id: renewalInput
                                Layout.fillWidth: true
                                placeholderText: "15"
                                label: "Giorno del mese in cui si rinnova l'offerta"
                            }
                        }
                    }
                }

                // Toggle opzioni
                InsetSurface {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 118
                    cornerRadius: Theme.radiusMD
                    depth: 5.5

                    ColumnLayout {
                        anchors.fill: parent
                        anchors.margins: 16
                        spacing: 14

                        RowLayout {
                            Layout.fillWidth: true
                            Column {
                                Layout.fillWidth: true
                                spacing: 2
                                Text {
                                    textFormat: Text.PlainText
                                    text: "Rileva automaticamente il giorno di rinnovo"
                                    color: Theme.textPrimary
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(13 * Theme.fontScale)
                                    font.weight: Font.Medium
                                }
                                Text {
                                    textFormat: Text.PlainText
                                    text: "Usa i rinnovi offerta trovati su MyTIM per allineare il ciclo."
                                    color: Theme.textSecondary
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(11 * Theme.fontScale)
                                }
                            }
                            NeuToggle {
                                checked: root.draftAutoRenewal
                                accessibleName: "Rileva automaticamente il giorno di rinnovo"
                                onToggled: (v) => root.draftAutoRenewal = v
                            }
                        }

                        Rectangle { Layout.fillWidth: true; height: 1; color: Theme.line }

                        RowLayout {
                            Layout.fillWidth: true
                            Column {
                                Layout.fillWidth: true
                                spacing: 2
                                Text {
                                    textFormat: Text.PlainText
                                    text: "Sincronizza anche i 2 mesi precedenti"
                                    color: Theme.textPrimary
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(13 * Theme.fontScale)
                                    font.weight: Font.Medium
                                }
                                Text {
                                    textFormat: Text.PlainText
                                    text: "Scarica PROF16, PROF17 e PROF18 per coprire cicli a cavallo di più mesi."
                                    color: Theme.textSecondary
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(11 * Theme.fontScale)
                                }
                            }
                            NeuToggle {
                                checked: root.draftSyncHistory
                                accessibleName: "Sincronizza anche i 2 mesi precedenti"
                                onToggled: (v) => root.draftSyncHistory = v
                            }
                        }
                    }
                }

                // Scala caratteri
                InsetSurface {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 68
                    cornerRadius: Theme.radiusMD
                    depth: 5.5

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 16
                        anchors.rightMargin: 16
                        spacing: 10

                        Column {
                            Layout.fillWidth: true
                            spacing: 2
                            Text {
                                textFormat: Text.PlainText
                                text: "Dimensione testo interfaccia"
                                color: Theme.textPrimary
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(13 * Theme.fontScale)
                                font.weight: Font.Medium
                            }
                            Text {
                                textFormat: Text.PlainText
                                text: Math.round(root.draftFontScale * 100) + "%"
                                color: Theme.accent
                                font.family: Theme.fontFamily
                                font.pixelSize: Math.round(11 * Theme.fontScale)
                                font.bold: true
                            }
                        }

                        NeuButton {
                            Layout.preferredWidth: 36; Layout.preferredHeight: 34
                            label: "−"
                            onClicked: root.draftFontScale = Math.max(0.85, Math.round((root.draftFontScale - 0.05) * 100) / 100)
                        }
                        NeuButton {
                            Layout.preferredWidth: 56; Layout.preferredHeight: 34
                            label: "100%"
                            textSize: 11
                            onClicked: root.draftFontScale = 1.0
                        }
                        NeuButton {
                            Layout.preferredWidth: 36; Layout.preferredHeight: 34
                            label: "+"
                            onClicked: root.draftFontScale = Math.min(1.35, Math.round((root.draftFontScale + 0.05) * 100) / 100)
                        }
                    }
                }

                // Selezione SIM se più di una
                InsetSurface {
                    visible: backend.simLines.length > 1
                    Layout.fillWidth: true
                    Layout.preferredHeight: 74
                    cornerRadius: Theme.radiusMD
                    depth: 5.5

                    RowLayout {
                        anchors.fill: parent
                        anchors.leftMargin: 16
                        anchors.rightMargin: 16
                        spacing: 8
                        Text {
                            textFormat: Text.PlainText
                            text: "LINEA ATTIVA"
                            color: Theme.textMuted
                            font.family: Theme.fontFamily
                            font.pixelSize: Math.round(10 * Theme.fontScale)
                            font.bold: true
                            font.letterSpacing: 1.0
                        }
                        Item { Layout.fillWidth: true }
                        Repeater {
                            model: backend.simLines
                            NeuButton {
                                required property var modelData
                                Layout.preferredHeight: 34
                                label: modelData.label
                                selected: modelData.msisdn === backend.activeMsisdn
                                textSize: 12
                                onClicked: backend.selectSimLine(modelData.msisdn)
                            }
                        }
                    }
                }

                // Gestione account MyTIM
                InsetSurface {
                    Layout.fillWidth: true
                    Layout.preferredHeight: 112
                    cornerRadius: Theme.radiusMD
                    depth: 5.5

                    ColumnLayout {
                        anchors.fill: parent
                        anchors.margins: 16
                        spacing: 10

                        RowLayout {
                            Layout.fillWidth: true
                            Column {
                                Layout.fillWidth: true
                                spacing: 2
                                Text {
                                    textFormat: Text.PlainText
                                    text: "ACCOUNT MYTIM"
                                    color: Theme.textMuted
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(10 * Theme.fontScale)
                                    font.bold: true
                                    font.letterSpacing: 1.0
                                }
                                Text {
                                    textFormat: Text.PlainText
                                    text: backend.activeMsisdnFormatted + (backend.hasSession ? " · Sessione salvata" : " · Accesso richiesto")
                                    color: Theme.textSecondary
                                    font.family: Theme.fontFamily
                                    font.pixelSize: Math.round(12 * Theme.fontScale)
                                }
                            }
                        }

                        RowLayout {
                            Layout.fillWidth: true
                            spacing: 10
                            NeuButton {
                                Layout.fillWidth: true
                                Layout.preferredHeight: 36
                                label: "Riconnetti MyTIM"
                                accent: true
                                enabled: !backend.syncing
                                onClicked: {
                                    root.closeRequested()
                                    backend.loginAndSync()
                                }
                            }
                            NeuButton {
                                Layout.fillWidth: true
                                Layout.preferredHeight: 36
                                label: "Scollega sessione"
                                enabled: !backend.syncing
                                onClicked: backend.disconnectAccount(false)
                            }
                            NeuButton {
                                Layout.fillWidth: true
                                Layout.preferredHeight: 36
                                label: "Svuota archivio"
                                danger: true
                                enabled: !backend.syncing
                                onClicked: backend.disconnectAccount(true)
                            }
                        }
                    }
                }
            }
        }

        // Barra pulsanti salvataggio
        RowLayout {
            Layout.fillWidth: true
            spacing: 12
            Item { Layout.fillWidth: true }
            NeuButton {
                Layout.preferredWidth: 112
                Layout.preferredHeight: 40
                label: "Annulla"
                onClicked: root.closeRequested()
            }
            NeuButton {
                Layout.preferredWidth: 132
                Layout.preferredHeight: 40
                label: "Salva"
                accent: true
                onClicked: {
                    const parsedLimit = parseFloat(limitInput.text.replace(",", "."))
                    const parsedRenewal = parseInt(renewalInput.text, 10)
                    const finalLimit = isNaN(parsedLimit) ? backend.monthlyLimitGb : parsedLimit
                    const finalRenewal = isNaN(parsedRenewal) ? backend.renewalDay : parsedRenewal
                    backend.savePreferences(
                        finalLimit,
                        finalRenewal,
                        root.draftAutoRenewal,
                        root.draftSyncHistory,
                        root.draftFontScale
                    )
                    root.closeRequested()
                }
            }
        }
    }
}
