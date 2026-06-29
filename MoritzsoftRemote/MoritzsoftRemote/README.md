# Moritzsoft Remote (Android)

Reines Frontend für `MoritzRemote.exe`. Baut nur eine WebSocket-Verbindung auf
und spricht das Protokoll aus `FRONTEND_SPEC.md` (Auth-Handshake, move/click/
scroll/arrow/type/key). Kein Zwischenserver.

## Öffnen & Bauen
1. Android Studio → **Open** → diesen Ordner wählen.
2. Gradle-Sync abwarten (lädt AGP 8.6.1 / Gradle 8.7 / Deps automatisch).
3. Gerät/Emulator (Android 14+) wählen → **Run** ▶.

Kommandozeile geht auch:
```
./gradlew assembleDebug      # -> app/build/outputs/apk/debug/app-debug.apk
```

## Bedienung
- **Erststart:** Host/IP, Port (Default 8765) und API-Key eintragen → *Verbinden*.
- Später änderbar über das **Zahnrad** oben rechts. Punkt links davon = Status
  (grün verbunden / rot getrennt / lila verbindet).
- **Trackpad (obere Hälfte):**
  - 1 Finger ziehen = Maus, tippen = Linksklick
  - 2 Finger tippen = Rechtsklick, 2 Finger ziehen = Scroll
  - 3 Finger tippen = Mittelklick
  - Doppeltipp + halten + ziehen = Drag
- **D-Pad (untere Hälfte):** 4 Pfeiltasten (tippen oder halten = Auto-Repeat),
  runder Knopf in der Mitte = Enter.
- **Leiste ganz unten:** antippen öffnet die Handy-Tastatur; alles Getippte
  (inkl. Enter/Backspace) geht an den PC. Tastatur verdeckt nur das D-Pad,
  das Trackpad bleibt nutzbar. Leiste/Tastatur erneut antippen schließt sie.

## Technik
- Min SDK 34 (Android 14), Target/Compile SDK 35 (Android 15), nur Portrait/Handy.
- WebSocket via OkHttp, Cleartext (`ws://`) im LAN erlaubt.
- Verbindungsdaten in SharedPreferences (Auto-Reconnect beim Start).

## Konfig zurücksetzen
App-Daten löschen (Einstellungen → Apps → Moritzsoft Remote → Speicher) →
First-Run-Dialog erscheint wieder.
