<img src="assets/icons/dashboard-tim.svg" width="64" height="64" alt="Dashboard TIM">

# Dashboard TIM

Applicazione desktop nativa **Rust** (`iced` + `tiny-skia`) con interfaccia Dark Neumorphism per monitorare i consumi reali della propria linea mobile **TIM** con offerte *"Giga Illimitati"* (soglia di uso lecito **600 GB/mese**).

## Perché esiste

La sezione *Movimenti → Traffico* di MyTIM registra il traffico dati in blocchi da **192 MB** invece di raggrupparlo per giornata, rendendo scomodo capire quanto si è consumato al giorno o quanto manca ai 600 GB nel proprio ciclo mensile.

Dashboard TIM:
- Si collega al tuo account **MyTIM** guidando Chromium di sistema via **Chrome DevTools Protocol (CDP)** con profilo persistente (nessuna password salvata dall'app; eventuali CAPTCHA/OTP vengono gestiti normalmente nel browser).
- Scarica automaticamente i movimenti dati reali (`PROF16` periodo più recente, `PROF17` mese scorso, `PROF18` due mesi fa) e li archivia in un database SQLite locale per conservare lo storico anche oltre i 3 mesi.
- Raggruppa tutti i blocchi da 192 MB **giorno per giorno**.
- Mostra subito **quanti GB restano sui 600 GB**, la media giornaliera, il margine giornaliero sui giorni rimanenti, la proiezione a fine ciclo e il giorno di picco. Media, margine e proiezione contano solo i giorni coperti dall'ultima sincronizzazione.
- Supporta il **ciclo mensile basato sul giorno di rinnovo** (es. `15 Nov – 14 Dic`) oltre a qualsiasi **intervallo personalizzato (`Dal` → `Al`)** ed esportazione in **CSV**.
- Il giorno di rinnovo si può rilevare dai rinnovi MyTIM oppure impostare a mano: se la linea e l'offerta dati si rinnovano in giorni diversi, imposta quello dell'offerta dati e spegni il rilevamento automatico.

## Installazione e avvio

Requisiti di build: toolchain Rust (`cargo`/`rustc`), `sqlite3` di sistema, font `Noto Sans` e `chromium` (o `google-chrome`) per l'accesso interattivo MyTIM.

```bash
./install.sh
dashboard-tim
```

## Architettura

- `crates/dashboard-tim-core`: dominio puro (modelli, parser volumi, cicli mensili, KPI, payload MyTIM, export CSV)
- `crates/dashboard-tim-infra`: SQLite, impostazioni e sessione su file, client HTTP `reqwest`, accesso via Chromium CDP, sincronizzazione
- `crates/dashboard-tim-ui`: interfaccia Dark Neumorphism nativa (`iced` + `tiny-skia` + `rust-suite-common`)

## Percorsi dati (XDG)

- Impostazioni: `~/.config/dashboard-tim/settings.json`
- Database SQLite, copie di sicurezza (`backups/`), export CSV e profilo browser: `~/.local/share/dashboard-tim/`
- Token di sessione e log (`app.log`): `~/.local/state/dashboard-tim/`

"Svuota archivio" salva sempre una copia in `backups/` prima di cancellare.

## Test

```bash
cargo test --workspace
# login con Chromium vero contro un finto MyTIM locale
cargo test -p dashboard-tim-infra --test browser_login -- --ignored
```

## Scorciatoie

- `Ctrl+R`: aggiorna i consumi da MyTIM
- `Ctrl+E`: esporta in CSV il periodo visualizzato
- `Ctrl+,`: apre/chiude le impostazioni
- `Ctrl+Q`: chiude l'applicazione
- `Esc`: chiude la modale impostazioni

## Licenza

GPL-3.0-or-later, vedi [LICENSE](LICENSE).
