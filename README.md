# Dashboard TIM

App Android nativa (**Kotlin + Jetpack Compose + Home Screen Widget**) per tenere d'occhio i Giga rimanenti della propria linea TIM, pensata per Pixel e dispositivi Android 8.0+ (API 26–35).

## Funzionalità

- **Widget Home Screen ridimensionabile** (Pixel Launcher / Android 12+ responsive):
  - **Compatto (2×2)**: gauge ad arco 260° con i GB rimanenti, percentuale, periodo ciclo e pulsante aggiorna.
  - **Medio (4×2, predefinito)**: gauge ad arco + GB rimasti sulla soglia (`GB / 600 GB`), margine giornaliero, proiezione fine ciclo, media giornaliera, stato sincronizzazione e pulsante aggiorna in un tocco.
  - **Grande (4×3 / 4×4)**: tutto il riepilogo + grafico a barre degli ultimi 14 giorni con linea tratteggiata del budget giornaliero.
- **Accesso MyTIM sicuro via WebView interna**:
  - Nessuna password viene salvata dall'app.
  - Gestisce normalmente OTP, CAPTCHA e gestore password di Android.
  - Token di sessione e refresh token OAuth salvati cifrati con **Android Keystore (AES-256-GCM)**.
  - L'app esegue lo stesso flusso OAuth2 PKCE di mytim.tim.it ma tiene il refresh token che il sito scarta: la sessione si rinnova con una sola chiamata HTTP, senza riaprire MyTIM.
  - Se il refresh token è scaduto prova il rinnovo SSO in background; la schermata di accesso compare solo quando MyTIM richiede davvero le credenziali ("Ricordami" viene spuntato automaticamente).
- **Sincronizzazione automatica in background (`WorkManager`)**:
  - Aggiorna consumi e widget automaticamente (ogni 3, 6, 12 o 24 ore, configurabile).
- **Archivio SQLite locale** (`usage.db`): backup e ripristino dalle impostazioni (compatibile con i database della vecchia versione desktop); export CSV dall'header della dashboard.
- **Interfaccia Dark Neumorphism** edge-to-edge a 120Hz con tutti i preset (`Ciclo attivo`, `Ciclo prec.`, `Ultimi 30 gg`, `Mese corr.`, `Mese scorso`, intervallo personalizzato `Dal – Al`), grafico giornaliero interattivo, filtro/ordinamento ed export CSV.

## Build e installazione

Richiede **JDK 17+** (consigliato JDK 17–21) e Android SDK (API 35).

```bash
./gradlew testDebugUnitTest
./gradlew assembleRelease
```

L'APK pronto da installare viene generato in (`assembleRelease` firma di default con il debug keystore per sideload personale):
- `app/build/outputs/apk/release/app-release.apk`
- `app/build/outputs/apk/debug/app-debug.apk`

Per installare direttamente sul Pixel collegato via USB (con Debug USB attivo):

```bash
adb install -r app/build/outputs/apk/release/app-release.apk
```
