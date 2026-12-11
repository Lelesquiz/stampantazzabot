# Stampante Natale

App Android che fa da bot Telegram: stampa su una stampante termica BLE da 58 mm
(es. C15 / "MXW-W5", 203 dpi) tutti i messaggi e le foto inviati a un gruppo.
Gira come servizio in primo piano, anche a schermo spento.

## Build

Serve JDK 17+ e l'Android SDK (in `local.properties`: `sdk.dir=...`).

```
./gradlew assembleDebug
adb install -r -g app/build/outputs/apk/debug/app-debug.apk
```

## Configurazione

1. @BotFather: `/newbot`, poi `/setprivacy` → Disable (altrimenti nei gruppi arrivano solo i comandi).
2. Nell'app: token del bot, "Cerca stampante", "Avvia bot".
3. Nel gruppo: `/collega`. Comandi: `/stato /pausa /riprendi /restart /coda /svuota /test /densita /foto /testo /stampa /aiuto`.

## Protocollo (ricavato da Fun Print, `com.fun.mxw`)

Servizio BLE `AE30`. Righe da 384 punti = 48 byte, bit LSB-first (pixel x → bit x%8), 1 = nero. CRC-8 polinomio 0x07.

- **V5G** (`51 78 CMD 00 LEN_L LEN_H DATA CRC FF`, tutto su AE01): A3 stato, A4 qualità, A6 lattice,
  AF energia, BE modo, BD velocità, A2 riga, A1 avanzamento. Flusso: notifica `5178ae0101001070ff` pausa / `...0000ff` riprendi.
- **V5X** / MXW01 (`22 21 ...`): comandi su AE01, notifiche su AE02, dati immagine grezzi su AE03.
  A2 intensità, A9 richiesta stampa (righe, 0x30, modo), dati, AD flush, AA fine stampa; A1 stato
  (batteria byte 9, temperatura byte 10, errore byte 12/13). Sfida B3 → risposta HMAC-SHA256 (vedi `Protocol.kt`).

Il protocollo viene rilevato in automatico interrogando la stampante.
