# Vancetope — Agrajag (Tool Health Diagnosis Engine)

> Agrajag checks tools, classifies their errors, writes the health state. In the Adams universe Agrajag is one half of the diagnosis duo "Agrajag & Frankie"; in Vancetope it is the first **service engine** (see [think-engines §7b](think-engines.md)) — an engine that does not live in the user chat, but works asynchronously as a system-driven specialist.
>
> This spec defines the **diagnosis logic**. The state model on which Agrajag writes lies in [tool-availability](tool-availability.md). The service engine pattern that Agrajag concretizes on behalf of future relatives (Frankie, Prak, Agrajag) lies in [think-engines §7b](think-engines.md).

---

## 1. Mission

When a tool call goes wrong, it is not always clear why. Some errors are unambiguous:

- Foot WebSocket disconnected → `client_*` is obviously gone.
- MCP connection close frame → the one MCP tool is gone.
- Tool not in the registry → a real "unknown".

Others are ambiguous:

- A tool answers with `500 Internal Server Error` — server bug? Data problem? Auth expired?
- Sporadic timeouts — network glitch? Rate limit? Server hanging?
- Schema violation in the response — server update? Wrong input? Transitional state?

Agrajag is the specialist for **ambiguous technical symptoms**. Three questions that Agrajag answers:

1. Is the tool really broken — or is it a user-specific problem?
2. If broken: how long probably (short glitch, longer outage, permanent)?
3. Can the user do something themselves (renew a token, another account, clarify permissions)?

Agrajag writes its answers into the tool health document (see [tool-availability §5](tool-availability.md)) and possibly an inbox item to the user.

---

## 2. What Agrajag is not

- **Not a repair tool.** Agrajag diagnoses, but does not repair (no MCP reconnect trigger, no token refresh). Repair is Frankie's job in a later iteration.
- **Not a health cron.** Agrajag does not check periodically by itself. Diagnosis is triggered by concrete tool errors or explicit user requests.
- **Not a tool inventory tracker.** Which tools are available in the project is known by the tool registry. Agrajag works *on* this list.
- **No permission diagnosis in the classical sense.** Permissions are configuration questions, no health issue — Agrajag recognizes them (`USER_PERMISSION` classification), sets a cooldown, but writes **no** health doc status.

---

## 3. Two layers

Agrajag breaks into two clearly separate components with different costs:

```
                         Tool call throws an exception
                                    ↓
                          ┌─────────────────────┐
                          │   AgrajagChecker       │   sync, no LLM
                          │   (Java, in the     │   pattern matching
                          │   ToolDispatcher)   │   cooldown check
                          └──────────┬──────────┘
                                     │
              ┌──────────────────────┼──────────────────────┐
              │                      │                      │
       clearly binary         clearly non-health        ambiguous
              │                      │                      │
   Direct health doc        Reflect to the LLM,        Enqueue in
       (system path)        set cooldown,              Agrajag queue
                           no spawn                            │
                                                            ↓
                                                  ┌──────────────────┐
                                                  │   AgrajagEngine     │   async, LLM
                                                  │   spawn-per-task │   probe + diagnosis
                                                  └────────┬─────────┘
                                                           ↓
                                              Health doc + cooldown
                                              + possibly inbox item
```

Layer 1 (checker) does 80–90 % of the work, for free. Layer 2 (engine) is the expensive LLM specialist for the difficult rest.

---

## 4. AgrajagChecker (sync)

Sits in the error path of the `ToolDispatcher`. Pure Java logic, no LLM call, runs on the lane of the calling engine turn.

### 4.1 Decision tree

```
ToolDispatcher.invoke(...) throws an exception
    ↓
AgrajagChecker.handle(toolName, callerUserId, callerSessionId, exception, response)
    ↓
1. errorSignature = computeSignature(exception, response)
   — typical: "http-403", "http-5xx", "timeout-30s", "connect-refused",
              "schema-violation", "auth-expired-marker"

2. classification = classifyByPattern(errorSignature, exception, response)
   — one of the ToolHealthClassifications, or UNCLEAR

3. cooldown = lookupCooldown(toolName, scope, callerUserId, errorSignature)

4. switch:
   - cooldown active:
       → return the original error to the LLM, no spawn
   - classification ∈ {TECHNICALLY_BROKEN binary-recognizable like BACKEND_UNREACHABLE}:
       → ToolHealthService.markUnavailable(...) direct
       → setCooldown(..., default for the class)
       → return a typed error to the LLM
   - classification ∈ {USER_PERMISSION, USER_INPUT}:
       → setCooldown(..., default for the class)
       → return a typed error to the LLM, NO health doc update
   - classification == UNCLEAR:
       → enqueue an Agrajag order (mind the coalescing key)
       → setCooldown(..., short default ~30s)
       → return the original error to the LLM with the hint "diagnosis pending"
```

### 4.2 Pattern rules — document cascade

The classification rules of the checker are **no hard-coded Java switch**, but lie as YAML in the Vancetope document system and are merged via the normal tenant→project cascade. Thus a tenant admin can adapt rules without touching brain code, and project-specific peculiarities (e.g. "in this project tool X delivers its auth error as 200 with a JSON marker") can be overridden locally.

**Paths in the cascade** (first hit wins — standard Vancetope cascade analogous to [recipes §3](recipes.md)):

```
<project>/_vance/agrajag/error-patterns.yaml         project-specific (rare)
   ↓
_vance/agrajag/error-patterns.yaml                   tenant-wide (standard override point)
   ↓
classpath:vance-defaults/agrajag/error-patterns.yaml bundled, shipped with Vancetope
```

**Format:**

```yaml
# First hit wins — the order is semantic.
patterns:
  - id: http-401-expired-token
    match:
      httpStatus: 401
      bodyContains: ["expired_token", "token_expired"]
    signature: http-401-expired
    classification: USER_SPECIFIC_TECHNICAL
    cooldown: PT24H
    locked: true                              # must not be touched by auto-maintenance
    note: "Refresh token path is tool-specific; manual user hint."

  - id: http-403
    match: { httpStatus: 403 }
    signature: http-403
    classification: USER_PERMISSION
    cooldown: PT24H
    locked: true

  - id: http-429
    match: { httpStatus: 429 }
    signature: http-429
    classification: INTERMITTENT
    cooldown: header:retry-after              # special value: read from response header

  - id: connect-refused
    match:
      exceptionType: ["java.net.ConnectException", "java.net.UnknownHostException"]
    signature: connect-refused
    classification: TECHNICALLY_BROKEN
    healthAction: markUnavailable             # write the health doc directly, do not queue
    cooldown: PT5M
    locked: true

  - id: http-5xx
    match: { httpStatusRange: [500, 599] }
    signature: http-5xx
    classification: UNCLEAR                   # → queue to AgrajagEngine

  - id: socket-timeout
    match: { exceptionType: ["java.net.SocketTimeoutException"] }
    signature: timeout
    classification: UNCLEAR

  # Fallback — if nothing fits
  - id: fallback
    match: {}
    signature: unclassified
    classification: UNCLEAR
    locked: true
```

**Field semantics:**

| Field | Required | Meaning |
|---|---|---|
| `id` | yes | Stable identifier. Unique in the file. Used as the key on the cascade merge (an `id` in a higher layer replaces the entry from a lower layer with the same `id` completely — no field merge). |
| `match` | yes | Selector. Several fields = AND. Allowed: `httpStatus`, `httpStatusRange`, `exceptionType` (array, OR), `bodyContains` (array, OR substring match), `errorCode` (tool result JSON `error.code`). An empty object `{}` = fallback. |
| `signature` | yes | Stable string for the cooldown key. Should be short and speaking. |
| `classification` | yes | One of `ToolHealthClassification` plus `UNCLEAR` (= escalate to AgrajagEngine). |
| `cooldown` | no | ISO 8601 duration or special value `header:<name>`. Default depending on the classification (see [tool-availability §6](tool-availability.md)). |
| `healthAction` | no | `none` (default), `markUnavailable`, `markDegraded`. With `markUnavailable`/`markDegraded` the checker writes directly into the health doc, without a queue hop. |
| `locked` | no | Default `false`. If `true` the rule is not touched by a future auto-maintenance mechanism. Admins can still edit it manually — `locked` is a marker, no ACL. See "learning" below. |
| `note` | no | Audit comment, optionally copied on match into the health doc `note` field. |

**Cascade merge:** at brain boot (or on setting-change hot reload) the effective pattern list is assembled per `(tenantId, projectId)`:

1. Bundled patterns as the basis.
2. The tenant layer replaces bundled entries with the same `id` and appends new entries **before** the bundled fallback.
3. The project layer does the same against the tenant level.

The final order decides which rule matches first. New tenant rules can be prioritized before bundled rules by replacing a known `id` — or additional rules are hung in with their own `id` directly before the `fallback` rule.

**"Locked" concept:** in the current state (no auto-learning) `locked` is pure documentation. As soon as we later build a learning layer (Agrajag observes that a certain 5xx variant was classified 20 times in a row as `TECHNICALLY_BROKEN` → automatically proposes a new pattern rule / adjusts an existing one), it respects the flag: a rule with `locked: true` is neither changed nor removed by the auto-maintenance. Tenant admins set `locked` on rules whose classification they consider final — even if practice data suggests otherwise.

**Default patterns (bundled)** — the following list is the initial set shipped with Vancetope. It mirrors 1:1 into `classpath:vance-defaults/agrajag/error-patterns.yaml`:

| `id` | Match | `signature` | `classification` | `cooldown` | `locked` |
|---|---|---|---|---|---|
| `http-401-expired-token` | HTTP 401 + body marker | `http-401-expired` | `USER_SPECIFIC_TECHNICAL` | 24 h | ✓ |
| `http-401-generic` | HTTP 401 (no marker) | `http-401` | `UNCLEAR` | — | — |
| `http-403` | HTTP 403 | `http-403` | `USER_PERMISSION` | 24 h | ✓ |
| `http-404-endpoint` | HTTP 404 (tool endpoint itself) | `http-404` | `UNCLEAR` | — | — |
| `http-429` | HTTP 429 | `http-429` | `INTERMITTENT` | `header:retry-after` | ✓ |
| `http-5xx` | HTTP 500-599 | `http-5xx` | `UNCLEAR` | — | — |
| `socket-timeout` | `SocketTimeoutException` | `timeout` | `UNCLEAR` | — | — |
| `connect-refused` | `ConnectException` / `UnknownHostException` | `connect-refused` | `TECHNICALLY_BROKEN` (`healthAction: markUnavailable`) | 5 min | ✓ |
| `schema-violation` | Tool result schema faulty | `schema-violation` | `UNCLEAR` | — | — |
| `manual-read-not-found` | `ToolException` + body `"Manual not found"` | `manual-not-found` | `USER_INPUT` | 5 min (default) | ✓ |
| `tool-exception-generic` | `ToolException` without further info | `tool-exception` | `UNCLEAR` | — | — |
| `fallback` | empty `match: {}` | `unclassified` | `UNCLEAR` | — | ✓ |

**Principle — user input errors must not degrade the tool health.** The `manual-read-not-found` pattern is the canonical implementation of the rule: a `ToolException("Manual not found: '<name>'")` arises when the LLM calls `manual_read` with a name that exists neither in the project, nor in the tenant `_vance`, nor in the bundled classpath — typically if an addon manual like `doc-kind-calendar` is referenced, but the addon was not installed. That is no tool failure but a **wrong input from the model**.

Without the explicit pattern the generic `tool-exception-generic` would apply → `UNCLEAR` → a diagnosis worker spawns → the worker executes `tool_probe_as_system(tool='manual_read')` without a `name` parameter → the probe throws *"'name' is required"* → the health doc goes to `TECHNICALLY_BROKEN → DOWN` → `manual_read` is unusable for the rest of the session/project. That is prevented, because `USER_INPUT` neither spawns a diagnosis nor touches the health doc — the model sees the error verbatim and can retry immediately with a corrected name.

**When a new `*-not-found` rule makes sense:** if an existing tool throws a "USER presupposed something existing" error message (typically `scratchpad_get`, `doc_read`, `recipe_describe`, …), and the tool is otherwise technically available. Pattern: `bodyContains: ["…not found"]` + `classification: USER_INPUT` + `signature: <tool>-not-found`. A generic `"not found"` as a match substring would collect all convergence errors — hence one rule of its own per tool with the exact error message of the tool.

**Not via the pattern table, but as a system event** (see §9):
- Foot disconnect → `client_*` at SESSION scope directly `DOWN`.
- MCP connection close frame → MCP tool at PROJECT scope directly `DOWN`.

These events do not come from a failed tool call but from the connection layer and go directly through `ToolHealthService.markUnavailable(...)`, without involving the checker.

### 4.3 What the checker does not do

- No LLM call.
- No probe attempt (no `tool_probe_as_*`).
- No history lookup beyond the cooldown key.
- No inbox items (that is Agrajag's job).

---

## 5. AgrajagEngine (async)

A think engine like all others (see [think-engines](think-engines.md)), but with service topology and a narrower behavioral frame.

### 5.1 Lifecycle

- **Spawn per task.** One Agrajag process per order. No long-lived drain loop.
- **Status path:** `INIT → RUNNING → CLOSED(DONE|STALE)`. No `BLOCKED`, no `PAUSED`, no `SUSPENDED` (Agrajag does not ask back, does not wait).
- **Typical duration:** 1–4 LLM turns (probe loop, see §5.2). With a clear history evaluation possibly a single turn without a probe.
- **Owner:** system session per project (see §7). No user chat sees the process directly.
- **Implementation state:** v0.3.0 — LLM-driven probe loop + deterministic apply path are implemented.

### 5.2 Diagnosis sequence

Per Agrajag spawn a **langchain4j-style tool loop** runs:

1. **Entry snapshot.** The engine loads the order (`engineParams.toolName/scope/scopeId/errorSignature/originatingUserId/note`) plus the narrowest health doc entry incl. history (at most the last `HISTORY_CONTEXT_LIMIT` entries) and active cooldowns.
2. **Prompt build.** The system prompt explains the output contract (§5.3) and describes the probe tools. The user prompt contains the entry snapshot in markdown — failure block + history block + cooldown block.
3. **Tool loop.** Chat call with the probe tools as `toolSpecifications`:
   - **LLM calls a probe tool** → the engine executes via `ContextToolsApi.invoke`, appends a `ToolExecutionResultMessage` to the conversation, calls again.
   - **LLM answers without a tool call** → this answer contains the structured output, step 4.
   - **Iteration limit** (`maxProbes` from `engineParams`, default 3, hard cap 6): if exceeded and the LLM nevertheless produces tool calls, the engine sends a last message "probe-limit reached — summarise now" and fetches a final no-tool turn.
4. **Parse the output.** From the final answer the JSON block is extracted (markdown fence or first/last `{...}`); the string is deserialized via Jackson into `Map<String,Object>`. On non-parseable output: fallback DEGRADED + 15 min recovery + audit note.
5. **Apply deterministically.** Depending on `classification` the engine calls:
   - `TECHNICALLY_BROKEN` / `USER_SPECIFIC_TECHNICAL` → `markUnavailable`
   - `INTERMITTENT` → `markDegraded`
   - `WORKING` → `markAvailable`
   - `USER_PERMISSION` / `USER_INPUT` → **no health doc update** (the cooldown already lay at the checker)
   - `UNCLEAR` → `markDegraded` with fallback recovery if no ETA delivered
   - `cooldownAdjustments[]` → one `setCooldown` call per entry
   - All writes with audit label `agrajag-engine/<processId>`.

The probe tools (§6.1) verify **before the call** that the target tool is `safety: SAFE_PROBE` — write operations never get through.

### 5.2a Why the LLM sees no health write tools

`AgrajagEngine.allowedTools()` contains **only** `tool_probe_as_user`, `tool_probe_as_system`, `tool_health_read`. The write tools (`tool_health_set_*`, `tool_health_clear_cooldown`) are active in the tool manifest, but released via engine role (`tool-health-writer`) for the engine itself — the LLM does not get to see them. Rationale: separates responsibility cleanly. The LLM diagnoses (output schema), the engine acts deterministically. That prevents "half diagnosis" where the LLM calls several `set_*` tools and then nevertheless delivers no final output.

The write tools stay in the registry for (a) future service engines (Frankie, Prak) that need other write paths, (b) admin/REST-driven manual health updates.

### 5.3 Diagnosis output schema

Agrajag produces structured output, not free text. The output is enforced in the recipe as `outputSchema` (analogous to Vogon, see [structured-engine-output](structured-engine-output.md)):

```json
{
  "classification": "TECHNICALLY_BROKEN",
  "scope": "PROJECT",
  "expectedRecoveryAt": "2026-05-23T15:00Z",
  "humanNote": "MCP gateway returns 502 since 14:00; matches earlier incident on 2026-05-19",
  "userActionHint": null,
  "cooldownAdjustments": [
    {"errorSignature": "http-502", "userId": null, "duration": "PT30M"}
  ]
}
```

- `classification`: from the enum (see [tool-availability §3.2](tool-availability.md)).
- `scope`: where the status is written.
- `expectedRecoveryAt`: optional, can be null for "unknown".
- `humanNote`: for `lastDiagnosis.note` + possibly the inbox item text.
- `userActionHint`: non-null for `USER_SPECIFIC_TECHNICAL` — short plain text for the user ("renew the Atlassian token in settings").
- `cooldownAdjustments`: allows Agrajag to set several cooldowns at once (e.g. `http-5xx` 30 min, next to it `timeout-30s` 5 min).

**Output parsing tolerance:** the engine extracts the JSON block from the answer text (markdown fence ` ```json … ``` ` or brace-balanced slice). A `classification` with an unknown value falls back to `UNCLEAR`; an `expectedRecoveryAt` with a non-parseable value becomes `null`. Violations thus lead not to re-prompts, but to fallback behavior — the diagnosis job should be bounded.

A strict schema validation like Jeltz/Vogon (`validatePlanChildren` with re-prompt hint, see [structured-engine-output](structured-engine-output.md) §3) is deliberately not bolted on here — diagnosis output is never user-facing and a tool degraded for 10 minutes is more acceptable than a hanging diagnosis process.

---

## 6. Tools

Agrajag has access to a small set of special tools that are shielded against other engines by engine role. All carry `safety: SAFE_PROBE`.

### 6.1 Probe tools

```yaml
- name: tool_probe_as_user
  description: |
    Probe a tool as a specific user. Read-only — target tool's invocation
    is forced to a safe-probe mode (read-only call signature only).
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-prober]
  params:
    toolName: string
    userId: string                 # null = system / no credentials
    sampleInput: object            # minimal valid input for the tool
  returns:
    success: boolean
    durationMs: int
    statusCode: int|null           # for HTTP-backed tools
    errorSignature: string|null
    rawResponse: string            # truncated, audit only

- name: tool_probe_as_system
  description: |
    Probe a tool with no user credentials (tenant defaults if available).
    Used to distinguish user-specific from generic-technical issues.
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-prober]
  params:
    toolName: string
    sampleInput: object
  returns: <same as above>
```

`tool_probe_as_user` starts the target tool via a special dispatcher path that assumes the probe identity (see identity-credentials). Write operations are blocked at manifest level — only tools with `safety: SAFE_PROBE` or an explicit `read-only-probe-call` marker are allowed.

### 6.2 Health write tools

> **Note:** the write tools are present in the registry and shielded by the engine role `tool-health-writer`, but are **not** exposed by `AgrajagEngine` in the LLM manifest (see §5.2a). They are reserved for (a) future service engines (Frankie, Prak), (b) admin and REST-driven paths.


```yaml
- name: tool_health_set_unavailable
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-health-writer]
  params:
    scope: SESSION|USER|PROJECT|TENANT|GLOBAL
    scopeId: string|null
    toolName: string
    classification: enum            # ToolHealthClassification
    expectedRecoveryAt: instant|null
    note: string

- name: tool_health_set_available
  requiresEngineRoles: [tool-health-writer]
  params: {scope, scopeId, toolName, note}

- name: tool_health_set_cooldown
  requiresEngineRoles: [tool-health-writer]
  params:
    scope, scopeId, toolName,
    errorSignature, userId|null,
    duration, classification, note

- name: tool_health_clear_cooldown
  requiresEngineRoles: [tool-health-writer]
  params: {scope, scopeId, toolName, errorSignature, userId|null}
```

In practice the engine will almost always produce an output via schema instead of calling these tools directly — engine code translates the schema output into the tool calls in a deterministic post step (analogous to Vogon's `postActions`).

### 6.3 History read tool

```yaml
- name: tool_health_read
  description: Read the current health document + history for a tool.
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-health-reader]
  params: {scope, scopeId, toolName}
  returns: <ToolHealthDocument as JSON>
```

With that Agrajag can read the history in the diagnosis turn — "was already broken 5 min ago" becomes concrete.

---

## 7. System session and bootstrap

Agrajag does not live in a user session, but in a **system session per project**:

- One session per `(tenantId, projectId)` with `system: true`, `userId: _system`, `displayName: _agrajag`. Analogous to the scheduler pattern.
- `_system` (`SessionService.SYSTEM_OWNER`) is **no principal**, but the placeholder for "no human owner" — `SessionDocument.userId` is non-null, so the case needs a name. `SessionService.actingUserId(session)` resolves it (only together with `system: true`) to `null`, which the tool path reads as "no user" and maps onto `SecurityContext.SYSTEM`; `UserService` refuses to create an account with this name. Without this resolution Agrajag would run as a user subject without any grant and every probe call would fail at the permission gate. System sessions with a real owner (scheduler `runAs`, hooks) are unaffected and user subjects.
- At bootstrap (brain boot or lazily at the first Agrajag order) the session is created if not yet there.
- The session is `system: true` → hidden in the user session list, no auto-title, no abandoned detection.
- `onIdle: SUSPEND` with a short `idleTimeoutMs` (e.g. 5 min) — an Agrajag session eats no pod resources when there is nothing to do.

**User context threading:** even though the session itself has a system owner, the **Agrajag process** carries the `originatingUserId` from the order. The `ThinkEngineContext` exposes this as "identity for tool probes" — `tool_probe_as_user` with `userId=originatingUserId` then uses these user credentials. If the engine sets `userId=null`, it falls back to tenant defaults. That is the mechanism with which Agrajag can "test with another user".

**Lifecycle position:** the bootstrapping of an Agrajag session is the responsibility of the brain process.

---

## 8. Queue and coalescing

Per project a logical queue for Agrajag orders. In v1 as a persistent sub-collection or as `pendingMessages` on a long-lived Agrajag coordinator process (for simplicity probably the latter — the standard `pendingMessages` mechanism is reused, the coordinator process itself does no diagnosis, but spawns an Agrajag child each time).

### 8.1 Order schema

```json
{
  "serviceType": "agrajag",
  "scope": "PROJECT",
  "scopeId": "essay-pipeline",
  "toolName": "mcp_search",

  "originatingUserId": "alice",
  "originatingSessionId": "sess_abc",
  "originatingProcessId": "proc_xyz",

  "trigger": "tool_call_error",        # or "user_request", "scheduled_recheck"
  "errorSignature": "http-5xx",
  "errorDetail": "...",                # truncated tool result

  "createdAt": "..."
}
```

### 8.2 Coalescing key

`(serviceType, scope, scopeId, toolName, errorSignature, originatingUserId)`

On append: if an order with the same key is already queued → no second entry, optionally merge the `errorDetail` (list of the previous signals, max N).

If the tool health doc has a fresh `lastCheckedAt < N min` for the same classification → the order is not accepted at all, the checker gets "already diagnosed" back directly and reflects the existing state to the LLM.

---

## 9. Trigger sources

Three legitimate ways to create an Agrajag order:

| Trigger | Layer | Who | When |
|---|---|---|---|
| **Tool call error** (most frequent) | `AgrajagChecker` in the dispatcher | every user engine indirectly | on classification `UNCLEAR` |
| **System event** | `ToolHealthService` | lifecycle code | optional, as an audit trail for binary events |
| **User request** | `process_spawn(recipe="agrajag", params={toolName})` from chat or REST | Arthur / direct REST call from the UI button | the user explicitly asks "check whether X works" |

On a user request Agrajag acts as a worker with a response (the parent is the calling engine, or the REST caller waits for the process result). On a tool call error and system event Agrajag is fire-and-forget — the health doc write is the result.

---

## 10. Recipe

```yaml
agrajag:
  engine: agrajag
  description: Tool-health diagnostic service engine.
  category: service                    # UI/list filter marker
  roles: [tool-prober, tool-health-writer, tool-health-reader]

  params:
    model: default:agrajag,default:fast # own alias, otherwise generic fast
    maxProbes: 3                       # hard probe limit per diagnosis
    maxIterations: 3
    aiScope: tenant                    # AI config only from `_tenant`, see below

  outputSchema:
    type: object
    required: [classification, scope, humanNote]
    properties:
      classification: {enum: [...]}
      scope: {enum: [SESSION, USER, PROJECT, TENANT, GLOBAL]}
      expectedRecoveryAt: {type: string, format: date-time, nullable: true}
      humanNote: {type: string, maxLength: 500}
      userActionHint: {type: string, nullable: true, maxLength: 200}
      cooldownAdjustments: {type: array, items: {...}}

  postActions:
    - on: schema-valid-output
      do: writeHealthDoc                # deterministic translator
                                        # outputSchema → tool_health_set_*

  allowedTools:
    - tool_probe_as_user
    - tool_probe_as_system
    - tool_health_read
    # tool_health_set_* implicit via postActions

  promptPrefix: |
    You are Agrajag, a tool-health diagnostic engine. You investigate a single
    tool error report and produce a structured classification.

    Available investigative actions: probe the tool as the originating user,
    probe it as system (no user credentials), or rely on the recent history
    if it is informative.

    Output schema:
      classification: one of TECHNICALLY_BROKEN, USER_SPECIFIC_TECHNICAL,
                      USER_PERMISSION, USER_INPUT, INTERMITTENT, WORKING
      scope:          where the status applies (narrowest fitting scope)
      expectedRecoveryAt: estimate based on the history pattern, or null
      humanNote:      short audit note, ≤ 500 chars
      userActionHint: only for USER_SPECIFIC_TECHNICAL, ≤ 200 chars,
                      addressed to the user (German if user prefers, else English)
      cooldownAdjustments: any additional cooldown entries to set

    Guidelines:
    - Prefer reading history over probing when the same signature appeared
      recently. Pattern of repeated INTERMITTENT in the last hour → suggest
      a longer expectedRecoveryAt.
    - If probe as user fails but probe as system succeeds → USER_SPECIFIC_TECHNICAL.
    - Never call write tools directly — your output schema is the only contract.
    - Never speculate beyond evidence. Unknown is allowed: expectedRecoveryAt=null.
```

**Recipe application:** `AgrajagSpawnerService` passes the error context (`toolName`, `scope`, `scopeId`, `errorSignature`, …) as caller params into `RecipeResolver.applyDefaulting` and spawns with the result — the same way as every other spawn path. The recipe is thereby the source of truth for `model`, `maxProbes` and `aiScope`; without this step the recipe name would be only a label and the engine would fall back to `ai.default.provider`/`ai.default.model`. The process stays lane-serialized in the diagnosed project. If the recipe resolution breaks (a defective project override), there is **no** diagnosis instead of one on undefined config — Agrajag is best-effort anyway.

**AI config is tenant-pinned** (`aiScope: tenant`, see [llm-resource-management.md §3](llm-resource-management.md)). Two reasons: (1) Agrajag's output is control data — it marks tools UNAVAILABLE and sets cooldowns that gate foreign processes, and needs reliable tool calling for that; that must not hang on the experimental model of a project. (2) Model name and endpoint are separate cascade lookups; without pinning a project that overrides only `ai.provider.<instance>.baseUrl` would get the tenant model sent to its own endpoint. Only the AI config is pinned: the tool surface (packs, credentials) and the health document stay project-scoped, otherwise Agrajag would diagnose a different tool inventory than the one that failed.

**The system prompt belongs to the engine** (`AgrajagEngine.SYSTEM_PROMPT`) — the `promptPrefix` above is a design sketch, the bundled recipe deliberately carries none: the engine runs a fixed probe/diagnosis loop with a strict output schema, a recipe prompt would be stored on the process but never read.

---

## 11. Direct user trigger

Two variants:

**Via chat / LLM tool call:**

Arthur (or another user-facing engine) has `process_spawn` in its tool pool. The user says "Ask Agrajag whether Google still works". Arthur calls `process_spawn(recipe="agrajag", params={toolName: "google_search", scope: "PROJECT", scopeId: <currentProject>})`. That spawns an Agrajag process under Arthur (parent = Arthur), Agrajag does its diagnosis, answers via `ParentReport` (see [think-engines §7a](think-engines.md)) back to Arthur, Arthur synthesizes the answer in the chat.

Here Agrajag is in **worker mode** — request-response, the parent waits.

**Via REST:**

```
POST /brain/{tenant}/tools/{toolName}/recheck?scope=PROJECT&scopeId={projectId}
```

UI button "Test connection". The endpoint enqueues an Agrajag order with `trigger=user_request`, polls the health doc after a short timeout, delivers the updated result. Here Agrajag is in **service mode** — fire-and-forget, the caller checks itself.

---

## 12. Generalization — service engine pattern

The pattern introduced here is explicitly not Agrajag-specific. Three further service engines are foreseeable (already named in the Adams universe):

| Engine | Adams | Mission | Roles |
|---|---|---|---|
| **Frankie** | Frankie | Repair — e.g. MCP reconnect, token refresh trigger, cache invalidation | `tool-health-writer`, `repair-actor` |
| **Prak** | Prak | Audit — periodic read scan over tool calls + tool results, anomaly detection | `audit-reader`, `audit-writer` |
| **Agrajag** | Agrajag | Failure tracking — categorizes recurring engine failures, gives diagnosis trends | `audit-reader`, `failure-tracker` |

Common infrastructure that all share (and that Agrajag concretizes):

1. **Order queue** with coalescing over a typed idempotency key.
2. **System session per project** with `system: true`, short idle suspend.
3. **Spawn-per-task** service process with system user owner and possibly user context threading.
4. **Engine roles** as an audience filter for tools.
5. **Structured output schema** instead of a free chat answer.
6. **`category: service` recipe marker** for UI/listing filters.

Implementation of these building blocks happens in the course of the Agrajag phase — Frankie etc. can reuse them as soon as they come.

---

## 13. What this spec does not regulate

- **Probe tool implementation:** how `tool_probe_as_user` internally assumes a user identity — see identity-credentials (user credentials vault, probe identity switch).
- **History retention policy:** default ring buffer size and tenant override — see [tool-availability §10](tool-availability.md).
- **Cron-driven recheck:** deliberately not. Reactivation happens organically via `expectedRecoveryAt` + naive retry by the next real tool call.
- **Frankie / Prak / Agrajag detail specs.** Own specs when the engines are actually built — not to be anticipated.
- **Auto-learning of the pattern rules:** §4.2 foresees a `locked` flag that a future learning system will respect. The learning mechanism itself (when may a new rule be proposed automatically, who confirms it, how is it versioned) is the scope of a later spec of its own — today pattern rules are maintained exclusively by hand.
- **Editor UI for the pattern file:** a web UI for editing `_vance/agrajag/error-patterns.yaml` is not v1. Tenant admins edit the YAML file directly (via the existing document editor in the web UI or via CLI).
- **Cross-pod state sync:** not needed. Tool health lives in Mongo.

---

## 14. Relation to other specs

- [tool-availability](tool-availability.md) — state model on which Agrajag writes.
- [think-engines §7b](think-engines.md) — service engine topology + engine roles concept.
- [structured-engine-output](structured-engine-output.md) — output schema validation, the same mechanics as Vogon.
- [recipes](recipes.md) — `roles:` and `category:` as new recipe fields.
- identity-credentials — user credentials for `tool_probe_as_user`.
- [session-lifecycle §7](session-lifecycle.md) — idle suspend for the system session per project.
- [mcp-tool-routing](mcp-tool-routing.md) — MCP connection lifecycle events trigger a direct system path write.
- [server-tools](server-tools.md) — `safety: SAFE_PROBE` marker in the tool manifest.
