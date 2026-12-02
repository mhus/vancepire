# User-Notification-Side-Channel

> Short, attention-grabbing user pings — "BEEP, done with XXX". Separate
> from the progress side channel (live status, no audio) and from the
> inbox (persistent items with answer lifecycle). Ephemeral, side-channel
> only, no replay.

## 1. Why

Engines, server tools and script runs need a mechanism that
actively nudges the user — terminal bell, browser notification, iOS local
notification — without creating an inbox item for it. Typical triggers:

- A long-running worker process reports "done".
- A Hactar script processes a batch and has run through.
- A sub-engine has gone to `WAITING` and needs user input
  (an inbox item is created separately; the notification informs *additionally*
  via the sound channel).
- A quota limit has been hit or a script crashed
  (`severity=ERROR`).

What it is **not**:

- **No inbox replacement.** If the user is supposed to answer or
  file something, it belongs in the inbox (`specification/user-interaction.md`).
- **No progress replacement.** Token counts, tool boundaries, plan
  updates continue to flow as `process-progress` (silent, not
  intrusive).
- **No audit log.** Whoever misses the frame (offline, asleep, another
  tab) does not see it. Whoever needs persistence: inbox.

## 2. Distinction

| Channel | Purpose | Persist | Audio | Answer? |
|---|---|---|---|---|
| `process-progress` | Live status (metrics/plan/status) | ephemeral | no | no |
| `notify` (this doc) | Attention ping | ephemeral | **yes** | no |
| `inbox-item-added` | Persistent inbox | persistent | no | optional |

## 3. WebSocket message

`MessageType.NOTIFY = "notify"`. Server → client, push-only.

Payload: `NotificationDto`

```
NotificationDto {
  text                 String                   // ≤120 characters recommended
  severity             NotificationSeverity     // INFO | WARN | ERROR
  emittedAt            Instant?                 // server timestamp
  sourceProcessId      String?                  // on process origin
  sourceProcessName    String?
  sourceProcessTitle   String?
  sessionId            String?                  // for deep link
}

enum NotificationSeverity { INFO, WARN, ERROR }
```

The default severity is `INFO`. Server-side `null` is upgraded to `INFO`
in `NotificationService.publish`.

## 4. Routing

**v1: session-bound.** `NotificationService.publish(process, text,
severity)` calls `ClientEventPublisher.publish(sessionId, …)` and the
frame goes to all connections bound to this session. If
the user has no active client for the session, the notification goes
nowhere — no persist, no replay, no email fallback.

User-bound multi-session fan-out (the user has two tabs open in different
sessions) is **v2**. v1 expects the user to be on the owner
session when the process finishes — otherwise they have the
inbox.

## 5. Severity → client rendering

The server only specifies the severity; the client maps it to its platform.
Reference:

| Severity | Foot (terminal) | Web | iOS (Capacitor) |
|---|---|---|---|
| `INFO` | Bell + cyan toast | 600 Hz beep + neutral toast | `.passive` / default sound |
| `WARN` | Bell + yellow toast | 900 Hz beep + warning toast | default + accentuated sound |
| `ERROR` | Bell + red toast | 1200 Hz beep + error toast + `requireInteraction` browser notification | `.timeSensitive` / critical sound (if entitled) |

All three severities trigger the terminal bell (BEL, `\a`) or a
WebAudio beep or an iOS sound — severity only controls the degree of attention
(pitch, banner color, OS interruption level), not whether a
sound occurs.

## 6. Emission paths (server)

| Path | API | Who |
|---|---|---|
| Server tool | `vance_notify(text, severity?)` | LLM in every engine |
| Script | `vance.process.notify(text, severity?)` | Hactar scripts via the ExecutingPhase bridge |
| Java direct | `NotificationService.publish(process, text, severity)` | Engines, tools, internal workers |

The tool and the script API both build internally on
`NotificationService.publish(...)`. There is deliberately no filter (à la `ProgressLevel`)
— a notification is explicit by definition
and the user is meant to see it.

The tool description makes clear: only at notable boundaries (done, wait
ended, escalation), not for chat status — that is progress.

## 7. Client implementation

### 7.1 Foot

`ConnectionService` registers a handler for `notify`. The renderer
writes BEL (`\a` — the OS terminal flashes / beeps) and outputs a
single colored line via JLine:

```
[NOTIFY · INFO]  Worker-1 done: 47 tasks completed
```

Severity → ANSI color. No persist in the scrollback (the toast line
stays, but that is the view layer, not history).

### 7.2 Web (vance-face)

Global WS subscriber in the boot path (`bootWeb.ts`), not in a
single HTML entry of its own — notifications should also arrive in `/documents`,
`/inbox`, `/cortex` etc.

**Hybrid render policy** depending on `document.visibilityState`:

| State | Render path |
|---|---|
| Tab visible | In-app toast (top right, FIFO stack, 4.5 s auto-dismiss). Browsers suppress OS notifications in the focused tab anyway, and the user is looking. |
| Tab hidden + permission `granted` | OS notification via the browser Notification API (notification center / system banner). Click → `/chat?sessionId=…`. |
| Tab hidden + permission missing/denied | Toast as a fallback — is not lost, becomes visible as soon as the user focuses the tab again. |

The **WebAudio beep** runs in every case (provided the `AudioContext` allows it) — sound is helpful independent of the platform. Permission is requested **lazily** on the first frame (never up front); in a hidden tab the browser typically queues the prompt until the next focus, which is fine.

The in-app toast is thus no longer a parallel second channel, but fallback + active-tab view. A pure toast implementation without a native notification would leave the user silent in the background — pure native without a toast would be suppressed in the active tab and lose users without permission.

### 7.3 Facelift (Capacitor / iOS)

Facelift is a thin Capacitor wrapper around the deployed Vue web UI:
one WKWebView per account that executes the website. The
WS connection lives **in the WebView** — so the website takes over
its own notifications (WebAudio beep + in-app toast from §7.2) without any
additional Capacitor layer.

Native background banners (`@capacitor/local-notifications` or similar)
are deliberately **not** there in v1: when the app is in the background, the
WKWebView is suspended, the WS is dead, and the notification goes
nowhere anyway per §4. Real background push would require web push
(service worker) + APNs on the server side — that does not fit the
"ephemeral, session-bound, no persist" model and is deferred beyond
v1. For persistent pings → inbox + email/push channel in the
inbox notification dispatcher.

### 7.4 Mobile (vance-fingers)

v1 stub — no audio, no system banner. Tracking only for the later
Expo notifications integration: an empty subscriber hook that currently does nothing on
a `notify` frame. v2 uses
`expo-notifications`.

## 8. v1 scope

**In:**

- `MessageType.NOTIFY` + `NotificationDto` + `NotificationSeverity` in
  `vance-api` (including `@GenerateTypeScript`).
- `NotificationService` in `vance-brain/notification/` (analogous to
  `ProgressEmitter`).
- Server tool `vance_notify` + tool description.
- Script API `vance.process.notify(...)` via `VanceScriptApi.ScriptProcessApi`
  + bridge in Hactar `ExecutingPhase`.
- Foot handler with bell + colored toast line.
- Web handler with WebAudio + in-app toast + browser notification.
- Facelift inherits the WebView-internal notifications of the website — no
  Capacitor wiring of its own in v1.
- Spec + CLAUDE.md reference.

**Out:**

- User-bound multi-session fan-out (v2; v1 is session-bound).
- Persistence / late-join replay (ephemeral by definition — use the inbox).
- Per-user notify settings / quiet hours (that is an inbox matter; a
  notification is always transient and respects nothing).
- Mobile (`vance-fingers`) — v2.
- Native iOS background banner (web push / APNs) — v2; v1 Facelift
  renders only the WebView-internal notifications.
- Email channel — explicitly not. Whoever wants email posts an inbox item.

## 9. Examples

### Script reports batch done

```javascript
// hactar script
const rows = vance.documents.list({ folder: "input" });
for (const r of rows) { /* process */ }
vance.process.notify(`Batch done: ${rows.length} documents processed`);
```

→ Foot: bell + `[NOTIFY · INFO]  arthur · worker-1: Batch done: …`
→ Web: 600 Hz beep + toast at the bottom right.

### Engine reports a critical error

```java
notificationService.publish(process,
    "LLM provider returned 401 — check credentials",
    NotificationSeverity.ERROR);
```

→ iOS: system banner with sound (`timeSensitive`).
→ Web: 1200 Hz beep + red toast + browser notification that is not
auto-dismissed.

## 10. Implementation order

1. `MessageType.NOTIFY` + `NotificationDto` + `NotificationSeverity` in
   `vance-api/notification/` (with `@GenerateTypeScript("notification")`).
2. `NotificationService` in `vance-brain/notification/` — the only push
   point, builds the source block from `ThinkProcessDocument`, defaults
   severity to `INFO`.
3. Server tool `vance_notify` + tool manual.
4. `VanceScriptApi.ScriptProcessApi.notify(...)` + `ExecutingPhase`
   bridge (BiConsumer as for `progress`).
5. Foot client: handler in `ConnectionService` + JLine renderer.
6. Web client: boot subscriber + Pinia store + WebAudio beep +
   browser notification.
7. Facelift: no wiring of its own in v1 — the WebView-internal toast/beep from
   §7.2 is sufficient.
8. Unit test `NotificationServiceTest`.
