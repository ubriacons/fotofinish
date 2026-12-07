# Guida: dal progetto all'app sul telefono

## 1. Installare Android Studio
1. Scarica Android Studio da https://developer.android.com/studio e installalo (impostazioni standard).
2. Al primo avvio lascia che scarichi l'Android SDK (serve qualche GB e un po' di pazienza).

## 2. Aprire il progetto
1. Estrai `FotoFinish.zip` in una cartella (per esempio `C:\Progetti\FotoFinish`).
2. In Android Studio: **File → Open**, scegli la cartella `FotoFinish` (quella che contiene `settings.gradle.kts`), conferma con "Trust Project".
3. Aspetta che in basso finisca la **sincronizzazione Gradle** (barra di avanzamento). Se chiede di aggiornare Gradle/plugin, per ora rispondi di NO.
4. Se compaiono errori rossi, copiameli: la prima volta è normale ci siano da sistemare piccole cose.

## 3. Preparare il telefono (modalità sviluppatore)
1. **Impostazioni → Info sul telefono** → tocca 7 volte su **Numero build** (a volte è sotto "Informazioni software").
2. Torna in Impostazioni → **Sistema → Opzioni sviluppatore** (su alcuni telefoni è direttamente in Impostazioni).
3. Attiva **Debug USB**.

## 4. Collegare il telefono al PC con il cavo
Se Android Studio non lo vede, controlla in ordine:
1. **Il cavo**: molti cavi sono solo di ricarica. Prova un altro cavo, meglio quello originale, e una porta USB diretta del PC (non un hub).
2. **Modalità USB**: scorri la tendina delle notifiche sul telefono, tocca la notifica "Ricarica via USB" e scegli **Trasferimento file / MTP**.
3. **Autorizzazione**: sul telefono deve comparire "Consentire il debug USB?" con l'impronta RSA del PC: spunta "Consenti sempre" e premi **Consenti**. Se non compare, in Opzioni sviluppatore tocca **Revoca autorizzazioni debug USB**, scollega e ricollega.
4. **Driver (solo Windows)**: se in Gestione dispositivi il telefono appare con un punto esclamativo o come "Dispositivo sconosciuto":
   - Samsung, Xiaomi, Huawei, Oppo...: installa il driver USB del produttore.
   - Pixel e altri: in Android Studio **Tools → SDK Manager → SDK Tools** spunta **Google USB Driver**, poi Gestione dispositivi → tasto destro sul telefono → Aggiorna driver → "Cerca il software nel computer" → cartella `...\Android\Sdk\extras\google\usb_driver`.
5. **Verifica da terminale**: apri il prompt in `...\Android\Sdk\platform-tools` e scrivi `adb devices`. Deve comparire il telefono con scritto `device` (non `unauthorized` né vuoto).
6. Riavvia il server adb se serve: `adb kill-server` poi `adb start-server`.

Quando funziona, il nome del telefono compare nel menu a tendina in alto in Android Studio (accanto al tasto verde ▶).

## 4-bis. Senza cavo: debug wireless (Android 11 o successivo)
1. Telefono e PC sulla stessa rete Wi-Fi.
2. Opzioni sviluppatore → **Debug wireless** → attivalo.
3. In Android Studio: **Device Manager → Pair Devices Using Wi-Fi**. Sul telefono apri Debug wireless → **Abbina dispositivo con codice QR** e inquadra il QR del PC.

## 4-ter. Senza collegare niente: installare l'APK a mano
1. In Android Studio: **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
2. Quando finisce clicca **locate** nella notifica: il file è in `app\build\outputs\apk\debug\app-debug.apk`.
3. Copia l'APK sul telefono (cavo, Drive, email, WhatsApp...) e aprilo dal gestore file. Android chiederà di consentire l'installazione da questa origine: accetta.

## 5. Installare ed avviare
1. Seleziona il telefono nel menu in alto e premi ▶ **Run 'app'**.
2. La prima build è lenta (scarica librerie). Alla fine l'app si apre da sola sul telefono.
3. Consenti **Fotocamera** e **Microfono**. Se per errore rifiuti: Impostazioni → App → FotoFinish → Autorizzazioni.

## 6. Prima prova consigliata
1. Home → scegli **60** fps → *Apri camera / registra*.
2. Appoggia il telefono, trascina la linea rossa su un punto di riferimento (uno stipite, una linea a terra).
3. Premi **REC**, fai passare qualcuno davanti alla linea, premi **STOP**.
4. Si apre la revisione: dovresti vedere la striscia con i passanti. Tocca per mettere il cursore e leggere il tempo.

Se compaiono errori in compilazione o crash all'avvio, apri **Logcat** (in basso in Android Studio), filtra per "FotoFinish" o "AndroidRuntime" e mandami le righe rosse.
