<img src="assets/icons/dashboard-tim.svg" width="64" height="64" alt="Dashboard TIM">

# Dashboard TIM

Applicazione desktop nativa **Rust** (`iced` + `tiny-skia`) con interfaccia Dark Neumorphism per monitorare i consumi reali della propria linea mobile **TIM** con offerte *"Giga Illimitati"* (soglia di uso lecito **600 GB/mese**).

## Perché esiste

La sezione *Movimenti → Traffico* di MyTIM registra il traffico dati in blocchi da **192 MB** invece di raggrupparlo per giornata, rendendo scomodo capire quanto si è consumato al giorno o quanto manca ai 600 GB nel proprio ciclo mensile.

Dashboard TIM:
- Si collega al tuo account **MyTIM** guidando Chromium di sistema via **Chrome DevTools Protocol (CDP)** con profilo persistente (nessuna password salvata dall'app; eventuali CAPTCHA/OTP vengono gestiti normalmente nel browser; zero Python/Playwright).
- Scarica automaticamente i movimenti dati reali (`PROF16` ultimi 30 giorni, `PROF17` mese scorso, `PROF18` due mesi fa) e li archivia in un database SQLite locale per conservare lo storico anche oltre i 3 mesi.
- Raggruppa tutti i blocchi da 192 MB **giorno per giorno**.
- Mostra subito **quanti GB restano sui 600 GB**, la media giornaliera, il margine giornaliero sui giorni rimanenti, la proiezione a fine ciclo e il giorno di picco.
- Supporta il **ciclo mensile basato sul giorno di rinnovo** (rilevato automaticamente dai rinnovi offerta TIM o personalizzabile, es. `15 Nov – 14 Dic`) oltre a qualsiasi **intervallo personalizzato (`Dal` → `Al`)** ed esportazione atomica in **CSV**.

## Installazione e avvio

Requisiti di build: toolchain Rust (`cargo`/`rustc`), `sqlite3` di sistema, font `Noto Sans` e `chromium` (o `google-chrome`) per l'accesso interattivo MyTIM.

```bash
chmod +x install.sh
./install.sh
dashboard-tim
```

## Architettura

- `crates/dashboard-tim-core`: dominio puro (modelli, parser volumi, cicli mensili, KPI, payload MyTIM, export CSV)
- `crates/dashboard-tim-infra`: persistenza SQLite compatibile, impostazioni/sessione atomiche XDG, client HTTP `reqwest`, auth Chromium CDP
- `crates/dashboard-tim-ui`: interfaccia Dark Neumorphism nativa (`iced` + `tiny-skia` + `rust-suite-common`)

## Percorsi dati (XDG)

- Impostazioni: `~/.config/dashboard-tim/settings.json`
- Database SQLite, export CSV e profilo browser: `~/.local/share/dashboard-tim/`
- Sessione token e log: `~/.local/state/dashboard-tim/`

## Scorciatoie

- `Ctrl+R`: aggiorna i consumi da MyTIM
- `Ctrl+E`: esporta in CSV il periodo visualizzato
- `Ctrl+,`: apre/chiude le impostazioni
- `Ctrl+Q`: chiude l'applicazione
- `Esc`: chiude la modale impostazioni
