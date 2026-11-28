# Tool Templates v2 — Features, Derived Variables, Re-Apply

> **Wofür:** Atlassian (Jira *und* Confluence in einem Kit), Google Workspace
> (Mail + Drive + Calendar), Microsoft 365 (Outlook + OneDrive + Teams). Ein
> Template, mehrere optionale Features, OAuth-Scopes als Vereinigung über
> die ausgewählten Features. Plus: Pre-Fill beim Re-Open des Wizards.

Voraussetzung: Tool Templates v1 (`planning/archive/tool-templates.md` Phase 1–4½)
ist eingespielt.

## 1. Idee in einem Satz

Drei orthogonale Erweiterungen am bestehenden Template-DSL:

1. **`multiselect`-Input** — Checkbox-Liste über benannte Features.
2. **`derived:`-Block** — vom Applier berechnete Variablen (z.B. Scope-Union
   aus den gewählten Features), substituiert wie normale Inputs.
3. **`documents:`-Filter-Overlay** — optional pro Document deklarieren,
   welches Feature es voraussetzt; ohne Block bleibt das v1-Verhalten
   (alles wird installiert).

Plus eine vierte, unabhängige Persistenz-Schicht:

4. **`<project>/_vance/tool-templates/<name>.applied.yaml`** — non-secret
   Form-State, geschrieben nach erfolgreichem Apply, gelesen vom Web-UI
   Wizard für Pre-Fill.

## 2. Was wir _nicht_ bauen

- **Keine Conditions auf einzelne Inputs** (z.B. „Feld X required-wenn-Y").
  Features sind der einzige Bedingungsmechanismus — alles andere ist DSL-Wildwuchs.
- **Keine Pebble-Conditionals in Documents.** File-Content bleibt
  `{{var:...}}` only; Computation passiert ausschließlich im
  `derived:`-Block des template.yaml.
- **Keine History.** `.applied.yaml` wird bei Re-Apply **überschrieben** —
  immer der letzte Stand reicht. Audit-Trail gehört in den event-log.
- **Keine Secrets in `.applied.yaml`.** Hart, durch Test eingefroren
  (siehe §6).

## 3. Datenmodell

### 3.1 Multiselect-Input

Neuer enum-Wert `MULTI_SELECT` in `TemplateInputType` (Java-Konvention)
bzw. `multiselect` in YAML. Speichert eine **Liste** von String-Werten,
nicht einen einzelnen String wie alle anderen Typen heute.

```yaml
inputs:
  - name: features
    type: multiselect
    label: "Welche Atlassian-Produkte nutzt du?"
    help: "Mindestens eines wählen. Du kannst das Template später erneut anwenden."
    required: true                # Liste mit ≥1 Eintrag
    choices:
      - value: jira
        label: Jira
        default: true
      - value: confluence
        label: Confluence
        default: false
```

`choices:` für `multiselect` ist eine Liste von `{value, label, default}`
(reicher als bei `select`, wo `choices:` heute ein flacher String-Array
ist). Speicherung im JSON-Wire-Format: `inputs.features = ["jira", "confluence"]`
(JSON-Array). Im `inputs: Map<String,String>` der bestehenden REST-API
heißt das: Wert kommt als JSON-encoded String an (`"[\"jira\", \"confluence\"]"`).

**Validation am Apply-Path:**
- Jeder Wert muss in `choices[].value` vorkommen.
- `required: true` ⇒ Liste hat ≥1 Eintrag.

### 3.2 Derived-Block

```yaml
# Vom Applier berechnet, BEVOR Substitution läuft. Resultate landen
# als normale Variablen im Substitutions-Kontext und können in
# Documents mit {{var:<name>}} referenziert werden.
derived:
  - name: oauth_scopes
    kind: union
    from: features                      # name eines multiselect-Inputs
    base:                               # immer dabei, unabhängig von der Auswahl
      - read:me
      - offline_access
    perChoice:                          # Wert pro multiselect-Choice
      jira:
        - read:jira-work
        - write:jira-work
        - read:jira-user
      confluence:
        - read:confluence-content.all
        - write:confluence-content
```

**Rendering-Konvention für `kind: union`:**

- Resultat ist eine **deduplizierte Liste** (in Reihenfolge: base zuerst,
  dann pro `from`-Wert in Reihenfolge der User-Auswahl, dann pro `perChoice`-Eintrag).
- Substituiert als YAML-Flow-Sequence: `[a, b, c]`. Werte werden geyaml-quoted
  wenn sie Sonderzeichen enthalten (Doppelpunkte sind in Atlassian-Scopes
  üblich → werden gequotet).
- Leere Liste (alle Features abgewählt, keine `base:`) → rendert als `[]`.

Beispiel `documents/oauth/atlassian.yaml`:

```yaml
type: atlassian
clientId: {{var:clientId}}
scopes: {{var:oauth_scopes}}
```

Nach Substitution mit `features=[jira]`:

```yaml
type: atlassian
clientId: abc123-from-form
scopes: [read:me, offline_access, "read:jira-work", "write:jira-work", "read:jira-user"]
```

**Spätere `kind:`-Varianten** (nicht v2): `csv` (Komma-Liste), `flag`
(„dieses Feature ist aktiv" → boolean), `count`. YAGNI bis konkreter Bedarf.

### 3.3 Documents-Filter-Overlay

```yaml
# Optional. Documents NICHT hier gelistet werden wie bisher unbedingt
# installiert (Backward-compat: existierende Templates brauchen den Block
# nicht). Documents hier gelistet werden nur installiert, wenn die
# requires-Bedingung erfüllt ist.
documents:
  - path: server-tools/jira_rest.yaml
    requires: jira                      # Feature-Wert; auch Liste erlaubt: [jira, confluence]
  - path: server-tools/confluence_rest.yaml
    requires: confluence
```

**Semantik:**
- `requires: <feature>` — Document wird installiert wenn `<feature>` in der
  Auswahl des `multiselect`-Inputs steht, das vom `derived:`-Block referenziert
  wird. (Es darf nur **ein** `multiselect`-Input geben, der als Feature-Trägt
  dient — Annahme in v2, einfache Lookup-Logik.)
- `requires: [a, b]` — Any-of: installiert wenn `a` ODER `b` ausgewählt sind.
- Document-Pfad ist relativ zu `<kit>/documents/`. Pfade die in `documents:`
  aufgeführt werden aber nicht physisch existieren → Apply schlägt **fail-fast**
  fehl (Schema-Validierung schon beim Parse).
- Settings (via `target.kind: setting`) sind **nicht** filterbar — sie werden
  durch die Inputs gesteuert, und Inputs werden alle als nicht-installiert
  betrachtet wenn der User leere Werte eingibt. (Erweiterung kann später kommen.)

### 3.4 `.applied.yaml`

Pfad: **`<project>/_vance/tool-templates/<template-name>.applied.yaml`**.

`_vance/` ist die per-Projekt-Konvention für „non-project" Configs. Wird
vom Applier nach erfolgreichem Kit-Apply geschrieben.

```yaml
template: atlassian                     # template-name (== catalog key)
appliedAt: 2026-05-20T07:30:00Z         # UTC, ISO-8601
appliedBy: wile.coyote                  # subject-id des Actors
sourceCommit: "abc123def456…"           # commit der Kit-Quelle (KitInstaller liefert das)
inputs:
  clientId: "abc123-from-form"
  features:                             # multiselect: als YAML-Liste
    - jira
    - confluence
  # clientSecret bewusst NICHT hier (type: password)
features:                               # convenience: zeigt die Auswahl auch top-level
  - jira
  - confluence
derived:                                # auch zum Pre-Fill nicht nötig, aber für Debugging
  oauth_scopes:
    - read:me
    - offline_access
    - read:jira-work
    - write:jira-work
    - read:jira-user
```

**Read-back:** Web-UI Wizard ruft beim Öffnen `GET /admin/tool-templates/{name}/applied?projectId=<p>`. Antwort:
- `404` → Template noch nie auf dieses Projekt angewendet. Form leer (mit
  `defaultValue` aus template.yaml).
- `200` → JSON-Repräsentation des `.applied.yaml`. Wizard pre-filled, zeigt
  Banner „Zuletzt angewendet am … von …". Passwort-Felder bleiben leer
  (siehe §6).

## 4. Was filtert raus aus `.applied.yaml`

**Harte Regel** (eingefroren durch Unit-Test):

1. `type: password` → niemals.
2. `type: multiselect` → wird gespeichert (kein Geheimnis).
3. Alle anderen → wird gespeichert.

Setting-Targets (`target.kind: setting`) für non-PASSWORD-Inputs werden
auch gespeichert — die Settings-Collection bleibt SoT, aber das ist
nur ein Pre-Fill-Cache. Bei Drift gewinnt das Setting; `.applied.yaml`
ist nur Hint.

## 5. Atlassian-Migration

Bestehender Kit `vance-kits/tools/jira/` wird zu `vance-kits/tools/atlassian/`
umbenannt. Reine v2-Template-Form, kein Backward-Compat-Shim:

```
tools/atlassian/
  kit.yaml                    # artifact: true (unchanged)
  template.yaml               # multiselect features + derived oauth_scopes + documents-overlay
  documents/
    oauth/atlassian.yaml      # nutzt {{var:clientId}} + {{var:oauth_scopes}}
    server-tools/
      jira_rest.yaml          # requires: jira
      confluence_rest.yaml    # requires: confluence (NEU)
```

Catalog-Eintrag `name: atlassian` (statt heute `name: jira`).

**Breaking change:** Tenants, die heute schon `jira` installiert haben,
behalten ihren existierenden State (Documents + Settings) — der Apply-Pfad
schreibt nur, was im Kit gerade drin ist. Wenn jemand auf `atlassian` migrieren
will, muss er das Template neu anwenden (über die Web-UI oder `anus tool-templates …`).

`tools/jira/` bleibt im Repo als deprecation-Tombstone mit README, der
auf `tools/atlassian/` zeigt. Catalog kann beides anbieten bis v3.

## 6. Implementation Plan

### Phase A — DSL-Erweiterung im Brain (~3h)

A1. `TemplateInputType.MULTI_SELECT` + `TemplateInput.choices` als
    `List<Choice>` (Choice = `{value, label, default}`) für multiselect;
    `select` behält flachen String-Array für Backward-Compat.

A2. `TemplateInput.value` als `String|List<String>` modelliert — neuer Helper
    `TemplateInputValue` mit `asString()` / `asList()`. REST-API akzeptiert
    JSON-Array oder String (JSON-Wire-Format).

A3. `TemplateDerivedDescriptor` (record) + `derived:`-Block im Parser.
    Validierung: `from` muss ein bekannter multiselect-Input sein,
    `perChoice` muss nur bekannte Choice-Values referenzieren.

A4. `DerivedEvaluator` (Service) — berechnet `kind: union`-Variablen aus
    den User-Inputs. Rendert Resultat als YAML-Flow-Sequence (mit
    SnakeYAML-Quoting-Konvention).

A5. `TemplateApplier` integriert derived-Resolution **vor** Substitution.

A6. `TemplateDocumentOverlay` (record) + `documents:`-Block im Parser.
    Validierung: Pfade müssen existieren, `requires` muss eine bekannte
    Choice referenzieren.

A7. `TemplateApplier` löscht ausgefilterte Documents aus dem build-tree
    vor `KitInstaller.apply`.

A8. Unit-Tests: multiselect-validation, union-rendering (mit/ohne base,
    mit/ohne Auswahl, Quoting), filter-overlay.

### Phase B — `.applied.yaml`-Persistenz (~2h)

B1. `TemplateApplier.writeAppliedState` — nach erfolgreichem
    `KitInstaller.apply`, schreibt als Document via `DocumentService.upsert`
    (also normale Mongo-Persistenz, kein Sonderfall) unter Pfad
    `_vance/tool-templates/<name>.applied`.

B2. `applied.yaml`-Filter: skip `type=password`-Inputs, keep alles andere.
    Unit-Test friert das ein („leaks clientSecret to applied state when …
    → fail with diagnostic, do not let through").

B3. `GET /admin/tool-templates/{name}/applied?projectId=<p>` — neuer
    Endpoint, liest das Document. 404 wenn nicht vorhanden.

B4. `useToolTemplates`-Composable: `loadApplied(name, projectId)` neben
    `describe(name)`. ToolTemplatesApp.vue ruft beim openDetail.
    Wenn vorhanden: pre-fill, Banner „Zuletzt angewendet am … von …".

### Phase C — Migration `tools/jira/` → `tools/atlassian/` (~1h) — DONE

Committed in vance-kits `1ccd1f9`.

C1. Neuer Kit `vance-kits/tools/atlassian/` mit dem v2-Template:
    `template.yaml` (multiselect features + derived oauth_scopes +
    documents overlay), zwei `server-tools/`-Documents (jira + confluence).

C2. `tools/jira/` bleibt mit Deprecation-README; Catalog-Eintrag bleibt
    bis v3 für Tenants, die noch nicht migriert haben.

C3. Catalog scan: `anus tool-templates update --tenant <t> --dry-run` zeigt
    den neuen Atlassian-Eintrag; merge übernimmt ihn, behält den alten
    jira-Eintrag.

### Phase D — Web-UI Wizard-Komponenten (~2h)

D1. `TemplateInputForm.vue` — neuer Branch für `type: multiselect`:
    rendert pro choice eine `VCheckbox`.

D2. `TemplateApplyResult.vue` zeigt Feature-Auswahl in der Stat-Liste.

D3. Banner „Zuletzt angewendet am … von …" in `ToolTemplatesApp.vue`,
    sichtbar wenn `.applied.yaml` für (template, projectId) existiert.

### Phase E — Doku-Updates — DONE

E1. `vance-kits/tools/README.md`: dokumentiert das v2-DSL, Beispiel mit
    atlassian. (in `1ccd1f9` als Teil von Phase C)

E2. `manuals/tool-installation.md` (Eddie-facing): erklärt multiselect für
    den Chat-Agent — der muss bei `apply` als JSON-Array übergeben. Plus:
    re-apply mit veränderter feature-Auswahl als Upgrade-Pfad, applied-state
    lookup für „was hatte ich zuletzt konfiguriert?". Auch
    `doc_tool_installation.yaml`-Description nachgezogen.

## 7. Reihenfolge

A → B → C → D → E. A allein ist schon useful (Power-User kann via
curl + multiselect-aware-Payload arbeiten); B macht es UX-vollständig;
C ist die Killer-Demo; D macht es klickbar; E ist Hausaufgabe.

## 8. Offene Fragen

- **Setting-Target-Filterung:** Soll ein Setting wie `oauth.confluence.client_secret`
  *nicht* angelegt werden wenn Confluence abgewählt ist? Aktuell wird das nicht
  gemacht (Settings hängen an Inputs, nicht an Features). Für v2 OK so —
  ungewählte Features führen einfach zu nie-genutzten Settings. Aufräumen-via-
  feature ist Phase F+, wenn überhaupt.
- **Multi-Multiselect:** Was wenn ein Template **zwei** multiselect-Inputs
  hat? In v2 darf nur einer als „feature carrier" für documents-overlay
  und derived dienen — implizit der erste. Wenn das ein Problem wird:
  explizites Flag `featureCarrier: true` einführen.
