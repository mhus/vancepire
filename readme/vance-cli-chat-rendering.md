# vance-cli — Chat-Rendering & Verbosity

## Kategorien

Der Chat-TUI rendert jede History-Zeile mit einem `ChatLine.Level` —
Farbe, Prefix und Verbosity-Threshold hängen davon ab. Zwei Gruppen:

| Kategorie  | Level            | Prefix | Kommt von                                    | minVerbosity |
|------------|------------------|--------|----------------------------------------------|--------------|
| Chat       | `CHAT_USER`      | `>`    | `chat-message-appended` role=USER            | 0            |
| Chat       | `CHAT_ASSISTANT` | `<`    | `chat-message-appended` role=ASSISTANT       | 0            |
| Chat       | `CHAT_SYSTEM`    | `~`    | `chat-message-appended` role=SYSTEM          | 0            |
| Error      | `ERROR`          | `!!`   | lokal / Server-Fehler                         | 0            |
| Meta       | `INFO`           | `··`   | CLI-Infos (z.B. „connecting…")               | 1            |
| Meta       | `SYSTEM`         | `**`   | Lifecycle (Connection open/close, Session)   | 1            |
| Wire-Trace | `SENT`           | `→`    | Outbound-Envelopes                            | 2            |
| Wire-Trace | `RECEIVED`       | `←`    | Inbound-Envelopes ohne Spezialbehandlung     | 2            |

Chat und Error sind **immer** sichtbar. Alles andere hängt vom Verbosity-Level
ab — Zeilen mit höherem `minVerbosity` werden beim Rendern ausgeblendet.

## Chat-Rendering

**Local echo.** Sobald der User Free-Text abschickt (Input ohne `/`), rendert
der Client sofort eine `CHAT_USER`-Zeile mit dem tatsächlich getippten Text —
unabhängig von jeder Server-Response. Optimistic-UI-Pattern wie in
Slack/WhatsApp: der User sieht seine eigene Zeile instant.

Der Server kann zusätzlich ein `chat-message-appended role=USER` zurückschicken
(z.B. für Multi-Client-Sync). Wenn das passiert, erscheint der Turn zweimal —
das ist akzeptiert, weil es die Divergenz zwischen „was ich getippt habe" und
„was der Server daraus gemacht hat" sichtbar macht.

**Server-initiierte Notifications** (`chat-message-appended`) werden weiterhin
als echte Chat-Lines gerendert:

```
role=USER       → "me: <content>"                  (CHAT_USER)
role=ASSISTANT  → "<processName>: <content>"       (CHAT_ASSISTANT)
role=SYSTEM     → "[<processName>] <content>"      (CHAT_SYSTEM)
```

`ChatCommand.HistoryListener.renderChatMessage` fängt die Envelope ab, bevor
sie als verbatim `RECEIVED`/`WIRE` geloggt würde. Ack-Replies (z.B.
`process-steer`) laufen weiter durch den `ResponseRouter` und landen in
`RECEIVED` — dort sichtbar ab Verbosity 2.

## Verbosity

- **Startwert** — CLI-Option `--verbosity N` (default `1`):
  ```bash
  mvn -o exec:java -Dexec.args="chat --verbosity 0"
  ```
- **Zur Laufzeit** — Slash-Command `/verbosity`:
  - `/verbosity` — zeigt den aktuellen Wert
  - `/verbosity 2` — setzt auf 2

Der Filter passiert bei `HistoryView.paint()` — die Lines bleiben gespeichert.
Verbosity nachträglich hochdrehen macht zuvor versteckte Lines rückwirkend
sichtbar.

## Level-Referenz

- `0` — nur Chat + Errors. Ruhiges „Chat-Erlebnis", keine Wire-Details.
- `1` — plus INFO/SYSTEM. Default; zeigt Lifecycle-Events (Connection,
  Session), aber nicht die rohen Envelopes.
- `2+` — plus SENT/RECEIVED. Voller Wire-Trace für Debugging.
