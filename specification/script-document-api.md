# Script Document API — Specification

> Status: v1. Binding product spec for the access of running Cortex scripts
> to project documents. **Since the workspace removal (2026-11) only the
> JavaScript path exists (GraalJS in-JVM).** Python runs (Cortex Python) run on the runner
> without the `vance.py` helper and without a SCRIPT_RUN token (the runner is not a loopback caller);
> the sections on the Python subprocess and the ENV contract (§3) describe the removed path
> and stay as a contract for a later runner back channel. Four stable contracts: ENV contract for spawned
> subprocesses, SCRIPT_RUN JWT, label convention on `ExecJob`s, and the
> `vance.documents.*` API surface (JS in-JVM + Python via REST) plus
> the `vance.llm.*` surface for synchronous LightLlm calls (JS-only).
>
> See also: [cortex.md](cortex.md) | [llm-resource-management.md](llm-resource-management.md)

## 1. Term and delineation

A **script run** is the single execution of a Cortex script (today JavaScript via GraalJS; Python runs separately on the runner, without the document API). The document API is the surface through which the running script code can read and write project documents — symmetric in both languages, with different transport.

**What the API is:**

- Stable contract `vance.documents.{read, write, exists, list, delete, meta}` on both sides.
- Scope-pinned to the tenant and the project of the run owner — scripts cannot reach into foreign projects.
- Permissions of the spawning user — no privilege escalation through the subprocess.

**What the API is not:**

- No binary surface (`readBytes`/`writeBytes`) in v1 — plain text covers today's use cases, the GraalJS byte boundary is not worth the extra work.
- No dynamic listing/globbing — `list(prefix)` is a prefix match, not a pattern match.
- No Python access: Python runs (Cortex Python, `exec_run`) run on the runner and have no document access. Document access works exclusively from JavaScript.

## 2. Spawn paths and availability

| Spawn path | Language | Document API available |
|---|---|---|
| Cortex Run button on a JS doc | JavaScript (GraalJS, in-JVM) | Yes — as the `vance.documents` host binding |
| Cortex Run button on a Python doc | Python (runner `exec`) | **No** — no helper, no token |
| LLM `execute_javascript` tool | JavaScript (GraalJS, in-JVM) | Yes — same host binding path |
| Magrathea `shell_task` | Shell | **No** — non-script execution |

Python has no document access: the runner is not a loopback caller (`ScriptRunAuthService` admits only loopback), and the brain gives the runner no credentials.

## 3. ENV contract (removed — contract for a later back channel)

When the brain spawns a Python subprocess for a script run, the subprocess environment is **sealed**: the JVM environment is cleared completely before `ProcessBuilder.start()` (`pb.environment().clear()`), and only the variables listed below are set. That protects against leaks of brain secrets (provider keys, DB credentials) into the script scope.

Variables guaranteed to be set per script run:

| Variable | Value | Expectation in the script |
|---|---|---|
| `VANCE_BRAIN_URL` | `http://localhost:<server.port>/brain/<tenant>` | Base URL for REST calls — `vance.py` appends `/documents/...` |
| `VANCE_TENANT` | Tenant ID | informational only; the URL already has the tenant |
| `VANCE_PROJECT` | Project ID | as a `?projectId=...` query param on REST endpoints |
| `VANCE_SESSION` | Session ID, if present | informational; can be missing if the spawn has no session |
| `VANCE_RUN_ID` | UUID, allocated by the brain per run | in the JWT as the `srid` claim |
| `VANCE_TOKEN` | SCRIPT_RUN JWT (see §4) | as `Authorization: Bearer ...` header |

Plus minimal shell defaults so that the subprocess stays functional (Python's `subprocess` module, pip caches):

```
PATH=/usr/local/bin:/usr/bin:/bin
HOME=<JVM user.home>
LANG=C.UTF-8
LC_ALL=C.UTF-8
```

**Contract detail loopback addressing**: `VANCE_BRAIN_URL` always addresses `localhost` with the local Spring port. Subprocess and brain share the same pod (same JVM instance). Cross-pod routing is out of scope in v1 — long-running scripts that should survive pod migration are a future extension of their own.

The implementation (`ScriptRunEnvironmentBuilder`, bundled `vance.py`) was removed together with the brain workspace. The token infrastructure (§4: `SCRIPT_RUN` in `JwtService`, `ScriptRunAuthService`, filter acceptance) continues to exist and has no mint caller for now — a cleanup or a runner back channel is follow-up work.

## 4. SCRIPT_RUN JWT

A JWT type of its own with lifecycle binding to the registry, not to the TTL. The token stays valid as long as the run stands as `RUNNING` in the `ExecutionRegistryService`.

### 4.1 Claims

In addition to the standard claims from `VanceJwtClaims`:

| Claim | Name | Description |
|---|---|---|
| `sub` | (standard) | Username of the spawning user — determines the permissions |
| `tid` | `tid` | Tenant ID |
| `tt` | `tt` | `script_run` (lowercase enum name) |
| `srid` | `srid` | Run ID (UUID), allocated by the brain at spawn; identical to the `cortex.runId` label on the ExecJob |
| `pid` | `pid` | Project ID — scope pin to the spawning project |
| `sid` | `sid` | Session ID, optional (set only if the spawn has a session) |
| `iat` / `exp` | (standard) | issuedAt / expiresAt — `exp` is a 24h safety net |

Issuance: `JwtService.createScriptRunToken(tenantId, username, runId, projectId, sessionId, expiresAt)`. Signed with the tenant `JWT_SIGNING` key — the same mechanism as standard tokens. No separate signing keys.

### 4.2 Validation

When arriving via the `BrainAccessFilter` the token goes through additional checks (beyond the signature verification done by the `AccessFilterBase`):

1. **Token type acceptance:** `BrainAccessFilter.isTokenTypeAcceptable` explicitly opens `SCRIPT_RUN` in addition to `ACCESS`. `REFRESH` stays hard-rejected.
2. **Loopback origin:** `request.getRemoteAddr()` must be a loopback address (`127.0.0.1`, `::1`, `0:0:0:0:0:0:0:1`). HTTP-spoofable headers like `X-Forwarded-For` are **not** consulted.
3. **Registry RUNNING check:** the `srid` claim must appear as the `cortex.runId` label on an `ExecutionRegistryEntry` whose status is `RUNNING` and whose tenant/project match the claims.

If one of the three checks fails → 401 Unauthorized. Implementation of the additional checks: `ScriptRunAuthService` in `vance-brain/src/main/java/de/mhus/vance/brain/access/`.

### 4.3 Lifecycle

Token validity ends **automatically** as soon as the ExecJob reaches the terminal status (`COMPLETED`, `FAILED`, `KILLED`, `ORPHANED`). No blocklist maintenance needed: the registry status check sees the transition immediately.

The `exp` claim is only a safety net for orphaned registry entries (e.g. brain restart in the middle of a run). 24h is generous, because an orphaned run is a defect anyway.

## 5. ExecJob label convention

Cross-cutting per-instance metadata on `ExecJob.labels()` and `ExecutionRegistryEntry.labels()`, defined in `vance-brain/src/main/java/de/mhus/vance/brain/tools/exec/ExecLabels.java`. They stand in memory and **never** go to Micrometer/Prometheus (cf. the CLAUDE.md metric tag rule — it does not apply here, because there is no aggregation).

### 5.1 Reserved keys

| Key | Values | Who sets |
|---|---|---|
| `cortex.source` | `cortex` / `llm-tool` / `workflow` / `manual` | Spawn caller |
| `cortex.language` | `python` / `js` / `shell` | Spawn caller |
| `cortex.runKind` | `script` / `shell` / `install` / `uninstall` / `validate` | Spawn caller |
| `cortex.document` | Full doc path (e.g. `scripts/foo.py`) | Spawn caller, if the run is attached to a doc |
| `cortex.runId` | UUID, identical to the `srid` JWT claim | `ScriptRunEnvironmentBuilder`, automatically on token mint |

### 5.2 User/tool-set keys

Freely assignable. Convention: `meta.*` namespace or unprefixed. Reserved keys (prefix `cortex.`) are reserved for the spawn site.

### 5.3 Filtering

`ExecutionRegistryService.list(filter, labelSelector)` does an AND-equals match over all passed selector keys. Entries without the required key do not match. Used by `ScriptRunAuthService` for the runId lookup; phase 5 (runs panel) will use the same API for doc filtering.

## 6. `vance.documents.*` API surface

Symmetric in JS and Python. Same contract, language-idiomatic binding.

### 6.1 Methods

| Method | Signature | Behavior |
|---|---|---|
| `read(path)` | → String (UTF-8) | Throws if missing |
| `write(path, content)` | → void / DocumentDto | Idempotent (upsert). Refused for the `_vance/trash/` prefix |
| `exists(path)` | → bool | Never-throwing check |
| `delete(path)` | → bool | Soft delete (move to `_vance/trash/`). Returns `false` if missing |
| `list(prefix?)` | → List of summaries | `_vance/trash/` and `_vance/` automatically excluded |
| `meta(path)` | → Summary | Throws if missing |

### 6.2 Summary form

```
{
  id, path, name, title,
  kind, mimeType, size,
  tags,        # List<String>
  createdAt,   # ISO string
  version      # Long
}
```

JS returns JS objects, Python returns dicts. Fields identical.

### 6.3 Path convention

- Forward-slash separated.
- **Relative path → relative to the `documentBasePath` of the run** ("current path"),
  **leading slash → project-root-absolute** (the slash is stripped). The
  `documentBasePath` is set at spawn: workbook form/input/button runs
  set it to the **folder of the script** (e.g. `apps/grades` for
  `apps/grades/calc.js`), so that `read('data/x.json')` resolves to
  `apps/grades/data/x.json`. **The default is empty (= project root)** — for
  all other consumers (Cortex, Hactar, Python REST) relative paths
  thus stay root-relative, exactly as before. Applies equally to `read`/`write`/
  `exists`/`delete`/`meta` and the `list(prefix)` prefix.
- **Root-relative paths are fully qualified in the project scope — the root folder is part of the path.** A file that appears in the Cortex web UI under the tree node "documents" as `mail-rules.md` is addressed programmatically as `documents/mail-rules.md` (or `/documents/mail-rules.md`). The web UI renders the root folder as a tree section (cosmetic); in the API/`scriptRef` path it must be in there. The same holds for `scripts/foo.js`, `data/bar.csv` etc.
- Delineation: this is the **document system** (documents + paths). The
  runner root dir (`runner_file_*`) is a separate system (files + directories)
  with its own workdir — not to be confused.
- Standard folders: `documents/`, `scripts/`, `data/`, `notes/`.
- Reserved prefixes (write ban from scripts): `_vance/trash/` (trash), `_vance/` (system-managed configs/manuals).
- `_chatbox/`, `_slart/`, `_user_<login>/` are likewise system-managed; write attempts there go through the `DocumentService` permission check, which does the rejection in the script subject scope.

### 6.4 Error semantics

| JS | Python | Trigger |
|---|---|---|
| `Error("not found …")` | `VanceError("Document not found: …")` | Doc does not exist (read/meta) |
| `Error("path must not be empty")` | `VanceError("…")` | Empty/null path |
| `Error("project-scoped run required")` | `VanceError("…")` | Script runs without project scope |
| — | `VanceError("HTTP 401 …")` | Token revoked (run no longer RUNNING) — the LLM should not catch this |
| — | `VanceError("HTTP 403 …")` | Permission check failed |

### 6.5 Implementation

- **JavaScript:** `ScriptDocumentApi` inner class in `VanceScriptApi`, calls `DocumentService` directly (in-JVM, no REST, no JWT). Available only if the constructor was called with `DocumentService` — legacy paths without the service get `vance.documents = null`.
- **Python:** bundled `vance.py` helper under `vance-brain/src/main/resources/python-helpers/`. Uses `urllib.request` from stdlib — no `requests` dependency forced on the user venv. Copied into the workspace at spawn by the `PythonHelperBundler`.

## 7. `vance.llm.*` API surface

Synchronous single-shot LLM calls from within the script — no process spawn, no lane lock, no async event flow. The backend is the [`LightLlmService`](light-llm-service.md); the script surface is only a thin adapter that pulls tenant/project/process scope from the `ToolInvocationContext` and passes it on to the service.

**Availability.** Only in JavaScript (in-JVM GraalJS).

### 7.1 Methods

```js
// Raw text reply — the caller post-processes itself (free-text label,
// title, summary).
const text = vance.llm.call(recipeName, userPrompt, pebbleVars?);

// Schema-validated answer — Jeltz-style retry loop. Returns
// the parsed JSON as a map.
const obj = vance.llm.callForJson(recipeName, userPrompt, pebbleVars?);

// The same, plus the identity of the model — for scripts that store the
// answer durably. `{ result: {...}, model: "openai:gpt-4o" }`,
// nested rather than merged, so that the fields of the model do not collide with
// our `model`.
const ans = vance.llm.callForJsonWithModel(recipeName, userPrompt, pebbleVars?);
```

| Method | Return | Behavior |
|---|---|---|
| `call(recipe, prompt)` / `(recipe, prompt, vars)` | String | Empty/null `vars` allowed; the recipe Pebble template renders without additional variables. |
| `callForJson(recipe, prompt)` / `(recipe, prompt, vars)` | Map | The recipe must instruct the LLM to produce JSON output; `LightLlmService` retries automatically on parse/schema errors up to `maxAttempts`. |
| `callForJsonWithModel(recipe, prompt)` / `(recipe, prompt, vars)` | Map with `result` + `model` | Like `callForJson`. `model` is the **resolved** name (`<providerInstance>:<modelName>`), not the alias from the recipe — not derivable from the recipe alone, because the cascade can change without the recipe changing. For scripts that archive the result: without the value a later run cannot be compared against an earlier one. `model` can be `null` and must then be stored as *unknown*. |

### 7.2 Recipe requirement

The addressed recipe **must** carry `internal: true` in the YAML — `LightLlmService` rejects non-internal recipes. This keeps spawn recipes (for `process_spawn`) and LightLlm config profiles cleanly separated. Bundled examples: `discovery`, `follow-up`, `engine-output-translator`, `hactar-args-extract`. Tenant/project overrides via the `recipes` collection are allowed; the `internal` flag must be kept.

### 7.3 Scope cascade

The service call automatically inherits:

- `tenantId` — from the bound scope (required). A script without tenant scope throws `ScriptHostException`.
- `projectId` — from the scope, optional. Setting cascades (model aliases, quotas, prompt defaults) take the project path into account.
- `processId` — from the scope, optional. Per-process setting overrides apply (e.g. a process-specific `ai.alias.fast` from the Magrathea workflow).

**None** of these values comes from the script code — analogous to `vance.documents.*` the trust boundary is server-side.

### 7.4 Error semantics

| Trigger | Thrown as |
|---|---|
| Recipe not `internal: true` / not found / LLM provider exhausted | `ScriptHostException` with recipe name + LightLlm message |
| `callForJson` retry budget exhausted | `ScriptHostException` "schema validation exhausted: …" |
| Empty recipe name | `ScriptHostException` "recipeName must not be empty" |
| `null` as prompt | `ScriptHostException` "userPrompt must not be null" |
| Script without tenant scope | `ScriptHostException` "vance.llm requires a tenant-scoped run" |
| `LightLlmService` not injected (trigger-scoped, unit test stub) | `vance.llm` is `null` — JS access `vance.llm.call(...)` fails with a TypeError |

### 7.5 Delineation from `vance.process.spawn`

Rule of thumb:

- **`vance.llm.callForJson`** if the script needs a sub-second classification / rating per item and the recipe has a clear JSON schema. No engine boot, no lane cost, no history write.
- **`vance.process.spawn`** if a long-running worker is to arise (Eddie/Arthur/Vogon/Marvin) that inherits a session, uses tools, keeps history, chats with the user.

LightLlm is explicitly not a replacement for the engine layer — no tool calls, no multi-turn history, no streaming. If the script needs reasoning that uses these properties: spawn. If it needs only a classification / a title / a mini summary: `vance.llm`.

### 7.6 Implementation

- **JavaScript:** `ScriptLightLlmApi` inner class in `VanceScriptApi`, delegates to an injected `LightLlmService` (in-JVM, no REST, no JWT). Constructor path: 8-arg `VanceScriptApi(...)` with `lightLlmService`; all other overloads set `vance.llm = null`. `GraaljsScriptExecutor` injects the Spring bean.
- **Python:** out of scope for v1 — see §10.

## 7a. `vance.guard.*` API surface (guard runs only)

Present only when the script runs as a [Shooty guard](shooty.md) (otherwise `null`). The `ShootyGuardService` builds the surface with run context (point-specific), a point hook and the transient scratch stores. The scratch stores are **shared** across all points of a process (keyed per process or per session, not per point).

### 7a.1 Context (read-only)

| Member | Type | Meaning |
|---|---|---|
| `guard.point` | `String` | The point of this run: `'start' \| 'command' \| 'stop' \| 'terminate'`. |
| `guard.task` | `String` | First user message of the evaluated task; at the START point: the user input of **this** turn. |
| `guard.output` | `String` | Final output that the engine would deliver (`''` at the START/COMMAND point). |
| `guard.round` | `int` | Guard fires so far of this process (0 at the first yield). |
| `guard.maxRounds` | `int` | Hard cap — `continueWith` refuses beyond it (yield point only). |
| `guard.naturalStop` | `boolean` | `true` natural stop, `false` explicit terminate. |
| `guard.command` | `Object?` | At the COMMAND point: `{ name, args }` of the command to be judged; otherwise `null`. |

### 7a.2 Actions (point-specific; unavailable ones throw `ScriptHostException`)

- `guard.continueWith(prompt)` → `boolean` — STOP/TERMINATE: injects `prompt` into the own pending queue (prefix `[completion-guard]`, sender `_guard`) and schedules a turn so that the engine keeps working. **Cap-aware:** returns `false` (no injection) if `maxRounds` is reached. *Named `continueWith` because `continue` is a JS reserved word.*
- `guard.deny(reason)` — COMMAND: hard-denies the command (fail-closed; the result is `outcome=ERROR`, `deniedByGuard=true`, `reason` in the message). Script errors at the COMMAND point are the same hard denial.
- `guard.activateSkill(name, args?)` → `boolean` — any point: sticky skill activation, auto-trigger-like (no action turn of its own; at the START point before the prompt build the skill takes effect in the same turn). Returns `false` if the skill was already active.

### 7a.3 Scratch stores

`guard.loopValues` (per process/loop) and `guard.sessionValues` (per session) — one store each that survives across the re-entrant guard runs (**transient, in-memory, not persistent**). So a script remembers "already asked" and raises a concern exactly **once**:

| Method | Effect |
|---|---|
| `get()` | whole map as a read-only copy (for `lv.get().key`) |
| `get(key)` | single value (or `undefined`) |
| `set(key, value)` | stores (deep-copied); `null`/`undefined` deletes the key |
| `has(key)` | whether the key is set |
| `remove(key)` | delete key |

```js
if (!vance.guard.loopValues.get('askedTests')) {
  vance.guard.loopValues.set('askedTests', true);
  if (needsTests) vance.guard.continueWith("Please write tests.");
}
```

Loop scratch is reset on a real user turn together with the round cap (see [shooty.md](shooty.md) §7) — that is why "once per process" flags of a START guard belong in `sessionValues`, which survives the reset.

### 7a.4 Implementation

`ScriptGuardApi` + `ScriptGuardScratchApi` inner classes in `VanceScriptApi`; the hooks are the `GuardScriptHost` interface (`continueWith` / `deny` / `activateSkill`, impl in the `ShootyGuardService` — point-specific, unavailable ops throw). Passed through via `ScriptRequest.guardApi` to the `VanceScriptApi` constructor. For the tool surface and re-entrancy rule see [shooty.md](shooty.md) §4/§6.

## 8. `vance.settings.*` API surface

Synchronous read-only access to the setting cascade from within the script. The surface is deliberately not writing — settings are written by kits, setting forms or admin REST, not from user scripts.

**Availability.** Only in JavaScript (in-JVM GraalJS).

### 8.1 Methods

```js
const v   = vance.settings.get('mail.pack');                    // String | null
const s   = vance.settings.get('mail.pack', 'fallback');        // String with default
const i   = vance.settings.getInt('mail.maxPerRun', 5);
const l   = vance.settings.getLong('mail.byteLimit', 1048576);
const d   = vance.settings.getDouble('mail.threshold', 0.7);
const b   = vance.settings.getBoolean('mail.dryRun', false);
```

All accessors return the default on "missing / blank / unparseable". For `getBoolean`, `true | 1 | yes | on` (case-insensitive) are read as true, everything else as false.

### 8.2 Cascade

Delegates to `SettingService.getStringValueCascade(tenant, projectId, processId, key)` or the `Boolean` variant. Walk order: **think-process → project → `_tenant`**. The user layer is deliberately left out — see the `SettingService` JavaDoc. Tenant/project/process come from the bound scope, identical to `vance.documents.*` and `vance.llm.*`.

### 8.3 Error semantics

| Trigger | Thrown as |
|---|---|
| Empty key | `ScriptHostException` "vance.settings: key must not be empty" |
| Script without tenant scope | `ScriptHostException` "vance.settings requires a tenant-scoped run" |
| `SettingService` not injected | `vance.settings` is `null` — JS access fails with a TypeError |

### 8.4 Password filter

`SettingService` hides `SettingType.PASSWORD` entries in the cascade lookup. Scripts never see IMAP passwords, API keys etc. via `vance.settings.get(...)` — credentials travel exclusively through `resolver:` templates in tool configs.

### 8.5 Implementation

- **JavaScript:** `ScriptSettingsApi` inner class in `VanceScriptApi`. Constructor path: 9-arg `VanceScriptApi(...)` with `settingService`; all other overloads set `vance.settings = null`. `GraaljsScriptExecutor` injects the Spring bean.

## 9. Cross-refs to other specs

- [cortex.md](cortex.md) §5 ("Run / Validate / Hactar") — the Cortex UI side of the run button.
- [llm-resource-management.md](llm-resource-management.md) — JWT issuance in general.
- [light-llm-service.md](light-llm-service.md) — backend behind `vance.llm.*` (§7); recipe-as-config, schema loop.
- `planning/archive/script-document-api.md` — implementation plan with phase split and architecture discussion, archivable after all phases are through.

## 10. Out of scope (migration path for later)

- **Binary API:** `readBytes` / `writeBytes` plus multipart upload for large files.
- **Cross-project read:** read-only access to the tenant default project for manuals/configs, possibly `vance.documents.tenantRead(path)`.
- **Cortex runs panel:** phase 5 from the planning doc — consumes the label system for the doc-bound runs list.
- **Long-running pod migration:** subprocess in its own worker pod with PVC; the brain URL then has to use service discovery instead of loopback.
