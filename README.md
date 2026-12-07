# FotoFinish — fotofinish su telefono/tablet Android

Sistema fotofinish a striscia (slit-scan, come FinishLynx) per Android, con video normale in parallelo,
collegamento fra due dispositivi con base temporale comune e strumento PC per il riversaggio.

**Stato:** prima versione. Il codice Android **non è stato compilato né provato su un dispositivo**
(nell'ambiente di sviluppo non c'è l'Android SDK): aspettati qualche correzione al primo build.
Lo strumento PC è stato provato su sessioni simulate (`pc_tool/demo_session.py`).

## Come funziona

- **Striscia fotofinish:** da ogni frame dell'ImageAnalysis di CameraX viene letta una sola colonna di pixel,
  la linea rossa che trascini a schermo sul traguardo. Le colonne, affiancate nel tempo, formano l'immagine
  d'arrivo: l'asse orizzontale è il tempo, ogni colonna ha il suo timestamp del sensore.
- **Video normale** registrato in parallelo (CameraX VideoCapture), per rivedere al rallentatore e leggere i pettorali.
- **Due dispositivi:** collegamento TCP su hotspot/Wi-Fi. Il telefono HOST è il master del tempo; il CLIENT misura
  l'offset del proprio orologio con 30 ping stile NTP (tiene il campione con RTT minimo). REC/STOP e START
  si propagano da un telefono all'altro; ogni telefono salva i propri tempi nel suo orologio locale più l'offset.
- **Start:** pulsante, oppure rilevamento dello sparo/beep dal microfono (precisione ~10-30 ms, correggibile).
- **Revisione** (sul telefono o sul PC): striscia con zoom, righello temporale, cursore frame per frame,
  marcatura degli arrivi con pettorale, esportazione CSV.

## Build (Android)

1. Apri la cartella `FotoFinish` con Android Studio (Koala o più recente). Il wrapper Gradle viene generato da lui.
2. Sync Gradle, collega il telefono (debug USB), Run.
3. Concedi permessi camera e microfono.

Requisiti: Android 7.0+ (minSdk 24). Per fps alti serve un telefono che li supporti.

## Uso

1. **Singolo telefono:** Home → scegli gli fps → *Apri camera / registra*. Metti il telefono sul treppiede,
   trascina la linea rossa sul traguardo (fai prova con un passaggio), REC, START allo sparo (o attiva "Start da sparo/beep").
   STOP apre la revisione.
2. **Due telefoni:** attiva l'hotspot sul telefono A. Collega B all'hotspot. Su A premi **HOST**, su B **CLIENT**
   (lascia vuoto l'IP: usa il gateway dell'hotspot, poi la ricerca automatica). In Home compare "Orologi sincronizzati
   (RTT ...)". Da qui REC/STOP/START su uno dei due valgono per entrambi.
   Se è B a creare l'hotspot, scrivi a mano l'IP dell'host nel campo (compare su A dopo HOST).
3. **Rivedere i due video insieme:** nella revisione del telefono principale, *Scarica angolazione dall'altro telefono*;
   le due viste video seguono il cursore sullo stesso istante.
4. **PC:** vedi sotto.

### Ruoli: FOTOFINISH e SOLO VIDEO

In Home, sezione **Ruolo di questo dispositivo**, ogni telefono sceglie cosa fa:

- **FOTOFINISH (striscia + video):** il telefono sulla linea d'arrivo. Registra la striscia e un video 720p.
- **SOLO VIDEO (altra angolazione):** nessuna striscia e nessuna linea rossa. Registra solo il video Full HD
  (se il telefono lo permette), pensato per leggere i pettorali da dietro o da un'altra prospettiva.

REC/STOP e START partono da un solo telefono e valgono per tutti i dispositivi collegati. Il ruolo è scelto
su ciascun telefono prima di premere REC. Il collegamento è oggi fra **due** dispositivi (host + client).

Dopo STOP, sul telefono FOTOFINISH premi *Scarica angolazione dall'altro telefono* in revisione: il video dell'altro
telefono segue il cursore sullo stesso istante. Il telefono SOLO VIDEO, dopo STOP, mostra il proprio video.

### Comporre i video in un unico filmato (PC, richiede ffmpeg)

```
python pc_tool/photofinish_pc.py compose arrivo.mp4 sessioni/<id_fotofinish> sessioni/<id_video> --from 118 --dur 8 --slow 4
```
- Il tempo 0 è lo START della **prima** sessione indicata; `--from` è in secondi rispetto allo START, `--dur` la
  durata della finestra, `--slow 4` rallenta di 4 volte. Fino a 4 sessioni, affiancate (2-3 in riga, 4 in griglia 2x2).
- Se un video inizia dopo la finestra scelta, resta nero fino al suo inizio.
- Se i video non combaciano, correggi la sincronia in revisione sul telefono (tasti ±10/±100 ms) e riscarica la sessione:
  la correzione `video_offset_ms` è salvata in `meta.json` e il comando `compose` la usa.

## PC

```
pip install -r pc_tool/requirements.txt
python pc_tool/photofinish_pc.py fetch 192.168.43.1 --out sessioni     # scarica le sessioni dal telefono (server porta 8080)
python pc_tool/photofinish_pc.py view sessioni/<id_host> sessioni/<id_client>
```
Tasti: ← → frame (Maiusc = 10), + − zoom (anche rotellina), clic/trascina, A aggiungi arrivo, D elimina (l'arrivo
selezionato nell'elenco a destra, altrimenti l'ultimo), E salva, V mostra i fotogrammi video (richiede opencv-python).
Con due sessioni la seconda striscia è riallineata sulla base temporale della prima. Arrivi e corsie si salvano da soli.

### Corsie (gare in pista)

Nel visualizzatore PC, sulla striscia FOTOFINISH:
1. Premi **L** (modo corsie) e clicca i **confini** delle corsie sull'asse verticale della striscia: N corsie = N+1 linee
   (anche i due bordi esterni). Clic destro vicino a una linea la toglie; **K** le cancella tutte; **L** esce dal modo corsie.
   La corsia 1 è la più in alto; **R** inverte la numerazione.
2. Premi **B** e scrivi i pettorali per corsia della batteria: `1=101, 2=87, 3=255, 4=42`.
3. Per ogni arrivo: clicca sulla striscia **nel punto in cui il corpo dell'atleta supera la linea** (il clic fissa istante e
   quota verticale), poi **A**. Il programma ricava la corsia dalla quota e propone il pettorale dalla tabella.
   Se il clic cade fuori dalle linee non c'è corsia e il pettorale va scritto a mano.
4. L'elenco a destra mostra posizione, tempo, corsia e pettorale. Le corsie sono in `lanes.json`, gli arrivi in `results.csv`
   (`place,bib,col,time_s,lane,y`).

Se cambi linee, tabella o numerazione, la corsia e il pettorale presi dalla tabella si aggiornano; quelli scritti a mano restano.
Le linee valgono per tutta la sessione: per una nuova batteria con gli stessi punti di ripresa copia `lanes.json`
nella nuova cartella e cambia solo la tabella dei pettorali con **B**.

### Riconoscimento pettorali (PC, richiede EasyOCR)

```
pip install easyocr opencv-python
python pc_tool/photofinish_pc.py bibs sessioni/<id_fotofinish> sessioni/<id_video> --axis y --line 0.7
```
Prima marca gli arrivi nel visualizzatore (o sul telefono). Il comando legge i fotogrammi del video dell'altra angolazione
in una finestra di ±2 s attorno a ogni arrivo, riconosce i numeri, stima l'istante in cui ogni pettorale supera il traguardo
e lo abbina all'arrivo più vicino mantenendo l'ordine. Risultati: `bibs.json` (suggerimenti, che il visualizzatore propone
nella finestra di ogni arrivo) e `classifica.csv` (`place,time_s,bib,lane,bib_ocr,conf,nota`).

- **`--axis` e `--line`:** il traguardo nel fotogramma del video. `--axis y --line 0.7` = linea orizzontale al 70% dell'altezza
  (atleti che arrivano verso la camera o si allontanano); `--axis x` per una ripresa laterale. Se la camera è inclinata,
  il risultato peggiora: fai una prova e controlla `cross_t` in `bibs.json`.
- **`--valid elenco.txt`:** elenco dei pettorali in gara (anche quelli della tabella corsie): le letture sbagliate di una sola
  cifra vengono corrette se il candidato è unico.
- **Priorità:** il pettorale scritto a mano o preso dalla tabella corsie prevale sull'OCR; se differiscono, la riga è segnalata.
- **`nota`:** "arrivi vicini: ordine da controllare" compare quando due arrivi (o due passaggi) sono a meno di 0,35 s. L'OCR da solo
  non può risolvere questi casi (la stima dal video ha un errore di qualche decimo di secondo): in pista usa le corsie, su strada
  controlla a mano nel video.
- **Velocità:** EasyOCR su CPU impiega circa 0,5-2 s per fotogramma. Con `--step 0.3` o `--window 1.5` si va più veloci
  e con `--gpu` si usa la scheda video, se c'è. Al primo avvio scarica i modelli (serve Internet).

## Formato sessione (cartella `sessions/<id>`)

| File | Contenuto |
|---|---|
| `meta.json` | id, device, role, mode (fotofinish/video), height_px, columns, fps, clock_offset_ns (master − locale), start_local_ns, video_start_local_ns, video_offset_ms, has_video, ts_source, line_x_frac |
| `slit.raw` | colonne RGB una dopo l'altra, `height_px*3` byte ciascuna |
| `slit_ts.bin` | int64 **big-endian**, timestamp in ns (orologio locale = elapsedRealtime) di ogni colonna |
| `video.mp4` | video normale |
| `results.csv` | `place,bib,col,time_s` |

Tempo master di una colonna = `ts + clock_offset_ns`. Tempo relativo allo start = `ts − start_local_ns`.

## Limiti da conoscere

- **Precisione:** la risoluzione temporale è 1/fps (60 fps ≈ 16,7 ms; 120 fps ≈ 8,3 ms). Con CameraX gli fps alti
  dipendono dal telefono; il valore reale misurato è nei metadati. **Non sono tempi omologati** come quelli di un
  fotofinish professionale.
- **Fps oltre 60-120:** CameraX non supporta le sessioni ad alta velocità Camera2 insieme all'analisi. Per 240 fps
  servirebbe un ramo Camera2 dedicato (solo striscia, senza video).
- **Sincronia video:** l'inizio del video ha un'incertezza di ~100-200 ms rispetto alla striscia. Si corregge in
  revisione con i tasti ±10/±100 ms, e la correzione si salva. I tempi ufficiali vengono sempre dalla striscia, non dal video.
- **Combinazione di casi d'uso:** se il telefono non regge Preview + analisi + video insieme, l'app ripiega su sola striscia
  (la riga di stato nella schermata di registrazione lo dice).
- **Esposizione:** al chiuso o con poca luce l'otturatore si allunga e gli atleti risultano mossi. Conviene luce forte
  o regolare l'esposizione a mano (non ancora implementato).
- **Direzione di corsa:** la striscia non è specchiata; se gli atleti arrivano da sinistra appariranno al contrario
  rispetto alla vista normale (è il comportamento standard dello slit-scan).
- **Sicurezza:** il server sulla porta 8080 serve le sessioni a chiunque sia sulla stessa rete. Usalo su un hotspot tuo.
- Il formato non gestisce ancora frame persi: i tempi restano esatti (ogni colonna ha il suo timestamp), ma l'asse
  orizzontale è per frame e non perfettamente uniforme se la camera scarta frame.

## Idee per i prossimi passi

- Ramo Camera2 per 120/240 fps; controllo manuale di esposizione e ISO.
- Allineamento automatico del video alla striscia (correlazione di luminanza) al posto della correzione manuale.
- Ricampionamento della striscia su asse temporale uniforme.
- QR code per l'abbinamento istantaneo.
- **Tempo reale (scelto, non ancora fatto):** il telefono FOTOFINISH invia al PC le colonne della striscia mentre registra e
  il telefono SOLO VIDEO invia un fotogramma JPEG ogni pochi decimi di secondo; il PC mostra la striscia che cresce e può
  far girare l'OCR durante la gara. Il video completo resta da scaricare a fine gara.
- Corsie e arrivi anche sul telefono (oggi corsie e OCR sono solo sul PC); più di due dispositivi collegati insieme.
- Ingresso di start esterno (per esempio pistola/Microgate) via USB-OTG o rete.

## Struttura del codice

```
app/src/main/java/it/fotofinish/
  SlitRecorder.kt   estrazione della colonna e scrittura su disco
  FinishCamera.kt   CameraX: anteprima + analisi + video, scelta fps
  BeepDetector.kt   start da sparo/beep via microfono
  PeerLink.kt       canale TCP tra i due dispositivi + sync orologi (NTP-like) + NSD
  MediaServer.kt    server HTTP per PC e secondo telefono, scaricamento
  Session.kt        formato sessione
  MainViewModel.kt  logica
  MainActivity.kt   Home e registrazione
  ReviewScreen.kt   revisione: striscia, righello, cursore, arrivi, doppio video
pc_tool/            fetch, visualizzatore, generatore di sessioni demo
```
