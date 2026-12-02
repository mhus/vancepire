# Vancetope — Foot Remote Control

> Fernsteuerung laufender CLI-Clients über den bestehenden Brain-WebSocket.
> Siehe auch: [live-ws](live-ws.md) (Envelope, Kanal-Inventar),
> [foot-sandbox](foot-sandbox.md) (Permission-Gate, dessen Prompt hier remote
> beantwortbar wird), [signals-channel](signals-channel.md) (dieselbe
> Kanal-Bauform).
> Status: v1 gebaut, im Browser noch nicht verifiziert.

> Herleitung, verworfene Wege und Abweichungen beim Bauen:
> planning/archive/foot-remote-control.md.

---

## 1. Wofür

Foot läuft auf dem Laptop und arbeitet. Der Mensch ist unterwegs. Remote Control
macht sichtbar, was der Client gerade tut, und bedienbar, wo er **wartet**.

Der wertvolle Moment ist nicht das Tippen einer Chat-Nachricht, sondern eine
offene Sandbox-Rückfrage: `client_exec_run` will etwas tun, wofür keine Regel
existiert, und ohne Antwort verfällt sie nach 25 Sekunden in ein Deny. Genau
diese Stelle ist vom Handy aus erreichbar.

## 2. Was es nicht ist

**Kein Terminal-Mirror.** Übertragen werden *Zeilen* (`ChatTerminal.Line` mit
Level und Sequenznummer), kein ANSI-Byte-Strom. Foot betreibt kein PTY; für
einen echten Mirror müsste es unter einen PTY-Master gehängt werden. Der einzige
Zugewinn eines Terminal-Emulators wäre die Lanterna-Vollbild-UI — und die ist
remote bewusst gesperrt (§6).

Konsequenz für die Oberfläche: ein `<pre>` in Monospace, eingefärbt nach
`level` mit dem Theme der Web-UI. **Keine `xterm.js`-Abhängigkeit.**

## 3. Kanal

Ein eigener Live-WS-Channel **`clients`** (`LiveChannels.CLIENTS`), nicht
`control` — der ist laut [live-ws](live-ws.md) §3.1 für Keepalive,
Auth-Refresh und Capability-Handshake reserviert.

Alle Frames sind **Notifications**. Es gibt kein Request/Reply und damit kein
Cross-Pod-RPC; die Wirkung eines Kommandos erscheint im Ausgabestrom, den der
Watcher ohnehin abonniert hat.

| Richtung | Frame | Zweck |
|---|---|---|
| foot → brain | `client-announce` | Nach jedem WELCOME: clientId, Label, Version, Capabilities |
| foot → brain | `client-heartbeat` | Roster-TTL auffrischen; Nutzlast ist der State |
| foot → brain → watcher | `client-output` | Zeilen-Batch mit `seq` |
| foot → brain → watcher | `client-state` | Verbindung, Session, UI-Modus, busy |
| foot → brain → watcher | `client-prompt` | Client wartet auf eine Antwort |
| watcher → brain | `client-list` | Roster anfordern → Antwort `client-roster` |
| watcher → brain → foot | `client-attach` / `client-detach` | Output-Streaming an/aus, Replay ab `sinceSeq` |
| watcher → brain → foot | `client-input` | Eine Zeile, wie am JLine-Prompt getippt |
| watcher → brain → foot | `client-interrupt` | Pause bzw. Stop |

## 4. Session- und projektunabhängig

Ein Client ist erreichbar, **sobald sein WebSocket steht** — ohne gebundene
Session, ohne Projekt. Das ist keine Bequemlichkeit, sondern Voraussetzung: ein
foot, der gerade arbeitet, soll bedienbar sein, egal woran.

Präzedenzfall ist `profile=daemon`, das sich schon immer ohne Session
registriert hat. Der Unterschied ist der Schlüssel: Daemons sind
projekt-gescoped, Remote-Clients sind **user-gescoped**.

## 6. `clientId` und Reconnect

`clientId` ist **prozess-stabil**, nicht die WS-Session-Id:

- Reconnect (auch auf einen anderen Pod) → gleiche Id, der Prozess lebt.
- Neustart → neue Id. Das ist ehrlich, der Arbeitszustand ist ohnehin weg.

`ChatTerminal` vergibt pro Zeile eine monotone `seq`, unabhängig vom
500-Zeilen-Ring. Beim Attach liefert foot ab `sinceSeq` nach; reichte der Ring
nicht zurück, trägt der Batch `truncated=true` — die Lücke wird **gemeldet**,
nicht durch eine kürzere Liste kaschiert.

Dasselbe gilt im laufenden Betrieb: die Sende-Warteschlange ist begrenzt, und
ein Überlauf setzt `truncated` auf dem nächsten Batch. Der Watcher soll die
Lücke nicht aus einem `seq`-Sprung ableiten müssen — sonst muss jeder Konsument
Kontinuitätsprüfung korrekt implementieren, und wer es vergisst, zeigt ein
lückenhaftes Protokoll als vollständig an.

Kommandos, die in eine Reconnect-Lücke fallen, sind **verloren und bleiben es**.
Eine Warteschlange würde ein „ja" auf eine Permission-Abfrage zustellen, die es
Minuten später nicht mehr gibt.

## 7. Was remote gesperrt ist

Während `uiMode == FULLSCREEN` (Lanterna-Excursion) lehnt foot Eingaben ab und
sagt warum. Zwei Gründe: die Excursion besitzt die TTY exklusiv, JLine liest
nicht — und ein remote ausgelöstes Vollbild würde den Bildschirm eines Rechners
kapern, vor dem niemand sitzt.

Die Ablehnung kommt als Text vom Client (`inputBlockedReason`) und wird
unverändert angezeigt; die Oberfläche rät nicht.

## 8. Autorisierung

Sich an einen foot zu hängen ist praktisch Shell-Zugriff auf dessen Maschine.
Deshalb zwei unabhängige Schranken.

**Serverseitig: nur der Besitzer.** Der Roster liegt unter der User-Id, ein
Client eines anderen Nutzers wird also nicht abgelehnt, sondern *nicht gefunden*
— die Antwort ist `404`, nicht `403`. Hier gilt **kein** Admin-Override; das ist
die Stelle, an der „Tenant-Admin darf alles" nicht greift.

Frames **vom Client** werden über die Socket-Bindung des Announce zugeordnet,
nie über die `clientId` in der Nutzlast. Sonst könnte eine beliebige Verbindung
die Roster-Zeile eines fremden Clients überschreiben oder Ausgabe fälschen.

**Clientseitig: `vance.remote.mode`.**

| Modus | Bedeutung |
|---|---|
| `off` | Der Client meldet sich nie an, er ist nicht listbar. `--no-remote-control` |
| `ask` (Default) | Meldet sich an und streamt Ausgabe, **lehnt Eingabe ab** bis lokal `/remote allow` läuft |
| `allow` | Nimmt Eingabe sofort an. `--remote-control` — der Modus, den man setzt, *bevor* man weggeht |

Der Modus ist auch **pro Projekt** hinterlegbar — `defaults.remoteControl` in
`.vancetope/config.yaml`, wie `recipe` oder `sandbox` daneben:

```yaml
defaults:
  remoteControl: allow   # off | ask | allow (true/false als Alias für allow/off)
```

Präzedenz wie überall in foot: `application.yaml < .vancetope/config.yaml <
CLI`. `--remote-control`/`--no-remote-control` schlagen die Datei also.
Das Feld ist **nullable** und nicht auf `ask` vorbelegt: ein Projekt, das nichts
sagt, darf einen Client nicht stillschweigend aus einem `allow` zurückholen, das
`application.yaml` gesetzt hat. Ein unbekannter Wert fällt auf `ask` zurück —
ein Tippfehler weitet den Zugang nie.

Bewusst **kein** blockierender Prompt beim ersten Attach: der Fall, für den das
Feature existiert, ist der ohne Menschen davor, und ein Prompt, der dann immer in
die Ablehnung läuft, ist keine Sicherheitsfrage, sondern eine verzögerte
Fehlermeldung.

**Jede angenommene Zeile wird lokal geechot** (`❯ [remote] …`). Ein stiller
Zweitkanal in ein Terminal, das später jemand liest, ist ausgeschlossen.

Zwei Details, die aus derselben Regel folgen:

- Ein `client-announce` auf eine `clientId`, die schon einem anderen Nutzer
  gehört, wird mit `409` abgelehnt. Die Ids sind zufällig genug, dass das kein
  realistischer Angriff ist — aber die Folge wäre schwer: der Übernehmende
  besäße den Routing-Eintrag, die Frames des echten Clients gälten als
  „unangemeldet", und dessen Besitzer käme an die eigene Maschine nicht mehr
  heran.
- **`client-detach` ist autorisiert wie jeder andere Watcher-Frame.** Sonst
  genügte die Kenntnis einer `clientId`, um den Watcher eines Fremden zu lösen
  und dessen Client verstummen zu lassen.

Die Watcher-Identität (`RemoteAttachRequest.watcherId`) setzt **der Brain** aus
der Verbindung, nie der Absender. Der Client zählt darüber seine Watcher; ein
vom Absender gelieferter Wert ließe einen Watcher den anderen abmelden.

## 9. Prompts

Blockiert ein Client auf einer Frage, geht ein `client-prompt` an die Watcher —
mit Text, Betreff und den wählbaren Antworten.

**Eine Antwort ist eine gewöhnliche Eingabe.** Jede Option trägt die Zeile, die
sie einreicht (`"1"`…`"4"`); der Client leitet sie über seinen normalen
Eingabepfad an den wartenden Prompt. Es gibt kein zweites Antwortprotokoll, das
mit dem Menü aus dem Tritt geraten könnte.

**Eine Prompt-Antwort läuft aber nicht über den Eingabe-Executor.** Der ist
einthreadig, und ein Chat-Submit belegt ihn für den ganzen Roundtrip —
einschließlich des Tool-Calls, dessen Permission-Abfrage auf genau diese Antwort
wartet. Die Antwort würde sich dahinter einreihen und der Prompt in ein Deny
laufen. Sie wird deshalb direkt auf dem Socket-Thread zugestellt
(`ChatInputService.offerToActivePrompt`, nicht-blockierend). Dieselbe Falle
umgeht `submitFromRepl` seit jeher für den lokalen REPL.

Weil eine Antwort Eingabe ist, unterliegt sie auch dem Modus-Gate aus §8: in
`ask` ohne `/remote allow` sind die Knöpfe **deaktiviert**, mit sichtbarer
Begründung. Ein aktiver Knopf, dessen Ablehnung nur im fernen Terminal landet,
wäre schlechter als gar keiner.

Der Sandbox-Prompt hat dafür **zwei** Anpassungen bekommen:

1. Ein angehängter Watcher gilt als Antwortfläche. Ohne das wäre ein foot ohne
   Live-Region von unterwegs nie zu entsperren.
2. Der Timeout folgt der Antwortfläche: 25 s lokal, `vance.remote.prompt-timeout`
   (Default 5 min) sobald jemand zuschaut. Die 25 s sind auf jemanden an der
   Tastatur zugeschnitten und würden ablehnen, bevor eine Benachrichtigung
   gelesen ist.

v1 kündigt nur die Permission-Abfrage als Prompt-Karte an; `ask_user` und
Line-Prompts sind bereits beantwortbar (eine Eingabezeile genügt), erscheinen
aber noch nicht als eigene Karte.

## 10. Oberfläche

Tab **Clients** neben der Session-Liste im Chat-Editor (`PickerView`). Ein
laufender Client ist ein *Peer* zur Session — man wechselt zwischen „womit habe
ich geredet" und „was läuft gerade für mich". Ein eigener eigener HTML-Entry wäre eine
Seite, die meistens leer ist.

Liste, Zeilenstrom, Statuszeile, Eingabezeile, Prompt-Karte,
Pause/Stop/Detach. Der Tab ignoriert die Projektauswahl der Sidebar bewusst.

## 11. Konfiguration

| Property | Default | Bedeutung |
|---|---|---|
| `vance.remote.mode` | `ask` | siehe §8 |
| `vance.remote.heartbeat` | 30 s | Roster-Auffrischung |
| `vance.remote.flush-interval` | 250 ms | Zeilen-Bündelung |
| `vance.remote.max-batch-lines` | 200 | Zeilen pro Frame |
| `vance.remote.prompt-timeout` | 5 min | Prompt-Fenster bei angehängtem Watcher |
| `vance.remote.roster-heartbeat-ms` (Brain) | 30000 | TTL-Auffrischung der Roster-Keys |

CLI: `--remote-control`, `--no-remote-control`.
Projekt: `defaults.remoteControl` in `.vancetope/config.yaml` (siehe §8).
Slash: `/remote status\|allow\|deny\|on\|off`.

## 12. Nicht in v1

Kein Terminal-Emulator und kein ANSI. Keine Vollbild-Bedienung. Keine
Persistenz (kein Ausgabe-Archiv über den Ring hinaus). Keine Freigabe an andere
Nutzer — nur der Besitzer. **Kein LLM-Tool**: was eine fremde Shell fernsteuert,
bekommt keinen stillen Agenten-Pfad. Mobile (`vance-fingers`/facelift) folgt.
