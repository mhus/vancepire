# Vancetope — Wowbagger Think Engine

> **Wowbagger** is the **bulk processing engine for large, uniform
> record sets**: a source (LINES/JSONL, imported once as a document) is run in
> parallel chunks through fast, tool-less worker models
> and published as a document per chunk immediately. In front of it sits **no** batch robot,
> but a **chat agent (Ford adapt)** that clarifies the setup with the user,
> analyzes the source and steers the mechanical worker flood via `wowbagger_*` tools.
>
> Codename after the Adams Guide to the Galaxy: Wowbagger the Infinitely
> Prolonged — "You're a jerk". Design history and rejected alternatives:
> `planning/archive/wowbagger-engine.md`, implementation: `readme/wowbagger-engine.md`.

## 1. Role and classification

| | |
|---|---|
| Engine name | `wowbagger` |
| Role | Bulk record processor (parallel, crash-safe, conversationally controlled) |
| Model | Ford (chat loop, streaming, compaction) — adapted; skills as with Ford (active skills, word triggers, "Available skills", [skills](skills.md) §4g, §5), since 2026-10-13 |
| Recipe | `wowbagger` (listed, workers) |
| Worker | light workers behind an SPI (§6a): LightLlm (default `wowbagger-worker`), Zem (`engine: zem`), script (`engine: hactar`, `internal: true` or `workerScript`) — never a spawned process |
| Boundary | No record pipelines through a chat engine; Vance is no ETL framework |

## 2. Core principle

**Agent over mechanics.** The agent (LLM) decides *what* and *how fast*;
the engine mechanics (runner tick, worker threads, pointer) decide *in
which order records die*. The agent **never** processes
records itself — not even for testing; a canary is a pool start with one
chunk and a look at the published chunk document.

Three components:

1. **Agent** (`WowbaggerEngine`, Ford adapt): the full tool inventory plus
   `wowbagger_*` (invisible to other engines via `requiresEngineRoles("wowbagger")`).
   **Status is part of the prompt**: structure, run state,
   pointer, threads, errors, worker model — rendered fresh per turn, the
   agent knows without a tool call where the run stands.
2. **Pool** (`WowbaggerPoolService`): the runner thread (500 ms tick) keeps
   `threadsDesired` in sync — **always present, possibly with 0 threads**. Every
   worker rotates: claim a window at the pointer atomically (retry queue first) →
   worker call (§6a) → reply validation → publish chunk doc → continue.
3. **Structure** (`engineParams.wowbaggerState`, tolerant load): task,
   source, formats, chunk size, thread count, pointer, counters, ledgers —
   persisted after every chunk transition.

## 3. Documents as the medium

Source and result live as **documents**; the source file is **imported once**.
This holds for every target (CLIENT, DAEMON, RUNNER) and
therefore works in every installation, even without file access at the brain.
A chunk = a window over the stable source document (no payload spool).
Layout: `_wowbagger/<processId>/source.jsonl|.txt` (source),
`_wowbagger/<processId>/results/chunk-NNNNNN.jsonl|.txt`, merge result
`_wowbagger/<processId>/result.jsonl|.txt` (or `outputDoc` in the structure).

**Preparation as a file, import at start.** The agent prepares the source
with the normal `file_*` tools at the configured target (conversion,
download, export) and sets `source` to the path, as the `file_*` tools
address it. `wowbagger_start` reads the file **once** via `file_read`
(page by page, `startLine`/`maxLines`, streamed — never completely in memory)
and creates it as a source document; from then on the run reads only this
document. File, target, a connected client and the pod
play no role afterwards: a pod change or a disconnected client does not disturb the run,
and the former opt-in `sourceBackupMb` is dropped.

- The import is a **snapshot**. Changes to the file after the first
  start do not reach the run; `force` imports anew and starts at
  record 0. A resume uses the existing document and needs no
  access to the target.
- Without a target (`NONE`) and without an already imported document, the start
  fails with the clear message of the dispatcher.
- `wowbagger_check` before the first start streams the file directly from the target
  and checks it without creating the document.
- **Practical limit:** `file_read` computes a hash over the whole file per page;
  therefore few large pages (50 000 lines / 16 MB). Sources
  up to roughly 100–200 MB import comfortably, split larger ones beforehand.
- The `workerScript` of a script worker is imported on configuring, checking and
  starting by the same route to `_wowbagger/<processId>/worker-script`;
  the worker reads only the document.

**Reading as a long-lived stream.** Windows are assigned strictly in order at the
pointer, therefore the pool holds **one** open reader per run
over the source document: no reopening and no line skip per chunk.
Exceptions: first access/resume (skip up to the pointer, once), a
retry window behind the pointer (short-lived second reader), an aborted
stream (reopen once and skip up to the pointer). The reader is
closed on stop, end and error.

## 4. Chunk as the unit of work (crash consistency)

- **Publishing = commit**: `DocumentService.createText` of the chunk doc is
  the atomic step. Doc presence is the truth; `wowbaggerState` is
  only the index.
- **Adopt on resume**: `reconcileWave` — chunk doc present → adopt
  (recordsDone +=); missing → retry queue. The only loss boundary: the gap
  between publication and ledger update (max. 1 chunk, identifiable
  via the missing doc).
- **Retries in the pool**: a fresh worker call per attempt (budget
  `chunkRetries`), exhausted → failure ledger + agent wakeup. The agent
  decides (fix + `reRunFailed`), never the mechanics.
- **Idempotent merge**: full write over all chunk docs in index order;
  gaps (missing docs) are counted and logged.

## 5. Wakeups (agent connection)

Wakeups are a chat history note (`[pool] …`) **plus** a pending message on the
agent lane (auto-wakeup). The agent does not owe every wakeup
an answer — it acts when a decision is due.

| Type | Trigger | Throttle |
|---|---|---|
| Start/finish | pool start, run end (merge, including token costs) | — |
| Progress | every `wakeEveryRecords` committed records | `wakeEveryRecords` (0 = off) |
| Failure | chunk in the failure ledger | `failureCooldownSeconds` (default 300) |
| Heartbeat | `wakeEverySeconds` without other wakeups | base = last wakeup of any kind |
| Failure reset | — | `failureCount` counts every failed chunk; ack = re-run or `resetFailureCount` |

## 6a. Workers

A worker turns a chunk into exactly one output line per record. Pool
(claim, commit, retry, ledger, wakeups, merge) and worker are separate: the
SPI (`de.mhus.vance.brain.wowbagger.worker`) consists of `WowbaggerWorker`
(type, chosen by recipe), `PreparedWorker` (prepared once per start,
then called per chunk from several threads) and
`WowbaggerWorkerRegistry`. The pool checks the lines equally for all types.

| Type | Worker recipe | Unit | `task` | Model gate |
|---|---|---|---|---|
| `llm` | `internal: true` (default `wowbagger-worker`) | one LightLlm call per chunk | yes | profile model before the run |
| `zem` | `engine: zem` (Zem profile) | one decision per record | no — the questions are the task | decision model before the run |
| `script` | `engine: hactar` + `internal: true` (`params.script` = document) or `workerScript` (file at the work target, imported at start, profile `wowbagger-script-worker`) | one script run per chunk | as `vance.params.task` | **every** `vance.llm`/`vance.zem` call at runtime |

Other recipes (chat, strategy engines) are rejected on `configure`/`check`
— **no spawned process workers**: one think process per chunk
would be heavy and expensive and bring problems of its own (parent notification
floods the agent, follow-up questions without a human, process masses); what "Hactar or
Vogon as a worker" would mean in bulk is covered by the script worker.

**Zem worker:** `ZemService.prepare` once per start, then per record one
`decide` (JSONL record = state, projected by the profile's `stateSelect`),
sequential within the chunk — the parallelism is the thread count, capped by
the Zem throttle. Output: answers by question names (`ZemDecisionJson`, without
distribution); `mergeIntoRecord` attaches them as `_zem` to the record. Usage via
`ZemUsageAccumulator`, booked on every chunk commit.

**Script worker:** one run per chunk via `GraaljsScriptExecutor` —
`vance.params.records` (objects for JSONL, strings for LINES),
`vance.params.task`, `vance.params.chunk`; the result is — as with every
script here — the value of the **last expression** (a top-level `return` is a syntax error): a list of the same length (strings = line,
objects = one JSON line, no line breaks). The
script sees the tool surface of its process like any process-bound
script — what it does with it is decided by the caller. Timeout per chunk from
`params.timeoutSeconds` (default 120 s).

**Runtime gate (`ScriptCallPolicy`):** the script worker attaches to every
script execution a policy (`ScriptRequest.withCallPolicy`) that
`vance.llm` and `vance.zem` ask **before every provider call**: the resolved
model must be on `wowbagger.allowed-models`, and a chunk may make at most
`maxCallsPerRecord × records` calls (default 3). A violation = script
error naming the model = chunk error; the call does not take place. Thus the
agent may write worker scripts itself without bypassing the cost gate.
`vance.zem.decide` first prepares (`prepare`) and then decides.

## 6. Model gate (cost safety)

Worker calls are the cost driver (millions of records × model). The recipe name
alone proves nothing — alias remaps and project overrides stand behind it.
Therefore:

- The pool resolves the worker model **exactly like the LightLm call**
  (recipe → `params.model` → alias cascade) and persists it as
  `resolvedWorkerModel` (transparency: status block, `wowbagger_status`).
- `wowbagger_configure`, `wowbagger_start` and `reRunFailed` **refuse
  fail-closed** if the resolved model is not on the operator allow list:
  setting `wowbagger.allowed-models` (comma-separated, `*` wildcards,
  matched against `providerInstance:modelName` or the bare model name,
  case-insensitive). **No setting = nothing approved.**
- The allow list is read **without think-process scope** (only project →
  `_tenant`) — the agent cannot write the approval itself
  (`setting_set` on process scope would otherwise be a bypass).
- The approval is conversational: the refusal names the model and the
  allow list, the user decides, the operator sets the setting — by hand
  or via the setting form `agent-model-allowlists` (shared with
  `trillian.allowed-models`). An empty project value falls back to `_tenant`.
- `workerRecipe` in the structure selects the worker per run (§6a) — what is checked
  is always the *resolved* model; workers with a fixed model (LightLlm, Zem)
  before the run, script workers per call at runtime.
- `maxTokens` in the structure (agent-settable, default: recipe value): the
  output cap per worker call depends on the chunk size — per-run configuration,
  not recipe-fixed. **Note:** max_tokens is an output cap, not a
  context substitute — gateways clamp it to the context length and reject
  input+output > context with 400 (live lesson: 2000000 killed every call).

## 7. Tools (`wowbagger_*`, engine-role-gated)

| Tool | Effect |
|---|---|
| `wowbagger_configure` | Set the structure (task, source, formats, chunkSize, wakeup intervals, retries, maxTokens, workerRecipe, workerScript, maxCallsPerRecord, mergeIntoRecord, `resetFailureCount`) — only with the pool stopped; prepares the worker and checks the model gate |
| `wowbagger_start` | Live validation + start; `reRunFailed: true` re-fires the failure ledger (implicit failure ack); `force: true` re-processes the ENTIRE source from record 0 (pointer/counter/ledger reset, published chunk docs are overwritten — for a changed task/worker; exclusive with `reRunFailed`) |
| `wowbagger_stop` | Stop the rotation; structure, pointer and published chunks survive |
| `wowbagger_set_threads` | 0–64, live: 0 parks (structure stays), N>0 scales immediately |
| `wowbagger_check` | Preflight without worker calls: source readable + every record against the input contract (JSONL), record/chunk count, structure completeness, model approval — after configure, before start |
| `wowbagger_status` | Full structure as JSON including resolvedWorkerModel + approved |

Diagnosis for the human: `//wowbagger state` — the one-liner
(`100/20000 processed (1%), 4 threads, running`; failed chunks only if
present) for a quick look; `//wowbagger` (or `//wowbagger info`)
the full picture — read-only, without a lane (`runsOnLane=false`, Zaphod argument: a diagnostic verb that waits behind
a hanging agent turn is useless exactly when one
needs it). Shows run state, task/source, progress, worker model +
approval, wakeup intervals, failure ledger with chunk reasons and
result doc — live from the pool (handle during the run, otherwise persisted).

**Switching workers without the agent:** `//wowbagger worker` shows the worker (type,
recipe, script, model, approval); `//wowbagger worker <recipe> | --script
<path> | default [--check]` switches. The same preparation and gates as
`wowbagger_configure`, only with the pool stopped (a switch in the middle of the run
would mix two workers in one result — for a complete rerun
`wowbagger_start force: true`). The write operation runs under the
pool lock instead of on the lane — the command remains operable even behind a hanging
agent turn. A switch leaves a `[pool]` note in the history,
without a wakeup.

## 8. What Wowbagger is NOT / v1 limits

- No ETL: no joins, no transformations between records, no
  schema mapping — one record in, one record out.
- **Canonical JSONL instead of CSV support:** every source that is not LINES/JSONL
  (CSV, Parquet export, doc) is converted by the agent before the start with
  a script (`python3` via `exec_run`) into a JSONL file at the work target —
  mechanically, no LLM cost per record — and declares
  `inputFormat: jsonl`. The pool enforces the contract: every claimed
  record must be a JSON object (validation before the worker call,
  chunk fail with a named record number, no provider calls for
  deterministically broken input).
- No record-hash idempotency in v1 (§6.2 of the plan remains a variant point);
  the idempotency boundary is the chunk (doc adopt).
- The agent processes no records itself — not even "just a few
  for testing".

## 9. Tests

- `WowbaggerReplyValidationTest` — reply contract (one line per record,
  JSONL object per line), state round trip + tolerant legacy load
  (Zaphod lesson), `modelApproved` wildcard/comma/fail-closed.
- `WowbaggerPoolServiceTest` — rotation + merge, failure ledger with
  cooldown wakeups, re-run with counter reset, heartbeat, parking,
  model gate refusal (pool stays idle, resolution persisted).
- `qa/ai-test/WowbaggerBulkAiTest` — E2E with real models: agent flow
  (configure → check → start), pool rotation, chunk publish, merge;
  **mechanical verification of every output record** (deterministic
  transform, 12 records / 2 chunks), structure/cost/gate asserts
  against the persisted `wowbaggerState`. Only via `scripts/qa.sh` (real calls).
- Worker SPI: `WowbaggerWorkerRegistryTest` (selection, rejection
  of non-light recipes), `LightLlmWorkerTest`, `ZemWorkerTest`,
  `ScriptWorkerTest` (contract, script sources, gate via the policy),
  `WorkerCallPolicyTest`, `GraaljsScriptExecutorCallPolicyTest` (the policy comes
  through the real executor all the way into `vance.llm`), pool test with a stub worker
  (commit hook per chunk, no `task`/no allow list without a fixed model),
  `switchWorker` + `//wowbagger worker` in `WowbaggerPoolServiceTest` /
  `WowbaggerCommandHandlerTest`.
- `qa/ai-test/WowbaggerWorkersLiveTest` (`@Tag("manual")`,
  `VANCE_OLLAMA_LIVE=1`) — pool without an agent against local `nimble`: Zem worker
  with `mergeIntoRecord`, script worker with `vance.zem`, the runtime gate rejects
  a non-approved model.

## 10. References

- Design history, rejected alternatives, live test findings:
  `planning/archive/wowbagger-engine.md` (§4a pivot, §4a.1 extensions)
- Worker SPI (LightLlm/Zem/script, rejected process workers):
  `planning/archive/wowbagger-workers.md`; Zem: `specification/zem-engine.md`
- Implementation: `readme/wowbagger-engine.md`
- Framework: `specification/think-engines.md`,
  `specification/light-llm-service.md`,
  `specification/recipes.md`
