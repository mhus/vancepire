# Vancetope — WorkTarget & Generic File/Exec Tool Layer

> A **WorkTarget** describes per `ThinkProcess` which backend the generic
> `file_*` and `exec_*` tools dispatch against:
> the user-local machine via the session-bound Foot CLI (**CLIENT**),
> a RootDir on the project's runner (**RUNNER**) or a named
> `profile=daemon` Foot in the same project (**DAEMON**). The tools
> themselves are thin wrappers — they know neither filesystem paths nor
> the sandbox logic; they call `ContextToolsApi.invoke(...)` on the
> backend tool chosen per target.
>
> Effect for engines: a uniform tool manifest entry per
> operation (`file_read`, `exec_run`, …), no matter where the worker lands.
> Frankie uses this productively; other engines can adopt the layer
> on demand.
>
> See also: [frankie-engine](frankie-engine.md) | [prompts-and-manuals](prompts-and-manuals.md)

---

## 1. Role and classification

Vancetope has three parallel storage/exec surfaces:

| Surface | Where | Tool prefix | Lifetime |
|---|---|---|---|
| User-local files | Foot host | `client_file_*` / `client_exec_*` | persistent (user owns) |
| RootDir on the runner | The project's runner (own process) | `runner_file_*` / `runner_exec_*` | Project lifetime, working surface |
| Persistent documents | MongoDB | `doc_*` | persistent, indexed |

The brain itself has no workspace: files and commands on the server side
always run on a runner (`readme/runner.md`).

Engines (in particular Frankie + the `coding` recipe) want to use the first
two **seamlessly** — depending on whether a Foot client is connected
or not. Directly hard-coding one set breaks on a
profile switch and overloads the LLM manifest with two
quasi-identical operations per file action.

**Solution**: a per-process **WorkTarget** + 13 generic tool wrappers
(`file_*` × 9, `exec_*` × 4). Wrappers are LLM-visible, backends
deferred. On a wrapper call the `WorkTargetDispatcher` decides
which backend is actually executed.

`file_delete` is the most recent addition and shows why the wrapper level
is not cosmetics: its two backends (`runner_file_delete`,
`client_file_delete`) are **deferred**, so they are in no
turn manifest. They would be discoverable only if the model on its own
reaches for `how_do_i` or `tool_list` — for a straightforward task it does
not. Without a wrapper, deleting would be implemented and yet
unreachable in practice. On the
CLIENT side there is additionally a sandbox gate of its own attached — a
read grant does not allow deleting, see
`specification/foot-sandbox.md` §3.1.

## 2. Data model

```java
// vance-shared/.../worktarget/
record WorkTarget(WorkTargetKind kind, @Nullable String targetName)
enum WorkTargetKind { CLIENT, DAEMON, RUNNER, NONE }
```

`targetName` is a **kind-dependent qualifier** in a single
field (formerly two separate fields `dirName`/`daemonName`):

| Field | Meaning |
|---|---|
| `kind = CLIENT` | dispatch to `client_*` via the session-bound client. `targetName` is ignored — the client operates against its own workdir (Foot: `--workdir`; desktop app: per-account workdir). CLIENT can be fulfilled by the Foot CLI **or** the Facelift desktop app ([desktop-agent-tools](desktop-agent-tools.md) §4.1) — same `client_*` names, same session-bound WS. |
| `kind = DAEMON` | dispatch to `client_*`, but **not** via the session — rather via the named `profile=daemon` Foot that `targetName` addresses. Routing via `DaemonRegistry` (`(tenantId, projectId, targetName)`). `targetName` is **mandatory** (the record constructor throws otherwise). Offline daemon → `ToolException` with a clear message. |
| `kind = RUNNER` | dispatch to `runner_*` — the **runner** of the project (or of the tenant, or the central fallback runner `vance.runner.fallback.*`), a process of its own with its own RootDirs (runner). `targetName` selects the RootDir on the runner; `null` → temp RootDir of the process there (label `proc-<processId>`, created on first use, found again afterwards). **Independent of CLIENT:** both can exist at the same time, the agent chooses via `work_target_set`. Without a registered runner → `ToolException` ("No runner is registered …"). |

**Daemon routing detail:** a `profile=daemon` Foot registers its
manifest under exactly the `client_*` names (`client_file_read`,
`client_exec_run`, …) — the same backend names the dispatcher
knows for CLIENT. DAEMON thus sends the `client_*` name unchanged
as the wire tool name to the daemon WS; only the WS resolution and the
pending registry (`DaemonRegistry`, correlation prefix `dt-`)
differ from the session-bound CLIENT path (`ct-`). Both
paths share the `DaemonToolInvoker` seam and the identical
`CLIENT_TOOL_INVOKE`/`CLIENT_TOOL_RESULT` protocol. Daemon
registration + routing see `planning/archive/foot-daemon-tools.md`.

**System projects (`_user_<login>`, `_tenant`):** no special path. Recipes on
them typically set **no** `targetName`; the calls then land in the
process's temp RootDir on the runner, which disappears on process close.

**Persistence:** as a map under
`ThinkProcessDocument.engineParams["workTarget"]`. The standard
recipe param copy at spawn brings the default in, `work_target_set`
writes at runtime. No Mongo collection of its own — schema-free,
one entry per process.

```yaml
# engineParams after spawn
workTarget:
  kind: RUNNER          # CLIENT | RUNNER | DAEMON
  targetName: src       # RUNNER: RootDir name (optional) · DAEMON: daemon name (mandatory) · CLIENT: ignored
```

## 3. Inheritance at spawn

Sub-workers inherit the `workTarget` of their spawn parent
(Unix cwd style — snapshot at spawn, process-local afterwards). Thereby
all workers of a session **automatically** see the same backend
without recipes or callers having to set it explicitly every time.

Inheritance pipeline at `process_spawn` (highest → lowest priority):

1. **Caller param**: `process_spawn(workTarget: {kind:RUNNER, targetName:"foo"})` — explicit override.
2. **Recipe default**: `params.workTarget` from the recipe (e.g. `coding.yaml` Foot profile → CLIENT).
3. **Parent inheritance**: copy from the spawning process if neither of points 1-2 applied.
4. **Engine default resolution**: `WorkTargetService.defaultFor(process)` — see §4.

Implemented in `WorkTargetService.resolveSpawnParams(recipeParams, parentProcessId)`
and called by the `SpawnActionExecutor` before every `ThinkProcessService.create` call.
Caller override and recipe default land in `recipeParams`
(highest priority); if the `workTarget` is missing there, the service looks at
the parent and copies its entry into the fresh engineParams.

**Important — copy, not live link:** the child process gets a
**copy** of the parent map. If the child later calls `work_target_set`,
that changes only its own `engineParams.workTarget` —
parent and siblings stay untouched. This enables a safe
sandbox switch in a single worker without sabotaging other
workers.

## 4. Default resolution

If after §3 there is still no explicit `workTarget` on `engineParams`,
`WorkTargetService.defaultFor(process)` resolves:

```
if (Foot bound)             return WorkTarget(CLIENT, null);
else if (runner available)  return WorkTarget(RUNNER, null);   // process temp RootDir
else                        return WorkTarget(NONE, null);
```

That is: Foot connected → CLIENT (default coding UX), otherwise the **runner** of the
project (its own, then the central fallback runner), otherwise `NONE`: `file_*` /
`exec_*` then reject with instructions ("connect a foot client … or select a
daemon").

**Recipe defaults** override the auto-resolution. Example
`coding.yaml`:

```yaml
params:
  workTarget:
    kind: RUNNER            # default for web / API profiles
profiles:
  foot:
    params:
      workTarget:
        kind: CLIENT        # Foot profile switches to user-local
```

## 4. Dispatch logic

`WorkTargetDispatcher` is a Spring `@Service`. Per wrapper call:

1. Resolve the process, read the `WorkTarget` (or default it).
2. For `CLIENT`: check Foot connectivity. If disconnected →
   `ToolException` with a clear message ("call `work_target_set` or
   reconnect"). Clean params (Foot tools do not know `dirName`).
3. For `DAEMON`: strip `dirName` from params (Foot client tools
   do not know it), build the `DaemonKey` from `(process.tenantId,
   process.projectId, targetName)` and send the `client_*` backend
   name via `DaemonToolInvoker.invoke(key, clientName, params,
   timeout)` to the daemon WS. **Early return** — no
   `ToolBus`/`ToolDispatcher` path. Offline/stale daemon → the invoker
   throws a clear `ToolException`. Timeout via
   `vance.worktarget.daemon-timeout-seconds` (default 60s).
4. For `RUNNER`: check runner availability; if the caller has not set `dirName`
   itself and the target has a `targetName` → inject it as a
   `dirName` param (the WorkTarget field is generic, the
   tool param name stays `dirName`). Otherwise pass on — `RunnerWork.rootDir`
   then falls back to the process temp RootDir on the runner.
5. Backend call (CLIENT / RUNNER):
   - With `ToolBus` (3-arg `Tool.invoke`): via `bus.invoke(backendName, params)` —
     respects the engine allow set / primary-defer filter.
   - Without a bus (2-arg `Tool.invoke`, e.g. Agrajag probes): via
     `ToolDispatcher.invoke(backendName, params, ctx)` directly —
     backend permission checks still apply.

### 4.1 Param contract — three schemas, one truth

Every wrapper has **three** schemas in play: its own and one per backend. They drift, and the dispatcher passes params on unchanged — a param that the active backend does not read therefore disappeared **silently**. For a caller "ignored" is indistinguishable from "had no effect"; an agent then tries a larger number, then another, and finally starts diagnosing the tool. (Concretely on 2026-08-11: `file_read maxChars` was declared "RUNNER only", the CLIENT backend instead paginates via `startLine`/`maxLines` — which the wrapper did not offer. A Frankie turn burned 8 iterations and four spawned Agrajag diagnosis processes on it.)

Three rules follow from it:

1. **The wrapper param must mean the same on both backends.** Where only one backend had a capability, the other side is brought up to par, instead of documenting the param as target-specific. A wrapper param that invents a name that no backend reads is a bug.
2. **The wrapper declares the full union.** A param that both backends support but the wrapper conceals is a capability the LLM does not reach — and the reason an agent writes `exec_run "grep -n -i -A3 …"` instead of using `file_grep`.
3. **Unsupported params are reported, not swallowed.** `WorkTargetDispatcher.rejectUnknownParams` knows two cases: *unknown to all* (hallucinated name) and *declared but ineffective* (the wrapper advertises it, the active backend does not implement it) — the second is the more dangerous, because the caller read the name from the schema. Params that only the **backend** declares remain allowed (backends legitimately offer more than the wrapper advertises). **Fail-open**: if the backend is not resolvable or declares no properties, nothing is rejected. A validation layer must never be the reason a working call starts to fail.

`dirName` is the one deliberate exception to "declared means it works": RUNNER-only, silently removed on CLIENT/DAEMON, documented in every wrapper as ignored there. The job-id tools (`exec_status`/`exec_tail`/`exec_kill`) do not have it at all — they address a running process, not a directory.

**Shared walk defaults.** Depth limit, default line cap and the generated-content filter (`node_modules`, `target`, `dist`, `.git`, …) live in `de.mhus.vance.api.tools.FileWalkDefaults` — in `vance-api`, because that is the only module that **both** sides may see (`vance-foot` is by design restricted to `vance-api`). A `file_grep` that skips `node_modules` on one target and walks into it on the other would be a wrapper failing at its only job. The `limit` **upper bounds** deliberately stay per tool (grep 1000 match lines, find 2000 file lines — different units); they only have to agree between CLIENT and WORK of the same tool.

### 4.2 The symmetry guard

Convention does not hold this: the three classes live in two Maven modules without a dependency on each other and are extended independently. Hence `WorkTargetToolSymmetryTest` in **`qa/ai-test`** (`@Tag("it")`, no LLM, no container, pure schema reflection) — `qa/` is the only module that sees `vance-brain` **and** `vance-foot`. For that `vance-foot` attaches a `classes` artifact next to the boot fat jar; the boot jar keeps its name and role.

The test iterates over all 13 triples and checks:

- **Backend symmetry** — `client_x` and `work_x` declare the same params (modulo `dirName`).
- **Wrapper fidelity** — the wrapper declares **exactly** the common set, plus `dirName` where the RUNNER backend takes one. Less hides a capability, more promises what no backend delivers.
- **`required` equality** — a param that is mandatory on one target and optional on the other lets the same call succeed or fail depending on the worker's location.

**Without an exception list.** If a future param really makes sense only on one target, the honest encoding is a tool of its own — not a wrapper that lies about half of its surface.

### 4.3 Vocabulary — one concept, one param name

The symmetry rules from §4.1 ensure that a tool understands the same on both targets. They say nothing about whether **two** tools call the same concept the same — and that is exactly where the `file_*` and `doc_*` families were in debt: a line window was called `offset`/`limit` in `doc_read_lines` and `startLine`/`maxLines` in `file_read`, a path scope was `folder`, `parentPath` or `pathPrefix` depending on the listing tool, an edit was `old_string` here and `oldText` there. Every variant costs the model a guess, and a failed guess is silent: the unknown key drops out, the tool answers about something else.

Canonical, for the families `doc_*`, `file_*`, `client_file_*`:

| Concept | Name | replaces |
|---|---|---|
| Line window (start + count) | `startLine`, `maxLines` | `offset`, `limit` (as line count) |
| Line range (inclusive from–to) | `fromLine`, `toLine` | `from`, `to` (as line number) |
| Character range (0-based, end exclusive) | `fromChar`, `toChar` | `from`, `to` (as offset) |
| First/last N lines | `head`, `tail` | — |
| Directory scope | `path` | — |
| Path prefix scope | `pathPrefix` | `folder`, `parentPath` |
| Target of a write operation | `newPath` | `targetPath`, `target` |
| Search/replace text | `oldText`, `newText`, `replaceAll` | `old_string`, `new_string`, `replace_all` |
| Result upper bound | `limit` | — |
| Project | `projectId` | `project` |
| Document id | `id` | `documentId` |
| If-match guard (content checksum) | `contentHash` (result) / `expectedContentHash` (parameter) | — |

After the renaming `limit` means **only** "upper bound of results" and `maxLines` **only** "number of lines" — before, `limit` in `doc_read_lines` was the one and in `doc_find`/`doc_grep`/`file_find` the other.

**One name per concept also means: one name per unit.** `doc_replace_lines` addresses lines and is therefore called `fromLine`/`toLine`; `doc_get_selection` cuts with `substring()` and is therefore called `fromChar`/`toChar`. Unifying both on `fromLine`/`toLine` would have been worse than the original `from`/`to`: a model that passes `fromLine=12` as a character offset gets no error, but the wrong excerpt. Where unification would obscure the unit, the unit wins.

**The narrowness of the scope is part of the rule, not a shortcut.** Outside these families the same words mean something else and keep their spelling: `from`/`to` are time ranges in the calendar/Gantt/journal tools and node ids in `canvas_edge_add`; `folder` is the app folder in around 35 application tools (`kanban_*`, `gtd_*`, `issue_*`, …); `targetPath` is the output file of the seven `image_*` tools; `target` is an edge end in the graph and relations tools. A global renaming would have been wrong.

**Aliases stay readable, but undeclared.** The old spellings continue to be accepted at runtime (`KindToolSupport.paramStringAliased` and siblings), so that prompts, manuals and calls already in flight do not break. In the schema they are **not** present — otherwise the second name would again be a choice. Guard: `ToolVocabularyTest` (`vance-brain`, runs in `mvn install`) checks the declared side against the table and fails with "`offset` → use `startLine`" if an old spelling returns.

## 5. Tools

### 5.1 Generic wrappers (primary in engines that use `BaseEngineTools.WORK_TARGET`)

| Tool | Backend (CLIENT / RUNNER) |
|---|---|
| `file_read` | `client_file_read` / `runner_file_read` |
| `file_write` | `client_file_write` / `runner_file_write` |
| `file_edit` | `client_file_edit` / `runner_file_edit` |
| `file_list` | `client_file_list` / `runner_file_list` |
| `file_find` | `client_file_find` / `runner_file_find` |
| `file_grep` | `client_file_grep` / `runner_file_grep` |
| `file_head_tail` | `client_file_head_tail` / `runner_file_head_tail` |
| `file_count` | `client_file_count` / `runner_file_count` |
| `exec_run` | `client_exec_run` / `runner_exec_run` |
| `exec_status` | `client_exec_status` / `runner_exec_status` |
| `exec_tail` | `client_exec_tail` / `runner_exec_tail` |
| `exec_kill` | `client_exec_kill` / `runner_exec_kill` |

Spring bean names are `workTargetFileRead`, `workTargetExecRun`, … —
explicitly set to avoid class-name collisions with brain-side
`tools.exec.ExecRunTool` etc.

### 5.2 Meta tools (primary=false, reachable via `tool_list`)

| Tool | Purpose |
|---|---|
| `work_target_get` | Report the current target + available alternatives (Foot connected, RootDir names, names of the online `profile=daemon` Foots in the project). |
| `work_target_set` | Switch the target. `kind` ∈ {CLIENT, DAEMON, RUNNER, NONE}, optional `targetName` (RUNNER: RootDir on the runner; DAEMON: daemon name, mandatory). Persistent on `engineParams.workTarget`. |

Not primary, because the recipe normally sets the target stably
and the LLM need not inspect or switch it. For
exceptional needs reachable via `tool_list(prefix='work_target')`.

### 5.3 Backend tools

Stay in the engine allow set (otherwise the dispatcher cannot
call them), but:

- In recipes **remove** them from the LLM manifest via `allowedToolsDefer`,
  so that the LLM does not have to choose between three sets of the same operation.
  Example: `coding.yaml` lists all 24
  `client_*`/`work_*` names under `allowedToolsDefer`.
- Tool-level `primary=true/false` is orthogonal: Foot tools are
  `primary=true` for direct use in other engines (Arthur, etc.),
  recipe defer overrides that per recipe.

### 5.3a Runner backends (`runner_*`)

Sixteen tools; thirteen of them twins of a `work_*` tool with the **same parameters and
result shapes**: `runner_file_read|write|edit|list|find|grep|count|head_tail|delete`,
`runner_exec_run|status|tail|kill`. For `RUNNER` the dispatcher maps the name
`work_x` → `runner_x`; if a twin is missing, the error message says how to switch the
target. The four searches (`find`, `grep`, `count`, `head_tail`) and
`list` run on the same code as the runner's file operations: `RootDirSearch` in
`vance-exec` (with `SubPaths`, `FileWalkDefaults`, `GlobMatchers`, `RegexGuard`);
the runner tools take over the schema of their `work_*` twin. The tools run via `RunnerWork` → `RunnerClient` (encrypted
envelope + runner token, `planning/archive/runner.md` §4) and are `deferred`,
`primary=false`; whether a project has a runner is a property of the
project, not of the pod — they are therefore available only to projects with a runner
(§5.3b; `work_target_get` reports `available.runner`).

**Hardening of the runner** (review 2026-10-28; operation in `readme/runner.md`, status in `planning/archive/runner.md` §10d):
Without `VANCE_RUNNER_EXEC_WRAPPER` the runner refuses `exec.start` (`exec-unsandboxed`), unless the operator sets
`VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true` (the image does: the container is then the boundary). Clone sources are
http(s) (`VANCE_RUNNER_ALLOW_LOCAL_REPOS=true` only for development), `git` runs with fixed `-c` values (no hook,
no fsmonitor, no credential helper, protocols only http/https) and `file.write|edit|delete` leave `.git/` alone.
`pythonPath` must be a system interpreter. A token pinned to a RootDir sees via `exec.*` only the jobs
of this RootDir (job label `rootDir`). Project and tenant ids in the `RootDirStore` are exactly one path segment.
The RootDir types on the runner: `temp`, `ephemeral`, `git`, `node`, `python`. For that there are three
tools without a generic twin — `runner_root_list`, `runner_root_create`, `runner_root_delete`; the
credentials of a git checkout are chosen by the brain itself (`GitCredentialResolver`): the host of the `repoUrl` (and,
with several accounts, the user in the URL, `https://user@host/…`) selects the entry `credential.git.<user>@<host>`
(`GitCredentialKey`, applies to storing and loading); if there is none, the repository is public, `public: true`
enforces that. The model names no credential. The runner gets the token only for this one clone, only over
https. `repoUrl` is http(s) and passes the `SsrfGuard` check. Applies also to `git_checkout` and Damogran. Scripts in a venv run via `exec_run`, not via `python_run`.
`ExecOperations` on the runner answer in the format of `runner_exec_status`
(inline output truncated 20/80, without the runner-local log paths). The brain
polls running jobs, there is no push and not yet an `EXEC_FINISHED`.
`BaseEngineTools.WORK_TARGET` contains the `runner_*` names in the allow set.

### 5.3b Runner and the tool inventory

Whether a project has a runner is a property of the project, not of the pod. The inventory
follows: the `runner_*` tools require the capability `runner` (`ToolCapabilities.RUNNER`) and
are available only to projects with a runner; without a runner they do not exist for the project ("Unknown
tool"). `ProjectCapabilities` forms the capabilities of the project from pod capabilities and what the runner reports in `info`. The same principle carries the audio tools (`audio_*`): if the pod has no ffmpeg,
the runner brings them with ffmpeg — and only there. Details: `planning/archive/runner.md` §10c.

### 5.4 Exec output: truncation and paging

`exec_run` / `exec_status` stream the full `stdout`/`stderr` of a
job into two files on disk; the paths come as `stdoutPath` /
`stderrPath` in the tool result. Only a window with `inlineOutputCharCap` (default **8,000** chars,
`vance.exec.inlineOutputCharCap`) is sent inline.

If one of the two streams is above the cap, the renderer cuts
**HEAD_TAIL**: ~20 % beginning + sentinel + ~80 % end. Format of the
sentinel:

```
<head><newline>…[truncated, N chars omitted]<newline><tail>
```

Rationale: shell output is tail-heavy — exit status, stack traces,
compile errors are at the end. Pure HEAD would show the LLM only the
harmless startup lines and force a second tool call to
`tail`.

Additionally set in the render:

- `truncated: true` if at least one stream was cut.
- `hint`: instruction to the LLM to use further
  `exec_run` calls with bounded commands against `stdoutPath`/
  `stderrPath` for targeted paging (`head -N`, `tail -N`, `sed -n 'A,Bp'`,
  `grep -m N`).

Other tools in the WorkTarget layer (e.g. `file_read`, `file_grep`) have
**their own** paging parameters and do not use this truncation — it
conceptually belongs to `exec_*`, because there output arises dynamically in
unknown length.

### 5.5 Client platform in the prompt (`## Environment`)

For the `CLIENT` target `exec_run`/`file_*` run on the **user-local
machine** — the server knows its OS/shell only if the client reports it. For that Foot puts at the handshake a `ClientContext`
(`os`/`arch`/`shell`/`cwd`/`sandboxEnabled`) on the header
`X-Vancetope-Client-Context` (see [websocket-protocol](websocket-protocol.md)
§2); the server parks it in the `ConnectionContext`.

For turns with a bound client connection the engines inject from it
a **dynamic** `## Environment` system block (`PromptEnvironmentBlock`,
appended next to the date block via `PromptDateContextResolver`). The block
names OS, working directory, the actual exec shell (`/bin/sh` vs.
`cmd.exe`) and the sandbox state — so that the LLM generates commands in the right
dialect (Windows `cmd.exe` instead of bash), instead of assuming POSIX
and running into the void on a Windows Foot. The lookup is
`process → sessionId → ClientToolRegistry.entry → ConnectionContext`; it
is a **no-op** without a bound client (headless / web) or without a sent
`ClientContext`. Ephemeral, not persisted — the block exists only as long as
the connection stands.

### 5.6 If-Match: `contentHash` / `expectedContentHash`

Until 2026-09 `file_edit` matched blindly on the current file content: if
anyone (user in the editor, second process, skill) had changed it between `file_read` and
`file_edit`, the snippet was silently replaced in stale context —
no error, no hint, just a more broken file ("silent stale edit"). The
if-match guard closes exactly this gap, with the same pattern that the
[documents-channel](documents-channel.md) runs with ETag/`If-Match` — only on
file level and without session state.

**Protocol:** `file_read` delivers in every result `contentHash` — SHA-256
(64 hex characters) over the **complete file** in UTF-8, regardless of
which window (`startLine`/`maxLines`) or which `maxChars` cap was served. `file_edit` and `file_write` optionally accept `expectedContentHash`:
if the param is missing, the old behavior applies unchanged; if it does not
match the current file hash, the change is **refused**
with the instruction to read the file again. The hash identifies the
file state, not the served view — any change anywhere in the
file invalidates (conservative, but correct). Successful edits and writes
themselves return the new `contentHash`, so that consecutive
changes can chain without a re-read.

**Details:**

- Symmetric on both targets: wrappers `file_edit`/`file_write` and both
  backends declare the same param (guard: `WorkTargetToolSymmetryTest` in
  `qa/`; vocabulary guard: `ToolVocabularyTest`). The dispatcher rejects
  undeclared params — the guard is never silently inert on one side.
- Check order in the edit: hash **before** the snippet match. A stale file usually makes
  the oldText unfindable too — then the model should get "read again" as
  advice, not "expand your snippet context".
- `file_write` with `expectedContentHash` on a vanished file:
  refusal ("no longer exists"), no silent resurrect. Without a guard, write
  stays the deliberate full overwrite.
- A blank `expectedContentHash` (empty string) is rejected instead of ignored — an
  empty value signals a confused caller, not a missing wish for a guard.
- Implementation: `ContentHashes` in `vance-toolpack` (`core`), shared by foot
  and brain. Foot reads hash windowed via streaming (8 KB buffer),
  unwindowed from the already read content; the runner side hashes in the file operation itself
  (confinement applies there) and streams likewise.
  `vance-shared` deliberately stays without a toolpack dependency — there is no
  hashing there, the tools hash themselves.
- The hash costs one additional stream pass of the file per read —
  accepted deliberately: the edit reads the whole file anyway, and the
  correctness gain beats I/O.
- No session state, no registry: the hash lives exclusively in the
  tool result and in the next tool call. Foot reconnects, compaction,
  cross-pod — all irrelevant; an outdated hash simply fails cleanly.

### 5.7 Doc side: if-match twin and scan budget

The `doc_*` family (storage surface, §7) runs **the same if-match protocol**
since 2026-09-16 — there with higher reality content, because documents are exactly the place of
parallel edits (the user's Cortex tab + agent in the same doc):

- `doc_read` and `doc_read_lines` deliver in every result `contentHash` (SHA-256
  over the **full** body, never over the truncated window),
- `doc_edit`, `doc_append`, `doc_replace_lines`, `doc_write` take an optional
  `expectedContentHash`: if the param is missing → old behavior; mismatch → refusal
  with "read again" advice; blank string → error; `doc_write` with a hash on a vanished
  path → refusal (no silent resurrect); hash check **before** any content match
  (snippet/line anchor), so that a stale read produces the "read again" advice instead of
  a content mismatch hint,
- successful writes return the new `contentHash` (chainable),
- implementation: guard centrally in `KindToolSupport` (`enforceContentHashMatch`,
  `checkContentHash`), hash via `ContentHashes` (vance-toolpack, shared with file_*).

**Scan budget (class-3 costs).** Multi-doc scans (`doc_grep_path`, `doc_count` in
prefix mode) cost O(number of docs) storage fetches — the match limit does not bound a
miss scan. `DocScanBudget` (vance-brain, `tools.kinds`) bounds:

- `maxScannedDocs` — param, default 500, hard cap 2000; stop → `truncated: true` +
  `warning` ("… narrow the pathPrefix"). Instead of `maxDepth`: document paths are a
  flat virtual tree, one top folder can hold 10,000 docs.
- Per-doc cap 2 MB (like `file_grep`/`MAX_FILE_BYTES`) — checked against the `size` metadatum,
  oversize docs are **never read**, only counted as `skippedOversized`.
- Total bytes budget 50 MB as a second termination condition.
- Deterministic order (path sorting), so that early stops are fair.
- `'*'` (whole project scan) excludes mounts (`_ext/`): a mounted read can be an
  external fetch — different cost profile. An explicit `_ext/…` prefix scans
  deliberately. Age-encrypted docs are generally out (ciphertext).

In addition, parity with the file family: `doc_head_tail` (head/tail lines, 1-based,
with `lineNumber` rows), `doc_count` (one doc or prefix scan, optional regex
matching à la `file_count`), `doc_find` with `pathGlob` (relative to the `pathPrefix`,
`GlobMatchers`), `minSizeBytes`/`maxSizeBytes`, `createdAfter`/`createdBefore`
(doc rows carry no updatedAt — createdAt is the honest equivalent) and
`sortBy` (`path`/`size`/`created`). Planning + cost estimate:
`planning/archive/doc-file-tool-parity.md`.

## 6. Engine integration

```java
public class FrankieEngine implements ThinkEngine {
    private static final Set<String> ENGINE_DEFAULT_TOOLS;
    static {
        Set<String> base = new LinkedHashSet<>();
        base.add("tool_list"); /* … */
        base.addAll(BaseEngineTools.WORK_TARGET);
        ENGINE_DEFAULT_TOOLS = unmodifiableSet(base);
    }

    @Override
    public Set<String> allowedTools() {
        return ENGINE_DEFAULT_TOOLS;
    }
}
```

`BaseEngineTools.WORK_TARGET` (in `tools.worktarget`) contains the 12
wrappers + 2 meta tools + all 24 backend names. An engine that adopts the
layer takes the set into its `allowedTools()` and is done.
Recipes have to take the backends out of the manifest via `allowedToolsDefer`
— otherwise the LLM sees duplicates.

## 7. What does NOT belong to the WorkTarget layer

- **Document operations (`doc_*`)** — another storage surface with different
  semantics (persistent, indexed, ranked). Document tools are separate,
  no dispatch via WorkTarget.
- **Skill tools** — skills have their own activation mechanics via
  `SkillResolver`. WorkTarget does not apply here.
- **Process control tools** (`process_stop` etc.) — global, no
  file/exec surface.

## 8. Confinement & exec isolation (runner)

The runner backends run **headless** on the runner — there is no asking back
as with the Foot sandbox. The rule is hard: **everything outside the RootDir is
forbidden.** Details and operation: `readme/runner.md`, spec `planning/archive/runner.md`.

- **Files — path confinement.** Every relative path is resolved by the runner via
  `RootPaths` and checked for containment: syntactic `..` collapsing and
  symlink escape (real-path comparison). Violation → error `rootdir`, no prompt.
  `.git` is taboo for the file operations (`git-internals`) — git runs via the
  `git` program itself.
- **Exec — isolation.** A command runs with a sealed environment (`ExecEnvPolicy`)
  and its own `HOME` per project. Without `VANCE_RUNNER_EXEC_WRAPPER` the runner refuses
  `exec.start` (`exec-unsandboxed`), unless the operator sets
  `VANCE_RUNNER_ALLOW_UNSANDBOXED_EXEC=true` (the runner pod is then itself the boundary).
  The wrapper is an argv template (bwrap default in the image) with `{workdir}`, `{home}`
  and `{cmd}`.
- **Tenants.** A runner per tenant knows only its key. The central
  fallback runner of a single-pod installation (`VANCE_RUNNER_TENANT=*`) trusts the
  system key; the data stays separated per `tenant/project`, processes share
  the runner user without a wrapper — intended for single-tenant operation.
- **Disk load.** From the hard limit on, the runner refuses writing and commands,
  reading and kill remain possible.
- **Helper programs in the brain** (npm for script libraries, ffmpeg/Whisper/yt-dlp,
  LaTeX, Rserve) start via the sealed `ProcessLauncher` of the brain
  (`vance.exec.isolation.process-wrapper`). On a shared multi-tenant pod
  (`vance.exec.isolation.strict=true`) self-tests (process wrapper,
  script sandbox) abort the start, and tools with `ToolCapabilities.LOCAL_EXEC`
  (R daemon, local LaTeX, stdio MCP server) are missing from the inventory.

## 9. References

- `vance-shared/.../worktarget/` — record + enum
- `vance-shared/.../runner/` — `RunnerBindingService` (project → tenant → configuration), `RunnerClient`
- `vance-brain/.../tools/worktarget/` — service, dispatcher, tools, BaseEngineTools
- `vance-brain/.../tools/runner/` — `runner_*` backends, `RunnerWork`, `RunnerJobs`
- `vance-brain/.../daemon/DaemonToolInvoker` — shared daemon invoke seam (used by the `WorkTargetDispatcher` DAEMON path + `FootDaemonToolFactory`)
- `vance-brain/.../daemon/DaemonRegistry` — project-scoped registry of the `profile=daemon` Foots (lookup, pending lifecycle `dt-`)
- `vance-foot/.../tools/file/` — Foot-side backends (`client_file_*`)
- `vance-runner`, `vance-exec` — runner process and the shared mechanics (RootDirs, exec jobs, search)
- `specification/frankie-engine.md` — engine that uses the layer productively
