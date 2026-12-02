# Vancetope — Session Lifecycle

> Defines the status set for sessions and engines (think processes), the typed lifecycle properties of a session, the suspend/archive/close behavior depending on the trigger, auto-restart and manual resume after forced suspends, as well as the user-facing metadata (title/icon/color/tags/pin) and the search infrastructure that make sessions portable as long-lived knowledge containers.
>
> This spec consolidates the statements previously scattered across [architecture-scopes-clients §2](architecture-scopes-clients.md), [execution-and-persistence §3 + §5](execution-and-persistence.md) and [think-engines §3 + §5 + §6](think-engines.md). Where something there contradicts (in particular the blanket suspend cascade, the mixing of logout with session close, the two-mode view interactive/autonomous, as well as the original "sessions will soon be deleted" assumption), **this file** applies.

---

## 1. Three driving use cases

Three kinds of sessions that differ not in the engine, but in the *lifecycle behavior*:

| | **Assistant session** | **Event-driven session** | **Long-running session** |
|---|---|---|---|
| Who / what starts it? | User via local client | Event (cron, webhook, ...) | User |
| Typical profile | `foot` | (profile-free or own trigger profile) | `web` / `mobile` |
| Client at start? | yes | no | optional |
| Client during the run? | yes, sequential | no | optional, may go away |
| Disconnect behavior | Engine continues, idle sweep parks after throttle | n/a | Engine continues |
| Pause/steer by user? | yes, directly | no (or via monitor reattach) | yes, directly or via monitor reattach |
| Termination | Logout / idle sweep | all engines idle → auto-close | Goal reached / idle sweep |
| Default end state | `ARCHIVED` (resumable) | `CLOSED` (terminal) | `ARCHIVED` (resumable) |
| Typical tasks | Coding, research dialog | News gathering, reporting, routine jobs | Multi-step research, data gathering, longer analysis |

**Important insight:** "assistant vs. autonomous" is no axis of its own. The difference lies in the **lifecycle properties** of the session (§5), which are typically derived from the **profile** (§6), but persisted decoupled from it.

**User sessions are long-lived.** A `foot`/`web`/`mobile` session is by default **no throwaway container**, but a knowledge artifact: working sessions ("do this, fix that") represent in the end the de facto spec of what was done; discussion sessions ("how do we best do X?") can be taken up again weeks later. Both are **archived, not deleted** — see §11. Hard auto-close stays reserved for `daemon` and event-driven triggers, which carry no human memory.

---

## 2. Three orthogonal axes

```
SessionStatus    INIT ──► RUNNING ⇄ IDLE ──suspend──► SUSPENDED ┬─[onSuspend=KEEP,  transitionAt]─► ARCHIVED ─reactivate─► IDLE
                                                                ├─[onSuspend=CLOSE, transitionAt]─► CLOSED
                                                                └─[abandoned-detection]──────────► CLOSED
                                                                            ARCHIVED ─user-delete─► CLOSED

BindStatus               bound  ⇄  unbound       (connection binding; orthogonal to the status)

EngineStatus             INIT ──► RUNNING ⇄ IDLE ⇄ BLOCKED   (engine-internal)
                                          └──► PAUSED / SUSPENDED ──resume──► IDLE
                                          └──► CLOSED (terminal)
```

`BindStatus` is *no* lifecycle status, but an orthogonal boolean (`SessionDocument.boundConnectionId != null`). A session can be `bound` or `unbound` in any lifecycle status, with two invariants: **`status=CLOSED` ⇒ `unbound`** and **`status=ARCHIVED` ⇒ `unbound`**. The order in `closeWithCascade` and `archiveWithCascade` (first the `engine.stop` cascade, then `unbind`, then status transition) maintains them.

`EngineStatus` is the status of a single think process. A session aggregates over all its engines (see §7), but additionally has a *lifecycle status of its own*, because suspend / archive / close are also actions *on* the session document, not only consequences of engine actions.

---

## 3. Engine status set (7 statuses)

| Status | Meaning | Auto-wakeup on new pending msg? | Who is "up"? |
|---|---|---|---|
| `INIT` | Default on creation, before `engine.start()` | n/a | — |
| `RUNNING` | Engine is currently driving a turn | (running) | — |
| `IDLE` | Between turns, pending queue empty | **yes** | nobody |
| `BLOCKED` | Engine asked a question via the inbox and waits for the answer | **yes** (the answer arrives as a pending msg) | user |
| `PAUSED` | User explicitly paused | no | user (must send `resume`) |
| `SUSPENDED` | System has stopped (cascade from session suspend or admin suspend) | no | system (resume through session resume / manual resume) |
| `CLOSED` | Terminal | (terminal) | — |

`closeReason` as an auxiliary field to `CLOSED`: `DONE` (goal reached) / `INCOMPLETE` (engine terminated without goal — e.g. tool iteration budget used up) / `STOPPED` (user/parent stop via `engine.stop`) / `FORCE` (force stop of a stuck process, §12.1 — `CLOSED` written off-lane, `engine.stop` did not run) / `STALE` (engine version mismatch, stuck) / `ARCHIVED` (session went to `ARCHIVED`, engine was shut down in the process) / `USER_DELETE` (session hard delete from the archive) / `ABANDONED` (abandoned detection, §9.1) / `AUTO_CLOSE` (`onSuspend=CLOSE` sweeper path, §9). Controls no behavior — only audit/UI.

**Wakeup profile as a layer:** the lane scheduler decides solely by the status whether an incoming pending message triggers a turn. `IDLE` and `BLOCKED` → wakeup. `PAUSED` and `SUSPENDED` → the pending message is appended, but no lane run. That is the core invariant that separates `IDLE`/`BLOCKED` from `PAUSED`/`SUSPENDED`.

**`PAUSED` vs. `SUSPENDED`:** the same wakeup behavior (no auto), but different triggers and different resume triggers:
- `PAUSED` → user stopped; wakeup only through user action (`process-resume`).
- `SUSPENDED` → system stopped; wakeup typically through session resume cascade or manual resume (§10).

**`INIT` is transient:** only `engine.start()` is allowed in status `INIT`. Other lifecycle calls (`pause`, `stop`, `steer`, `resume`) → 409. After `start()` the status changes to `IDLE` (or directly `RUNNING` if `start` drives a first turn).

---

## 4. Session status set (6 statuses)

| Status | Meaning |
|---|---|
| `INIT` | Session created, bootstrap (create chat process, start engine) not yet completed |
| `RUNNING` | At least one engine is `RUNNING`, or an engine is `IDLE/BLOCKED` with a non-empty pending queue |
| `IDLE` | All non-`CLOSED` engines are in `IDLE` or `SUSPENDED`, or the session has (still) no engines |
| `SUSPENDED` | The session is externally stopped — all engines went to `SUSPENDED` in the cascade. Transient: when `transitionAt` expires, it goes to `ARCHIVED` or `CLOSED` (depending on `onSuspend`); if a resume comes before, it goes back to `IDLE`/`RUNNING` |
| `ARCHIVED` | Long-term storage. All engines `CLOSED` (`closeReason=ARCHIVED`), pending queues emptied. Conversation history and user metadata remain. There is no auto-wakeup; only an explicit user `reactivate` (§11.2) reactivates the session. The UI default filter hides `ARCHIVED` |
| `CLOSED` | Terminal. All engines `CLOSED`, no resume possible any more, afterwards eligible for hard delete. Reached only through (a) explicit user delete from `ARCHIVED`, (b) `onSuspend=CLOSE` profile (daemon/event-driven), or (c) abandoned detection (§9.1) |

`RUNNING` and `IDLE` are **derivable rollups** over the engine statuses and are updated along with every engine status change (listener on `ThinkProcessStatusChangedEvent`). `INIT` / `SUSPENDED` / `ARCHIVED` / `CLOSED` are on the other hand **lifecycle points of their own** of the session, set by explicit operations.

`BLOCKED` and `PAUSED` on an engine count as "session is busy" — the session stays in `RUNNING`, because the user is up and idle sweepers should not grab it.

---

## 5. Lifecycle properties on the session

Four typed properties on the `SessionDocument`, resolved at `session-create` from the recipe cascade (see §6) and then **immutable**:

| Property | Values | Meaning |
|---|---|---|
| `onDisconnect` | `SUSPEND` / `KEEP_OPEN` / `CLOSE` | What happens when the bound client goes away? |
| `onIdle` | `SUSPEND` / `NONE` | What happens when all engines are idle longer than `idleTimeoutMs`? |
| `onSuspend` | `KEEP` / `CLOSE` | What happens after the `SUSPENDED` phase expires? `KEEP`: after `suspendKeepDurationMs` → `ARCHIVED` (long-term storage, resumable). `CLOSE`: after `suspendKeepDurationMs` → `CLOSED` (terminal). `CLOSE` is for daemon/event-driven sessions that carry no human memory |
| `idleTimeoutMs` | Duration | With `onIdle=SUSPEND`: idle time before trigger. Ignored if `onIdle=NONE`. |
| `suspendKeepDurationMs` | Duration | With `onSuspend=KEEP`: time in SUSPENDED until the transition to ARCHIVED. With `onSuspend=CLOSE`: time in SUSPENDED until the transition to CLOSED. Both via `transitionAt` stamp (§9). |

The entire lifecycle behavior of the session can be expressed by the combination of these five values. Lifecycle code reads *only* these fields; the profile string is **not** read by the lifecycle machine.

### Typical combinations

| Use case | onDisconnect | onIdle | onSuspend | idleTimeout | suspendKeep | Auto end state |
|---|---|---|---|---|---|---|
| `foot` assistant | `KEEP_OPEN` | `SUSPEND` | `KEEP` | 1 h | 24 h | `ARCHIVED` |
| `web` / `mobile` | `KEEP_OPEN` | `SUSPEND` | `KEEP` | 30 min | 24 h | `ARCHIVED` |
| `daemon` tool relay | `CLOSE` | `NONE` | n/a | — | — | `CLOSED` (directly from disconnect) |
| Event-driven job | `KEEP_OPEN` | `SUSPEND` | `CLOSE` | 0 | 0 | `CLOSED` |
| Long-running research | `KEEP_OPEN` | `SUSPEND` | `KEEP` | 4 h | 7 days | `ARCHIVED` |

The values are examples. `onDisconnect=KEEP_OPEN` + `onIdle=SUSPEND` + `idleTimeoutMs=0` is the trick for "session closes by itself as soon as it does nothing any more" (event-driven), without our needing a fourth enum value.

**Why `foot` is no longer `SUSPEND`:** the original thought was "CLI gone ⇒ `client_*` tools gone ⇒ engine can do nothing any more ⇒ park immediately". That is too pessimistic: first, dynamic tools (MCP, external services) have the same "can disappear at any time" problem, so the engine layer must be able to treat "tool not available" as a clean error anyway (engine decides: re-plan, escalate to user, block). Second, there is enough work without `client_*` (research, LLM-only turns, server tools) that a disconnect suspend would choke off. With `KEEP_OPEN` + `idleTimeout=1h` the session continues to run as long as it has something to do; as soon as it rests and nobody pings (see §7), the idle sweep parks it cleanly.

---

## 6. Property resolution: recipe-driven, profile as default supplier

Recipes carry the lifecycle defaults — *within* their existing `profiles:` block (see [recipes §6a](recipes.md)). There is **no** hard-coded profile→default table in the brain; the `default` recipe in `recipes.yaml` is the global fallback source.

### Schema in the recipe

```yaml
arthur:
  engine: arthur
  profiles:
    foot:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 3600000              # 1h
        suspendKeepDurationMs: 86400000     # 24h
    web:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 1800000              # 30min
        suspendKeepDurationMs: 86400000
    mobile:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 1800000
        suspendKeepDurationMs: 86400000
    daemon:
      session:
        onDisconnect: CLOSE
    default:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: KEEP
        idleTimeoutMs: 1800000
        suspendKeepDurationMs: 86400000

event-news:
  engine: vogon
  profiles:
    default:
      session:
        onDisconnect: KEEP_OPEN
        onIdle: SUSPEND
        onSuspend: CLOSE
        idleTimeoutMs: 0
```

### Resolution at `session-create`

Resolved by the `RecipeResolver` together with the other recipe fields (`params`, `allowedTools`, `prompt`):

1. `bootstrapRecipe.profiles.{profile}.session` — exact profile match
2. `bootstrapRecipe.profiles.default.session` — the recipe's own catch-all
3. `defaultRecipe.profiles.{profile}.session` — global default table
4. `defaultRecipe.profiles.default.session` — global catch-all
5. Baked-in safety default in the brain — in case someone breaks the `default` recipe

Plus two orthogonal override mechanisms:

- **Settings override:** `vance.session.idleTimeoutMs` / `vance.session.suspendKeepDurationMs` etc. with tenant→project cascade. They apply over the recipe result (admin wins against recipe author).
- **Caller override on the `session-create` request:** explicitly set fields override everything. Emergency exit for special cases without a recipe edit.

Order from weak to strong: recipe → settings → caller explicit.

**"Bootstrap recipe":** the recipe of the top-level process at session create. For interactive: chat process recipe. For event-driven: the recipe that the trigger names. Worker recipes (later via `process_spawn`) have **no** effect on the session lifecycle — a `session:` block in worker recipes is ignored.

The profile stays on the `SessionDocument` as an **audit field** (which profile was active at bind) — tool routing, recipe selection, logging. Lifecycle logic does not read it.

---

## 7. Session idle detection

A session is *from the lifecycle's point of view* idle if it has nothing ahead of it — no engine is working, none is waiting for user input.

**Definition "session is idle":** no non-`CLOSED` engine is in `RUNNING`, `BLOCKED` or `PAUSED`. In other words: all non-`CLOSED` engines are in `IDLE` or `SUSPENDED`, or the session has no engines.

| Engine status | counts as session idle? |
|---|---|
| `INIT` | yes (engine has not yet become active) |
| `RUNNING` | no (engine is working) |
| `IDLE` | yes (engine has no work) |
| `BLOCKED` | no (engine waits for user) |
| `PAUSED` | no (user stopped, wants to come back) |
| `SUSPENDED` | yes (system-stopped, no user up) |
| `CLOSED` | yes (terminal, no longer part of the session activity) |

**Idle sweep** (`@Scheduled`, about every 60 s, implemented as `SessionIdleSweeper`):
- Mongo pre-filter via `status_activity_idx`: sessions with `status ∈ {RUNNING, IDLE}` and `onIdle=SUSPEND` and `lastActivityAt < (now − coarseCutoffSeconds)` (default 30 s — a cheap cut through the obviously fresh).
- Per hit: check in-app "idle since `lastActivityAt` ≥ `idleTimeoutMs`?" — the per-session timeout is immutable from the recipe.
- Per hit that fits the timeout: check "no engine in `RUNNING`/`BLOCKED`/`PAUSED`?" — if there is, the session is *not* idle and is not touched.
- If all three conditions are met → suspend cascade (§9) with `suspendCause=IDLE`.
- `onIdle=NONE` → nothing to do (already filtered out by the Mongo query).

`lastActivityAt` is updated on every inbound WS frame (incl. Vancetope protocol ping, default every 30 s) by `SessionService.heartbeat`. **Indirect consequence:** as long as a client is connected and pings, the session stays fresh and idle suspend does not trigger — an additional condition "no WS bind active" is not needed. As soon as the WS connection is gone, the pings stop, `lastActivityAt` rusts, and after `idleTimeoutMs` the sweeper parks. Engine status changes and pending message appends can additionally refresh `lastActivityAt`, but that is primarily a bind-stale protection for autonomous engines without a client ping.

---

## 8. Disconnect behavior

On WebSocket disconnect (clean or lost) — see `VanceWebSocketHandler.afterConnectionClosed`:

1. `boundConnectionId` is cleared (`unbind()`).
2. Lookup `session.onDisconnect`:
   - `SUSPEND` → suspend cascade with `suspendCause=DISCONNECT` (§9).
   - `KEEP_OPEN` → the session stays in its status (`RUNNING`/`IDLE`). Engines continue to run (or stay in their current status). Idle detection (§7) may take effect later.
   - `CLOSE` → close cascade directly: all engines `engine.stop()` → `CLOSED` (with `closeReason=STOPPED`), session `CLOSED`. (Deliberately not `ARCHIVED` — daemon sessions carry no human memory.)

Logout (WS type `LOGOUT`) calls the same path explicitly, plus WS close. **Logout ≠ close** — depending on the `onDisconnect` property the session stays `KEEP_OPEN` (default for `foot`/`web`/`mobile`; the idle sweep may park it) or goes to `SUSPENDED` (`onDisconnect=SUSPEND` for profiles that really can do nothing without the client). Only `onDisconnect=CLOSE` (daemon) leads directly to `CLOSED`.

### 8.1 Bind takeover on stale `boundConnectionId`

If a pod crashes hard or a TCP connection breaks without a clean `afterConnectionClosed` call, the `boundConnectionId` stays hanging on the session. A subsequent reconnect would otherwise be rejected forever with `409 Already-Bound` — nobody can release the lock holdings on behalf of a dead pod.

Since the cluster project management extension, `SessionService.tryBind` therefore has an additional CAS branch: a bind is accepted also if the existing `boundConnectionId` is "stale", i.e. `lastActivityAt` older than `vance.session.bind-stale-after` (default `PT2M`).

`lastActivityAt` is updated on **every** incoming WS frame by `SessionService.heartbeat` — including the Vancetope protocol `PING` (default `vance.brain.ws.pingIntervalSeconds=30s`). As long as the client pings and the pod lives, the bind stays "fresh". As soon as a pod is gone, the heartbeats stop, the TTL expires, the next reconnect takes over cleanly.

### 8.2 Multi-user sessions: bind holder escalation + heartbeat

In `SessionDocument.allowMultipleClients=true` sessions the Mongo bind continues to hang on exactly **one** connection — the additional participants live only in the `SessionConnectionRegistry` (see `specification/multi-user-sessions.md` §3). Two special paths follow from that:

- **Disconnect** with survivors: `VanceWebSocketHandler.afterConnectionClosed` first tries `SessionService.tryEscalateBind(sessionId, leavingEditorId, survivorEditorId)` — atomic `updateFirst` on `boundConnectionId`. On success a remaining participant takes over the Mongo bind, **`onDisconnect` is skipped** and the session stays live for the others. Only when no survivor is left does the regular `unbind` + `onDisconnect` path from §8 run.
- **Heartbeat** is multi-user-aware: `heartbeat(sessionId, editorId)` matches if either `boundConnectionId == editorId` OR `allowMultipleClients == true`. Thereby a secondary connection without a Mongo bind survives the pre-frame heartbeat check in `VanceWebSocketHandler.dispatch`. Uses `getMatchedCount()` (not `getModifiedCount()`), so that a millisecond-identical `lastActivityAt` value yields no false-positive drop.

`tryBind` for non-owners on a shared session is "free-or-stale only" — so it never steals the owner bind. `tryBindWithUserTakeover` stays owner-only.

CAS predicate in `tryBind`:

```
status NOT IN (CLOSED, ARCHIVED)
AND ( boundConnectionId IS NULL                   -- free
   OR boundConnectionId = newConnectionId         -- idempotent (same connect)
   OR lastActivityAt < now - bindStaleAfter )     -- stale takeover
```

`bindStaleAfter` is generously set to 4 times the ping interval: a single missed ping plus network jitter still defends the bind, only sustained silence (≥120 s) releases it.

On `bring()` the bind is additionally cleared explicitly (see [project-lifecycle.md](project-lifecycle.md) §5.1); the bind takeover is the universal safety beneath it — it also applies if no pod switch took place at which one could have unbound across the board. In the homeless `_tenant` (see cluster-project-management.md §2) there are no sessions.

### 8.2 Stale bind sweep (cluster master)

The `tryBind` takeover from §8.1 cleans up only if someone wants to connect to a concrete session. Sessions without an active reconnect attempt — typically user hub sessions (`_user_*`) and long-archived demo projects — would otherwise point forever to a long-dead `boundConnectionId`. Without a cleaner this accumulates with every pod restart (in a production environment 86 stale binds from 28 days of runtime were observed that way).

`SessionStaleBindSweepTick` (in `vance-brain.cluster`) therefore sweeps periodically over **all** sessions in the cluster, exactly once per round — the tick runs on every pod, but no-ops on all non-master pods (`ClusterMasterService.isLocalPodMaster()` gate, the same pattern as cluster-project-management.md §4.6).

**Sweep query** — pure `updateMulti` on the `sessions` collection, loads no documents into the JVM:

```
filter:  boundConnectionId != null AND lastActivityAt < now - bindStaleAfter
update:  $set { boundConnectionId: null }
```

`lastActivityAt` is **deliberately not** touched: the original timestamp is diagnostic information, from it one can afterwards read when the connection effectively died.

**Index** — `bound_activity_idx` on `SessionDocument` as a compound partial:

```
def:            { boundConnectionId: 1, lastActivityAt: 1 }
partialFilter:  { boundConnectionId: { $type: 'string' } }
```

The partial filter is the trick — only bound sessions lie in the index, idle sessions (the majority) contribute nothing. At cluster sizes beyond tens of thousands of sessions the sweep stays constantly cheap.

**Defaults** in `application.yml`:

```yaml
vance:
  session:
    bindStaleAfter: PT2M
    staleBindSweep:
      interval: PT60S
      initialDelay: PT2M
```

`interval` may be noticeably smaller than `bindStaleAfter` — a more frequent sweep does no harm, because the filter skips everything fresh anyway, but the typical waiting period until liberation is thereby pushed down to <90 s.

**Relation to the `bring()` cleanup** (see [project-lifecycle.md](project-lifecycle.md) §5.1): the two clean up different scenarios:

| Scenario | bring() cleanup | Master sweep |
|---|---|---|
| Pod crashed, new pod takes over project | **immediately** (latency path for the reconnect) | later, if needed anyway |
| Session for a project that no pod actively holds (`_user_*`, archived) | never | **that is its job** |
| Crash recovery after `bindStaleAfter` | via `tryBind` takeover ad hoc | cleans the silent backlog |

The former `ProjectStartupReclaimer.clearStaleSessionBindings` call at `ApplicationReadyEvent` was **removed without replacement** — it was effectively dead, because `ClusterNodeNameGenerator` picks a new node name on every boot and `projectsOwnedByLocalPod()` is therefore always empty directly after boot. The master sweep covers this path cleanly.

### 8.3 Lease reclaim: a live connection does not die of an expired lease

The pre-frame check in `VanceWebSocketHandler.dispatch` closes the connection if `heartbeat` does not match. A miss has **two** causes, however, and only one justifies the close:

- **The session now belongs to someone else** (another pod/tab took over) or is `CLOSED`/`ARCHIVED` → close is right.
- **The lease has merely lapsed and nobody stole it** (`boundConnectionId=null`, typically after the stale bind sweep) → close is wrong: the frame that triggered the check at all is the proof that this client lives.

On a miss, `dispatch` therefore first tries `tryBind(sessionId, editorId)` (**"reclaim"**). The CAS predicate from §8.1 lets exactly the harmless cases through (free / ourselves / holder stale) and still rejects a genuine foreign takeover — there the close applies as before.

**Why this matters:** a close in the middle of a running turn costs the client everything that hangs on the connection — registered `client_*` tools, in-flight tool dispatches, busy/progress tracking — while the engine in the brain continues working undeterred. The client reconnects, adopts via `takeover` and stands with half a state in front of a session that is long computing again.

**Client duty: the keep-alive ping must be outbound-driven.** The lease lives on frames that **arrive at the brain**. Downstream traffic (chat chunks, progress pings) proves a live socket, but renews **nothing**. A client that skips its ping because of fresh *inbound* traffic falls silent exactly during a long engine turn — after `bindStaleAfter` the sweep releases the lease. The skip condition of a keep-alive loop may therefore stand only on the **own last send time** (so in `ConnectionService.sendKeepAlivePing` in `vance-foot`). Conversely a missing `PONG` may discard the connection as dead only if **no** inbound traffic is running either — otherwise a pong waiting behind streaming frames tears down a healthy connection.

---

## 9. Suspend cause, `transitionAt`, sweeper

On the transition into `SUSPENDED` three runtime fields are stamped on the session document:

| Field | Value |
|---|---|
| `suspendedAt` | `Instant` — now |
| `suspendCause` | `IDLE` / `DISCONNECT` / `FORCED` |
| `transitionAt` | `Instant` — point in time at which the sweeper triggers the next transition |

**Naming note:** in the code state of 2026-05 the field is called `deleteAt` from the time when the sweeper only deleted. A rename to `transitionAt` is pending; the spec uses the new name.

The computation of `transitionAt` is the only place where `suspendCause` and `onSuspend` interact:

| `suspendCause` | `onSuspend` | `transitionAt` | Target status |
|---|---|---|---|
| `IDLE` | `KEEP` | `suspendedAt + suspendKeepDurationMs` | `ARCHIVED` |
| `IDLE` | `CLOSE` | `suspendedAt` (immediately eligible) | `CLOSED` |
| `DISCONNECT` | `KEEP` | `suspendedAt + suspendKeepDurationMs` | `ARCHIVED` |
| `DISCONNECT` | `CLOSE` | `suspendedAt` | `CLOSED` |
| `FORCED` | `KEEP` | `suspendedAt + FORCED_FLOOR` | `ARCHIVED` |
| `FORCED` | `CLOSE` | `suspendedAt + FORCED_FLOOR` | `CLOSED` |

`FORCED_FLOOR` is a hard system constant, default e.g. 7 days, overridable via setting `vance.session.forced-floor-ms` (tenant level). Recipe authors can *not* override it — it is a safety floor that is meant to secure exactly the forced-suspend pathology: pod crashes during running work, the operator has time to intervene.

**Sweeper** (`@Scheduled`, about every 60 s):
```
for each session with status=SUSPENDED and transitionAt <= now:
    if abandonedSessionEvaluator.isAbandoned(session):
        closeWithCascade(session, closeReason=ABANDONED)   # skips ARCHIVED
    else if session.onSuspend == KEEP:
        archiveWithCascade(session)
    else:
        closeWithCascade(session, closeReason=AUTO_CLOSE)
```
The sweeper knows no policy — only `transitionAt` and the abandoned predicate. UI/admin can extend `transitionAt` selectively (web action "Extend") without touching lifecycle code.

**Resume** (back to `RUNNING`/`IDLE`) resets all three runtime fields to `null` (session is alive again). Resume from `ARCHIVED` is a different path — see §11.2.

### Suspend cause mapping

| Trigger | `suspendCause` |
|---|---|
| Idle sweep (§7) | `IDLE` |
| Disconnect with `onDisconnect=SUSPEND` (§8) | `DISCONNECT` |
| Admin suspend during running work | `FORCED` |

The `FORCED` marking is also relevant for the engine later: on a resume `engine.resume()` can decide via `process.lastSuspendCause` whether it wants to roll back a turn aborted midway. That is engine concern, not lifecycle — but the cause field is the information on which it hangs.

### Memory cleanup on suspend

`SUSPENDED` is not only a status sign, but is meant to actively remove the session from brain memory — over a long pod runtime lane bookkeeping and engine-local maps otherwise add up. The suspend cascade therefore cleans up on the transition into `SUSPENDED`:

1. **Engine-local state** — every engine deletes its per-process maps in `engine.suspend()` (e.g. Arthur's `currentTurnHadUserInput`). Eddie additionally closes its worker connection pool (`closeAll(processId)`).
2. **Lanes** — after the last `engine.suspend()` on a process lane the cascade calls `LaneScheduler.forget(processId)` for every process that is not `CLOSED`. The lane is created lazily again on the next submit (e.g. after resume).
3. **`pendingMessages`** — stay on the `ThinkProcessDocument` in Mongo. They are part of the data snapshot, not of the memory footprint, and are drained on resume.

Thereby a `SUSPENDED` session actually lives "only in the DB". The reactivate path (engine resume or archive reactivate) rebuilds the necessary runtime structure every time — the cleanup path need not be able to build anything back.

### 9.1 Abandoned detection

Without a filter the archive would fill up with test sessions, typos and aborted attempts. On the transition `SUSPENDED → (ARCHIVED|CLOSED)` the `AbandonedSessionEvaluator` therefore evaluates whether the session is "abandoned"; if so, it goes directly to `CLOSED` (skips `ARCHIVED`).

**Predicate — all three conditions must be met:**

1. **No complete Q&A pair.** Over all `ChatMessageDocument`s of the session: fewer than `min-qa-pairs` (default 1) completed user-assistant pairs. Threshold as tenant setting `vance.session.abandoned-detection.min-qa-pairs`.
2. **No side effects.** No document created or changed in this session, no issued tool call with persistent effect, no created insight, no memory entry, no spawned sub-process.
3. **No user investment.** Neither `title` (manual, not auto-suggest!), tags, icon, color nor pin were set by the user. Manual changes are marked via the `userTouchedAt` field on the `SessionDocument`; the LLM auto-title writes only into `titleAutoGenerated=true` and explicitly does not count as user investment.

If even one of them does not apply (i.e.: ≥1 Q&A pair present, OR side effects, OR user investment) → regular path to `ARCHIVED`.

**Settings:**

| Setting | Default | Effect |
|---|---|---|
| `vance.session.abandoned-detection.enabled` | `true` | Switches the detection as a whole off/on (tenant level). |
| `vance.session.abandoned-detection.min-qa-pairs` | `1` | Minimum Q&A pairs. More restrictive: `2` also deletes single-Q&A sessions. |

**Implementation:** the predicate sits in an `AbandonedSessionEvaluator` in `vance-shared`. Called by the sweeper (§9) and by the manual `closeWithCascade`. One place, one predicate, no scattered heuristic stack.

`closeReason=ABANDONED` is a value of its own, so that the audit/UI layer can distinguish "session was throwaway" from "session was actively closed".

---

## 10. Forced suspend: auto-restart and manual resume

A `FORCED`-suspended session is "work was in flight, was abruptly interrupted" — it lies in `SUSPENDED` and waits to be brought up again before `transitionAt` (= `suspendedAt + FORCED_FLOOR`) pushes it to `ARCHIVED`.

### 10.1 Auto-restart via `application.yaml`

```yaml
vance:
  session:
    auto-restart-forced:
      enabled: false              # default: off
      max-concurrent: 3           # concurrent resume calls
      delay-between-ms: 500       # short pause between calls
```

The recovery pass runs on:
- Brain boot — after `ProjectStartupReclaimer` (extend the existing component or a new one next to it).

For every found session with `status=SUSPENDED`, `suspendCause=FORCED`, in the owner set of this pod:
1. Per engine: `engine.resume(process, ctx)` on the process lane (serialized).
2. Engine status `SUSPENDED → IDLE`. Pending queue is drained if non-empty → `RUNNING`.
3. Session status `SUSPENDED → IDLE` or `RUNNING` (per rollup).
4. Runtime fields (`suspendedAt`, `suspendCause`, `transitionAt`) to `null`.

Across all sessions the `max-concurrent` limit applies; between resume calls `delay-between-ms` is waited. Protection against thundering herd at boot.

`enabled: false` as default: a freshly booted brain should not bring sessions back up by itself. Tenants/deployments with real autonomous workflows set it to `true`.

**Only `FORCED`.** `IDLE` and `DISCONNECT` suspends stay put — those were intentional, the trigger for wakeup is not the pod boot, but reconnect / next event / manual resume.

### 10.2 Manual resume via REST + web UI

Independent of the auto-restart flag there are always two manual paths.

**REST endpoint:**

```
POST /brain/{tenant}/session/{sessionId}/resume
```

- Auth via the standard tenant/user permission scheme (owner or admin).
- Works for all suspend causes (`IDLE`, `DISCONNECT`, `FORCED`) — generic.
- Acts like the auto-restart step: engines to `IDLE`, drain pending, runtime fields null.
- Answer: current session state.

Resume **from `ARCHIVED`** is a different endpoint (`/reactivate`, §11.2) — the engines do not exist there any more and must be spawned anew, while `resume` brings a SUSPENDED engine back up.

**Web UI:**

A session overview with filter `status=SUSPENDED` shows:
- `suspendCause` (FORCED gets a warning accent)
- `suspendedAt`, `transitionAt` (countdown to archive)
- Engine count + statuses
- **Resume** button → calls the REST endpoint
- **Extend** button → pushes `transitionAt` further, without resuming

In v1 a simple list suffices. Filters by cause / owner come with practice.

---

## 10a. Lifecycle hooks: what hangs on a session moves with it

`SessionLifecycleService` thoroughly cleans away the **own** rows of a session
— chat messages, processes, memories, group membership.
Of things that hang *elsewhere* on a session it knows nothing, and
a subsystem that holds such a thing previously had no reliable
point in time to react.

```java
public interface SessionLifecycleHook {
    default void onSessionArchived(SessionDocument session) {}
    default void onSessionUnarchived(SessionDocument session) {}
    default void onSessionDeleted(SessionDocument session) {}
}
```

Implementations are Spring beans; `SessionLifecycleService` calls all
of them at the three transitions.

- **`onSessionDeleted` fires *before* the rows are removed** — the
  link to the appendage typically lies in the `engineParams`
  of a process, and those are gone in a moment.
- **`onSessionUnarchived` fires *before* the spawn** of the fresh
  chat process, so that a hook can prepare what the bootstrap
  picks up.
- **A throwing hook is logged and skipped.** The transition
  that the user requested must take place — a failed
  hook leaves its own chaos, no half-archived session.
- **Idempotency is mandatory:** "close, then delete" lets two paths
  run.

**Lifetime, not control.** Archiving, reactivating and deleting
belong here. Pause, halt and suspend deliberately end at the
session boundary — a headless worker should continue running while nobody
is watching.

The first (and so far only) consumer is Trillian: its worker lives
in a second, headless session and follows its control session across
all three transitions. Details and the special role of the service account
on archiving: [trillian-engine](trillian-engine.md) §9a.

## 11. ARCHIVED lifecycle

`ARCHIVED` is the default resting state of every user session. It is not "put away and forgotten", but a deliberately lightweight knowledge container: all active resources are released, the persisted artifacts (conversation history, user metadata, insights) are intact and searchable.

### 11.1 Archive cascade

`archiveWithCascade(session)` is the transition `OPEN/SUSPENDED → ARCHIVED`:

1. **Engines off.** Per non-`CLOSED` engine: `engine.stop(process, ctx)` with `closeReason=ARCHIVED`. Engine status terminal.
2. **Pending queues emptied.** All `pendingMessages` on `ThinkProcessDocument`s are emptied. Conversation history in `ChatMessageDocument` stays unchanged — it *is* the archive.
3. **Resources released.** Connection bind cleared, memory cache refs released.
4. **Runtime fields cleared.** `suspendedAt`, `suspendCause`, `transitionAt`, `boundConnectionId` → `null`.
5. **`archivedAt = now`** stamped.
6. **Session status** `→ ARCHIVED`.

Result: the session exists in the DB, is filterable/searchable/listable, but costs no runtime resources (no wakeup, no sweeper touch).

`archiveWithCascade` is idempotent: called twice it is a no-op on an already archived session.

### 11.2 Reactivate from archive (user action)

> **The recipe moves along.** The fresh chat process is spawned with the
> `recipeName` of the archived predecessor. Without that the spawn
> falls back to the tenant default — a reactivated
> `trillian` session came back as an **Arthur** session, and the
> Trillian pairing did not happen, because its bootstrap keys on the
> control engine. Every non-default recipe was affected; only with
> Arthur sessions was it not noticed, because the result happened to be right.

From `ARCHIVED` a resume is possible exclusively via an explicit user trigger (no auto-wakeup, no sweeper reactivation):

**REST endpoint:**

```
POST /brain/{tenant}/session/{sessionId}/reactivate
```

Effect:
1. The bootstrap recipe is re-resolved (the same recipe as at the original create; profile = current caller profile).
2. A new engine instance is spawned per recipe. The conversation history from `ChatMessageDocument` is provided to it as memory context — engine-specific either as a full replay (small chats) or as summary plus tail (long chats). The engine layer decides, not the lifecycle layer.
3. Engine status `INIT → IDLE`.
4. Session status `ARCHIVED → IDLE`.
5. `archivedAt` cleared, `reactivatedAt = now` stamped (audit field, not lifecycle-relevant).

`reactivate` is **not** a direct counterpart to `resume`: the old engine instances are dead, a new generation is spawned. From the user's view it is "continue where I left off"; technically it is "engine starts fresh with the old conversation as memory".

Reactivate is always user-initiated (web/CLI) — auth via owner or tenant admin.

### 11.3 Manual archive (user action)

Web/foot users can manually archive a `RUNNING`/`IDLE`/`SUSPENDED` session at any time:

```
POST /brain/{tenant}/session/{sessionId}/archive
```

Effect: identical to the archive cascade from §11.1. Sensible above all for "working session is done, I tick it off" — the user signals that the session is substantively finished, without deleting it.

### 11.4 Manual delete

From `ARCHIVED` a session can be explicitly deleted:

```
DELETE /brain/{tenant}/session/{sessionId}
```

Effect:
1. Session status `ARCHIVED → CLOSED` with `closeReason=USER_DELETE`.
2. Hard delete of the dependent collections: all `ChatMessageDocument`s, `ThinkProcessDocument`s, `ProcessEvent`s, session-scoped `MemoryDocument`s of the session.
3. The `SessionDocument` itself is deleted.

`DELETE` from `RUNNING`/`IDLE`/`SUSPENDED` implicitly archives first, then deletes — avoids half-open resource locks.

Auth: only owner or tenant admin. Hard delete is not undoable; the UI must show a confirm prompt.

---

## 12. User operations

### 12.1 Process level (per `processId`)

Five operations, status transitions in detail in [think-engines §3 + §5](think-engines.md).

#### Start
- Engine method: `start(process, ctx)`
- Status: `INIT → IDLE` (or `INIT → RUNNING` if `start` drives a turn directly)

#### Pause
- Engine method: `pause(process, ctx)` — new, see think-engines §3
- Status: `RUNNING / IDLE / BLOCKED → PAUSED`
- The lane drives the current turn to completion up to the next boundary. Steer messages continue to be accepted, but trigger **no** wakeup until `resume`.
- Trigger: WS `process-pause`, REPL `/pause` / ESC, web pause button, brain tool `process_pause`.
- **Session-wide `process-pause` (without `processName`, that is the ESC case) filters server-side** via `SessionLifecycleService.isInterruptible`: only what actually has something to interrupt is paused — `RUNNING` (mid-turn) and `INIT` (spawned, first turn pending). `IDLE` stays `IDLE` (nothing to hold; a flip to `PAUSED` would give the next user message a false "USER INTERRUPTED — RECONSIDER" preamble from `ProcessSteerHandler`), `BLOCKED` stays `BLOCKED` (waits for an answer — pausing would strand the answerer; `/stop` is for that), `PAUSED`/`SUSPENDED`/`CLOSED` are already stopped. The `ENGINE_HALT_REQUESTED` pings use the same filter, so an ESC on a resting session stays silent.
- **Clients send ESC unconditionally.** The decision "did anything run at all?" belongs on the brain side: a client-side busy counter is reconstructed from turn boundary pings and goes wrong on a reconnect mid-turn — a gate on it would take the stop button away from the user exactly when they need it (see §8.3).

#### Steer (correction)
- Engine method: `steer(process, ctx, message)`
- Status: none; the correction lands in `pendingMessages`.
- Allowed in `RUNNING`, `IDLE`, `BLOCKED`, `PAUSED`. In the `PAUSED` case the correction waits for `resume`.

#### Continue (resume)
- Engine method: `resume(process, ctx)`
- Status: `PAUSED / SUSPENDED → IDLE → (drain pending) → RUNNING`

#### Stop
- Engine method: `stop(process, ctx)`
- Status: → `CLOSED` with `closeReason=STOPPED`. Terminal.
- Execution on the lane of the process, bounded waiting (30 s backstop).
  If the lane stands behind a model call, `engine.stop` stays **queued**
  and runs anyway — a stop that does not confirm within the window
  is not a failed stop.

#### Force stop (hard)
- **No engine method** — the cut, no lifecycle call. For processes
  that are stuck behind a model call and whose lane `engine.stop` no longer
  reaches: `requestHalt` out (the prompt channel that a running turn
  reads at its next loop-head check), then `CLOSED` **immediately
  and off-lane** with `closeReason=FORCE`, plus `laneScheduler.forget`.
  `engine.stop` is deliberately **not** called — engine shutdown runs per
  contract on the lane, and nobody waits for the lane here.
- Waits for nothing. Tool calls that are already running are not waited for,
  their half-done work stays lying around: force is a cut, not a rollback.
  Queued lane work cleans itself up, because engines skip `CLOSED` processes.
- `FORCE` vs. `STOPPED` is the only visible trace: audit/UI can
  distinguish "cleanly stopped" from "cut off".

### 12.2 Session level (per `sessionId`)

Three user operations that affect the whole session document plus all engines:

#### Archive
- REST: `POST /brain/{tenant}/session/{sessionId}/archive`
- Effect: archive cascade (§11.1). Callable any number of times (idempotent).

#### Reactivate
- REST: `POST /brain/{tenant}/session/{sessionId}/reactivate`
- Effect: §11.2. Only from `ARCHIVED`.

#### Delete
- REST: `DELETE /brain/{tenant}/session/{sessionId}`
- Effect: §11.4. Hard delete, requires confirm.

Plus the resume from §10.2 for SUSPENDED → OPEN.

**Stop/force-stop at session level (insights admin):** in addition to the
owner operations the insights surface stops via admin endpoints of its own
(`POST /brain/{tenant}/admin/sessions/{sessionId}/stop` and `/force-stop`,
`Action.ADMIN` on the session) **all** non-`CLOSED` processes of the session —
unlike the foot `/stop`, which stops only the children of the chat process
(`stopChildrenOfChat`) and never closes the chat process itself. The same
pair per process:
`POST /brain/{tenant}/admin/processes/{processId}/stop|force-stop`.
Semantics per level as in §12.1 (`FORCE` = the cut). Rationale: the
insights view also administers *foreign* sessions (hence `Action.ADMIN`,
not an owner gate); the owner operations stay unchanged
(`SessionLifecycleController`, WS `process-stop`). The answers are 204
without a body — the inspector re-reads its rows via the read endpoints.

---

## 14. Session metadata: title, icon, color, tags, pin

So that sessions as long-lived knowledge containers stay navigable in a UI with potentially thousands of entries, every `SessionDocument` carries a small set of user-facing metadata. All fields are optional and mutable — they are explicitly *not* part of the lifecycle properties (§5), but a pure UI/search layer.

| Field | Type | Who sets | Meaning |
|---|---|---|---|
| `title` | `String` (nullable, ≤ 200 chars) | User (manual) or LLM (auto-suggest) | Display name. Fallback in the UI: first user message shortened, then "Untitled" |
| `titleAutoGenerated` | `boolean` | System | `true` as long as the title is from LLM auto-suggest; `false` as soon as the user edits manually. Controls abandoned detection (§9.1) |
| `icon` | `String` (nullable, ≤ 8 chars) | User or LLM | Unicode emoji (single code points or ZWJ sequences like 👨‍💻). No font icon set — emoji is portable across web/CLI, no versioning, findable in full-text search |
| `color` | `enum` (nullable) | User or LLM | One of 12 fixed colors: `slate`, `red`, `orange`, `amber`, `green`, `teal`, `cyan`, `blue`, `indigo`, `purple`, `pink`, `rose`. The theme determines the concrete hex values. `null` = no accent color. The enum is called `AccentColor` and is shared with documents (`DocumentDocument.color`, set via the `doc_set_color` tool) — the same palette, the same TS representation |
| `tags` | `List<String>` (lowercase, ≤ 20 tags, each ≤ 50 chars) | User | Free tags for categorization. Normalized: lowercase, trim, deduped, max length cap. Multi-filter in the UI |
| `pinned` | `boolean` (default `false`) | User | Pinned sessions stand on top in the default list, sorted before all others by `lastActivityAt` |
| `userTouchedAt` | `Instant` (nullable) | System | Stamp on the first manual user change to metadata or properties. `null` as long as the user has not touched the session. Evaluated in §9.1 |

### 14.1 LLM auto-suggest

After the first completed Q&A pair the `SessionMetadataSuggester` triggers a small LLM call (`tier=SMALL`, no streaming) with the conversation start as input and a structured answer `{title, icon, color}`. Result:

1. If `title == null && titleAutoGenerated == false` → set `title`, `titleAutoGenerated=true`.
2. If `icon == null` → set `icon`.
3. If `color == null` → set `color`.

Existing user values are **not** overwritten — auto-suggest applies only to empty fields. `titleAutoGenerated=true` stays until the first manual edit action on `title`, afterwards it flips to `false` and auto-suggest never touches the field again.

Tags and pin are **never** set automatically — both are pure user signals.

### 14.2 REST endpoints

```
PATCH /brain/{tenant}/session/{sessionId}/metadata
Body: { title?, icon?, color?, tags?, pinned? }
```

Sets every passed field (null/missing = unchanged). Sets `userTouchedAt = now` on the first call for a session, if the patch changes at least one field. Sets `titleAutoGenerated = false` if `title` is in the patch.

Owner or tenant admin. Works on every session status except `CLOSED`.

---

## 15. Search

With a growing number of sessions, search becomes the main navigation. Three levels, graded by effort and search quality:

### Level 1 — metadata match (v1, default)

Mongo text index over `SessionDocument` fields `title` and `tags`:

```java
@CompoundIndex(name = "session_text_search",
               def = "{ 'title': 'text', 'tags': 'text' }",
               weights = "{ 'title': 10, 'tags': 5 }")
```

Tags as a filter (not text search) additionally: regular index `{ 'tags': 1 }`.

`pinned` + `lastActivityAt` compound for default sorting: `{ 'pinned': -1, 'lastActivityAt': -1 }`.

Scope: the user sees by default only their own sessions; tenant admin can scope up. The project filter is a standard mandatory filter (sessions hang on projects, a cross-project search comes only explicitly via the admin UI).

### Level 2 — full text over conversation history (v1)

Mongo text index on `ChatMessageDocument`:

```java
@CompoundIndex(name = "chat_msg_text_search",
               def = "{ 'content': 'text' }")
```

The search query then joins against `SessionDocument` (`sessionId`, owner filter, project filter, archive filter) and delivers "sessions that contain the word X" plus match snippets.

Mongo has **one** text index per collection; if further searchable fields are added later, they are merged into the existing index.

Performance limit: unproblematic up to ~1M messages per tenant. For larger volume → level 3.

### Level 3 — semantic search (v2, optional)

Vancetope already has RAG embedding infrastructure for the memory system (see [memory-knowledge-management.md](memory-knowledge-management.md)). Reuse for session search:

- Embedding index over conversation chunks (existing RAG pipeline).
- The search query embeds, vector search, re-rank against level 1 + 2.
- Triggered exclusively when the user explicitly selects "semantic search" — embedding calls are slower and cost quota.

Level 3 is **not** built in v1. The spec keeps the path open, so that the search layer is modeled three-level from the start (`SessionSearchService` with strategy plugins).

### 15.1 UI conventions

- Default list view: only `RUNNING`/`IDLE`/`SUSPENDED`. The filter "also archived" shows `ARCHIVED` with visual differentiation (gray icon wash). `CLOSED` is never visible in the UI — the session is dead.
- Sorting: `pinned` first, then by `lastActivityAt` desc.
- Filter chips: status, project, tag, owner (for tenant admin).
- Search bar: level 1 hits inline (sessions with title/tag match), level 2 hits under "Hits in conversations" (message snippets with session link).

Details of the web UI in [web-ui.md](web-ui.md).

---

## 16. What this spec does not regulate

- **Trigger definition schema** (cron entry, webhook spec) for event-driven sessions — a spec of its own.
- **Lane requeue / 5xx resilience** at the engine layer — orthogonal, a spec of its own.
- **Stale detection criteria** in detail (heartbeat drift, engine version mismatch, RUNNING-without-activity timeout) — a spec of its own.
- **Engine/recipe selection per profile** — regulated by [recipes.md](recipes.md).
- **Permissions:** who may trigger an event-driven session, who may do monitor reattach — a spec of its own.
- **Reactivate engine mechanics in detail** (full replay vs. summary, memory hydration) — regulated by the engine layer per engine.
- **Embedding schema for level 3 search** — regulated by [memory-knowledge-management.md](memory-knowledge-management.md).

---

## 17. Relation to other specs

- [architecture-scopes-clients §2](architecture-scopes-clients.md) — session basic model, client binding. The two-type table there (interactive/autonomous) is outdated; the primary differentiating feature is the lifecycle properties (§5), fed from the profile (§6).
- [execution-and-persistence §3 + §5](execution-and-persistence.md) — pod lease, pod shutdown, command routing. Mechanics apply unchanged.
- [recipes.md §6a](recipes.md) — profile block schema in which the lifecycle defaults sit.
- [think-engines §3](think-engines.md) — lifecycle method table. Including `pause(process, ctx)`.
- [think-engines §5](think-engines.md) — engine status table.
- [think-engines §6](think-engines.md) — disconnect behavior. From there it refers to §8 here.
- [memory-knowledge-management.md](memory-knowledge-management.md) — RAG infrastructure that level 3 search (§15) may use.
- [web-ui.md](web-ui.md) — UI conventions for session list, metadata editor, search.
