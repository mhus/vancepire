# Plan-State Restore on Session Bind

> How a (re)connecting client gets the current plan without waiting for
> the next engine mutation. Server-side feature of the brain, no client
> changes.

## Symptom

The plan/todo UI state is connection-bound: `todos-updated` and
`process-mode-changed` frames are pushed when engines mutate the plan,
and a client that binds *after* those mutations (page reload, foot
restart, network reconnect) never sees them. The plan was persisted all
along (Arthur/Eddie plan mode and steps, Frankie/Benjy TodoList
projection — all in `ThinkProcessDocument.mode/todos`), but the fresh
connection showed nothing until the engine happened to mutate again.

## Design: persisted projection, no engine callback — two carriers

An engine callback was deliberately rejected: the plan is a persisted
projection (`ThinkProcessDocument.mode/todos`), and reading it needs no
engine lane, no wake-up and no side effects on BLOCKED/async engines.
`PlanStateInitialPusher` (`vance-brain/.../progress/`) collects one
`ProcessPlanState` (mode + todos) per non-CLOSED process with something to
show, and that list travels over **two carriers**:

- **The reply** — `planStates` in the `session-resume` /
  `session-bootstrap` reply, next to `activeProcesses`. This is the
  carrier the Web-UI actually restores from: a freshly bound client
  cannot correlate pushed `todos-updated` frames yet — the ChatView
  filter on the chat-process pointer only accepts frames *after* the
  bind round-trip completes, so frames sent during the handler land
  before the filter that would accept them (found the hard way: the
  frame-only first version shipped, reconnect showed nothing). Same
  ordering rationale as the §5.2a busy-restore, word for word.
- **The frames** — `process-mode-changed` (`mode ≠ NORMAL`) and
  `todos-updated` (todos present), pushed to the new connection for
  clients that correlate by process name alone: foot renders every
  `todos-updated` it sees, no pointer race. Web-UI clients drop these
  frames and restore from the reply instead.

Web-UI restore wiring: the ws store captures `planStates` at resume
(same pattern as `chatTurnActiveOnResume`), and ChatView applies the
entry matching its chat-process pointer once **both** are known —
whichever arrives later wins; live frames take over from there.

CLOSED processes are skipped: their todos are a historical record, and
restoring them would render a progress box that never changes again.

## Client impact

Foot needs nothing — the frames are the established wire format and foot
renders the `Plan — <process>` scrollback box via `TodosUpdatedHandler`
(its dedup map starts empty per connection, so the restore box prints
once). The Web-UI restores from the reply's `planStates`: the ws store
captures them at resume, ChatView applies them once its chat-process
pointer is known, and the `PlanModeIndicator` panel reappears.

Known residual: the Arthur `PLANNING` banner data (`plan-proposed`:
summary + planVersion) is not persisted, so after a reconnect the Web-UI
shows the proposed plan steps but not the "awaiting approval" banner.
Foot is unaffected — it renders the steps box, not the banner.

## Plan-box closure notice (Web-UI)

The deal that lets engines clear the projection at process end: when the
plan box closes, its content would vanish with the panel. The Web-UI
renders **one local `SYSTEM` bubble** carrying the final list, so the
transcript keeps the info and the box can go dark.

Triggers (ChatView, both guarded by the chat-process filter):

- `todos-updated` with an empty list after a non-empty one — Benjy's DONE
  auto-clear, Frankie's all-completed auto-clear,
- `process-mode-changed` back to `NORMAL` with todos still shown — Arthur
  leaving `EXECUTING`.

Whichever frame arrives first flips `chatTodos` to empty, so the notice
renders exactly once. A session switch (`resetPlanModeState`) clears
silently — switching away is not a box closure.

The bubble is local-only on purpose: the box is a projection, not a
message — nothing to persist, nothing to reload into; where the content
matters long-term it is already in the transcript (Benjy's final report
carries the full item list). Rendering mirrors `PlanModeIndicator`
(`[✓]`/`[~]`/`[ ]` markers, `activeForm` for in-progress) via
`chat/planClosure.ts`, extracted as a pure function for the same
testability reasoning as `chatActivity.ts`.

## Files

| File | Role |
|---|---|
| `vance-api/.../thinkprocess/ProcessPlanState.java` | Reply-carrier DTO: persisted mode + todos of one process |
| `vance-brain/.../progress/PlanStateInitialPusher.java` | `collectPlanStates` (reply half) + `pushInitial` frames (foot half) |
| `vance-brain/.../ws/handlers/Session{Create,Resume,Bootstrap}Handler.java` | Bind call sites: frames + `planStates` in the resume/bootstrap reply |
| `vance-brain/.../progress/PlanStateInitialPusherTest.java` | Wiring test: frames, collect filter (CLOSED/plan-less skip), send-failure tolerance |
| `client/.../ws/wsConnectionStore.ts` | `planStatesOnResume`: capture at resume, clear on unbind/markBound |
| `client/.../chat/ChatView.vue` | Closure triggers, the local `SYSTEM` notice bubble, reply-restore watch |
| `client/.../chat/planClosure.ts` + `.test.ts` | Pure content renderer (box markers/labels) + tests |
| `client/.../src/i18n/{de,en}.ts` | `chat.planMode.closedNotice` |

Spec: `specification/public/live-ws.md` §5.2b.
