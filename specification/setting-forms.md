# Vancetope — Setting Forms

> A **setting form** is a named form that configures settings in a structured way — analogous to wizards, but instead of producing a prompt text, it writes directly into the `settings` collection. Use cases: "switch the LLM for this project", "choose a quota preset", "connect an external system" — everywhere the bare key/value editor is too unwieldy and a user-friendly form makes sense.
>
> **Persistence:** setting forms lie as YAML documents under `setting_forms/<name>.yaml` in the document layer. The cascade lookup `project → _user_<user> → _tenant → classpath:vance-defaults/setting_forms/` runs via `DocumentService.lookupCascade` — the same mechanics as recipes, wizards and documents.
>
> See also: wizards (shared form engine) | [settings-system](settings-system.md) | [recipes](recipes.md) | [kits](kits.md)

---

## 1. Terms and delimitation

| Term | What it is |
|---|---|
| **Setting form** | YAML definition of form fields + settings output mapping. On submit it produces a set of setting writes (and deletes) on a defined scope. |
| **Direct-mapped field** | Form field with `bindsTo`: 1:1 correspondence between field value and a setting key. The UI shows the current value + cascade source live. |
| **UI-only field** | Form field **without** `bindsTo`: a pure preset (e.g. "budget: small/medium/large"), acts only on derived `settings:` entries. |
| **Computed setting** | Entry in the `settings:` section: setting key + scope + Pebble template that computes a value from field values. |

**Setting forms are no spawn path.** They do not run through an engine, write no document, produce no prompt. They are pure **settings editors with branding** — all writes run through the normal `SettingService` path (auth, audit, encryption for the `PASSWORD` type).

**Relation to wizards:** setting forms share the form engine (`FormField` schema, `FormFields.vue` renderer, `FormValidator`) — everything wizards have in form infrastructure is reused here. The setting form adds two concepts on top: `bindsTo` at field level (direct mapping) and a separate `settings:` section (computed values with Pebble).

---

## 2. Setting form schema (YAML)

A setting form file has the following top-level fields. The `name` comes from the file name (`setting_forms/<name>.yaml`), not from a field:

| Field | Type | Required | Meaning |
|---|---|---|---|
| `title` | `LocalizableText` | yes | Display name in tab / card |
| `description` | `LocalizableText` | yes | Short description (1-2 lines), appears under the title |
| `icon` | `String` | no | Heroicon name (see [web-ui](web-ui.md) §7) |
| `category` | `String` | no | Grouping for the listing sort (e.g. `llm`, `quotas`, `integrations`) |
| `defaultScope` | `String` | no | Default scope for all `bindsTo`/`settings` entries that bring no scope of their own. Values: `project` (default), `user`, `tenant`. See §6 |
| `fields` | `List<FormField>` | yes | UI input fields, see §3 |
| `settings` | `List<ComputedSetting>` | no | Output mapping with Pebble. Evaluated on apply in addition to the `bindsTo` mappings. See §5 |
| `clearable` | `boolean` | no | Default `true`. If `false`, no "reset" button in the UI. See §6.3 |
| `availableIn` | `List<String>` | no | Glob pattern list on `projectId` for listing visibility. Default `["*"]`. See §2a (identical to wizards) |

**LocalizableText** is a map from language code to string, e.g. `{ de: "LLM-Einstellungen", en: "LLM Settings" }`. On rendering the tenant default language is used, with fallback to the first available entry.

---

## 2a. `availableIn` — listing filter per project context

Setting forms from the lower cascade layers (`RESOURCE`, `VANCE`) would otherwise appear in *every* project context in which the setting form listing is called. But some forms fit only certain contexts — e.g. a "user notifications" form makes sense only in the user namespace (`_user_<user>`), a "tenant branding" form only in `_tenant`, an "LLM setup" everywhere *except* in `_*` system projects. `availableIn` filters at **listing** (`GET /setting-forms`) based on the requested `projectId`.

**Pattern syntax** — identical to wizards §2a:

- Glob with `*` as a wildcard for character sequences without `/`.
- A `!` prefix inverts the pattern (exclude).
- A form is visible if at least one positive pattern matches **and** no exclude pattern matches. If only excludes are given, `*` implicitly counts as include.
- Default (`availableIn` missing or empty): like `["*"]` — visible everywhere.

**The comparison is against the `projectId` query parameter of the listing call.** If that is missing, `_tenant` counts as the comparison value.

### Relation to `defaultScope`

`availableIn` and `defaultScope` are orthogonal, but natural partners. Rule of thumb per form category:

| Form category | typical `defaultScope` | typical `availableIn` |
|---|---|---|
| Project configuration (LLM, quotas, integrations) | `project` | `[ "!_*" ]` — only in domain projects, not in `_tenant`/`_user_*` |
| User preferences (notifications, UI, per-user defaults) | `user` | `[ "_user_*" ]` — only in the user namespace, not in domain projects |
| Tenant defaults (default models, global quotas) | `tenant` | `[ "_tenant" ]` — explicitly only in the tenant project context |
| Universal (connection of external services that apply everywhere) | `project` with user override fallback | `[ "*" ]` (default) |

The filter is a **courtesy to the user** — it enforces nothing. Calling a `defaultScope: user` form *technically* in a domain project is allowed; it then still writes into `_user_<user>` and the user wonders why the change does not apply project-specifically. The `availableIn` filter hides such confusions by not letting the form appear in the listing at all.

### Examples

```yaml
# LLM setup: available in every domain project, not in system projects
availableIn: [ "!_*" ]
```

```yaml
# User notifications: only in the user namespace
availableIn: [ "_user_*" ]
```

```yaml
# Tenant branding: explicitly only in the tenant project
availableIn: [ "_tenant" ]
```

```yaml
# Only in one specific project (e.g. a form that comes with a kit)
availableIn: [ "research-2026" ]
```

```yaml
# Everywhere (= default, can be omitted)
availableIn: [ "*" ]
```

### Area of effect

- `availableIn` applies **only at listing** (`GET /setting-forms`). The `GET /{name}`, `POST /{name}/apply`, `POST /{name}/validate` and `POST /{name}/reset` endpoints stay pattern-blind — a form name that has become known can thus still be called directly (e.g. via deep link or programmatically).
- Project-installed forms (source `PROJECT`, e.g. from a kit) typically do not need the field — they are visible only in the respective project anyway through the cascade. It is relevant above all for `RESOURCE` and `VANCE` forms, which would otherwise be rendered everywhere.
- Auth checks (see §4.3) are **independent** of the listing filter. A form with `defaultScope: tenant` that is accidentally shown to a non-admin user through a missing `availableIn` fails at the latest at apply on the permission. `availableIn` is UX, no security boundary.

---

## 3. Form field types

Setting forms use the same `FormField` schema as wizards §3. All types there (`string`, `textarea`, `password`, `integer`, `number`, `boolean`, `select`, `multi_select`, `repeat`) and common fields (`name`, `label`, `help`, `required`, `defaultValue`, `choices`, `rows`, `min`/`max`, …) apply 1:1.

Setting forms add four fields per `FormField`:

| Field | Type | Meaning |
|---|---|---|
| `bindsTo` | `{ key: String, scope?: String }` | Direct mapping. The field value is written on submit as a setting under `key` in the given `scope`. Without `scope` the `defaultScope` from the top level is taken. See §4 |
| `showIf` | `String` (Pebble expression) | Field visible only if the expression is truthy. The field value is still carried along in case sub-templates need it — UI logic, not data filter. See §5 |
| `writeIf` | `String` (Pebble expression) | On apply: write only if truthy. If falsy → the setting key is **deleted** (cascade reset). Applies both to `bindsTo` and implicitly to computed settings (see §5.2) |
| `choicesFrom` | `String` (source name) | `select`/`multi_select` obtain their choices at runtime from an inventory instead of a fixed `choices` list. Sources see below |
| `allowCustom` | `boolean` | `select` only, default `false`. `true` = the field accepts values outside the (dynamic) choices: the renderer becomes a filterable combobox (free text + filter), and the submit validation skips the choice whitelist. Intended for inventory lists (`choicesFrom`) whose entries can disappear — not for closed enums like `provider`. |

**Type coercion between field and setting:** when writing into the `settings` collection the field value is translated into the corresponding `SettingType` based on the field `type`:

| Field type | SettingType | Note |
|---|---|---|
| `string`, `textarea`, `select` | `STRING` | Empty input = remove own override or switch off the inherited value (see §6.4) |
| `password` | `PASSWORD` | Encryption by `SettingService`. Empty input = "do not change" (see §6.4) |
| `integer` | `INT` or `LONG` | Depending on the value range. With `bindsTo` optionally `bindsTo.settingType: "LONG"` can force it. |
| `number` | `DOUBLE` | Written as a plain decimal number without trailing zeros (`10` stays `10`, not `10.0`) — an integer reader of the same key continues to parse whole values. A type outside this table is neither rendered nor stored; `BundledSettingFormsTest` checks that for all shipped forms. |
| `boolean` | `BOOLEAN` | |
| `multi_select`, `repeat` | not allowed for `bindsTo` | Only in the `settings:` section via Pebble (e.g. `{{ tags | join(",") }}`) |

**Fields that are not direct-mappable must be processed in `settings:` computed outputs** — `bindsTo` applies only to scalar, deterministically typeable values. The validation on form load rejects e.g. a `multi_select` field with `bindsTo`.

### Dynamic choices: `choicesFrom`

Instead of a fixed `choices` list a `select` field can obtain its options **at runtime from an inventory** — for values whose set changes with the configuration (models, search sources):

```yaml
  - name: defaultWeb
    type: select
    required: false
    choicesFrom: research-sources
    bindsTo: { key: "research.default.web" }
```

| Source | Content | Value of a choice |
|---|---|---|
| `ai-models` | all `(provider, modelName)` of the [llm-resource-management](llm-resource-management.md) catalog, visible for the current view | `"<provider>:<modelName>"` |
| `ai-image-models` | the same, filtered to `kind: image` (Fenchurch aliases) | `"<provider>:<modelName>"` |
| `ai-fim-models` | the same, filtered to models with `fimTemplate` (follow-up completion) | `"<provider>:<modelName>"` |
| `research-sources` | the configured search source instances (`_vance/config/research/` documents, see [zarniwoop-service §8](zarniwoop-service.md#8-configuration)) | instance ID (file stem), exactly the value of `research.default.<modality>` |

`choicesFrom` and `choices` are mutually exclusive — both together is a form load error. The loader validates the source name against the table above; a form with an unknown source does not appear in the listing. The choices are resolved on `GET` **and** on `validate`/`apply` (not only at rendering).

Stale values do not block the form: an inherited or stored value that is no longer in the inventory is passed through unchanged; only a real change is validated against the choices (`invalid_choice` — except on fields with `allowCustom: true`, where the change itself passes). So whoever deletes a source that a routing still points at can still open the form and delete the dead entry (= cascade reset, §6.4).

The stale value is nevertheless visible: `allowCustom` fields render as a combobox that shows the current value even when it is not (any more) in the choice list — with the hint "custom or outdated value" instead of an empty-looking selection. The shipped `choicesFrom` fields (`llm-setup`, `research-routing`) carry `allowCustom: true` for that.

### What v1 can NOT do

The same limits as wizards §3: no `date`/`file`/`hidden` types, no multi-step wizards, no `showIf` equivalent between page changes. `showIf` as a Pebble expression at field level is included here in v1 (unlike wizards, where it is v2) — see the special note in §11.

---

## 4. Direct mapping with `bindsTo`

Direct mapping is the simple, declarative case: a form field corresponds 1:1 to a setting key.

```yaml
fields:
  - name: defaultModel
    type: select
    label: { de: "Default-Modell", en: "Default model" }
    bindsTo:
      key: "ai.default.model"
      scope: "project"            # optional; otherwise defaultScope
    choices:
      - { value: "claude-sonnet-4-6",  label: { de: "Sonnet 4.6", en: "Sonnet 4.6" } }
      - { value: "claude-opus-4-7",    label: { de: "Opus 4.7",   en: "Opus 4.7"   } }

  - name: anthropicKey
    type: password
    label: { de: "Anthropic API Key", en: "Anthropic API Key" }
    bindsTo: { key: "ai.providers.anthropic.api_key", scope: "project" }
```

### 4.1 Live source indicator

Direct-mapped fields show their current cascade source live in the UI — the renderer calls `GET /setting-forms/{name}` on mount (see §8) and gets per field a `currentValue` and `currentSource`:

```
Default model:      [claude-sonnet-4-6 ▼]    (effective from _tenant)
Anthropic API key:  [••••••••••••]            (set in project)
```

For `PASSWORD` fields `currentValue` is always `"***"` or `"[set]"` (or `null` if unset) — never the plain text. See §11.

### 4.2 `bindsTo` without `scope`

If `bindsTo.scope` is missing, `defaultScope` from the top level applies. If that is missing too: `project`. Thereby simple "project settings" forms without scope repetition cover 90% of the cases:

```yaml
defaultScope: project
fields:
  - name: anthropicKey
    type: password
    bindsTo: { key: "ai.providers.anthropic.api_key" }   # → project scope
  - name: openaiKey
    type: password
    bindsTo: { key: "ai.providers.openai.api_key" }      # → project scope
```

### 4.3 Allowed scope values

| Scope | Resolved to | Auth requirement |
|---|---|---|
| `project` | current project from the call context; **without `projectId` in the request: `_tenant`** | The user must have write rights in the project (for `_tenant` thus tenant admin) |
| `user` | `_user_<currentUser>` | The user may only write their own namespace |
| `tenant` | `_tenant` | tenant admin only (see identity-credentials) |

**A missing `projectId` = tenant context, not an error.** The whole subsystem reads "no project in the request" as `_tenant`: the loader skips the project layer and filters `availableIn` against `_tenant` (§2a), and the live cascade values come from `_tenant`. The write path follows the same rule — otherwise a `defaultScope: project` form that is deliberately offered also in the tenant context (`llm-setup`, `vault`, `fenchurch-style`) would display its values correctly and fail on saving. Whoever wants a form exclusively in domain projects excludes the tenant context via `availableIn: [ "!_*" ]` (see `integrations-jira`).

`think-process` is **not allowed** as a scope — setting forms are UI constructs for persistent configuration, not for transient process overrides.

---

## 5. Pebble in setting forms

Setting forms use Pebble in **three** clearly delimited places — not in a free `promptTemplate` like wizards. That is intentional: it keeps the form deterministically analyzable (which keys are potentially written?) and the "where does the current value come from?" indicator works per field.

### 5.1 `showIf` and `writeIf` (field level)

Both are **Pebble expressions**, not a complete template — they return `boolean`:

```yaml
fields:
  - name: provider
    type: select
    bindsTo: { key: "ai.default.provider" }
    choices: [{value: "anthropic"}, {value: "openai"}]

  - name: anthropicKey
    type: password
    showIf:  "provider == 'anthropic'"
    writeIf: "provider == 'anthropic'"
    bindsTo: { key: "ai.providers.anthropic.api_key" }
```

`showIf=false` → the field is hidden in the UI, but its default value continues to be carried along on rendering (e.g. in case a `settings:` section reads it).

`writeIf=false` → the setting key is **deleted** on apply (instead of written). That is the conditional reset path: switching the provider from Anthropic to OpenAI automatically clears away `ai.providers.anthropic.api_key`.

### 5.2 `settings:` section (output level)

This is where the Pebble templating logic for **computed settings** sits. Each entry is:

| Field | Type | Required | Meaning |
|---|---|---|---|
| `key` | `String` | yes | Setting key (dot notation, see [settings-system §5](settings-system.md#5-naming-conventions-keys)) |
| `scope` | `String` | no | `project` / `user` / `tenant`. Default: `defaultScope` |
| `settingType` | `String` | no | `STRING` (default) / `INT` / `LONG` / `DOUBLE` / `BOOLEAN` / `PASSWORD`. Coercion see below |
| `value` | `String` (Pebble template) | yes | Rendered; the result is parsed according to `settingType` |
| `writeIf` | `String` (Pebble expression) | no | Falsy → key is deleted instead of written (same semantics as at field level) |
| `description` | `LocalizableText` | no | optional, lands as `description` on the setting document |

**Example:**

```yaml
fields:
  - name: budget
    type: select
    choices:
      - { value: "small",  label: { de: "Klein  (5/Tag)" } }
      - { value: "medium", label: { de: "Mittel (20/Tag)" } }
      - { value: "large",  label: { de: "Groß  (100/Tag)" } }

  - name: budgetEnabled
    type: boolean
    defaultValue: true
    label: { de: "Budget aktiv" }

settings:
  - key: "ai.llm.budget.daily"
    scope: "project"
    settingType: DOUBLE
    writeIf: "budgetEnabled"
    value: |
      {% if budget == 'small' %}5
      {% elseif budget == 'medium' %}20
      {% else %}100{% endif %}

  - key: "ai.llm.budget.monthly"
    scope: "project"
    settingType: DOUBLE
    writeIf: "budgetEnabled"
    value: |
      {% if budget == 'small' %}100
      {% elseif budget == 'medium' %}400
      {% else %}2000{% endif %}
```

### 5.3 Render context

All three Pebble places see the same variable set:

| Variable | Source | Notes |
|---|---|---|
| `<fieldname>` | current user input per field | Also for `showIf`/`writeIf` of fields that are themselves being checked right now |
| `lang` | tenant default language | for multilingual texts in `description` |
| `user` | username | for user-scope forms |
| `project` | project name | for project-scope forms |
| `current` | Map<String, ?>: current setting values from the cascade | For `value` templates that need "keep the old value if nothing changed": `{{ current['ai.default.model'] | default('claude-sonnet-4-6') }}` |

**Pebble subset:** as with [recipes](recipes.md) and wizards — `{{ var }}`, `{% if/elseif/else/endif %}`, `{% for x in xs %}`, `{% raw %}`. No Java reflection, no `{% include %}`, no external file access. Compile validation on form load (fail-fast: invalid forms do not appear in the listing).

---

## 6. Apply, validate, reset

### 6.1 Apply (submit)

`POST /setting-forms/{name}/apply` receives `{ values: Record<string, FormValue> }`. Pipeline:

1. **Form validation** (server-side, synchronous): `required` checks, bounds, select whitelist — like wizards §6.
2. **Evaluate `showIf`** for each field — fields with `showIf=false` are treated for steps 3+4 as "hidden" (their `bindsTo` does not apply directly; their value is however still readable in Pebble).
3. **Build the plan:** translate all `bindsTo` mappings + all `settings:` entries into a flat list of `{ key, scope, value | DELETE, settingType }`. `writeIf=false` → `DELETE`. Empty inputs → see §6.4 (`DELETE` / `WRITE ""` / `SKIP`, depending on the cascade layer of the live value). Conflicts (two entries for the same key+scope) are a form definition error → HTTP 400.
4. **Auth check** per scope: the user may write into this scope (see §4.3).
5. **Apply atomically:** all writes/deletes in a single `SettingService.applyBatch(...)` operation. If a single write fails (e.g. encryption error on the PASSWORD), the entire batch is rolled back and HTTP 500 with a detail list is returned.
6. **Audit:** `SettingService` logs every write/delete individually via the normal audit path. Setting forms do nothing special — they are only a dispatcher.

Response:

```json
{
  "applied": [
    { "key": "ai.default.model",                    "scope": "project", "action": "write" },
    { "key": "ai.providers.anthropic.api_key",      "scope": "project", "action": "write" },
    { "key": "ai.providers.openai.api_key",         "scope": "project", "action": "delete" }
  ]
}
```

### 6.2 Validate (dry run, without side effects)

`POST /setting-forms/{name}/validate` runs the pipeline up to and including step 3, without applying. Response: the same `applied` list as a plan, plus form validation errors if present. With that the frontend can show a "preview" before the user clicks "save" — particularly useful for forms with many computed settings.

### 6.3 Reset

`POST /setting-forms/{name}/reset` (only if `clearable: true`) deletes **all** keys that the form potentially writes — collected from `fields[].bindsTo.key` ∪ `settings[].key` —, each on the associated scope. **Not** on the whole cascade: only the layer into which the form would write. This way the values fall back cleanly to the next outer cascade layer.

Reset needs the same auth checks as apply (the user must be allowed to write into all affected scopes).

### 6.4 Empty-value semantics

An empty input is **ambiguous** in itself: "field not touched" and "nothing should stand here" look identical on the wire. This is resolved not by an additional UI question, but by the **cascade layer that holds the current value** (`FormFieldDto.currentSource`, §4.1 — the same information the UI shows as the live source indicator):

| Live value lies … | Action | Meaning |
|---|---|---|
| in the **edited scope itself** | `DELETE` | "my override gone" — the key disappears, the outer layer is inherited again |
| in an **outer layer** (inherited) | `WRITE ""` | "no value here, despite the outer layer" — breaks the cascade on this scope |
| **nowhere** | `SKIP` | there is neither an override to remove nor an inherited value to mask |

The middle case is the reason why the form must be able to write `""` at all: `SettingService.getStringValueCascade` stops at every layer that has the key **set** — only a `null` value cascades on (see [settings-system.md §Empty vs. Unset](settings-system.md)). Consumers consistently read blank as "not configured" and fall back to their own default. Without this rule, clearing an inherited field would **silently do nothing** — the outer value would simply remain in force.

Canonical example: the tenant routes all OpenAI traffic through a company proxy (`ai.provider.openai.baseUrl = https://egress.acme.internal/openai/v1`), a project should go out directly. Clear the field in the project → `WRITE ""` → cascade stops in the project → `ChatBehaviorBuilder.resolveBaseUrl` returns `null` → the provider takes its Spring default (`api.openai.com`). No duplicating of the upstream URL, no placeholder sentinel.

Note what the example is **not**: a gateway like Cortecs does not belong on `ai.provider.openai.baseUrl`, but in a provider instance of its own (`ai.provider.cortecs.*`, see [llm-resource-management](llm-resource-management.md) §3). The proxy here stays the same provider under the same identifier — only the way there is different. That is precisely the dividing line: `baseUrl` relocates the way to an instance, it does not make a second one out of it.

**Three deliberate exceptions** stay with `SKIP`:

- **Non-submitted fields:** a key that is **missing** from the `values` object (or stands in it as JSON `null`) counts as "not touched", not as "cleared". The web UI always sends all fields (prefilled from the cascade), but a partial submit is legitimate via the API and must not delete or clear anything the caller never mentioned. Explicitly empty is exclusively `"key": ""`.
- **`password` field type:** an empty input continues to mean "do not change" — the existing setting entry stays untouched. That is necessary because the UI does not get the value back in plain text and the user therefore cannot "type the old value". Whoever wants to delete a password setting uses the reset button (§6.3) or an explicit boolean checkbox "reset API key" with `writeIf: "!resetApiKey"`. Credentials are never cleared by an empty input.
- **Non-`STRING` types (`integer`, `boolean`, …) with an inherited value:** `""` is not a parseable value of these types. The typed getters treat blank as "not set", but a consumer that parses the cascade string directly would crash. The `DELETE` case (remove own override) applies to them unchanged.

The unchanged check from §6.1 applies **beforehand**: a field whose submitted value equals the effective cascade value is not even written. Resubmitting an already explicitly empty field as empty is thereby a `SKIP`, not a second write.

---

## 7. Cascade — how a setting form name is resolved

Identical to the wizard cascade (wizards §4):

```
load(tenantId, projectId, userId, name) → Optional<ResolvedSettingForm> :=
  documentService.lookupCascade(tenantId, projectId,
                                "setting_forms/" + name + ".yaml")
    1. Project:  <project>/setting_forms/<name>.yaml              → source = PROJECT
    2. User:     _user_<userId>/setting_forms/<name>.yaml          → source = USER
    3. _tenant:  _vance/setting_forms/<name>.yaml                  → source = VANCE
    4. Resource: classpath:vance-defaults/setting_forms/<name>.yaml → source = RESOURCE
    5. → empty
```

The listing aggregates all four layers and deduplicates by `name` (first layer wins).

---

## 8. API

### `GET /brain/{tenant}/setting-forms`

Lists resolved setting forms for the current context. Response as with wizards — `name, title, description, icon, category, source` plus additionally `clearable: boolean`. No fields, no `settings:` section, no values.

### `GET /brain/{tenant}/setting-forms/{name}?project={projectId}`

Delivers the full form definition (fields incl. field metadata) **plus** per direct-mapped field the current cascade values for the given project context:

```json
{
  "name": "llm-example",
  "title": "LLM-Einstellungen (Beispiel)",
  "fields": [
    {
      "name": "defaultModel",
      "type": "select",
      "label": "Default-Modell",
      "choices": [...],
      "bindsTo": { "key": "ai.default.model", "scope": "project" },
      "currentValue": "claude-sonnet-4-6",
      "currentSource": "_tenant"
    },
    {
      "name": "anthropicKey",
      "type": "password",
      "bindsTo": { "key": "ai.providers.anthropic.api_key", "scope": "project" },
      "currentValue": "***",
      "currentSource": "project"
    }
  ],
  "settings": [...],
  "clearable": true
}
```

Pebble templates (`value`, `showIf`, `writeIf`) are **not** delivered — backend-only.

### `POST /brain/{tenant}/setting-forms/{name}/apply?project={projectId}`

Body: `{ values: Record<string, FormValue> }`. Answers with the `applied` list — see §6.1.

### `POST /brain/{tenant}/setting-forms/{name}/validate?project={projectId}`

Like `/apply`, but dry run. See §6.2.

### `POST /brain/{tenant}/setting-forms/{name}/reset?project={projectId}`

Deletes all keys referenced by the form on the respective scopes. See §6.3.

---

## 9. UI integration (web)

### Call contexts

Setting forms appear where the user administers settings:
- **Settings page** (`settings.html`) — the guided settings surface for all scopes
  (successor of the scopes page; the forms listing runs there in the "Settings" tab)
  (tenant, `_user_<login>`, project): lists forms and settings doc kinds per
  category group, opens the form inline via `SettingFormView.vue`. The
  user scope is passed as the `_user_<login>` `projectId`, so that
  `availableIn: ["_user_*"]` forms appear there. See
  [settings-panel.md](settings-panel.md).
- **Profile editor** (`profile.html`) — keeps the self-service core (language,
  timezone, theme, speech via the allowlist path
  `PUT /brain/{tenant}/profile/settings/<key>`); user-scope forms
  show in the settings page instead, the profile page no longer links to
  a forms listing of its own.

Setting forms do **not** appear in the chat editor (unlike wizards) — they are configuration, not conversation. If the user wants a setting change from within a chat, that is a normal workspace navigation step.

### Renderer

The Vue component `FormFields.vue` from the wizard system is reused **unchanged** — it knows only the `FormField` schema and returns a `Record<string, FormValue>`. The setting-form-specific wrapper component `SettingFormView.vue`:

1. Loads `GET /setting-forms/{name}` and fills the initial values from `currentValue` per field.
2. Renders `FormFields.vue` with the schema.
3. Shows per direct-mapped field below the input a small subtitle `effective from <source>` (with icon).
4. Offers three buttons: "Save" (→ `/apply`), "Preview" (→ `/validate`, shows the plan in a modal), "Reset" (→ `/reset`, with confirmation).
5. After a successful `/apply`: the form state is updated with the new `currentValue`/`currentSource` (no full reload needed).

### Style

As [web-ui §7](web-ui.md#7-ui-consistency): only `VButton`, `VInput`, `VTextarea`, `VSelect`, `VCheckbox`, `VPassword`, `VAlert`, `VCard` from the component library. No DaisyUI classes outside `src/components/`.

---

## 10. CLI integration (Foot)

`vance settings-form list`
lists all setting forms available for the current session.

`vance settings-form show <name>`
shows the fields + current values (PASSWORD masked).

`vance settings-form apply <name>`
opens an interactive Picocli/JLine prompt that asks the fields sequentially — the same pattern as wizards (§9 in `wizards.md`). Submit calls the same `/apply` endpoint.

`vance settings-form reset <name>`
calls `/reset` with a confirmation prompt.

CLI setting forms are v1.x — not mandatory for v1, because the web UI is the primary stage.

---

## 11. Security & contracts

- **Pebble sandbox:** as with recipes and wizards — only the declarative syntax subset. No reflection, no `{% include %}`.
- **Cascade sources:** the `_user_<userId>` layer is visible only to the respective user. Project and tenant layers run through the normal permission rules.
- **PASSWORD values:** are returned in `currentValue` exclusively as `"***"` (set) or `null` (not set) — never in plain text, neither via `GET /{name}` nor via `/validate`. `/apply` writes them encrypted via `SettingService.setPassword(...)`.
- **Scope auth:** checked separately per scope value (see §4.3). A form with mixed scopes (e.g. `bindsTo.scope: project` and `settings[*].scope: tenant`) needs **all** corresponding permissions — a user without tenant admin does not even see the form in the listing.
- **Conflict detection:** if two entries (fields + computed) reference the same `(key, scope)` tuple, the form loader rejects the definition at boot (WARN log, missing from the listing). Thereby there is no "last writer wins" behavior at runtime.
- **Fail-fast on load:** forms with invalid YAML, missing mandatory fields, Pebble syntax errors in `value`/`showIf`/`writeIf`, or an unknown `settingType` are **not** included in the listing at boot/refresh.
- **Audit trail:** every setting write by a form goes via `SettingService` and lands in the normal audit log with `source: setting-form/<name>`. That makes it traceable later *which* form set a setting value.

---

## 12. Roadmap

| Phase | Content |
|---|---|
| **v1** | Schema + backend service + cascade + `GET /setting-forms`, `GET /{name}`, `POST /apply`, `POST /validate`, `POST /reset` + `SettingFormView.vue` (based on `FormFields.vue`) + workspace editor tab + profile editor tab + 3 bundled forms (`llm-setup`, `quota-preset`, `integrations-jira`) — `quota-preset` removed on 2026-10-16: it wrote `quota.*_tokens`, which nobody ever enforced; the real budget is `llm-budget` ([llm-resource-management](llm-resource-management.md) §5a) |
| **v1.x** | CLI integration (`vance settings-form ...`) + tenant admin area + mobile renderer (`vance-fingers`) |
| **v2** | Conditional fields (`showIf`) have the same Pebble syntax as here, but are brought along in wizards in v2 — shared renderer logic comes from this module. Multi-step forms (pages). Cross-field validation (e.g. "min value ≤ max value"). |
| **v3** | User editor for own setting forms in the web UI (define the form definition as a form — meta, analogous to wizard v3). |

---

## 13. Example — conditional reset (illustrative, not a shipped form)

The following form does **not** exist on disk; it exists here to show four mechanics in one piece. The shipped forms are under `vance-brain/src/main/resources/vance-defaults/_vance/setting_forms/`.

**And it shows at the same time what is not built this way.** A `bindsTo.key` is a fixed string, so a form can address exactly one instance. A form with one key field per provider — like here — therefore does not tolerate a second endpoint of the same protocol: the real `llm-setup.yaml` had exactly this shape, and a gateway next to OpenAI was simply not configurable via the surface. Provider credentials therefore today lie in **one form per provider instance** (`llm-provider-<instance>.yaml`, see [llm-resource-management](llm-resource-management.md) §3); `llm-setup.yaml` keeps only what is actually global. Whoever designs a form for a family of similar targets designs a form **per target**.

```yaml
title:       { de: "LLM-Einstellungen (Beispiel)",     en: "LLM Settings (example)" }
description: { de: "Provider, Modell und API-Keys für dieses Projekt",
               en: "Provider, model and API keys for this project" }
icon: cpu-chip
category: llm
defaultScope: project

fields:
  - name: provider
    type: select
    required: true
    label: { de: "Default-Provider", en: "Default provider" }
    bindsTo: { key: "ai.default.provider" }
    choices:
      - { value: "anthropic", label: { de: "Anthropic" } }
      - { value: "openai",    label: { de: "OpenAI"   } }
      - { value: "google",    label: { de: "Google"   } }

  - name: model
    type: select
    required: true
    label: { de: "Default-Modell", en: "Default model" }
    bindsTo: { key: "ai.default.model" }
    choices:
      - { value: "claude-sonnet-4-6",  label: { de: "Sonnet 4.6"   } }
      - { value: "claude-opus-4-7",    label: { de: "Opus 4.7"     } }
      - { value: "gpt-4o",             label: { de: "GPT-4o"       } }
      - { value: "gemini-2.5-flash",   label: { de: "Gemini Flash" } }

  - name: anthropicKey
    type: password
    label: { de: "Anthropic API Key" }
    showIf:  "provider == 'anthropic'"
    writeIf: "provider == 'anthropic'"
    bindsTo: { key: "ai.providers.anthropic.api_key" }

  - name: openaiKey
    type: password
    label: { de: "OpenAI API Key" }
    showIf:  "provider == 'openai'"
    writeIf: "provider == 'openai'"
    bindsTo: { key: "ai.providers.openai.api_key" }

  - name: googleKey
    type: password
    label: { de: "Google API Key" }
    showIf:  "provider == 'google'"
    writeIf: "provider == 'google'"
    bindsTo: { key: "ai.providers.google.api_key" }

  - name: tracing
    type: boolean
    defaultValue: false
    label: { de: "LLM-Tracing aktivieren", en: "Enable LLM tracing" }

settings:
  - key: "tracing.llm.enabled"
    settingType: BOOLEAN
    value: "{{ tracing }}"

  - key: "tracing.llm.sample_rate"
    settingType: DOUBLE
    writeIf: "tracing"
    value: "1.0"
```

The form covers four scenarios cleanly:

- **Provider switch:** changes `ai.default.provider`, hides the other key fields, and deletes the old keys via `writeIf` (conditional reset).
- **Model choice:** independent of the provider, direct mapped.
- **Tracing toggle:** a boolean field controls two setting writes (`enabled` always, `sample_rate` only if active).
- **Reset button:** deletes all six keys (`ai.default.provider`, `ai.default.model`, three provider API keys, `tracing.llm.enabled`, `tracing.llm.sample_rate`) at project level — the cascade falls back cleanly to `_tenant`.
