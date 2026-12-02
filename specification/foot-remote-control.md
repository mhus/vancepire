# Vancetope — Foot Remote Control

> Remote control of running CLI clients via the existing brain WebSocket.
> See also: [live-ws](live-ws.md) (envelope, channel inventory),
> [foot-sandbox](foot-sandbox.md) (permission gate whose prompt becomes
> answerable remotely here), [signals-channel](signals-channel.md) (the same
> channel design).
> Status: v1 built, not yet verified in the browser.

> Derivation, rejected paths and deviations during the build:
> planning/archive/foot-remote-control.md.

---

## 1. What for

Foot runs on the laptop and works. The human is on the go. Remote control
makes visible what the client is currently doing, and operable where it is **waiting**.

The valuable moment is not typing a chat message, but an
open sandbox prompt: `client_exec_run` wants to do something for which no rule
exists, and without an answer it lapses into a deny after 25 seconds. Exactly
this point is reachable from the phone.

## 2. What it is not

**No terminal mirror.** *Lines* are transmitted (`ChatTerminal.Line` with
level and sequence number), no ANSI byte stream. Foot operates no PTY; for
a real mirror it would have to be hung under a PTY master. The only
gain of a terminal emulator would be the Lanterna fullscreen UI — and that is
deliberately locked remotely (§6).

Consequence for the surface: a `<pre>` in monospace, colored by
`level` with the theme of the web UI. **No `xterm.js` dependency.**

## 3. Channel

A Live-WS channel of its own **`clients`** (`LiveChannels.CLIENTS`), not
`control` — which per [live-ws](live-ws.md) §3.1 is reserved for keepalive,
auth refresh and capability handshake.

All frames are **notifications**. There is no request/reply and thus no
cross-pod RPC; the effect of a command appears in the output stream that the
watcher has subscribed to anyway.

| Direction | Frame | Purpose |
|---|---|---|
| foot → brain | `client-announce` | After every WELCOME: clientId, label, version, capabilities |
| foot → brain | `client-heartbeat` | Refresh roster TTL; payload is the state |
| foot → brain → watcher | `client-output` | Line batch with `seq` |
| foot → brain → watcher | `client-state` | Connection, session, UI mode, busy |
| foot → brain → watcher | `client-prompt` | Client waits for an answer |
| watcher → brain | `client-list` | Request roster → reply `client-roster` |
| watcher → brain → foot | `client-attach` / `client-detach` | Output streaming on/off, replay from `sinceSeq` |
| watcher → brain → foot | `client-input` | One line, as typed at the JLine prompt |
| watcher → brain → foot | `client-interrupt` | Pause or stop |

## 4. Independent of session and project

A client is reachable **as soon as its WebSocket stands** — without a bound
session, without a project. This is not a convenience, but a prerequisite: a
foot that is currently working should be operable, no matter on what.

The precedent is `profile=daemon`, which has always registered without a session.
The difference is the key: daemons are
project-scoped, remote clients are **user-scoped**.

## 6. `clientId` and reconnect

`clientId` is **process-stable**, not the WS session id:

- Reconnect (also to another pod) → same id, the process lives.
- Restart → new id. This is honest, the working state is gone anyway.

`ChatTerminal` assigns a monotone `seq` per line, independent of the
500-line ring. On attach foot delivers from `sinceSeq` onwards; if the ring
did not reach back, the batch carries `truncated=true` — the gap is **reported**,
not disguised by a shorter list.

The same applies during running operation: the send queue is bounded, and
an overflow sets `truncated` on the next batch. The watcher should not have to
derive the gap from a `seq` jump — otherwise every consumer has to implement
the continuity check correctly, and whoever forgets shows a
gappy log as complete.

Commands that fall into a reconnect gap are **lost and stay lost**.
A queue would deliver a "yes" to a permission prompt that no longer exists
minutes later.

## 7. What is locked remotely

While `uiMode == FULLSCREEN` (Lanterna excursion) foot rejects input and
says why. Two reasons: the excursion owns the TTY exclusively, JLine does not
read — and a remotely triggered fullscreen would hijack the screen of a machine
in front of which nobody sits.

The rejection comes as text from the client (`inputBlockedReason`) and is displayed
unchanged; the surface does not guess.

## 8. Authorization

Attaching to a foot is practically shell access to its machine.
Therefore two independent barriers.

**Server-side: only the owner.** The roster lies under the user id, so a
client of another user is not rejected but *not found*
— the answer is `404`, not `403`. **No** admin override applies here; this is
the place where "tenant admin may do everything" does not apply.

Frames **from the client** are assigned via the socket binding of the announce,
never via the `clientId` in the payload. Otherwise an arbitrary connection
could overwrite the roster row of a foreign client or forge output.

**Client-side: `vance.remote.mode`.**

| Mode | Meaning |
|---|---|
| `off` | The client never announces, it is not listable. `--no-remote-control` |
| `ask` (default) | Announces and streams output, **rejects input** until `/remote allow` runs locally |
| `allow` | Accepts input immediately. `--remote-control` — the mode you set *before* you leave |

The mode can also be stored **per project** — `defaults.remoteControl` in
`.vancetope/config.yaml`, like `recipe` or `sandbox` next to it:

```yaml
defaults:
  remoteControl: allow   # off | ask | allow (true/false as alias for allow/off)
```

Precedence as everywhere in foot: `application.yaml < .vancetope/config.yaml <
CLI`. `--remote-control`/`--no-remote-control` thus beat the file.
The field is **nullable** and not pre-set to `ask`: a project that says nothing
must not silently pull a client back from an `allow` that
`application.yaml` set. An unknown value falls back to `ask` —
a typo never widens access.

Deliberately **no** blocking prompt on first attach: the case for which the
feature exists is the one without a human in front, and a prompt that then always runs into
rejection is not a security question, but a delayed
error message.

**Every accepted line is echoed locally** (`❯ [remote] …`). A silent
second channel into a terminal that someone reads later is ruled out.

Two details that follow from the same rule:

- A `client-announce` for a `clientId` that already belongs to another user
  is rejected with `409`. The ids are random enough that this is no
  realistic attack — but the consequence would be severe: the taker-over
  would own the routing entry, the frames of the real client would count as
  "unannounced", and its owner could no longer reach their own machine.
- **`client-detach` is authorized like every other watcher frame.** Otherwise
  knowing a `clientId` would suffice to detach the watcher of a stranger
  and make their client fall silent.

The watcher identity (`RemoteAttachRequest.watcherId`) is set **by the brain** from
the connection, never by the sender. The client counts its watchers by it; a
value supplied by the sender would let one watcher sign off the other.

## 9. Prompts

If a client blocks on a question, a `client-prompt` goes to the watchers —
with text, subject and the selectable answers.

**An answer is an ordinary input.** Every option carries the line that
submits it (`"1"`…`"4"`); the client routes it via its normal
input path to the waiting prompt. There is no second answer protocol that
could get out of step with the menu.

**A prompt answer does not run via the input executor, however.** That one is
single-threaded, and a chat submit occupies it for the whole round trip —
including the tool call whose permission prompt waits for exactly this answer.
The answer would queue up behind it and the prompt would run into a deny. It is therefore delivered directly on the socket thread
(`ChatInputService.offerToActivePrompt`, non-blocking). The same trap
has always been circumvented by `submitFromRepl` for the local REPL.

Because an answer is input, it is also subject to the mode gate of §8: in
`ask` without `/remote allow` the buttons are **disabled**, with a visible
reason. An active button whose rejection lands only in the remote terminal
would be worse than none at all.

The sandbox prompt got **two** adjustments for this:

1. An attached watcher counts as an answer surface. Without that, a foot without a
   live region could never be unlocked from the road.
2. The timeout follows the answer surface: 25 s locally, `vance.remote.prompt-timeout`
   (default 5 min) as soon as someone is watching. The 25 s are tailored to
   someone at the keyboard and would reject before a notification is read.

v1 announces only the permission prompt as a prompt card; `ask_user` and
line prompts are already answerable (an input line suffices), but do not yet
appear as a card of their own.

## 10. Surface

A **Clients** tab next to the session list in the chat editor (`PickerView`). A
running client is a *peer* of the session — one switches between "what have
I talked to" and "what is running for me right now". An HTML entry of its own would be a
page that is mostly empty.

List, line stream, status line, input line, prompt card,
pause/stop/detach. The tab deliberately ignores the project selection of the sidebar.

## 11. Configuration

| Property | Default | Meaning |
|---|---|---|
| `vance.remote.mode` | `ask` | see §8 |
| `vance.remote.heartbeat` | 30 s | Roster refresh |
| `vance.remote.flush-interval` | 250 ms | Line batching |
| `vance.remote.max-batch-lines` | 200 | Lines per frame |
| `vance.remote.prompt-timeout` | 5 min | Prompt window with an attached watcher |
| `vance.remote.roster-heartbeat-ms` (brain) | 30000 | TTL refresh of the roster keys |

CLI: `--remote-control`, `--no-remote-control`.
Project: `defaults.remoteControl` in `.vancetope/config.yaml` (see §8).
Slash: `/remote status\|allow\|deny\|on\|off`.

## 12. Not in v1

No terminal emulator and no ANSI. No fullscreen operation. No
persistence (no output archive beyond the ring). No sharing with other
users — only the owner. **No LLM tool**: what remotely controls a foreign shell
gets no silent agent path. Mobile (`vance-fingers`/facelift) follows.
