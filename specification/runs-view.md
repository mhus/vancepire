# Vancetope — Runs View

> **State in Vancepire:** Damogran compose runs do not exist in Vancepire; the runs view shows workflows and plan-shaped processes.

> A **runs view** (`runs.html`) shows the *instances* of all runtimes that produce some: Magrathea workflow runs, plan-shaped ThinkProcesses (Vogon, Marvin) and Damogran compose runs. It never edits definitions — those have their own editors — but shows the **plan of a run**: the diagram of the definition that the run froze at start, with the run state over it. Runs are also **started** here (§2b).
>
> Every runtime sits behind the same SPI (`RunSource`), so that list, detail and control know exactly one case.
>
> See also: [workflows](workflows.md) | [vogon-engine](vogon-engine.md) | [marvin-engine](marvin-engine.md) | damogran-system

---

## 1. Definition vs. instance

| | |
|---|---|
| **Definition** | The written artifact — workflow YAML, Vogon strategy, compose manifest. Lives in the document layer. |
| **Run** | A running or finished instance of it. Has a beginning, a state, an end. |

The view is called `runs.html` and not `workflows.html`: "workflow" is the definition, and as soon as Vogon runs are included, the name would equate two different things.

---

## 2. `RunSource` — one SPI per runtime

```java
public interface RunSource {
    String sourceId();                                  // "workflow" | "process" | "compose"
    List<RunSummaryDto> list(tenantId, projectId, limit);
    Optional<RunDetailDto> get(tenantId, projectId, nativeId);
    default Set<RunAction> allowedActions(…) { return Set.of(); }
    default void perform(…) { throw new UnsupportedOperationException(); }
}
```

A pure interface without a Spring dependency — an addon with runs of its own can implement it. `RunSourceRegistry` collects the beans like `KindRegistry` the `KindHandler`.

**Every implementation enforces its own authorization.** The facade does not pull that together: Magrathea checks the project, the process view the process resource, and merging would unnoticeably shift a rights boundary. The controller additionally checks `Project READ`.

A source that throws is logged and skipped — a broken runtime must not empty the list.

**The two control methods have defaults**, so that a new source has to implement only the read side: `allowedActions` then reports the empty set, `perform` throws `UnsupportedOperationException` (the controller translates this into **501**). The three bundled sources override both — see §6.

### 2.1 Not every engine is a run

The process source does **not** filter by engine names, but asks the engine: `ThinkEngine.planShaped()` (default `false`). Vogon has phases, Marvin a task tree — both have a plan that can be followed. Ford is an endless worker without a notion of progress, Arthur and Eddie are conversations.

The criterion is thus a property of the engine, not a list in the view that goes stale.

---

## 2b. Starting runs

The runs view is the **only** place where runs are started by hand (web UI). Cortex shows
definitions and refers here, the Insights workflows tab likewise.

- **Entry points:** the **New run** button in the header (choose a workflow from the cascade) or a
  deep link: `runs.html?project=<p>&start=<document path>` (Cortex button "Run", starts *this*
  document via `start-document`, [workflows §8.7](workflows.md)) or `&workflow=<name>` (Insights tab).
- **Form:** the declared parameters (text, number, boolean, JSON for object/array), plus the
  **Debug** switch (step mode) and the **breakpoints**: the plan is drawn, a click on a
  state sets or deletes the breakpoint ([workflows §8.10](workflows.md)). An empty optional field is omitted, so that
  the server default applies. For a document the form reads the parameters from the same
  projection that the diagram also uses; structure problems block the start.
- **Afterwards** the new run is selected in the list and shown in the detail.

---

## 3. Addressing

Composite key in URL and interface: `<source>:<native id>`, e.g. `workflow:2f1c…` or `process:6a7d…`.

The prefix is not decoration: a 32-hex run id and a Mongo ObjectId are otherwise indistinguishable, and the view would have to guess which source to ask. Only the **first** colon separates — a source may carry colons in its own ids.

---

## 4. Shared model

### 4.1 Status vocabulary

Six values onto which all runtimes map:

| Value | Magrathea | ThinkProcess | Compose |
|---|---|---|---|
| `RUNNING` | `RUNNING` | `INIT`, `RUNNING` | running |
| `WAITING` | — | `IDLE`, `BLOCKED` | — |
| `PAUSED` | `PAUSED` | `PAUSED`, `SUSPENDED` | — |
| `STOPPING` | — | — | abort requested |
| `DONE` | `DONE` | `CLOSED`+`DONE`/`AUTO_CLOSE` | ended without error |
| `FAILED` | `FAILED` | `CLOSED`+`INCOMPLETE`/`STALE` | ended with error |
| `STOPPED` | `TERMINATED` | `CLOSED`+`STOPPED`/`ARCHIVED`/`USER_DELETE`/`ABANDONED` | aborted |

The mapping is deliberately lossy. `IDLE` and `BLOCKED` are the same situation for the viewer — "waits for something outside" —, and `SUSPENDED` is a halt like a pause, even if the session owns it and not the user.

### 4.2 `RunDetailDto`

Four blocks that all sources can fill:

| Block | Magrathea | Vogon | Compose |
|---|---|---|---|
| `steps[]` | entered states + task result (type, time, duration, output — truncated from 20 000 characters, the journal holds the rest) | `phaseHistory` + current phase | completed tasks |
| `variables` | `storeAs` variables | `flags` | — |
| `children[]` | sub-runs via the parent pointer | `workerProcessIds` | — |
| `waitingOnInboxItemId` | gate item | `pendingCheckpoint.inboxItemId` | — |

Plus `errorMessage` — for Magrathea the reason from the terminal `StatusRecord`. The three ways in which a run ends without finishing otherwise look identical: someone stopped, a deadline expired, the watchdog found it motionless ([workflows §12a](workflows.md)). A reader has to be able to tell exactly these apart.

Plus `definition` (Magrathea only: the YAML frozen at start, from which the view draws the **plan of the run** — not the document as it looks in the meantime) and `debug` (the run is debuggable: step mode or breakpoints) and `breakpoints` (the current breakpoints), plus `simulation` (present as long as a result can be given to the halted run instead of the execution: state, kind of the task, the outcomes for which the plan knows a path; [workflows §8.10](workflows.md)), as well as `links[]` (open definition, open session) and `extra` — a source-specific block that a component of its own renders. Without it the lowest-common-denominator effect would arise: Magrathea's start parameters, Vogon's engine and goal, Compose's volatility would disappear, although that is exactly why one opened the page.

`allowedActions` carries what the run offers **at this moment** (§6) — the surface renders its buttons from it and needs no rule of its own.

---

## 5. REST

```
GET /brain/{tenant}/runs?projectId=<p>&limit=<n>     → List<RunSummaryDto>, newest first
GET /brain/{tenant}/runs/{runId}?projectId=<p>       → RunDetailDto
GET  /brain/{tenant}/runs/sources?projectId=<p>      → active source ids
POST /brain/{tenant}/runs/{runId}/actions/{action}?projectId=<p>&reason=<r>
                                                     → RunDetailDto (fresh state)
PUT  /brain/{tenant}/runs/{runId}/breakpoints?projectId=<p>   Body { breakpoints: [..] }
                                                     → RunDetailDto (replace the whole set; Project WRITE)
POST /brain/{tenant}/runs/{runId}/simulate?projectId=<p>      Body { outcome, output?, errorMessage? }
                                                     → RunDetailDto (result instead of executing, Project WRITE)
POST /brain/{tenant}/runs/{runId}/restart?projectId=<p>       Body { fromState?, debug?, breakpoints? }
                                                     → { runId } (new linked run from a finished one, Project WRITE)
```

Project-scoped, because that is the axis all sources share: a Magrathea run belongs directly to the project, a ThinkProcess via its session. A run from a foreign project answers **404, not 403** — the same form as with the workflow controller, so that the endpoint does not become an existence test.

The action route requires **`Project WRITE`**, not `READ` — it changes something. Unknown verb → **400**, unknown run → **404**, a source without control → **501**. What comes back is always the freshly read detail state, not what the caller promised itself from the action.

**Two ways of doing nothing — and they deliberately look different.**

- *Not applicable* ⇒ **no-op, no 409.** The button was rendered from a snapshot, and by the time the click arrives the run may legitimately have moved on. Stopping an already stopped run is no error.
- *Not visible* ⇒ **rejection, 404.** `RunSourceRegistry.perform` filters via `visibleTo` like every read; a run that the source hides from this subject is not touched for it either. The reverse case would be the worst of both: the effect occurs and the answer is 404 anyway. Being indistinguishable from "we don't know it" is intentional — the endpoint must not become an existence test.

The difference is not cosmetic: one says "was already so", the other "not yours". A no-op at this point would pretend to a surface that it had achieved something.

---

## 6. Control

`RunAction` is a closed vocabulary: `PAUSE` (start nothing new, finish what is running), `RESUME` (exactly undo that), `STOP` (pause, wind down what can be wound down, mark as finished) `STEP` (debug runs only: execute the next state, then halt again, [workflows §8.10](workflows.md)) and `ABORT` (end the task that a workflow run is waiting on as `cancelled`, only as long as it has a solvable handle, [workflows §8.11](workflows.md)). All concern the **execution** — the *evidence* of a run always survives.

Which of them are offered is derived by every source from the **current state**, not from a declaration per source. A finished run offers nothing, regardless of who produced it:

| Source | State | Offered |
|---|---|---|
| **process** | `INIT`/`RUNNING` | `PAUSE`, `STOP` |
| | `IDLE`/`BLOCKED` | only `STOP` — see below |
| | `PAUSED` | `RESUME`, `STOP` |
| | `SUSPENDED` | only `STOP` — the holding belongs to the **session**; a second owner of the same state is how a state starts to flutter |
| | `CLOSED` | — |
| **workflow** | `RUNNING` | `PAUSE`, `STOP` — with a solvable task additionally `ABORT` |
| | `PAUSED` | `RESUME`, `STOP` — for a debug run additionally `STEP` |
| | `DONE`/`FAILED`/`TERMINATED` | — |
| **compose** | running | only `STOP` |
| | terminal / abort already requested | — |

**`IDLE` and `BLOCKED` offer no pause**, for the simplest reason: `SessionLifecycleService.pauseProcess` pauses only what `isInterruptible` affirms — and those are exclusively `RUNNING` and `INIT`. A button that is rendered, pressed and then stays without consequence is worse than a missing one. It is also not the same as a rejection: that one is received by whoever touches a run they may not see (§5).

**Compose knows no pause**: the runner works through a fixed task list and has no safe halt point — a button that silently does nothing would be worse than none. The abort is **cooperative**: the run stays `STOPPING` until the running task is finished.

`perform` is **idempotent** for every source: an action that is not offered is a logged no-op, not an error.

## 6a. What v1 does not do

- **No deleting.** Neither per run nor as retention. For Magrathea this would remove exactly the audit trail that the append-only design protects.
- **No push.** Snapshot plus refresh button, like the Insights workflows tab. An exception is reading, not pushing: an open run that moves by itself (`RUNNING`, `STOPPING`) is silently re-read every two seconds as long as the tab is visible — otherwise a debug step shows only the moment of the click, not the halting shortly after. A run that waits for something (halted, human, end) is not re-read; its buttons each deliver the fresh state.
- **No removal of the view from the deep-link path.** The usual way remains the deep link: from the Cortex flow view (button "Run", §2b) and from the Insights workflows tab. On the landing page the view stands in the **expert level** next to areas/server tools/Insights — a list of instances is nothing one browses in everyday life, but the way there must not hang exclusively on another editor. Without `?project=` it opens with its own project sidebar.

### 6a.1 Compose runs are a time window

`ComposeRunRegistry` is an in-memory map: pod-local, capped, terminal runs swept away after ten minutes. There is no history.

That covers the case for which the view exists — "I have just started something, where is it" — and nothing beyond it. The detail page **names** the volatility, so that a vanished run does not look like an error.

---

## 7. Relation to the Insights workflows tab

The tab shows **definitions** from `_vance/workflows/` and their runs; it stays. The runs view shows **runs** of all sources, including those started from documents outside the cascade path, which never show up there. From the tab a link leads over per run.

Design history and the action stages: `planning/archive/runs-view.md`.
