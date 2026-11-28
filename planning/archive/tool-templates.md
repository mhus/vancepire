# Tool Templates

> **Ziel:** „Ich will Jira" → zwei Klicks oder ein Chat-Satz → Tool ist
> konfiguriert. Heute ist das ein 20-Minuten-Cookbook mit zwei `curl`s
> und Settings im YAML. Templates lösen das, ohne ein zweites
> Provisioning-System parallel zu Kits zu bauen.

## 1. Idee in einem Satz

**Templates sind Kits + ein Input-Schema + Variable-Substitution beim Apply.**
Bestehende `vance-kits/tools/<service>/`-Struktur bleibt, kriegt ein
`template.yaml` daneben, der `KitService.apply` lernt Inputs.

## 2. Was wir _nicht_ bauen

- Kein eigenes Provisioning-System.
- Keine neue Storage-Klasse — Templates sind Kits, Outputs sind
  Documents + Settings.
- Keine Tool-spezifische Wizard-UI — eine **generische** Form-Component
  rendert jedes Template-Schema.

## 3. Datenmodell

### 3.1 Template-Manifest (`vance-kits/tools/<service>/template.yaml`)

```yaml
name: jira                          # Kit-name == template-name
title: "Atlassian Jira"
description: "Connect Jira via REST API + OAuth 2.0 (3LO)."
icon: jira                          # optional, Web-UI hint

inputs:
  - name: clientId
    type: string
    label: "OAuth Client ID"
    help: "From developer.atlassian.com/console → your app → Settings"
    required: true
  - name: clientSecret
    type: password
    label: "OAuth Client Secret"
    required: true
    target:                         # PASSWORD-Inputs MUST declare target
      kind: setting
      scope: project                # tenant | project | user
      project: _tenant              # only for scope=project; otherwise resolved at apply
      key: oauth.atlassian.client_secret

postInstall:                        # optional hook the Web-UI/agent shows after apply
  kind: oauth-connect
  provider: atlassian               # links to "Connected Accounts" / oauth init
  message: "Click 'Connect Atlassian' to authorize."
```

`inputs:` is a flat list — type ∈ `{string, password, boolean, integer, select}`.
`target:` is required for `password` (security: nothing-in-document) and
optional for everything else (default: inline into the substituted YAML).

`select` has a `choices:` block; `integer` may have `min`/`max`.

### 3.2 Documents with placeholders

Same paths as today, but YAML carries `{{var:<fieldName>}}` where the
input value goes. Example `documents/oauth/atlassian.yaml`:

```yaml
type: atlassian
clientId: {{var:clientId}}
authorizeUrl: https://auth.atlassian.com/authorize
tokenUrl: https://auth.atlassian.com/oauth/token
scopes:
  - read:jira-work
  - read:jira-user
  - write:jira-work
  - read:me
  - read:account
  - offline_access
extra:
  usePkce: true
```

Substitution runs **once at apply time** — the persisted document has
concrete values, not templates. Re-applying with new inputs overwrites.

### 3.3 Tenant Catalog (`_tenant/config/tool-templates.yaml`)

Separate file from `project-kits.yaml` — orthogonal concept.

```yaml
catalog:
  - kit: tools/jira
    origin: vance-kits.git
    branch: main
    title: "Atlassian Jira"          # display override (optional, falls back to template.yaml)
    category: developer-tools
  - kit: tools/imap-mailbox
    origin: vance-kits.git
    title: "IMAP Mailbox"
    category: communication
  - kit: tools/smtp-sender
    origin: vance-kits.git
    title: "SMTP Sender"
    category: communication
```

Tenant-Admin kuratiert die Liste — was hier nicht steht, taucht im
Wizard / im Agent-Tool nicht auf.

## 4. Apply-Pfad

```
KitService.applyTemplate(originUrl, kitPath, Map<String,String> inputs)
  1. Clone kit (existing JGit path)
  2. Parse template.yaml — validate inputs against schema
     - required fields present
     - type matches (booleans, integers parsed)
     - select values in choices
     If validation fails → KitException, no side effects
  3. For each Document in kit:
     - Read content
     - For every {{var:<name>}}: replace with inputs[name]
     - If any input has target.kind=setting, REMOVE its placeholder
       references and instead write the setting (encrypted for password)
     - Persist substituted document via DocumentService
  4. Persist target=setting inputs via SettingService
  5. Return ApplyResult with postInstall hook (if any) for caller display
```

**Atomicity:** failures mid-apply leave partial state. We accept this
for v1 — recovery is just „re-apply, it's idempotent".

## 5. Three consumers, one code path

| Consumer | Calls |
|---|---|
| **Web-UI Wizard** | `POST /brain/{tenant}/tool-templates/apply` with body `{ template, inputs }` |
| **Chat-Agent** | Tool `tool_template_apply` (server-tool built-in) → same service method |
| **CLI / curl** | Same REST endpoint |

The wizard renders the form from `template.yaml#inputs`; the agent
walks the schema via `tool_template_describe` and asks the user
field-by-field; both end up at `applyTemplate(...)`.

## 6. Agent flow

Three new built-in tools in `vance-brain`:

```
tool_template_list              → [{ name, title, description, category }]
tool_template_describe(name)    → { template.yaml content, postInstall, status:
                                    installed=true/false, missingInputs=[…] }
tool_template_apply(name, inputs)
                                → { applied: true, postInstall: <hook> }
```

Plus a manual `manuals/tool-installation.md` that the agent reads
(`doc_lookup` server-tool). Recipe:

```
User: "richte mir Jira ein"
Agent:
  1. tool_template_list → finds jira
  2. tool_template_describe(jira) → schema + postInstall
  3. ASK_USER: "Brauche clientId from developer.atlassian.com — hast du eine?"
  4. ASK_USER: "Client secret? (ich speicher's encrypted in Tenant-settings)"
  5. tool_template_apply(jira, {clientId, clientSecret})
  6. ANSWER: "Drin. Jetzt einmal: Web-UI → Connected Accounts → Connect Atlassian"
```

## 7. Web-UI Wizard

- **Settings → Tool Templates** page lists `catalog` from
  `tool-templates.yaml`.
- „Install" button → modal with form rendered from `template.yaml#inputs`.
  Generic component `<TemplateInputForm :inputs="schema.inputs" />` —
  one component handles every template.
- Apply → REST call → on success show `postInstall.message` with a
  prominent action button (e.g. "Connect Atlassian" links to OAuth
  init).
- Re-Install variant for already-installed templates: form is pre-filled
  with non-secret current values, secrets blank with placeholder.

## 8. Reihenfolge der Implementierung

1. **Datenmodell + Apply-Code** (vance-shared/vance-brain, ~3h)
   - Template parse + validate
   - Variable-Substitution
   - KitService.applyTemplate
   - Tests

2. **Catalog + Admin-REST** (~2h)
   - `tool-templates.yaml` Loader (analog zu ProjectKitsCatalog)
   - `GET /brain/{tenant}/admin/tool-templates` (list)
   - `GET /brain/{tenant}/admin/tool-templates/{name}` (describe)
   - `POST /brain/{tenant}/admin/tool-templates/{name}/apply` (apply)

3. **Chat-Agent-Tools** (~1h)
   - 3 ToolFactory-Beans (`tool_template_*`)
   - Manual + `doc_lookup`-Wrapper
   - Bestehende Recipe-Tags `@tool-install` o.ä. damit Eddie das primary hat

4. **Web-UI Wizard** (~4h)
   - Multi-page entry `tool-templates.html` (analog connected-accounts)
   - Vue-Form-Component `<TemplateInputForm>`
   - Settings-Sidebar-Link

5. **Bestehende Kits aufs Template-Schema migrieren** (~1h)
   - `vance-kits/tools/jira/` — template.yaml + placeholders
   - Neu: `tools/imap-mailbox/`, `tools/smtp-sender/`
   - Neu: `_tenant/config/tool-templates.yaml` Bootstrap-Eintrag

6. **Anus-Commands für Catalog-Bootstrap** (~1h)
   - Brain: `ToolTemplateCatalogScanService` (clone repo → `tools/*/template.yaml` → DTO) + `POST /admin/tool-templates/scan`
   - Anus: `tool-templates show | import | update` (`--git`, `--ref`,
     `--mode merge|overwrite`, `--dry-run`, `--token`) analog zu
     `project-kits show|import|update`. Default-Repo
     `https://github.com/mhus/vance-kits.git`.

## 9. Bewusst NICHT in v1

- **Update / Diff**: Templates re-apply ist heute ein „overwrite", kein
  „update with merge". V2 wenn jemand das ernsthaft braucht.
- **Inter-Template-Abhängigkeiten** (z.B. „IMAP-Tool braucht erst SMTP")
  — kommt nie, würde die Kit-Hierarchie überlasten.
- **Schema-Versionierung**: `template.yaml` ist heute Schema-frei. Wenn
  wir das Schema ändern, Templates manuell migrieren. Inputs sind
  klein, das tut nicht weh.
- **Custom Validation per Input** (Regex, URL-Validierung): User
  bekommt's halt mit dem ersten Connect-Versuch zu spüren. Wir
  lassen Atlassian/SMTP/IMAP die echte Validierung machen.
