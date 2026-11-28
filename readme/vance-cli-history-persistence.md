# vance-cli — Persistente Input-History

Der Chat-Client merkt sich zwischen Läufen die Liste der submitted Input-Zeilen
— exakt das, was ARROW_UP / ARROW_DOWN im Input-Feld durchblättert.
Gleiche Idee wie `.bash_history`.

## Was NICHT persistiert wird

Die gerenderte Chat-History (CHAT_USER / CHAT_ASSISTANT / WIRE / INFO-Zeilen)
wird **nicht** gespeichert. Replay alter Chat-Messages mit ihren
Original-Timestamps würde den Panel nur zumüllen und verschleiern, was in der
aktuellen Session wirklich passiert. Jede Session startet mit leerem Render-Log.

Wenn du einen History-Transcript brauchst, ist der Brain die richtige Quelle —
Chat-Messages leben dort in der DB, nicht auf dem Client.

## Ablage

- Format: **Plain Text**, eine submitted Zeile pro Datei-Zeile.
- Newlines in der Input werden zu Leerzeichen normalisiert, leere Zeilen
  übersprungen.
- Append-only, auch bei Crash verlustfrei.
- **IO-Fehler werden geschluckt** — Persistenz ist Komfort, nicht
  correctness-kritisch. Die UI bleibt auch dann bedienbar, wenn der Pfad
  nicht beschreibbar ist.

## Pfad-Auflösung

In dieser Reihenfolge (erster nicht-null gewinnt):

1. CLI `--no-history` → **aus**.
2. CLI `--history-file <path>` → in diese Datei (implizit an).
3. `vance.history.enabled: false` in der Config → aus.
4. `vance.history.file: <path>` in der Config → in diese Datei.
5. Default: wenn die Config aus einer Datei kommt (`--config` oder
   `$VANCE_CLI_CONFIG`), wird `<configstem>.history` daneben angelegt.
   Beispiel: `qa/configurations/wile.coyote.yaml` →
   `qa/configurations/wile.coyote.history`.
6. Config aus Classpath (Default-`application.yaml`, kein `--config`) → aus.

`~/` am Anfang eines Pfades wird auf `$HOME` expandiert.

## Konfiguration

```yaml
vance:
  history:
    enabled: true            # default
    file: ~/vance-history    # optional, default: neben der Config
    maxEntries: 500          # wie viele Einträge beim Laden ins Ring-Memory
```

`maxEntries` begrenzt nur, wie viele Einträge beim Startup in die ARROW-Up-Ring
geladen werden (letzte N). Die Datei selbst wächst unbegrenzt — rotieren / kürzen
ist User-Sache.

## Beispiele

```bash
# Default: History neben der Config
mvn -o exec:java -Dexec.args="chat --config ../../qa/configurations/wile.coyote.yaml"
#   → qa/configurations/wile.coyote.history

# Expliziter Pfad
mvn -o exec:java -Dexec.args="chat --config … --history-file ~/.vancetope-history"

# Persistenz komplett aus
mvn -o exec:java -Dexec.args="chat --config … --no-history"

# History anschauen / editieren
cat qa/configurations/wile.coyote.history
```

## Implementierung

- `de.mhus.vance.cli.chat.HistoryStore` — Plain-Text-Reader/Writer, thread-safe
  append unter Lock.
- `InputLine.setInitialHistory(List<String>)` — bepflanzt das Ring beim Start
  ohne den Persist-Hook auszulösen.
- `InputLine.setOnHistoryAdd(Consumer<String>)` — Hook der pro neuem
  non-empty / non-duplicate Submit feuert.
- `ChatCommand.attachInputHistoryStore` — Pfad-Auflösung + Load + Hook-Setup.

## Migration

Ältere Builds persistierten die komplette Render-History als JSONL
(`*.history.jsonl`). Das wurde entfernt — die Datei ist ungenutzt und kann
gelöscht werden:

```bash
rm qa/configurations/*.history.jsonl
```
