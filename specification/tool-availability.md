# Vancetope — Tool Availability

> A model for the **health state of tools** at runtime: when is a tool usable, when not, for how long, and why. This is the state layer on which the Agrajag service engine (see [agrajag-engine](agrajag-engine.md)) operates. This spec defines exclusively the **data model** and the **write/read paths** — diagnosis logic belongs in agrajag-engine.md.

---

## 1. Three driving problems

Today's tool layer knows only "the tool call worked" vs. "the tool call threw an exception". Three recurring pains arise from that:

1. **Client tools vanish with the client.** If a foot client breaks via WebSocket, `client_file_read` & co. are gone. The LLM keeps calling them and gets `Unknown tool: client_file_read` back — misleading, because the tool is not unknown, but temporarily unreachable.
2. **External services are unreliable.** MCP servers, external HTTP APIs (Jira, Confluence, GitHub) have outages, rate limits, expired tokens. Today every call blows up in the same generic `ToolException` — the LLM cannot distinguish between "wait 30 s and try again" and "the tool has been broken for 2 h, plan without it".
3. **User permission ≠ tool problem.** If user A has no write permission, 403 comes back. That is no tool illness, but a configuration question. It must not contaminate the health state of the tool and must not trigger an expensive LLM-driven diagnosis every time.

This spec defines the state with which all three cases can be mapped cleanly.

---

## 2. Model overview

Three orthogonal axes:

```
Status             OK ⇄ DEGRADED ⇄ DOWN          (whether the tool is usable)
                                ↘
                                  expectedRecoveryAt → automatic RETESTING

Cooldown           one TTL per error signature    (whether we still ask Agrajag)
                   orthogonal to status

Scope              SESSION / USER / PROJECT / TENANT / GLOBAL
                   who is affected
```

**Status** says: can/should the LLM see the tool at all in the next turn.
**Cooldown** says: when a certain error comes, should we diagnose again or does a direct reflect to the LLM suffice.
**Scope** says: does this affect this session, this user, this project, or the whole world.

Status and cooldown are independent. A tool can have `status=OK` *and* at the same time a `cooldown(USER_PERMISSION, 24h)` for user Alice — the LLM gets the tool listed, calls it, the backend answers 403, the tool result flows back, no Agrajag spawn.

---

## 3. Vocabulary: codes and classifications

Two related enums in `vance-api`. The `code` arises directly from the tool dispatch path (synchronous, programmatic). The `classification` is the LLM diagnosis output of the Agrajag engine.

### 3.1 Dispatch codes (`ToolErrorCode`)

| Code | Meaning | Who sets it |
|---|---|---|
| `NOT_REGISTERED` | The tool is in no source of the registry | `ToolDispatcher` directly |
| `BACKEND_UNREACHABLE` | The tool is registered, the backend does not answer / is gone (foot disconnected, MCP connection closed, timeout) | `ClientToolSource` / `McpEndpointTool` |
| `BACKEND_FAILED` | The backend answered, with an error — standard tool exception | `ToolDispatcher` / tool implementation |
| `DISALLOWED` | The tool exists, but recipe/profile excludes it | `ContextToolsApi` (pre-invocation filter) |

### 3.2 Diagnosis classifications (`ToolHealthClassification`)

Agrajag's output. Determines whether and how the health doc entry is updated.

| Classification | Description | Health doc? | Reflected to the caller? |
|---|---|---|---|
| `TECHNICALLY_BROKEN` | The tool is generally down — all users/sessions affected | Yes, `status=DOWN`, scope matching (PROJECT/TENANT/GLOBAL) | Inbox item optional |
| `USER_SPECIFIC_TECHNICAL` | A technical problem only for this user (token expired, account suspended at the external platform) | Yes, `status=DOWN`, **scope=USER** | Inbox item to *that* user |
| `USER_PERMISSION` | The user does not have the right (403/forbidden/scope mismatch) | **No** — no health issue | Set cooldown, pass the original error on to the LLM |
| `USER_INPUT` | The tool works, but the input does not fit (schema mismatch, invalid parameters) | **No** | Set cooldown (short), reflect to the LLM |
| `INTERMITTENT` | Sporadic — sometimes it works, sometimes not | Yes, `status=DEGRADED`, short `expectedRecoveryAt` | optional |
| `WORKING` | The probe worked — the tool is OK | Clears the old DOWN entry | — |

The classification is **the vocabulary between Agrajag and the tool health doc** — it is also what is available in the history array for future diagnoses.

---

## 4. Scope cascade

Tool health is not universal — different tools are affected in different reaches. The lookup follows the cascade from narrow to wide:

```
SESSION   (sessionId, toolName)        foot bind state (client_* tools)
   ↓
USER      (userId,  toolName)          user-specific credentials/token
   ↓
PROJECT   (projectId, toolName)        MCP server, project workspace tools
   ↓
TENANT    (tenantId,  toolName)        tenant-wide auth/quota problems
   ↓
GLOBAL    (toolName)                   "Jira Cloud has an outage" — all tenants
   ↓
default   OK
```

The narrowest existing entry wins. On writing, the writer (system code or Agrajag) chooses the matching scope:

| Tool class | Typical scope for status updates |
|---|---|
| `client_*` (foot, IDE bridge) | SESSION |
| MCP tools | PROJECT |
| External service tools (Jira, GitHub) with user tokens | USER (on token problems) or PROJECT (on service outage) |
| Service outage of a public API | GLOBAL |
| Tenant-wide configured tools | TENANT |

**Cross-scope combinations are allowed.** Example: Jira Cloud has a global outage (`GLOBAL: status=DOWN`) → the LLM sees the tool as unavailable. In addition user Alice already had a cooldown because of 403 earlier (`USER, cooldown(USER_PERMISSION)`). Both entries stay next to each other independently, the manifest render shows the narrower DOWN.

---

## 5. Tool health document

```
Collection: tool_health
Doc key:    (scope, scopeId|null, toolName)
            — unique compound index

{
  scope: SESSION | USER | PROJECT | TENANT | GLOBAL,
  scopeId: <sessionId | userId | projectId | tenantId>,   # null only for GLOBAL
  toolName: "mcp_search",

  status: OK | DEGRADED | DOWN,
  since: 2026-05-23T14:00,                # status set at
  lastCheckedAt: 2026-05-23T14:02,         # last Agrajag probe or success
  expectedRecoveryAt: 2026-05-23T14:30,    # null when not estimated

  lastDiagnosis: {
    classification: TECHNICALLY_BROKEN,
    note: "MCP server returns 502 since 14:00, gateway timeout pattern",
    by: "agrajag-process-id",
    at: 2026-05-23T14:02
  },

  history: [
    {classification, note, by, at, recoveryAt},   # ring buffer, last ~20
    ...
  ],

  cooldowns: [
    {
      errorSignature: "http-403",
      userId: "alice" | null,              # null = scope-wide
      nextSpawnAllowedAt: 2026-05-24T14:00,
      hits: 7,
      lastClassification: USER_PERMISSION,
      lastTriggeredAt: 2026-05-23T14:02
    },
    ...
  ],

  createdAt, updatedAt
}
```

**Indexes:**

```
{ scope: 1, scopeId: 1, toolName: 1 }                          unique
{ scope: 1, scopeId: 1, status: 1 }                            list by status
{ toolName: 1, status: 1 }                                     global tool overview
{ "cooldowns.nextSpawnAllowedAt": 1 }                          sweep-ready
```

**Lifetime:** health docs are never deleted automatically — history is valuable. Hard delete only via the admin API.

---

## 6. Cooldown mechanics

### Key

`(toolName, scope, scopeId, userId?, errorSignature)`

- `errorSignature` is a **stable short string** from the dispatch — typically HTTP status + exception class (e.g. `"http-403"`, `"timeout-30s"`, `"connect-refused"`). Defined by the `AgrajagChecker` from the concrete error.
- `userId` is set only if the cooldown is user-specific (typical for `USER_PERMISSION`). Otherwise null = scope-wide.
- Bob is never stopped by Alice's `USER_PERMISSION` cooldown — the keys differ.

### Default cooldowns by classification

| Classification | Default cooldown | Backoff on repetition |
|---|---|---|
| `USER_PERMISSION` | 24 h | constant (rarely changes) |
| `USER_INPUT` | 5 min | constant |
| `USER_SPECIFIC_TECHNICAL` | 15 min | × 2 up to max 24 h |
| `TECHNICALLY_BROKEN` | coupled to `expectedRecoveryAt` | determined from history via Agrajag |
| `INTERMITTENT` | 30 s | × 4 up to max 2 h |
| `WORKING` | clears all entries | — |

In the coalescing check (Agrajag queue) and in the cooldown check the values from the doc are authoritative — defaults are set only at the first entry.

### Auto-clear on success

Every successful tool call automatically clears:
- the `cooldowns[]` entry with matching `errorSignature` + `userId` (if userId == current user), and
- if `status != OK` and the successful call matches the narrowest matching scope entry → `status=OK`, history push with `WORKING`.

This lets the system correct itself without an active polling cron.

---

## 7. Write paths

| Path | API | What may be written | When |
|---|---|---|---|
| **System code (synchronous)** | `ToolHealthService` (Java) — `markUnavailable(scope, key, code, since)`, `markAvailable(...)`, `markIntermittent(...)` | `status` + history push | Binary events: foot disconnect, MCP connection close, OOM-killed subprocess |
| **AgrajagChecker (sync, no LLM)** | `ToolHealthService.setCooldown(scope, key, signature, classification, duration)` | only `cooldowns[]` | On a clearly classifiable tool error (e.g. `http-403`) — even if no Agrajag spawn takes place |
| **AgrajagEngine (async, LLM)** | Special tools `tool_health_set_unavailable`, `tool_health_set_available`, `tool_health_set_cooldown`, `tool_health_clear` | `status`, `cooldowns[]`, history — everything | After the diagnosis turn |
| **Successful tool call** | Pre-hook in `ToolDispatcher` | Auto-clear `cooldowns[]` entry + possibly `status=OK` | On every successful call |

The LLM-facing tools (Agrajag variant) carry the audience markers from §8 — other engines cannot call them.

---

## 8. Audience: SAFE_PROBE and engine roles

Tool manifests carry two orthogonal markers:

```yaml
ToolManifest:
  name: tool_health_set_unavailable
  safety: SAFE_PROBE                    # non-mutating with respect to the external backend
  requiresEngineRoles: [tool-health-writer]
```

Engine recipes declare their roles:

```yaml
agrajag:
  engine: agrajag
  roles: [tool-health-writer]
  ...
```

The manifest builder filters tools with `requiresEngineRoles` — only engines with a matching role see them. This makes `tool_health_set_unavailable` invisible to Arthur; even if the LLM came up with the idea of calling it, it does not exist in the manifest.

Plus: Agrajag has a hard engine-internal rule — in a probe turn **only** `SAFE_PROBE` tools may be called. `tool_probe_as_user` and `tool_probe_as_system` (see [agrajag-engine §6](agrajag-engine.md)) check in turn whether the target tool is `SAFE_PROBE` or at least read-only-configurable.

The role concept is generic — Frankie (repair) will later have `roles: [tool-health-writer, repair-actor]`, Prak (audit) `roles: [audit-reader]` etc.

---

## 9. Read path: manifest annotation

When building the tool manifest for a concrete turn, the builder runs the cascade per tool:

```
toolHealthLookup(toolName, sessionId, userId, projectId, tenantId)
  → delivers the narrowest matching entry or default OK
```

Per tool entry in the manifest:

- `status == OK`: listed normally, no annotation.
- `status == DEGRADED`: listed with a description suffix ("intermittent — last failure 2 min ago, retry tolerated").
- `status == DOWN`:
  - if `expectedRecoveryAt > now`: **listed with a suffix** ("currently unavailable — expected back at HH:MM"). The tool is visible in the manifest so that the LLM knows *that* it exists. The recipe hint says: do not call, plan without it.
  - if `expectedRecoveryAt <= now`: listed **without** a suffix (status implicitly `RETESTING` — the next call tries it naively, auto-clear on success).
  - if `expectedRecoveryAt == null`: listed with a suffix ("unavailable since HH:MM").

Cooldown entries do **not** flow into the manifest annotation — the LLM should use the tool, it will simply get the backend error reflected without Agrajag being spawned.

---

## 9a. Admin surface

Two REST endpoints under `/brain/{tenant}/admin/` (tenant-`ADMIN`-gated):

| Endpoint | Purpose |
|---|---|
| `GET /tool-health?scope=&scopeId=` | all records of a `(scope, scopeId)` tuple, `activeCooldowns` filtered to those not yet expired |
| `POST /tool-health/clear-cooldown` | deletes **one** cooldown; `scope`/`scopeId`/`toolName`/`errorSignature` are mandatory |

The `errorSignature` is mandatory and not derivable: cooldowns are kept per kind of error (§6), a 404 and a timeout are two entries under the same subject. Whoever wants to clear has to read first.

In addition two views in `insights.html`:

- **Tools** — health column per tool, expandable to the cooldowns. The join goes via the tool name and therefore shows only records for which a tool of the same name exists.
- **Health** — the same records **health-first**, i.e. without a tool join, plus a scope switch (`PROJECT` / `TENANT`). This is the only surface that reaches cooldowns on subjects that are not tools: `centauri:<instance>` (centauri service) and `research:<instance>:<MODALITY>` ([zarniwoop-service](zarniwoop-service.md)) — both write to `PROJECT`. A badge marks the origin (tool / feed source / search provider).

The research tab additionally shows the cooldown of a search instance at the place where the instance stands, including a clear button. For that `ZarniwoopInsightsDto` carries, besides signature and expiry time, also the **subject** (`activeCooldownSubject`) — an instance serves several modalities and each has its own record, the subject cannot be reconstructed from the instance id alone.

Not in v1: resetting the status (`DOWN → OK`) via REST. The gate is the cooldown, not the status — a `DOWN` record without an active cooldown blocks nothing and stays as diagnosis history. Whoever really has to rewrite the status has the Agrajag tools from §7.

---

## 10. What this spec does not regulate

- **Diagnosis logic:** how Agrajag decides into which class an error falls. See [agrajag-engine](agrajag-engine.md).
- **Pattern matching in the checker:** which HTTP statuses / exception classes map to which code. The rule table lies as YAML in the document cascade (`_vance/agrajag/error-patterns.yaml`) and is tenant/project-tunable — see [agrajag-engine §4.2](agrajag-engine.md).
- **Probe tool implementation:** how `tool_probe_as_user` internally assumes a user identity. [agrajag-engine §6](agrajag-engine.md) + identity-credentials.
- **History retention:** the ring buffer size for `history[]` is an engine default, may be tunable per tenant setting.
- **Override of provider gates:** that a search/feed instance can be switched off and on again completely is the business of the respective gate spec, not of the health state. Clearing a cooldown is in §9a.

---

## 11. Relation to other specs

- [agrajag-engine](agrajag-engine.md) — the diagnosis engine that operates on this state. Defines AgrajagChecker (sync) + AgrajagEngine (async) + queue + probe tools.
- [think-engines §7b](think-engines.md) — service engine topology, engine role concept.
- [recipes §6a](recipes.md) — recipe profiles already feed `allowedToolsRemove` today. The health annotation is an additional orthogonal layer over the allow list.
- [mcp-tool-routing](mcp-tool-routing.md) — MCP connection close is a standard trigger for system-path writing (§7).
- identity-credentials — user-specific credentials that Agrajag's `tool_probe_as_user` tool uses.
- [session-lifecycle §8](session-lifecycle.md) — foot disconnect is a standard trigger for `client_*` tools on SESSION scope to DOWN.
