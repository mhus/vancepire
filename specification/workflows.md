# Vancetope — Workflows

> A **workflow** is a project-scoped automation: a state-machine plan made of typed tasks (agent / shell / script / tool / gate / timer / condition / sub-workflow / terminal) that is started by external triggers and runs over append-only journal records. Workflows live as YAML documents under `_vance/workflows/<name>.yaml` in the document layer.
>
> Workflows are **not** a replacement for session-driven chat engines (Arthur). They are the layer *above* the engines: they spawn Jeltz/Ford/Marvin as sub-tasks, evaluate conditions on structured outputs, and survive session boundaries — some workflows run for weeks.
>
> **Vogon is the same runner with a different binding**: a run that belongs to a session and a process, instead of only to a project. One grammar, one journal, two modes of operation — see §13a and [vogon-engine](vogon-engine.md).
>
> Every workflow definition is declarative configuration. On every start the engine freezes the complete YAML as a snapshot in the run — edits to the source document do not affect running runs.
>
> See also: [kits](kits.md) | [scheduler](scheduler.md) | [events](events.md) | [recipes](recipes.md) | [jeltz-engine](jeltz-engine.md) | [vogon-engine](vogon-engine.md) | [user-interaction](user-interaction.md)

---

## 1. Terms

| Term | What it is |
|---|---|
| **Workflow doc** | YAML document under `_vance/workflows/<name>.yaml` in the project or in the `_tenant` tenant scope. The file name (without `.yaml`) is the workflow name. |
| **Workflow run** | A running instance, identified by a `workflowRunId` (full 32-hex UUID, dash-stripped — unique across all scopes). Persisted as an append-only journal in the Mongo collection `magrathea_journal`. |
| **State** | Entry under `states:` in the YAML. Carries a task type, an optional `storeAs:` variable, transitions (`on:`/`catch:`) and possibly a retry block. |
| **Task** | An execution instance of a state. Persisted in the Mongo collection `magrathea_tasks` while it is pending/claimed/running. |
| **Outcome** | String that a task produces at the end (`success`, `failure`, or type-specific such as `approved`, `business_error`, `timeout`, `fired`). Matched by the transition resolver against `on:`/`catch:`. |
| **Journal** | Append-only audit trail of typed records (`StartRecord`, `StateEnteredRecord`, `TaskStartedRecord`, `TaskResultRecord`, `VarRecord`, `StatusRecord`, `ResultRecord`, …). Source of truth for every run; all status views are projections. |
| **Frozen snapshot** | The complete YAML body stored in the `StartRecord` at `start()`. Running runs read exclusively from it. |

**Workflow ↔ recipe ↔ engine:** engines are code (Arthur/Ford/Vogon/Marvin/Jeltz). Recipes are named engine configurations. Workflows orchestrate tasks — some of these tasks spawn recipes. A workflow state definition references a recipe by name; inline recipe definitions are not allowed.

---

## 2. Workflow YAML Schema

```yaml
# _vance/workflows/pr-review.yaml

description: |
  Pull request review flow: plan, tests, review gate, merge.

version: "1"
start: plan

parameters:
  pr_url:    { type: string,  required: true }
  reviewer:  { type: string,  required: false, default: "@maintainers" }

bounds:
  maxTotalCostUsd:     10.0
  maxWallclockSeconds: 604800       # 7 days
  maxTaskSpawns:       100

allowedTools:
  - github.merge_pr
  - github.add_comment
  - web_search

tags: [pr, review]

states:
  plan:
    type: agent_task
    recipe: jeltz
    params:
      prompt: "Analyse PR ${params.pr_url}, identify risks, propose review plan."
      schema:
        type: object                  # mandatory — Jeltz rejects anything else
        properties:
          risk:        { type: string, enum: [low, medium, high] }
          focus_areas: { type: array,  items: { type: string } }
    storeAs: plan_output
    timeoutSeconds: 600
    on:
      success: run_checks
    catch:
      agent_error: human_review

  run_checks:
    type: shell_task
    run: "npm test && npm run lint"
    dirName: workspace
    timeoutSeconds: 1800
    retry:
      maxAttempts: 2
      on: [technical_error, timeout]
      backoffSeconds: 60
    on:
      success: route
    catch:
      business_error: debug
      technical_error: escalate

  route:
    type: condition_task
    transitions:
      - if: "#state['plan_output']['risk'] == 'low'"
        to: merge
      - else: human_review

  human_review:
    type: gate_task
    inbox:
      kind: APPROVAL
      title: "PR ${params.pr_url} approve?"
      assignedTo: "${params.reviewer}"
      criticality: NORMAL
    timeoutSeconds: 604800
    storeAs: review_decision
    on:
      approved: merge
      rejected: plan
    catch:
      timeout: escalate

  merge:
    type: tool_task
    tool: github.merge_pr
    params:
      url: "${params.pr_url}"
    on:
      success: done
    catch:
      permission_error: escalate
      technical_error:  retry_or_abort

  debug:
    type: agent_task
    recipe: ford
    params:
      prompt: |
        Diagnose the failing checks and propose a fix.
        stderr: ${state.check_output.stderr}
    on:
      success: run_checks
      failure: escalate

  retry_or_abort:
    type: gate_task
    inbox:
      kind: DECISION
      title: "Merge tool kept failing — retry or abort?"
      options: [retry, abort]
    on:
      retry: merge
      abort: escalate

  done:
    type: terminal
    outcome: success
    result:
      summary: "${state.review_summary}"

  escalate:
    type: terminal
    outcome: failure
```

### 2.1 Top-level fields

| Field | Required | Meaning |
|---|---|---|
| `$meta` | optional | Reserved header block of the document layer. Carries `kind: vance-workflow` (§2.5). Ignored by the workflow parser. |
| `description` | optional | Audit marker, visible in web UI listings. |
| `version` | optional | Free string, ends up in `StartRecord.workflowVersion`. |
| `start` | **yes** | Name of the initial state. Must exist in `states:`. |
| `parameters` | optional | Map of caller param schemas. Permissive pass-through: caller params outside the schema are passed on. |
| `bounds` | optional | Global guard rails per run (§9). |
| `allowedTools` | optional | Workflow-specific tool whitelist; AND-combined with project + tenant pools (§10). |
| `tags` | optional | Audit labels. |
| `layout` | optional | **For the drawing only.** Map state name → `[x, y]`, the upper left corner of the state in the diagram (`plan: [120, 40]`, integers, a 20 grid). If the block is missing, the editor arranges on its own (§13.1). The engine does not read it; it stands in the frozen YAML of a run, so the run view shows the author's arrangement. An entry that is not a number pair is overlooked. |
| `states` | **yes** | Map state name → state spec. At least one state, must contain `start`. |

### 2.2 Common state fields

| Field | Meaning |
|---|---|
| `type` | Required. One of `agent_task` / `shell_task` / `script_task` / `tool_task` / `gate_task` / `timer_task` / `condition_task` / `workflow_task` / `for_each_task` / `end` / `terminal`. |
| `description` | Audit string. |
| `timeoutSeconds` | Task-level timeout. Synchronous types (`shell_task`/`script_task`) block the lane up to `waitMs`. The asynchronous ones — `gate_task`, `agent_task`, `workflow_task` — have nothing to block and instead get a parallel timer that the scanner fires with outcome `timeout` (§5.4). If the timer runs first, a waiting `agent_task` is additionally cleaned up: its ThinkProcess is closed, so that no agent keeps computing on an answer nobody reads any more. A `workflow_task` lets its sub-run keep running — ending a run from outside needs the stop path that does not exist yet. |
| `storeAs` | Variable key. For non-null output the dispatcher writes a `VarRecord(key, value)` into the journal. |
| `on:` | Map outcome → next state. Checked first by the resolver. |
| `catch:` | Map error kind → next state. Outcome interpreted as an `ErrorKind` enum (case-insensitive, dashes→underscores). |
| `retry:` | Spec with `maxAttempts`, `on: [error-kinds]`, `backoffSeconds`. State-level retry preempts the resolver routing (§4.3). |
| `enterCounter:` | Name of a variable that is incremented by 1 on **every** entry into this state (§2.2a). |
| `resetCounters:` | List of variables that are set to 0 on entry — before `enterCounter`. |

### 2.2a Counters — how a plan counts its rounds

A back edge is only a loop once it is bounded. `enterCounter:` counts entries into a state, `resetCounters:` resets. Both are **ordinary variables** (`VarRecord` in the journal): readable as `#state['rounds']` in a condition, as `${state.rounds}` in a prompt, visible in the run view. No second notion of state, no second place to look.

```yaml
setup:
  type: condition_task
  resetCounters: [rounds]        # on the state that BEGINS the section
  transitions:
    - else: work

work:
  type: agent_task
  enterCounter: rounds
  ...

check:
  type: condition_task
  transitions:
    - if: "#state['rounds'] >= 5"
      to: escalate
    - else: work
```

**The reset is not optional.** A purely monotonic counter is wrong on the second entry into the same section — and that happens as soon as a `catch:` routes back there. The error is silent: the plan gives up after one round instead of five, and nothing says so.

Order: first `resetCounters`, then `enterCounter`. A state that begins a section *and* is its first step can therefore declare both and ends up at 1.

Non-numeric values (because the plan uses the same variable otherwise) restart the count instead of killing the run — a broken counter is a plan bug to look up in the journal, not a reason to abort in the middle of a run.

### 2.3 YAML 1.2 boolean semantics

The workflow parser uses a custom resolver with YAML 1.2 boolean rules: only `true`/`false` are coerced. The barewords `on:`/`off:`/`yes:`/`no:` stay strings — otherwise the SnakeYAML defaults (YAML 1.1) would rewrite the `on:` transition block keyword into `Boolean.TRUE`.

### 2.4 Dataflow — `${params.X}` / `${state.X}`

Every string value in a state spec may carry placeholders that are resolved **immediately before** task execution (centrally in the dispatcher over the whole spec map, before the type executor sees it):

- `${params.<key>}` — a run parameter (from `parameters:`).
- `${state.<key>}` — a variable that an **earlier** state wrote via `storeAs: <key>`. Nested access works: `${state.review.summary}`.

That is how data flows from task to task: a task writes its output with `storeAs`, a later one reads it via `${state.<key>}` in prompt, tool param, gate title/body or terminal `result`. A missing key resolves to an empty string (no crash). Values without `${…}` stay untouched.

This is **different** from the SpEL in `condition_task.transitions[].if` (`#state['k']` / `#params['k']`, §3.6) — SpEL evaluates conditions, `${…}` substitutes text.

### 2.5 Document kind `vance-workflow`

A workflow document carries the document kind **`vance-workflow`** — the first member of the `vance-*` kind family that types Vance's own configuration documents (`vance-scheduler` is implemented — [scheduler](scheduler.md) §2a; in future `vance-recipe`, …). It is set as with every YAML document via the reserved `$meta` block at the start of the file:

```yaml
$meta:
  kind: vance-workflow

start: plan
states:
  …
```

`YamlHeaderStrategy` mirrors `$meta.kind` into the `kind` field of the document; the workflow parser reads only named top-level keys and ignores `$meta`. Existing documents without a header thereby stay valid — they are merely untyped.

**Kind and location are independent.** The kind says *what the document is*, the path says *whether it is active*:

- A document with `kind: vance-workflow` is a workflow definition anywhere in the project — as a draft, template or archived copy — and is validated the same everywhere.
- **Resolvable by name** is only what lies under `_vance/workflows/<name>.yaml`: only there does the cascade (§6) apply. All name-based triggers (§8) — tool, scheduler, Ursahook, sub-workflow — find a workflow exclusively there. The path is not part of the type, and the kind does not make a document startable.
- **Directly startable**, on the other hand, is any document, via the path-based start (§8.7) — the way the run view takes for "Run this document".

**Validation.** The `WorkflowKindHandler` (`vance-shared`, package `magrathea`) delegates to the same parser that `start()` runs (`MagratheaWorkflowLoader.parseYaml`) — a finding therefore means exactly what a start would reject: missing `start:`/`states:`, unknown task type or error kind, transition to an undeclared state. The handler is **not** coupled to `vance.services.magrathea`: the kind stays known and checkable on every pod, even where no workflow runs. Visible via `kind_validate`, `GET /brain/{tenant}/documents/validate` and the auto-check of the body-write tools.
The third write path is `doc_write` without `kind`: `WorkflowKindHandler.detectsPath` claims exactly the paths that the loader reads (`<prefix><name>.yaml`), so that an untyped write lands as `vance-workflow` instead of `text` and the validation above runs.

---

## 3. Task Types

Eleven types, all sharing the same lifecycle model: every task produces a `TaskCompletedEvent` with an outcome string that triggers the transition resolver. Sync vs. async types differ only in **who** writes the `TaskResultRecord`.

| Type | Synchronous? | What it does |
|---|---|---|
| `condition_task` | yes | SpEL branch match over the `transitions:` list. Sets `nextStateOverride`. |
| `tool_task` | yes | Calls `tool:` via the tool dispatcher. Output = tool result map. |
| `shell_task` | yes (blocks lane up to `timeoutSeconds`) | Shell command on the project's runner. Output = `{status, exitCode, stdout, stderr, durationMs}`. |
| `script_task` | yes (blocks lane up to `timeoutSeconds`) | JS script via the unified script executor (`ScriptActionExecutor`). Output = script return value. |
| `terminal` | yes | Writes `StatusRecord(DONE/FAILED)` + optional `ResultRecord`. No transitions. |
| `agent_task` | no | Spawns a ThinkProcess via recipe. Completion via ThinkProcess termination event. |
| `gate_task` | no | Creates an inbox item. Completion via inbox answer event. |
| `timer_task` | no | Schedules an entry in `magrathea_timers`. Completion via timer scanner. |
| `workflow_task` | no | Spawns a sub-workflow. Completion via sub-run terminal event. |
| `for_each_task` | yes | Loop over a list in the same workflow: decides `each` (into the body) or `done`, sets the element as a variable (§3.9). |
| `end` | yes | End of the surrounding block, today: of a loop pass — sends the run back to the loop; no further arrow (§3.9). |

### 3.1 `agent_task`

```yaml
plan:
  type: agent_task
  recipe: jeltz
  params:
    prompt: "Analyse the PR ..."
    schema: { ... }
  storeAs: plan_output
  timeoutSeconds: 600
  on:
    success: run_checks
  catch:
    agent_error: human_review
```

`recipe:` is mandatory, resolved via the normal recipe cascade. `params:` lands as `engineParams` on the spawned ThinkProcess. Jeltz consumes `prompt`+`schema` directly; Ford/Vogon/Marvin read recipe-specific fields.

**`params.prompt` is delivered.** After `start()` the executor pushes the prompt as `USER_CHAT_INPUT` into the pending queue of the spawned process — the same seed that `SpawnActionExecutor` lays for `initialMessage`. Reactive engines need this: they wait for a message and would otherwise stand idle. Jeltz reads its prompt from `engineParams` and ignores the queue.

**No delegation in the step.** The executor removes `process_spawn` from the agent's tool surface. An agent that opens workers of its own builds a second plan next to the written one — invisible in the diagram, invisible in the run view, and past `bounds.maxTaskSpawns`, which counts workflow tasks and no agent-owned processes. Fan-out belongs in the workflow: further states or a `workflow_task`. A side effect on which the completion criterion below depends: without delegation `IDLE` unambiguously means "done" and not "I am waiting for my child".

Outcome mapping:

- **Jeltz**: wrapper parse from the last assistant message. `success: true` → `outcome=success`, `output=data`. `success: false` → `outcome=agent_error`, `output=lastInvalid`.
- **Turn end (all other engines)**: only Jeltz ends itself — Ford, Vogon, Marvin and Arthur end a turn at `IDLE` or `BLOCKED` and wait for the next message, which never comes in the workflow. Therefore the **end of the turn** is the completion criterion, not the closing of the process: `RUNNING → IDLE` → `success`, `RUNNING → BLOCKED` → `needs_input`. Output is the last assistant message in each case; Magrathea closes the process itself afterwards. What matters is the **previous** status: `INIT → IDLE` is a started agent that has done nothing yet and must not count as completion.
- **Terminal close**: `DONE`/`AUTO_CLOSE` → `success`. `STALE` → `technical_error`. `STOPPED`/`ARCHIVED`/`USER_DELETE`/`ABANDONED` → `cancelled`.

**Judgments: `decide:` and `score:`.** An `agent_task` whose purpose is a judgment can declare how its answer is to be read. The reading becomes the **outcome**, so `on:` routes it like any other — no second branching vocabulary.

```yaml
classify:
  type: agent_task
  recipe: ford
  params: { prompt: "Is the outline unambiguous, ambiguous or contradictory?" }
  decide:
    options: [unambiguous, ambiguous, contradictory]   # without options: [yes, no]
    maxCorrections: 2
  storeAs: clarity
  on: { unambiguous: write, ambiguous: ask_human, contradictory: rebuild }
```

```yaml
review:
  type: agent_task
  recipe: ford
  params: { prompt: "Rate it. Answer as a JSON object with score 0.0–1.0." }
  score:
    bands:
      - { atLeast: 0.7, outcome: approved }
      - { atLeast: 0.2, outcome: revise }
      - { default: true, outcome: rejected }
    maxCorrections: 2
  storeAs: review          # the whole object, not only the score
  on: { approved: publish, revise: writer, rejected: escalate }
```

Rules:

- **Exactly one of the two** per state. Two judgments from one step would fight over the outcome; whoever needs both writes two states.
- **The scale is fixed `[0.0, 1.0]`.** An answer outside is rejected instead of mapped — otherwise `0.7` would mean something different in every plan. The score is read from the **last** JSON object of the answer.
- **Bands are matched top to bottom**, the first matching one wins. So write them **descending**, `default:` last. Ascending thresholds or a `default:` before other bands are rejected when the plan is loaded — otherwise a `0.9` would silently run into the lowest band, and the plan would route differently from how it reads.
- **`decide:` matches whole words**, case-insensitively, first occurrence wins. "noise" is not a "no". `_` and `-` belong to a word as well: `needs_work` is **one** token, from which no `work` is read.
- **Malformed answers are asked again**, not rated: up to `maxCorrections` times (default 2) in the **same** process, so that the model sees its own attempt and the objection. Only after that does the state end as `agent_error`. A model that delivers prose instead of a token has not missed the task — it has misunderstood the question.
- **No matching band and no `default:`** is an author gap, not a model error: the state ends as `agent_error`, asking again could change nothing about it.

`needs_input` is **not** an error kind but a regular outcome for `on:` — the agent asked a question instead of failing. The workflow typically routes it to a `gate_task`:

```yaml
  work:
    type: agent_task
    recipe: ford
    params:
      prompt: "…"
    on:
      success: review
      needs_input: ask_human
```

The pattern is completed by a FEEDBACK gate that puts the question (the last assistant message, via `storeAs`) and returns the answer into the same phase — the answer stands as `${state.<key>.text}` in the next prompt, empty on the first run. Routing a question to an approval gate puts a question for sign-off to the human (that is how `waterfall` was wired until 2026-10):

```yaml
  work:
    type: agent_task
    recipe: ford
    params:
      prompt: |
        …
        Answer to your earlier question (empty on the first run):
        ${state.work_answer.text}
    storeAs: work
    on:
      success: review
      needs_input: ask_work
  ask_work:
    type: gate_task
    inbox: { kind: FEEDBACK, title: "The agent needs input", body: "${state.work}" }
    storeAs: work_answer
    on:
      success: work
```

A Ford agent delivers `needs_input` only if it is stuck (chat safety stop, [ford-engine §4](ford-engine.md)) — an answer is `success`.

Sub-ThinkProcesses run in a dedicated system session `_magrathea_<runId>`, analogous to the scheduler pattern.

### 3.2 `shell_task` & `script_task`

Two separate task types — historically `script_task` was shell-only; JS execution is now a type of its own, and the shell executor is now called `shell_task` (rename in `MagratheaTaskType`, symmetrical to `trigger-actions.md` §4).

**`shell_task`** — shell command on the runner:

```yaml
run_checks:
  type: shell_task
  run: "npm test && npm run lint"
  dirName: workspace
  timeoutSeconds: 1800
  on:
    success: review
  catch:
    business_error: debug
    technical_error: escalate
```

Delegates to the project's runner (`exec.start`/`exec.status`). `dirName:` references a RootDir on the runner; if it is missing, the task creates one for the duration of the command. If the project has no runner (also no central fallback), the task ends with `technical_error` (`unavailable`). Output = `{status, exitCode, stdout, stderr, durationMs}`.

Outcome mapping:

| ExecJob status | exitCode | Workflow outcome |
|---|---|---|
| `COMPLETED` | `0` | `success` |
| `COMPLETED` or `FAILED` with exit code | `≠0` | `business_error` (the command said "no") |
| `KILLED` | — | `timeout` (watchdog kill) |
| `RUNNING` | — | `timeout` (waitMs exhausted) |
| `FAILED` without exit code / `ORPHANED` | — | `technical_error` (the command could not run) |

**`script_task`** — JS script via the unified script executor (`ScriptActionExecutor`, the same path as script trigger actions — see `trigger-actions.md` §4.4):

```yaml
transform:
  type: script_task
  source: document          # document | workspace
  path: _vance/scripts/transform.js
  dirName: workspace        # optional workspace RootDir
  timeoutSeconds: 120
  on:
    success: next
  catch:
    technical_error: escalate
```

The script return value is the task output (readable via `storeAs`). Outcomes: `success` / `technical_error`.

### 3.2a Triggers in the service catalog

The catalog is **one source with two consumers**: `tool_task` reads the tools, hooks (events) read `triggers:`. A trigger is
a **template**, nothing about it runs by itself:

```yaml
triggers:
  - name: push
    description: { en: "A push to a repository" }
    mode: webhook                 # webhook (default) | poll
    handler: github               # optional: SPI class for what cannot be declared
    event:                        # webhook: what the generated event starts with (auth.signature, idempotencyHeader, rateLimit, reply, …)
      auth: { signature: { header: X-Hub-Signature-256, secretSetting: webhook.github.secret, prefix: "sha256=" } }
      idempotencyHeader: X-GitHub-Delivery
    subscribe:                    # optional pair: calls that register and deregister the URL with the provider
      tool: github_rest__repos_create_webhook
      params: { owner: "…", repo: "…", config: { url: "${url}", secret: "${secret}", content_type: json } }
      idFrom: json.id             # where in the result the ID of the registration stands
    unsubscribe:
      tool: github_rest__repos_delete_webhook
      params: { hook_id: "${subscription}" }
    inputs:                       # what the person says when switching on; available as ${input.<name>}
      - { name: owner, description: { en: "Repository owner" } }
      - { name: repo,  description: { en: "Repository name" } }
    payloadSchema: { type: object }
  - name: new-message
    mode: poll                    # instead of an event a scheduler arises
    poll:
      tool: slack_rest__conversations_history
      schedule: "0 0/5 * * * *"      # Quartz cron with seconds, like the scheduler
      params: { channel: "C0123", oldest: "${cursor}" }
      itemsFrom: json.messages       # list in the result (default json)
      idFrom: ts                     # ID of an entry (default id)
      cursorFrom: json.latest        # optional: value that the next fetch receives as ${cursor}
      initial: skip                  # skip (default) | all
```

**Inputs (`inputs:`).** What the service cannot know — a channel, a repository — the trigger asks for when switched on
(`name`, `description`, `required`, default true). Available as `${input.<name>}` in the event template, in `subscribe`/`unsubscribe` and
in `poll.params`. Missing required inputs and unknown names are rejected (a typo in the name would otherwise leave the value silently
unused). They stand in the generated event under `inputs:` (deregistration needs them again) or in the parameters of `catalog_poll`.

**Tool names.** `tool:` names an operation either completely (`slack_rest__conversations_history`) or short
(`conversations_history`). Short is resolved against the installed packs that the entry describes (`match`), because the name under which
an operator installed a pack is their business; if the operation is missing, it says "is its tool pack installed?".
An entry that describes packs **by type** has several possible packs; which one is meant is said by the trigger via an input: `poll.tool` may
carry placeholders (`${input.pack}__list_messages`), and the input `pack` names the name of the pack. The trigger `new-mail` of the entry `imap` uses this
(default folder of the mailbox, unread mails, `idFrom: messageId`; a mail is handed over once, even if it stays unread).

Placeholders in the `params`: `${url}` (public URL of the event from `vance.web.public-base-url`), `${secret}`, `${event}`, on
deregistration `${subscription}` (the ID from `idFrom`).

**Polling.** A poll trigger creates two ordinary documents that the user then edits freely: a **workflow** `_vance/workflows/<name>.yaml` and a **scheduler** `_vance/scheduler/<name>.yaml` (`overlap: skip`, tags `catalog` and `<service>/<trigger>`) that starts it. There is no hidden helper workflow. The workflow has six states:

```yaml
start: poll
states:
  poll:                                # asks the provider (read only): new entries + pending
    type: tool_task
    tool: catalog_poll
    params: { name: <name>, from: <service>/<trigger>, inputs: {…} }
    storeAs: polled
    retry: { maxAttempts: 3, on: [rate_limited, unavailable], backoffSeconds: 30 }
    on: { success: each }
  each:                                # the loop (§3.9) over the new entries
    type: for_each_task
    items: "${state.polled.items}"
    on: { each: handle, done: commit }
  handle:                              # the body — this is the user's part; the entry stands in ${state.item}
    type: agent_task
    recipe: ford
    params: { prompt: "Handle this new entry from <service>/<trigger>:\n${state.item}" }
    on: { success: next }
    catch: { agent_error: next, technical_error: next, timeout: next }
  next:                                # the end of the body (§3.9): back to the loop
    type: end
  commit:                              # only now is the state written
    type: tool_task
    tool: catalog_poll_commit
    params: { name: <name>, pending: "${state.polled.pending}" }
    on: { success: done }
  done: { type: terminal, outcome: success }
```

If the call names an existing **target workflow** that already processes an entry, `handle` becomes a `workflow_task` on it instead (`params.payload: "${state.item}"`, `on: { success: next, failure: next }`) — the same workflow can then serve webhook and poll. An entry that fails is skipped (`catch` or `failure` lead to the `end`), so that the tick commits anyway; without this path the run would stop and the same entry would come again at every tick. If you take the `catch` line out, an error stops the run.

Only the commit writes the state (`_vance/trigger-state/<name>.yaml`: the last 1000 IDs and the cursor) — if a tick dies in between, it is repeated and an entry comes **at least once**, not possibly never. The first fetch is a baseline (`initial: skip`): it remembers what is there and delivers nothing; the whole history of a service should not trigger one run per entry. An error answer of the provider (`ok: false`) is returned unchanged by `catalog_poll`, so that the `tool_task` sorts it (429 → retry with `Retry-After`, 401 → none). An entry older than the 1000 remembered IDs would be delivered again.

Because workflow and scheduler are ordinary documents, **`DELETE …/workflow-triggers/{name}` removes only the scheduler and the state**: the workflow stays, because after the first change it is the user's work. The scheduler points directly at the workflow, which is why the poll trigger appears in the editor as a source of this workflow (§13.1).

Checked on load: unique names, known `mode`, `subscribe`/`unsubscribe` only together (a registration that cannot be
removed is a leak), `poll` needs `tool` and `schedule` and excludes `event`/`subscribe`. The list is delivered with
the catalog of the `workflow-tools` endpoint. Turning one into an event: `events.md` §2a. Plan: `planning/integrations-catalog-trigger.md`.

### 3.3 `tool_task`

```yaml
merge:
  type: tool_task
  tool: github.merge_pr
  params:
    url: "${params.pr_url}"
  storeAs: merge_result
  on:
    success: done
  catch:
    permission_error: escalate
    technical_error: retry_or_abort
```

Direct call via `ToolDispatcher`. The tool invocation context carries `tenantId`/`projectId`/`userId=startedBy`, but `sessionId`/`processId` are null — tools that need these must validate defensively.

Outcome: `success`, `permission_error` (PermissionDeniedException) and the error kinds from §4.2 — a failure is classified by HTTP status (`rate_limited`, `auth_error`, `not_found`, `unavailable`, otherwise `technical_error`/`business_error`).

**Which tools exist, and what comes back?** `GET /brain/{tenant}/project/{project}/workflow-tools` (Project READ) lists
the tools that a `tool_task` can call, **grouped by service** (`ToolServiceDto`: `service`, `tools`), each
as a `ToolSpec` with `paramsSchema` (what goes in) and `outputSchema` (what comes back). That is the basis for an
editor that offers "choose tool, fill in parameters, reach into the result", and for Slart. It is read from
the same dispatcher through which the `tool_task` calls — what is listed also runs; there is no second list to
maintain. Tools that a `tool_task` rejects (bound to an engine role) are missing. Whether the caller **may** use a tool
is decided only by the call.

- **`outputSchema` describes the result as the workflow sees it** — the map that `storeAs:` keeps and into which
  `${state.x.…}` reaches. For a **REST pack** that is the envelope `{ status, ok, headers, body, json }`; `json` carries
  the schema of the 2xx response of the operation from the OpenAPI spec (200 and 201 first, JSON bodies only) and is missing if the
  spec names none. The envelope itself is always known. For an **MCP tool** it is `{ structuredContent, isError }`;
  `structuredContent` has the `outputSchema` that the server states in `tools/list` (optional in the protocol — without it
  the schema stays empty).
- **`service`** is the pack (REST, MCP) to which the tool belongs; tools without a service stand under the name of their
  source.
- **Service catalog.** Every group carries, if there is an entry, `catalog` (`ServiceCatalogDto`): title and description in the
  requested language (`?lang=`, fallback English), icon (`icon:` — the name of an icon from the UI vocabulary or the path of a logo under `_vance/webui/`, e.g. `icons/jira.svg`, see webui-assets), the **sign-in** (`loginProvider`, whether the caller has it: `connected`,
  and the manual for it) and **highlights** — the operations to reach for first, with the full tool name, a line
  of description and an example of the parameters from which a form can start. A highlight that the pack does not offer
  drops out. The catalog is **no second list of tools**: tools, parameters and results come from the packs; an entry
  describes only the service and points to operations. A service without an entry appears anyway, just without a description.
  Entries are documents `_vance/service-catalog/<name>.yaml` in the usual cascade (shipped → tenant → project; inner wins
  by name), so a tenant describes its own integrations the same way. Shipped are `jira` (sign-in
  `atlassian`) and `slack` (sign-in `slack`; the REST tools take the token as a parameter, the example shows
  `{{secret:user:oauth.slack.access_token}}`). `match:` names the pack names — `jira` hits `jira` and `jira_rest`. An entry can name a **type** instead of the names (`type: imap_mailbox`): it then describes every pack made from this server tool type,
  **just as the operator named it** (`sales`, `support`) — recognized by the label `<type>:<pack>` that the tools of such a pack
  carry. For that, the mail packs (`imap_mailbox`, `smtp_sender`) report their pack name as `service`; in the palette they therefore each form a group
  of their own instead of standing in the big group `server`. Shipped are `imap` (highlights `list_messages`, `preview_message`, `get_message`,
  `set_seen`, `move_message`; trigger `new-mail`) and `smtp` (`send_message`).
- **Unknown is allowed.** A tool that does not describe its result lists without `outputSchema`; the editor falls back to
  a free field. Built-in tools declare it themselves step by step — a new tool needs no
  catalog entry.

### 3.4 `gate_task`

Pause on a user inbox item. Three variants:

```yaml
review:
  type: gate_task
  inbox:
    kind: APPROVAL                # APPROVAL | DECISION | FEEDBACK
    title: "Approve?"
    body: "${state.summary}"
    assignedTo: "@maintainers"    # or a user name or tag
    criticality: NORMAL           # LOW | NORMAL | CRITICAL
    tags: [pr-review]
    options: [approve, reject]    # only for DECISION
  timeoutSeconds: 604800          # optional: parallel timeout timer
  storeAs: review_decision
  on:
    approved: merge
    rejected: plan
  catch:
    timeout: escalate
```

**`assignedTo` fallback:** spec value → `startedBy` → `"@system"`.

**Outcome mapping by answer outcome × MaximegalonType:**

| Type \ Answer | DECIDED | INSUFFICIENT_INFO | UNDECIDABLE |
|---|---|---|---|
| APPROVAL | `approved`/`rejected` (from `value.approved` bool) | `insufficient_info` | `undecidable` |
| DECISION | `<chosen option>` (from `value.chosen` string) | `insufficient_info` | `undecidable` |
| FEEDBACK | `success` (text in `value.text`) | `insufficient_info` | `undecidable` |

The inbox item carries `payload.kind = "workflow.gate"` as a discriminator plus `workflowRunId`, `workflowName`, `workflowState` for the UI.

**Timeout mechanics:** if `timeoutSeconds:` is set, the executor additionally lays a timer entry with `firedOutcome = "timeout"` next to the inbox item. Two race paths compete:

- User answers first → inbox listener fires the outcome → the timer fire is later discarded by `appendIfAbsent` idempotence.
- Timer fires first → `outcome=timeout`, run advances via `catch.timeout:`. A subsequent user answer still lands in the inbox, but the run no longer reacts.

### 3.5 `timer_task`

```yaml
wait_for_feedback:
  type: timer_task
  duration: "7d"
  on:
    fired: send_reminder
```

`duration:` parser format: ISO-8601 (`P7D`, `PT5M30S`) or shortcuts (`7d`, `4h`, `30m`, `45s`, `250ms`).

Outcome: always `fired`. Timers do not fail — the scanner path is deterministic.

### 3.6 `condition_task`

```yaml
route_by_risk:
  type: condition_task
  transitions:
    - if: "#state['plan_output']['risk'] == 'low'"
      to: merge
    - if: "#state['plan_output']['risk'] == 'high'"
      to: review
    - else: triage
```

Pure SpEL evaluation. First matching rule wins; `else:` must be the last rule (loader validation).

SpEL variables:

- `#state['<key>']` — workflow variables from earlier `storeAs:` writes.
- `#params['<key>']` — caller params (set at `start()`).
- `#tasks['<state>']['output']` — reserved for future use.

Sandbox: `T(...)`, `new ...` and method calls are blocked. Operators `==`, `!=`, `<`, `<=`, `>`, `>=`, `&&`, `||`, `!`, `in {...}`, `matches '<regex>'`, ternary `? :`, Elvis `?:` are allowed.

### 3.7 `workflow_task`

```yaml
build_subprojects:
  type: workflow_task
  workflow: build-and-test
  params:
    repo_url: "${state.repo_url}"
  storeAs: build_result
  timeoutSeconds: 3600
  on:
    success: deploy
  catch:
    failure: escalate
```

Spawns a sub-run and waits for its terminal. Variable passing:

- **Incoming** (parent → sub): only via `params:`. No implicit inheritance mechanism.
- **Outgoing** (sub → parent): the terminal state of the sub-run writes `ResultRecord(result)`. The parent captures it via `storeAs:`.

Parent identity (`workflowRunId`, `state-name`) is persisted in `StartRecord.parentMagratheaProcessId` + `parentState` of the sub-run — audit chain through arbitrarily deep nesting.

Outcome: `success` (sub `DONE`), `failure` (sub `FAILED`/`TERMINATED`).

#### 3.7a For-each: `items:`

> For a loop **in the same workflow** — the body is states of this document, not a second one — there is `for_each_task` (§3.9). `workflow_task` with `items:` remains for "run another, reusable workflow per element".

With `items:` the state starts **one sub-run per element** — fan-out belongs in the workflow (§3.1), and a
sub-run per element delivers a journal, an entry in the run view (as a sub-run of this state) and debuggability
without new mechanics.

```yaml
handle_each:
  type: workflow_task
  workflow: handle-one              # the sub-workflow for one element
  items: "${params.tickets}"        # a list (typed, see below)
  as: ticket                        # parameter name of the element, default: item
  params: { channel: "#ops" }       # applies to every element
  onItemError: continue             # fail (default) | continue
  maxItems: 50                      # default 100, hard limit 1000
  storeAs: handled
  on:
    success: report
```

- **Order:** the elements run **one after another**; the next starts when the sub-run of the previous
  ends. (Parallelism is explicitly not part of v1 — it depends on the project lane.)
- **Input per element:** `params:` plus the name from `as:` (the element, with its structure), `index`
  (from 0) and `count` (number of elements). The names `index` and `count` are fixed; an entry of the same name
  in `params:` is overwritten.
- **Result:** `storeAs:` receives a **list** of the sub-run results in the order of the elements.
- **Errors:** with `onItemError: fail` the first failed sub-run ends the state with `failure`
  (the later elements do not run). With `continue` all elements run; in the place of a
  failed one stands `{ "failed": true, "message": "…" }`, and the state ends `success`.
- **Empty list:** the state ends immediately `success` with the result list `[]`.
- **Error in the input:** if `items:` is not a list or longer than `maxItems`, the state ends with `failure`,
  without a sub-run starting.
- **Stop:** a stop of the parent run ends the currently running sub-run; further elements do not start.
  A **pause** does **not** halt the series already running — it is not a task of the parent, its sub-runs
  keep starting (known limit of v1).
- **Typed placeholders:** in `params:` and `items:` of a `tool_task` or `workflow_task`, a value that consists
  exactly of a placeholder (`"${state.list}"`) keeps its **type** — list, object, number, boolean — instead of becoming
  text. Everywhere else (prompts, titles, bodies) a placeholder stays text. Access to
  list elements works with `${state.items[0]}` (fixed indices; a dynamic index is not evaluated).

### 3.8 `terminal`

```yaml
done:
  type: terminal
  outcome: success                # success | failure (default success)
  result:
    summary: "..."
```

End node. Writes:
- `StatusRecord(DONE)` if `outcome: success`, `StatusRecord(FAILED)` otherwise.
- `ResultRecord(state, result)` if `result:` is set.
- For sub-workflows: triggers `WorkflowCompletedEvent` to the parent.

Several terminal states are allowed and common — typical names: `done`, `merged`, `escalated`, `aborted`.

### 3.9 `for_each_task`

A loop over a list, **in the same workflow**: the body of the loop is ordinary states of this document, in the diagram a path that leads back to the loop.

```yaml
handle_all:
  type: for_each_task
  items: "${state.polled.items}"    # a list; a pure placeholder keeps its type
  as: message                       # name of the element, default item
  maxItems: 100                     # default 100, hard limit 1000
  collect: "${state.reply}"         # optional: what a pass gives to the result list
  storeAs: handled                  # the list of collected values (only with collect)
  on:
    each: handle                    # the first state of the body — for every element
    done: report                    # after the last element, also for an empty list

handle:
  type: agent_task
  recipe: ford
  params: { prompt: "Answer: ${state.message.text}" }
  storeAs: reply
  on:
    success: next                   # the end of the body
  catch:
    agent_error: next               # an element that does not work is skipped

next:
  type: end                         # back to the loop: the next element
```

**`each` and `done` are ordinary outcomes** in `on:`. Resolver, `catch:` and `retry:` work as everywhere; the loader requires both exits and rejects `on: each` pointing at the loop itself (the body would be empty). The state executes nothing — like `condition_task` it only decides where to go on, is synchronous and does not block the lane; `timeoutSeconds:` has no effect on it.

**The body** is declared nowhere, it results from the arrows: all states that are reachable from `each` without passing through the loop state (`on:`, `catch:` and `transitions:` count).

**The end of the body: `end`.** A state `type: end` ends a pass, just as `terminal` ends the run: it executes nothing, has **no** `on:` and no `catch:` (the loader rejects both) and sends the run back to the loop, which then takes the next element. A body may have several `end` nodes — one at the normal end, one to which a `catch:` points ("skip element"). Which loop is meant stands nowhere: it is the **innermost** one in whose body the `end` lies (the body of an inner loop belongs to the body of the outer one; an `end` behind the `done` of the inner one belongs to the outer one). If an `end` lies in no loop body or in the bodies of two loops that do not lie within each other, the loader rejects the workflow. An `end` outside a loop does not end the run — that is what `terminal` is for. An **edge directly back to the loop state** (`on: success: <loop>`) has the same effect; the `end` is the readable form without a back arrow in the diagram.

**Element access.** Before every pass the state writes three ordinary variables: the element under the name from `as:` (`${state.message}`, for an object with path `${state.message.text}`), `${state.index}` (from 0) and `${state.count}` (length of the list). `index` and `count` are forbidden as element names. The variables stay after the loop; there is no scope of their own. Nested loops overwrite `index` and `count` of the outer pass as long as the inner one runs; when the inner one ends (also empty), the engine resets both to the place of the outer one. Whoever needs `index`/`count` of the outer one *during* the inner run copies beforehand with `storeAs:`.

**Next element or new loop.** The state distinguishes by the state **before**: if the run comes from a state of the body (an `end` or an edge back), it is the next element; if it comes from anywhere else, the **loop begins anew** — with a freshly evaluated list and index 0. A loop that was left via an edge out of the body (a `break`) therefore continues nothing half-finished if the run later arrives again from outside. A completed loop (`done` was there) also begins anew on re-entry.

**`collect:`** is evaluated on every return to the loop — thus with the variables that the pass has just written (`${state.reply}`) — and appended to the result list. At the end `storeAs:` gets the list in element order. A pure placeholder keeps its type (object, list, number). Without `collect:` no list arises and `storeAs:` stays without effect.

**Errors.** There is no `onItemError:`; an error in the body is caught there with `catch:`, as everywhere. A `catch:` edge to an `end` of the body (or back to the loop state) means "next element" (the pass then counts with the `collect:` value that stands at the moment), an edge to another state means "leave the loop". What is not routed ends the run with `failure` — like every state. If `items:` is not a list or longer than `maxItems:`, the **loop state** ends with outcome `failure` (without a body running); the error message names type or length and limit.

**Empty list:** immediately `done`, with `[]` as result if `collect:` is set.

**Order:** the elements run **one after another**; parallelism is, as with `workflow_task`, not part of v1.

**Bounds.** Every pass starts the states of the body, an `end` and the loop state again; `bounds.maxTaskSpawns` (§9) counts every `TaskStartedRecord` — a loop over 50 elements with three states in the body comes to about 250. Whoever sets `bounds:` has to factor that in; `maxItems:` is the additional upper limit of the elements themselves.

**Where the state lies.** The loop remembers its place in ordinary variables, in the journal, nothing hangs on a pod: `_loop_<state>_items` (the list, once at the start), `_loop_<state>_index`, `_loop_<state>_done` and per element `_loop_<state>_result_<i>`. After the index and the one result, nothing is rewritten per element — the journal grows linearly with the list. The variables appear in the run view; the run view counts the entries per state (`×N`) and thereby shows the passes. Breakpoints on a state of the body stop at every entry, i.e. per element; the loop state itself, like `condition_task`, cannot be simulated.

**Versus `workflow_task` with `items:` (§3.7a).** The loop in the same workflow is the normal case: one path, one diagram, one journal. The sub-run per element pays off if the body is a **separate, reusable** workflow, if every element is to have a journal of its own and an entry of its own in the run view, or if an element is to be restartable on its own.

---

## 4. State Transitions

### 4.1 Resolver order

1. **`nextStateOverride`** — only `condition_task` sets this.
2. **`on:`** — exact string match against the outcome.
3. **`catch:`** — outcome interpreted as an `ErrorKind` enum.
4. No match → run failed with `StatusRecord(FAILED, reason="no transition for outcome '<x>'")`.

### 4.2 ErrorKind vocabulary

Eleven categories that `catch:` and `retry.on:` understand. They say what to **do** — wait, sign in again,
take the "does not exist" branch — not which status number came back.

| Kind | When |
|---|---|
| `technical_error` | Tool/API/shell infra broken (IOException, 5xx, …). |
| `business_error` | Expected domain failure (exit !=0, validation fail). |
| `agent_error` | LLM produced invalid output (Jeltz `schema_violation`). |
| `timeout` | Task timeout or gate timeout. |
| `permission_error` | Tool not allowed for this workflow/caller. |
| `human_rejected` | Alias for gate `rejected` if catching uniformly. |
| `cancelled` | Workflow stopped via `cancel`/bounds exhaustion, or a step aborted via `ABORT` (§8.11). |
| `rate_limited` | The service asks for slowness (HTTP 429). Retry is worthwhile; the backoff follows `Retry-After`. |
| `auth_error` | The service rejects the sign-in (HTTP 401): token expired or never given. A retry with the same data does not help — route to a gate that lets a human sign in again. |
| `not_found` | What was sought does not exist (HTTP 404) — a normal outcome of searching, not an error. |
| `unavailable` | The service is unreachable or not delivering right now (connection error, HTTP 408, 502, 503, 504). Retry is worthwhile; other 5xx stay `technical_error`. |

**Classification of a `tool_task`.** A tool call is sorted by **HTTP status** where there is one: 401 →
`auth_error`, 403 → `permission_error`, 404 → `not_found`, 429 → `rate_limited`, 408/502/503/504 → `unavailable`,
other 5xx → `technical_error`, other 4xx → `business_error`; a network error of the REST pack is `unavailable`.
Two ways lead there: a call that **threw** (an MCP server with status; the status is also found if
the error is wrapped), and a REST call that **returned** a result `{ ok: false, status, … }` — that was
formerly a `success` for the workflow, now it is the matching error, and the result stays as output
(`storeAs:` keeps the body that the service sent). **Behavior change:** a workflow that previously evaluated `ok: false`
itself via `condition_task` now gets an error outcome and needs a `catch:` for it.

### 4.3 Retry preempts resolution

```yaml
flaky:
  type: shell_task
  run: "npm test"
  retry:
    maxAttempts: 3
    on: [technical_error, timeout]
    backoffSeconds: 60
  on:
    success: review
  catch:
    technical_error: escalate
```

Order in `handleCompletion`:

1. `TaskResultRecord` writes (idempotent).
2. `VarRecord` for `storeAs:`.
3. Terminal special case (StatusRecord+ResultRecord if `type: terminal`).
4. **Retry check**: if the outcome matches `retry.on:` and `retryCount+1 < maxAttempts` → re-enqueue in the same state with `retryCount+1` and `backoffSeconds`. Catch is skipped.
5. **Bounds check** (§9).
6. Transition resolver (on → catch → fail).

`maxAttempts` counts **including** the first attempt. `maxAttempts: 3` = original + 2 retries.

**`Retry-After`.** If the service named when to come back (header `Retry-After`, seconds or HTTP date), the task
remembers it (`retryNotBefore`), and the retry does **not** start earlier than that — it waits for the later of
`backoffSeconds` and the wish of the service. A wish of **more than an hour** is capped to an hour; whoever wants to wait
longer writes a `timer_task` before it. `rate_limited` and `unavailable` are the kinds this is meant
for: `retry: { maxAttempts: 5, on: [rate_limited, unavailable], backoffSeconds: 10 }`.

---

## 5. Lifecycle of a Workflow Run

```
start(name, params, startedBy)
  ↓
  StartRecord (with frozen YAML, parent identity if sub-run)
  StateEnteredRecord(<start-state>)
  magrathea_tasks.insert(PENDING)
  ↓
Claim scanner (every 2s, per pod):
  CLAIMED → ProjectLane.submit(execute)
  ↓
TaskExecutor:
  TaskStartedRecord
  TypeExecutor.execute()
  ↓
  ├── Sync: TaskCompletedEvent directly
  └── Async: WAITING_*, listener fires later
  ↓
handleCompletion (on the project lane):
  TaskResultRecord (idempotent appendIfAbsent)
  VarRecord for storeAs
  Terminal special case OR:
    Retry check → re-enqueue same state
    Bounds check → fail run
    Transition resolve → enqueue next state
  ↓
  ... until terminal state
  ↓
StatusRecord(DONE/FAILED) — run ended.
```

Every run has its own `workflowRunId` (full 32-hex UUID, dash-stripped). Per run at most one task runs at a time — tasks are serialized via the project lane (§11).

---

## 6. Cascade — How Workflows Are Resolved

```
project/_vance/workflows/<name>.yaml   (project-local override)
  ↓ falls back to
_tenant-tenant/_vance/workflows/<name>.yaml   (tenant-wide)
  ↓ falls back to
UnknownWorkflowException
```

**There is no resource tier** (classpath/bundled) for workflows. Workflows are always project- or tenant-specific. Bundled examples are distributed via **kits** (see [kits](kits.md)) — a kit copies its `documents/_vance/workflows/*.yaml` into the document layer of the target project.

The resolver reads directly from Mongo on every `start()`. There is **no** refresh endpoint — unlike schedulers, where the cron registry has to be maintained separately.

---

## 7. Frozen Snapshot

On `start()` the service copies the whole YAML body into `StartRecord.definitionYaml`. Every subsequent task execution re-parses from this snapshot.

**Consequences:**

- Edits to the source document do **not** affect running runs.
- Long workflows (days/weeks with gates) are robust against mid-flight schema drift.
- Bug-fix rollouts: first a new run, old runs must be cancelled explicitly.
- Audit: `StartRecord.definitionYaml` is the authoritative answer to "what did this run execute", even if the source doc was deleted or rewritten.

---

## 8. Trigger Paths

### 8.1 Agent tool `workflow_start`

```yaml
# Tool schema
name: workflow_start
params:
  name:   { type: string, optional }   # via the cascade
  path:   { type: string, optional }   # exactly this document (§8.7)
  params: { type: object, optional }
  debug:  { type: boolean, optional }          # step mode, §8.10
  breakpoints: { type: array, optional }       # breakpoints (state names), §8.10
```

Exactly one of `name` / `path` — both together is an error, so is neither. The schema does not say this (`required: []`), because an `anyOf` is read badly by models; `invoke()` enforces it with a clear message. A `name` that looks like a path (slash or `.yaml`/`.yml` ending) is read as a path instead of being rejected — the value already says how it wants to be resolved, and the alternative that an agent otherwise reaches for is copying the file.

Not in the recipe pool by default. Engines that are to be allowed to start workflows (typically Marvin/Vogon, not Arthur chat) include it in `allowedToolsAdd`.

Return value: `{ workflowRunId, workflowName }`, for a path start additionally `workflowPath`. `workflowName` is then the file stem. With `debug`/`breakpoints` comes `debug: true` and a hint: the run then stands before its first halting state (§8.10) and is released with the tools from §8.12. A breakpoint on a name that is not a state of the workflow is a tool error (like `400` in the REST start).

The run is **always headless** (`MagratheaRunBinding.headless()`) — even if the caller sits in a session. Whoever waits for the result spawns the `vogon` recipe instead (§13a).

### 8.2 REST

```
POST /brain/{tenant}/project/{project}/workflows/{name}/start
  Body: { params: {...} }
  Reply: { workflowRunId, workflowName }

GET  /brain/{tenant}/project/{project}/workflows/runs/{runId}
  Reply: MagratheaProcessDto (status, currentState, vars, params, result, timestamps)

GET  /brain/{tenant}/project/{project}/workflows/runs?workflow=<name>
  Reply: List<MagratheaProcessDto>, newest first, max 100
```

`GET /runs/{runId}` does a tenant/project cross-check and returns 404 (not 403) if the run belongs to another scope — existence is not leaked.

### 8.3 WebSocket

`MessageType.WORKFLOW_START` — symmetrical to REST, runs over the bound session of the client (Foot, web UI).

```
client → brain: { type: "workflow-start", data: { name, params? } }
brain → client: { type: "workflow-start", data: { workflowRunId, workflowName } }
```

### 8.4 Scheduler trigger

A scheduler doc (`_vance/scheduler/<name>.yaml`) can carry a `workflow:` field instead of `recipe:` — see [scheduler](scheduler.md) §4.2. On the cron tick (or one-shot `at:`) the `UrsaSchedulerService` calls `MagratheaWorkflowService.start(tenantId, projectId, workflowName, params, runAs)`. The scheduler event log gets the `workflowRunId` as a payload field, so that the web UI can reconstruct the connection between scheduler tick and workflow run.

```yaml
# _vance/scheduler/daily-audit.yaml
description: "Start the daily audit workflow at 06:00"
cron: "0 0 6 * * *"
workflow: daily-audit                  # instead of recipe:
params:
  scope: "production"
runAs: "ops"
```

`recipe:` and `workflow:` are mutually exclusive — whoever sets both gets a parse error from the UrsaSchedulerLoader.

### 8.5 Ursahook trigger

Ursahooks (see [ursahooks](ursahooks.md)) can start workflows from their host API — both JS Ursahooks and LLM Ursahooks (via the `workflow.start` action in the structured action schema).

**JS Ursahook:**

```javascript
// hooks.js
const runId = workflows.start("pr-review", { pr_url: event.pr.url });
log.info("started workflow", { runId });
```

**LLM Ursahook (structured action):**

```json
{ "kind": "workflow.start", "name": "pr-review", "params": { "pr_url": "..." } }
```

The UrsaHookDispatcher pins `tenantId`/`projectId` from the Ursahook scope — scripts cannot spawn cross-tenant or cross-project. The run belongs to the execution identity of the hook (`runAs` for a privileged document, otherwise its creator). If a hook has no such identity, the start is refused — a run without identity does not exist (§10a).

If Magrathea is not active (`vance.services.magrathea=false`), `workflows.start()` returns `null` and logs WARN — the script decides how to react to it.

### 8.6 Event trigger (external, REST)

Events are the external, REST-reachable trigger path — `GET|POST /brain/{tenant}/event/{project}/{event}`, JWT-free, optionally bearer-authenticated. An event doc carries only the `workflow:` name + auth config + static params; a POST body is passed through to the workflow under `params.payload`. See [events](events.md).

```yaml
# _vance/events/github-pr.yaml
description: "GitHub PR hook → pr-review"
workflow: pr-review
methods: [POST]
auth:
  tokenSetting: events.github.token
```

Events are explicitly without rate limit, signature validation or replay protection — operator responsibility, or via a dedicated provider receiver in front of the Brain.

### 8.7 Path-based start (Cortex "Start")

```
POST /brain/{tenant}/project/{project}/workflows/start-document
  Body: { path, params?, debug? }
  Reply: { workflowRunId, workflowName }
```

**The identity of the run never comes from the request.** `startedBy` determines under which
`SecurityContext` `tool_task`, `script_task` and `shell_task` act. It is therefore always the
authenticated caller (REST: JWT user, WS: user of the session, tool: `ctx.userId`) and not a
body field — otherwise a project MEMBER could run a plan as TENANT_ADMIN
([permission-system](permission-system.md) §5.2). Without an authenticated user the
REST route answers 401 instead of starting headless (= SYSTEM).

Starts the document **at this path** instead of resolving a name via the cascade. That is the
way the run view takes when the Cortex points there with `runs.html?project=…&start=<path>`
(§13): the user looks at a definition and means *this one*, independent of where it lies.
The body additionally knows `debug` (§8.10).

The location was never a condition of execution — every task re-parses the frozen YAML from the
`StartRecord`, and the cascade prefix appears nowhere outside the loader. Only the
expression for it was missing.

**Same-project by construction:** the project stands in the URL path, the document is resolved in it —
a cross-project start cannot be expressed via this route. Authorization as with the
name-based start (`Project WRITE`).

**What lands in the journal:** `workflowName` is the file stem (so that runs keep grouping in listings),
additionally `StartRecord.sourcePath` holds the full path. As soon as a run can
begin anywhere, the name no longer identifies the source uniquely — two `helloworld.yaml` in
different folders are named the same. For name-based starts `sourcePath` stays empty.

**No kind requirement:** the parser is the gate, not the `$meta` header. If `kind: vance-workflow`
were required, existing definitions without a header could no longer be started from the Cortex, while the
name-based way takes them without complaint. The kind decides who *offers* the button (§2.5), not
who may run.

#### 8.7a Via the tool, the location is a condition after all

For `workflow_start(path=…)` — and **only** there, the REST route above remains unchanged — the
document must either lie under `_vance/workflows/` **or** carry `$meta.privileged: true`.
`WorkflowStartTool.requireAuthoredPlan` checks this before the start; otherwise a `ToolException` that names
both ways out.

The reason is the difference between the two callers. At the REST route a **human** asks
with `Project WRITE`, and there the location was never a condition. At the tool an **agent** asks — and a
plan is not an inert file: `shell_task` runs on the runner, `tool_task` calls the
dispatcher directly, neither passes the recipe's tool filter. An agent that may write
`documents/foo.yaml` (every WRITER may) would thereby have built itself a way around exactly
the tool set that its recipe took from it — a `doc_write`, then a `workflow_start`.

The two allowed locations are therefore those that an agent cannot produce itself: the
`_vance/` prefix is reserved (ADMIN, R4), and setting `$meta.privileged` is likewise ADMIN
(`DocumentService.enforcePrivilegedAdmin`) — the same word that the tree already uses for "this document
may execute in another's name" (Ursa's `runAs` gate). The name-based way always had this
property for free; only the path parameter lost it.

### 8.8 From a JavaScript script — `vance.workflow`

```js
const run = vance.workflow.start({
    path: "workflows/helloworld.yaml",   // OR: name: "release"
    params: { ticket: vance.params.ticket }
});
run.workflowRunId;

const s = vance.workflow.status(run.workflowRunId);   // null if unknown
s.status;         // "RUNNING" | "WAITING" | "DONE" | …
s.currentState;   // current state name
s.vars.version;   // materialized variables

vance.workflow.current;   // null — except in a script_task, see below
```

`start(...)` is a thin wrapper over `vance.tools.call("workflow_start", …)` — just like
`vance.process.spawn` over `process_spawn`. The call thus goes through the same `ToolDispatcher`, and
therefore allow set, server tool cascade, quotas and the trigger-scoped spawn lock apply unchanged.
A script cannot start anything this way that the executing process in the LLM tool loop could not
also start. Bypassing the dispatcher would be more convenient and would hand out exactly the one capability
that is to be withheld from a scheduler script.

`status(...)`, on the other hand, reads the journal projection (`MagratheaStateProjector`) directly — there is
deliberately **no** `workflow_status` tool. The manual `plans` tells agents in plain words *not* to poll a run,
and a tool is exactly the invitation to do so; a script that started itself and
needs the verdict is a different case from a model that wants to look. Whoever wants to *investigate* a run (why did it fail, where is it)
takes `workflow_run_get` from §8.12 —
there it is diagnosis with capped waiting, not status polling in a loop. If Magrathea is missing on
this Brain, `status` throws a named error instead of silently returning `null`. A run from a
foreign tenant/project reads like an unknown one (`null`) — the same form as the REST route,
so that existence does not leak across the scope boundary.

**A snapshot, no waiting.** A script runs straight through and ends; it cannot block on a run.
If a step has to wait for another plan, that is a `workflow_task` (§3.7) in the
surrounding plan.

**Where `start` works is decided by the scope level** of the script run, not by the caller:
`workflow_start` carries `@SpawnTool`, and in `TRIGGER_SCOPED` runs spawn tools are hard-rejected
(`trigger-actions.md` §8).

| Script context | Scope | `workflow_start` |
|---|---|---|
| Cortex/Hactar run (`ExecutingPhase`) | `PROCESS_SCOPED` | yes |
| `script_task` in a workflow | `PROCESS_SCOPED` (`TriggerKind.WORKFLOW`) | yes |
| Damogran `js` task, skill script, `execute_javascript` | `PROCESS_SCOPED` (`TriggerKind.TOOL`) | yes |
| Scheduler, hook, event trigger script | `TRIGGER_SCOPED` | **no** — `ScriptHostException` |
| Completion guard script | `PROCESS_SCOPED`, but supervisor tool set | only with `allowTools: true` |

In addition `vance.services.magrathea=true` must be set (otherwise the tool bean does not exist) and
`workflow_start` must be in the effective allow set — an empty allow set means unrestricted, an
`@allowTools` header can only narrow (`script-engine.md` §3.5.6). That the tool is `deferred()`
does not matter: the direct call activates it. `status` and `current` are **not** affected by the spawn lock — they start nothing.

#### 8.8.1 `vance.workflow.current` — the own run in the `script_task`

In a `script_task` `current` is filled, everywhere else `null`:

```js
const run = vance.workflow.current;
if (run) {
    run.runId;         // workflowRunId
    run.workflowName;  // definition name (file stem for path start)
    run.state;         // name of the running state — i.e. this task
    run.taskId;        // row in magrathea_tasks
    run.startedBy;     // null for headless
    run.params.version;  // caller params of the run
    run.vars.sha;        // variables written so far via storeAs
}
```

Until then a task saw only what the plan author substituted into it via `params:` with `${state.X}`/`${params.X}` —
a forgotten variable resolves to the empty string and showed up as bad data, not as an error. `current` closes
that on the **read** side.

**There is no setter, and that is intentional.** Variables are a projection of the journal, and
`MagratheaTaskContext` formulates the rule on which the subsystem rests: type executors do not touch the
journal — the `MagratheaTaskExecutor` derives every persistent effect from the
returned `TaskOutcome`. An out-of-band write from a script would need a record type of its own
and would soften replay. The write path remains return value + `storeAs:` (§3.2).

### 8.9 Planned (outside v1)

- **Provider-specific webhook receivers** (GitHub `X-Hub-Signature-256`, Stripe signature, …) with built-in signature verification, placed in front of the event endpoint.
- **Async/SSE response** for events that want to wait for workflow completion.

### 8.10 Debug run and breakpoints

A run can be started **debuggable**. Two independent ways, also combined:

- `debug: true` (**step mode**): the run halts before **every** state.
- `breakpoints: ["<state>", …]` (**breakpoints**): the run runs freely and halts only before the **named**
  states. The names must be states of the workflow, otherwise `400`.

Both stand in the body of `…/workflows/{name}/start` and `…/workflows/start-document`. The calls are
real — debug is **not** a dry run. A run without either is an ordinary run and pays nothing for it
(no additional journal access at its transitions).

- **Halting** uses the pause mechanics: on entering a state the service writes
  `StatusRecord(PAUSED, "<reason>: before state '<name>'")` and lays the task as `HELD`; reason is `debug`
  (step mode) or `breakpoint`. The run status is `PAUSED`, `currentState` the state before which it stands.
  The first state also waits if it is a breakpoint or the run takes steps.
- **Step (`STEP`)** releases exactly this state and halts before the **next** — regardless of whether that is a
  breakpoint. **Continue (`RESUME`)** ends step mode: the run goes to the next breakpoint
  or to the end. A later `STEP` switches step mode on again. `STOP` applies as always. Released
  tasks go to the lane immediately and do not wait for the next claimer pass.
- **Changing breakpoints** works as long as the run is not ended: `PUT /brain/{tenant}/runs/{runId}/breakpoints`
  (body: the **whole** set, empty clears). The new set applies to every state the run enters from now on;
  a run that already stands before a state stays there. Only a run started debuggable has breakpoints;
  for an ordinary one the call is without effect.
- **Journal:** `StartRecord.debug` (step mode at the start) and `StartRecord.breakpoints` (start set);
  `DebugRecord(stepping)` switches step mode on and off, `BreakpointsRecord(breakpoints)` replaces the
  set. The current state is always the last entry, otherwise the one from the start (without a `DebugRecord` a run
  started in step mode is in step mode, one started only with breakpoints is not).
- **`STEP` is offered only** if the run is debuggable **and** halted (`PAUSED`).
- **Simulate (`POST /brain/{tenant}/runs/{runId}/simulate`, body `{ outcome, output?, errorMessage? }`)**
  gives a **halted** debug run a result **instead of** executing the state before which it stands. The task
  does not run: no tool call, no script, no agent, no inbox entry, no waiting. The result is journaled as
  that of the task (`TaskStartedRecord`, `TaskResultRecord(simulated: true)`), `storeAs:`, counters and
  transitions run as with any result, and the run afterwards halts as after a **step** before the next state
  (step mode on).
  - **Simulable** are `tool_task`, `shell_task`, `script_task`, `agent_task`, `gate_task`, `timer_task`,
    `workflow_task`. **Not** `condition_task` (pure, has no effect to replace) and `terminal`.
  - **Outcome:** only one for which the plan knows a way — the keys of `on:`, then the error kinds of
    `catch:`. Another yields `400`, because the run would otherwise fail with "no transition". The state
    does not change in the process.
  - **No retry:** a simulated error outcome does not trigger the `retry:` block (the retry would execute).
  - **Offered** via `RunDetailDto.simulation` (`state`, `kind`, `outcomes`), only as long as the run is
    halted and debuggable and stands before a simulable state. No `RunAction`, because verbs know no
    parameters. `Project WRITE`; a run that offers nothing ignores the call.
  - Step list and plan show "simulated"; there is no duration.
- **Sub-runs are debugged along.** A sub-run (`workflow_task`, also every element of a for-each §3.7a)
  takes over the debug setup of the run that starts it — if the parent is not debuggable, the sub-run is not either:
  - **Step mode:** the sub-run steps **as long as the parent is stepping now** (last `DebugRecord`, otherwise
    start flag), and halts before its first state. `STEP` on the parent before the `workflow_task` thereby means
    "step into". The parent stays `RUNNING` as long as a sub-run is halted; the run view shows the
    status per sub-run and a hint with a link to the halted one.
  - **Breakpoints belong to the workflow, not to the run:** `StartRecord.subBreakpoints` and
    `BreakpointsRecord.workflows` hold breakpoints **per workflow name** for the sub-runs of a run. A
    sub-run takes the entry of its workflow as its breakpoints (names that the workflow no longer knows
    drop out) and passes the whole map on to its own sub-runs. Whoever sets breakpoints in a sub-run
    (`PUT …/breakpoints`) thereby sets them for the workflow: they are noted in every still running, debuggable
    ancestor, and the next element of the for-each halts at the same place.
  - **`RESUME` in a sub-run** also ends the step mode of the ancestors (otherwise every further
    sub-run would again start in step mode). If only this element is to run through, it is stepped to its end via `STEP`; the
    next element then halts again before its first state.
  - Pre-setting breakpoints directly on the parent before a sub-run exists does not exist: the first sub-run
    halts in step mode, and they are set there.
- Retries do not halt — they belong to the same state. The flag and the breakpoints can be set by the
  REST start (run view) and the agent tool `workflow_start` (§8.1); the WebSocket start does not know them.
  A debuggable run is likewise steered by agents, with the tools from §8.12.

### 8.11 Abort step, skip step, repeat run

Flow control on the single step and beyond the end of a run. All in the run view, all `Project WRITE`.

- **Abort step (`ABORT`, verb in the `RunAction` vocabulary):** ends the task the run is waiting on as
  error kind **`cancelled`**. The run goes its own `catch: { cancelled: … }` way; if there is none, it fails
  with "no transition for outcome 'cancelled'". A `retry:` does **not** apply to `cancelled` — aborted means
  "not again". `ABORT` is offered only as long as a task has **a handle that a call can release**: a
  gate (item discarded), an agent (process closed), a sub-run (stopped, also a for-each element) or a
  timer (consumed). A `shell_task`/`script_task` in the middle of running has none — there is no aborting for it, because a
  button that only changes the status and lets the process keep running would be worse than none (the run itself
  can be run out via `STOP`). For a for-each, aborting the **state** ends the running element and
  starts no further one; aborting the task **in** an element lets the element fail, and `onItemError`
  decides.
- **Skip step (`skip task`):** is **simulate** (§8.10) without the debug prerequisite. A **paused**
  run (pause or debug halt) whose next task is `HELD` offers `simulation`; the task does not run, the run
  gets the chosen outcome and the output. For a debug run "afterwards as after a step" continues to apply; a
  merely paused run **stays paused** — the next task is held by the status, the reader continues with `RESUME`.
- **Repeat (`POST /brain/{tenant}/runs/{runId}/restart`, body `{ fromState?, debug?, breakpoints? }`,
  answer `{ runId }`):** starts from an **ended** run (`DONE`/`FAILED`/`TERMINATED`) a **new** run. The
  old one is not reopened — its journal stays as it was. A run that is still going yields `409`
  (first `STOP`), a state that the run never entered or that is a terminal, `400`.
  - **`rerun`** (without `fromState`): the same parameters, from the start state.
  - **`retry from`** (`fromState`): the new run begins in this state with the variables that the old run had at its
    **last** entry there — its journal is replayed up to this `StateEnteredRecord`, not the
    final state, which contains values of steps that ran afterwards.
  - **Definition:** always the **frozen snapshot** of the old run; a changed current definition would not
    fit the old variables. `DetailDto.restartableStates` names the possible states (the entered ones without
    terminals, in order of entry), `null` as long as the run is going.
  - **Link:** `StartRecord.restartOf` (old run) and `restartFrom` (state). **No** parent: nobody waits
    for the new run, a stop does not cascade. The run view shows the link "Repeats an earlier run".
  - **Identity:** the new run belongs to whoever repeats (`startedBy`), and runs headless; permission as for
    start (Project WRITE).
  - **Debug:** `debug`/`breakpoints` as at the start — "repeat in the debugger" is the way to look at a trigger run
    (webhook, cron) without a document change.
  - **Side effects:** from the state on the steps run **for real** again (tool calls that write or send,
    too); the run view says so in the hint of the card "Run again", but does **not** compute it per step.
    Gates create new inbox items, timers start anew from entry, agents are restarted.
  - If one repeats a **sub-run**, an independent run without a parent arises; the old parent learns nothing.

### 8.12 Agent tools: investigating and debugging runs

An agent should be able to investigate and debug a workflow like a human in the run view (§8.10, §8.11).
For that there is a tool family **`workflow_*`**, together with `workflow_start` (§8.1). It is a second
surface over **the same** layer as the run view — `RunSourceRegistry`/`RunSource` (`runs-view.md`) —, no
path of its own: what a halted run offers, which outcome a simulation accepts, from where a restart
is possible is decided by the run source, not the tool. A tool therefore cannot deviate from the run view.

**Why `workflow_*` and not `run_*`.** Breakpoints, simulating, restart from state and step exist only
for workflow runs; `ThinkProcessRunSource` and `ComposeRunSource` refuse them. A prefix `run_*` would promise
a generality that does not hold. Pause/resume/stop of a think process stay with the family
`process_*` (`process_status`, `process_stop`, …) — a second door for that would give the model only one more question.

**The tools** (all `deferred`, `Set.of(worker, …)`; introduction via the manual `workflow-debug`, not via the prompt):

| Tool | Purpose | Right |
|---|---|---|
| `workflow_start` | Start a run, also halved (`debug`, `breakpoints`), §8.1 | as before |
| `workflow_list` | Definitions that are startable by name (name, description, version, origin, start state) | Project READ |
| `workflow_get` | one definition: YAML, **state names** (valid breakpoints), start state, parameters | Project READ |
| `workflow_runs` | Runs of the project, newest first; filters `workflow`, `status`, `limit` | Project READ |
| `workflow_run_get` | one run: status, state, steps with outcome/output, variables, params, result, error, sub-runs, cost — and what it offers next | Project READ |
| `workflow_control` | `step`, `resume`, `pause`, `stop`, `abort` (the `RunAction` vocabulary, §8.10/§8.11) | Project WRITE |
| `workflow_breakpoints` | replace the **whole** breakpoint set (`[]` clears), §8.10 | Project WRITE |
| `workflow_simulate` | give a halted run a result instead of execution, §8.10 | Project WRITE |
| `workflow_restart` | start a new run from an ended one: rerun or `fromState`, optionally `debug`/`breakpoints`, §8.11 | Project WRITE |

- **Run ID.** The tools speak the **native** `workflowRunId` — the value that `workflow_start` returns. The
  composite run-view ID (`workflow:<id>`) stays internal; if it is passed, it is read as the native one,
  and in answers (children, parents, restart) native IDs always stand. An unknown or foreign run is a
  tool error with the same message — existence does not leak across the project boundary (like `404` in REST).
- **Permission** is that of the run view: `Project READ` to look, `Project WRITE` to steer, checked via
  `PermissionService` with the caller's subject (without a bound user the system subject, as with `workflow_start`).
  That `visibleTo` of the run source additionally filters stays unchanged.
- **`workflow_run_get`.** Step outputs are cut to 1 500 characters (`outputCut: true`), so that a long run
  stays readable; `step: "<state>"` delivers the output of this state in full (the source itself cuts at 20 000,
  the journal holds the rest). The definition of the run does not stand in the answer — it is the frozen snapshot,
  `workflow_get` shows the *current* one; whoever needs both reads both. The fields `allowedActions`, `simulation`
  (`state`, `kind`, `outcomes`) and `restartableStates` are the answer to "what may I do now?" and replace guessing.
- **`workflow_control` executes only what is offered.** The run view treats a non-offered action as a silent
  no-op, because its button comes from a snapshot. A model has no button; a silent no-op would read as
  success. The tool therefore checks beforehand against `allowedActions` and answers `applied: false` with a hint if
  the action is not offered. Repeating then does not help; `allowedActions` says what works.
- **Capped waiting.** `workflow_run_get` and `workflow_control` (`step`/`resume`) take `waitSeconds`
  (at most 20): it waits until the run is no longer `RUNNING` — halted, waiting or ended. For a
  release it also counts that the run has **moved** (different status or state than before the call):
  a just released run still stands as halted in the view for a moment, and that would be the answer to a
  question nobody asked. The tool thus holds a turn for at most 20 seconds; a run that is still going afterwards
  is returned by `workflow_control` with a hint (`workflow_run_get` shows the state as it is). This is **no** license to poll (§8.8, manual `plans`): `waitSeconds`
  is for the one case in which waiting is the point — a run that you have just released and that will stand again shortly.
- **`workflow_simulate`** requires that the run **offers** a simulation (`simulation` in the view), and says
  otherwise how a run gets there (restart debuggable, halt before a simulable state). An outcome that the
  state does not know is rejected with the list of valid ones.
- **`workflow_breakpoints`** applies only to a run started debuggable; for an ordinary one the tool says that
  it has no breakpoints and how to get a debuggable run (`workflow_restart` with `debug`/`breakpoints`),
  instead of silently doing nothing like the run view.
- **`workflow_restart` is a spawn tool** (`@SpawnTool`, like `workflow_start`): it starts execution and is blocked in
  `TRIGGER_SCOPED` runs (`trigger-actions.md` §8). The new run is headless and belongs to the caller
  (§8.11). **The steps run for real again**; the tool description and the manual say so, and the recommended
  way to reproduce is `debug`/`breakpoints` plus `workflow_simulate` for the risky step. A run that is still
  going is an error that points to `workflow_control(action=stop)`.
- **Manual instead of prompt.** The family is introduced via the manual `workflow-debug` (trigger on failure,
  hanging, breakpoint, step mode; short version of the flow *investigate → restart in the debugger → steer → simulate*).
  The tool descriptions refer to it with `manual_read('workflow-debug')`; `plans` refers in the related section.
  Nothing is assigned individually: the family is reached **via labels** (`server-tools.md` §15).
  Every tool carries the release `worker` and the family label `workflow` (plus the effect labels `read-only` or
  `write`/`side-effect`). The worker engines (Ford, Frankie, Trillian head) thereby get them per turn via the
  worker pool as `deferred`; an engine without a pool (Arthur, Eddie) or a recipe that wants to pull them into the manifest
  writes `allowedToolsAdd: ["@workflow"]` — so do the bundled recipes `arthur` and `eddie` (mode `NORMAL`); their `allowedToolsDefer` on `@write`/`@side-effect` leaves the steering tools deferred. A selection arises by combining the existing labels, not
  by name lists — read only: `@workflow` plus `allowedToolsRemove: ["@write"]`; without the tools that trigger execution:
  `allowedToolsRemove: ["@side-effect"]` (`workflow_control`, `workflow_restart`, `workflow_start`). A family tool added
  later thereby lands correctly without a recipe change. All tools of the family are `deferred` and by default occupy no space in the tool surface budget (`server-tools.md` §14).
- **For external agents** (Claude Code, Cursor) the same family stands ready on the project-scoped MCP door
  `POST /mcp/{project}` if an entry in `_vance/config/mcp-access.yaml` grants the capability
  `workflow` ([mcp-project-access](mcp-project-access.md) §4.2). The tools enforce
  `Project READ`/`WRITE` themselves, because this door calls without a dispatcher barrier; `workflow_start` takes there
  only `name`, no `path`.
- **Deliberately not.** No tool for changing variables of a run (§8.8.1: variables are a projection of the journal;
  the write path is return value + `storeAs:`, in the debugger thus `workflow_simulate` with `output`). No
  `workflow_status` (§8.8). No deleting of runs (`RunAction`: the journal is the evidence).

---

## 9. Bounds

```yaml
bounds:
  maxTotalCostUsd:     5.0           # reserved, see below
  maxWallclockSeconds: 604800        # 7 days hard limit
  maxTaskSpawns:       100           # absolute cap incl. retries
```

The bounds check runs **after every task completion** and **before** the next enqueue. If a bound is exceeded, the service writes `StatusRecord(FAILED, reason="bounds exhausted: …")` and ends the run. Bounds do **not** route via `catch:` — they are a hard stop.

> **Bounds are no protection against hangs.** They are evaluated only when something completes — a run in which nothing completes never reaches its `maxWallclockSeconds`. Against standstill the deadlines and the watchdog from §12a apply, which come from the scanner instead of the completion path.

| Bound | What it checks |
|---|---|
| `maxWallclockSeconds` | `now - firstJournalEntry.createdAt > maxWallclockSeconds`. |
| `maxTaskSpawns` | Number of `TaskStartedRecord` entries in the journal. Retries count. |
| `maxTotalCostUsd` | Sum of the model costs of the **agents** of the run and its sub-runs in USD (§9a). Exceeded → `FAILED` with `bounds exhausted: maxTotalCostUsd=…`. |

---

## 9a. Cost of a Run

An `agent_task` writes a `ProcessSpawnedRecord(taskId, processId)` into the journal on spawn — the task row forgets its
process as soon as the step ends, the journal does not. The cost of a run is the sum of the model calls of these processes in the
usage ledger (`LlmUsageService.costOfProcesses`, detail rows by `processId`, failed attempts not counted) **plus** those of the runs
below it: a sub-run (an element of a for-each, a `workflow_task`) is a run with its own journal and is found via the
parent pointer on its `StartRecord`. Several currencies remain several amounts, nothing is converted.

- **Display:** `RunDetailDto.cost` (`currency`, `amount`, `unpricedCalls`) and in the run view next to the start time ("Agent cost").
  `null` as long as the run has not started an agent.
- **Limit:** `bounds.maxTotalCostUsd` is checked after **every** completed step against the USD sum, before the next
  enqueue (§9). The cost of an agent stands in the ledger as soon as its calls are done, so the check sees everything up to the
  end of the step that has just ended. **A single step can exceed the limit** before it applies — it halts
  the run, it does not interrupt an agent in the middle of a turn.
- **What is not in it:** model calls without a process (a `LightLlm` single call from a tool has none), calls that are older than the
  detail rows of the ledger (`vance.usage.detail-retention-days`, default 60 days — an older run shows what is still there), and models without
  a price (they stand as `unpricedCalls`, not in the amount). It is the cost of the **agents**, and that is where the money flows.
- This is **no** budget in the sense of `llm-resource-management.md` §5a: the tenant/project budget remains the gate in the
  decorator chain and stops calls; `maxTotalCostUsd` stops a *run*.

---

## 10. Tool Permission Cascade

```
allowed = tenant.allowedTools  ∩  project.allowedTools  ∩  workflow.allowedTools
denied  = tenant.denied  ∪  project.denied  (overrides every allow)
```

Three layers, AND-combined. Workflow definitions can only **narrow** the project pool, never widen it. Whoever declares no `allowedTools:` gets the default pool without side effects (`web_search`, `doc_read`, `doc_list`, `inbox_read`).

Tool calls in `tool_task` and indirectly from `agent_task` sub-engines are checked against this pool.

---

## 10a. Identity and Narrowing of a Run

**A run always has an identity.** `startedBy` determines the `SecurityContext` under which `tool_task`,
`script_task` and `shell_task` act. `MagratheaWorkflowService` therefore refuses every start without a
non-empty `startedBy`: the `ToolDispatcher` maps a missing user to `SecurityContext.SYSTEM`, a
run without identity would silently run with system trust (e.g. a hook whose creator is deleted). The identity
never comes from the request (§8.7).

**A narrowed credential stays narrowed.** If a project-pinned token (integration or OAuth token,
[integration-tokens](integration-tokens.md) §3.2) starts a run, the start freezes the pin as
`StartRecord.confinedToProject` (`MagratheaRunBinding.confinedTo`). From there:

- **`tool_task`** passes it on into the `ToolInvocationContext`; `forToolSubject(ctx)` and the dispatcher form
  a narrowed context from it. The run can thus never do more than the token that started it.
- **Sub-runs** (`workflow_task`, `for_each`) inherit the pin from the `StartRecord` of their parent, not from the
  binding of the caller — whoever starts the child differently cannot shed it.
- **Restarts** (`rerun` / `retry from`) are never less narrowed than the old run **and** never less than the
  caller of the restart.
- **`agent_task`, `script_task`, `shell_task` are not permitted under a pin.** Agent, script token and runner
  act via sessions and tokens of their own, in which the pin does not arrive. The start refuses the plan, checked across all
  states (like `requireLogins`), instead of letting it run with a silently lost pin. Allowed are `tool`,
  `condition`, `gate`, `timer`, `workflow`, `for_each` and the terminals.

The same rule closes a gap at the MCP project door: `workflow_start` is reachable there without a document `path`,
and a plan under `_vance/workflows/` so far called its tools with the full rights of the user.

---

## 11. Pod-Lane Serialization

Per project at most **one** `ProjectLane` runs at a time — a single-thread executor per `(projectId)`. Every task execution, every completion processing and every transition resolution runs on this lane. Race protection for the variable map and the task queue comes from the lane serialization.

Tasks are claimed cross-pod via Mongo optimistic locking (CAS on `version`). Per pod a `TaskClaimer` runs (every 2s) that claims `PENDING` tasks and throws them into the local ProjectLane. If a pod dies, the next claim attempt of another pod takes over (see §12).

Within-run serialization: per `workflowRunId` at most one task is in the queue at any time, because the next task is enqueued only on completion of the current one.

---

## 12. Reclaim & Heartbeat

Pod crash resilience:

- **WAITING_* tasks** (`agent_task`/`gate_task`/`timer_task`/`workflow_task`) normally need **no** reclaim — their completion listeners fire pod-independently. A 7-day gate on a dead pod is carried on by the inbox listener on another pod. **Exception `WAITING_SUBPROCESS`:** if the in-memory completion event is lost in a pod crash, the task would be stuck permanently — a recovery scanner (`ReclaimScanner.recoverLostSubprocessCompletions`, after a 5-minute grace) reconciles such tasks against the persisted ThinkProcess status.
- **Sync tasks** (`condition_task`/`tool_task`/`shell_task`/`script_task`/`terminal`) with `runStatus = null` can go stale if the pod dies in the middle of execution. The `ReclaimScanner` (every 60s, per pod) finds `CLAIMED` tasks with `claimedAt < now - 5min` and re-queues them as `PENDING` (optimistic CAS).
- **Heartbeat** for long-running sync executors: the dispatcher (`MagratheaTaskExecutor`) automatically pings `touchHeartbeat(taskId)` every 60s while a synchronous type executor runs — no executor calls that itself. The scanner respects `heartbeatAt`, so that a task that runs longer than the reclaim grace is not wrongly executed twice; a crash stops the heartbeat, so a truly dead task still goes stale.
- **Exhausted attempts**: after `maxClaimAttempts` (default 3) the task fails terminally with `outcome=technical_error` — the `catch:` block routes if declared.

---

## 12a. Standstill — the Two Nets

§12 answers **named** failures: the pod died, the completion event was lost. The list of such failures is not finite, though — a defect in the type executor, a stuck lane, a timer that could not be inserted, a `catch:` that routes back into the same hang. Each of them leaves a run that lives and does not move, and each is a different bug. A net that applies only once you can name the cause does not apply at the next cause.

Hence two cause-blind barriers that ask only *how long already*:

### 12a.1 Default deadline per task type (recoverable)

A **missing** `timeoutSeconds:` does not mean "no deadline". The three types that hand control to the outside — `agent_task`, `gate_task`, `workflow_task` — get the configured type default deadline without a declaration:

| Property | Default | Waits for |
|---|---|---|
| `vance.magrathea.default-agent-timeout` | `2h` | a ThinkProcess |
| `vance.magrathea.default-gate-timeout` | `7d` | a human |
| `vance.magrathea.default-sub-workflow-timeout` | `24h` | a sub-run |

The deadlines differ by orders of magnitude, because the waiting party does. A declared `timeoutSeconds:` always wins — **also the 0**, which exists precisely to say "this one may really wait forever".

An expired timer is **recoverable**: it carries `outcome: timeout` into the `on:`/`catch:` routing of the state, so the workflow may react instead of simply dying.

### 12a.2 Watchdog (terminal)

Behind it the `MagratheaWatchdogScanner` (`vance.magrathea.watchdog-interval`, default hourly): a task that sits longer than `vance.magrathea.stall-ceiling` (default `14d`) in a non-terminal status means its run is stuck — no matter why. The run becomes `FAILED` with the same handling as a stop (agents closed, gates discarded, sub-runs stopped) and the reason `watchdog: no progress for …` in the `StatusRecord`.

The ceiling deliberately lies far above the type deadlines: they are to apply first. Arriving at the watchdog means that the net above it has also failed — that is why its verdict is terminal and not recoverable.

Interval and ceiling are two different questions: the interval decides how **late** a verdict may be, not when it is due. Against 14 days an hour of delay is nothing — a run that has stood for two weeks is not more urgent because it has stood for two weeks and five minutes.

All five values stand as defaults in the `application.yml` under `vance.magrathea:`.

**A slow call does not halt the project.** Every step of a project runs on **one** lane (one thread,
one writer of the journal). A `tool_task` often calls a foreign service, though, and a synchronous call of duration *d*
held every other synchronous step of the same project for *d* (measured: a 3-s call made a trivial
run in the same project wait 2.8 s, in another project 70 ms; twenty runs with 500 ms service time each took 11 s in
one project, 2.2 s spread over six projects — `planning/archive/magrathea-praxistauglichkeit.md` §3.5). Therefore
the call of a `tool_task` runs **beside** the lane: `MagratheaTypeExecutor.runsOffLane()` puts it on a separate
(virtual) thread, the lane is free again immediately, and the result comes back — as with an agent — as a
`TaskCompletedEvent` and goes for journal and transition again **through the lane**. Only the waiting is
taken off, not the order of the writes.
- **Upper limit:** `vance.magrathea.max-concurrent-calls` (default `5`) calls per project at the same time. A call above that
  waits for a free slot, it is not rejected; `0` lifts the limit. It protects the service from a burst
  of runs, not the lane.
- **Stop and abort reach the call:** a running call on this pod is interrupted and its later result
  discarded (`MagratheaTaskExecutor.cancelInFlight`); thereby a `tool_task` can now also be aborted via `ABORT` (§8.11).
  A call on another pod cannot be reached from here and runs out.
- **Reclaim as before:** the task stays `CLAIMED` as long as the call runs, and the heartbeat keeps the claim
  alive; if the pod dies, the heartbeat stops, the task goes stale and after the grace period becomes `PENDING` again
  (a side effect may run twice — that already applied to synchronous tasks).
- **`shell_task` and `script_task` likewise run beside the lane** (`runsOffLane()`); a script is ended on stop or abort
  only via thread interruption (best effort, the script engine checks that at its checkpoints) —
  scripts should be cut short. The upper limit counts **per project and per task kind** (tool calls, shell commands and scripts
  separately), so that five long shells do not keep a tool call from starting.
- **`shell_task` runs only on the runner:** if the project (or its tenant, or the central fallback configuration) has a **runner**, the command runs there (`exec.start`, then `exec.stat`, finally `exec.status` for the output). Without a runner the task ends with `unavailable`; a bound but **unreachable** runner is likewise an error (`unavailable`). The deadline (`timeoutSeconds`, default 30 s) goes as a deadline to the runner, which ends the job there.
- **`dirName` may be missing:** then the task gets a RootDir of its own for the duration of the command (on the runner with
  `root.create`) and it is removed afterwards (`root.delete`). Steps that hand each other files name the same
  `dirName`.
- **Stop and abort really end the command:** `cancelRunning` kills the job (on the runner with `exec.kill`) —
  a thread interrupt alone would let the program keep running on the host. Thereby a running `shell_task` can be aborted via `ABORT` for the first time.
- The system does **not serialize** access to RootDirs (neither `ExecJobs` nor the runner): two runs with the same
  `dirName` can work there at the same time, as agents can too. That is the workflow author's business.

`HELD` tasks are exempt: a paused run stands on purpose.

**A state with a declared `timeoutSeconds: 0` is also exempt** — for the same reason. The 0 is the only way an author says "this one may really wait forever" (§12a.1); without this exception the two nets would contradict each other, and the watchdog would win: a deliberately left-open gate would be ended after the ceiling with the reason "no progress", i.e. reported as a defect, although it was the written intent. For that the scan reads the frozen plan per candidate (one journal read plus one YAML parse, hourly, at most 64 rows). A plan that **cannot** be parsed does **not** count as exempt: an unreadable run document is exactly the kind of defect this net is for.

**Master-only.** The watchdog — unlike claimer and reclaim scanner — runs on **one** pod. The other two may run pod-locally, because each of their steps is a Mongo CAS and a race simply produces a winner. The watchdog handling, on the other hand, is a chain of side effects without compare-and-set: closing processes, discarding inbox items, stopping sub-runs, appending the terminal record. Two pods at the same time would handle the same run twice and journal two terminal records. It therefore takes the master lease like the other cluster-wide sweeps (`ClusterCleanupTick` & co.); without `ClusterMasterService` (feature off ⇒ single pod) it runs unconditionally.

Not project home pod: Magrathea knows no project-pod affinity — tasks are claimed cross-pod by CAS, the `ProjectLane` serializes only pod-locally. A home-pod assignment only for the watchdog would be a concept the subsystem has nowhere else.

`FAILED` instead of `TERMINATED` is no cosmetic difference. A stop is a decision that somebody made; a standstill is a defect. A run list that shows both the same hides exactly what one would have to look at.

Every setting zero switches the respective net off.

---

## 13. Web UI

- **Listing**: `GET /workflows/runs` returns a MagratheaProcessDto list, newest first.
- **Detail**: `GET /workflows/runs/{runId}` delivers status, currentState, vars, params, result, timestamps.
- **Workflow YAML editor**: the edit tab of the generic document editor (path `_vance/workflows/`) remains the way to the raw YAML; the graphical editor (§13.1) writes into the same document.
- **Flow view**: a document with `kind: vance-workflow` (§2.5) gets in the Cortex a view tab (`WorkflowFlowView`) that draws the state machine as a diagram — in two modes: **Show** (read only) and **Build** (edit, §13.1). Drawing is the shared, purely reading component `WorkflowGraph` (`src/workflowGraph/`, VueFlow + Dagre auto layout, top-down or left-right); the tab adds the button **Run**, which opens `runs.html?project=…&start=<path>` in a new tab. **Starting happens exclusively in the run view** (parameters, debug, step), not in the Cortex and not in the Insights tab, which only points there. The graph is purely derived: there are no stored node positions, not even in Build mode. The **body of a loop** (§3.9) is surrounded by a dashed frame that carries the name of the loop; nested loops give nested frames. The frame is not drawn, but enforced by the layout: the body is a cluster of the layout graph (Dagre, compound), its states stay together and no foreign state lies in the frame. The name of the loop stands **above** the dashed line, at a distance from the next outer frame, so that it covers no edge label. Nodes carry the **icon of their task type** (one meaning per type in the UI vocabulary, `task-agent`, `task-shell`, `task-script`, `task-tool`, `task-gate`, `task-timer`, `task-condition`, `task-workflow`, `task-for-each`, `task-end`, `task-terminal`; the mapping stands in `workflowGraph/taskIcon.ts`), the task type — for a `tool_task`, instead of the type icon, the **logo of the service** to which the tool belongs (icon of the catalog entry; the service stands in the tool list that the editor fetches at the first `tool_task`; without entry or icon the type icon stays, a logo that cannot be loaded falls back to it) —, start marker, retry marker and the type-specific key information (recipe / tool / command / duration / …); edges are distinguished by origin — `on:` solid, `catch:` dashed-warm, `condition:` branches in accent color. Edges between the same two states (e.g. several `catch:` kinds to one handler) are **drawn as one edge** whose label names all the names (`success, business_error, technical_error`); it carries the ID and style of the first. That applies only to the drawing: the inspector of the source state still lists every edge individually, and a click on the shared edge selects the first. Structural problems that the picture can show (transition to an undeclared state, unknown task type, `start` without target) appear as a banner above the canvas plus ghost nodes — the binding check stays server-side.
- **Run view** (`runs.html`, [runs-view](runs-view.md)): list, detail, control (pause/resume/stop/step) and the **plan of the run** — the same `WorkflowGraph` component, drawn from the **frozen** YAML of the `StartRecord` (not from the document as it looks by now), with the run state per state as an overlay (done, error, running, halted, number of entries).
- **Separation:** editing code lies under `cortex/workflowEdit/` and is never imported by the run view and `WorkflowGraph`; an ESLint rule (`vance/read-only-workflow-views`) enforces the direction for `@/cortex/*` and `@/kindViews/*`, also for subfolders. Only what knows nothing about editing is shared (§13.1, "Structure"): codec, layout, node card, edge style.

Event stream and live updates are v2 (pause/resume/stop exist, see runs-view) — the snapshot endpoint suffices for the v1 "what is running right now?" view and is cheap (one journal read).

### 13.1 The editor (mode "Build")

**Structure.** `WorkflowGraph` (Show) and the editor canvas `WorkflowEditGraph` (Build) draw with the same building blocks in `workflowGraph/`: the codec `parseWorkflowGraph`, the layout (`layout.ts`, Dagre), the node card `WorkflowNodeCard.vue` and the edge style (`flowElements.ts`). The editor does not extend `WorkflowGraph` — handles, selection and connection drag would otherwise lie in the bundle of the run view. A toggle "Show | Build" in the tab switches between the two; Build is locked for a read-only document. On the right an inspector shows the selected state (in Show only reading) or the selected connection.

**Writing.** Every action is a function text → text on a `yaml` document (`workflowMutations.ts`, without Vue): it changes exactly the affected node and reprints the document. Comments, order, `$meta` and unknown fields are preserved; a call without effect returns the text byte-identical. One exception: a comment at the end of the line directly behind a key without a value (`plan:  # …`) slips into the line below. A change leaves the editor as new document text (`update:doc`); **saving, dirty display and ETag are done by the shell** as with every other edit, the editor has no write path of its own. What the mutation layer refuses would be structurally broken (duplicate state name, transition to a nonexistent state, second `else`); whether the result runs is decided by the server (§2.5).

**Arrangement.** Without further specification the diagram arranges **itself** (Dagre, anew every time). In Build mode states can be moved with the mouse; they snap to a 20 grid. On the first move the arrangement is **fixed for all states** — a block `layout:` (§2.1) in the workflow, so that nothing else jumps —, afterwards every move changes only the entry of this state. A new state gets in a fixed arrangement a place right below the selected one (or the state from which it was created), and yields to the neighbor. Renaming and deleting carry the block along. **"Re-arrange"** removes the block: the automatic arrangement is back. As long as a block exists, the toggle vertical/horizontal is locked (it applies only to the automatic arrangement); a state that the block does not name is placed automatically. The frame of a loop (§13) is the rectangle around its body states at the places where they stand — it follows a moved state; whether foreign states protrude into it is checked by nothing. Saving goes like every edit through the shell and thereby changes the document (version, diff).

**States.** "Add state" opens a searchable **palette**: the eleven task types, each with a starter skeleton and its icon, below them every tool that a `tool_task` can call (`GET …/workflow-tools`, §3.3), grouped by service with the catalog entry (title, missing sign-in, highlights with parameter example). The group carries the icon or logo of its entry in the heading; a tool creates a `tool_task` with `tool:` and the example. In the inspector: rename (`start:` and all transitions follow), "Make start", delete (the confirmation names the transitions that disappear with it; if the state was the start, the first remaining one becomes the start).

**Connections.** A line from the lower handle of a state to another asks in a dialog for **kind** (`on`, `catch`, branch of a `condition_task`, `else`) and **name**; released on an empty canvas it first opens the **palette** — task type or tool, the same selection as for "Add state" — and then asks for kind and name; the connection then creates the chosen state anew. If the palette is closed without a choice, nothing arises. The offered words are suggestions per task type (outcomes such as `approved`/`rejected`/`fired`, the eleven error kinds from §4.2), not a compulsion. A selected connection can be re-hung, renamed and deleted. Rules of the mutation layer: a `terminal` has no exits, branches and `else` only on a `condition_task`, an `else` stands last and only once, an outcome only once per state.

**Parameters.** The inspector shows per task type a form (recipe, prompt, command, duration, inbox, items, `timeoutSeconds`, `storeAs`, counters, …; `stateFieldSpecs.ts`). Text is written as soon as typing pauses; an empty field removes the key and a map that thereby becomes empty. For a `tool_task` the form arises from the `paramsSchema` of the tool: required parameters and already set ones first, the rest collapsed; numbers, booleans and enums are typed, nested things are a small YAML field, and a **placeholder** (`${state.x}`) is always allowed and stays text (§3.7a, typed placeholders). If the tool is unknown or without a schema, the parameters stay editable as YAML. Below, a collapsible block **"What the tool returns"** shows the fields of the `outputSchema` (§3.3) as paths with type and description — the envelope (`status`, `ok`, `headers`, `body`, `json`, for MCP `structuredContent`) and below it the schema of the answer, lists with `[0]`. If `storeAs:` is set, every field stands there as the placeholder that reads it in a later state (`${state.msgs.json.messages[0].ts}`), and can be copied; otherwise the block points to `storeAs:`. A large schema is narrowed with a search field (it shows 40 hits, keeps at most 400 fields). If a tool does not describe its result, the block says so. Everything that no field covers (`retry`, `decide`, `score`, `result`) stands as a **YAML fragment** below. Shared blocks (`inbox.tags`, `params.schema` of an agent) are preserved on writing, but visible only in the raw tab.

**Sources.** A line "Starts with" lists the events (`workflow:` names this workflow) and schedulers (`workflow:` likewise) that start it as chips (`GET …/events`, `GET …/scheduler`, §8.4, §8.6). In Build "Add source" opens a dialog: a **service trigger** from the catalog (inputs such as channel or repository, `POST …/workflow-triggers` — event, secret and registration with the service or poll scheduler, §3.2a), a plain **webhook** (`POST …/events`: event with a generated bearer token that is shown **once** in the dialog, [events](events.md) §2b) or a **schedule** (name, description, cron; `PUT …/scheduler/{name}`). The editor can remove every event and every scheduler of the project (one inherited from the tenant stays): catalog events via the catalog (the service is deregistered), other events with their token via `DELETE …/events/{name}`. Limits: only a workflow under `_vance/workflows/` is findable by name, otherwise a hint stands in the line instead of the sources. A **poll trigger** creates a new workflow together with a scheduler (§3.2a); in the dialog a corresponding hint stands, and the source appears as a chip of the **new** workflow, not of the opened one.

**Checking.** Structural problems that the picture can show stand live above the canvas (as in Show). "Check on server" calls `GET /brain/{tenant}/documents/validate` — the same check as a start (§2.5), but on the **saved** version of the document, not on the typed text.

Plan and history: `planning/archive/workflow-editor.md`.

---

### 13.2 Shipped templates

New workflows arise from **document templates** (`_vance/templates/workflow-*.yaml` + `.tmpl.yaml`, see document-templates):
a form that creates a workflow that runs immediately. The templates carry the steps that one otherwise builds by hand — tool calls of the
services, a loop, a gate to the human. Shipped are:

| Template | What it does |
|---|---|
| `workflow` | the empty frame: an agent works, a human reviews |
| `workflow-draft-approve-act` | draft → approval → action (any tool) |
| `workflow-triage-route` | classify an incoming item (urgent, normal, ignore) and distribute — for events and webhooks |
| `workflow-iterate-until-good` | write and check in rounds |
| `workflow-wait-and-follow-up` | result, wait, follow up |
| `workflow-call-with-sign-in` | call a service, sign in again if needed |
| `workflow-mail-triage` | fetch the unread mails of an IMAP mailbox, **rate each** (urgent, normal, ignore), for urgent ones put a message into the inbox (`inbox_post`, does not wait), optionally mark as read (`set_seen`) |
| `workflow-mail-reply` | draft a reply to every unread mail, **have it approved in the inbox**, send via an SMTP pack, mark the mail as read |
| `workflow-mail-send` | write a mail as instructed, optionally have it approved, send via an SMTP pack — for schedules and events |
| `workflow-slack-digest` | read the latest messages of a Slack channel, summarize, put the summary into the inbox |
| `workflow-for-each-item` | the template for "for each … do …": a loop (§3.9) over a list, one agent per element, the results are collected |

The mail and Slack templates name the pack **by the name** the operator gave it (`pack`, `imapPack`, `smtpPack`); the rest — tool names,
parameters, where a loop closes — is fixed. Whoever wants new mails to **arrive** instead of fetching them on a schedule takes the trigger
`new-mail` of the catalog entry `imap` (§3.2a) and lets `handle` take over the body of the template. A value that falls into a YAML block scalar
(`criteria`, `instruction`) is **single-line**; a value in quotation marks (`subject`, `to`) contains none.

## 13a. Process-Bound Operation (Vogon)

The same runner, the same grammar, a different start: if a run is started by a **ThinkProcess** instead of by scheduler, event or tool, it belongs to this session and this process. That is the [Vogon engine](vogon-engine.md).

What hangs on it:

| | headless | process-bound |
|---|---|---|
| Gate | inbox item | inbox item **plus** `ProcessEvent(BLOCKED)` to the owner; answer also as passed-through chat text |
| Result | `ResultRecord` in the journal | additionally `REPLY` to the owner process |
| Progress | silent | one status per state entry (except `condition_task`/`terminal` — control flow, not progress) |
| Session of the `agent_task` workers | `_magrathea_<runId>` (system) | the session of the owner |
| `inheritContext:` | not available | available |

**Capabilities.** A state can declare that it *cannot* run without a certain binding (`MagratheaTypeExecutor.requires`) — today exactly one case: `inheritContext:` needs an owner process. Checked **at start**, over all states, not only the reachable ones: a plan that runs or dies depending on the path is worse than one that is rejected while somebody is looking.

Whoever wants to handle the case declares `catch: { capability_missing: <state> }` — then the start lets it through and the impossibility is an outcome that the author planned for.

Capabilities are frozen into the `StartRecord` at start. A session deleted later must not make a running plan retroactively illegal.

**Sign-in of the user.** The same pattern, a different question: if a `tool_task` calls a tool that sends the **user's OAuth token**, this user must have connected the account. `MagratheaTypeExecutor.unmetLogins` answers that
**at start**, likewise over all states; the start is rejected with one sentence ("user 'alice' has not connected
'slack'"), instead of failing in the middle of the run on a 401. A tool reports its sign-ins via
`Tool.requiredUserLogins()` — a REST pack from the `{{secret:user:oauth.<provider>.access_token}}` references of its
`auth` fields; a **project- or tenant-wide** sign-in needs no user and does not appear there. A run
**without a user** has no account and is rejected where such a tool is called. A tool whose name arises from a
placeholder or that the project does not know is not checked; the call decides that.

Whoever wants to handle the case declares `catch: { auth_error: <state> }` on the state — then the start lets it through, and the
missing sign-in is an outcome that the author planned for (§4.2). The usual pattern is a gate that lets a
human sign in again, and a step back to the call; the template **"Workflow: call a service, sign in again if needed"**
(`workflow-call-with-sign-in`) brings it ready-made — retry with waiting time for `rate_limited`/`unavailable`,
at most two sign-in rounds via `enterCounter`, `not_found` as an ordinary exit.
Limit: MCP servers with OAuth sign-in of the user offer their tools **only as long as the sign-in exists**; without it
the tool is missing, and the start does not see it as "sign-in missing".

**Visibility.** A bound run belongs to the session of a human; the project check of the `RunController` does not cover that. `MagratheaRunSource.visibleTo` therefore lets it through only for the session owner or a project admin, and attaches a session link to the detail view.

## 14. Implementation Notes

Java implementation under `de.mhus.vance.brain.magrathea.*` (service layer) and `de.mhus.vance.shared.magrathea.*` (persistence). The name **Magrathea** (Adams universe: a computer made of sub-computers that solves tasks by composition) is the internal naming; user-facing, all surfaces stay named "workflow".

Mongo collections:

| Collection | Content |
|---|---|
| `magrathea_journal` | Append-only audit records per run. Indexed on `(tenantId, projectId, workflowRunId, createdAt)`, plus a partial unique index on `(tenantId, projectId, workflowRunId, taskId, type=TaskResultRecord)` for idempotent completion append. Reads are consistently tenant/project-scoped (no longer purely via `workflowRunId`). |
| `magrathea_tasks` | Pending/claimed/done tasks. Indexed on `(projectId, status, nextAttemptAt)` for the claim scan, `(claimedBy, claimedAt)` for reclaim. |
| `magrathea_timers` | Pending timers with `linkedTaskId` + `firedOutcome`. Indexed on `(firedAt, fireAt)` for the scanner, unique on `linkedTaskId`. |

Service activation via `vance.services.magrathea: true` in `application.yml`. 

Complete implementation details: `planning/archive/workflow-service.md`.

---

## 15. What v1 Does NOT Do

- **Webhooks from outside.** External HTTP calls would need a gateway module with auth/rate limit/tenant routing — the event subsystem for that does not exist yet.
- **Cross-project workflows.** A workflow lives in the scope of one project. Cross-project works only via `workflow_start` tool calls with explicit cross-project routing.
- **Inline recipe definitions** in the YAML. Tasks reference only recipe names.
- **Parallel branches** (fan-out / fan-in). Today only sequential transitions. Whoever needs parallelism: several `workflow_task` sub-spawns + manual aggregation.
- **Versioned run migration.** If a workflow definition is changed, active runs keep running on their frozen snapshot.
- **Live event stream in the web UI.** Snapshot refresh instead of push.
- **Visual workflow editor.** YAML authoring via the document editor.

---

## 16. Open Points

- **Cross-project global locks.** Variables live per run; an "only one deploy at a time" lock across several workflows needs a separate project-level lock collection.
- **Cross-pod ThinkProcess termination.** Currently the ThinkProcess must live on the same pod as its parent workflow (project lane affinity). If ThinkProcesses are later deployed across pods, the `ThinkProcessCompletionListener` needs a Mongo-mediated sync path.
- **`condition_task` fast path.** v1 writes a `TaskStartedRecord` + `TaskResultRecord` for every 1-µs eval. A hot path could combine both records in a single Mongo write.
- **Auto default for `criticality: LOW` gates.** Vogon §2.3 has the pattern; Magrathea v1 does not implement it.
- **Listing pagination.** `GET /runs` is capped at 100 hits. Real pagination comes when a project regularly has many runs.

---

## 17. Predecessor Concept (historical)

Before the Magrathea workflow subsystem there was a different "workflow" concept: **templates for Marvin task trees** with `fixed:` nodes that the LLM must not restructure. This idea has been absorbed into the Marvin engine itself — see [marvin-engine](marvin-engine.md). The term "workflow" has belonged to the Magrathea state-machine subsystem since.

`instructions/workflows.md` (design discussion of 2026-05-14) is the source of the Magrathea concept documented here.
