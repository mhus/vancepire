# Vancetope — Server Tools

> A **server tool** is a configurable instance of a tool type that is addressed by engines/recipes via its `name`. Server tool configs live as YAML documents under `server-tools/<name>.yaml` in the DocumentService and are resolved via the standard cascade (`project` → `_tenant` → `classpath:vance-defaults/server-tools/`) — built-in beans lie beneath as an additional fallback layer. Recipes reference tools by `name` or by label selector (`@<label>`).
>
> **Storage refactor (May 2026):** The former Mongo collection path (`server_tools` + `ServerToolDocument` as a persisted entity + `ServerToolBootstrapService`) has been replaced. Implementation state in [`readme/server-tools-config.md`](../readme/server-tools-config.md), migration plan in [`planning/archive/server-tools-to-documents.md`](../planning/archive/server-tools-to-documents.md). Where "Mongo" / "ServerToolDocument" still stands below, that is historical — the active architecture is document-based.
>
> See also: [recipes](recipes.md) | [think-engines](think-engines.md) | [mcp-tool-routing](mcp-tool-routing.md) | [kits](kits.md)

---

## 1. Terms and delimitation

| Term | What it is | Cardinality | Location |
|---|---|---|---|
| **Tool type** | Implementation class with logic (Java code, Spring bean `ToolFactory<T>`). Stateless, knows only the schema of its `parameters`. | few (5-15) | `vance-brain/.../tools/types/` |
| **Built-in tool** | Spring bean that implements `Tool` directly. Code-only, no Mongo persistence, no configuration. (`whoami`, `web_search`, `process_spawn`, …) | many | `vance-brain/.../tools/` |
| **Server tool** | YAML document under `server-tools/<name>.yaml`. Instantiates a tool type with fixed `parameters` configuration. Lazily expanded into a `Tool` object at runtime. | many (10-200) | `DocumentService` cascade (project / `_tenant` / classpath) |
| **Client tool** | `ClientTool` in `vance-foot`. Executed locally, registered with the brain via WebSocket. **Not a topic of this spec** — see [mcp-tool-routing](mcp-tool-routing.md). | n per Foot | `vance-foot/.../tools/` |

**Tool types** are rare and structural — a new type is code work (`McpToolFactory`, `RestToolFactory`, `DocLookupToolFactory`, …). **Server tools** are many and feature-driven — a new server tool instance is configuration, not code.

**Delimitation from built-in tools:** built-in tools like `whoami` or `process_spawn` are not parametric — they have no configuration and no document entry. They stay Spring beans and appear in the cascade below the classpath resource layer as the very last fallback.

---

## 2. Server tool config schema

Server tool configs are YAML documents in the document store, read by the `ServerToolLoader` and parsed into the record `ServerToolConfig`.

```yaml
# documents/server-tools/<name>.yaml
name: my_tool             # optional, must match the file name if set
type: mcp_server          # required, ToolFactory.typeId()
description: "…"          # required
enabled: true             # default true; false stops the cascade
primary: false            # default false
labels: ["external"]      # optional
disabledSubTools: []      # optional (multi-tool packs)
defaultDeferred: false    # default false (multi-tool packs)
parameters:               # type-specific (see §3); lazily validated on lookup
  …
```

**Mandatory fields**: `type`, `description`. `name` results from the file name — if also given in the YAML, it must match (sanity check on write). `parameters` may be empty if the type needs no config.

**Storage**: one `DocumentDocument` per tool, path = `server-tools/<name>.yaml`. Cascade resolution runs via `DocumentService.lookupCascade(tenantId, projectId, path)` with the proven project → `_tenant` → classpath order. Audit fields (`createdAt`/`updatedAt`/`createdBy`) live on the underlying document — the tool config does not carry them twice.

**`name` convention**: lowercase snake_case, as with built-in tools (`web_search`, `doc_how_to_arthur`). The recipe resolver matches case-sensitively.

**Carrier class `ServerToolDocument`**: continues to exist as a parameter type for `ToolFactory.create(...)` — a pure POJO without persistence, with which the loader layer wraps its config into the format expected by factories. Nothing about it is Mongo-relevant any more.

---

## 3. Tool types

A tool type is a Spring bean that implements `ToolFactory`:

```java
public interface ToolFactory {
    /** Stable type identifier — value of ServerToolDocument#type. */
    String typeId();

    /** JSON schema for ServerToolDocument#parameters (for UI/CLI validation). */
    Map<String, Object> parametersSchema();

    /** Creates a configured tool from the document. */
    Tool create(ServerToolDocument doc);
}
```

Built-in types in v1 (proposal, the final catalog is maintained via the implementation orders):

| Type | Purpose | `parameters` |
|---|---|---|
| `doc_lookup` | Expose a document from the document cascade layer as a tool — the LLM can read it without `tool_list` | `{ path: "documents/how_to_arthur.md" }` |
| `mcp` | Tool call to an MCP server (configured server-side, not client-side) | `{ server: "jira", toolName: "search_issues" }` |
| `rest` | Generic REST call with parameter mapping | `{ url, method, headers, bodyTemplate, responseSchema }` |
| `prompt_template` | LLM call with a fixed prompt prefix; an easy-to-create "mini agent" | `{ promptPrefix, model, modelSize }` |
| `scripted` | JavaScript snippet that runs via the sandboxed `GraaljsScriptExecutor`. Inputs are bound as top-level variables, the `vance.*` host object for sibling tool calls is available. See §3.1. | `{ engine, inputs[], source \| scriptPath, timeoutMs }` |

### 3.1 `scripted` — tool with inline JavaScript

A `scripted` tool bundles a small JavaScript body with declared inputs. On call the input values are bound as top-level variables into the script scope, the script runs in the same sandbox profile as the built-in `execute_javascript` tool (no IO, no threading, no native, statement limit + wall-clock timeout). The `vance.*` host API is available — scripts can use `vance.tools.call(name, params)` for sibling tool calls.

**Configuration in `ServerToolDocument#parameters`:**

| Field | Type | Meaning |
|---|---|---|
| `engine` | `string` (default `javascript`) | Reserved for later engines (Python via GraalPy). Currently only `javascript` allowed. |
| `timeoutMs` | `integer` (default `5000`, max `30000`) | Wall-clock timeout per call. |
| `inputs` | `array` (mandatory, may be empty) | List of declared tool inputs. Each entry: `{ name, type, description?, required? }`. The LLM-visible JSON schema of the tool is generated from `inputs`. |
| `source` | `string` | Inline JavaScript source. Exactly one of `source` / `scriptPath` is mandatory. |
| `scriptPath` | `string` | Path of a document (cascade `project → _tenant → classpath`) that contains the script source. Re-read on every call — edits to the document become active without a tool reload. |

**Allowed `inputs[].type` values:** `string`, `number`, `integer`, `boolean`, `object`, `array`. Default `required` is `true` — whoever declares an optional input sets it explicitly. The input name `vance` is reserved (host object).

**Return convention:** the value of the last expression in the script is the tool result. The tool returns `{ value, durationMs }` to the LLM; on a script error `{ error: <ErrorClass>, message }` (analogous to `execute_javascript`).

**Example `tools/add.tool.yaml`:**

```yaml
name: add_numbers
type: scripted
description: Add two numbers and return the sum.
enabled: true
parameters:
  engine: javascript
  timeoutMs: 1000
  inputs:
    - name: a
      type: number
      description: First operand
    - name: b
      type: number
      description: Second operand
  source: |
    a + b
```

**Example with `scriptPath` (separate document editor, syntax highlighting):**

```yaml
# tools/jira_summary.tool.yaml
name: jira_summary
type: scripted
description: Summarise a Jira ticket via the configured 'jira_get_issue' tool.
parameters:
  inputs:
    - name: ticket
      type: string
      description: Jira ticket id, e.g. ABC-123
  scriptPath: scripts/jira_summary.js
```

```javascript
// documents/scripts/jira_summary.js
const issue = vance.tools.call("jira_get_issue", { id: ticket });
({ summary: issue.summary, status: issue.status })
```

**Security note:** `scripted` tools have access to all sibling tools that the spawning process would see via the allow filter — i.e. the same sandbox profile as `execute_javascript`. A malicious kit can thus potentially do a lot via a script tool. **Kit installation is an act of trust** — review the `source` / `scriptPath` content before import as with any configuration from a foreign source.

Tool types are **always code** and not themselves configurable via `ServerToolDocument` — otherwise we go in circles.

---

## 4. Cascade — how a tool name is resolved

`ServerToolService.lookup(tenantId, projectId, name)` runs analogously to `DocumentService.lookupCascade`:

```
1. Project layer:   ServerToolRepository.find(tenantId, projectId, name) — if projectId != "_tenant"
2. _tenant layer:   ServerToolRepository.find(tenantId, "_tenant",   name)
3. Built-in layer:  BuiltInToolRegistry.find(name)   — Spring bean tool
4. Optional.empty()
```

**First hit wins.** Project override beats `_tenant` beats built-in. A disabled document (`enabled=false`) counts as a hit and **breaks the cascade** — i.e. a project can deliberately switch off a system tool by creating a document of the same name with `enabled=false`. If the system tool is to shine through, the project document is deleted instead of disabled.

**`projectId == "_tenant"`**: collapses the first two steps into a single read (consistency with `DocumentService.lookupCascade`).

For listing endpoints (`ServerToolService.listAll(tenantId, projectId)`) the cascade is merged outer-to-inner: built-in → `_tenant` → project. The inner layer overrides the outer **per `name`**, disabled documents are removed from the result.

---

## 5. Override semantics

If a project doc overrides a `_tenant` doc or a built-in of the same `name`:

- **Complete replace, no field merge.** The override document describes the tool completely — otherwise it becomes unclear which fields are currently active. Consistent with the recipe cascade (§3 in [recipes.md](recipes.md)).
- **`primary` is explicit.** It is not inherited from the overridden source in the override — `primary` must be set in the project doc. Default is `false` (tool reachable only via `tool_list`). Whoever wants to make a system primary tool a secondary tool in the project writes `primary=false`.
- **Labels are replaced, not merged.** The override doc carries the complete label list. Whoever wants to keep system labels copies them into the project doc.
- **`type` may change.** A project doc may use a different `type` than the overridden `_tenant` doc — the override is conceptually a new tool with the same name.

---

## 6. Labels and recipe assignment

Recipes reference tools today by name (`allowedToolsAdd: ["web_search"]`). With server tools a second selector form is added:

```yaml
allowedToolsAdd:
  - web_search          # by name (as before)
  - "@web"              # by label — all tools with label `web` from the project lookup
  - "@docs"
allowedToolsRemove:
  - "@destructive"
```

**Convention**: the `@` prefix marks a label selector. `@` is not allowed in tool `name`, so there is no collision.

**Resolver time**: on spawn of a `ThinkProcessDocument`, `RecipeResolver.applyDefaulting` resolves label selectors via `ServerToolService.findByLabel(tenantId, projectId, label)` into concrete tool names. The result is persisted in `ThinkProcessDocument.allowedToolsOverride` as a flat name list — a frozen snapshot, no late re-evaluations.

**Consequence**: if a new tool with the same label is created after the spawn, the running process does not get it. That is intended — reproducibility of a spawn result is more important than live updates. The exception is the worker pool (§15.2): it is no recipe demand, but the release set, and is resolved per turn.

**Built-in tools can carry labels.** The built-in layer of the cascade is read in at boot; a bean can implement `Set<String> labels()` on `Tool` (default method, empty set). Thereby `@web` works even without `web_search` existing as a `ServerToolDocument`.

---

## 7. Integration into the ToolDispatcher

The existing `ToolDispatcher` today aggregates `ServerToolSource` (built-in beans) + `ClientToolSource`. With server tools a third source is added:

```
ToolDispatcher
  ├── ConfiguredToolSource   ← ServerToolDocument (project + _tenant)
  ├── BuiltInToolSource      ← Spring bean tools  (today "ServerToolSource")
  └── ClientToolSource       ← Foot tools via WebSocket
```

**Order of the sources** corresponds to the cascade: `ConfiguredToolSource` first-wins over `BuiltInToolSource`. The dispatcher queries them sequentially.

**The current Spring bean collector** is renamed from `ServerToolSource` → `BuiltInToolSource`, so that the new `ConfiguredToolSource` does not inherit the freed name and stays semantically clear: "configured" = from document, "built-in" = from code.

`ContextToolsApi` (engine whitelist filter) stays unchanged — it continues to see flat tool names from the resolved recipe.

---

## 8. ServerToolService — API

```java
public interface ServerToolService {

    // ────────── Cascade lookup ──────────
    Optional<Tool> lookup(String tenantId, String projectId, String name);
    List<Tool> listAll(String tenantId, String projectId);
    List<Tool> findByLabel(String tenantId, String projectId, String label);

    // ────────── CRUD in the project layer ──────────
    ServerToolDocument create(String tenantId, String projectId, ServerToolDocument doc);
    ServerToolDocument update(String tenantId, String projectId, String name, ServerToolDocument doc);
    void delete(String tenantId, String projectId, String name);

    // ────────── Type registry (read-only) ──────────
    List<ToolFactory> listTypes();
    Optional<ToolFactory> findType(String typeId);
}
```

**Data sovereignty**: `ServerToolService` is the only place that addresses `ServerToolRepository` directly — other services call `ServerToolService` (see CLAUDE.md "data sovereignty"). In particular neither `RecipeResolver` nor the `ToolDispatcher` itself accesses the repository.

**Caching**: none in v1. Lookups are Mongo reads per spawn — the spawn path is not hot enough to justify a cache. If the tool listing on WebSocket connect becomes a bottleneck, a simple per-project LRU will be added.

---

## 9. Bundled defaults

Bundled system tools are no longer mirrored into Mongo at tenant boot. Instead **one YAML per default tool** lies as a classpath resource in the brain JAR:

```
vance-brain/src/main/resources/vance-defaults/server-tools/
   doc_getting_started.yaml
   doc_processes_overview.yaml
   doc_tools_overview.yaml
   …
```

`DocumentService.lookupCascade` pulls in the resource layer entries automatically if neither `_tenant` nor the user project says anything about the same name. Tenant overrides arise as soon as a tenant explicitly writes a `_vance/server-tools/<name>.yaml` — afterwards the tenant YAML wins. Restoring the default = deleting the tenant document.

The former `ServerToolBootstrapService` is gone; there is no tenant seed step any more.

**Hot reload**: not v1. Classpath resources are fixed at brain start. Tenant and project YAMLs are updated directly via `ServerToolRegistry.refreshOne` — no restart needed for that.

---

## 10. Relation to MCP tool routing

[mcp-tool-routing.md](mcp-tool-routing.md) describes when a tool is executed **server-side** vs. **client-side**. Server tools clearly fall into the server bucket: their code runs in the brain. An MCP server that is reachable only locally from the Foot (e.g. the `chrome-devtools` MCP) stays a **client tool** and does not belong in `ServerToolDocument`.

A brain-reachable MCP server with OAuth login (`type: mcp_server`, `auth.type: oauth`) — discovery, self-registration, login scope `user|project|tenant`, logging in from the settings area server tools — stands in mcp-client-oauth.md.

The clean separation:

| Where the logic runs | Where it is configured |
|---|---|
| Brain process (incl. brain-reachable MCP servers) | `ServerToolDocument` (this spec) |
| Foot process (local files, local MCP servers, browser, IDE) | `ClientToolService` in the Foot, registered via WebSocket |

---

## 11. Out of scope (v1)

- **Per-user tools.** Tools are project-scoped, not user-scoped. That covers today's use cases and avoids a fourth cascade layer.
- **Tool versioning.** There is no history doc; updates overwrite in place (`@Version` protects only against concurrent writes). Auditing comes with the general audit system, not here.
- **Per-tool quota / rate limit.** Cross-tool quotas continue to run via `LlmResourceService` and `CredentialService` — not here.
- ~~**UI for tool configuration.**~~ Superseded: the settings area **Server tools** (kind `vance-server-tool`, [settings-panel.md](settings-panel.md) §3.1) edits all types (JSON parameters), MCP servers with a form of their own and login (mcp-client-oauth.md §6), shows inherited tools (tenant, bundled) and overrides them by copy. `ServerToolDocKindHandler` checks the document like the admin REST (loader parse, known type). Tool templates lie in the project/tenant tab next to the kits.
- **Live re-evaluation of label selectors** in running processes (see §6).
- **Per-process tool override.** Today there is `ThinkProcessDocument.allowedToolsOverride` — this spec changes nothing about that. Whoever wants a fixed tool list per process continues to use this mechanism.

---

## 12. Migration of the existing code tools

For the transition the following applies:

1. **All existing Spring bean tools stay built-in** and are resolved via the built-in layer. No forced migration to `ServerToolDocument`.
2. **`ServerToolSource` is renamed to `BuiltInToolSource`** (see §7).
3. **The new `ConfiguredToolSource` + `ServerToolService` + `ServerToolRepository` + `ServerToolDocument` are created in `vance-shared` (document/repository) and `vance-brain` (service, source, factories)** — analogous to the DocumentService split.
4. **`server-tools.yaml` bootstrap** creates the default `_tenant` tools (doc lookups for the `documents/how_to_*.md` resources, possibly preconfigured MCP stubs).
5. **Recipes YAML is not touched** — existing `allowedToolsAdd / allowedToolsRemove` lists work unchanged. Label selectors (`@<label>`) are added additively where sensible.

Time of migration of individual built-in tools to `ServerToolDocument`: only if they actually need to become configurable. No mass migration "because we can".

---

## 13. Discovery surface — how the LLM finds secondary tools

Primary tools stand with their full schema in the manifest every turn; deferred/secondary tools do not. The way to them is three meta tools (`vance-brain/.../tools/builtins/`, all `primary=true`, `read-only`, `contributesPrak=false`) plus a passive prompt block:

| Surface | What it delivers |
|---|---|
| **Discovery block** (passive, no tool) | `ContextToolsApi.discoveryBlockMarkdown()` renders the deferred tools of the allow set **by name, one line per family** (`ToolFamily`), grouped by pack prefix with a `promptHint` per pack; only a family with a single tool additionally carries its `searchHint`. With several hundred tools, a line with a hint per tool cost more than the saved schemas. Names are thus **in the context**, only the schemas are not. |
| **`tool_list(prefix?)`** | Names of **all** callable tools, without descriptions: `inContext` (schema already in the manifest) and `available` (callable, schema on request), plus `packHints` — one usage line per multi-tool pack (`<prefix>__*`). `prefix` filters case-insensitively on name prefix. |
| **`tool_description(names)`** | Description + `paramsSchema` for a **list** of names (max. 25 per call; the overhang lands in `skipped`). Activates deferred tools via `ThinkProcessService.activateDeferredTool` — from the next turn on they stand in the primary manifest (until the decay TTL expires without use). Unknown names come in `unknown`; if no name resolves, it is an error. |
| **`invoke_tool(name, params)`** | Named-call indirection via the bound `ContextToolsApi` — the same allow set / role / profile check as a direct tool call. Unnecessary for the normal case: activation runs via `tool_description`. **No direct call on names not in the manifest (2026-09-12):** endpoints with restricted tool call decoding (observed: GLM-5.3-verda via vLLM) **silently** discard calls on names outside the `tools` array in streaming — the engine sees an empty answer and the turn dies. The prompt block (discovery + demoted) therefore prescribes activate-first: `tool_description(names=[…])`, call as soon as the tool stands in the manifest. On permissive endpoints (Ollama, Anthropic) that costs an extra round trip on first use — deliberately traded against turns that die nowhere. |

### 13.1 Capability floor — `tool_list` + `tool_description` cannot be configured away

`ContextToolsApi.MANDATORY_TOOLS` = `{tool_list, tool_description}`. `classify` forces these two into the primary bucket **after** role gate, profile gate, `allowedToolsRemove` and `allowedToolsDefer` — and adds them to an engine `allowedTools()` that does not list them.

**Why hard:** the two are the way out of a lean manifest. A recipe (or the allow set of a new engine) that takes them away produces no error, but a model that answers "I cannot do that" while the tool stands in the dispatcher. This failure mode is invisible in logs and expensive in trust; the floor costs two small schemas (~150 tokens).

**The floor gives discovery, not access.** Both tools are scoped to `invocableToolNames()` — a narrowly caged Vogon phase with allow set `{doc_write}` sees via `tool_list` exactly `doc_write`, and `tool_description` describes nothing outside this cage (non-invocable names come back as `unknown`; the discovery pair itself stays always describable). The allow set remains the authority on what is callable.

**Deliberately not in the floor:** `invoke_tool` (deferred tools are directly callable → convenience, and its presence tempts models to wrap every call), `how_do_i` (needs recipe + LLM creds, may legitimately be absent), `manual_read` (depends on existing manuals). Extending is a policy decision — `ContextToolsApiClassifyTest` pins the membership, so that it does not silently drift.

Engines may continue to declare the names themselves (Ford, Frankie, Trillian do): `allowedTools()` is also read as a pure declaration — `RecipeResolver` forms `(engineDefault ∪ add) ∖ remove` from it, the Magrathea controller displays it. The floor makes the declaration optional, not wrong.

Complementary, but **no** substitute: `how_do_i` ([how-do-i](how-do-i.md)) answers intent questions semantically (LLM call over manuals + skills + non-primary tool cards). `tool_list` answers the deterministic question "what exists".

**Design decision (2026-08-05).** `tool_list`/`tool_description` have **replaced** `find_tools`/`describe_tool` (no aliases). Rationale:

- **Names instead of substring search.** ~272 statically registered tool names cost ~1.3k tokens — cheaper than the old discovery block with searchHints and complete. The old matcher searched by substring over `name` + `description` and ignored `searchHint` entirely; a tool with a terse description was effectively unfindable. Visible names are filtered better by the model than by a server matcher.
- **Batch instead of N round trips.** A REST pack has 15–20 sub-tools; described individually that is 20 round trips before the LLM can act — in practice that ends in "I cannot do that" instead of in a tool call.
- **Pack hints instead of pack descriptions.** Machine-generated names (`gmail_users_messages_modify` = "mark mail as read") are the one case where the name does not carry the intent. One hint line per pack costs one line instead of one description per sub-tool.

### 13.2 Empty-response detection — the proof for the silent phantom drop

Activate-first (§13) prevents the best-known case. The detection catches what gets through anyway: a model names a tool name **outside** the `tools` array — the call is never decoded, and on drop endpoints the turn dies silently (§13, `invoke_tool`). A wrong tool call is always an error to be fixed; the name itself however **never arrives as data** at the server. The evidence reconstruction therefore runs in the resilient layer, where the complete `ChatRequest` still exists:

1. **Fire point:** both resilient models (sync + streaming) fire after exhaustion of the empty retries the request to the `EmptyResponseDiagnosticSink` — **never** on `finish=LENGTH` (deterministic wall, no evidence), **exactly once** per logical call (fire-once guard in `AiModelService.createChat`, because chained setups nest the layers).
2. **Candidate diff:** the diagnosis (`EmptyResponseDiagnosticService`) tokenizes the conversation text and intersects it with the built-in inventory names and the actually offered `tools` array — a name that stands in the text but was not offered is the phantom candidate. `origin` classifies the origin: `prompt` (recipe/prompt teaches a tool without `allowedToolsAdd`), `user` (user wish outside the surface), `context` (history).
3. **Reporting:** Megadodo **always** gets a WARN line (`llm.diagnostic`, see [megadodo-system](megadodo-system.md) §3.2) — phantom like blank; Fook only for the phantom and through a dedup gate (fook-service §8.1).

Why the diagnosis does not sit in the engine code: the engines see only the empty answer — the request is beyond their interface. The detection belongs where the error becomes visible, not where it is suspected.

## 14. Tool surface budget — endpoint limit and schema tokens

OpenAI-wire endpoints validate the length of the `tools` array **before** the model sees anything. A manifest that is too large comes back as HTTP 400:

```
Invalid 'tools': array too long. Expected an array with maximum length 128,
but got an array with length 163 instead.   (code=array_above_max_length)
```

No tokens consumed, no inference — and every further chain entry behind the same endpoint answers identically. The limit is thereby a property of the **endpoint**, not of the model: a gateway (Cortecs, OpenRouter, vLLM) enforces it for all models it serves.

From that follows a requirement that did not exist before: `primary` was a *set* (everything that was primary fit), now it needs an *order*. And because importance is task-dependent (in the workspace `file_*`/`exec_*` count, in document work `doc_*`), it cannot be fixed statically.
**Desktop session surface:** a desktop session (`?profile=desktop`, Facelift app) registers next to the UI state tools up to **14 additional agent tools** (`client_file_*` ×9, `client_exec_*` ×5, [desktop-agent-tools](desktop-agent-tools.md) §4.1). The family demotion accounts for that: the demotion unit is the first `_` segment, so **one** `client` family — UI state and agent tools are demoted together, never individually. The budget of a desktop session thereby corresponds to a Foot session (the same `client` family block), the limit is not blown by the desktop app.


### 14.1 Where the limit stands

`maxTools` in the model catalog — provider default in `_provider.yaml`, per-model override in the model document:

| Location | Meaning |
|---|---|
| `_vance/model/<instance>/_provider.yaml` → `maxTools: 128` | Default for every model of this instance. Bundled set for `openai`. |
| `_vance/model/<instance>/<slug>.yaml` → `maxTools: 64` | Override for a model. |
| `maxTools: 0` in the model document | Explicitly "this model has no limit" — suppresses the provider default (the same convention as an empty `unsupportedParams` list). |
| Field missing everywhere | No known count limit (Anthropic today); only the token budget (below) applies. |

**The sidecar hangs on the instance name, not on the `wireType`.** `ModelCatalog.providerSpec` looks up `_provider.yaml` under the directory `<instance>`. A gateway instance `cortecs` therefore does **not** inherit the bundled `openai` default — the limit stands in its own `_vance/model/cortecs/_provider.yaml`. That is intended: the number is a property of the endpoint, and a gateway is a different endpoint than OpenAI, even if it speaks the same wire format.

The bundled `cortecs` sidecar sets **no** `maxTools` for the same reason: which limit this gateway enforces is unmeasured. An invented number would silently shrink the tool surface, a missing one lets `ObservedToolLimitRegistry` learn the real limit from the first rejection. The sidecar carries only the `wireType` there (see [llm-resource-management](llm-resource-management.md) §3).

**Never from auto-discovery.** No listing endpoint names the number — it is an API limit, no observation, hence manual layer like pricing.

**Minimum over the chain.** The manifest is built once per turn, the resilient layer afterwards may move to the fallback. `ToolBudgetService` therefore takes `min` over primary + all `fallbackModels`; a budget that knows only the first entry produces a manifest that the fallback has to reject.

**Self-correction on drift.** If an endpoint rejects anyway, `ObservedToolLimitRegistry` learns the number from the error message (per pod, in-memory) and the next turn cuts accordingly. The resilient layer in this case does **not** move the chain on — the same request shape fails identically everywhere — but aborts with a clear message. The permanent correction is `maxTools:` in the catalog; the WARN line says so.

### 14.2 What is trimmed

`ContextToolsApi.classify` ends the bucket decision with a budget stage (`ToolTriage`): if `primary ∪ activated` does not fit into the budget, **whole tool families** move to deferred.

There are two budgets, a family must fit into both:

| Budget | Source | Counts |
|---|---|---|
| Count | `maxTools` of the endpoint (§14.1) minus reserve | Tools in the array |
| Schema tokens | `vance.tools.budget.max-schema-tokens` (default `20000`, `0` = off) | estimated tokens from name, description and parameter schema (4 characters per token) |

The token budget is soft and independent of what the endpoint accepts: with a few hundred tools the schemas alone cost tens of thousands of tokens per call. It also applies without a known `maxTools`, but only for engines that can deal with deferred tools (`ThinkEngine.supportsDeferredTools()`: they name the deferred tools in the prompt and reload the surface after an activation — Arthur, Eddie, Ford, Frankie, Hactar, Marvin, Vogon, Nutrimat). For all others only the count limit of the endpoint applies.

What the token budget does not take out: the floor (§13.1), tools that the engine prompts presuppose (`ToolTriage.ESSENTIAL`: read/write/edit document, `how_do_i`, `manual_read`, `invoke_tool`, process spawn/status, `skill_activate`, `tool_result_read`), and what the recipe names via `allowedToolsKeep`/`allowedToolsAdd`. **Activations** have a quota of their own in the amount of the budget, so that they do not displace what the recipe holds; the most recent activation stays regardless of its size (otherwise the model activates it again and again). A tool that is primary anyway but was requested by the model (`tool_description`) also counts as an activation and can bring back a demoted tool. The count limit applies to all.

**Engine roles take effect on every classification path (fix 2026-10).** Unrestricted engines (`allowedTools()` empty, the Ford default) materialize their base since the fix **before** all special paths from the full dispatcher universe — **role-filtered**. Before, `classify` with empty base + empty filter jumped to an "unrestricted" marker early path, whose per-tool `primary()` fallback (`visibleResolved`, `budgetUnrestricted`) skipped the `requiresEngineRoles` check: every unrestricted engine saw all role-fenced families (`hactar_*`, `wowbagger_*`, `trillian_*`, `cross_process_create`, Agrajag health writers …). Observed live when a Hactar operator called `cross_process_create` (role-fenced on `trillian-user`) and the spawn collapsed for lack of params. The marker early path is removed — materialization today costs one `resolveAll` per turn (map lookups), but in return §7b applies literally: role membership is a property of the engine identity, not of the classification mode. Order — coarse class first, measured demand only within a class:

| Class | Source |
|---|---|
| mandatory | `MANDATORY_TOOLS` (§13.1); never demotable |
| activated | `activatedDeferredTools` of the process — observed task shape instead of prediction |
| `allowedToolsKeep` | Recipe: "important" |
| `allowedToolsAdd` | Recipe: named promotion |
| Built-in | hand-written server tools |
| Pack | `<pack>__<op>` (REST/MCP/IMAP) — come in bulk per connected account |
| `allowedToolsDropFirst` | Recipe: "less important" |

- **Family = demotion unit** (`ToolFamily`): pack prefix before `__`, otherwise the first `_` segment. A half-visible pack is the worst state — the model starts and runs into the wall.
- **A named hint cuts a tool out of its family.** `doc_note_add` in `allowedToolsDropFirst` separates it from `doc_*`, instead of taking the whole family along. An entry may also be a prefix pattern (`doc_*`), to rank a group without 40 names.
- **Order decides membership, not sorting.** The sent array stays alphabetical (`visibleResolved`) — that is the cache prefix stability.
- **Reserve.** `vance.tools.budget.external-reserve` (default 1) keeps the slot free for the engine action tool that is attached to the spec list **outside** the classification (`StructuredActionEngine`) — with 128 classified tools it would otherwise be 129 on the wire. `activation-headroom` is **0**: every path that enlarges the manifest after the classification runs again through the triage — a `tool_description` activation, because `tools()` reclassifies, and `withAdditional` (skill tools), because it readjusts explicitly. A standing cushion would only park capability without a counter-value in the discovery block. `max-activated-tools` (default 40) prevents a long process from filling the manifest with activations.
- **Subsequent extension is readjusted.** `ContextToolsApi.withAdditional` (skill tools) is the only place that enlarges primary *after* the cut. It runs the triage again on the united set and ranks the new tools as "keep" — a skill is explicitly active, so its tools beat what the recipe held in the manifest only as a default. For that the surface carries the budget context (`withBudget`) along.
- **Floor > budget** is a configuration error and throws `ToolBudgetException`, instead of silently cutting off the way out.

### 14.3 Nothing disappears

Demoted tools stay in the allow set, keep their discovery line and are directly callable (auto-activation on the first call). The price of a wrong triage decision is **one round trip, no capability** — which is why the rule may be coarse and explainable. Every demotion is logged (INFO with families + numbers, TRACE with every tool name in demotion order); a silently truncated manifest reads to the model like "does not exist".

**The discovery block is therefore split in two** — and that is no cosmetics, but the condition for §14.2's alphabetical array to be of any use at all:

| Half | Content | Where it is rendered |
|---|---|---|
| `discoveryBlockMarkdown()` | deferred **minus** those demoted this round | in the **static** system prefix, behind the prompt cache marker |
| `demotedDiscoveryBlockMarkdown()` | exactly those demoted this round | in a **dynamic** system message of its own behind the marker |

The membership in the second half follows activation recency and measured demand (§14.4), so it changes **between turns**. If it stood in the cache-anchored prefix, every shift of the ranking would cost a complete re-read of engine prompt + recipe prefix + manual hooks — exactly the property for which the tool array is sorted alphabetically. That was real: the demoted names lay in the static prefix and broke the cache at every turn change.

The second half is **empty in the normal case** (the budget cuts nothing), and its header tells the model explicitly that a call by name works nevertheless — the engine activates the tool on first use.

### 14.4 Measurement data

Two clocks, strictly separated:

- **Activation recency** per process (`activatedDeferredTools`, timestamp) — the strong signal, free, no leaking between users.
- **Cross-session demand** per project **and role** (`tool_usage_stats`, `ToolUsageService`): the key is `(tenantId, projectId, recipeName, toolName)`, where `recipeName` falls back to the engine name if a process carries no recipe. Role-scoped, because demand is role-specific — a coding worker with 153 `file_read` says nothing about what the chat orchestrator in the same project needs; a common pool would let the most diligent worker educate the ranking of all others. Counted are `calls` (successful calls) **and** `discoveryHits` (`tool_description` lookups). Counting only calls would be self-reinforcing — what is demoted is called less often and would stay demoted; the discovery demand stands before the hurdle and is the more honest signal. **Not** counted is the delegated half of a wrapper call (`file_read` → `client_file_read`): that is a mechanical consequence, no second demand — for that `ToolInvocationListener` carries its own `beforeDelegate`/`afterDelegate` hooks, which by default act like the normal ones (progress pings stay) and are silenced only by the counter. A collection of its own, not Micrometer: tool name as a metric tag is borderline over ~340 tools, and Prometheus data cannot be queried from the brain. **Visible** in the insights tab "Tool Usage" (`GET /brain/{tenant}/admin/projects/{project}/insights/tool-usage`) — per role a table with calls, discovery lookups and last use; read-only, because the numbers are a consequence of agent behavior and there is nothing to configure.

  **No retention, and that is a waiver, no omission.** Nothing deletes a row — not even for a `_user_<login>` project whose user is gone. The cardinality is `(tenant × project × recipe × tool)`, both repository queries run over the unique index, so an old row costs storage, not query time; and a row that is never written again stops influencing the ranking by itself, because the ordering is comparative. Above all: there is in the tree **no project delete path**, a TTL here would therefore be the only cleanup rule in a system that otherwise has none. If one comes, trimming this collection belongs in it.

### 14.5 Turn stability of the surface

§14.2 sorts the array alphabetically and §14.3 splits the discovery block — but sorting and block layout alone do not stabilize the token stream: **membership changes bust the prefix**. The OpenAI wire caches implicitly, blockwise over the token stream from position 0 — `tools` array first, then messages. If the beginning deviates, the whole cache is gone, no matter how identical the rest is (measured live against Cortecs: identical prompt → 2048 of 2176 tokens cached; same prompt with ~14 deviating initial tokens → 0). Three rules therefore make the surface turn-stable:

- **Demand ranking freezes per process** (`ToolBudgetService.frozenDemand`): the demand snapshot is pinned per `(tenant, processId, role)` at the process's first surface. Demand counters mutate after every tool call and break only ties *within* a class — but exactly the tie-breaks decide which families the cut demotes. Re-ranking per turn therefore flips the demoted set turn by turn, and every flip shifts alphabetical positions in the array. Live remain: limit (limit learn is a reason to re-freeze), activation recency (growth), the mode filter (plan mode transitions legitimately change the surface). A new process samples fresh — long-lived demand continues to shape new spawns.
- **Pack materialization is declared, not clocked** (`ServerToolRegistry.ResolvedTool`): the materialized pack listing is cached per `(config, user scope)` for 60 s; a materialization error delivers the last good list instead of silently shrinking the surface — the surface is a declaration, no liveness probe. A pack that never materialized drops out as before by fail-open.
- **Drift is measurable** (`llm_traces`): every round trip carries `toolsCount` + `toolsBytes` on the first row of the turn — a constant surface ⇒ constant numbers, drift reads as a change. The verification metric is `cacheReadTokens` in the usage ledger: two consecutive turns of the same process with a stable surface must cache.

Remaining open: health suffixes on tool descriptions (`primaryAsLc4j` + `ToolHealthService`) change schemas mid-process — moving them into the dynamic discovery block is the remaining step to full turn stability (track in `planning/archive/tool-surface-stability.md`, B4).

## 15. Release by label — the worker pool

The worker engines (Ford, Frankie, and whatever inherits from Frankie) are workhorses: they should reach every tool that is suitable for task work. Until 2026-10 every engine carried a name list for that, and a tool outside this list did not exist for the worker — neither in the manifest nor deferred, not even `tool_list` and `tool_description` reached across. Every new tool had to be added in every engine and every recipe. The failure was silent: `setting_get` stood in Ford's list, was missing in Frankie's, and a coding worker therefore decrypted the HIDDEN setting itself from Mongo instead of calling the tool; `execute_javascript` was missing in both.

### 15.1 The decision lies with the tool

Every built-in tool carries **exactly one** release decision as a label (`ToolLabels` in `vance-toolpack`):

| Label | Meaning |
|---|---|
| `worker` | released for workers — the default for task work (documents, kinds, apps, files, exec, scripting, research, media, process spawn) |
| `operator` | deliberately **not** for workers: setup, admin and authoring surfaces — `setting_set`, `vault_secret_*`, `ai_models_discover`, kit lifecycle (`kit_install`/`apply`/`update`/…, reading `kit_list`/`kit_status` stay), hooks, scheduler, events, `tool_template_*`, UI branding, permission tools, `doc_lock_*` (a lock against the AI must not be released by the AI), `doc_purge`, `project_create` |
| `internal` | belongs to an engine and is meaningless outside — Trillian's session/task/user tools, Agrajag's health/probe tools, `hactar_*`/`marvin_*`/`wowbagger_*` (control of *this* process), Frankie's `todo_*`, Arthur's `respond`, Eddie's hub navigation. The own engine reaches them by name in its allow set or via role gate |

**Why on the tool and not on the engine:** whoever writes a tool knows whether it is suitable for workers — the engine does not. With the label it is decided once, where the knowledge lies; engines and recipes consume the set instead of evaluating every tool. That fits the add-on rule: an add-on tool comes to the workers without the core knowing it.

**Why opt-in instead of an open pool:** an open default ("everything except…") would silently pass every new admin/creator tool on to every worker. The release is a deliberate statement by the author.

**The decision is mandatory.** `ToolReleaseDecisionTest` (in the dev bundle `vance-brain-community`, the only module with brain and all add-ons on one classpath) scans all `@Component` tools and demands exactly one of the three labels. A new tool without a decision breaks the build — it can neither silently stay invisible nor silently slip through. Factory tools from operator configuration (MCP/REST packs, SMTP/IMAP, scripted, doc-lookup) carry the configured labels and are not in scope; an operator releases a pack tool for workers by giving it the label `worker`.

The label is **no permission**: every call is still checked against the grants of the caller. It only says whether the tool appears on a worker's surface.

**Label vocabulary.** Next to the release decision tools carry **effect labels** (`read-only`, `write`, `executive`, `side-effect` — `read-only` additionally determines `Tool.safety()`) and **family/domain labels** (`document`, `calendar`, `gtd`, `settings`, …). The labels that runtime code selects on stand as constants in `ToolLabels`. Unified in the cleanup of 2026-10: `read` → `read-only` (tools that create a file — `scribble_ocr`, Scribble PDF export — became `write`), `documents` → `document`; the audience label `eddie` (172 tools, evaluated by nobody) is removed — there is exactly one audience concept, the release decision. `prakLabels()` is a vocabulary of its own (domains for Prak insights) and unaffected by this.

**Selectors must hit.** `RecipeLabelSelectorTest` (also `vance-brain-community`) checks that every `"@label"` selector in a bundled recipe hits at least one built-in tool — otherwise an unknown selector silently expands to nothing, and a typo or a renamed label would unnoticedly disable an `allowedToolsRemove`. Excepted are labels that exist only at runtime: `browser` (Foot packs) and `mail` (SMTP/IMAP from operator configuration).

### 15.2 Core and pool

An engine declares two things:

- **`allowedTools()` — the core.** The manifest: the tools that a worker needs in most tasks (`WorkerEngineTools.CORE`, Ford and Frankie share it; Frankie adds `todo_*`). Small on purpose — until 2026-06-21 Ford ran unrestricted, and the full catalog in the manifest made models of the Gemini Flash class lose focus.
- **`toolPoolLabels()` — the pool.** For the workers `{worker}`. Every tool with one of these labels enters the surface **per turn**, as **deferred** (name in the discovery block, schema on demand via `tool_description`). Role gate, profile gate and `allowedToolsRemove` (also by label, e.g. `"@side-effect"`) apply to pool tools just the same; an `allowedToolsAdd` entry that names a pool tool pulls it into the manifest.

**Activation takes effect in the running turn.** After a tool batch with `tool_description` (`ContextToolsApi.activatesTools`) the engine re-reads its surface, so the activated tool stands in the manifest in the next round. This applies to Ford, Frankie, Wowbagger, `AbstractEngineSessionLoop` and the Nutrimat natures. Ford, Frankie and Nutrimat also name the deferred tools in the prompt (§14.3).

Mechanics: after the base, `ContextToolsApi.classify` takes up the labeled tools of the dispatcher (before the `add` intake, so that `add` on a pool tool means "pull up") and classifies them deferred. Empty labels or an unrestricted (empty) base make the pool a no-op.

**Per turn, not at spawn.** Unlike the label selectors of a recipe (§6, frozen snapshot) the pool is resolved on every turn. The snapshot serves the reproducibility of what a recipe *demands*; the pool on the other hand describes what is *released* — a tool released later also reaches running processes, and processes with an old frozen allow set get it too. For turn stability (§14.5) the pool membership changes only when tools or labels change, i.e. with a deploy or a pack configuration.

### 15.3 Switching the pool off or opening it

Engine param `toolPool: false` switches the pool off for a process. Two spawn paths set it, because they deliberately narrow the worker and the pool would otherwise give back what was removed per turn:

- **Zaphod heads** (`ZaphodEngine.withoutToolPool`) — without the orchestration family (`process_spawn`, `process_steer`, `process_stop`, …).
- **Magrathea `agent_task`** (`AgentTaskExecutor`) — without `process_spawn`, so that the step stays the whole step.

A recipe sets it if a worker should deliberately stay lean (small model, narrowly cut task). Only an explicit `false` switches off.

**`toolPool: all`** opens the pool for generalist workers to almost every dispatchable tool, connected services (connector packs) included. Set bundled in the recipes `ford`, `default` and `frankie`. **Only a recipe can set it:** a spawner parameter `toolPool=all` that the recipe does not declare itself is discarded by the `RecipeResolver` (WARN). All pool tools are deferred; role gate, profile gate and `allowedToolsRemove` continue to apply, and the permission check per call remains. The value only takes effect for engines with non-empty `toolPoolLabels()`.

Excepted (`WorkerEngineTools.excludedFromFullPool`), unless a tool explicitly carries the label `worker`, are:

- the destructive and lifecycle operations in `NEVER_FROM_FULL_POOL` (among others `doc_delete`, `doc_purge`, `doc_restore`, `kit_install`, `rag_delete`) and every tool with the label `destructive`;
- the administration of the installation: families `account_`, `team_`, `role_`, `setting_`, `vault_`, `scheduler_`, `hook_`, `event_`, `project_`, `kit_`, `tool_template_`, `doc_lock_` and `git_log` — an unattended worker reading foreign content should not be one injected instruction away from changing rights, secrets or locks. Their **reading** tools (label `read-only`) stay reachable.

## 16. Egress guard — targets from tenant config

Every connection whose target a tenant determines (pack URL, source document, mount, vault binding, provider base URL, kit source) runs via the `SsrfGuard` (`vance-shared`, `de.mhus.vance.shared.net`). A script has no network of its own — it reaches the network only via tools —, therefore the check sits at the tools and applies to LLM and script calls alike.

### 16.1 One address rule

`PublicAddresses.isPublic(InetAddress)` is the only definition of "globally reachable unicast address": IPv4 as a deny list of the special ranges (RFC 6890 ff. — private, loopback, link-local incl. `169.254.169.254`, CGNAT `100.64/10`, `0/8`, benchmark `198.18/15`, documentation nets, multicast, reserved), IPv6 as an allow list `2000::/3` minus 6to4, Teredo/`2001::/23` and documentation prefixes — NAT64, IPv4-mapped/-compatible, ULA, link-local thereby fall out. The rule is pure (no configuration); `ClientAddresses` also classifies client IPs with it.

`SsrfGuard.assertAllowed(URI)` allows only `http(s)` and checks **every** resolved address of the host against three layers.

### 16.2 Three layers

The operator does not know what a customer wants to reach — they know what they must **not** let be reached. Therefore a deny list, no allow list.

1. **Always blocked**, not configurable: loopback (the brain itself including management port), link-local incl. `169.254.169.254` (cloud metadata), unspecified address, multicast, broadcast.
2. **Operator deny list** `vance.net.ssrf.denied`: comma-separated CIDR ranges (`10.42.0.0/16`, `fd00::/8`; a bare IP = one address) or host names (exact, case-insensitive). Here stand cluster nets, database hosts, nodes. Applies in both modes. Only ranges really protect — a host name is bypassed as soon as someone writes the IP.
3. **Private networks** `vance.net.ssrf.private-networks`: `deny` (default) — only globally reachable addresses (§16.1); `allow` — also RFC 1918, CGNAT, ULA. `allow` is for installations in which the customer's network is a legitimate target (LAN Ollama, Infisical on-prem, internal MCP servers); then the deny list belongs with it. `allow` with an empty deny list logs a warning at start.

IPv6 forms with an embedded IPv4 address (IPv4-mapped, IPv4-compatible, NAT64, 6to4) are also checked with the embedded address against layers 1 and 2 — `::ffff:169.254.169.254` does not get past that.

`vance.net.ssrf.allow-private` remains a pure dev/test emergency hatch: it lifts **all** layers (for `localhost` in development). Never in production.

Everything operator config, never a tenant setting.

### 16.3 Where the guard sits

- **`SsrfGuard.guard(HttpClient, followRedirects)`** — an `HttpClient` that checks every request **and every redirect hop**. The delegate must have `Redirect.NEVER`; with `followRedirects` the wrapper follows `GET`/`HEAD` redirects itself. On a hop to a **different origin** (scheme/host/port) no credentials go along — only uncritical headers are taken over (see `GuardedHttpClient`). Used by: Jaglan, Centauri and Zarniwoop protocols (all `baseUrl`s are overridable per source), kit library/ode loaders, `InfisicalClient`, REST and MCP HTTP packs and the OAuth providers (via the decorator of `PackHttpClient` — `vance-toolpack` itself does not know the guard, the Foot passes no decorator).
- **AI providers:** the tenant base URL (`ai.provider.<instance>.baseUrl`, `ai.embedding.baseUrl`) is checked on reading (`ChatBehaviorBuilder.resolveBaseUrl`, `ModelDiscoveryService`, `RagService`). The boot default URL (`vance.ai.<provider>.base-url`) is operator config and may be local. The JDK client of langchain4j follows no redirects; the listing client neither.
- **Kit URLs** (`KitSourceUrlPolicy`): remotes only `http(s)` and through the guard; local folders (`file:`, absolute path — reading on loading, **writing** on export) only with `vance.kit.allow-local-sources` (default `true` for single-tenant/dev; a shared pod switches it off). `ssh://`, `git@`, `git://` and relative paths are rejected.

### 16.4 Known remainders

- **DNS rebinding** between check and connect is not closed (the JDK client resolves anew on connect). The hard answer is network level (NetworkPolicy/egress proxy).
- **JGit follows HTTP redirects itself** — for kit remotes only the start URL is checked.
- Clients with a **fixed** foreign host (Gravatar, geocoding, OpenRouter audio/image, store, TeX service, YouTube oEmbed) and **cluster-internal** clients deliberately run without a guard.

## 17. Git credentials tools

`git_login` and `git_logout` (`deferred`, non-primary, label `operator`) manage the git login of a host, without
a token passing through a tool parameter or a tool answer: the parameters are only `host` and `user`, the
setting key `credential.git.<user>@<host>` is firmly derived from them. Behavior, gates and the blocked
namespace `credential.*`: [vault-access §7.1](vault-access.md). Checkout tools (`runner_root_create`,
`python_create`, `node_create`, Damogran `git:`) know no credential argument any more, only `public`.
