# Vancetope — Settings Panel

> A guided surface for everything configurable per scope: setting forms,
> settings document kinds, the free key/value editor **and the complete management inventory**
> (tenant, project groups, projects, languages, session groups, copy, kits, tool templates)
> in one place. `settings.html` has **replaced** the old
> scopes page in a strangler pass — `scopes.html` and
> `setting-forms.html` are deleted (design history and migration rules:
> specification/settings-panel.md); exactly the same backends are
> used — no API root of its own.
>
> See also: [setting-forms](setting-forms.md) (form contract, `availableIn`)
> | [settings-system](settings-system.md) (scopes, cascades, wire layer)
> | wizards (form engine) | [web-ui](web-ui.md)

---

## 1. What the surface solves

Before the settings panel it was unclear **where** something is configured:

- User settings: partly self-service in `profile.html`, partly as docs/settings
  in the `_user_<login>` project, which was selectable as a scope in no UI.
- Tenant/project settings: in the raw key/value editor of the scopes page — only whoever
  knows the keys reaches the goal.
- Setting forms: correctly listed, but in three places without a common
  inventory.
- Settings doc kinds (`vance-research-source`, …): findable only via
  document browsing.

The panel shows per scope **what is configurable here** — in four tabs:
**Areas** (settings doc kinds as areas with entry management and
inline view), **Settings** (guided setting forms), **Project/Tenant**
(management: properties, groups, session groups, copy, languages, kits,
tool templates —
only for tenant and project scopes) and **Advanced**
(free key/value editor).

---

## 2. Scope model

Three scope rows in the sidebar, identical to the wire form from
[settings-system.md §3](settings-system.md):

| Sidebar row | Wire `referenceType`/`referenceId` | `projectId` at forms/doc endpoints |
|---|---|---|
| **My settings** | `user` / `<login>` | `_user_<login>` |
| **Tenant** | `tenant` / `<tenant>` | `_tenant` |
| **Project `<name>`** | `project` / `<name>` | `<name>` |

The user row is new: `_user_<me>` was previously selectable as a scope in no surface. It is
always reachable for one's own login (implicit
ADMIN on one's own hub, see permission system R7); under it lie
personal forms (`availableIn: ["_user_*"]`).

Default selection at boot: URL parameter → last used project
(`lastProject`) → tenant row.

---

## 3. The "Areas" tab — settings doc kinds (pluggable)

Settings doc kinds get their **own tab**, separate from the setting
forms: the tab lists the areas (research, …) as items; a click
opens the entry list of the area with **Add** and **Delete**
buttons; a click on an entry opens its view **inline in the
settings page** — the only Cortex reference is the jump link of the
opened entry.

A kind declares that its documents are configuration surfaces —
as an optional `settingsProvider` attribute on the existing `KindEntry`
(`@vance/kind-registry`, the same `globalThis` registry switch; **no**
second registry):

```ts
settingsProvider?: SettingsProvider;

interface SettingsProvider {
  /** i18n key for the area label (e.g. settings.areas.research.title). */
  titleKey: string;
  /** Entry inventory for a scope; error → empty list. */
  list: (scope: SettingsScope) => Promise<SettingsDocRow[]>;
  /** Create a new entry with this name, return the row (opens directly).
   *  Without create the area shows no add button. */
  create?: (scope: SettingsScope, name: string) => Promise<SettingsDocRow>;
}

interface SettingsScope {
  kind: 'tenant' | 'user' | 'project';
  projectId: string;   // _tenant | _user_<login> | <project>
  login?: string;
}

interface SettingsDocRow {
  name: string;        // instance key (e.g. file stem)
  title: string;
  description?: string;
  kindId: string;
  documentId: string;  // the settings page loads and renders inline
  projectId: string;
  path?: string;
}
```

### 3.1 Area level

The tab has three levels, each with its own URL:

```
Areas (area list)
  └─ area=<kindId>    entry list + add/delete
       └─ entry=<documentId>   inline view of the entry
```

**The host renders, the provider inventories.** `AreaEntryView.vue` loads
the document (`GET documents/{id}` — storage-backed docs read the body
via `GET documents/{id}/content`, the same path as the Cortex tab),
parses it with the codec of the kind and renders the registered `view`
component (`:doc` / `@update:doc`, the minimal kind contract). **Two save
verbs:** "Apply" persists and stays on the entry (banner "Saved.",
keep editing), "Save" persists and jumps back to the entry
list (`@close` → host clears the `entry` parameter). Next to it the **Cortex
jump** `↗`: a link to `/cortex?project=<projectId>&path=<docPath>`
that opens the same document in the full editor — settings configures,
Cortex works; the handoff is a path link, not a second editor. Kinds
without view/codec or bodies that the codec rejects fall back to a
raw text editor with the same save verbs — an entry is never a
dead end. **Deleting** is generic (`DELETE documents/{documentId}`), the
provider needs no hook for that.

**First area: research** (`vance-research-source`). Lists the
Zarniwoop sources under `_vance/config/research/` in the scope project
(`documents/folder?projectId=…&path=_vance/config/research/`,
client-filtered to `kind === "vance-research-source"`); `create`
creates an inactive minimal source. Serves only the tenant and
project layers — the source config cascade (`project → _tenant →
classpath`) has no user layer, the user row therefore gets no
rows.

**Further areas:** **Mounts** (`vance-mount-source`, core: Jaglan mounts under
`_vance/config/mounts/`, form with `rootDir`/`writable` for the `local` protocol) and
**feed sources** (`vance-feed-source`, `_vance/config/feeds/`). The latter are
the proof of addon pluggability: the **Centauri addon** registers kind,
`settingsProvider` and form view in its own client bundle via the
federation seam; the settings page loads the addon registers at boot
(manifest-declared kinds, once, only this page) and the areas
appear without the host knowing the Centauri name. Both have
server-side kind handlers (`MountSourceKindHandler`, `FeedSourceKindHandler`):
`detectsPath` types untypical writes into the config folder, the validation
says on editing what the factory would otherwise silently drop.
**Fourth area: AI models** (`vance-model` + `vance-model-provider`, core client; single file `modelCatalogSettingsProvider.ts`). The inventory is **path-based like the catalog itself** (`documents/search` with `pathPrefix=_vance/model/`): the ModelCatalog scans the path prefix and deep-merges what it finds — a kind filter would be foreign to its contract; the row gets its view kind from the file name (`_provider.yaml` ⇒ sidecar form). Create knows both forms: `provider` seeds a sidecar, `provider/model` a model document — with the wire name encoding of the catalog (`:` → `wireName` field + file slug, `/` → subdirectories); the hint below says so (`createHintKey`, a contract extension on the `SettingsProvider`). The form is partial-override-first: emptied fields are struck keys, struck keys inherit — numeric owned fields are written as YAML numbers, not digit strings. Server side: `ModelDocKindHandler` (`detectsPath` on the MANUAL tree, `model-auto` stays outside; type error validation, `wireType` in the sidecar hard).

**Fifth area: recipes** (`vance-recipe`, core client; `recipeSettingsProvider.ts`) —
the first management surface that recipes ever had. **Raw text, deliberately**: the kind registers
no view and no codec, the settings host falls back to its raw text editor with save —
recipe YAMLs are the most complex configuration documents of the system (engine, params,
prompt templates, tool adjustments, profiles, guards); a form would either
render a fraction or duplicate the loader parser. The inventory is **flat and path-based** like the
loader itself (`documents/folder`, one level): what is resolved by name — the
Slart working trees `_user/`/`_slart/` stay outside. `create` seeds the minimal body that the
loader demands (`description` + `engine`), the kebab-case name becomes the file and thereby the
recipe name. Server side: `RecipeDocKindHandler` — findings are all errors, because the
loader logs WARN and the recipe is then **silently gone**.

**Sixth and seventh surface: chat themes and report themes** (`vance-chat-theme`,
`vance-report-theme`, core client; one factory `themeSettingsProvider.ts` — the mechanics are
identical in both systems, only the vocabulary differs). Like recipes without view/codec (raw text,
here with CSS highlighting via the MIME type), inventory flat and path-based, create with the
name check of the resolvers (`[a-z0-9-]+`) and a vocabulary comment each as a seed. **Deliberately
no server-side kind handlers:** both pipelines are fail-open — an invalid theme falls back to
`default.css` or is skipped; there is no finding that the runtime would not absorb itself. Theme files carry no kind marker (CSS has no place for it) — the identity
lies in the rows of the area, the documents stay plain CSS everywhere.

**Eighth area: prompts** (`vance-prompt`, core client; `promptSettingsProvider.ts`) —
the engine prompt overrides under `_vance/prompts/` (`<engine>-prompt.md`, plan mode variants).
**Create is the override workflow:** the name of the bundled prompt shadows it by name
for every spawn of the scope — the hint says so, the seed carries the convention as a comment.
Raw text editor as with recipes/themes (markdown via the MIME type); an empty override is
deliberately allowed (the resolver filters empty content, the bundled version stays in play —
the server handler reports it as a hint). **Unlike with themes there is a handler:**
`PromptDocKindHandler` compiles the body as Pebble — a syntax error breaks the turn, not
a fallback; the finding is the difference between an edit-time message and a spawn end.


**Ninth to eleventh area: scheduler, workflows, hooks** — three
operational configurations with existing server kind handlers or
a new handler, all inventoried path-based (scan loaders, never kind markers):

- **Scheduler** (`vance-scheduler`, `schedulerSettingsProvider.ts`): `_vance/scheduler/`,
  flat, **typed** — the registered SchedulerFormView + codec open inline,
  the cron decomposition contract is the same as in the Cortex document tab.
  Firing and the event log deliberately stay in the insights tab (both read the same
  documents, no data redundancy). The seed fulfills the two loader rules: exactly one
  target (recipe/workflow/script), exactly one trigger (cron or at). The server handler
  `UrsaSchedulerKindHandler` already exists.
- **Workflows** (`vance-workflow`, `workflowSettingsProvider.ts`): `_vance/workflows/`,
  flat, **typed viewer** — the registered WorkflowFlowView renders the
  state graph inline (parse/serialize are identity, the view never emits
  `update:doc`): the graph is the map, not the road; workflow YAML is edited as
  text. The first management surface for definitions — the Magrathea admin
  inspects runs, not workflows. The seed is a valid one-state workflow
  (`start: work`, one `agent_task`, terminal without `transitions:`).
- **Hooks** (`vance-hook`, new, `hookSettingsProvider.ts`): `_vance/hooks/`,
  **recursive** (the event is a path segment: `_vance/hooks/<event>/<name>.yaml`),
  raw text — a hook body is exactly one TriggerAction (recipe/script/workflow)
  plus lifecycle keys, not worth a form. **Structured create name** as with
  models: `event/hook-name`, event validated against the seven wire names,
  hook name against the loader grammar. The server handler `HookDocKindHandler`
  **delegates to the canonical `UrsaHookYamlParser`** — a finding means
  exactly what the loader does (skip, logged, never fatal); the event segment is
  checked first (the registry lists per event — unknown event = invisible).
  Hooks register only with project activation — the area writes
  the document, the loader loads it at bootstrap/refresh.
  The write path via the document REST accepts a user actor (verified) —
  the area uses the same path as every operator edit; the hook tools
  additionally stay the agent path with admin gate and SYSTEM actor for the audit.

**Twelfth and thirteenth area: guards, wizards** — the last two
area candidates from the `_vance/` inventory, both path-based, both
raw text (no view/codec):

- **Guards** (`vance-guard`, new, `guardSettingsProvider.ts`): `_vance/guards/`,
  flat, `.js` — the **script library**, not the wiring: which recipe
  fires which guard at which point stays in the recipe `guard:` block that
  quotes the path. The server handler `GuardDocKindHandler` **delegates to the
  parse-only GraalJS validator** (`JsValidationService`) — the same
  `Source.newBuilder + Context.parse` as in the executor. Rationale: the points
  are not uniform — STOP/TERMINATE and START fail-open (a script error
  is absorbed, the guard silently never runs), COMMAND fail-closed (a script
  error breaks the command). A syntax finding is worth both. The fix on the validator
  (`js.top-level-await` + experimental gate as in the executor)
  prevents false positives: the bundled `llm-judge.js` shipped with a
  top-level `return` — a GraalJS syntax error that fail-open swallows, the
  guard silently never ran; the script is repaired (if/else instead of early return).
- **Wizards** (`vance-wizard`, new, `wizardSettingsProvider.ts`):
  `_vance/wizards/`, flat — **the first area with a user layer**: the
  wizard cascade is `project → _user_<login> → _vance → classpath`, and the
  user scope of the panel is exactly the `_user_` level; the same provider serves
  all three scopes unchanged. The server handler `WizardDocKindHandler` runs
  via a `validateBody` seam on the canonical `WizardLoader.parse` — a
  finding is what the loader skips with WARN (localized
  title/description, at least one field, Pebble-compiling `promptTemplate`).
**Inherited entries (contract extension).** Until now every area listed
only the documents of the selected scope. For kinds with a cascade that is too
little: whoever selects a project also wants to see what it inherits from the
tenant or from the shipped defaults. A provider may therefore deliver, next to its
`SettingsDocRow`s (`documentId`, the scope owns the document), also
`SettingsInheritedRow`s — `inherited: 'tenant' | 'bundled'`, **without**
`documentId`; `list` returns `SettingsAreaRow[]` (the union). The host shows
inherited rows under its own, with an origin badge, without delete and without
open; the only action is **"Override here"** → the optional
provider hook `override(scope, row)` creates a local copy with the
resolved content and returns its `SettingsDocRow`, the host opens it
immediately. The copy shadows the original only in this scope; whoever deletes it
gets the inherited one back. Inherited rows without `override` would be a
dead end — the contract couples both. Existing providers stay
unchanged (`SettingsDocRow` is the same type as before, only with
`inherited?: undefined` as the discriminator). Candidates for the same path:
prompts, recipes, themes — there it is still outstanding.

**Fourteenth area: server tools** (`vance-server-tool`, new, core client;
`serverToolSettingsProvider.ts`, `ServerToolFormView.vue`, `serverToolCodec.ts`)
— has **replaced** the page of its own `tools.html`. `_vance/server-tools/`, flat,
**typed**: the form of the old page as the kind view (type, description,
active/primary, pack presets, labels, now also `promptHint`), for
`mcp_server` the structured server form with JSON toggle, login block
and connection test (mcp-client-oauth.md §6), for all
other types JSON parameters with the parameter schema of the type. The model is the
whole YAML map; the codec writes in the order of the server writer
(`ServerToolConfigYamlWriter`) so that diffs look the same. The **first
area with inherited rows**: own documents come from
`documents/folder`, the cascade including the tier from the unchanged admin list
(`GET admin/projects/{p}/server-tools`, `source` `TENANT`/`BUNDLED`);
`override` reads the resolved tool (`GET …/server-tools/{name}`) and writes
it as a document into the scope. `create` seeds a **switched-off** MCP server
(a server without a URL would fail on the first lookup). Only tenant and
project layers — the cascade has no user layer.
Saved via the document pipeline; the registry follows via the
existing `ServerToolDocumentListener`. Because the admin REST was so far the
only checking write path, the `ServerToolDocKindHandler` now checks
the same on the document: `ServerToolLoader.validateYaml` (what the loader would silently
skip) and the type against the `ToolFactoryRegistry` (what
`ServerToolService` rejects). Login and test act on the **saved**
state (the server resolves the tool by name) — the view says so. The
MCP login returns via `returnTo` with `mcpLogin=1` to exactly the open view
(settings entry or Cortex tab). The admin REST
(`/admin/projects/{p}/server-tools…`) continues to exist unchanged.

**MCP packs and skills are no areas** (decision): MCP/REST packs
are client files of the foot (`.vancetope/foot-tools/`), no document in
the scope; skills are kit-bundled manuals, no configuration document.
Neither has anything that an area could inventory.

**Prospectively (deliberately not yet):** carry the area declaration server-side
and validate it fail-fast at boot (like the setting form loader).
Until then the client registry entry is the truth.

**Standard shell behavior (focus model):** the settings page runs
the EditorShell in standard mode like every other editor (Cortex, chat,
insights, tools, runs, …): `focus-model="auto"` + `v-model:focus-zone` +
`full-height` (spec `web-ui.md` §7.2.1). Thereby on small
viewports (≤900px) the sidebars collapse to 0, the reclaim handles at the
zone edges bring them back, the focused zone stands out — and the
project selection on the left reports `@focus-main`, so that selecting a project jumps
back into the content. The left sidebar is the `ProjectListSidebar` used everywhere.

**Context help via the standard drawer** (resolution in `settingsHelp.ts`):
the settings page uses the **helpPath prop of the EditorShell** — the same
"?" toggle in the topbar, the same drawer, the same `useHelp` load as in
Cortex. The settings contribution is only the **resolution** of which file
the context wants (three levels):

1. **Entry open** → `doc-kind-<kindId>.md` — the **Cortex convention**:
  exactly the same file that the Cortex help tab shows for this document.
  One file per document kind, one place to maintain.
2. **Area open** (entry list) → `settings-area-<areaId>.md` — what this
  area configures, naming conventions, cascade, pitfalls. Without a
  Cortex counterpart.
3. **Otherwise** (area list, forms/properties/advanced) → `settings.md` —
  the page itself.

A path change leaves the drawer open as the user has set it and
swaps the text (EditorShell contract). Missing files are a "no
help yet" hint, no error — help grows incrementally. All areas and
their editor document kinds are covered; the feed source helps lie in the
**Centauri addon** (classpath resources move with the addon,
`ClassPathResource` finds them).

### 3.2 The "Settings" tab — setting forms

`GET /brain/{tenant}/setting-forms?projectId=<projectId>` — unchanged.
Without a parameter (= tenant row) the tenant context applies; for the user row
`_user_<login>` is passed as `projectId`, whereby `availableIn` globs
(`_user_*`) and the live cascade values filter correctly. A click on a card
opens the form **inline** (`SettingFormView.vue`, reused unchanged)
with a back button; apply/validate/reset run via the existing
setting forms endpoints.

### 3.3 The "Project/Tenant" tab — management (tenant and project scopes only)

The complete management port of the scopes page, with the same backends and
i18n keys (`scopes.project.*`, `scopes.group.*`, `scopes.tenant.*`,
`scopes.kit.*`, `scopes.sessionGroups.*` — the vocabulary of the scopes page
lives on here):

- **Tenant card** (`TenantCard.vue`, tenant scope): name read-only, title,
  enabled, save via `admin/tenant` (`useAdminTenant`).
- **Group card** (`GroupCard.vue`, when a group row is selected): name
  read-only, title, enabled, delete (the reserved group `archived` is
  read-only) via `admin/project-groups` (`useAdminProjectGroups`).
- **`ProjectTab.vue`** (project scope):
  - Properties card: title, enabled, group (move), the read-only facts
    (status, pod, claimed, lifecycle type + explanation, placement
    pending, created) via `admin/projects` (`useAdminProjects`);
    save via `PUT`, archive via `archive` (confirm-guarded),
    **copy** (dialog with report — stays open, because the report is
    the point of the operation; the open button jumps to the copy project).
  - Languages card: `chat.language` / `content.language` as dropdowns via
    the settings REST (`useScopeSettings`, project wire scope) — "not
    set" deletes the override, the cascade falls outward. Language names
    from `Intl.DisplayNames`, no second label table.
  - Session groups card: list (with session counter), rename inline,
    delete (confirm), create with slugify — `admin/session-groups`
    (`useSessionGroups`).
  - `KitAdminSection.vue`: installed kits (signature status, license expiry,
    origin artifacts), install (project picker for `project:` sources +
    library picker + git form), update/single/all, apply (trackInstall
    off), export (source role), uninstall (prune question), per-kit config
    (update policy rules, sortIndex) — via `useKitAdmin` /
    `useKitSourceProjects`, reused unchanged.
  - `ToolTemplatesSection.vue`: the tool template catalog
    (`_tenant/config/tool-templates.yaml`) with search, input dialog,
    prefill from the last apply and result report — **replaces the
    page of its own `tool-templates.html`**. Stands next to the kits, because a
    template is a kit with a form: it installs documents, settings and
    server tools into the scope — an action on the scope, not an area. The target is
    the scope itself (the free project field of the old page lapses); in the
    tenant scope the section stands under the tenant card and writes to
    `_tenant`. The catalog is tenant-admin-only — on `403` the
    section stays hidden. Backend (`admin/tool-templates/*`) unchanged.

The tab is **scope-geared**: it appears only for tenant and project
scopes (label "Tenant" or "Project" — the scope, not a generic
word); a URL with `tab=properties` on the user row falls back to the
settings tab (`effectiveTab`), and a scope switch with an open
tab lands on the settings tab.

**Sidebar in edit mode:** the reused `ProjectListSidebar`
(`edit-enabled`, `show-group-rows`) brings project/group creation (with
kit catalog dropdown), drag & drop move and the status badges (disabled,
archived, ⏳ waiting for pod); the settings page reacts to
`@data-changed` as the scopes page did before (reload, selection, banner — incl.
"created, waiting for placement").

### 3.4 The "Actions" tab — operator actions (tenant and project scopes only)

Operator commands behind a **backend SPI**: every action is an
`AdminAction` Spring bean in the brain (id, multilingual title/description
maps with `en` fallback, scope type, run) — the registry collects all beans,
addons can contribute some without host code. REST:
`GET admin/actions` (descriptors) and `POST admin/actions/{id}?projectId=…`.
The controller enforces ADMIN on the tenant (and for project runs on the
project); a `TENANT_ONLY` action with projectId is a 400 before it runs.

The result is **one generic form for all actions**
(`AdminActionRunResultDto`: ok, summary, items with key/ok/detail/durationMs)
— the tab renders every action without knowing it. A finding (failed
model ping) is ok=false with HTTP 200; only execution aborts become errors.

Actions (v1):
- **`model-catalog-refresh`** (TENANT_ONLY) — immediate catalog reload instead of the
  30-minute timer. Migrated here from the profile.
- **`model-discovery`** (TENANT_ONLY) — a discovery run over the tenant
  (walks all projects, writes `_vance/model-auto/`). Migrated from the profile.
- **`model-check`** (TENANT_AND_PROJECT) — checks **only the configured
  aliases** (`ai.alias.*`, e.g. default:code), not the whole catalog:
  every alias is resolved as a spawn would resolve it, every
  **distinct** target model gets exactly one minimal call ("Hello").
  Bounded parallel (5, 20 s deadline each).
- **`research-check`** (TENANT_AND_PROJECT) — a minimal investigation via
  the same dispatcher as the research tools; the tenant checks `_tenant`.

The tab is scope-filtered: on project rows TENANT_ONLY actions disappear,
the user scope does not show the tab. The URL `tab=actions` is state as everywhere.

### 3.5 The "Advanced" tab — raw editor


Free key/value editing per scope via the existing
`AdminSettingsController` surface (`useScopeSettings` composable, reused
without change): list, inline edit, delete, create with type choice.
The same editor as the raw tab of the old scopes page — built as a **new,
standalone component** (`RawSettingsPanel.vue`), not extracted from
`ScopesApp.vue`.

Semantics as in the scopes page: empty for encrypted types means
"do not change"; `""` for plaintext types is the explicit
cascade breaker; `null` values continue to cascade (the display distinguishes
"empty — inherits" from "empty — does not inherit").

**Permission hint:** listing the admin settings REST requires
tenant ADMIN (existing behavior, the same backend rule as the
scopes page). Users without this role see in the raw tab the error message
of the endpoint — the guided forms stay usable, they authorize per
scope on apply.

---

## 4. Navigation — the URL is the state

The page follows the Cortex contract (`cortexUrl.ts`): **the URL is the
state**, no hidden session storage. The owner of the query contract is
`settingsUrl.ts` (parse/serialize/push/replace in one place):

| Parameter | Meaning |
|---|---|
| `scope` | `tenant` \| `user` \| project name (every non-keyword value) |
| `tab` | `areas` (areas) \| `properties` (management, tenant/project only) \| `actions` (actions, tenant/project only) \| `raw` (advanced); missing = settings (forms, default, not serialized) |
| `form` | Name of the opened setting form; missing = form listing |
| `area` | Kind ID of the opened area; missing = area list |
| `entry` | Document ID of the opened entry; missing = entry list |
| `group` | Selected project group row (only sensible with `scope=tenant&tab=properties`); missing = no group. Struck on every scope switch. |

Consequent behavior: browser back/forward navigates between visited
scopes/forms, F5 keeps the state, shared links reproduce the
view. A stale form (scope switch, the listing no longer has the form)
is struck from the view instead of being rendered dead.

**Deep link from the user menu:** the topbar menu entry "Settings"
builds `editorHref('settings', { scope: 'user' })` — thus it is no
special case, but one of the ordinary addresses of this page.
`editorHref` (`platform/editorHref.ts`) is the one place for surface URLs;
`settings` is a `StandaloneSurface` with its own Vite entry
(`settings.html`).

---

## 5. UI structure

```
settings.html (standalone surface)
└── EditorShell (mandatory shell)
    ├── Sidebar
    │   └── ProjectListSidebar (component reused: group rows,
    │       filter, edit mode: create + drag & drop move, kit catalog,
    │       status badges)
    └── Main
        ├── Scope header (label + wire ID) + banner
        ├── Tab bar: Areas | Settings | Project/Tenant* | Advanced
        │             (* only tenant/project scopes, label = the scope)
        ├── Areas: area list → entry list (+add/delete)
        │   └── Entry opened: back + AreaEntryView (inline kind view)
        ├── Settings: form listing by category
        │   └── Form opened: back + SettingFormView
        ├── Project/Tenant:
        │   ├── Group selected (group=…): GroupCard
        │   ├── Tenant: TenantCard, ToolTemplatesSection
        │   └── Project: ProjectTab — properties card (title, enabled,
        │       group, facts, archive, copy), languages card
        │       (chat/content.language), session groups card,
        │       KitAdminSection (installed kits, install/update/export,
        │       per-kit config), ToolTemplatesSection
        └── Advanced: RawSettingsPanel
```

Component rules per `agent/face.md`: primitives from `@vance/components`,
DaisyUI only in the allowed directories, i18n in the own
`settings.*` namespace (en + de), everything user-facing translated.

---

## 6. Cutover state and open items

- **The scopes page is gone:** parity is complete (tenant, group,
  project card incl. languages, session groups, copy, kits, raw editor,
  setting forms listing, create/move/badges) and the link check
  has run — `scopes.html`, `setting-forms.html` including apps and
  Vite entries are deleted; `editorHref` no longer knows the surfaces.
  All entries (landing tile, Megadodo kit link, user menu) point to
  `settings.html`. The `scopes.*` i18n keys that the ported components
  use live on; dead page ballast (`scopes.settingsPanel.*`,
  `scopes.sidebar.*`, …) is removed.
- **Tools and tool templates pages are gone:** `tools.html` and
  `tool-templates.html` including apps, Vite entries, `editorHref` surfaces and
  landing tiles are deleted. Server tools are an area (§3.1), the
  templates a section in the project/tenant tab (§3.3). The help of the old
  page lives on as `doc-kind-vance-server-tool.md`, plus
  `settings-area-vance-server-tool.md`.
- **No server-side kind declaration** (see §3.2) — the client registry
  stays the truth until caught up.
- **Areas extended (done):** AI models, recipes, chat themes,
  report themes and prompts (core client, path-based inventories) are there as
  `settingsProvider` contributions; MCP packs and skills are deliberately no
  areas (no configuration documents, §3.1).
- **Open:** category vocabulary of the areas (coarse groups in the
  area listing) and the server-side area declaration (§3.1).

---

*See also: specification/settings-panel.md
(design history, strangler phases, parity checklist) |
specification/settings-panel.md (implementation docs)*
