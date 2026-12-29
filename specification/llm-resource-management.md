# Vancetope — LLM Resource Management

> Defines how LLM access is managed: providers, keys, quotas, routing.
> Core principle: every LLM call runs under an account. Credentials and quotas can be defined at every scope level.
> See also: identity-credentials | [architecture-scopes-clients](architecture-scopes-clients.md) | [mcp-tool-routing](mcp-tool-routing.md)

---

## 1. The Problem

The Brain makes LLM calls. But:
- Different accounts have different provider access
- Different projects can have budgets of their own (e.g. a research grant)
- Some accounts have no key of their own at all (they use a project, team or tenant key)
- For every call the Brain has to instantiate the right provider with the right key
- Token consumption must be trackable per account AND per project

---

## 2. LLM Configuration at Every Scope Level

LLM providers, keys and quotas can be defined at **every level**:

> **Quotas are implemented as cost budgets — §5a.** The `quota:` blocks of this early sketch (tokens, account/team level) do not exist in that form: what is limited is money, on tenant and project, via the settings `ai.llm.budget.*`. The YAML examples below show only providers and preferences.

| Level | Example | Use case |
|-------|---------|----------|
| **Account** | Wile's personal Claude key | Personal use |
| **Project** | A research project has 5M tokens/month from a grant | Budget per project |
| **Team** | The NLP team has a shared Anthropic key | Shared access |
| **Tenant** | Company-wide Google AI key | Default for everyone |
| **Local** | Ollama on the server | Free fallback |

### LLM config on the account

```yaml
account:
  id: acc_mike
  llm_config:
    providers:
      - provider: anthropic
        model: claude-sonnet-4
        api_key_ref: cred_mike_anthropic
        priority: 1
      - provider: google
        model: gemini-2.5-pro
        api_key_ref: cred_mike_google
        priority: 2
    preferences:
      default_model: claude-sonnet-4
      planning_model: claude-sonnet-4
      execution_model: claude-sonnet-4
      light_model: gemini-2.5-flash
```

### LLM config on the project

```yaml
project:
  id: proj_transformer_review
  llm_config:
    providers:
      - provider: anthropic
        model: claude-sonnet-4
        api_key_ref: cred_proj_grant_anthropic   # key from the research grant
        priority: 1
    preferences:
      planning_model: claude-sonnet-4
      execution_model: claude-sonnet-4
      light_model: gemini-2.5-flash               # falls back to account/team/tenant
```

### LLM config on the team

```yaml
team:
  id: team_nlp_research
  llm_config:
    providers:
      - provider: anthropic
        api_key_ref: cred_team_anthropic           # team key
```

### LLM config on the tenant

```yaml
tenant:
  id: tenant_acme
  llm_config:
    providers:
      - provider: google
        model: gemini-2.5-pro
        api_key_ref: cred_tenant_google            # company key
        priority: 10
      - provider: local_ollama
        model: llama-3.3-70b
        endpoint: http://localhost:11434
        api_key: null
        priority: 99                                # last fallback
```

---

## 3. Provider Resolution Cascade

```
Account → Project → Team → Tenant → Local LLM → Error
```

When the Brain wants to make an LLM call:

```
1. The session has an account (acc_mike) + a project (proj_transformer_review)

2. Which model do we need?
   → purpose (planning/execution/light) → determine the model

3. Find provider + key (cascade):
   a. Does the account have a provider for this model?      → use the account key
   b. Does the project have a provider for this model?      → use the project key
   c. Does the team have a provider for this model?         → use the team key
   d. Does the tenant have a provider for this model?       → use the tenant key
   e. Can the local LLM serve this model (or an equivalent)? → use local
   f. Nothing? → task failed

4. Check the cost budget (§5a) — before every attempt on the wire:
   → Does the project budget have headroom?   (consumption of this project)
   → Does the tenant budget have headroom?    (consumption of the whole tenant)
   → ALL that are set must have headroom. One exhausted = call rejected.
   → Exempt: zero-rate/unpriced models, _compaction, _triage.

5. Execute the call, book the cost into the ledger (§9)
```

### Model alias resolution

Before the provider cascade applies, it has to be clear *which* concrete model is meant at all. Recipes (see `recipes.md`) and engine defaults typically reference **aliases** instead of direct provider model strings — so that the same configuration works on every tenant, regardless of which provider keys it has.

Implemented in `AiModelResolver` (vance-brain). Format: `<prefix>:<rest>`.

```
input := <prefix>:<rest>

  prefix is a known protocol (ProviderType: gemini, anthropic, local, …)
    → use DIRECTLY: (prefix, rest) as (provider, model)

  setting `ai.alias.<prefix>.<rest>` is set
    → resolve RECURSIVELY with the resolved value
       (cycle detection + depth limit 8)

  prefix == "default" and no alias configured
    → fallback: (ai.default.provider, ai.default.model)

  otherwise
    → UnknownModelException
```

The resolver is **modality-neutral**: it binds names to protocols and does not ask whether an adapter exists. Chat, audio and image each keep an adapter registry of their own and reject at dispatch whatever they cannot serve (`AiModelService.createChat` names the missing adapter). If the resolver demanded a *chat* adapter, `local:` (offline Whisper) and `systemone:` would be unresolvable for every modality — `default:stt → local:faster-whisper-small` failed for exactly that reason.

The `default:` namespace has the safety-net fallback: as long as a tenant has configured `ai.default.provider` + `ai.default.model`, bundled recipes such as `default:fast` and `default:analyze` work without further setup steps.

**Example settings for a tenant with a multi-provider setup:**

```yaml
acme:
  ai.default.provider:        { type: STRING, value: gemini }
  ai.default.model:           { type: STRING, value: gemini-2.5-flash }

  ai.alias.default.fast:      { type: STRING, value: gemini:gemini-2.5-flash }
  # chat = interactive chat surfaces (Arthur/Eddie/Discuss recipes):
  # the highest turn volume in the system — deliberately controllable
  # independently of the analyze tier. Unset = the recipes fall back to analyze.
  ai.alias.default.chat:      { type: STRING, value: anthropic:claude-haiku-4-5 }
  ai.alias.default.analyze:   { type: STRING, value: anthropic:claude-sonnet-4-5 }
  ai.alias.default.deep:      { type: STRING, value: anthropic:claude-opus-4 }
  ai.alias.default.web:       { type: STRING, value: gemini:gemini-2.5-pro }
  ai.alias.default.code:      { type: STRING, value: anthropic:claude-sonnet-4-5 }

  # Optional: fill-in-the-middle completion for follow-up (edit mode).
  # Unset = chat path; if set, the model must have a `fimTemplate`
  # (model-quirks.yaml / per-model YAML), otherwise fail-closed.
  # See follow-up.md §5.
  ai.alias.default.fim:       { type: STRING, value: lmstudio:qwen3-coder-30b }
```

**How the mechanism sits relative to the §3 cascade:** the alias resolver runs *before* provider resolution. First the logical model label (e.g. `default:analyze`) is resolved to a concrete `(provider, model)`, then §3 looks for the matching key in the account/project/team/tenant cascade. Aliases and the quota cascade are orthogonal concepts: the alias decides *which model*, the cascade decides *whose key*.

**Model size as a tier hint:** `ai-models.yaml` additionally declares `size: SMALL|LARGE` per model. This is used for recipe prompt variant selection (see `recipes.md` §5.1). Aliases do not change the classification — the tier information always comes from the *resolved* model.

#### Comma cascade over several specs

The input of a model spec can be a **list**, separated by commas. The first element that is *configured* wins. Example in a recipe:

```yaml
params:
  model: default:arthur,default:chat,default:analyze
```

Reads as a **degradation ladder**, first *configured* element wins: "take the engine-specific `default:arthur` if the tenant defined it — otherwise the surface tier `default:chat` — otherwise the strong `default:analyze` — otherwise (last element) the tenant safety net `ai.default.*`".

**The `chat` rung:** `ai.alias.default.chat` is the canonical tier for **interactive chat surfaces** — the recipes `arthur`, `eddie` and `discuss` carry the ladder `default:<engine>,default:chat,default:analyze`. Reason: the main chat is the surface with the highest turn volume in the system, and many turns are mini-turns; which model they deserve is a different question from "strongest reasoning". Worker and internal recipes (ford, LightLlm, judges, Trillian loops) stay on `analyze` — those are work turns, not conversation. The `analyze` rung **before** the safety net keeps the migration neutral: tenants that do not set `chat` behave exactly as before.

**Backward compatibility:** a single element (no comma) behaves identically to today — `default:chat` is syntactically a 1-element cascade.

**Resolution per element** (same rule set as above, but with different miss semantics):

- Element is a direct `<provider>:<model>` → wins immediately.
- Element is a named provider instance (`ai.provider.<prefix>.type` set **or** `_vance/model/<prefix>/_provider.yaml` declares `wireType`) → wins immediately.
- Element is an alias and `ai.alias.<prefix>.<rest>` is configured → recursively with the resolved value (which may itself be a cascade).
- Element is **not** configured → *not* the `default:` safety-net fallback as elsewhere, but a jump to the next cascade element.

**Last-resort fallback only at the end:** the **last** element of the cascade still falls back to the `default:` safety-net rule (`ai.default.provider` / `ai.default.model`). So `default:arthur,default:chat,default:analyze` lands at the tenant default in the worst case (no alias of the ladder configured) — it does not throw.

**Cascade also in alias values:** the comma cascade applies wherever a spec string is resolved — including the *target* of an alias. `ai.alias.default.chat = anthropic:claude-haiku-4-5,openai:gpt-4o-mini` is valid and acts as a two-step cascade from the alias target on. Cycle detection works per cascade element with its own `seen` set; the depth limit (`MAX_DEPTH=8`) applies unchanged.

**When the cascade moves on:** today **exclusively on a missing definition** (no direct provider match, no instance type, no alias setting). **Runtime errors** (provider down, quota exhausted, model disabled) do *not* abort the cascade and fail hard as before. Disable logic will later move into **the same** resolver method, so that all cascade consumers benefit automatically — without an API change.

**Delimitation from `params.fallbackModels`:** `fallbackModels` (`ChatBehaviorBuilder`) is a **runtime fallback chain** on provider level — the primary model is actually called, and only on quota/provider failure does the chain move on. The comma cascade is a **setup-time cascade** on alias-definition level — it picks the first *configured* model *before* the first API call. Both mechanisms are orthogonal and combinable: an entry in `fallbackModels` may itself be a comma cascade.

**Example settings + recipe:**

```yaml
# Tenant settings (acme)
ai.alias.default.arthur:  { type: STRING, value: anthropic:claude-opus-4 }
ai.alias.default.chat:    { type: STRING, value: gemini:gemini-2.5-flash }
```

```yaml
# Recipe arthur (bundled)
arthur:
  engine: arthur
  params:
    model: default:arthur,default:chat,default:analyze
```

Tenant `acme` has configured `default:arthur` → the arthur recipe uses `claude-opus-4`. Another tenant without `default:arthur` but with `default:chat` → `gemini-2.5-flash`; with neither but with `default:analyze` → `claude-sonnet-4-5`; with none of the three → `ai.default.*`. Nobody has to create empty alias entries just for the engine defaulting mechanism, and the degradation ladder decides only over *configured* rungs — the order in the recipe is the weighted preference.

**Whitespace and empty elements:** whitespace around comma separators is trimmed (`a , b` ≡ `a,b`). Empty elements (`a,,b`) are skipped.

**Model metadata — catalog storage:** model metadata (context window, default max output, `size`, `capabilities`, `stripThinkTags`, pricing) is not kept in a monolithic file but lives as **a document of its own per model** under two parallel paths: `_vance/model/<provider>/<slug>.yaml` (operator-managed) and `_vance/model-auto/<provider>/<slug>.yaml` (discovery-service-managed). Storage, cascade, cache strategy and discovery service are described in §3a.

---

### Named provider instances

The left part of a model spec (`<prefix>:<model>`) is semantically a **provider instance**, not necessarily the protocol type. Default: instance name == `ProviderType.wireName()` (`openai`, `anthropic`, …) — so all existing specs and settings stay valid unchanged.

Tenants can define additional **named instances**, e.g. to use several OpenAI-compatible endpoints (real OpenAI, DeepSeek direct, OpenRouter, local vLLM) in parallel — each with its own `apiKey` and `baseUrl`, but the same wire protocol:

```yaml
acme:
  # Standard instance "openai" → real OpenAI
  ai.provider.openai.apiKey:           { type: PASSWORD, value: sk-... }

  # Additional instance "deepseek-direct" → OpenAI wire, but DeepSeek endpoint
  ai.provider.deepseek-direct.type:    { type: STRING,   value: openai }
  ai.provider.deepseek-direct.baseUrl: { type: STRING,   value: https://api.deepseek.com/v1 }
  ai.provider.deepseek-direct.apiKey:  { type: PASSWORD, value: sk-... }

  # Alias references the instance directly
  ai.alias.default.analyze:            { type: STRING,   value: deepseek-direct:deepseek-v4-flash }
```

**Resolution order** in `AiModelResolver` (extended):

```
input := <prefix>:<rest>

  prefix ∈ ProviderType.wireName() (openai, anthropic, …)
    → (protocolType=prefix, instance=prefix, model=rest)

  setting `ai.provider.<prefix>.type` is set
    → instance recognized; (protocolType=<value>, instance=prefix, model=rest)
       unknown type wireName → UnknownModelException

  document `_vance/model/<prefix>/_provider.yaml` declares `wireType`
    → instance recognized; (protocolType=<wireType>, instance=prefix, model=rest)
       unknown wireType → UnknownModelException (names the document)

  setting `ai.alias.<prefix>.<rest>` is set
    → resolve recursively with the resolved value

  prefix == "default" and no alias
    → fallback (ai.default.provider, ai.default.model)

  otherwise
    → UnknownModelException
```

**What the instance selects:**
- **`AiChatConfig.providerInstance`** decides under which path `ai.provider.<instance>.{apiKey,baseUrl}` is read.
- **`ModelCatalog`** indexes its YAML sections by instance name. A named instance carries its own metadata section:
  ```yaml
  deepseek-direct:
    deepseek-v4-flash:
      contextWindowTokens: 1048576
      size: SMALL
  ```
- **`AiChatConfig.providerType`** continues to supply the protocol for adapter dispatch in `AiModelService` (which `AiModelProvider` bean builds the chat).

**What the instance does not change:** the wire model name that goes to the API (the `rest` part). Whoever wants to use the same model designation with different metadata configs creates two instances with the same `type`, which differ per instance under `_vance/model/<instance>/<modelName>.yaml` (see §3a).

#### Protocol from the catalog: `_provider.yaml` → `wireType`

The protocol may also be declared by the **provider sidecar** instead of by a setting: `_vance/model/<instance>/_provider.yaml` with `wireType: openai`. Both ways bind the same thing; the **setting wins** where it is set (per-tenant override), the document is the shipped default.

The reason is a measured failure shape, not convenience: whoever creates a model directory has thereby already said which protocol the endpoint speaks. If the same statement had to be made a second time as a setting, that was exactly the step that was left out — and the failure was neither explanatory nor in the right place: resolution fell through to the alias branch and reported "alias not configured", i.e. neither the missing key nor the directory in question.

Two consequences that belong with it:

- **Visibility follows the catalog snapshot.** A sidecar written at runtime takes effect only after the next refresh (30 min or `POST /brain/{tenant}/admin/ai-models/refresh`) — the same latency as a newly created model document. A setting takes effect immediately.
- **Discovery reads the same order.** `ModelDiscoveryService` would otherwise derive the protocol from the instance name; an instance declared this way would fall through `ProviderType.fromWireName` and be silently skipped. An instance the resolver can chat with but whose "Discover AI Models" button does nothing is a state nobody can explain from the outside.

Exactly one instance of this shape is shipped: **`cortecs`** (`wireType: openai`; curated model documents of the QA workhorses — moved from `model/openai/` when the `openai` instance still pointed at Cortecs — the rest of the catalog comes from discovery). It is at the same time the example for "add your own gateway": create the sidecar, copy the credential form (see below), done.

#### Credentials: one setting form per instance

Credentials live in **one form per provider instance** (`_vance/setting_forms/llm-provider-<instance>.yaml`), not in a shared LLM form. That is not a matter of taste: `bindsTo.key` is a fixed string, so a form can address exactly one instance. As long as the credentials stood in a shared form, a second OpenAI-wire instance was simply not configurable via the UI — the only offered way was to bend `ai.provider.openai.baseUrl`, which takes key and endpoint of the real OpenAI instance along with it.

Shipped: `anthropic`, `openai`, `openai-experimental`, `gemini`, `ollama`, `lmstudio`, `cortecs`. Keyless providers (Ollama, LM Studio) have no key field — `ProviderType.requiresApiKey()` is `false` there, nobody would read the field. Anthropic and Gemini have no `baseUrl` field: their adapters read a base URL only for the model **listing** call, not for chat.

`llm-setup.yaml` keeps what is actually global: aliases, default pair, embeddings, tracing.

### Scope pinning: `params.aiScope`

Alias, `ai.default.*`, `ai.provider.<instance>.apiKey`, `.baseUrl` and the `ModelCatalog` view are **separate** cascade lookups (`think-process → project → _tenant`). A project that overrides only part of them thereby mixes layers: if it sets `ai.provider.openai.baseUrl` to a different endpoint but inherits the model name from `_tenant`, the tenant model goes to the project endpoint (symptom: 404 "model does not exist" despite valid config on both levels).

A recipe can therefore pin its AI config to the outermost layer via a param:

```yaml
params:
  aiScope: tenant     # default: cascade
```

`tenant` means: **all** the named lookups run with `projectId=null`/`processId=null`, so the cascade collapses to `_tenant`. Model and endpoint thereby come from the same level by construction. There is deliberately **no** fallback to the project level if the tenant has configured nothing — "sometimes tenant, sometimes project, depending on which key is set" would be exactly the non-determinism that pinning removes. The pinned engine then fails (for best-effort services that means: no execution).

**Criterion for pinning** is not "service engine" but *is the output control data for others*: [Agrajag](agrajag-engine.md) marks tools UNAVAILABLE and sets cooldowns that slow down foreign processes — this decision must not hang on a project's experimental model. User-facing helpers (`how_do_i`, `follow-up`) deliberately stay on `cascade` and follow the project model. The process itself stays in its project; only the AI config is pinned (`AiConfigScope`, read in `ChatBehaviorBuilder`/`EngineChatFactory`).

### Model picker: choosing model and reasoning in a running chat

The user switches model and reasoning level in a running chat — web UI via a dialog at the prompt input, foot via `/model`, `/models [filter]` and `/ui-models`. What is selectable is whatever meets **three** conditions at once (`ChatModelService`, the one place for "selectable"):

1. Chat model in the project's `ModelCatalog` view,
2. Provider instance configured there — API key in the cascade; for keyless protocols (Ollama, LM Studio) an explicit `ai.provider.<instance>.baseUrl`, otherwise a keyless instance would always look available,
3. Hit in the setting **`chat.allowed-models`** (comma pattern with `*`, like `wowbagger.allowed-models`/`trillian.allowed-models`, matcher `ModelAllowlist`).

`chat.allowed-models` is **relaxed** as with Trillian: set on no level means `*`. Read via **project → `_tenant`, without** the think-process layer — a process-scoped `setting_set` must not widen its own barrier. An empty value on a level is skipped; lifting a tenant restriction for a project explicitly needs `*` there. The allowlist restricts **only the user's choice** — a recipe that prescribes a model outside it keeps running. Form: `agent-model-allowlists` (field "Chat").

The list comes via `GET /brain/{tenant}/projects/{project}/chat-models` (`ChatModelListDto`: models with size, context window, reasoning capability, catalog price input/output per 1M tokens; plus the `//thinking` vocabulary), right `READ` on the project. The list is convenience, **not** enforcement: setting happens via the engine command `//model` ([engine-commands](engine-commands.md) §9), which checks the same three conditions again.

**Reach and lifetime.** The override lives in the process document (`engineParamOverrides.model`) and ends with the process. New sessions start again with the recipe model — there is no remembered default per user. Spawned workers do **not** inherit the override: whoever switches because of a capability ("XY is better at Japanese") means the conversation partner, not the coding worker with a deliberately small recipe model. An outage ("XY is broken") is a different question — "instead of XY take ZZ", a replacement for everyone who uses XY, not an override of one process — and does not belong in this mechanism. While the override is set, the recipe's `fallbackModels` lapse. An `aiScope: tenant` process validates and resolves in the tenant view, the allowlist stays project-related.

---

## 3a. Model Catalog Storage — Per-Model Documents

Model metadata is **not** kept in a monolithic `ai-models.yaml`. Every model is a document of its own — separated into two path prefixes per scope: `_vance/model/**` (operator-managed, "manual") and `_vance/model-auto/**` (`ModelDiscoveryService`-managed, "auto"). That makes single-model overrides trivial, avoids merge conflicts in a collective file and makes the discovery service (§3a.6) safe against operator edits. A cloud operator can replace the shipped (bundled) layer of this catalog centrally with a database state; tenant and project documents lie above it unchanged.

### 3a.1 Path convention

The catalog knows **two parallel path prefixes** per scope — deliberately separated by path and not by flag, so that auto writes can never overwrite manual data and vice versa:

```
_vance/model/<providerInstance>/<filenameSlug>.yaml          ← MANUAL  (operator/maintainer)
_vance/model-auto/<providerInstance>/<filenameSlug>.yaml     ← AUTO    (discovery job, §3a.6)
_vance/model/<providerInstance>/<sub>/<filenameSlug>.yaml    ← nested for '/' in the wire model name
```

| Path prefix | Owner | Provenance | Who writes |
|---|---|---|---|
| `_vance/model/**` | Operator / maintainer | Hand-maintained; carries pricing, capabilities, custom overrides | UI/setting forms, Eddie via `manual_read('ai-model-catalog')`, direct doc edits |
| `_vance/model-auto/**` | Automation | Provider listing output; only what the vendor API delivers | `ModelDiscoveryService` (§3a.6); **never by hand** |

Both paths live in every scope (project, `_tenant`, `_vance`). Within a scope **manual is applied after auto** — so manual wins field by field (see §3a.4). Discovery may freely overwrite in its own half of the subtree.

**Naming convention** (applies identically to both prefixes):

- **`providerInstance`** — instance name from §3 (default: `ProviderType.wireName()` such as `anthropic`, `openai`, `gemini`, `ollama`, `lmstudio`, `ollama-cloud`; or named such as `deepseek-direct`). The directory name must match `[a-z0-9._-]+`.
- **`filenameSlug`** — file name without `.yaml`. Must match `[A-Za-z0-9._-]+`. Subdirectories under the provider dir carry the `/` part of a wire model name (see next point).
- **Wire model name** (what goes to the provider API):
  - Default: relative path under the provider directory, without the `.yaml` ending. Example: `_vance/model/lmstudio/mlx-community/Qwen3.6-35B-A3B-4bit.yaml` → wire name `mlx-community/Qwen3.6-35B-A3B-4bit`.
  - Override via the YAML field `wireName: ...` — for model names with `:` (Ollama tags such as `qwen3:30b`) or other filename-unsafe characters. Example: `_vance/model/ollama/qwen3-30b.yaml` with `wireName: "qwen3:30b"`.
- **Provider sidecar for endpoint facts, not for credentials.** A `_provider.yaml` may lie per directory. It carries what holds for **all** models behind the same endpoint and does not belong repeated per model: `wireType` (the protocol — binding, see §3 "Protocol from the catalog"), `maxTools` (the endpoint's tool-array limit) and display metadata (`displayName`, `authType`). **Credentials stay settings** (`ai.provider.<instance>.{apiKey,baseUrl}`) — a secret in a catalog document would be included in every kit export and every `doc_read`.
- **Kinds:** the MANUAL tree carries the kinds `vance-model` (model document) and `vance-model-provider` (`_provider.yaml` sidecar) — the folder is the marker (`ModelDocKindHandler.detectsPath`, the same path-claim contract as the source-config kinds; `_vance/model-auto/` stays explicitly outside). Validation is deliberately light: partial documents are legal (deep merge), findings report only what the catalog would otherwise silently default (type errors), plus `wireType` as a hard error in the sidecar. The MANUAL tree is **managed** as the area "AI Models" on the settings page ([settings-panel.md](settings-panel.md) §3) — the inventory is path-based like the catalog itself, create knows both forms (`provider` → sidecar, `provider/model` → model document with wire-name encoding).
- Validation happens at catalog build. Invalid provider names or file slugs → skip + WARN log, so that a single typo does not block the whole catalog.

### 3a.2 Model document — YAML schema

Identical schema for the MANUAL and AUTO path — the only difference is *which* fields are typically set.

```yaml
# _vance/model/anthropic/claude-sonnet-4-6.yaml         (example manual)
wireName: "claude-sonnet-4-6"    # only if different from the path (e.g. Ollama tags)
contextWindowTokens: 200000
defaultMaxOutputTokens: 8192
size: LARGE                      # SMALL | LARGE — recipe tier hint
kind: chat                       # chat | image (default chat)
capabilities:                    # list, replaced as a whole
  - vision
  - pdf
  - thinking
stripThinkTags: false            # default false — see §4.1
messageParser: null              # optional — name of a registered MessageParser bean
                                 # (gemma4, deepseek-v4, …). Falls back to the model-quirks.yaml
                                 # pattern match, see §4.1.1.
outputTokenParam: max_tokens     # optional — OpenAI-wire field for the output cap
                                 # (max_tokens | max_completion_tokens), see §4.1.2
fimTemplate: null               # optional — fill-in-the-middle prompt shape of a
                                 # completion-trained model, e.g.
                                 # "<fim_prefix>{prefix}<fim_suffix>{suffix}<fim_middle>".
                                 # Family-specific (Qwen/StarCoder, DeepSeek, Codestral
                                 # differ); falls back to the model-quirks.yaml
                                 # pattern match. Consumer: FimCompletionService
                                 # (follow-up §5), gate: ai.alias.default.fim
pricing:                         # operator value — wins per field; discovery writes only auto:true files
  currency: USD
  inputPerMTok: 3.00
  outputPerMTok: 15.00
  cacheReadPerMTok: 0.30
  cacheWritePerMTok: 3.75
discoveredBy: manual             # "manual" in the manual path, "discovery-job" in the auto path
discoveredAt: "2026-06-27T10:00:00Z"
```

**Fields typically per layer:**

| Field | Bundled (manual) | _tenant manual | _tenant auto | project manual | project auto |
|---|---|---|---|---|---|
| `contextWindowTokens` | yes | on override | on override (Gemini delivers it) | on override | on override |
| `pricing` | yes (vendor standard) | yes (enterprise deals) | **never** | yes | **never** |
| `capabilities` | yes | on override | **never** (API listing does not know it) | on override | **never** |
| `kind` | yes | on override | if the listing delivers it | on override | if the listing delivers it |
| `stripThinkTags` | yes (reasoning models) | on override | **never** | on override | **never** |
| `messageParser` | rarely (only if the pattern in `model-quirks.yaml` does not suffice) | on override | **never** | on override | **never** |
| `fimTemplate` | rarely (only if the pattern in `model-quirks.yaml` does not suffice) | on override | **never** | on override | **never** |
| `timeoutSeconds` | yes (for slow models) | on override | **never** | on override | **never** |

**Required fields**: `contextWindowTokens`, `size` (effectively per cascade resolve — an auto doc alone need not have them as long as bundled/manual supplies them). Everything else optional. `pricing` null means "unpriced" for cost tracking: the call **still** lands in the ledger (tokens, calls, model, caller), only the cost columns stay 0 and `currency` null. An unpriced model must never look like a never-used one in the usage statistics.

`timeoutSeconds` (default 60) is the per-model call budget axis — it has to cover the **thinking pass**, not only the visible answer. A model whose heavy turns (synthesis, long conclusion) run beyond 60 s must carry the value in its spec: observed on 2026-09-28, a Zaphod synthesis ran in 55.6 s and timed out four times at exactly 60 s before the fifth attempt came through under the limit (the deepseek-v4 family has carried `timeoutSeconds: 180` since). Whoever onboards a new sluggish model sets the value on onboarding — not only at the first timeout.

Missing `pricing` means **"price unknown", not "free"** — the day bucket counts such calls in `unpricedCalls` and the report states its coverage, instead of silently adding a zero to the sum. To keep this unambiguous, locally running models (ollama/lmstudio) carry an **explicit zero rate** (`inputPerMTok: 0.0`) instead of no block at all.

**`defaultMaxOutputTokens` for reasoning models.** On the OpenAI wire, `reasoning_content` tokens count **against** `max_tokens`. A cap sized only for the visible answer is therefore eaten by the thinking pass: the provider answers with HTTP 200, `finish_reason: "length"` and **completely empty** content — no text, no tool call. For every reasoning-capable model the cap must therefore cover thinking **plus** answer (bundled value for GLM/DeepSeek families: 32768). The resilience layer treats exactly this combination (empty + `finish=LENGTH`) as **not retryable** — an identical re-request runs into the same wall — and passes the `finishReason` on to the engine, so that the user message says "output limit reached" instead of "transient provider glitch" (see §8).

**Provider document — `_provider.yaml`.** Optional per provider directory, a document next to the model files, merged by the same cascade rules:

```yaml
displayName: Cortecs (OpenAI-wire gateway)
wireType: openai        # protocol of the instance — see §3
authType: api-key
maxTools: 128           # limit of the endpoint, not of the model
tlsInsecure: true       # optional: endpoint behind an internal CA — trust-all TLS for chat + listing
```

**`tlsInsecure` — mitigation for endpoints behind an internal CA.**
A gateway with a certificate on a company root CA fails every chat
and listing call with `PKIX path building failed` — the JVM truststore does not know
the CA. The operator-side fix is importing the CA into the JVM
truststore (global, restart-bound); the per-instance fix is
`tlsInsecure: true` in the sidecar: chat calls (`AiChatConfig.insecureTls`, via
the resolver from the same sidecar lookup as `wireType`) and discovery
listing (`ProviderListingRequest.insecureTls`) of this instance then run over
a trust-all `SSLContext` (`TlsInsecure`). Fail-closed: if the field is missing or
is not an explicit `true`, validation stays on. Deliberately an opt-in per
instance with an ADMIN write gate on the `_vance/` document — certificate
checking (incl. hostname and chain) is switched off for exactly one named endpoint
family; embedding endpoints are not covered.

The dividing line to the settings is **not** "metadata here, config there", but **who owns the statement**: `wireType`/`maxTools` are properties of the endpoint that are the same for every tenant and can therefore be shipped; `apiKey`/`baseUrl` belong to the tenant and stay settings. That is why the `type` setting overrides the document's `wireType` — a tenant may bend a shipped mapping, but not the other way around.

### 3a.3 Override cascade

`ModelCatalog` merges **seven layers** per `(providerInstance, modelName)` — three scope levels × {auto, manual} plus bundled as the floor. Inner wins, manual wins over auto within a scope:

```
project-manual  ← innermost, beats everything
project-auto
_tenant-manual
_tenant-auto
_vance-manual   (system tenant, global maintainer layer)
_vance-auto     (typically empty — discovery runs per tenant)
bundled         ← outermost (classpath)
```

Pseudo-code of the application order (outer → inner; every layer overrides the fields it sets):

```
apply bundled
apply (_vance, _tenant) auto      then manual
if tenant given:
  apply (tenant, _tenant) auto    then manual
  if project != _tenant:
    apply (tenant, project) auto  then manual
```

- **The merge is deep, per field.** An override supplies only the fields it changes; unset fields inherit.
- **Lists are replaced as a whole** (esp. `capabilities`, `supportedAspectRatios`) — so that owners can both add and remove individual values. Concatenation semantics would be ambiguous.
- **Manual over auto per scope.** Within a `(tenant, project)` scope the manual layer is applied *after* the auto layer — so manual hand edits win field by field against fresh discovery data at the same scope. Discovery may freely overwrite in its subtree (`_vance/model-auto/**`) without manual overrides being lost.
- **Inner-scope auto beats outer-scope manual.** Example: `(tenant, project)` auto sets `contextWindowTokens = 50000`; `(tenant, _tenant)` manual has `100000`. A lookup at `(tenant, project)` yields `50000` — project is the inner scope. This is intended: project-specific reality beats the tenant default, no matter who wrote it.
- **The bundled layer** lies under `vance-brain/src/main/resources/vance-defaults/_vance/model/<providerInstance>/<filenameSlug>.yaml` (path mirror in the classpath, same convention as `DocumentService.RESOURCE_PREFIX = "vance-defaults/"`). There is **no** bundled layer for `model-auto/**` — bundled is always manual-shaped. On a new Brain version, bundled updates are **not** automatically mirrored into tenant docs.

Engines pass `tenantId`/`projectId` of the process on automatically via `AiChatOptions` to the per-call providers, so that their capability lookups (vision/PDF packaging) also see the scope-specific view.

**Inspection: Insights tab "Models".** Because catalog, aliases and credentials can differ per project, the web UI shows under Insights → Models the view of the project selected in the sidebar — **unfiltered**, all modalities (chat, image, tts, stt, music, au, decision). Where the model picker lists only what is selectable, this tab says *why* something is missing: per chat model the verdicts "provider instance configured" and "allowed by `chat.allowed-models`" — the same checks as `ChatModelService`, no second implementation. Plus the resolved default model, the effective chat allowlist and every `ai.alias.*` visible in the cascade with origin (project/tenant), resolution chain (`AiModelResolver.resolveTraced`) and target — or the error at which resolution fails. A click on a model shows every field of the merged document and of the `_provider.yaml` with the layer it comes from (the seven layers above, `ModelCatalogLayer`); the catalog recomputes this from the same layers from which it builds the view. Because the merge replaces at top-field level, a nested value (`pricing`) always comes entirely from one layer.

REST: `GET /brain/{tenant}/admin/projects/{project}/insights/models` (`ModelInsightsDto`) and `…/insights/models/detail?spec=<instance>:<model>` (`ModelDetailInsightsDto`; query parameter, because model names contain `/` and `:`). Right like the other project tabs of Insights: `READ` on the project. Read-only, nothing to configure — changes go via the model documents and the settings.

### 3a.4 Cache — atomic-swap refresh

`ModelCatalog` holds bundled + per-scope layers (manual and auto separate) in memory as an immutable `Snapshot`. Lookup is O(1) and on the hot path of every LLM call; a memoized merged view per `(tenantId, projectId)` is built lazily on first access and cached in the snapshot.

**Initial load** at boot:
1. Classpath scan over `vance-defaults/_vance/model/**/*.yaml` → bundled layer (manual-shaped).
2. `findAllByPathPrefix("_vance/model/")` → a map `(tenantId, projectId) → manual layer`.
3. `findAllByPathPrefix("_vance/model-auto/")` → a map `(tenantId, projectId) → auto layer`.
4. Build the complete new `Snapshot` in a local variable, then assign it to the active cache pointer with **one atomic volatile write**.

**Refresh (every 30 minutes, scheduled):** identical loader — new snapshot fully built, then atomic swap. **No partial updates on the running cache**, so that readers never see an inconsistent intermediate state.

**Refresh on demand:**
- REST: `POST /brain/{tenant}/admin/ai-models/refresh` (admin right via `RequestAuthority.enforce(Tenant, ADMIN)`). Body empty. Response: `{ refreshedAt, bundledModelsLoaded, bundledProvidersLoaded, overrideScopes, durationMs }`. Synchronous — the answer comes only after the swap.
- UI: button in the profile editor (`Actions` section) calls the same endpoint and shows the counters as a toast.

**Deliberately no `DocumentChangedEvent` invalidation.** Catalog contents change rarely (models per tenant in the order of dozens, update frequency days to weeks). A 30-minute sliding freshness plus an explicit trigger is enough — and avoids a listener path that would have to react to every settings/wizard write.

**Locality:** the Brain holds its cache in memory. Refresh is deliberately not coordinated across nodes, as there is only one server process.

### 3a.5 Bootstrap & migration

**First-boot bootstrap:** a `ModelCatalogBootstrapper` runs once at Brain start. If the `_vance` tenant contains **no** documents under `_vance/model/**`, it copies all bundled files there. Thereby the initial tenant is productive without anybody having to write YAML by hand first. Later Brain versions run the bootstrap again, but add **only missing** models — existing tenant edits are not overwritten. **`_vance/model-auto/`** is never populated by the bootstrapper — that is discovery's domain.

**No migration path from the old monolithic `ai-models.yaml`.** The old format is replaced by this spec — the Brain reads neither `_vance/ai-models.yaml`, `_tenant/ai-models.yaml` nor a project `ai-models.yaml`. The existing bundled `ai-models.yaml` was converted into the new directory structure at build time (one-off code change, no runtime fallback).

### 3a.6 Discovery service

`ModelDiscoveryService` fills the auto layer (`_vance/model-auto/**`) deterministically from the vendor listing APIs. Operator edits under `_vance/model/**` are never touched — the two layers are physically separated by the path prefix.

**Triggers:**
- REST `POST /brain/{tenant}/admin/ai-models/discover` (admin right). Synchronous, returns counters.
- UI: button "Discover AI Models" in the profile editor next to "Refresh".
- (Optional) UrsaScheduler recipe for scheduled runs (default off).

**Scope symmetry:** discovery reads provider credentials non-cascaded per `(tenant, project)` and writes the auto docs into the *same* scope. That is: settings in project `_tenant` produce auto docs in project `_tenant`; settings in project `acme-research` produce auto docs in project `acme-research`. No cross-scope bleeding.

**Per scope:**
1. `SettingService.findAll(tenant, "project", projectId)` delivers all settings in the scope. Keys `ai.provider.<instance>.{type,apiKey,baseUrl}` are grouped per `<instance>`.
2. Determine the protocol type — **the same order as in the resolver**: `ai.provider.<instance>.type`, otherwise `wireType` from `_vance/model/<instance>/_provider.yaml`, otherwise `instance == ProviderType.wireName()`. Unknown type → skip + WARN. The order must match §3: an instance the resolver chats with but discovery skips has a button that does nothing without an error message.
3. Decrypt the API key via `SettingService.getDecryptedPassword(...)`. For providers with `requiresApiKey()` and an empty key → skip + DEBUG.
4. Call `AiModelService.findProvider(type).listAvailableModels(ProviderListingRequest)`. Every provider bean implements the same SPI; internally the respective listing API is called:

   | Provider | Endpoint | Data fields |
   |---|---|---|
   | Anthropic | `GET /v1/models` (`x-api-key`) | id only |
   | OpenAI / OpenAI-wire gateways | `GET /v1/models` (`Bearer`) | id only |
   | Gemini | `GET /v1beta/models?key=...` | id + `inputTokenLimit` |
   | Ollama | `GET /api/tags` (no auth) | id (with `:` tag convention) |
   | OllamaCloud | `GET /api/tags` (`Bearer`) | id (with `:` tag) |
   | LM Studio | `GET /v1/models` (no auth needed) | id only |

5. Write two documents per found model. **a) Auto doc** to `_vance/model-auto/<instance>/<slug>.yaml` (slug encoding: `:` → `-` plus a `wireName:` field; `/` → nested subdirectories): `wireName` (if needed) plus the limit *observations* (`contextWindowTokens`, `maxOutputTokens`, `ownedBy`, each only if present) as well as `discoveredBy: discovery-job`, `discoveredAt: <ISO-8601>`. Classifications (`kind`, capabilities) and **pricing** never stand in the auto doc — the auto layer outranks bundled per field and is completely overwritten on every run (see below). OpenAI itself delivers only `id`/`owned_by`; the parser normalizes the limit dialects: `context_window`/`context_length`/`context_size`/`max_context_length`/`max_input`/`max_input_tokens`/`max_tokens` → `contextWindowTokens`; `max_output`/`max_output_tokens`/`max_completion_tokens` → `maxOutputTokens`. **b) Price doc** (pricing paragraph below): if the endpoint reports prices (cortecs EUR/MTok, OpenRouter per-token USD → converted), they land in the manual layer as an `auto: true` file.

**Failure isolation:** per-instance `try/catch` — a 401 or a hanging provider does not block the others. Failed instances land in `DiscoveryResult.skippedInstances` with the error message and are shown by the UI as a WARN list; the whole pass result is still `200 OK`.

**Pricing — automated in the manual layer via `auto: true`, never in the auto doc.** If the listing endpoint itself reports prices (cortecs EUR/MTok, OpenRouter per-token USD → converted), discovery uses them — but at the place where prices belong: the **manual layer** (`_vance/model/<instance>/<slug>.yaml`), as a machine-owned file with an `auto: true` marker. The contract (ownership by marker, Bistromath pattern):

- **No file there** → discovery creates it: `auto: true` + `wireName` (if needed) + `pricing:` block. No manual work.
- **File with marker** → stays machine-owned: every discovery run updates the prices (prices change — nobody wants to retype them).
- **File without marker** → operator-owned: discovery never touches it again, what is in it wins over the cascade.
- The operator takes over a machine file by removing the marker (and then corrects freely); back to the automation by re-creating the marker.

Why this detour instead of prices directly in the auto doc (§3a.6 step 5a): the auto layer outranks bundled per field and is completely overwritten per run — a gateway price as an auto value would shadow curated bundled prices (incl. the currency mix bundled-USD vs. gateway-EUR in the usage report) as soon as instance names coincide (historical example: cortecs ran over the instance `openai` before it got an instance of its own). The manual layer on the other hand is the right place: it is the price home, and the marker rule guarantees that an existing operator/bundled statement is not displaced — only a *missing* file is added or a machine-owned one updated. What still does not happen: deriving prices from other sources (LightLlm/web search against price pages — hallucination risk, deliberately not included in v1). Models whose endpoint reports no prices stay unpriced until an operator writes a manual doc (see Eddie manual `manuals/ai-model-catalog` for the workflow).

**`kind` — likewise deliberately not auto-discovered.** Discovery writes exclusively **observations** (wire name, limits, owned-by), never **classifications** (`kind`, `capabilities`) — and never prices (see above). The reason is the cascade direction: the auto layer lies *above* the bundled layer, so an asserted `kind: chat` overrides a correct bundled `kind: image`. Concretely: Gemini lists `gemini-2.5-flash-image` with `generateContent` — it passes every "chat-capable" filter but is an image model. Before this fix a discovery run redeclared it as a chat model, whereupon it vanished from `listAllImages` and thereby from the Fenchurch alias pickers while `ai.alias.default.image` still pointed at it → `invalid_choice` when saving the LLM form. Providers therefore no longer report `kind` at all (`DiscoveredModelInfo` has no such field).

**Idempotence:** auto docs are always overwritable; every discovery run rewrites them. Operator edits live in the disjoint `_vance/model/**` path and are thereby automatically safe — no `discoveredBy` check needed.

**Refresh after job end:** `ModelCatalog.refresh()` is called directly internally, so that the new auto docs become visible without a second REST call.

**Scheduled discovery (`ModelDiscoveryTick`) — opt-in, default off:** a Spring tick can run discovery regularly for all tenants, **2 minutes after boot and then every 6 hours** (`vance.ai-models.discovery.interval` / `vance.ai-models.discovery.initial-delay`, ISO-8601 durations). Activated via `vance.ai-models.discovery.enabled: true` — **default false**: a local dev Brain should not make listing calls against every configured endpoint every few hours; production sets the flag. Failure isolation per tenant as in the service itself (a dead endpoint does not stop the other tenants). When active, new models appear automatically and the `auto: true` prices stay current without human intervention; the manual triggers remain the *immediate* way.

---

### Quota check: all levels at once

A call charges **every level** on which a budget is set (tenant, project, user) and must pass each one. Every level measures its **own** consumption (details §5a). When a call runs in project `research`:

```
Project research:  monthly  31.20 / 50.00 USD   ✓
Tenant:            daily     4.10 /  5.00 USD   ✓
→ call allowed
```

If one level is exhausted, the other does not help:
```
Project research:  monthly  31.20 / 50.00 USD   ✓
Tenant:            daily     5.02 /  5.00 USD   ✗
→ rejected: "Tenant LLM budget exhausted: 5.02 of 5.00 USD today. …"
```

---

## 4. A New LLM Object Per Call

The Brain holds **no global ChatClient**. For every LLM call a fresh client with the right credentials is created:

```java
public class LlmFactory {

    public ChatClient createForSession(Session session, String purpose) {
        Account account = session.getAccount();
        Project project = session.getProject();
        
        // Model based on purpose — preferences cascade
        String model = resolveModel(purpose, account, project);
        
        // Find provider and key — cascade
        ProviderCredential cred = resolveProvider(model, account, project);
        
        // Cost budget: no call here — the budget gate decorator
        // checks before every attempt (§4.1, §5a), including retries/fallbacks.
        
        // Build a fresh ChatClient
        return ChatClient.builder()
            .model(cred.getProvider(), model)
            .apiKey(cred.decryptApiKey())
            .build();
    }
}
```

### 4.1 Provider decorator chain

Every per-call `AiChat` (built via `StandardAiChat`) stacks an optional decorator layer around the provider's langchain4j `ChatModel`. The same layer does two jobs against the raw response — think-tag strip and model-specific message parsing — and is hooked in exactly when at least one of the two is active:

```
engine / Light-LLM / StandardAiChat.ask
  ↑ cleaned ChatResponse  ←  engines never know which markup was stripped
                          ←  or which inline tool-call format was rewritten
SanitizingChatModel       ←  optional — wrapped iff modelInfo.stripThinkTags = true
                          ←  OR a MessageParser is bound for the model
  ↑ raw ChatResponse
LoggingChatModel          ←  AiTraceLogger debug-log + LlmTraceRecorder persistence
                          ←  Trace sees RAW (forensic audit, training-data analysis)
  ↑ raw ChatResponse
BudgetGatedChatModel      ←  always — asks the UsageGate before every attempt (§5a);
                          ←  a refusal never reaches the layers below
UsageAccountingChatModel  ←  always — books every attempt into the ledger (§9)
  ↑ raw ChatResponse
provider ChatModel        ←  AnthropicDirectChatModel / GoogleAiGeminiChatModel /
                          ←  OpenAiChatModel / OllamaChatModel / …
```

Streaming has the same topology with `SanitizingStreamingChatModel` as the outermost layer — hooked in only if a `MessageParser` is bound; the parser acts in the `onCompleteResponse` callback, partial tokens pass through unchanged.

**Contract of the layers:**

- **`LoggingChatModel`** is always active. Writes every request/response into the `de.mhus.vance.brain.ai.trace` logger plus optionally via `LlmTraceWriter` into the `LlmTraceDocument` collection. ALWAYS sees the raw model answer including any reasoning markup or inline-emitted tool calls.
- **`SanitizingChatModel`** processes the response in two stages:
  1. **Message-parser stage** (if a `MessageParser` is bound, see §4.1.1): rewriting of the `AiMessage` — typically it synthesizes `ToolExecutionRequest`s from inline-emitted tool-call text (Gemma-4) or repairs malformed `function.arguments` (DeepSeek-V4).
  2. **Think-tag strip stage** (if `modelInfo.stripThinkTags() == true`): clones the `ChatResponse` with a cleaned `AiMessage` (tool execution requests stay untouched), so that all consumers above (engines, chat_messages persistence, history replay, judges) see only the final user text. Removed are `<think>…</think>` blocks, Harmony channels and — since 2026-10-14 — an **orphaned `</think>`** together with everything before it (DeepSeek V4: the reasoning went to `reasoning_content`, only the closing tag slipped into the text). What goes outward is additionally cleaned unconditionally by its sender (`LlmResponseSanitizer.stripUnconditional`), independent of the flag — so e.g. the Trillian conversation head when posting into the thread.

  Default behavior (both flags inactive, no parser bound): no wrap, no overhead.

**Why not in the engine:** engines (Arthur, Eddie, Ford, Marvin, …) consume `response.aiMessage().text()` and `aiMessage().toolExecutionRequests()` and must NOT have to know per provider/model which markup to expect or which model emits text instead of structured tool calls. Sanitizer and MessageParser are *cross-cutting* and belong on the provider side — analogous to the trace logger.

**Raw-thoughts capture (instead of mere discarding).** The raw narration that the model streams during the turn (for reasoning models the `<think>…</think>` monologues of Qwen3/DeepSeek-R1/Granite or Harmony `analysis` channels for GPT-OSS) is valuable to the user — they want to be able to reread their live-seen thoughts later. Instead of discarding them, the engines of the structured-action family (Arthur, Eddie) accumulate the **raw answer text of every loop iteration verbatim** per turn (analogous to the `historyTagSink` pattern, in the `TurnReasoningBuffer`) and write it on persisting as a field of its own `thinking` onto the `ChatMessageDocument` — separate from the final `content` (which comes from the structured action `message` field). **Nothing is filtered**: the `thinking` value is exactly the text the client saw streamed. Models that emit only the action tool call without free text (typically non-reasoning models such as Claude) deliver empty text → `null`, no field. The `thinking` content goes via `ChatMessageDto`/`ChatMessageAppendedData` to the clients; the web UI shows it as a collapsible, verbatim-rendered "Thoughts" area under the answer (see [web-ui.md](web-ui.md) §6.5). Important: on the **streaming path** the strip stage does not apply (partial tokens pass through raw), so the raw narration for the chat turn stands in the aggregated `aiMessage().text()` and is encapsulated there.

### 4.1.1 MessageParser SPI

Some LLMs do not deliver structured tool calls reliably (the Gemma-4 family via LM Studio/llama.cpp serializes them as text with the Gemma-internal `<|"|>` quote token; DeepSeek-V4-Pro appends trailing garbage to valid `function.arguments`). Instead of burdening every engine path with fallback logic, there is a small SPI:

```java
package de.mhus.vance.brain.ai.parser;

public interface MessageParser {
    String name();                          // e.g. "gemma4", "deepseek-v4"
    ChatResponse parse(ChatResponse raw);   // pure transform, no I/O
}
```

Concrete `@Component` implementations (`Gemma4MessageParser`, `DeepSeekV4MessageParser`) live under `de.mhus.vance.brain.ai.parser`. The `MessageParserRegistry` (also a Spring bean) collects them by `name()`. `AbstractChatProvider.createChat` resolves the parser from `modelInfo.messageParser()` and passes it on to `StandardAiChat`.

**Contract of every implementation:**

- **Pure** — no I/O, no Mongo access, no engine-state reads.
- **Defensive** — if the response already looks good (e.g. `aiMessage().hasToolExecutionRequests() == true`), the parser MUST return the input verbatim. The cascade can switch the parser on for a model that *mostly* has the quirk; occasional clean turns must pass through unchanged.
- **Stateless** — Spring instantiates one bean per parser; many chat calls run through concurrently.

**Resolution cascade for `messageParser`** (outermost → innermost; innermost wins):

```
1. Project-layer YAML     _vance/model/<provider>/<model>.yaml    (explicit)
2. _tenant-layer YAML     _vance/model/<provider>/<model>.yaml    (explicit)
3. _vance-layer YAML      _vance/model/<provider>/<model>.yaml    (explicit)
4. Bundled per-model      vance-defaults/_vance/model/<...>.yaml  (explicit)
5. Bundled quirks file    vance-defaults/model-quirks.yaml        (pattern match by name)
6. null  (no parser — pass-through)
```

Layers 1–4 are the normal [§3a.3](#3a3-override-cascade) cascade over the `messageParser` field. Layer 5 is the **quirks default layer** — a single bundled YAML with glob patterns that applies across providers:

```yaml
# vance-brain/src/main/resources/vance-defaults/model-quirks.yaml
rules:
  - match: "deepseek-v4*"
    messageParser: "deepseek-v4"
  - match: "gemma-4*"
    messageParser: "gemma4"
```

`match` is a case-insensitive glob (`*` = 0+ characters, `?` = 1 character) against the wire model name. First match wins. Provider-agnostic — the same `deepseek-v4-pro` via real DeepSeek, OpenRouter, local vLLM gets the same parser.

**Why this way:**

- **Zero config for the default case.** New models of the Gemma-4 or DeepSeek-V4 family are recognized automatically, without per-model YAMLs having to be maintained anywhere.
- **One place for "known quirks".** `model-quirks.yaml` is versioned with the Brain code and visible in code review — no scattered settings.
- **Specific beats general.** An override in the per-model YAML (`messageParser: null` or another parser name) wins against the pattern.
- **No auto-detection in the hot path.** Selection is data-driven and resolved once at model resolve — no per-turn regex race. Defensive `canParse` checks live *inside* the concrete parser implementation, not in the routing.

**Adding a new parser:**

1. `@Component` under `de.mhus.vance.brain.ai.parser` with a `MessageParser` implementation.
2. One line in `model-quirks.yaml` with a `match` pattern + `messageParser` name (if cross-provider).
3. Unit test with the concrete LLM output snippet (gladly verbatim from the Brain log).

The `name()` is validated at boot by `MessageParserRegistry`; unknown names in `messageParser` fields produce a WARN log line but no boot error — the response then simply passes through unchanged.

#### 4.1.2 Request quirks — `outputTokenParam`, `unsupportedParams`, `reasoningEffortWhenOff`

The same quirks file carries, besides response rewrites, also **request** quirks: three `ModelInfo` fields that describe which dialect a model demands on the wire. All three were verified on 2026-08-10 against `openai:gpt-5.6-sol` (`ModelWireProbeAiTest`, see below) — each single one was a hard HTTP 400 that killed the turn.

**`outputTokenParam`** (`max_tokens` | `max_completion_tokens`, default `max_tokens`) — which field carries the output cap; the `OpenAiProvider` reads it when building the request builder. OpenAI's reasoning models (o-series, gpt-5 onward) reject `max_tokens` with HTTP 400 and demand `max_completion_tokens`; all other OpenAI-wire endpoints (cortecs, LM Studio, Ollama, GLM, DeepSeek) know only the historical field. So this is a **per-model fact**, not a provider switch.

**`unsupportedParams`** (list of `temperature`/`top_p`/`top_k`/`frequency_penalty`/`presence_penalty`/`seed`/`stop`, default empty) — sampling knobs that the model rejects. `AbstractChatProvider` nulls them **centrally** before `buildModels`, so the same for every provider; the model then runs on its own defaults instead of refusing the request. This is not cosmetic: `AiChatOptions` sets `temperature` by builder default, so a reasoning model without this entry is dead in **every** turn. An **empty list in the YAML is a statement** ("accepts everything") and beats the pattern; a missing field inherits it.

**`thinkingMode`** (`adaptive`/`budget`, default `adaptive`; wire type `anthropic` only) — the form in which a Claude model takes the thinking level. `adaptive` sends `thinking: {type: adaptive, display: summarized}` and the level as `output_config.effort` (`minimal`/`low` → `low`, `medium`, `high`); `budget` sends the fixed `budget_tokens`. Each model accepts only one of the two, the other is an HTTP 400: Claude 4.5 and older need `budget`, everything newer `adaptive`. A pattern covers the old names. Nothing is sent for `off`; Claude 5 and newer then think on their own default effort. So `off` does not switch thinking off there; most of these models reject an explicit `disabled`.

The level only goes out when the model's catalog entry lists the `thinking` capability. A model without an entry has no capabilities, so its level is dropped to `off` with nothing but a debug log line. A new Claude model therefore needs a catalog entry with `capabilities: [thinking]` before a recipe can steer its thinking; `thinkingMode` itself can stay unset.

**`reasoningEffortWhenOff`** (string, default unset) — what is sent when Vance wants *no* reasoning. Normal case: send nothing at all. Reasoning-native models (gpt-5.x) however think by default and then refuse this in combination with function tools (`"Function tools with reasoning_effort are not supported … set reasoning_effort to 'none'"`) — since every engine turn carries a tool manifest, the off must be stated explicitly. Consequence in the catalog: the `gpt-5.6-*` models **deliberately carry no** `thinking` capability, otherwise a `thinking: medium` recipe could override the pin again.

```yaml
rules:
  - match: "gpt-5*"
    outputTokenParam: "max_completion_tokens"
    unsupportedParams: ["temperature", "top_p", "frequency_penalty", "presence_penalty", "stop"]
    reasoningEffortWhenOff: "none"
```

Cascade identical to `messageParser` (per-model YAML beats pattern beats default), with two additions:

- **Resolution per field.** A rule may carry `messageParser`, `outputTokenParam` or both; each time the first rule that sets the *requested* field is searched. So a parser rule does not hide a later token rule for the same model.
- **Patterns also apply without a catalog entry.** The synthetic `ModelInfo` fallback for an unknown model also runs through the quirks — a not-yet-cataloged gpt-5 derivative would otherwise die on the 400 just because nobody wrote its YAML.

**Onboarding a new model — `ModelWireProbeAiTest`.** The dialect facts above were not guessed but measured. `qa/ai-test/.../ModelWireProbeAiTest` (opt-in via `VANCE_MODEL_PROBE=1`) boots a Brain, resolves the default model configured via settings and fires **one** one-sentence call per request parameter — without engine, without session, without tool manifest. Every parameter is a test method of its own, so the surefire report is the compatibility matrix; the provider error message in the assert is the wording that belongs in the model YAML.

```bash
VANCE_MODEL_PROBE=1 \
VANCE_INIT_SETTINGS_FILE=$PWD/confidential/init-settings-<model>.yaml \
    scripts/qa.sh ModelWireProbeAiTest
```

The probe covers the parameter level; the tool level (e.g. the `reasoning_effort`-with-tools conflict) shows up only in a real engine turn — a small E2E such as `EddieLearnAiTest` with the same init-settings file suffices for that.

### 4.2 Provider implementation convention — `AbstractChatProvider`

Every concrete provider (`AnthropicProvider`, `GeminiProvider`, `OpenAiProvider`, `OllamaProvider`, `OllamaCloudProvider`, `LmStudioProvider`) inherits from `AbstractChatProvider`. The base class holds the recurring orchestration:

```
final AiChat createChat(config, options):
  1. validate getType().wireName() == config.provider()
  2. modelInfo = modelCatalog.lookupOrDefault(...)
  3. effective = applyOptionGates(options, modelInfo)  ← optional override
  4. parser   = messageParserRegistry.get(modelInfo.messageParser()).orElse(null)
  5. built    = buildModels(config, effective, modelInfo) ← abstract
  6. return new StandardAiChat(... modelInfo.stripThinkTags(), responseSanitizer, parser)
  7. catch RuntimeException → AiChatException wrap
```

Subclasses implement only `buildModels(...)` (langchain4j `ChatModel`/`StreamingChatModel` construction) and optionally override `applyOptionGates(...)` for provider-specific option transformations (e.g. Anthropic's capability/cache kill). Provider-specific `@Value` configs (base URL, cacheEnabled) stay in the concrete class.

**What the pattern buys:** new cross-cutting layers (e.g. a future rate-limiter decorator, a new trace layer) land in **one** place (`AbstractChatProvider.createChat` or `StandardAiChat`) instead of six times in every provider. Concrete examples:

- The `stripThinkTags` field + `SanitizingChatModel` layer was retrofitted without any of the six providers getting logic of its own for it.
- The `messageParser` field + `MessageParserRegistry` lookup + Gemma-4/DeepSeek-V4 parsers (see §4.1.1) were likewise added later exclusively in the template method — provider constructors only got the registry passed through as an additional parameter.

---

## 5. Token Tracking

Every LLM call is tracked — with a reference to all scope levels:

```yaml
usage_record:
  id: usage_001
  project_id: proj_5               # for project budget tracking
  team_id: team_nlp                # for team budget tracking
  tenant_id: tenant_acme
  session_id: sess_abc123
  thinkProcessId: tp_12
  node_id: node_7_1
  provider: anthropic
  model: claude-sonnet-4
  purpose: execution
  tokens_input: 2450
  tokens_output: 890
  tokens_total: 3340
  cost_usd: 0.012
  credential_source: project       # where the key came from: account | project | team | tenant | local
  duration_ms: 2340
  timestamp: 2026-04-23T14:30:00
```

> The `usage_record` example above is the early sketch. What is built is the two-level ledger from §9 (daily balance + detail rows), without an account/team dimension.

## 5a. Cost Budgets

**Built (2026-10-16).** An admin sets for the **tenant** and/or a **project** a cost budget for chat calls: per day, per month and/or absolute from a start date. Without a setting everything is **unlimited**. Plan and decision path: `../../planning/archive/llm-quota.md`.

### Unit: money

What is limited is money, not tokens — a million Opus tokens cost a multiple of a million Flash tokens, a cross-model token limit says nothing. What is counted is `costTotalMicros` of the daily balance (§9), only `kind: chat|embedding`; images, audio and Zem decisions have call quotas of their own and do not count into the chat budget. Failed attempts do not count (the ledger takes them out of the amount, the budget follows the amount).

### Levels: all must pass

| Level | Settings scope | Counted consumption |
|---|---|---|
| Tenant | `_tenant` | whole tenant |
| Project | the project (also `_user_*` hubs, if set there) | only this project |
| User | `_tenant` (default for all, override per login — see "User budget") | everything that ran for this user, in every project |

A call goes out only as long as **every** set limit on **every** applicable level still has headroom. Deliberately **not** the cascade semantics "innermost wins" (as with Fenchurch): a project can only narrow itself, the tenant budget always holds. That is why the project admin may set the project budget, and `LlmBudgetService` reads the settings **per scope individually**, not via the cascade. Calls without a project count only against the tenant budget. There are no team and model budgets (teams are not a billing level). The user level is the third, see below.

### Settings

Per scope (`_tenant` or project), setting form `_vance/setting_forms/llm-budget.yaml` (category `quotas`):

| Key | Meaning |
|---|---|
| `ai.llm.budget.daily` | Budget per UTC day |
| `ai.llm.budget.monthly` | Budget per UTC calendar month |
| `ai.llm.budget.total` | Budget absolute … |
| `ai.llm.budget.total-since` | … from this day on (`yyyy-MM-dd`, UTC); without a date `total` does not apply |
| `ai.llm.budget.currency` | Currency of the budgets, default `USD` |
| `ai.llm.budget.warn-percent` | Warning threshold `1..99`, default `80`, `0` = off |

Unset, empty, `0`, negative, out of range (more than 12 integer digits, e.g. `1e999999999`) or unparsable = unlimited — a typo can only loosen a budget, never lock a tenant out. Everything except unset/empty/`0` writes a WARN line into the log. Amounts are read exactly (BigDecimal) in micro-units, without ever spelling out the number (an exponent like `1e999999999` would otherwise allocate a billion digits); a positive amount below one micro-unit is the smallest limit (1 micro-unit), not "unlimited". The setting form does not let negative amounts through in the first place (`integerMin: 0` on the `number` fields; the `FormValidator` also applies `integerMin`/`integerMax` to `number` and rejects numbers with more than 18 integer or fractional digits). `warn-percent` outside `0..99` (so also `100`) switches the warning **off** instead of clamping, with a WARN in the log: at 100 % the rejection itself is the message, a threshold there can never fire.

**No agent write right.** `ai.llm.budget.*` is in the default list of `vance.settings.agent-write-deny-keys` (`AgentSettingKeyPolicy`) — an agent may not raise its own budget; it is set by humans via the setting form. Periods are calendar windows matching the `day` buckets; there are no rolling windows. A `total-since` in the future applies only from that day; if it lies before the retention horizon of the daily balance (`usage.retentionDays`, default forever), the budget computes with the data present.

**Currency:** only consumption in `ai.llm.budget.currency` is counted. Costs in other currencies are **never converted**; the status reports them as "not recorded". A tenant on Cortecs (EUR prices) therefore sets `EUR`.

### User budget

A tenant can limit consumption **per user**, across all projects. The values lie **exclusively in the `_tenant` project** and are read only there — never from the user's own `_user_<login>` hub, because the user is exactly the one the limit applies to; they must not raise it themselves (as with the power switch, §5b). Unlike tenant and project there is a cascade here: a default for all, overridden per login.

| Key (in `_tenant`) | Meaning |
|---|---|
| `ai.llm.user-budget.daily` / `.monthly` / `.total` / `.total-since` / `.currency` / `.warn-percent` | Default for every user of the tenant; meaning as for `ai.llm.budget.*` |
| `ai.llm.user-budget.user.<login>.<field>` | Override for one login, **field by field**: a named field wins, all others come from the default |
| `ai.llm.user-budget.user.<login>.enabled` | `false` switches the user budget off for this login, whatever the default says |

Only "off" is an exception case; there is no second exception mechanism. This applies to humans and to **Trillian accounts** alike: a Trillian is a user (service account, `user-quota.md` §5.2), the tenant default hits it automatically, and whoever wants to exempt it sets `…user.<login>.enabled=false`. A user value may lie above the tenant default (an admin raises it for a power user); a cap "never above the tenant budget" does not exist — the tenant budget applies additionally anyway (all levels must pass).

**Whom a call belongs to.** `CallOwnerResolver` (brain) answers that in **one** place: the `userId` of the attribution, otherwise the owner of the session, otherwise the owner of the process's session. Power gate, budget gate, turn limit and ledger ask there, none walks process → session → user itself. A call whose user cannot be determined **counts for no user** (it continues to count for tenant and project).

**Consumption is booked once.** The daily balance (`llm_usage_daily`) carries `userId` as an additional key dimension (`_none` if no user). It is **not** additionally booked onto the `_user_*` hub: its project budget would otherwise have a double role (own consumption of the hub and total consumption of the user). The bucket ID of a row without user is unchanged, older rows stay valid — they simply belong to no user.

### Counters instead of aggregation

The gate reads **counters**, not the balance. Per level, currency and window (including window start) there is a counter in `VanceRedisMessagingService` — Redis in the cloud edition, in-process in single-node operation (`LocalMessagingService`; counting is simulated there, since there is only one pod). The balance remains the **truth**; a counter is derived from it:

- **Booking:** after `LlmUsageService` has written the day bucket, it reports the amount to the `UsageBookingListener` (`LlmBudgetService`). That adds it **atomically to every counter that exists** (`counterAddIfPresent`); a missing counter stays missing.
- **Checking:** if a counter is missing (first use, Redis restarted, TTL expired), it is built **once** from the balance and set via `counterSeedIfAbsent`. Because the balance is written first, a booking that overtook the build is already in the sum, and a later one finds the counter and adds — nothing doubled, nothing lost.
- **TTL: ten minutes, for every window.** A counter is a fast copy, the balance is the truth; a counter that arises anew from the balance every few minutes cannot stay wrong for longer. So every deviation heals itself: a booking that escaped a counter (Redis hiccup, a pod with an older budget in its cache), a limit that was switched off and on again, a build that coincided with a booking (doubled or missed — the soft limit, it holds at most until the next expiry). Price: one balance aggregation per level and window every ten minutes instead of one per call.
- **Only set limits:** a scope without a limit is not counted at all.
- **Outage:** if the counter store cannot be read, `check` falls back to the balance (the same path as the report), so the budget continues to apply; only if the balance is not readable either is the call let through (`check` never throws). The warning in the log comes at most once per minute.
- **One process.** Exactly one Brain runs; `LocalMessagingService` counts in-process. Redis does not exist and is not needed for it.
- **Maintenance (deleting or renaming a user/project):** the balance rows are re-pointed (see user budget); the counters of the old name expire on their own (money: ten minutes, after which a new account name builds them from the balance without the predecessor; turns: at most one window, on a rename the window starts anew).

The **report** (`status`, `GET /usage/budget`) continues to read the balance, because it needs what a counter does not carry: unpriced calls and costs in foreign currencies.

### What is never stopped

- **Zero-rate models** (`pricing:` with rate 0, local Ollama/LM Studio models) — cost nothing. A fallback chain that ends on such a model keeps the tenant able to work when the money is gone.
- **Unpriced models** (no `pricing:` block) — cost unknown, booked as 0, cannot exhaust a budget. A known loophole; the status shows their call count so the gap is visible.
- **Ungated callers** (`LlmBudgetService.UNGATED_CALLERS`): `_compaction` and `_triage`. They always run, their costs are booked normally, the limit applies at the next regular call. A session that can no longer compact runs itself dead on the context window; a half-triaged report is worse than a whole one. A property of the caller, hence a constant, not a setting.

### Enforcement

`BudgetGatedChatModel` / `BudgetGatedStreamingChatModel` sit in the decorator chain directly **outside** the accounting decorator (§4.1), attached in `AbstractChatProvider.createChat` — the same place every chat passes through; no caller can bypass the gate. Before every attempt the decorator asks the `UsageGate` (`LlmBudgetGate` → `LlmBudgetService.check`). A rejection never reaches the provider and books nothing.

**Embeddings** count into the budget, so they go through the same gate: `EmbeddingModelService.createEmbeddingModel(config, attribution)` attaches `BudgetGatedEmbeddingModel`, which asks `UsageGate.admit` before every `embed`/`embedAll`. Embedding models have (yet) no catalog entry and thereby no rate — `RagService` books them unpriced, and the gate judges with the same snapshot, so lets them pass by the rule for unpriced models. As soon as embeddings carry a rate, the gate applies without a change to the caller.

**Soft limit.** Chat costs are known only after the call, a reservation as with Fenchurch/Hotblack does not work. What is checked is the consumption booked so far: the call that exceeds the limit still runs to completion, and concurrently running calls can pass it at the same time.

**What is cached, what is not.** The limits (settings) lie 30 s in the cache — a raised budget therefore takes effect within 30 s, without invalidation across pods. Consumption comes from the counters (see above), not from a cache: a booking is immediately visible to the next check, on every pod — a cached consumption would let a whole salvo of calls through after exhaustion. Only the **report** reads the balance, and there the completed days (`[window start, yesterday]`) lie in the cache per level and window start for 5 min, so that a monthly or absolute budget does not re-sum its whole history on every call.

**Failure case.** `check` never throws: a budget that cannot be read does not block (WARN in the log) — a broken settings read must not switch off the chat.

### Rejection and resilience layer

The rejection is `LlmBudgetExceededException extends NonRetriableException` (langchain4j). The typed marker beats the text patterns of the `RetryPolicy` (where `quota` stands): **no retry** of the same model, but **advancing** the fallback chain — the next model may be a zero-rate model and go through. If the chain is exhausted and the last cause was a rejection, `ResilientChatModel`/`ResilientStreamingChatModel` pass it through **unwrapped** instead of as "All N chain entries exhausted" — the message is the answer, not a provider error.

The message is English and names level, window, consumption, limit and the setting: `Project 'research' LLM budget exhausted: 50.12 of 50.00 USD this month. Ask a project admin to raise 'ai.llm.budget.monthly'.` On **tenant level without amounts** (`Tenant LLM budget exhausted this month. Ask a tenant admin to raise 'ai.llm.budget.monthly'.`): the message reaches every session of the tenant, but the consumption of the whole tenant is only for tenant admins (the same line as `GET /usage/budget`). The tenant warning names only the share in percent. In a chat turn it ends as a turn error at the client (`Engine turn failed: …`); the process does not stay `RUNNING`.

### Warning and notice

The first warning (from `warn-percent`) and the first rejection per level, window and period go as `NOTIFY` to the **session whose call notices it** (severity `WARN` or `ERROR`), plus a WARN line in the log — once per pod. The admins of a level are **not** written to directly: the permission SPI deliberately does not list who holds a right. No automatic switch to a light model at 95 % (earlier sketch); whoever wants to keep working hangs a zero-rate model into the fallback chain.

### Turn limit (5 h / 240 messages)

A **second, independent** limit per user: how many **turns** (messages that wake an agent) they may start in a sliding window — default window five hours. It shares with the money budget identity (`CallOwnerResolver`) and counter store, nothing else; one can be set without the other, each has its own message. Counted **once per turn**, not per model call, and in the Brain — not in Iris.

Settings, likewise read only in `_tenant`, with the same cascade as the user budget:

| Key (in `_tenant`) | Meaning |
|---|---|
| `ai.llm.turn-limit.max-turns` | Turns per window; unset/`0`/invalid = unlimited |
| `ai.llm.turn-limit.window-minutes` | Window length in minutes, default `300`, `1..44640` |
| `ai.llm.turn-limit.user.<login>.max-turns` / `.window-minutes` | Override for one login, field by field |
| `ai.llm.turn-limit.user.<login>.enabled` | `false` switches the limit off for this login (also for a Trillian) |

**Where counted** (`TurnLimitService.admit`, before accepting): the WebSocket steer (`ProcessSteerHandler`, only a message addressed to the agent — a background message in a multi-user chat does not wake it), the first message at session bootstrap (rejected **before** anything is created), a Trillian speaking in its own sessions (`TrillianOwnSessions.deliver`; a message to a human does not count), and the tools `trillian_session_send` / `trillian_session_create` (the message is a turn of the sender; rejected before the session is created). **Not counted** are messages that an agent sends to other agents (Eddie `project_chat_send`, `process_steer`, `process_spawn`, skill and guard injections): that is the internal work of a turn, not a turn of the user — otherwise an order distributed across ten workers would consume ten messages. The money budget remains the limit there. A rejection is `429` or a tool error with text: `Turn limit reached: 240 of 240 turns within 5 h. The next turn is possible from about 14:35 UTC. …`.

**Counting.** A sliding window of at most 60 bucket counters per user (`quota:turns:<login>:<bucket>`), each with the window length as TTL; a check reads them in **one** round trip (`counterGetMany`, MGET) and counts only if it lets through (a rejected message consumes nothing). The window is accurate to one bucket (at 5 h: 5 minutes): the oldest bucket drops out as a whole, so a turn leaves the count up to one bucket **earlier** than the window says, never later; the length is rounded up to whole buckets. Whoever changes `window-minutes` changes the bucket size — the counters of the old size are no longer read, the window starts anew. Soft: two concurrent turns can both get the last free slot. **Display.** `GET /me` carries the own standing as `status.turnQuota` (`used`, `limit`, `windowMinutes`, `resetsInSeconds`; missing if no limit applies, it is switched off for the user, or the counter is not readable). Computed from the same counters as admission, **without** counting a turn (`TurnLimitService.usage`), and only for the caller themselves. The web UI shows it as a "Messages" bar on the chat tile (`storage-quota.md`, chat tile). Iris knows neither the 5-hour window nor a request limit any more; the earlier display from it (`providerQuota.window*`/`requests*`) is dropped. The 5-hour **money** quota that Iris used to have is the session limit (next section); the turn limit is the pure spam protection.

There is no balance behind it — if the counters are lost (Redis restart), the window starts anew, which is the right failure case for a rate limit. A counter that is not readable does not block (fail-open, WARN).

### Session limit (5 h quota)

A **third, independent** limit per user, in money: how much they may spend on priced chat calls within **one session**. A session begins with the user's **first priced call** and ends **exactly one window later** (default five hours, `ai.llm.session-limit.window-minutes`); the next priced call after that begins the next one. This is the session limit of a plan (Claude, Langdock), not a sliding window: the user sees it expire and come back. It prevents a user — with an expensive model or an agent in a loop — from consuming the monthly quota in a short time, and thereby also serves as a brake for agents (Trillian accounts are users and fall under it). The **monthly quota** remains a matter of the tenant and the provider (Iris); Iris knows neither a window nor the user.

Settings, read only in `_tenant`, with the same cascade as turn limit and user budget:

| Key (in `_tenant`) | Meaning |
|---|---|
| `ai.llm.session-limit.amount` | Amount per session (`12.5`); unset/`0`/negative/invalid = unlimited |
| `ai.llm.session-limit.currency` | ISO code in which the amount is stated, default as for the budgets; only costs in this currency count |
| `ai.llm.session-limit.window-minutes` | Length of the session in minutes, default `300`, `1..44640` |
| `ai.llm.session-limit.user.<login>.amount` / `.currency` / `.window-minutes` | Override for one login, field by field |
| `ai.llm.session-limit.user.<login>.enabled` | `false` switches the limit off for this login |

**Enforcement.** After the budget, `LlmBudgetGate` asks `SessionLimitService.check`: if the session is used up, the rejection is a `LlmBudgetExceededException` (no retry, advancing the fallback chain — as with the budget) with the text `Session limit reached: 5.20 of 5.00 EUR within 5 h. A new session can start from about 14:35 UTC. Ask a tenant admin to raise 'ai.llm.session-limit.amount'.` As with the budget: zero-rate and unpriced models and the ungated callers (`_compaction`, `_triage`) keep running. The first rejection per session goes as `NOTIFY` to the session that notices it.

**Counting.** Two counters per user in `VanceRedisMessagingService` — `quota:session:<login>:used` (micro-units) and `quota:session:<login>:start` (epoch seconds) — both with the window length as TTL. The first booked call creates them (`counterSeedIfAbsent`), every further one adds to `used` (`counterAddIfPresent`), **without** extending the runtime: the session ends exactly one window after its start, whatever happened in between. Booking comes from `LlmBudgetService.onCostBooked`, i.e. from the same source as the user budget. Unlike the budget the session has **no ledger behind it** — it is not a billing period —; if the counters are lost (Redis restart), a new session begins. Soft: the call that exceeds the limit runs to completion, and two concurrent calls can both get through.

**Display.** `GET /me` carries the own standing as `status.sessionQuota` (`usedMicros`, `limitMicros`, `currency`, `windowMinutes`, `resetsInSeconds`; missing if no limit applies, it is switched off for the user, or the counter is not readable). The web UI shows it as a "Session" bar on the chat tile (`storage-quota.md`). Renaming and deleting a user take the overrides along (`LlmQuotaOverrideService`).

### Status

`GET /brain/{tenant}/usage/budget[?projectId=…]` → list of `LlmBudgetStatusDto` (project level first, then tenant), per level the windows applying today with `limit`, `used`, `percent`, `exhausted`, `warning`, `unpricedCalls` and the unrecorded foreign-currency amounts. Without `projectId`: tenant `ADMIN`. With `projectId`: project `ADMIN` suffices; the tenant level (it carries the consumption of the whole tenant) comes along only for tenant admins. A level without a limit appears with an empty window list — "unlimited" is an answer. The user level (`LlmBudgetService.status(tenant, project, user)`) is already delivered by the service; the REST endpoint and the UI do not show it yet. The web UI shows the tenant level as a "Cost budget" card in the Insights tab "Usage & Cost".

## 5b. Power Switch (Emergency Stop)

A tenant admin switches off LLM access — for the **whole tenant** or for **individual users**. Not a budget, but an emergency stop: off means off.

### No exceptions

Unlike the budget (§5a "What is never stopped"), a switched-off switch lets **nothing** through: neither compaction nor triage, neither zero-rate nor local models. Covered are chat (sync + streaming), embeddings, image (Fenchurch), audio (Hotblack) and decisions (Zem). An emergency stop with an exception list would be a cost brake.

### Storage

In the tenant's `_tenant` project, as settings — **only the off state is written**, "on" is the absence:

| Key | Meaning |
|---|---|
| `llm.power.enabled` = `false` | Main switch of the tenant off |
| `llm.power.user.<login>` = `false` | Switch of this user off |

Switching on deletes the key. One key per user instead of a list in one setting: two admins who switch two users at the same time write two documents instead of overwriting each other. Reading happens **directly** in `_tenant`, never via the user cascade — otherwise a value in the own `_user_<login>` could cover the switch, and exactly that user must not switch it on again. The setting's description records who switched off; the time is `updatedAt`. Storage service: `LlmPowerService` (vance-shared).

### Enforcement

`LlmPowerGate` is a `UsageGate` and sits in `UsageGateChain` (`@Primary`) **before** the budget gate: a rejection names the switch, not the budget, and the budget aggregation does not run for a call that does not go out anyway. Chat and embeddings reach the gate via the decorator chain (§5a "Enforcement"); Fenchurch, Hotblack and Zem ask `LlmPowerGate.refusal` at their own entrance and report the rejection via their own error type (`DISABLED`).

**Who the user is.** The tenant switch needs only the tenant. For the user switch `CallAttribution` carries an optional `userId` (set by LightLlm; Fenchurch and Hotblack pass the user of their request directly to `refusal`); if it is missing, the gate resolves the user via the session or the process → session (session owner) and remembers the answer. The lookup happens **only** as long as at least one user in the tenant is off. A call without user, session and process (scheduler, hooks, background services) is subject only to the main switch. The resolution session/process → owner is remembered for at most 5 min (bounded cache) — a renamed login thereby drops out on its own.

**Known gap: multi-user sessions.** Because the user is resolved via the session owner, in a session with `allowMultipleClients` the switch of the **owner** applies to all participants: a switched-off participant who is not the owner continues to trigger calls in foreign sessions. This can be closed only if the engines pass the sender of the turn ([multi-user-sessions](multi-user-sessions.md), sender identity) as `CallAttribution.userId` — the tenant main switch is not affected.

**Zem.** `ZemService` asks the switch in `prepare` (with the user of the request) **and** before every provider call in `decide` — a once-prepared Wowbagger bulk run therefore stops at the next record, not only at the next run.

**Rejection.** `LlmPowerOffException extends NonRetriableException`. Unlike the budget rejection it does **not** advance the fallback chain — the switch applies to every model, so `ResilientChatModel`/`ResilientStreamingChatModel` abort immediately and pass it through unwrapped. The message names the switch and that a tenant admin switches it on again under Insights > Power. A call that is already on the wire runs to completion.

### Cache and effect time

The state is asked on every attempt, retries included. `LlmPowerSwitch` holds it per tenant in RAM; only the very first call of a tenant on a pod reads synchronously. A background tick reloads all held tenants — by **cron on the wall clock** (`vance.llm.power.refresh-cron`, default `0 * * * * *`, i.e. second 00 of every minute), not as a delay since boot: so all pods tick at the same moment, and the UI knows when a change has arrived everywhere. A tenant that has not been asked for 10 min drops out of the cache. The tick runs on a **separate** single-thread scheduler with cron in **UTC** (not on the shared Spring scheduler, where other jobs might delay it beyond the check tolerance). Every load carries a running number; a slow refresh never overwrites a newer state from the write path.

- On the pod that writes the change: **immediately** (the write path reloads).
- On all other pods: with the next tick.
- User maintenance: the handler `llm-power-user-switch` (user-maintenance) deletes `llm.power.user.<login>` on `user delete` and carries it over to the new login on `user rename` — a rename does not switch a switched-off user back on.
- Failing refresh: the last known state stays — a Mongo hiccup neither switches off nor on again. Failing **first** load: the call goes through and nothing is cached.

### REST and UI

`GET /brain/{tenant}/llm-power` → `LlmPowerStatusDto`; `PUT /brain/{tenant}/llm-power` and `PUT …/llm-power/users/{userId}` with `{ "enabled": … }`. All three require tenant `ADMIN`. The response carries **both views**: `enabled` (stored, freshly read without touching the cache) and `effectiveEnabled` (what the answering pod currently enforces), per user likewise. Plus `serverTime` and `verifyAt` = next tick + 2 s grace (the tick needs a moment to read; checking at second 00 would be a race). The user list comprises all users of the tenant plus switched-off logins that no longer exist — so that they can be switched on again.

Insights tab **"Power"**: large round main switch (green on, red off; switching off asks for confirmation), below it the users with a switch each, search and filter "only switched off", refresh button. After a click the color changes immediately, a spinner runs; the UI waits `verifyAt − serverTime` (relative to the server clock, a deviating client clock does not matter), then reads again and removes the spinner as soon as stored and enforced state match — otherwise again every 2 s, at most five times, after that the hint "not confirmed". Which pod answers the check does not matter: all tick in the same second.

---

## 6. Local LLM as Free Tier

```yaml
tenant:
  llm_providers:
    - provider: local_ollama
      model: llama-3.3-70b
      endpoint: http://localhost:11434
      api_key: null
      priority: 99
      capabilities:
        planning: adequate
        execution: limited
        light: good
```

Free accounts without a key of their own use only the local LLM. Projects with a grant budget use cloud LLMs. The fallback to local works transparently. A local model carries an explicit zero rate in the `pricing:` block — so it stays reachable even when the cost budget is exhausted (§5a).

---

## 7. Model Routing per Task Type

| Task type | Typical model | Why |
|----------|-----------------|-------|
| **Tree planning** | Strong (Claude Sonnet) | Tree structure needs reasoning |
| **Extract** | Medium (Gemini Flash) | Simpler |
| **Analyze / verify** | Strong | Needs critical thinking |
| **Synthesize** | Strong | Creative + analytical |
| **Tag / classify** | Light (local LLM) | Simple categorization |
| **Brain linker** | Medium | Many calls, budget-friendly |

Configurable per account, project and think process:

```yaml
engine:
  id: tp_12
  llm_overrides:
    extract: gemini-2.5-flash
    synthesize: claude-sonnet-4
```

Preferences cascade for model choice: think-process override → project preferences → account preferences → tenant default.

---

## 7a. Model Characteristics: Context Discipline vs. Training Trust

Models of the same performance class behave with **differing discipline** when tool outputs or user corrections contradict their training snapshot. For Vancetope this is not academic — the architecture is designed so that workers fetch fresh data and the model *synthesizes* an answer from it. If the model ignores the fresh data in favor of its training, the whole research pipeline is ineffective.

### Two dimensions

| Dimension | Description | Failure mode |
|---|---|---|
| **Context discipline** | How strongly does the model respect the content of its context window (tool outputs, earlier assistant replies with source citations, user corrections) against its training? | The model rejects fresh facts as "not official" / "does not exist", although its own web research proved them one message earlier |
| **Tool-loop persistence** | Does the model manage to sustain a multi-step tool loop through to the answer (decompose → call recipe → use result)? | The model runs dozens of LLM calls without a single tool call, because it "knows" what the answer is |

### Observed profiles (as of 2026-06-15)

This table is **empirical**, not exhaustive. It is based on Vancetope-internal research sessions (see `analysis/sess_*/COMPARISON.md` for the underlying traces) and is explicitly allowed to be falsified as soon as vendor releases change the behavior. Model character drift is real — Anthropic / OpenAI / Google patch tool-use behavior regularly.

| Model | Context discipline | Tool-loop persistence | Vancetope recommendation |
|---|---|---|---|
| `gemini:gemini-2.5-pro` | **Weak** — known training-override bias on factual questions | Medium | Codegen / boilerplate / language translation. **Do not** set as the default `analyze`/`web` alias for research workflows. |
| `gemini:gemini-2.5-flash` | Weak (same bias mechanism as Pro) | Strong | Cheap tier for classification, tag recognition, inbox triage — where training knowledge delivers the answer anyway |
| `cortecs:gemma-4-26b-a4b-it` | **Strong** — explicitly documents its own conflicts between research and training, decides for the research | Strong | Research default, suitable for the `analyze` / `web` / `code` alias |
| `cortecs:deepseek-v4-pro` | Strong (in observed sessions) | Strong | Frontier research, deep think (Marvin) |
| `anthropic:claude-sonnet-4-6` | Strong | Strong | Frontier research, deep think — preferred when budget is available |
| `anthropic:claude-opus-4-7` / `4-8` | Strong | Very strong | Premium research, agentic tool loops |
| Local Ollama models (qwen3:30b, gemma4:31b-mlx, …) | Variable per model — test | Variable | Free tier; verify suitability per model before setting them on a research alias |

### Consequence for recipe defaults

Vancetope recipes have a sensible default model alias (`default:analyze`, `default:web`, `default:deep`). Tenant operators configure the *binding* of these aliases. The recommendation to operators:

- `default:fast` may be a model with weak context discipline (classification / triage profit from training trust)
- `default:analyze`, `default:web`, `default:deep` **should** be bound to models with strong context discipline, otherwise Ford workers and Marvin trees are self-occupation theater

In Vancetope v1 this is **not** enforced by an automatic selector — tenants have their own provider contracts. The character information in this table is decision aid for `init-settings-*.yaml` and web UI setting forms, not code.

### Symptoms in the trace (diagnosis heuristic)

If a tenant complains about poor research results, check in this order:

1. **Tool-loop persistence** — how many LLM calls per tool call? If the ratio is > 20:1 in a Marvin/Ford session: the model is occupying itself. Switch.
2. **Context discipline** — search the final reply for phrases like "does not exist", "not publicly available", "no official model", although earlier assistant replies or tool results prove the opposite. If such a passage is found: the model overrides context with training. Switch.
3. **Source attribution** — a final reply without `[source: url]` anchors on research tasks means: the model did not take its own tool outputs seriously as evidence. Marginal case — can predict symptom 2.

### What this table does NOT do

- **No** general "model A is better than model B" ranking. Gemini 2.5 Pro is excellent for many tasks (code generation, language, multi-modal); just not for research workflows that have to reconcile fresh facts against training.
- **No** promise that the profiles stay stable. Vendor updates can reverse behavior within weeks.
- **No** default measure — operations decides per tenant what binds.

---

## 8. Multi-Provider Failover

```
Provider A (priority 1) → error → retry → error
  → Provider B (priority 2) → success
  → Log: "Failover from anthropic to google"
```

```yaml
llm_config:
  failover:
    max_retries: 2
    retry_delay_ms: 2000
    fallback_enabled: true
    fallback_to_local: true
```

### 8.1 Empty completions — retryable vs. deterministic

`ResilientStreamingChatModel` retries not only exceptions but also **successful but empty** completions (no text, no tool call) — those arrive via `onCompleteResponse` and would never reach the exception path. Two causes, two treatments:

| Case | Symptom | Treatment |
|---|---|---|
| Provider glitch / model collapse | empty, `finish` ≠ `LENGTH` (e.g. Gemini with `STOP`) | retry, max. 3 attempts with backoff, then chain advance |
| Output cap exhausted | empty, `finish = LENGTH` | **no** retry — chain advance directly, otherwise deliver the empty response |

The `LENGTH` case is deterministic: the model has used up its `max_tokens` budget (for reasoning models typically entirely in `reasoning_content`), an identical re-request runs into the same wall. Retries cost only tokens and wall-clock there. Chain advance remains allowed — a fallback entry can carry a larger cap and save the turn.

In both cases the empty response is delivered to the caller **unchanged** (including `finishReason`), not turned into an error. The engine decides what becomes of it.

**Engine side: `StreamedReply`.** Engines no longer reduce a completion directly to its `AiMessage` — that threw away the `finishReason`, exactly the information with which the two cases can be told apart. Instead `StreamedReply` (`vance-brain/.../ai/`) encapsulates `message` + `finishReason` + `maxOutputTokens` (the latter read from the request, not from the model config — the user should see the value that was really on the wire) and offers `isEmpty()`, `atOutputCap()` and `emptyReplyMessage(collapseMessage, stateNote)`. The truncation text is worded **once** there (diagnosis + knobs are the same everywhere); the non-truncation wording stays per engine, because how it is parked and whether a rephrase helps at all differs.

Consumers:

- **Frankie** — persists the assistant message and parks `BLOCKED`.
- **Trillian control** — has, *in addition* to the resilience layer, a one-time retry of its own; it is skipped on `LENGTH` and the message says "output limit" instead of "rephrase the question". Exit stays `IDLE`.
- **Trillian user** — headless, a silent turn is normal and there is no user to notify. Instead of a message there is a WARN line on `LENGTH`, so that the config cause does not vanish in the log as a "quiet turn".

### 8.2 Retry budget for unattended runs

The **sync path** (`ResilientChatModel`: Jeltz, Marvin, Slartibartfast, compaction, `LightLlmService`) waits between attempts with `Thread.sleep` — the standard `RetryPolicy` (5 attempts, 5/10/20/40 s) thus holds a thread for minutes if the backend fails. In a chat, a human waits, seeing the retry message; in an **unattended** run (scheduler, event, workflow, hook) the thread holds the pod's shared fire executor (see [scheduler.md](scheduler.md) §4) and is of use to nobody. The streaming path schedules its pauses via a shared scheduler and holds no thread.

`EngineChatFactory` therefore sets for processes with `TriggerOrigin.kind` ∈ `SCHEDULER`, `EVENT`, `WORKFLOW`, `HOOK` the total budget `AiChatOptions.syncCallDeadline`: `vance.llm.unattended-deadline`, default `PT60S`, `PT0S` switches it off. A retry starts only if the remaining budget is larger than its pause (5/10/20/40 s); 60 s therefore means four attempts and about 35 s, any value above 75 s changes nothing for a quickly failing backend. Processes of `USER`/`TOOL` and without origin stay unlimited; a value set by the caller wins.

- **Per `chat()` call**, not per process: a run with several calls can take a multiple.
- **Limits how long retrying continues.** A running request ends with its HTTP timeout.
- **No origin on children:** only the process spawned by the trigger carries it, not its workers.

Isolation between tenants (bulkhead) and a breaker per endpoint are planned, not built: `planning/archive/llm-unattended-resilience.md`.

---

## 9. LLM Usage Dashboard

**Built (v2):** two levels, one write path.

**Recorded at the seam, not at the call site.** A `UsageAccountingChatModel` sits as a decorator in the model chain, attached in `AbstractChatProvider.createChat` — the only place through which every chat is built. It lies **inside** `ResilientChatModel` and **below** the trace log and thereby sees every attempt: retries, chain fallbacks, aborted streams and failed attempts, all of which were invisible before. Before, the callers booked themselves, and whoever did not book did not exist — Jeltz (and thereby Magrathea's `agent_task`), Agrajag, Eddie's LLM triage and the Cortex deep validate ran completely unaccounted.

**Who pays is a mandatory parameter.** `createChat(config, options, attribution)` takes a `CallAttribution` (`vance-shared`, one object instead of six loose fields, unwrapped down to the ledger write). A caller that does not supply it is a compile error. **Not to be confused with `AiChatOptions.tenantId/projectId`** — those say against which level the model catalog resolves (a tenant-pinned process deliberately leaves `projectId` empty there), while the billing must still name the project that consumed the tokens. Two questions, two fields.

Instead of `engineName` the dimension is called **`caller`**: think engines under their name, everything else names itself — `_light` (single-shot helpers: discovery, follow-up, title gen), `_triage`, `_compaction`, `_fenchurch` (images), `_rag` (embeddings), `_deep-validate`. "Engine" had not been accurate for a while. Not `source`: that word means the opposite direction in this tree (Zarniwoop/Centauri/Jaglan — foreign data coming in).

**Two levels, two lifetimes:**

- **`llm_usage_daily`** is the billing: one bucket per `(tenant, UTC day, project, caller, recipe, model, currency, kind)`, counted up live by an atomic `$inc` upsert (deterministic `bucketId` = the key itself, hashed; duplicate-key race → one retry). No nightly job, no lease, no watermark — and "today" is complete, instead of needing a permanent special treatment in the report. Default retention: forever.
  **Amounts are integer micro-units** (`cost*Micros`, 1e-6 of the currency), no `double`. These fields are added by `$inc` once per attempt and never recomputed — and when the detail rows are gone after 60 days, they are the only remaining evidence. IEEE-754 accumulation is lossy *and* order-dependent; irrelevant for a diagnostic counter, not for the number on the invoice. `LlmUsageService.toMicros/fromMicros` are the only converters, conversion happens only on read. The detail rows keep `double` — nothing sums there. Migration: `2026-08-24_001`.
- **`llm_usage_records`** is the diagnosis: one row per attempt with session/process/attempt/rate snapshot. Short-lived (60 days success, 14 days failed attempts) and switchable off by setting — which has been possible only since the daily balance became the billing.

Retention via the cascade (`usage.retentionDays`, `usage.detailRetentionDays`, `usage.detailRetentionDaysFailed`) plus TTL index, as with the Megadodo feed. Detail is tri-state (`>0` days / `0` forever / `<0` do not write at all), the daily balance bi-state — billing is not switched off via a number.

**One ledger for all three kinds** (`kind: chat | embedding | image`). Images book, in addition to the quota collection `image_call_records`, a ledger row from `costUsd`; the two must **never** be added, because the quota deliberately also counts `pending` reservations — a reservation is not cost. Embeddings are booked per `embedAll` batch, with real token counts, but **unpriced**: the catalog knows only `kind: chat|image`, and an invented rate would be worse than a visible gap.

**Coverage is reported, not smoothed.** A model without a `pricing:` block is *unknown*, not *free*; the row carries real tokens and 0 cost, and the bucket counts `unpricedCalls`, so that the report can say "the amount covers 94 % of the calls". To make "no block" unambiguously mean "price missing", locally running models (ollama/lmstudio) declare an **explicit zero rate**. Failed attempts count separately and never go into the amount.

One step below lies `unmeasuredCalls`: a successful call for which the provider reported **no** token counts at all (some Ollama/LM Studio endpoints). Such calls were at first *discarded* — "a zero row adds no information". The discarded information was that the call **took place**: the endpoint vanished completely from the report, and a missing row reads as "nothing ran there". Now it is booked and marked. The difference to `unpricedCalls` is the open question: there the *rate* is missing, here the *tokens*.

Read side: `GET /brain/{tenant}/usage/{summary,by-project,by-model,by-caller,by-recipe}` (tenant `ADMIN`, `by-engine` remains as an alias), rendered in the Insights tab "Usage & Cost". All five are projections of the same bucket key, summed over buckets instead of over millions of individual rows — which is why even a multi-year window is answerable. `detailHorizon` in the DTO says from when on there is still drill-down; it is read from the oldest existing detail row, not computed from the setting (that would lie after every change).

`LlmCallTracker` keeps the live HUD and the Prometheus counters — those need the process and are not billing.

The following mockup is the **target sketch** — the budget rows in it are meanwhile built as cost budgets (§5a, card "Cost budget"), the breakdown per account is not:

```
Token Usage — Today (Account: Wile)
  ├── Total: 142k / 500k (28%)
  ├── By Project:
  │     Transformer Review: 89k / 5M monthly (1.8%)
  │     Vancetope Architecture: 53k / no project limit
  ├── By Provider:
  │     Anthropic (project key): 89k
  │     Google (personal key): 53k
  └── Estimated daily cost: $0.48

Token Usage — This Month (Project: Transformer Review)
  ├── Total: 890k / 5M (17.8%)
  ├── By Account:
  │     Wile: 540k
  │     Sarah: 350k
  └── Estimated monthly cost: $3.20
```

---

## 10. Summary

```
LLM credentials + quotas on every level:
  Account → Project → Team → Tenant → Local

Per call:
  1. Determine the model (purpose → preferences cascade)
  2. Find provider + key (credential cascade)
  3. Check the cost budget (tenant + project, all that are set must have headroom — §5a)
  4. Instantiate a fresh ChatClient
  5. Execute the call
  6. Track usage on all levels
```

> **Every LLM call is a fresh client.**
> Credentials and budgets can lie on account, project, team or tenant.
> All applicable cost budgets are checked and charged at the same time.

---

## 11. Implementation Phases

| Phase | What |
|-------|-----|
| **v1** | One provider, one key (environment), global tracking |
| **v1.5** | Account-level keys, provider resolution, quota per account |
| **v2** | Project-level keys + quotas, multi-provider, failover |
| **v2** | Local LLM as free tier, model routing per task type |
| **v3** | Team/tenant-level sharing, usage dashboard, warnings |
| **v3** *(built 2026-10-16)* | Cost budgets tenant + project (day/month/absolute), gate in the decorator chain, warning/rejection as NOTIFY, status REST + Insights card (§5a) |

---

*See also: identity-credentials | [architecture-scopes-clients](architecture-scopes-clients.md) | [execution-modes-trigger](execution-modes-trigger.md)*
