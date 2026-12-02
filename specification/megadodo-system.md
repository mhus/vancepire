# Megadodo — Activity Feed per Project

> **Megadodo** is the coarse activity log of a project: what happened, and above all — what went wrong. Named after Megadodo Publications, the publishing house of the Guide on Ursa Minor Beta: a place that publishes without being clever itself.

Status: **v1 productive** (entity + service + REST + insights tab), verified in the browser on 2026-08-23. Design history: `planning/archive/megadodo.md`.

## 1. What for

The user does not see the actual logs (SLF4J, Loki, Grafana) and should not — there are too many, they answer a different question and sit behind operations access. Nevertheless work runs in their project that they did not trigger: schedulers fire, hooks react, events arrive, tools fail.

Megadodo answers two questions and no others:

1. **What is happening in my project?** — one event, one line.
2. **What went wrong?** — the more important case. A broken script in an Ursa event, a scheduler that has been failing since Tuesday, a tool that Agrajag has shut down.

Three hard rules follow:

- **Error lines carry a readable cause.** "Script `cleanup.js` line 14: `todo is not defined`", not "script execution failed". An error line from which one does not know what to do has missed its purpose.
- **Admission criterion for a new event:** *would the project owner want to know it?* — not *is it technically interesting?*
- **Errors are findable without a search** — highlighted, plus "errors only" as a single switch.

**Delineation.** Megadodo does **not** replace SLF4J/Loki (operator level), **not** `llm_traces` (LLM round trips), **not** the detail logs under `_vance/logs/` (one log per run) and **not** the [run view](runs-view.md) (`runs.html` shows *running* instances, Megadodo the chronicle). It is the layer above that points to these.

## 2. Data model

`MegadodoEventDocument` (`vance-shared`, collection `megadodo_events`) — append-only, nobody ever updates a row.

| Field | Meaning |
|---|---|
| `tenantId` | |
| `projectId` | `null` = tenant-wide (user created, project created) |
| `timestamp` | |
| `action` | dotted, lowercase: `scheduler.run`, `session.lifecycle` |
| `phase` | `START` / `END` / `SINGLE` |
| `outcome` | `success` / `failure` / `skipped`; `null` on `START` |
| `severity` | `INFO` / `WARN` / `ERROR` |
| `traceId` | brackets the lines of **one operation** |
| `actor` | who; `null` = system |
| `refType` + `refId` | **which thing** — the UI wires the link from it |
| `message` | human-readable; for errors the cause |
| `logPath` | project path of the detail log, if there is one |
| `details` | free-form |
| `expiresAt` | TTL anchor; `null` = unlimited |

### 2.1 `refId` vs. `traceId`

> **`refId` identifies the *thing*, `traceId` the *operation*.**

For the scheduler they fall apart (`refId` = scheduler name, `traceId` = the `correlationId` of **one** run) — that shows that they have to be two fields. For session life they coincide; that is fine and no reason to merge them.

`traceId` is **never invented anew**: it is the ID that the operation already has — `correlationId` for scheduler/hook/event, `sessionId` for session life, the name for project and user.

`refType` is a closed enum (`PROJECT`, `SESSION`, `PROCESS`, `USER`, `TOOL`, `SCHEDULER`, `HOOK`, `EVENT`, `DOCUMENT`), and the UI hard-wires **one** jump target per value. Deliberately so instead of a generic URI in the record: where a session is best shown is decided by the view, not the emitter. A value unknown to the UI simply renders without a link.

### 2.2 `SINGLE` is mandatory

"User created" has no duration. A pure START/END pair would force point events to invent an end.

Conversely: where a START has gone out, an END **must** follow — also in the skipped case. An operation without an END reads in the collapsed view as "still running", and that is exactly the signal for hanging operations; a skipped scheduler tick must not trigger it wrongly.

## 3. Emitting

`MegadodoService` (`vance-shared`) — **one specialized method per event type**, called directly at the place where the event happens.

No fan-out layer, no configuration list that decides what counts: the call site *is* the decision, and the complete inventory of what can appear in the feed is the set of public methods of this class.

Rejected and why — details in `planning/archive/megadodo.md`:

- **Megadodo as a second `AuditConsumer`.** `AuditService` discards events when the queue is full (by design: "Audit must never block a producer"). Defensible for a compliance log; for a feed that answers "did my scheduler fail last night?" the silently missing line is exactly the error that the feature is meant to prevent.
- **An emit allowlist as a property.** It would have filtered what is hand-set individually anyway — a second place for the same decision, and a forgotten entry fails silently.

### 3.1 Write path

Synchronous, one Mongo insert, in `try/catch`, errors only logged. No worker, no queue: **diagnostics must never endanger the run that they record** — the same rule by which `SchedulerLogService` catches its document upsert.

**Nothing is discarded on writing.** Making things quiet happens on reading (collapse pairs, filter action prefix, "errors only"): a wrong decision there is a filter fix, on writing it would be data loss.

### 3.1a The retention lookup reverses the dependency

`MegadodoService` resolves its retention via the settings cascade and thereby depends on `SettingService`. An emit **from** `SettingService` closes the circle, and no Spring context starts any more.

This is solved on the settings side with an `ObjectProvider<MegadodoService>` — deliberately there and not the other way round: settings are core infrastructure, the feed is diagnostics, and the core must not hold the diagnostics service open. `ProjectService` uses the same pattern for the permission layer.

**For new emit points that means:** a service that `MegadodoService` itself needs may hold Megadodo only lazily. Today those are exactly `RetentionSettingCache` and `MongoTemplate`.

**And the lookup is cached.** It ran per feed line via `SettingService.getStringValueCascade` — up to three uncached Mongo reads, for a number that practically never changes. `RetentionSettingCache` (`vance-shared`, TTL 1 min) sits in front; the LLM ledger uses the same cache and had the same problem twice over (twice per model call *attempt*). Deliberately **not** a general settings cache: most setting reads are correctness-relevant, a stale credential is an error. This one is bounded by its signature — key in, `int` out, and the only readers are retention paths.

### 3.2 Emit points v1

| Area | Action | Form |
|---|---|---|
| Project | `project.lifecycle` | `SINGLE` on create/close/reopen, tenant-wide; additionally target-status changes in `ProjectService.transitionStatus` (the only write point): *suspended* (**WARN**), *running again* (only from `SUSPENDED`/`IDLE`; `IDLE` (system decision) and `INIT → RUNNING` stay silent, the create line covers the first start) |
| Project home | `project.home` | `SINGLE`, tenant-wide, **four** lines: *claimed* (`success`), *released* (**WARN**), *lost* (**ERROR**), *homeless* (**ERROR**). `traceId` = project name, the residencies read as one history |
| Session | `session.lifecycle` | `START` on create, `END` on delete, `traceId = sessionId` |
| User | `user.lifecycle` | `START`/`END`, tenant-wide |
| Agrajag | `tool.health` | `START` on DOWN/DEGRADED, `END` on OK — **real transitions only** |
| Ursa scheduler | `scheduler.run` | `START` at the tick, `END` on success/error/skip |
| Ursa hooks | `hook.run` | `START`/`END` |
| Ursa events | `event.trigger` | `SINGLE` — the trigger surface reports only once, when it is over |
| Settings | `setting.change` | `SINGLE`; `WARN` for encrypted types. Project-scoped settings land in the project feed, tenant-/user-scoped tenant-wide |
| Trillian | `trillian.wakeup` | `SINGLE` — **only the successful wake-up call**, with the findings as the reason; `traceId` = idempotency key of the `<self-check>` command |
| Kits | `kit.lifecycle` | `SINGLE` on install/update/apply/uninstall. Four outcomes: `success`, `incomplete` (**WARN** — written, but something withheld), `failure` (**ERROR**), uninstall as **WARN**/`success`. `traceId` = one operation |
| Kit provisioning | `kit.provisioning` | `SINGLE`/`failure` (**ERROR**) — **only** what fails *before* a kit has a name: unreachable host, unreadable `provisioning.yaml` |
| LLM diagnostics | `llm.diagnostic` | `SINGLE`, **WARN** — post-mortem of an exhausted empty-response chain: `phantomToolCallSuspected` (ref = first named tool, `traceId` = processId) and `emptyModelResponse` (generic, ref = processId). Never on `finish=LENGTH` |

**LLM diagnostics is evidence reconstruction, not engine state.** The occasion is the silent drop of individual providers (observed: vLLM with GLM-5.3): a hallucinated tool call to a name outside the `tools` array is discarded together with the answer — the engine sees only an empty answer, the name itself **never arrives as data**. After the empty retries are exhausted the resilient layer fires the full `ChatRequest` (messages **and** `tools` array) at the diagnosis; it reconstructs mechanically which built-in names stand in the conversation text but were not offered (`origin`: `prompt` = prompt/recipe teaches a tool that the recipe does not have in `allowedToolsAdd` · `user` = user asks for a tool outside the surface · `context` = history). No candidate → `emptyModelResponse`, a real blank without a lever for action. Two lines deliberately equal (WARN): the phantom is the actionable case, but the blank too must be countable. The feed gets **every** occurrence — it is the counter.
**The value of a setting is never recorded** — not even for unencrypted types. A key that looks harmless today holds a token tomorrow, and a feed line is much easier to read than the settings collection. Who changed what where suffices for looking it up. (The same rule applies in the audit log; see `AuditService.settingsUpdate`.)

**The "who" has to arrive for that though.** `SettingService.set(...)` does not know the caller, so next to it there are `setAs(...)`/`setEncryptedSecretAs(...)` with an actor parameter that is filled by the paths that *have* it: admin REST, setting forms, profile editor. A `null` is not an unknown there but a statement — **not a human, but the server**: a token refresh, a bootstrap, a service writing its own salt. Exactly for that reason two forms instead of a mandatory argument that half of the callers would have to invent.

**The quiet round gets no line.** A due Trillian self-check whose nature finds nothing re-arms and keeps running — hourly, per loop, forever. That is the normal case, and normal cases do not belong in a feed that one reads to find the conspicuous. The same principle as with `tool.health`, where only real transitions count: what is recorded is the change, not the beat. The counter-check ("is the heartbeat running at all?") is answered by the `log.trace` line of the tick, not the feed.

**Where a project has lived.** A project belongs to exactly one pod at any time and moves when a pod dies, restarts or the master redistributes. "On which pod did it lie when that happened" was afterwards not answerable: there was only the *current* `homePodId` and a log line on a pod that may be gone.

**Four lines, one per thing that is actually observable:**

| Line | Severity | who notices | when |
|---|---|---|---|
| `claimed` | INFO | the taking-over pod, in `ProjectService.claim` | a project arrives here |
| `released` | WARN | the releasing pod, `@PreDestroy` | clean shutdown |
| `lost` | **ERROR** | the losing pod, `ProjectLeaseService` reconcile | pod was still running, lease gone nevertheless — GC pause, Mongo hiccup, master redistribution |
| `homeless` | **ERROR** | the master, `ClusterDistributorTick` | nobody holds it and it could not be placed |

A single arrival line is **not** enough, and that is the reason for the split: "arrived on B" says that A is done — but not whether A left cleanly, not whether A is still running and just no longer has it, and above all nothing about a project that has **no** home at all. The latter produces no arrival line precisely *because* nothing took it over.

**The arrival line carries where it came from — and when that lease was last renewed.** Without the timestamp two consecutive claims say only "something happened in between"; with it they say *how long* the project hung in the air, and thereby whether the handover was orderly or an outage. This is necessary because one kind of departure stays unobservable: a pod killed with SIGKILL runs neither the shutdown hook nor the reconcile tick.

**The line contains `ip:port`**, not only the pod ID: the operator's question is "which machine", and a pod ID no longer answers that once the pod has disappeared. The source is `LocationService.getPodAddress()` via `ClusterService.selfEndpoint()` — the same address that the pod also writes into the cluster registry.

**Written at the transition, not at the beat.** `claim` is idempotent and is at the same time the lease renewal; every path that *uses* a project runs through it — one line per call would be one line per session create. A rejected claim (another pod holds a living lease) writes nothing either, nothing has moved. And the renewal beat runs every minute on every pod: a healthy round writes nothing.

**`homeless` is the one exception to that and repeats** — once per distributor round, as long as the state persists. Unlike a tool outage, which has a state transition, this is not a one-off event but an ongoing incident: every round is another in which a project wanted to run and did not. A successfully placed project gets **no** line here — the target pod writes that on claim, including the origin.

**Why kits stand here at all.** A kit is the only thing that installs *software* into a project: documents, recipes, tool definitions, credentials. Whether that happened — and whether **everything** of it happened — the owner of the project must be able to look up. Via the provisioning path it additionally happens without anybody watching, and its failures are by nature quiet: a host that does not answer; a credential that could not be delivered and still reports the install as a success. Until these lines existed the only trace was a log line on the pod that happened to own the project. Exactly this class — "did not work and nobody noticed" — is what the feed is for.

**Emitted in `KitService`, not at the caller.** Thus admin REST, LLM tools, project create and provisioning produce the same lines — and the one path that runs unattended is not the one that stays silent.

Three delineations, all deliberate:

- **`incomplete` is a line of its own**, not a detail on a success line: an install that reports it is through while a credential is missing otherwise looks exactly like a complete one.
- What was skipped because of a **document lock** does *not* stand in the feed — that is the lock at work, not an outage.
- **Argument errors get no line.** "apply and writeManifest together" is seen by the caller immediately; the emit therefore sits *inside* the block that encloses resolve and write, not around the parameter checks before it.

**The eventless provisioning round gets no line** — the same principle as above. The tick runs every four hours over every project of the pod; "checked, nothing to do" would be the normal case and would make the feed unreadable. A *permanently* broken host on the other hand reports again every round, and that is intended: unlike a tool outage, which has a state transition, here every round is a failed attempt of its own.

**`kit.provisioning` is deliberately an action of its own** and not part of `kit.lifecycle`: it fires *before* a kit has a name — unreachable host, unreadable provisioning document —, so there is no kit operation to which it could belong. The failures of the operations that a round *starts* are reported by `kit.lifecycle` as with any other caller.

The scheduler `START` arises at the tick (not after the spawn): the reader wants to see that something has begun, and the detail log path is only computable there. The `END` comes, depending on the action type, from the process termination listener (recipe), synchronously (script) or not at all (workflow — there is `runs.html` for that).

## 4. Retention

`expiresAt` is computed per write from the settings cascade, Mongo's TTL monitor cleans up. **No prune job** — a job that has to run for the data to stay bounded eventually does not run; its predecessor `EventLogService.deleteOlderThan` had no caller at all.

Tri-state, the same convention as with the scheduler/event/web-run logs:

| Value | Meaning |
|---|---|
| `> 0` | Retention in days, clamped to 3650 |
| `0` | `expiresAt` stays `null` → unlimited (Mongo skips documents without the indexed field) |
| `< 0` | do not write at all |

Property `vance.megadodo.retention-days` (default 90), overridable per tenant/project via the setting `megadodo.retentionDays`. Read via the `RetentionSettingCache` (§3.1a) — a change takes effect delayed by up to a minute, which is inconsequential for "from when do future lines expire".

## 5. Reading

REST under `/brain/{tenant}/megadodo`:

| Endpoint | Purpose |
|---|---|
| `GET ?projectId&from&to&minSeverity&action&refType&refId&actor&q&cursor&limit` | one feed page, newest first |
| `GET /trace/{traceId}` | all lines of one operation, oldest first |

**Paging is keyset**, not offset — the feed grows while it is read, and an offset shifts the boundary between two pages (the same lesson on which the Centauri merge builds). The cursor is Base64 of `(epochMillis, mongoId)` and opaque; a broken cursor means "from the start", no error page — an old bookmark should show the newest page.

The query fetches **one more row** than the limit to recognize the existence of the next page without a second count query; the extra row never reaches the caller.

### 5.1 Authorization

`Action.ADMIN`, deliberately: the feed shows what ran under foreign identities and which tools failed.

- with `projectId` → `Resource.Project(tenant, projectId)`
- without → `Resource.Tenant(tenant)`

Tenant-wide lines (user created, project created) carry no `projectId` and therefore cannot belong to a project scope — reading them is a tenant admin decision.

**The checked scope is the read scope.** That applies to *both* endpoints, and for the trace it is the place where it can go wrong: `projectId` comes there as a query parameter, is checked — and then must also go into the query. `byTrace` therefore filters on `(tenantId, traceId, projectId)`. Otherwise `?projectId=<own>` with a foreign `traceId` would be a working look into another project, and the `traceId` is no obstacle for that: it is never invented anew (§2.1), so it is a borrowed ID — `sessionId`, `correlationId`, and for `setting.change` literally `scope:scopeId:key`, so enumerable.

## 6. Web UI

Tab **Activity** in `insights.html` (`MegadodoTab.vue`) — not to be confused with the existing `EventsTab`, which shows Ursa event *definitions*.

**Lines are collapsed by `traceId`**: one line per operation with duration, outcome and a colored status bar; a click expands and shows the individual lines. Thus the store is complete and the view nevertheless calm.

- The color bar on the left is the "is something broken" signal: red = failed, yellow = running/skipped, green = done.
- "Only failures" is a switch, not a clicked-together filter line.
- An operation **without an END** appears as `running` — for a scheduler run hanging in `BLOCKED` that is the desired visibility.
- **Expanding reloads `GET /trace/{traceId}`** instead of recycling the loaded page. Under "errors only" the page contains only the END line — but duration and run log link hang on the START line, and one needs it precisely in the case of an error.
- Duration is **not** denormalized; it stands in the two timestamps.

## 7. What v1 does not do

No live push (the view is refreshed manually — insights convention), no export, no LLM tool, no severity-dependent retention (the field allows it, v1 does not use it), no aggregation ("this scheduler failed 12× this week").
