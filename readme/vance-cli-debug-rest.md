# vance-cli — Debug-REST-Endpoint

Lokaler, unauthentifizierter HTTP-Server, eingebaut im `vance chat`-TUI. Zweck:
die laufende CLI von außen inspizieren und fernsteuern — History auslesen,
Input-Feld schreiben/submitten. Gedacht für Dev-Automation, Test-Harnesses,
Debugging. **Nicht für Produktion.**

## Komponenten

- `de.mhus.vance.cli.debug.DebugRestServer` — JDK-`HttpServer` (zero deps),
  daemon-Threads via Cached-Pool.
- `de.mhus.vance.cli.debug.DebugUiBridge` — Interface, über das der Server auf
  `HistoryView` / `InputLine` / `ProcessLoop` zugreift. Implementiert als
  `ChatCommand.TuiBridge` (innere Klasse).
- `HistoryView.snapshot()` / `tail(int)` — immutable Reads unter dem Lock.
- `InputLine.inject(String, boolean)` / `currentText()` — thread-safe Writes;
  Submit-Callback wird **ohne** gehaltenen Monitor ausgeführt, damit
  Netzwerk-I/O nicht Paint/Keypress blockiert.

## Konfiguration

`application.yaml`:

```yaml
vance:
  debug:
    rest:
      enabled: true       # Master-Schalter
      host: 127.0.0.1     # nur loopback by default
      port: 8765
```

**CLI-Flag `--debug`:** Überschreibt `rest.enabled` auf `true`. Gedacht für
ad-hoc Sessions mit einer fremden Config-Datei (z.B. `--config qa/…yaml`), die
keinen `debug`-Block hat.

**Startup-Logik in `ChatCommand.startDebugServerIfEnabled`:**

1. Weder `rest.enabled` noch `--debug` → nicht starten.
2. Server binden, Port in History-INFO loggen.
3. Start-Fehler (Port belegt etc.) → ERROR-Line in History, TUI läuft weiter.

## Endpunkte

Alle Antworten `application/json; charset=utf-8`.

### `GET /debug/health`
Liveness-Probe.
```json
{"ok": true}
```

### `GET /debug/ui/history`
Kompletter History-Snapshot.
```json
[
  {"timestamp":"2026-04-24T15:00:12.345Z","level":"INFO","text":"Press Ctrl+Q …"},
  {"timestamp":"2026-04-24T15:00:14.901Z","level":"SYSTEM","text":"connection open"}
]
```

### `GET /debug/ui/history/latest?limit=N`
Letzte N Zeilen, älteste zuerst. `limit` default `20`, ungültig/fehlt → default.

### `GET /debug/ui/input`
Aktueller, noch nicht submitted Buffer.
```json
{"text": "/hel"}
```

### `POST /debug/ui/input`
Setzt den Input-Buffer und löst optional ENTER aus.

Request:
```json
{"text": "/help", "submit": true}
```

- `text` — pflichtig.
- `submit` — optional, default `true`. `false` = nur Buffer setzen, nicht submitten.

Response:
```json
{"text": "/help", "submitted": true}
```

Fehler:
- `400` leerer Body / ungültiges JSON / `text` fehlt
- `405` falsche Methode

## Beispiele

```bash
# Starten (dev-Config aus classpath)
cd vance/vance-cli
mvn exec:java -Dexec.mainClass="de.mhus.vance.cli.VanceCli" -Dexec.args="chat --no-connect"

# Mit externer Config (ohne debug-Block) erzwingen
mvn -o exec:java -Dexec.args="chat --debug --config ../../qa/configurations/wile.coyote.yaml"

# Health
curl -s http://127.0.0.1:8765/debug/health

# Letzte 5 Zeilen
curl -s 'http://127.0.0.1:8765/debug/ui/history/latest?limit=5' | jq .

# /help auf den Input-Feld-Weg absetzen
curl -sX POST http://127.0.0.1:8765/debug/ui/input \
  -H 'Content-Type: application/json' \
  -d '{"text":"/help","submit":true}'

# Buffer setzen, nicht submitten (z.B. zum Screenshot)
curl -sX POST http://127.0.0.1:8765/debug/ui/input \
  -H 'Content-Type: application/json' \
  -d '{"text":"draft text","submit":false}'
```

## Sicherheits-Hinweise

- **Keine Auth, kein TLS.** Loopback-Default `127.0.0.1` ist die einzige Grenze.
- Nicht auf `0.0.0.0` binden, es sei denn bewusst in einer isolierten Dev-Umgebung.
- Für Prod-Bundles: `debug.rest.enabled: false` in der ausgelieferten Config, und
  `--debug` nicht dokumentieren/automatisieren. Default ist schon `false` —
  aktiv wird der Server nur, wenn jemand explizit opt-in macht.

## Grenzen

- Nur `vance chat` exponiert die Endpunkte. Das Root-Command `vance` oder der
  `connect`-Subcommand haben keinen TUI → keinen Server.
- Keine WebSocket-Push-API für History-Events. Wer Live-Updates will, pollt
  `/debug/ui/history/latest`. Bei Bedarf nachrüstbar (`/debug/ui/events` als SSE).
- Kein Auth-Hook vorgesehen. Wenn du Auth brauchst, brauchst du eine andere
  Lösung — dieser Server ist bewusst minimal.
