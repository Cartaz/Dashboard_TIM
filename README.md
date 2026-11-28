<img src="assets/icons/dashboard-tim.svg" width="64" height="64" alt="Dashboard TIM">

# Dashboard TIM

Applicazione desktop Python + Qt6/QML con interfaccia neumorfica scura per monitorare i consumi reali della propria linea mobile **TIM** con offerte *"Giga Illimitati"* (soglia di uso lecito **600 GB/mese**).

## Perché esiste

La sezione *Movimenti → Traffico* di MyTIM registra il traffico dati in blocchi da **192 MB** invece di raggrupparlo per giornata, rendendo scomodo capire quanto si è consumato al giorno o quanto manca ai 600 GB nel proprio ciclo mensile.

Dashboard TIM:
- Si collega al tuo account **MyTIM** tramite browser Chromium con profilo persistente (nessuna password salvata dall'app; eventuali CAPTCHA/OTP vengono gestiti normalmente nel browser).
- Scarica automaticamente i movimenti dati reali (`PROF16` ultimi 30 giorni, `PROF17` mese scorso, `PROF18` due mesi fa) e li archivia in un database SQLite locale per conservare lo storico anche oltre i 3 mesi.
- Raggruppa tutti i blocchi da 192 MB **giorno per giorno**.
- Mostra subito **quanti GB restano sui 600 GB**, la media giornaliera, il margine giornaliero sui giorni rimanenti, la proiezione a fine ciclo e il giorno di picco.
- Supporta il **ciclo mensile basato sul giorno di rinnovo** (rilevato automaticamente dai rinnovi offerta TIM o personalizzabile, es. `15 Nov – 14 Dic`) oltre a qualsiasi **intervallo personalizzato (`Dal` → `Al`)** ed esportazione in **CSV**.

## Installazione e avvio

```bash
chmod +x install.sh
./install.sh
.venv/bin/python main.py
```

## Percorsi dati (XDG)

- Impostazioni: `~/.config/dashboard-tim/settings.json`
- Database SQLite e profilo browser: `~/.local/share/dashboard-tim/`
- Sessione token e log: `~/.local/state/dashboard-tim/`

## Scorciatoie

- `Ctrl+R`: aggiorna i consumi da MyTIM
- `Ctrl+E`: esporta in CSV il periodo visualizzato
- `Ctrl+,`: apre le impostazioni
- `Ctrl+Q`: chiude l'applicazione
