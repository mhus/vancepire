# Vancetope — Settings System

> A uniform, typed settings system for all configuration.
> Core principle: everything is a setting with a type. Secrets are encrypted. No separate config/secret system.
> See also: identity-credentials | [llm-resource-management](llm-resource-management.md) | [architecture-scopes-clients](architecture-scopes-clients.md)

---

## 1. Design principle

No separate config system and secret system. Everything is **typed settings** on different scope levels. The two encrypted types (`password`, `hidden`) are stored encrypted and never returned in plaintext. Everything else is transparently readable.

Like GitHub repository settings or K8s ConfigMaps + Secrets — but in one system.

---

## 2. Setting types

| Type | Storage | Return via API | Example |
|-----|------------|-----------------|---------|
| `string` | plaintext | plaintext | `project.name = "Literature Review"` |
| `int` | plaintext | plaintext | `ai.fenchurch.daily_images = 50` |
| `double` | plaintext | plaintext | `linker.confidence_threshold = 0.7` |
| `boolean` | plaintext | plaintext | `features.brain_linker_enabled = true` |
| `hidden` | **encrypted** | **`"[set]"`** (masked) | `deploy-token` (a script resolves it) |
| `password` | **encrypted** | **`"[set]"`** (masked) | `smtp.password`, `ai.provider.default.apiKey` |

### 2.1 Two dimensions: value type and protection class

The enum carries two things. `string`/`int`/`double`/`boolean` say **how the value is
parsed**. `hidden` and `password` are not value types, but
**protection classes over a string** — a stretch of increasing protection:

```
string  →  hidden  →  password        increasing protection
```

Cleanly modeled they would be a flag on every type. As an enum step they fit into
the existing concept; the price is that there is **no protected `int`/`boolean`**
(practically irrelevant, but the boundary). Two predicates on
`SettingType` are exactly the thresholds on this stretch, both monotonic:

| Level | `encrypted()` — encrypted at rest | `referenceReadable()` — resolvable for dynamic elements |
|---|---|---|
| `string` (and the other value types) | no | yes |
| `hidden` | **yes** | yes |
| `password` | yes | **no** |

A future level is slotted in by saying between which thresholds
it lies — append, set predicates. No further comparison in the code.

### 2.2 Rules for both encrypted types

- Are encrypted on writing (AES-256, master key from environment) —
  the only write path is `setEncryptedSecret`, the generic `set()` rejects them
- Are **never** returned in plaintext on reading via API, only `"[set]"`
- Are decrypted **only internally** in the brain, at the moment of the tool/LLM call
- **Never** appear in logs, chat output, think process results or exports
- Can be overwritten and deleted, but not read
- Empty input means "do not change", not "explicitly empty" (§4)
- Both share the **ciphertext format**: a type change `password` ↔ `hidden` is
  a pure type update, the value does not have to be re-entered

### 2.3 `password` vs. `hidden` — who reads the value

The only difference, and it decides about the **reader**, not about the
encryption:

- **`password`** — a real secret. Read by compiled server code
  (LLM provider keys, `vault.clientSecret`) **and by connectors**: an
  SMTP/IMAP tool document, a REST or MCP tool pack. For **dynamic
  elements** — agents and scripts — it is neither readable nor writable.
- **`hidden`** — encrypted, but additionally resolvable by dynamic elements:
  `vance.secret(…)` in a script, a `secrets:` block in compose,
  a secret provisioned via `vault_secret_generate`.

**A connector is not a dynamic element**, even if its config contains a
`{{secret:…}}` reference — that is operator configuration. Therefore
an SMTP password or a Jira token stays `password`: **usable, but invisible to agents
and scripts.** That is precisely the point of the two types. If every
reference counted as "dynamic", every configured tool credential would become `hidden`
and `password` would remain only for compiled code — the distinction would be worthless.

A dynamic element that meets a `password` setting fails with
a **named error** instead of an empty substitution. The question when
choosing is therefore not "how secret is it", but **"does a script or a
compose task have to resolve the value itself"**.

The distinction is deliberately **not a permission**: an agent acts with the
`SecurityContext` of the human, so no role check can separate "the human
typed the value" from "the model called a tool". Details,
write rules and the derivation: [`vault-access.md`](vault-access.md) §4 as well as
`planning/setting-type-hidden.md`.

#### Reserved keys — the second barrier

Because connectors read `password`, the **type** is no longer what keeps a
reference away from `ai.provider.<instance>.apiKey`. A tool document declares
its target URL directly next to its headers; a reference to the provider key in the
header would thus send it wherever the document points. Connector documents
lie in the reserved `_vance/` namespace and need ADMIN to write — that
is an authorization boundary, not a containment boundary.

Therefore `SecretReferenceKeyPolicy` checks **before every lookup** and on **both**
paths (`resolve` as well as `resolveForConnector`) the key name against
`vance.settings.secret-reference-deny-keys` (default `ai.provider.*,vault.*`). A
hit throws — like the type violation — a named error, no empty
substitution. The list is separate from `vance.settings.agent-write-deny-keys`
(same grammar, same default): "an agent must not write that" and
"no reference may resolve that" are different questions, and a shared
list would mean that hardening one side silently changes the other. Both
are operator properties from `application.yml`, **not** settings — otherwise
an agent with settings write rights could extend its own reach.

The `vault:` scope is exempt: its key names an entry in the
namespace of the vault, not a setting.

#### Write protection — three layers, one operator escape

The read protection through reserved keys concerns only the `{{secret:…}}` resolution.
The **write side** has an analogous but independent protection — the core
of the interface between brain (policy-bound) and `anus` (operator escape):

**Layer 1 — hard-coded system namespace.** Keys with the prefix
`vancetope.` are marked in the code as operator settings. They are never
writable via the normal `set` path, neither in `_tenant` nor in user projects.
The prefix is in the code (`VancetopePolicy.SYSTEM_KEY_PREFIX`) — not
overridable via YAML, so that a deployment configuration cannot accidentally
deactivate the protection. Thus an agent cannot give itself
write permission on operator settings.

**Layer 2 — tenant deny list.** Setting `vancetope.denied.tenant` in the
`_tenant` project. A comma-separated list of patterns (same grammar
as `vance.settings.agent-write-deny-keys` — exact key or prefix with `*`).
`set` into the `_tenant` project throws `SecretAccessDeniedException` if the key
matches one of the patterns. Held by the cache in the `SettingService` and refreshed via
writes of `vancetope.denied.tenant`.

**Layer 3 — project deny list.** Setting `vancetope.denied.project`, same
grammar. `set` into a user project (every `referenceType=project` scope that is
not `_tenant`) throws if the key matches one of the patterns. This protects
against the case that an operator may configure operator settings in `_tenant`,
but non-project-own defaults are overwritten via a user project.

**Force escape for anus.** `anus` (admin shell) bypasses the lists with the
`forceSet` family: `forceSet`, `forceSetAs`, `forceDelete`, `forceDeleteByPrefix`,
`forceSetEncryptedSecret`, `forceSetEncryptedPassword`, `forceGetStringValue`.
These methods check **nothing**: the operator may write every key, also
every `vancetope.*` key (that is how such settings arise in the first place, e.g. the
deny lists themselves or `vancetope.model.source`). The protection applies to the
`set` path that brain, agents and admins use; the admin shell is the
operator access and protected by password.

**Why separate read and write protection policies?** As with
`agent-write-deny-keys` vs. `secret-reference-deny-keys`: folding the
two lists into one would result in hardening one side silently
changing the other. "Nobody may read that" and "nobody except anus may
write that" are different questions.

**Diagnostic view.** `anus` writes the deny lists via `forceSet`, reads them
for reports via `forceGetStringValue`/`forceFindAll` — the normal `getStringValue` path
filters `vancetope.*` out of the user view, which is consistent with the
protection of the configuration from the user.

**Example flow:**

```yaml
# _tenant project, set via anus forceSet:
vancetope.denied.tenant: "ai.llm.budget.*,storage.quota.*"
vancetope.denied.project: "billing.*,internal.*"
```

```java
// In brain — fails:
settingService.set(tenant, "project", "_tenant", "ai.llm.budget.daily", "100", INT, null);
// → SecretAccessDeniedException("ai.llm.budget.daily",
//     WRITE_TENANT_DENY_LIST, "matches vancetope.denied.tenant in _tenant")

// In anus — goes through:
settingService.forceSet(tenant, "project", "_tenant", "ai.llm.budget.daily", "100", INT, null);
```

**Cache.** The lists are cached per tenant and process for 30 s
(`VancetopePolicy.CACHE_TTL`, a `TtlTenantCache`). anus is a process of its own
— a change that anus writes via `forceSet`/`forceDelete` thus reaches
every brain pod at the latest after this TTL; in the writing process itself
the entry is discarded immediately. A cross-process invalidation does not
exist deliberately: for an operator setting 30 s suffice.

**All write paths, not only `set`.** The policy applies to every path that stores a value
in the brain:

- `setAgentSecret` (agent tools like `vault_secret_set`) checks it in addition to
  `agent-write-deny-keys` — an agent can thereby write neither a blocked key nor
  a `vancetope.denied.*` list.
- `storeServerEncrypted` (kit import of an already server-encrypted blob)
  checks it, although it writes past `set`.
- `deleteByPrefix` checks **every** key that the prefix covers — not the
  prefix string. Otherwise `"oauth."` would remove a blocked
  `oauth.provider.apiKey`, and `"v"` the deny lists themselves. One rejected key
  rejects the whole deletion. `forceDeleteByPrefix` analogously checks every key against
  the system namespace.

The policy does not distinguish between user and server writes in the
brain: if an operator blocks a key that the server itself maintains (e.g.
`oauth.*`, which the token refresh writes), this write fails too. The
lists therefore belong on keys that only humans set.

**Read view in anus.** `findAll`/`findByKey` filter out `vancetope.*`;
`anus setting list` uses `forceFindAll`/`forceFindByKey` so that the operator
sees the lists that he writes.

---

## 3. Scope levels

Settings are **project attributes**: every setting hangs on a project (or a think process). Tenant and user scopes are syntactic sugar — they collapse onto the `_tenant` system project or the per-user `_user_<login>` projects.

### Storage layer (what really stands in Mongo)

Only two `referenceType` values are persisted:

| `referenceType` | `referenceId` | Meaning |
|---|---|---|
| `project` | `_tenant` | Tenant-wide defaults |
| `project` | `_user_<login>` | Per-user settings |
| `project` | `<projectId>` | Project-specific |
| `think-process` | `<processId>` | Innermost — only for the lifetime of the process |

### Wire layer (what the admin API shows)

The `AdminSettingsController` maps wire ↔ storage transparently. The UI continues to see four reference types and need not know anything about the `_tenant`/`_user_<login>` trick:

| Wire `referenceType` | Wire `referenceId` | mapped to storage |
|---|---|---|
| `tenant` | (any) | `project / _tenant` |
| `user` | `<login>` | `project / _user_<login>` |
| `project` | `<projectId>` | passthrough |
| `think-process` | `<processId>` | passthrough |

Reads translate the storage reference back into the wire form. That is also the reason why `tenant` settings continue to exist in the UI — only the persistence was consolidated.

### Resolution — two separate cascades

`SettingService` exposes **two** lookup APIs, with different scope. They are deliberately separate so that per-user preferences do not accidentally override tenant/project defaults for security-relevant keys (LLM provider, API keys).

#### a) Project cascade — `getStringValueCascade(tenantId, projectId, processId, key)`

Inner-to-outer, first hit wins. **No user layer**:

```
1. Think process tp:                  storage think-process/tp
2. <projectId> project (e.g. "p"):    storage project/p
3. _tenant project:                    storage project/_tenant
4. → null
```

For everything related to the worker context: `ai.*` (provider, model, aliases, API keys), `web.*` (search keys), `memory.*` hints. A cascade variant for passwords exists as `getDecryptedPasswordCascade(...)` — same order.

#### Empty vs. unset — `""` breaks the cascade, `null` does not

The cascade does **not** ask "is there a non-empty value here?", but "is the key set here?". Thus three states per layer are distinguishable, and the middle one is the important one:

| State of the layer | Cascade |
|---|---|
| Key does not exist | continues outward |
| Key exists, value `null` | continues outward |
| Key exists, value `""` | **stops here** and returns `""` |

`""` is thus the canonical representation for **"explicitly nothing at this level"**. Consumers uniformly treat blank as "not configured" and fall back to their own default (`ChatBehaviorBuilder.resolveBaseUrl` → `null` → provider default; `getIntValue`/`getBooleanValue*` → `defaultValue`). The effect: an inner layer can **switch off** an outer value without replacing it — e.g. the tenant routes OpenAI traffic via a company proxy (`ai.provider.openai.baseUrl`), a project runs with `""` against the real provider default.

There is **no placeholder sentinel** for this (no `-`, no `__none__` at this level). A magic value would have to be known by each of the dozens of cascade consumers and would elsewhere come through as a literal. Whoever wants to write explicitly empty writes `""`:

- **Setting forms:** clear the field — the form engine decides based on the live layer between `DELETE` (own override) and `WRITE ""` (inherited), see [setting-forms.md §6.4](setting-forms.md).
- **Admin REST / raw editor:** `PUT .../admin/settings/{referenceType}/{referenceId}/{key}` with `{"value": "", "type": "STRING"}`. `value: null` (or omitted) on the other hand creates a row that **continues to cascade** — that is rarely what is meant.

**Exception encrypted types (`password`/`hidden`):** there an empty input means "do not change", not "explicitly empty" — a credential is never cleared by an empty input (see §2.2).

#### b) User API — `getUserStringValue(tenantId, userId, key)` and `getUserStringValueWithDefault(...)`

A direct read in the `_user_<login>` project. **No project layer**, optional fallback to `_tenant`:

```
getUserStringValue(tenantId, userId, key) :=
  storage project/_user_<userId>
  → null (no fallback)

getUserStringValueWithDefault(tenantId, userId, key) :=
  1. storage project/_user_<userId>
  2. storage project/_tenant              (no <projectId> layer!)
  3. → null
```

For purely per-user preferences that should **not** be mixed with the project context: `webui.language`, `display.timezone`, `telegram.conversation_id`, `notification.channel`, terminal theme, … The `<projectId>` layer is deliberately skipped — otherwise switching to another project would unexpectedly "change" the UI language or the displayed time.

#### Language: three settings, three cascades

Language splits into three concepts with different cascades. Resolved via `LanguageResolver`:

| Setting | Meaning | Cascade |
|---|---|---|
| `webui.language` | UI chrome (buttons, labels). | User-only (no cascade). |
| `chat.language` | Language in which the assistant answers/listens. | `think-process → _user_<userId> → <projectId> → _tenant` — the user default can be overridden by a project (e.g. an English code review project for a German-speaking user). |
| `content.language` | Language in which documents/insights/memory entries are written. | `think-process → <projectId> → _tenant` — deliberately **without** a user layer, because content belongs to the project (otherwise a project with documents in three languages depending on the author). |

Default fallback: configurable via the property `vance.language.default` (`application.yml`), code default `en`. `LanguageResolver` falls back to this value if no scope setting applies — local installations thus set an installation-wide default language (e.g. `de`) without maintaining per-user settings. The fallback acts via the **defaulting** methods `chatLanguage()` / `contentLanguage()` (wizard/template/setting form rendering). The **nullable** `findChatLanguage()` / `findContentLanguage()` remain unaffected (`null` on true absence). The MemoryContextLoader renders both languages in a `## Languages` block in the system prompt — engines thereby get the right language context without further ado. **Note:** `formatLanguageBlock` uses the `find*` resolution and stays empty if the setting is missing ("no opinion") — the `vance.language.default` fallback thus controls the rendering defaults, but (not yet) the engine language block; letting it apply there is a deliberate behavior change that belongs with the switch of the prompts to English (see `planning/archive/prompt-language-english-migration.md`). The historical `context.language` key no longer exists; a migration is "manual" (replace settings rows, the resolver does not read the old key).

#### Timezone: `display.timezone`

The timezone to be displayed for the user is a single per-user setting `display.timezone` (IANA ID, e.g. `Europe/Berlin`), resolved via `TimezoneResolver` via `getUserStringValueWithDefault` — cascade `_user_<userId> → _tenant`, code fallback `UTC`. Consumers:

- the **current-date block** in the prompt (renders in the user zone instead of the server zone — see [prompt-caching](prompt-caching.md) §5b),
- the **`current_time`** tool (default zone without an explicit `zone` parameter),
- the **scheduler** (`scheduler_set` writes the user zone into the YAML on creation — [scheduler](scheduler.md) §10c).

The `PromptDateContextResolver` (vance-brain) lifts `process → session → userId` for that and is headless-proof. `display.timezone` is set in the web UI profile (timezone selector with browser-default seed on first load) or in the foot CLI via `/timezone`; both write via the self-service `PUT /brain/{tenant}/profile/settings/display.timezone` path (the key is in the profile allowlist).

For passwords analogously: `getDecryptedUserPassword(tenantId, userId, key)` — direct, no fallback (per-user secrets are explicit).


---

## 4. Data model

### MongoDB collection: `settings`

```javascript
{
  _id: ObjectId,
  tenantId: "acme",
  referenceType: "project",                  // project | think-process
  referenceId: "_tenant",                     // see storage layer §3
  key: "ai.providers.anthropic.api_key",     // dot notation, hierarchical
  type: "PASSWORD",                          // STRING | INT | LONG | DOUBLE | BOOLEAN | HIDDEN | PASSWORD
  value: "enc:aes256:...",                   // for PASSWORD/HIDDEN encrypted, otherwise plaintext
  description: "Anthropic API Key",          // optional, for UI/docs
  createdAt: ISODate,
  updatedAt: ISODate
}

// Compound index:
// { tenantId: 1, referenceType: 1, referenceId: 1, key: 1 }  — unique
```

### Bootstrap order

So that settings can be written into the `_tenant` project, the project must already exist for settings operations. Two paths:

- **Demo tenant `acme`:** `InitBrainService` calls `homeBootstrapService.ensureVance(ACME)` directly before `InitSettingsLoader.loadIfPresent()` — the loader lands its YAML entries in `(project, _tenant)` without the caller needing to know.
- **Other tenants:** `_tenant` is created lazily on the first user login via `AccessController` (idempotent), before settings can be set via the admin REST.

---

## 5. Naming conventions (keys)

Dot notation, grouped by area:

### Preferences (per-user)

```
display.timezone                     string     "Europe/Berlin"
webui.language                       string     "de"
chat.language                        string     "de"
```

Per-user keys (storage in the `_user_<login>` project, cascade user → `_tenant`). `display.timezone` + `webui.language` are writable via the self-service profile endpoint; see §3b.

### LLM

```
llm.default_model                    string     "claude-sonnet-4"
llm.planning_model                   string     "claude-sonnet-4"
llm.execution_model                  string     "claude-sonnet-4"
llm.light_model                      string     "gemini-2.5-flash"
llm.providers.anthropic.api_key      password   "sk-ant-..."
llm.providers.anthropic.priority     int        1
llm.providers.google.api_key         password   "AIza..."
llm.providers.google.priority        int        2
llm.providers.ollama.endpoint        string     "http://localhost:11434"
llm.failover.enabled                 boolean    true
llm.failover.max_retries             int        2
llm.failover.fallback_to_local       boolean    true
```

### Credentials (external services)

```
credentials.jira.type                string     "oauth2"
credentials.jira.access_token        password   "eyJ..."      # the Jira connector uses it
credentials.jira.refresh_token       password   "dGhp..."
credentials.jira.instance_url        string     "https://acme.atlassian.net"
credentials.google_drive.type        string     "oauth2"
credentials.google_drive.token       password   "ya29..."
credentials.slack.webhook_url        password   "https://hooks.slack.com/..."
```

### Features

```
features.brain_linker_enabled              boolean    true
features.auto_continue                     boolean    false
features.max_think_processes_per_project   int        20
features.max_concurrent_think_processes    int        5
```

### Think process defaults

```
process.stop_after_each_task         boolean    true
process.max_depth                    int        5
process.allow_dynamic_children       boolean    true
process.auto_promote_results         boolean    false
```

### Connectors

```
connectors.sync_interval_minutes     int        60
connectors.max_per_project           int        10
```

### Routing

```
routing.fallback.recipe              string     hactar
```

Recipe name that is spawned on a selector-routed `process_spawn`
when the trigger-gated selector returns NONE (the user text triggers no
special recipe). Empty string = no fallback (the caller gets NONE
back and decides itself). See
[recipe-routing.md](recipe-routing.md) §6.

---

## 6. API

### Reading settings

```
GET /api/settings?scope=account/acc_mike
  → All settings of this account (passwords masked)

GET /api/settings?scope=project/proj_5&key=llm.*
  → All LLM settings of this project

GET /api/settings/resolved?scope=think-process/tp_12&account=acc_mike&project=proj_5
  → Resolved settings (cascade applied), shows effective values
  → Incl. "source" field: where the value comes from (tenant/team/project/account/engine)
```

Response:
```json
{
  "settings": [
    {
      "key": "llm.default_model",
      "type": "string",
      "value": "claude-sonnet-4",
      "source": "account/acc_mike"
    },
    {
      "key": "llm.providers.anthropic.api_key",
      "type": "password",
      "value": "***",
      "source": "project/proj_5"
    },
    {
      "key": "quota.monthly_tokens",
      "type": "int",
      "value": 5000000,
      "source": "project/proj_5"
    }
  ]
}
```

### Writing settings

```
PUT /api/settings
  Body: {
    "scope": { "type": "account", "id": "acc_mike" },
    "key": "llm.providers.anthropic.api_key",
    "type": "password",
    "value": "sk-ant-new-key-123"
  }
  → Stored (encrypted for password)
```

### Deleting settings

```
DELETE /api/settings?scope=account/acc_mike&key=llm.default_model
  → Override removed, falls back to the next scope level
```

### Bulk operations

```
PUT /api/settings/bulk
  Body: {
    "scope": { "type": "project", "id": "proj_5" },
    "settings": [
      { "key": "quota.monthly_tokens", "type": "int", "value": 5000000 },
      { "key": "llm.providers.anthropic.api_key", "type": "password", "value": "sk-..." }
    ]
  }
```

---

## 7. CLI

```
vance settings list
  llm.default_model          = claude-sonnet-4     (account)
  llm.light_model            = gemini-2.5-flash    (tenant)
  ai.llm.budget.daily        = 5                   (tenant)
  ai.llm.budget.monthly      = 50                  (project)
  credentials.jira.api_key   = ***                 (account)

vance settings get llm.default_model
  claude-sonnet-4 (source: account/acc_mike)

vance settings set llm.default_model claude-opus-4
  Updated: llm.default_model = claude-opus-4 (account/acc_mike)

vance settings set credentials.jira.api_key --type password
  Enter value: ****
  Updated: credentials.jira.api_key = *** (account/acc_mike)

vance settings delete llm.default_model
  Deleted: llm.default_model (account/acc_mike)
  Effective value now: claude-sonnet-4 (from: tenant/tenant_acme)

vance settings resolved --engine tp_12
  → Shows all effective settings with origin
```

---

## 8. In the brain (internal)

```java
@Service
public class SettingsService {

    // Resolves a setting value through the scope cascade
    public <T> T get(String key, Class<T> type, SettingsContext ctx) {
        // ctx contains: thinkProcessId, accountId, projectId, teamId, tenantId
        // Checks: engine → account → project → team → tenant → default
    }

    // Resolves a secret (decrypted) — the path for compiled
    // server code with a fixed key. Reads both encrypted types.
    // Use ONLY internally, never return to API/client
    public String getSecret(String key, SettingsContext ctx) {
        Setting s = resolve(key, ctx);
        if (!s.getType().encrypted()) throw ...;
        return decrypt(s.getValue());
    }

    // Resolves a secret for an authored {{secret:…}} reference.
    // Releases only HIDDEN, PASSWORD throws SecretAccessDeniedException.
    public String getReferenceSecret(String key, SettingsContext ctx) { ... }

    // All settings for a scope
    public List<Setting> list(Scope scope) { ... }

    // All effective settings (cascade resolved)
    public List<ResolvedSetting> resolved(SettingsContext ctx) { ... }
}
```

### LLM factory uses settings

```java
public ChatClient createForSession(Session session, String purpose) {
    SettingsContext ctx = SettingsContext.from(session);
    
    String model = settings.get("llm." + purpose + "_model", String.class, ctx);
    String provider = determineProvider(model, ctx);
    String apiKey = settings.getSecret("llm.providers." + provider + ".api_key", ctx);
    
    return ChatClient.builder()
        .model(provider, model)
        .apiKey(apiKey)
        .build();
}
```

---

## 9. Desktop / web UI

Settings page in the client, grouped by area:

```
Settings
├── LLM
│   ├── Default model:     [claude-sonnet-4  ▼]     (account)
│   ├── Planning model:    [claude-sonnet-4  ▼]     (tenant default)
│   ├── Light model:       [gemini-2.5-flash ▼]     (tenant default)
│   ├── Anthropic API Key: [••••••••••] [Edit]       (project)
│   └── Google API Key:    [Not set]    [Set]        
│
├── Quotas
│   ├── Daily tokens:      [500,000]                 (account)
│   └── Monthly tokens:    [5,000,000]               (project)
│
├── Integrations
│   ├── Jira:              Connected ✓  [Revoke]     (account)
│   ├── Google Drive:      Connected ✓  [Revoke]     (account)
│   └── Slack:             Not connected [Connect]
│
├── Think-Process Defaults
│   ├── Stop after task:   [✓]                       (tenant default)
│   └── Max depth:         [5]                       (tenant default)
│
└── Features
    ├── Brain Linker:      [✓]                       (tenant)
    └── Auto-continue:     [ ]                       (account)

(source) shows where the value comes from — hover for details
```

---

## 10. Summary

```
Everything is a setting.
Settings have types: string, int, double, boolean — plus the protection classes hidden and password.
Both encrypted types are stored encrypted and never returned in plaintext.
Only hidden is resolvable via a {{secret:…}} reference; password is read only by server code.
Settings live on scope levels: tenant → team → project → account → think process.
A lower level overrides a higher one.
One system, one code path, one API.
```

---

*See also: identity-credentials | [llm-resource-management](llm-resource-management.md) | [architecture-scopes-clients](architecture-scopes-clients.md)*
