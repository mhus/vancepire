# Foot Remote Control — den laufenden CLI-Client von unterwegs bedienen

Status: **Gebaut** (2026-08-23), im Browser noch nicht verifiziert. Produkt-Wahrheit:
`specification/public/foot-remote-control.md`.

> Dieses Dokument ist die Herleitung inklusive der verworfenen Wege. Was am Ende
> anders gebaut wurde als hier zunächst geplant, steht in §12.

Foot arbeitet auf dem Laptop, der Mensch ist unterwegs. Ziel ist ein Kanal `face → brain → foot`, der
sichtbar macht was foot gerade tut, und der die Stellen bedienbar macht, an denen foot **wartet**.
Der Plan beantwortet drei Fragen: auf welcher Semantik-Ebene der Kanal arbeitet (nicht Pixel), was
remote bewusst *nicht* geht (Lanterna), und wie das Ganze im Multi-Pod-Betrieb adressiert wird — das
ist der eigentlich schwierige Teil.

## 0. Befund: das meiste existiert bereits

| Baustein | Wo | Was er schon kann |
|---|---|---|
| Zentraler Output-Sink | `foot/ui/ChatTerminal.java` | Jede Zeile durch `record()` in einen 500-Zeilen-Ring (`Line(timestamp, level, text)`), `tail(limit)` liest ihn |
| Vollständige Remote-Semantik | `foot/debug/DebugRestServer.java` | `state` / `output` / `input` / `chat` — Javadoc: *"every action a human can do at the JLine prompt is reachable via HTTP"* |
| Eingabe-Pfad | `foot/command/ChatInputService.java` | `submit(line)` (slash → command, sonst → chat), `sendChat`, `requestPause/Stop`, `InputResult` |
| Session-freie Registrierung | `foot/daemon/DaemonRegistrationService` + `brain/daemon/DaemonRegistry` | foot meldet sich nach dem Welcome an, **ohne Session** |
| Brain→Foot-Push mit Korrelation | `brain/tools/client/ClientToolChannel.sendInvoke` + `ClientToolResultHandler` | `correlationId`-basierte Request/Response über die Foot-WS |
| Cross-Pod-Fan-out | `shared/redis/VanceRedisMessagingService` | `publish` / `subscribeAcrossTenants` / `hashPut` / `hashGetAll` / `hashRefreshTtl` |
| Kanal-Blaupause | `brain/ws/signals/SignalBroadcaster` | Ein Redis-Channel, `podId`-Selbstfilter, no-op ohne Subscriber |
| Roster-Blaupause | `brain/ws/documents/DocumentSubscriberRegistry` | Redis-HASH, 90 s Key-TTL, 30 s Heartbeat |

**Konsequenz:** Foot Remote Control ist kein neues Feature, sondern **dieselbe Surface über einen anderen
Transport**. Der `DebugRestServer` ist Codespender, nicht Vorbild — er bleibt als lokaler,
unauthentifizierter Test-Zugang bestehen und benutzt nach dem Refactor dieselben Services darunter.
Es entsteht **kein neuer REST-Endpunkt**; alles läuft über die bestehende WS.

## 1. Der Schnitt: Remote-REPL, nicht Terminal-Mirror

Zwei mögliche Semantik-Ebenen:

**(A) PTY-Mirror** — Byte-/ANSI-Strom spiegeln, `xterm.js` im Browser.
**(B) Remote-REPL** — die *Zeilen* (`ChatTerminal.Line`) und die *Eingaben* (`ChatInputService.submit`)
transportieren.

**Entschieden: (B).** Gründe, in der Reihenfolge ihres Gewichts:

1. Foot betreibt kein PTY. Es schreibt in einen JLine-`Terminal`; für einen echten Mirror müsste foot
   unter einen PTY-Master gehängt werden (tmux-Bauform) oder jede Ausgabe zweimal gerendert werden.
2. Das Einzige, was ein Terminal-Emulator *mehr* liefert als Zeilen, ist die Fullscreen-UI — und die
   will man remote gar nicht bedienen (§2). Der Mehrpreis kauft genau das, was ausgeschlossen wird.
3. Der wertvolle Remote-Moment ist semantisch, nicht darstellend (§7): ein offener Permission-Prompt,
   eine `ask_user`-Frage, ein Interrupt.

Zwei Löcher in (B), die man kennen muss und die **keine** Bugs sind:

- **`streamRaw()` läuft nicht durch `record()`.** Chat-Chunks werden nachträglich über `recordChat()`
  eingetragen. Remote sieht Assistant-Turns als Block, nicht Token für Token.
- **Die gepinnte UI ist nicht im Ring**: JLine-Prompt, `LiveRegion`, `StatusBar`, `BusyIndicator`.
  Remote bekommt das *Scrollback*, nicht den Bildschirm. Deshalb braucht die Web-Ansicht einen eigenen
  Status-Block aus einem `client-state`-Frame (connected / session / busy / uiMode / offener Prompt),
  gespeist aus demselben Snapshot, den `GET /debug/state` heute baut — nicht aus dem Zeilenstrom.

**Keine `xterm.js`-Abhängigkeit.** Die Web-Ansicht ist ein `<pre>` in Monospace, gefärbt nach
`Line.level` mit dem eigenen Theme — konsistenter mit DaisyUI als durchgereichte ANSI-Farben. Falls
später echtes ANSI gewünscht ist (`ChatTerminal.emitStyled` hat es), ist die Antwort ein kleiner
Konverter, kein Terminal-Emulator.

## 2. Lanterna ist remote gesperrt, und zwar sichtbar

`InterfaceService.runFullscreen` ist modal und exklusiv: pausiert die `LiveRegion`, nimmt die TTY,
alle Hintergrundausgabe wird gepuffert. Remote kann dort weder mitlesen noch eingeben, ohne jeden
Lanterna-Screen ein zweites Mal in Vue zu bauen.

Regel: solange `InterfaceService.mode() == FULLSCREEN`, meldet der Kanal genau das und **lehnt Eingabe
mit Begründung ab**. Ebenso werden `/ui-*`-Commands remote abgelehnt — nicht stillschweigend lokal
gestartet. Ein remote getriggertes Fullscreen kapert den Bildschirm eines Rechners, vor dem niemand
sitzt, und niemand schließt es wieder.

## 3. Multi-Pod — der Kern des Plans

### 3.0 Das Problem

Pods 1–4. Projekt A hat Home-Pod 3, Projekt B Home-Pod 4. Foot hängt an Pod 1 und arbeitet in A.
Die Web-UI hängt an Pod 2. Die Projekt-Home-Pod-Weiterleitung (`brain/ws/live/HomePodLookupService`,
`LiveChatTunnel`) hilft hier **nicht**: sie adressiert das Projekt, nicht den Client — und ein
Remote-Control-Client hat gar kein Projekt.

### 3.1 Zwei Richtungen, unterschiedlich schwer

**foot → face** (Output, State, Prompts) ist reines Fan-out an N Watcher. Das ist exakt
`SignalBroadcaster`: ein Redis-Channel, `subscribeAcrossTenants`, Selbstfilter über die
Prozess-`podId`. Kein Adressierungsproblem.

**face → foot** (Input, Answer, Interrupt) muss *genau eine* WS auf *einem* Pod treffen.

### 3.2 Die tragende Entscheidung: Kanal-Key ist `clientId`, nicht `podId`

```
Pod 1 abonniert   remote:cmd:<clientId>    — weil foot dort hängt
Pod 2 published   remote:cmd:<clientId>    — ohne zu wissen, wo foot hängt
```

Damit ist Pod-Wissen **vollständig aus dem Datenpfad** raus. Es gibt keine gerichtete Weiterleitung
1 → 2 und keine Pod-Adressierung. Der Nebeneffekt ist der eigentliche Gewinn: **der Reconnect auf einen
anderen Pod wird zum Nicht-Ereignis** — foot landet auf Pod 3, Pod 3 abonniert denselben Key, Pod 1
gibt ihn beim WS-Close ab. Die Web-UI merkt nichts, weil sie nie einen Pod adressiert hat.

Das ist kein Zusatzmechanismus gegen den Reconnect, sondern das Ausbleiben eines Mechanismus, den man
sonst gebraucht hätte.

### 3.3 Kein Cross-Pod-RPC

`client-input` ist **fire-and-forget**. Kein Ack quer über die Pods. Das Ergebnis kommt über den
Output-Stream zurück, den die face ohnehin abonniert hat — die Zeile erscheint, das *ist* die
Bestätigung. Für einen Spinner reicht eine client-generierte `requestId`, die im resultierenden Frame
wieder auftaucht.

Damit entfällt jeder Nachbau des Tunnels `/internal/{tenant}/ws/chat`. Der existiert aus gutem Grund
für Chat — geordneter, langlebiger, bidirektionaler Stream mit Session-Bindung und Backpressure.
Remote Control sind diskrete Kleinnachrichten; das wäre das falsche Werkzeug.

### 3.4 Das Directory ist das Einzige, was Pub/Sub nicht kann

„Welche Clients habe ich?" braucht einen Bestand. Redis-HASH mit Heartbeat, Muster
`DocumentSubscriberRegistry` (90 s Key-TTL, 30 s Heartbeat):

```
vance:{tenant}:remote:clients:{userId}
  └── clientId → { podId, host, cwd, pid, version, uiMode, attachedSession, lastSeen }
```

`podId` steht ausschließlich zur Diagnose drin — **geroutet wird nie danach**. Der Bestand heilt sich
selbst: ein Pod-Wechsel überschreibt den Eintrag beim nächsten Announce, ein toter Pod fällt per TTL
raus.

Für die Gegenrichtung dasselbe Muster: Pod 1 soll Output nur streamen, wenn jemand zuschaut, weiß das
aber nicht (der Watcher hängt an Pod 2). Also `client-attach` über den Command-Channel (den Pod 1
abonniert) plus Watcher-Heartbeat; bleiben die Heartbeats aus, schaltet Pod 1 nach TTL wieder ab.
`SignalBroadcaster`s Regel gilt analog: **kein Subscriber ⇒ der Producer zahlt nichts.**

### 3.5 Verworfen

- **Neuer Pod-zu-Pod-Tunnel 1 → 2.** Löst ein Problem, das mit pod-freiem Routing nicht entsteht, und
  bringt eine zweite Topologie-Abhängigkeit in ein Subsystem, das keine hat.
- **Redis-LIST als Mailbox für Kommandos während der Reconnect-Lücke.** Würde ein „yes" auf einen
  Permission-Prompt zustellen, den es drei Minuten später nicht mehr gibt. **Remote-Input muss per
  Design flüchtig sein.** Verlorene Kommandos werden *sichtbar* gemacht (Client steht im Roster als
  offline, die Zeile taucht im Output nicht auf), nicht gepuffert.
- **`remote:whois`-Broadcast zum Erzwingen eines Roster-Refresh.** Von außen provozieren kann man nur,
  was man erreicht — bei stalem Eintrag erreicht man foot gerade nicht, das ist zirkulär. Der
  Heartbeat macht es unnötig. Erst bauen, wenn 30 s messbar zu langsam sind.

## 4. `clientId` — die Voraussetzung, an der alles hängt

`clientId` muss über Reconnect stabil sein und darf **nicht** die WS-Session-Id sein.

**Prozess-stabil**: beim Foot-Start einmal generiert (UUID), lebt so lange wie der Prozess.

- Reconnect (auch auf einen anderen Pod) → gleiche Id, Prozess lebt → transparent.
- Neustart → neue Id. Das ist ehrlich, denn der Arbeitszustand ist ohnehin weg.

Daneben ein menschenlesbares Label (`hostname:~/sources/foo (pid 4711)`), damit man im Handy-UI seine
drei laufenden foots auseinanderhält. Das Label ist Anzeige, die Id ist Identität — nicht vermischen
(vgl. Kit-Identität `(url, path)` statt Name).

## 5. Reconnect-Replay braucht Sequenznummern

Während foot keine WS hatte, wurde nichts publiziert — foot hat die Zeilen aber im 500-Zeilen-Ring.
Also: monotone `seq` pro Client auf `client-output`; beim Re-Announce Replay ab der letzten vom
Watcher bestätigten `seq`, Lücken erkennt die face selbst.

Der Fix sitzt damit **in foot, nicht im Routing** — und genau deshalb funktioniert er unabhängig davon,
auf welchem Pod foot wieder auftaucht. Ist der Rückstand größer als der Ring, meldet der Frame das
explizit (`truncated: true`), statt eine lückenlose Historie vorzutäuschen.

## 6. Autorisierung: „gleicher User" ist richtig, aber nicht genug

Foot hat `client_exec_run` und `client_file_write`. Remote-Attach ist damit faktisch **Shell-Zugriff
auf den Laptop über die Brain-URL**. Daraus folgt:

1. Streng `userId == owner`. Das ist die Stelle, an der `Action.ADMIN` **nicht** greifen darf — kein
   „Tenant-Admin darf alles", keine Impersonation. Abweichung von der sonstigen Regel
   („Admin-Query ohne `isAdmin()`" gilt für *Daten*, nicht für fremde Maschinen).
2. **Opt-in auf Foot-Seite, vorher.** `--remote-control` beim Start bzw. `/remote allow`, bevor man
   losgeht. Ein blockierender Prompt beim ersten Attach wurde **verworfen** — Begründung in §12.1.
3. **Remote-Eingaben immer lokal echoen**, mit Marker (`❯ [remote] …`). Kein stiller Zweitkanal auf
   einem Terminal, das man später wieder liest.
4. Autorisiert wird beim **Listen** und beim **Attach** gegen dieselbe Regel, damit die Liste niemanden
   anbietet, den das Attach ablehnt.

## 7. Der Kanal

Eigener Live-WS-Channel **`clients`** — **nicht** `control` überladen (laut `live-ws.md` §3.1 für
Keepalive, Auth-Refresh, Capability-Handshake reserviert). Beschreibender Name, kein Codename: das ist
ein Bestand plus Kanal, kein Akteur mit eigenem Antrieb.

| Richtung | Frame | Zweck |
|---|---|---|
| foot → brain | `client-announce` | Nach jedem Welcome: clientId, Label, Version, capabilities. Schreibt den Roster-Eintrag |
| foot → brain | `client-heartbeat` | Roster-TTL auffrischen |
| foot → brain | `client-output` | Zeilen-Batch mit `seq` |
| foot → brain | `client-state` | connected / session / busy / uiMode / offener Prompt |
| foot → brain | `client-prompt` | Offene Frage: permission-ask, ask_user, line-prompt |
| face → brain | `client-list` | Roster-Snapshot des eigenen Users |
| face → brain | `client-attach` / `client-detach` | Schaltet Output-Streaming an/ab, Backlog-Replay ab `seq` |
| face → brain | `client-input` | Eine Zeile durch `ChatInputService.submit` |
| face → brain | `client-answer` | Antwort auf ein offenes `client-prompt` |
| face → brain | `client-interrupt` | `requestPause` / `requestStop` |

**Die Prompts sind der eigentliche Nutzen**, nicht das Tippen. Drei Stellen, an denen foot heute
blockiert wartet:

- `PermissionPrompt.TIMEOUT_MS = 25_000` → **deny**. Für „unterwegs" unbrauchbar. Der Timeout muss
  verlängert werden, sobald ein Remote-Watcher attached ist, plus `NOTIFY`-Push. Ohne diese Änderung
  ist das Feature im Hauptszenario wirkungslos.
- `PendingAskUserPicker`
- `PendingLinePrompt`

## 8. UI-Ort

Tab im Chat-Editor neben der Session-Liste. Ein Client ist kein eigenes Objekt-Universum wie Documents,
sondern ein *Peer* zur Session — man wechselt zwischen „meine Sessions" und „meine laufenden Clients".
Ein `clients.html` wäre ein MPA-Entry, der 90 % der Zeit leer ist; auf Mobile ist es ohnehin ein Tab.

`EditorShell` + `VDataList` für die Liste, `<pre>` + Eingabezeile für die Ansicht. Keine
DaisyUI-Klassen außerhalb `src/components/`.

## 9. Umbauten im Bestand

1. **Foot ist heute single-channel by construction.** `VanceWebSocketClient:120` setzt hart
   `new LiveEnvelope("session", …)`, `:193-195` verwirft jeden Nicht-Session-Frame beim Empfang. Beide
   Stellen müssen kanalfähig werden — das ist die einzige nicht-additive Änderung des Plans und sie
   liegt außerhalb der neuen Pakete.
2. **Gemeinsame Mitte aus `DebugRestServer` ziehen**: State-Snapshot als Service, damit REST-Debug und
   WS-Kanal nicht auseinanderdriften. Der Debug-Server bleibt, ruft danach dieselben Methoden.
3. **`ChatTerminal.record()` bekommt einen Listener-Hook** (Push statt Poll) plus `seq`.
4. `LiveWebSocketHandler:147` — ein `case CHANNEL_CLIENTS`.

## 10. Phasen

| Phase | Inhalt | Prüfbar an |
|---|---|---|
| 1 | Mitte extrahieren, `clientId`, `record()`-Hook + `seq` | Unit-Tests foot |
| 2 | `clients`-Channel, Roster, Pub/Sub, `announce`/`list`/`attach`/`output`/`input` | E2E mit zwei Brain-Instanzen + Redis |
| 3 | Prompts + Interrupt + Permission-Timeout-Verlängerung | E2E: Permission-Ask remote beantworten |
| 4 | Web-UI-Tab | Browser |

Phase 3 ist der Grund, warum es das Feature gibt — nicht Phase 2.

## 11. Grenzen von v1

- **Ohne Redis** (`vance.redis.enabled=false`, Default) sind nur Clients auf demselben Pod sichtbar.
  Für Single-Node und lokale Entwicklung korrekt; im Cluster wäre es ein Feature, das mal geht und mal
  nicht. Gehört ehrlich dokumentiert — `documents`/`signals`/`pointers` verhalten sich schon heute so.
- Kein Terminal-Emulator, kein ANSI, keine Fullscreen-Bedienung (§2).
- Keine Persistenz: kein Output-Archiv, keine Kommando-Historie über den Ring hinaus.
- Kein Multi-User: nur der Besitzer, keine Freigabe an Kollegen (§6). Eine spätere Freigabe wäre eine
  Produktentscheidung mit eigener Autorisierung, kein Parameter.
- Kein LLM-Tool. Was eine fremde Shell fernsteuert, bekommt keinen stillen Agenten-Pfad.

## 12. Was beim Bauen anders wurde

### 12.1 Kein blockierender Attach-Prompt — ein Modus-Schalter

Geplant war ein Prompt beim ersten Attach nach dem Muster `PendingPermissionPrompt`. Gebaut ist
stattdessen ein Drei-Wege-Modus (`RemoteControlGate`: `off` / `ask` / `allow`), bei dem `ask`
Ausgabe streamt, Eingabe aber ablehnt, bis am Terminal `/remote allow` läuft.

Zwei Gründe, beide praktisch:

1. Der Attach-Frame kommt auf dem WS-Dispatch-Thread an. Ein blockierender Prompt dort hält den
   Socket an, während Heartbeat und Interrupt weiterlaufen müssten.
2. **Der Fall, für den das Feature existiert, ist genau der ohne Menschen davor.** Ein Prompt, der
   dann immer in die Ablehnung läuft, ist keine Sicherheitsfrage, sondern eine Fehlermeldung mit
   25 Sekunden Verzögerung. Ein Modus, den man *vorher* setzt, ist ehrlicher.

Die Schutzwirkung bleibt: ohne expliziten Akt (`--remote-control` oder `/remote allow`) führt kein
fremd getippter Text aus.

### 12.2 Antwort auf einen Prompt ist eine gewöhnliche Eingabe

Ein eigener `client-answer`-Frame war vorgesehen und ist entfallen. `ChatInputService.submit(line)`
leitet eine Zeile bereits an einen offenen Line-Prompt, an die Permission-Abfrage oder an den
Picker weiter, bevor sie Slash-Dispatch oder Chat erreicht. Ein zweiter Antwortweg hätte diese
Reihenfolge dupliziert und wäre bei der nächsten Prompt-Art aus dem Tritt geraten.
`RemoteClientPrompt.options` trägt deshalb pro Knopf die Zeile, die er einreicht (`"1"`…`"4"`) —
die Oberfläche kann Knöpfe zeigen, ohne dass daran ein eigenes Protokoll hängt.

### 12.3 Foot war single-channel by construction

Wie in §9.1 vermutet, aber schärfer: `VanceWebSocketClient` setzte den Kanal beim Senden hart auf
`"session"` und **verwarf** beim Empfang jeden anderen. Beide Stellen sind jetzt kanalfähig, wobei
Session-Tracking und Reply-Korrelation bewusst dem Session-Kanal vorbehalten bleiben —
Notification-Verkehr durch die Pending-Reply-Tabelle zu schicken hätte einen unbekannten Kanal wie
eine verwaiste Antwort aussehen lassen.

### 12.4 Registrierung des Kanal-Listeners kann nicht in `@PostConstruct`

`RemoteControlService` hängt über `WelcomeHandler` unterhalb von `ConnectionService` im
Wiring-Graphen. Ein `connection.registerChannelListener(...)` in `@PostConstruct` fasst den
`@Lazy`-Proxy an und zieht `ConnectionService` mitten in dessen eigener Erzeugung hoch — der
Kontext startet nicht mehr. Registriert wird deshalb bei der ersten Nutzung
(`triggerAfterWelcome` / `announceNow`).

### 12.5 Was der Code-Review danach fand

Sieben Befunde am eigenen Code, alle bestätigt und behoben — der erste war der
teure:

1. **Prompt-Antwort lief über den Eingabe-Executor.** Der ist einthreadig, ein
   Chat-Submit belegt ihn für den ganzen Roundtrip, und die Permission-Abfrage
   dieses Roundtrips wartet auf genau die Antwort, die sich dahinter einreiht.
   Der Prompt wäre nach fünf Minuten ins Deny gelaufen — im **Vorzeige-Use-Case**
   des Features. `ChatInputService.submitFromRepl` dokumentiert diesen Deadlock
   seit jeher und umgeht ihn; der Remote-Pfad führte ihn wieder ein. Fix: neuer
   Seam `offerToActivePrompt`, Zustellung direkt auf dem Socket-Thread.
2. **Watcher-Identität war für alle gleich** — abgeleitet aus der *eigenen*
   `clientId`. Zwei Geräte teilten einen Eintrag, das erste Detach ließ den
   Stream für das zweite verstummen. `watcherId` wird jetzt vom Brain aus der
   Verbindung gestempelt.
3. **`client-detach` war nicht autorisiert.** Kenntnis einer `clientId` genügte,
   um einen fremden Watcher zu lösen.
4. **`announce` konnte eine fremde `clientId` übernehmen** — der Übernehmende
   bekäme den Routing-Eintrag, der echte Client gälte als unangemeldet. Jetzt
   `409`.
5. Prompt-Knöpfe im Web waren nicht am `inputAllowed`-Gate — die Ablehnung
   landete unsichtbar im fernen Terminal.
6. `truncated` war hart `false`, obwohl der Überlaufpfad Zeilen verwarf.
7. `ConcurrentLinkedQueue.size()` ist O(n) und lief pro Zeile — quadratisch
   genau im Burst, der es auslöst. Jetzt `LinkedBlockingQueue` mit O(1)-Bound.

Drei weitere Befunde betrafen einen parallelen Commit und sind hier nicht
behandelt.

### 12.6 Der Ausbaustand

| Teil | Stand |
|---|---|
| `clients`-Channel, Roster, Pub/Sub, announce/list/attach/output/input/interrupt | gebaut |
| `seq` + Backlog-Replay + Gap-Meldung | gebaut |
| Permission-Prompt remote sichtbar + verlängerter Timeout bei Watcher | gebaut |
| Web-UI-Tab neben der Session-Liste | gebaut, im Browser nicht verifiziert |
| `ask_user` / Line-Prompt als `client-prompt`-Frame | **offen** — beantwortbar sind sie bereits (Eingabe reicht), sie werden nur nicht als Prompt-Karte angekündigt |
| Mobile (`vance-fingers` / facelift) | offen |
