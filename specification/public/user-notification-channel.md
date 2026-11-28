# User-Notification-Side-Channel

> Short, attention-grabbing user pings — "BEEP, fertig mit XXX". Separate
> from the progress side-channel (live status, no audio) and from the
> inbox (persistent items with answer lifecycle). Flüchtig, side-channel
> only, no replay.

## 1. Wozu

Engines, server-tools, and skript-runs brauchen einen Mechanismus, der
den User aktiv anstupst — Terminal-Bell, Browser-Notification, iOS-Local-
Notification — ohne dass dafür ein Inbox-Item entsteht. Typische Auslöser:

- Ein lange laufender Worker-Process meldet "fertig".
- Ein Hactar-Skript verarbeitet einen Batch und ist durchgelaufen.
- Eine Sub-Engine ist in `WAITING` gegangen und braucht User-Input
  (Inbox-Item entsteht separat; die Notification informiert *zusätzlich*
  über den Sound-Kanal).
- Ein Quota-Limit ist gerissen oder ein Skript abgestürzt
  (`severity=ERROR`).

Was es **nicht** ist:

- **Kein Inbox-Replacement.** Wenn der User etwas beantworten oder
  ablegen soll, gehört das in die Inbox (`specification/public/user-interaction.md`).
- **Kein Progress-Replacement.** Token-Counts, Tool-Boundaries, Plan-
  Updates fließen weiterhin als `process-progress` (lautlos, nicht
  intrusive).
- **Kein Audit-Log.** Wer das Frame verpasst (offline, schliefen, anderer
  Tab), sieht es nicht. Wer Persistenz braucht: Inbox.

## 2. Abgrenzung

| Kanal | Zweck | Persist | Audio | Antwort? |
|---|---|---|---|---|
| `process-progress` | Live-Status (Metrics/Plan/Status) | flüchtig | nein | nein |
| `notify` (dieses Doc) | Aufmerksamkeits-Ping | flüchtig | **ja** | nein |
| `inbox-item-added` | Persistenter Posteingang | persistent | nein | optional |

## 3. WebSocket-Message

`MessageType.NOTIFY = "notify"`. Server → Client, push-only.

Payload: `NotificationDto`

```
NotificationDto {
  text                 String                   // ≤120 Zeichen empfohlen
  severity             NotificationSeverity     // INFO | WARN | ERROR
  emittedAt            Instant?                 // Server-Zeitstempel
  sourceProcessId      String?                  // bei Process-Origin
  sourceProcessName    String?
  sourceProcessTitle   String?
  sessionId            String?                  // für Deep-Link
}

enum NotificationSeverity { INFO, WARN, ERROR }
```

Default-Severity ist `INFO`. Server-seitig wird `null` zu `INFO` upgrade
in `NotificationService.publish`.

## 4. Routing

**v1: session-bound.** `NotificationService.publish(process, text,
severity)` ruft `ClientEventPublisher.publish(sessionId, …)` und der
Frame geht an alle Connections, die dieser Session gebunden sind. Hat
der User keinen aktiven Client für die Session, läuft die Notification
ins Leere — kein Persist, kein Replay, kein Email-Fallback.

User-bound Multi-Session-Fanout (User hat zwei Tabs in unterschiedlichen
Sessions offen) ist **v2**. v1 erwartet, dass der User auf der Owner-
Session ist, wenn der Process fertig wird — andernfalls hat er die
Inbox.

## 5. Severity → Client-Rendering

Server gibt nur die Severity vor; der Client mapt auf seine Plattform.
Referenz:

| Severity | Foot (Terminal) | Web | iOS (Capacitor) |
|---|---|---|---|
| `INFO` | Bell + cyan Toast | 600 Hz Beep + neutraler Toast | `.passive` / default sound |
| `WARN` | Bell + gelber Toast | 900 Hz Beep + warnender Toast | default + akzentuierter Sound |
| `ERROR` | Bell + roter Toast | 1200 Hz Beep + Error-Toast + `requireInteraction` Browser-Notification | `.timeSensitive` / kritischer Sound (wenn entitled) |

Alle drei Severities lösen die Terminal-Bell (``) bzw. einen
WebAudio-Beep bzw. einen iOS-Sound aus — Severity steuert nur Auffallens-
Stärke (Tonhöhe, Banner-Farbe, OS-Interruption-Level), nicht ob ein
Sound kommt.

## 6. Emission-Pfade (Server)

| Pfad | API | Wer |
|---|---|---|
| Server-Tool | `vance_notify(text, severity?)` | LLM in jeder Engine |
| Skript | `vance.process.notify(text, severity?)` | Hactar-Skripte über die ExecutingPhase-Bridge |
| Java-direkt | `NotificationService.publish(process, text, severity)` | Engines, Tools, interne Worker |

Das Tool und die Skript-API bauen beide intern auf
`NotificationService.publish(...)` auf. Filter (à la `ProgressLevel`)
gibt es bewusst nicht — eine Notification ist per Definition explizit
und der User soll sie sehen.

Tool-Description macht klar: nur an notable boundaries (fertig, Wait
beendet, Eskalation), nicht für Chat-Status — das ist Progress.

## 7. Client-Implementierung

### 7.1 Foot

`ConnectionService` registriert einen Handler für `notify`. Der Renderer
schreibt `` (BEL — der OS-Terminal flasht / piept) und gibt eine
einzelne farbige Zeile via JLine ans Output:

```
[NOTIFY · INFO]  Worker-1 fertig: 47 Tasks erledigt
```

Severity → ANSI-Farbe. Kein Persist in der Scrollback (die Toast-Zeile
bleibt, aber das ist View-Layer, nicht History).

### 7.2 Web (vance-face)

Globaler WS-Subscriber im Boot-Pfad (`bootWeb.ts`), nicht in einem
einzelnen eigener HTML-Entry — Notifications sollen auch in `/documents`,
`/inbox`, `/cortex` etc. ankommen.

**Hybrid-Render-Policy** abhängig von `document.visibilityState`:

| Zustand | Render-Pfad |
|---|---|
| Tab visible | In-App-Toast (oben rechts, FIFO-Stack, 4.5s Auto-Dismiss). Browser unterdrücken OS-Notifications im fokussierten Tab eh, und der User schaut hin. |
| Tab hidden + Permission `granted` | OS-Notification via Browser Notification API (Notification Center / System-Banner). Click → `/chat?sessionId=…`. |
| Tab hidden + Permission fehlt/denied | Toast als Fallback — geht nicht verloren, wird sichtbar sobald der User den Tab wieder fokussiert. |

**WebAudio-Beep** fährt in jedem Fall (sofern der `AudioContext` es zulässt) — Sound ist plattformunabhängig hilfreich. Permission wird **lazy** beim ersten Frame angefragt (nie up-front); im hidden-Tab queuet der Browser den Prompt typischerweise bis zum nächsten Focus, was OK ist.

Der In-App-Toast ist also kein paralleler zweiter Kanal mehr, sondern Fallback + Aktiv-Tab-Sicht. Reine Toast-Implementierung ohne native Notification würde den User im Hintergrund stumm lassen — reine native ohne Toast würde im aktiven Tab unterdrückt werden und User ohne Permission verlieren.

### 7.3 Facelift (Capacitor / iOS)

Facelift ist ein dünner Capacitor-Wrapper um die deployte Vue-Web-UI:
pro Account ein eigener WKWebView, der die Website ausführt. Die
WS-Verbindung lebt **in der WebView** — daher übernimmt die Website
ihre eigenen Notifications (WebAudio-Beep + In-App-Toast aus §7.2) ohne
zusätzliche Capacitor-Schicht.

Native Background-Banner (`@capacitor/local-notifications` o.ä.)
gibt es in v1 bewusst **nicht**: Wenn die App im Hintergrund ist, ist
die WKWebView suspended, der WS ist tot, und die Notification läuft
gemäß §4 sowieso ins Leere. Echte Background-Push würde Web Push
(Service-Worker) + APNs auf Server-Seite verlangen — das passt nicht
zum "flüchtig, session-bound, kein Persist"-Modell und ist nach v1
verschoben. Für persistente Pings → Inbox + Email/Push-Channel im
Inbox-Notification-Dispatcher.

### 7.4 Mobile (vance-fingers)

v1 Stub — kein Audio, kein System-Banner. Tracking nur für die spätere
Expo-Notifications-Integration: ein leerer Subscriber-Hook, der bei
einem `notify`-Frame aktuell nichts macht. v2 nutzt
`expo-notifications`.

## 8. v1-Scope

**Drin:**

- `MessageType.NOTIFY` + `NotificationDto` + `NotificationSeverity` in
  `vance-api` (incl. `@GenerateTypeScript`).
- `NotificationService` in `vance-brain/notification/` (analog
  `ProgressEmitter`).
- Server-Tool `vance_notify` + Tool-Description.
- Skript-API `vance.process.notify(...)` via `VanceScriptApi.ScriptProcessApi`
  + Bridge in Hactar `ExecutingPhase`.
- Foot-Handler mit Bell + farbiger Toast-Zeile.
- Web-Handler mit WebAudio + In-App-Toast + Browser-Notification.
- Facelift erbt die WebView-internen Notifications der Website — kein
  eigenes Capacitor-Wiring v1.
- Spec + CLAUDE.md-Referenz.

**Draußen:**

- User-bound Multi-Session-Fanout (v2; v1 ist session-bound).
- Persistenz / Late-Join-Replay (per Definition flüchtig — Inbox nutzen).
- Per-User Notify-Settings / Quiet-Hours (das ist Inbox-Sache; eine
  Notification ist immer transient und respektiert nichts).
- Mobile (`vance-fingers`) — v2.
- Native iOS-Background-Banner (Web Push / APNs) — v2; v1-Facelift
  rendert nur die WebView-internen Notifications.
- Email-Channel — explizit nicht. Wer Email will, postet ein Inbox-Item.

## 9. Beispiele

### Skript meldet Batch-Done

```javascript
// hactar-Skript
const rows = vance.documents.list({ folder: "input" });
for (const r of rows) { /* process */ }
vance.process.notify(`Batch fertig: ${rows.length} Dokumente verarbeitet`);
```

→ Foot: Bell + `[NOTIFY · INFO]  arthur · worker-1: Batch fertig: …`
→ Web: 600 Hz Beep + Toast unten rechts.

### Engine meldet kritischen Fehler

```java
notificationService.publish(process,
    "LLM-Provider lieferte 401 — Credentials prüfen",
    NotificationSeverity.ERROR);
```

→ iOS: System-Banner mit Sound (`timeSensitive`).
→ Web: 1200 Hz Beep + roter Toast + Browser-Notification, die nicht
auto-dismissed.

## 10. Umsetzungs-Reihenfolge

1. `MessageType.NOTIFY` + `NotificationDto` + `NotificationSeverity` in
   `vance-api/notification/` (mit `@GenerateTypeScript("notification")`).
2. `NotificationService` in `vance-brain/notification/` — einziger Push-
   Punkt, baut Source-Block aus `ThinkProcessDocument`, defaultet
   Severity auf `INFO`.
3. Server-Tool `vance_notify` + Tool-Manual.
4. `VanceScriptApi.ScriptProcessApi.notify(...)` + `ExecutingPhase`-
   Bridge (BiConsumer wie für `progress`).
5. Foot-Client: Handler in `ConnectionService` + JLine-Renderer.
6. Web-Client: Boot-Subscriber + Pinia-Store + WebAudio-Beep +
   Browser-Notification.
7. Facelift: kein eigenes Wiring v1 — WebView-internes Toast/Beep aus
   §7.2 ist hinreichend.
8. Unit-Test `NotificationServiceTest`.
