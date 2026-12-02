# Vancetope — Setting Forms

> Ein **Setting Form** ist ein benanntes Formular, das Settings strukturiert konfiguriert — analog zu Wizards, aber statt einen Prompt-Text zu erzeugen, schreibt es direkt in die `settings`-Collection. Anwendungsfälle: "LLM für dieses Projekt umstellen", "Quota-Preset wählen", "Externes System anbinden" — überall dort, wo der nackte Key/Value-Editor zu sperrig ist und ein User-freundliches Formular Sinn macht.
>
> **Persistenz:** Setting Forms liegen als YAML-Dokumente unter `setting_forms/<name>.yaml` im Document-Layer. Der Cascade-Lookup `project → _user_<user> → _tenant → classpath:vance-defaults/setting_forms/` läuft über `DocumentService.lookupCascade` — dieselbe Mechanik wie Recipes, Wizards und Documents.
>
> Siehe auch: wizards (Shared Form-Engine) | [settings-system](settings-system.md) | [recipes](recipes.md) | [kits](kits.md)

---

## 1. Begriffe und Abgrenzung

| Begriff | Was es ist |
|---|---|
| **Setting Form** | YAML-Definition aus Form-Feldern + Settings-Output-Mapping. Produziert beim Submit eine Menge von Setting-Writes (und Deletes) auf einem definierten Scope. |
| **Direct-Mapped Field** | Form-Field mit `bindsTo`: 1:1-Korrespondenz zwischen Field-Value und einem Setting-Key. UI zeigt aktuellen Wert + Cascade-Source live an. |
| **UI-Only Field** | Form-Field **ohne** `bindsTo`: reines Preset (z.B. "Budget: small/medium/large"), wirkt nur auf abgeleitete `settings:`-Einträge. |
| **Computed Setting** | Eintrag in der `settings:`-Section: Setting-Key + Scope + Pebble-Template, das aus Field-Values einen Wert berechnet. |

**Setting Forms sind kein Spawn-Pfad.** Sie laufen nicht durch eine Engine, schreiben kein Document, erzeugen keinen Prompt. Sie sind reine **Settings-Editoren mit Branding** — alle Writes laufen durch den normalen `SettingService`-Pfad (Auth, Audit, Encryption für `PASSWORD`-Typ).

**Verhältnis zu Wizards:** Setting Forms teilen sich die Form-Engine (`FormField`-Schema, `FormFields.vue`-Renderer, `FormValidator`) — alles, was Wizards an Form-Infrastruktur haben, ist hier wiederverwendet. Die Setting Form ergänzt zwei Konzepte oben drauf: `bindsTo` auf Field-Ebene (direct mapping) und eine separate `settings:`-Section (computed values mit Pebble).

---

## 2. Setting-Form-Schema (YAML)

Eine Setting-Form-Datei hat folgende Top-Level-Felder. Der `name` kommt aus dem Dateinamen (`setting_forms/<name>.yaml`), nicht aus einem Feld:

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `title` | `LocalizableText` | ja | Anzeigename in Tab / Card |
| `description` | `LocalizableText` | ja | Kurze Beschreibung (1-2 Zeilen), erscheint unter dem Titel |
| `icon` | `String` | nein | Heroicon-Name (siehe [web-ui](web-ui.md) §7) |
| `category` | `String` | nein | Gruppierung für die Listing-Sortierung (z.B. `llm`, `quotas`, `integrations`) |
| `defaultScope` | `String` | nein | Default-Scope für alle `bindsTo`/`settings`-Einträge, die kein eigenes Scope mitbringen. Werte: `project` (Default), `user`, `tenant`. Siehe §6 |
| `fields` | `List<FormField>` | ja | UI-Eingabe-Felder, siehe §3 |
| `settings` | `List<ComputedSetting>` | nein | Output-Mapping mit Pebble. Wird beim Apply zusätzlich zu den `bindsTo`-Mappings ausgewertet. Siehe §5 |
| `clearable` | `boolean` | nein | Default `true`. Wenn `false`, kein "Reset"-Button im UI. Siehe §6.3 |
| `availableIn` | `List<String>` | nein | Glob-Pattern-Liste auf `projectId` für die Listing-Sichtbarkeit. Default `["*"]`. Siehe §2a (identisch zu Wizards) |

**LocalizableText** ist eine Map von Sprachcode auf String, z.B. `{ de: "LLM-Einstellungen", en: "LLM Settings" }`. Beim Rendern wird die Tenant-Default-Sprache verwendet, mit Fallback auf den ersten verfügbaren Eintrag.

---

## 2a. `availableIn` — Listing-Filter pro Projekt-Kontext

Setting Forms aus den unteren Cascade-Layern (`RESOURCE`, `VANCE`) erscheinen sonst in *jedem* Projekt-Kontext, in dem das Setting-Form-Listing aufgerufen wird. Manche Forms passen aber nur in bestimmte Kontexte — z.B. ein "User-Notifications"-Form ergibt nur im User-Namespace Sinn (`_user_<user>`), ein "Tenant-Branding"-Form nur in `_tenant`, ein "LLM-Setup" überall *außer* in `_*`-System-Projekten. `availableIn` filtert beim **Listing** (`GET /setting-forms`) anhand des angefragten `projectId`.

**Pattern-Syntax** — identisch zu Wizards §2a:

- Glob mit `*` als Wildcard für Zeichenfolgen ohne `/`.
- `!`-Prefix kehrt das Pattern um (Exclude).
- Ein Form ist sichtbar, wenn mindestens ein positives Pattern matched **und** kein Exclude-Pattern matched. Wenn nur Excludes angegeben sind, gilt implizit `*` als Include.
- Default (`availableIn` fehlt oder ist leer): wie `["*"]` — überall sichtbar.

**Verglichen wird gegen den `projectId`-Query-Parameter des Listing-Aufrufs.** Fehlt der, gilt `_tenant` als Vergleichswert.

### Bezug zu `defaultScope`

`availableIn` und `defaultScope` sind orthogonal, aber natürliche Partner. Faustregel pro Form-Kategorie:

| Form-Kategorie | typischer `defaultScope` | typisches `availableIn` |
|---|---|---|
| Projekt-Konfiguration (LLM, Quotas, Integrationen) | `project` | `[ "!_*" ]` — nur in fachlichen Projekten, nicht in `_tenant`/`_user_*` |
| User-Präferenzen (Notifications, UI, Per-User-Defaults) | `user` | `[ "_user_*" ]` — nur im User-Namespace, nicht in fachlichen Projekten |
| Tenant-Defaults (Default-Modelle, globale Quotas) | `tenant` | `[ "_tenant" ]` — explizit nur im Tenant-Projekt-Kontext |
| Universell (Anbindung externer Services, die überall greifen) | `project` mit User-Override-Fallback | `[ "*" ]` (Default) |

Der Filter ist eine **Höflichkeit gegenüber dem User** — er erzwingt nichts. Ein `defaultScope: user`-Form *technisch* in einem fachlichen Projekt aufzurufen ist erlaubt; es schreibt halt trotzdem in `_user_<user>` und der User wundert sich, warum die Änderung nicht projekt-spezifisch greift. Der `availableIn`-Filter blendet solche Verwirrungen aus, indem das Form gar nicht erst im Listing auftaucht.

### Beispiele

```yaml
# LLM-Setup: in jedem fachlichen Projekt verfügbar, nicht in System-Projekten
availableIn: [ "!_*" ]
```

```yaml
# User-Notifications: nur im User-Namespace
availableIn: [ "_user_*" ]
```

```yaml
# Tenant-Branding: explizit nur im Tenant-Projekt
availableIn: [ "_tenant" ]
```

```yaml
# Nur in einem ganz bestimmten Projekt (z.B. ein Form, das mit einem Kit kommt)
availableIn: [ "research-2026" ]
```

```yaml
# Überall (= Default, kann weggelassen werden)
availableIn: [ "*" ]
```

### Wirkungsbereich

- `availableIn` greift **nur beim Listing** (`GET /setting-forms`). Die `GET /{name}`-, `POST /{name}/apply`-, `POST /{name}/validate`- und `POST /{name}/reset`-Endpunkte bleiben pattern-blind — ein bekannt-gemachter Form-Name lässt sich also weiterhin direkt aufrufen (z.B. via Deep-Link oder programmatic).
- Project-installierte Forms (Source `PROJECT`, z.B. aus einem Kit) brauchen das Feld typischerweise nicht — sie sind durch die Cascade ohnehin nur im jeweiligen Projekt sichtbar. Relevant ist es vor allem für `RESOURCE`- und `VANCE`-Forms, die sonst überall mitgerendert würden.
- Auth-Checks (siehe §4.3) sind **unabhängig** vom Listing-Filter. Ein Form mit `defaultScope: tenant`, das einem Nicht-Admin-User durch fehlendes `availableIn` versehentlich gezeigt wird, scheitert spätestens beim Apply an der Permission. `availableIn` ist UX, kein Security-Boundary.

---

## 3. Form-Field-Typen

Setting Forms verwenden dasselbe `FormField`-Schema wie Wizards §3. Alle dortigen Typen (`string`, `textarea`, `password`, `integer`, `number`, `boolean`, `select`, `multi_select`, `repeat`) und Gemeinsam-Felder (`name`, `label`, `help`, `required`, `defaultValue`, `choices`, `rows`, `min`/`max`, …) gelten 1:1.

Setting Forms ergänzen vier Felder pro `FormField`:

| Feld | Typ | Bedeutung |
|---|---|---|
| `bindsTo` | `{ key: String, scope?: String }` | Direct-Mapping. Field-Value wird beim Submit als Setting unter `key` im angegebenen `scope` geschrieben. Ohne `scope` wird `defaultScope` aus dem Top-Level genommen. Siehe §4 |
| `showIf` | `String` (Pebble-Expression) | Field nur sichtbar, wenn Expression truthy. Field-Wert wird trotzdem mitgeführt, falls Sub-Templates ihn brauchen — UI-Logik, nicht Datenfilter. Siehe §5 |
| `writeIf` | `String` (Pebble-Expression) | Beim Apply: nur schreiben wenn truthy. Wenn falsy → Setting-Key wird **gelöscht** (Cascade-Reset). Greift sowohl für `bindsTo` als auch implizit für Computed Settings (siehe §5.2) |
| `choicesFrom` | `String` (Source-Name) | `select`/`multi_select` beziehen ihre Choices zur Laufzeit aus einem Inventar statt aus einer festen `choices`-Liste. Quellen siehe unten |
| `allowCustom` | `boolean` | nur `select`, Default `false`. `true` = das Feld akzeptiert Werte außerhalb der (dynamischen) Choices: Der Renderer wird zur filterbaren Combobox (Freitext + Filter), und die Submit-Validierung überspringt die Choice-Whitelist. Gedacht für Inventar-Listen (`choicesFrom`), deren Einträge verschwinden können — nicht für geschlossene Enums wie `provider`. |

**Type-Coercion zwischen Field und Setting:** Beim Schreiben in die `settings`-Collection wird der Field-Wert anhand des Field-`type` in den entsprechenden `SettingType` übersetzt:

| Field-Type | SettingType | Hinweis |
|---|---|---|
| `string`, `textarea`, `select` | `STRING` | Leer-Eingabe = eigenen Override entfernen bzw. geerbten Wert abschalten (siehe §6.4) |
| `password` | `PASSWORD` | Verschlüsselung durch `SettingService`. Leer-Eingabe = "nicht ändern" (siehe §6.4) |
| `integer` | `INT` oder `LONG` | Abhängig vom Wertebereich. Bei `bindsTo` kann optional `bindsTo.settingType: "LONG"` erzwingen. |
| `number` | `DOUBLE` | Geschrieben als schlichte Dezimalzahl ohne nachlaufende Nullen (`10` bleibt `10`, nicht `10.0`) — ein Integer-Leser desselben Keys parst ganze Werte weiter. Ein Typ außerhalb dieser Tabelle wird nicht gerendert und nicht gespeichert; `BundledSettingFormsTest` prüft das für alle mitgelieferten Forms. |
| `boolean` | `BOOLEAN` | |
| `multi_select`, `repeat` | nicht erlaubt für `bindsTo` | Nur in `settings:`-Section über Pebble (z.B. `{{ tags | join(",") }}`) |

**Nicht direct-mappable Felder müssen in `settings:`-Computed-Outputs verarbeitet werden** — `bindsTo` greift nur für skalare, deterministisch-typisierbare Werte. Die Validation beim Form-Load lehnt z.B. ein `multi_select`-Field mit `bindsTo` ab.

### Dynamische Choices: `choicesFrom`

Statt einer festen `choices`-Liste kann ein `select`-Feld seine Optionen **zur Laufzeit aus einem Inventar** beziehen — für Werte, deren Menge sich mit der Konfiguration ändert (Modelle, Such-Quellen):

```yaml
  - name: defaultWeb
    type: select
    required: false
    choicesFrom: research-sources
    bindsTo: { key: "research.default.web" }
```

| Source | Inhalt | Wert eines Choices |
|---|---|---|
| `ai-models` | alle `(provider, modelName)` des [llm-resource-management](llm-resource-management.md)-Catalogs, sichtbar für die aktuelle Ansicht | `"<provider>:<modelName>"` |
| `ai-image-models` | dasselbe, auf `kind: image` gefiltert (Fenchurch-Aliase) | `"<provider>:<modelName>"` |
| `ai-fim-models` | dasselbe, auf Modelle mit `fimTemplate` gefiltert (Follow-up-Completion) | `"<provider>:<modelName>"` |
| `research-sources` | die konfigurierten Search-Source-Instanzen (`_vance/config/research/`-Dokumente, siehe [zarniwoop-service §8](zarniwoop-service.md#8-quellen-verwalten)) | Instanz-ID (Datei-Stamm), genau der Wert von `research.default.<modality>` |

`choicesFrom` und `choices` schließen sich aus — beides zusammen ist ein Form-Load-Fehler. Der Loader validiert den Source-Namen gegen die obige Tabelle; eine Form mit unbekanntem Source erscheint nicht im Listing. Die Choices werden beim `GET` **und** beim `validate`/`apply` aufgelöst (nicht nur beim Rendern).

Stale-Werte blocken das Form nicht: ein ererbter oder gespeicherter Wert, der nicht mehr im Inventar steht, wird unverändert durchgereicht; erst eine echte Änderung wird gegen die Choices validiert (`invalid_choice` — außer auf Feldern mit `allowCustom: true`, wo die Änderung selbst durchläuft). Wer also eine Quelle löscht, auf die ein Routing noch zeigt, kann das Form weiterhin öffnen und den toten Eintrag löschen (= Cascade-Reset, §6.4).

Sichtbar ist der Stale-Wert trotzdem: `allowCustom`-Felder rendern als Combobox, die den aktuellen Wert auch dann anzeigt, wenn er nicht (mehr) in der Choice-Liste steht — mit Hinweis „eigener oder veralteter Wert“ statt einer leer wirkenden Auswahl. Die ausgelieferten `choicesFrom`-Felder (`llm-setup`, `research-routing`) tragen dafür `allowCustom: true`.

### Was v1 NICHT kann

Dieselben Limits wie Wizards §3: keine `date`/`file`/`hidden`-Types, keine Multi-Step-Wizards, kein `showIf`-equivalent zwischen Page-Wechseln. `showIf` als Pebble-Expression auf Field-Ebene ist hier in v1 dabei (anders als Wizards, wo es v2 ist) — siehe Spezial-Hinweis in §11.

---

## 4. Direct-Mapping mit `bindsTo`

Direct-Mapping ist der einfache, deklarative Fall: ein Form-Field korrespondiert 1:1 mit einem Setting-Key.

```yaml
fields:
  - name: defaultModel
    type: select
    label: { de: "Default-Modell", en: "Default model" }
    bindsTo:
      key: "ai.default.model"
      scope: "project"            # optional; sonst defaultScope
    choices:
      - { value: "claude-sonnet-4-6",  label: { de: "Sonnet 4.6", en: "Sonnet 4.6" } }
      - { value: "claude-opus-4-7",    label: { de: "Opus 4.7",   en: "Opus 4.7"   } }

  - name: anthropicKey
    type: password
    label: { de: "Anthropic API Key", en: "Anthropic API Key" }
    bindsTo: { key: "ai.providers.anthropic.api_key", scope: "project" }
```

### 4.1 Live-Source-Indikator

Direct-Mapped Fields zeigen im UI live ihren aktuellen Cascade-Source — der Renderer ruft beim Mount `GET /setting-forms/{name}` (siehe §8) und bekommt pro Field ein `currentValue` und `currentSource`:

```
Default-Modell:     [claude-sonnet-4-6 ▼]    (effektiv aus _tenant)
Anthropic API Key:  [••••••••••••]            (gesetzt in project)
```

Für `PASSWORD`-Felder ist `currentValue` immer `"***"` oder `"[set]"` (oder `null` wenn unset) — nie der Klartext. Siehe §11.

### 4.2 `bindsTo` ohne `scope`

Wenn `bindsTo.scope` fehlt, gilt `defaultScope` aus dem Top-Level. Wenn auch das fehlt: `project`. Damit decken einfache "Projekt-Settings"-Forms ohne Scope-Wiederholung 90% der Fälle ab:

```yaml
defaultScope: project
fields:
  - name: anthropicKey
    type: password
    bindsTo: { key: "ai.providers.anthropic.api_key" }   # → project-scope
  - name: openaiKey
    type: password
    bindsTo: { key: "ai.providers.openai.api_key" }      # → project-scope
```

### 4.3 Erlaubte Scope-Werte

| Scope | Resolved To | Auth-Anforderung |
|---|---|---|
| `project` | aktuelles Projekt aus Aufruf-Kontext; **ohne `projectId` im Request: `_tenant`** | User muss Schreibrechte im Projekt haben (bei `_tenant` also Tenant-Admin) |
| `user` | `_user_<currentUser>` | User darf nur eigenen Namespace beschreiben |
| `tenant` | `_tenant` | nur Tenant-Admin (siehe identity-credentials) |

**Fehlender `projectId` = Tenant-Kontext, kein Fehler.** Das gesamte Subsystem liest „kein Projekt im Request" als `_tenant`: der Loader überspringt den Projekt-Layer und filtert `availableIn` gegen `_tenant` (§2a), und die Live-Cascade-Werte kommen aus `_tenant`. Der Write-Pfad folgt derselben Regel — sonst würde ein `defaultScope: project`-Form, das bewusst auch im Tenant-Kontext angeboten wird (`llm-setup`, `vault`, `fenchurch-style`), seine Werte korrekt anzeigen und beim Speichern scheitern. Wer ein Form ausschließlich in fachlichen Projekten haben will, schließt den Tenant-Kontext über `availableIn: [ "!_*" ]` aus (siehe `integrations-jira`).

`think-process` ist als Scope **nicht erlaubt** — Setting Forms sind UI-Konstrukte für persistente Konfiguration, nicht für transiente Process-Overrides.

---

## 5. Pebble in Setting Forms

Setting Forms verwenden Pebble an **drei** klar abgegrenzten Stellen — nicht in einem freien `promptTemplate` wie Wizards. Das ist absichtlich: damit bleibt das Form deterministisch analysierbar (welche Keys werden potenziell geschrieben?) und der "wo kommt der aktuelle Wert her?"-Indikator funktioniert pro Field.

### 5.1 `showIf` und `writeIf` (Field-Ebene)

Beide sind **Pebble-Expressions**, kein vollständiges Template — sie geben `boolean` zurück:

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

`showIf=false` → Field wird im UI ausgeblendet, aber sein Default-Wert wird beim Rendern weiter mitgeführt (z.B. falls eine `settings:`-Section ihn liest).

`writeIf=false` → der Setting-Key wird beim Apply **gelöscht** (statt geschrieben). Das ist der Conditional-Reset-Pfad: Provider von Anthropic auf OpenAI wechseln räumt automatisch `ai.providers.anthropic.api_key` weg.

### 5.2 `settings:`-Section (Output-Ebene)

Hier sitzt die Pebble-Templating-Logik für **berechnete Settings**. Jeder Eintrag ist:

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `key` | `String` | ja | Setting-Key (Dot-Notation, siehe [settings-system §5](settings-system.md#5-namenskonventionen-keys)) |
| `scope` | `String` | nein | `project` / `user` / `tenant`. Default: `defaultScope` |
| `settingType` | `String` | nein | `STRING` (Default) / `INT` / `LONG` / `DOUBLE` / `BOOLEAN` / `PASSWORD`. Coercion siehe unten |
| `value` | `String` (Pebble-Template) | ja | Wird gerendert; Ergebnis wird je nach `settingType` geparst |
| `writeIf` | `String` (Pebble-Expression) | nein | Falsy → Key wird gelöscht statt geschrieben (gleiche Semantik wie auf Field-Ebene) |
| `description` | `LocalizableText` | nein | optional, landet als `description` am Setting-Document |

**Beispiel:**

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

### 5.3 Render-Kontext

Alle drei Pebble-Stellen sehen denselben Variablen-Satz:

| Variable | Quelle | Notes |
|---|---|---|
| `<feldname>` | aktuelle User-Eingabe pro Field | Auch für `showIf`/`writeIf` von Feldern, die selbst gerade geprüft werden |
| `lang` | Tenant-Default-Sprache | für mehrsprachige Texte in `description` |
| `user` | Username | für User-Scope-Forms |
| `project` | Projekt-Name | für project-scope-Forms |
| `current` | Map<String, ?>: aktuelle Setting-Werte aus der Cascade | Für `value`-Templates, die "alten Wert übernehmen wenn nichts geändert" brauchen: `{{ current['ai.default.model'] | default('claude-sonnet-4-6') }}` |

**Pebble-Subset:** wie bei [Recipes](recipes.md) und Wizards — `{{ var }}`, `{% if/elseif/else/endif %}`, `{% for x in xs %}`, `{% raw %}`. Keine Java-Reflection, kein `{% include %}`, keine externe Datei-Zugriffe. Compile-Validation beim Form-Load (fail-fast: ungültige Forms erscheinen nicht im Listing).

---

## 6. Apply, Validate, Reset

### 6.1 Apply (Submit)

`POST /setting-forms/{name}/apply` bekommt `{ values: Record<string, FormValue> }`. Pipeline:

1. **Form-Validation** (server-side, synchron): `required`-Checks, Bounds, Select-Whitelist — wie Wizards §6.
2. **`showIf` evaluieren** für jedes Field — Felder mit `showIf=false` werden für Schritt 3+4 wie "ausgeblendet" behandelt (ihre `bindsTo` greifen nicht direkt; ihr Wert ist aber in Pebble weiterhin lesbar).
3. **Plan bauen:** alle `bindsTo`-Mappings + alle `settings:`-Einträge in eine flache Liste von `{ key, scope, value | DELETE, settingType }` übersetzen. `writeIf=false` → `DELETE`. Leere Eingaben → siehe §6.4 (`DELETE` / `WRITE ""` / `SKIP`, je nach Cascade-Schicht des Live-Werts). Konflikte (zwei Einträge für denselben Key+Scope) sind ein Form-Definition-Fehler → HTTP 400.
4. **Auth-Check** pro Scope: User darf in dieses Scope schreiben (siehe §4.3).
5. **Atomar anwenden:** alle Writes/Deletes in einer einzigen `SettingService.applyBatch(...)`-Operation. Wenn ein einzelner Write fehlschlägt (z.B. Encryption-Fehler beim PASSWORD), wird der gesamte Batch zurückgerollt und HTTP 500 mit Detail-Liste zurückgegeben.
6. **Audit:** `SettingService` loggt jeden Write/Delete einzeln über den normalen Audit-Pfad. Setting Forms machen nichts Spezielles — sie sind nur ein Dispatcher.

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

### 6.2 Validate (Dry-Run, ohne Side-Effects)

`POST /setting-forms/{name}/validate` läuft die Pipeline bis Schritt 3 inklusive, ohne anzuwenden. Response: dieselbe `applied`-Liste als Plan, plus Form-Validation-Errors falls vorhanden. Damit kann das Frontend einen "Vorschau" zeigen, bevor der User auf "Speichern" klickt — besonders für Forms mit vielen Computed Settings nützlich.

### 6.3 Reset

`POST /setting-forms/{name}/reset` (nur wenn `clearable: true`) löscht **alle** Keys, die das Form potenziell schreibt — gesammelt aus `fields[].bindsTo.key` ∪ `settings[].key` —, jeweils auf dem zugehörigen Scope. **Nicht** auf der gesamten Cascade: nur die Schicht, in die das Form schreiben würde. So fallen die Werte sauber auf die nächst-äußere Cascade-Schicht zurück.

Reset benötigt dieselben Auth-Checks wie Apply (User muss in alle betroffenen Scopes schreiben dürfen).

### 6.4 Empty-Value-Semantik

Eine leere Eingabe ist für sich genommen **ambig**: "Feld nicht angefasst" und "hier soll nichts stehen" sehen auf der Wire identisch aus. Aufgelöst wird das nicht über eine zusätzliche UI-Frage, sondern über die **Cascade-Schicht, die den aktuellen Wert hält** (`FormFieldDto.currentSource`, §4.1 — dieselbe Information, die die UI als Live-Source-Indikator anzeigt):

| Live-Wert liegt … | Aktion | Bedeutung |
|---|---|---|
| im **editierten Scope selbst** | `DELETE` | "mein Override weg" — der Key verschwindet, die äußere Schicht wird wieder geerbt |
| in einer **äußeren Schicht** (geerbt) | `WRITE ""` | "hier kein Wert, trotz äußerer Schicht" — bricht die Cascade auf diesem Scope |
| **nirgends** | `SKIP` | es gibt weder Override zum Entfernen noch geerbten Wert zum Verdecken |

Der Mittelfall ist der Grund, warum das Formular überhaupt `""` schreiben können muss: `SettingService.getStringValueCascade` stoppt an jeder Schicht, die den Key **gesetzt** hat — nur ein `null`-Wert kaskadiert weiter (siehe [settings-system.md §Empty vs. Unset](settings-system.md)). Consumer lesen blank durchgängig als "nicht konfiguriert" und fallen auf ihren eigenen Default zurück. Ohne diese Regel würde das Leeren eines geerbten Feldes **stillschweigend nichts tun** — der äußere Wert bliebe einfach in Kraft.

Kanonisches Beispiel: Der Tenant leitet allen OpenAI-Verkehr über einen Firmen-Proxy (`ai.provider.openai.baseUrl = https://egress.acme.internal/openai/v1`), ein Projekt soll direkt raus. Feld im Projekt leeren → `WRITE ""` → Cascade stoppt im Projekt → `ChatBehaviorBuilder.resolveBaseUrl` liefert `null` → der Provider nimmt seinen Spring-Default (`api.openai.com`). Kein Duplizieren der Upstream-URL, kein Platzhalter-Sentinel.

Beachte, was das Beispiel **nicht** ist: ein Gateway wie Cortecs gehört nicht auf `ai.provider.openai.baseUrl`, sondern in eine eigene Provider-Instanz (`ai.provider.cortecs.*`, siehe [llm-resource-management](llm-resource-management.md) §3). Der Proxy hier bleibt derselbe Anbieter unter derselben Kennung — nur der Weg dorthin ist ein anderer. Genau das ist die Trennlinie: `baseUrl` verlegt den Weg zu einer Instanz, es macht keine zweite daraus.

**Drei bewusste Ausnahmen** bleiben bei `SKIP`:

- **Nicht submittierte Felder:** Ein Key, der im `values`-Objekt **fehlt** (oder als JSON-`null` drinsteht), gilt als "nicht angefasst", nicht als "geleert". Die Web-UI schickt zwar immer alle Felder mit (vorbelegt aus der Cascade), ein partieller Submit ist über die API aber legitim und darf nichts löschen oder leeren, was der Caller nie erwähnt hat. Explizit leer ist ausschließlich `"key": ""`.
- **`password`-Field-Type:** eine leere Eingabe bedeutet weiterhin "nicht ändern" — der existierende Setting-Eintrag bleibt unangetastet. Das ist nötig, weil die UI den Wert nicht im Klartext zurückbekommt und der User daher nicht "den alten Wert tippen" kann. Wer einen Password-Setting löschen will, nutzt den Reset-Button (§6.3) oder eine explizite Boolean-Checkbox "API-Key zurücksetzen" mit `writeIf: "!resetApiKey"`. Credentials werden nie durch eine leere Eingabe gecleart.
- **Nicht-`STRING`-Typen (`integer`, `boolean`, …) mit geerbtem Wert:** `""` ist kein parsebarer Wert dieser Typen. Die typisierten Getter behandeln blank als "nicht gesetzt", ein Consumer, der den Cascade-String direkt parst, würde aber fliegen. Der `DELETE`-Fall (eigenen Override entfernen) gilt für sie unverändert.

Der Unchanged-Check aus §6.1 greift **vorher**: ein Feld, dessen submittierter Wert dem effektiven Cascade-Wert entspricht, wird gar nicht erst geschrieben. Ein bereits explizit leeres Feld erneut leer abzuschicken ist damit ein `SKIP`, kein zweiter Write.

---

## 7. Cascade — wie ein Setting-Form-Name aufgelöst wird

Identisch zur Wizard-Cascade (Wizards §4):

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

Listing aggregiert alle vier Schichten und dedupliziert nach `name` (erste Schicht gewinnt).

---

## 8. API

### `GET /brain/{tenant}/setting-forms`

Listet aufgelöste Setting Forms für den aktuellen Kontext. Response wie bei Wizards — `name, title, description, icon, category, source` plus zusätzlich `clearable: boolean`. Keine Felder, keine `settings:`-Section, keine Werte.

### `GET /brain/{tenant}/setting-forms/{name}?project={projectId}`

Liefert die volle Form-Definition (Fields inkl. Field-Metadaten) **plus** pro direct-mapped Field die aktuellen Cascade-Werte für den angegebenen Projekt-Kontext:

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

Pebble-Templates (`value`, `showIf`, `writeIf`) werden **nicht** ausgeliefert — Backend-only.

### `POST /brain/{tenant}/setting-forms/{name}/apply?project={projectId}`

Body: `{ values: Record<string, FormValue> }`. Antwortet mit der `applied`-Liste — siehe §6.1.

### `POST /brain/{tenant}/setting-forms/{name}/validate?project={projectId}`

Wie `/apply`, aber Dry-Run. Siehe §6.2.

### `POST /brain/{tenant}/setting-forms/{name}/reset?project={projectId}`

Löscht alle vom Form referenzierten Keys auf den jeweiligen Scopes. Siehe §6.3.

---

## 9. UI-Integration (Web)

### Aufruf-Kontexte

Setting Forms erscheinen dort, wo der User Settings administriert:
- **Settings-Page** (`settings.html`) — die geführte Einstellungs-Fläche für alle Scopes
  (Nachfolger der Scopes-Page; das Forms-Listing läuft dort im Tab „Settings“)
  (Tenant, `_user_<login>`, Projekt): listet Forms und Settings-Doc-Kinds pro
  Kategorie-Gruppe, öffnet das Form inline über `SettingFormView.vue`. Der
  User-Scope wird als `_user_<login>`-`projectId` übergeben, sodass
  `availableIn: ["_user_*"]`-Forms dort erscheinen. Siehe
  [settings-panel.md](settings-panel.md).
- **Profile-Editor** (`profile.html`) — behält den Self-Service-Kern (Sprache,
  Timezone, Theme, Speech über den Allowlist-Pfad
  `PUT /brain/{tenant}/profile/settings/<key>`); User-Scope-Forms zeigen
  stattdessen in der Settings-Page, die Profile-Page verlinkt nicht mehr auf
  ein eigenes Forms-Listing.

Setting Forms erscheinen **nicht** im Chat-Editor (im Gegensatz zu Wizards) — sie sind Konfiguration, nicht Konversation. Wenn der User aus einem Chat heraus eine Setting-Änderung will, ist das ein normaler Workspace-Navigations-Schritt.

### Renderer

Die Vue-Komponente `FormFields.vue` aus dem Wizard-System wird **unverändert** wiederverwendet — sie kennt nur das `FormField`-Schema und gibt einen `Record<string, FormValue>` zurück. Die Setting-Form-spezifische Wrapper-Komponente `SettingFormView.vue`:

1. Lädt `GET /setting-forms/{name}` und befüllt die Initial-Values aus `currentValue` pro Field.
2. Rendert `FormFields.vue` mit dem Schema.
3. Zeigt pro direct-mapped Field unter dem Input einen kleinen Subtitle `effektiv aus <source>` (mit Icon).
4. Bietet drei Buttons: "Speichern" (→ `/apply`), "Vorschau" (→ `/validate`, zeigt Plan in Modal), "Zurücksetzen" (→ `/reset`, mit Bestätigung).
5. Nach erfolgreichem `/apply`: Form-State wird mit den neuen `currentValue`/`currentSource` aktualisiert (kein vollständiges Reload nötig).

### Style

Wie [web-ui §7](web-ui.md#7-ui-konsistenz): nur `VButton`, `VInput`, `VTextarea`, `VSelect`, `VCheckbox`, `VPassword`, `VAlert`, `VCard` aus der Komponentenbibliothek. Keine DaisyUI-Klassen außerhalb von `src/components/`.

---

## 10. CLI-Integration (Foot)

`vance settings-form list`
listet alle für die aktuelle Session verfügbaren Setting Forms.

`vance settings-form show <name>`
zeigt die Felder + aktuelle Werte (PASSWORD maskiert).

`vance settings-form apply <name>`
öffnet einen interaktiven Picocli-/JLine-Prompt, der die Felder sequenziell abfragt — gleiche Pattern wie Wizards (§9 in `wizards.md`). Submit ruft denselben `/apply`-Endpunkt.

`vance settings-form reset <name>`
ruft `/reset` mit Bestätigungs-Prompt.

CLI-Setting-Forms sind v1.x — nicht zwingend für v1, weil die Web-UI die primäre Bühne ist.

---

## 11. Sicherheit & Kontrakte

- **Pebble-Sandbox:** Wie bei Recipes und Wizards — nur das deklarative Syntax-Subset. Keine Reflection, kein `{% include %}`.
- **Cascade-Quellen:** `_user_<userId>`-Schicht ist nur für den jeweiligen User sichtbar. Project- und Tenant-Schicht laufen über die normalen Permission-Regeln.
- **PASSWORD-Werte:** Werden in `currentValue` ausschließlich als `"***"` (gesetzt) oder `null` (nicht gesetzt) zurückgegeben — niemals im Klartext, weder über `GET /{name}` noch über `/validate`. `/apply` schreibt sie verschlüsselt über `SettingService.setPassword(...)`.
- **Scope-Auth:** Pro Scope-Wert getrennt geprüft (siehe §4.3). Ein Form mit gemischten Scopes (z.B. `bindsTo.scope: project` und `settings[*].scope: tenant`) braucht **alle** entsprechenden Permissions — ein User ohne Tenant-Admin sieht das Form gar nicht erst im Listing.
- **Conflict-Detection:** Wenn zwei Einträge (Fields + Computed) denselben `(key, scope)`-Tupel referenzieren, lehnt der Form-Loader die Definition beim Boot ab (WARN-Log, fehlt im Listing). Damit gibt es kein "letzter Schreiber gewinnt"-Verhalten zur Laufzeit.
- **Fail-Fast beim Load:** Forms mit ungültigem YAML, fehlenden Pflichtfeldern, Pebble-Syntax-Fehlern in `value`/`showIf`/`writeIf`, oder unbekanntem `settingType` werden beim Boot/Refresh **nicht** ins Listing aufgenommen.
- **Audit-Trail:** Jeder Setting-Write durch ein Form geht über `SettingService` und landet im normalen Audit-Log mit `source: setting-form/<name>`. Damit ist später nachvollziehbar, *welches* Form einen Setting-Wert gesetzt hat.

---

## 12. Roadmap

| Phase | Inhalt |
|---|---|
| **v1** | Schema + Backend-Service + Cascade + `GET /setting-forms`, `GET /{name}`, `POST /apply`, `POST /validate`, `POST /reset` + `SettingFormView.vue` (auf Basis `FormFields.vue`) + Workspace-Editor-Tab + Profile-Editor-Tab + 3 Bundled-Forms (`llm-setup`, `quota-preset`, `integrations-jira`) — `quota-preset` am 2026-10-16 entfernt: es schrieb `quota.*_tokens`, das nie jemand durchgesetzt hat; das echte Budget ist `llm-budget` ([llm-resource-management](llm-resource-management.md) §5a) |
| **v1.x** | CLI-Integration (`vance settings-form ...`) + Tenant-Admin-Bereich + Mobile-Renderer (`vance-fingers`) |
| **v2** | Conditional Fields (`showIf`) hat dieselbe Pebble-Syntax wie hier, wird aber in Wizards von v2 nachgezogen — gemeinsame Renderer-Logik kommt aus diesem Modul. Multi-Step-Forms (Pages). Cross-Field-Validation (z.B. "min-Wert ≤ max-Wert"). |
| **v3** | User-Editor für eigene Setting Forms im Web-UI (Form-Definition als Form definieren — meta, analog Wizard-v3). |

---

## 13. Beispiel — Conditional-Reset (illustrativ, kein ausgeliefertes Form)

Das folgende Form gibt es **nicht** auf der Platte; es existiert hier, um vier Mechaniken in einem Stück zu zeigen. Die ausgelieferten Forms stehen unter `vance-brain/src/main/resources/vance-defaults/_vance/setting_forms/`.

**Und es zeigt zugleich, was so nicht gebaut wird.** Ein `bindsTo.key` ist ein fester String, ein Form kann also genau eine Instanz adressieren. Ein Form mit einem Key-Feld je Provider — wie hier — verträgt darum keinen zweiten Endpunkt desselben Protokolls: die reale `llm-setup.yaml` hatte genau diese Form, und ein Gateway neben OpenAI war über die Oberfläche schlicht nicht konfigurierbar. Provider-Credentials liegen deshalb heute in **einem Form je Provider-Instanz** (`llm-provider-<instanz>.yaml`, siehe [llm-resource-management](llm-resource-management.md) §3); `llm-setup.yaml` behält nur, was tatsächlich global ist. Wer ein Form für eine Familie gleichartiger Ziele entwirft, entwirft ein Form **pro Ziel**.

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

Das Form deckt vier Szenarien sauber ab:

- **Provider-Switch:** ändert `ai.default.provider`, blendet die anderen Key-Felder aus, und löscht via `writeIf` die alten Keys (Conditional-Reset).
- **Modell-Wahl:** unabhängig vom Provider, direct mapped.
- **Tracing-Toggle:** ein Boolean-Field steuert zwei Setting-Writes (`enabled` immer, `sample_rate` nur wenn aktiv).
- **Reset-Button:** löscht alle sechs Keys (`ai.default.provider`, `ai.default.model`, drei Provider-API-Keys, `tracing.llm.enabled`, `tracing.llm.sample_rate`) auf Projekt-Ebene — Cascade fällt sauber zurück auf `_tenant`.
