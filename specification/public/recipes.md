# Vancetope — Recipes

> Ein **Recipe** ist ein benannter, wiederverwendbarer Bauplan für einen Worker-Process: Engine + Default-Params + Prompt-Prefix + Tool-Anpassungen. Beim Spawn (z.B. durch Arthur via `process_spawn`) wird das Recipe in einen konkreten `ThinkProcessDocument` aufgelöst. Die Trennung Engine ↔ Recipe ist die saubere Zwei-Schichten-Architektur, mit der Vancetope ohne Engine-Wildwuchs skaliert.
>
> **Persistenz:** Recipes liegen als YAML-Dokumente unter `recipes/<name>.yaml` im Document-Layer. Der Cascade-Lookup `project → _tenant → classpath:vance-defaults/recipes/` läuft über `DocumentService.lookupCascade` — dieselbe Mechanik wie Documents/Prompts. Es gibt keine eigene Mongo-Collection für Recipes mehr.
>
> Siehe auch: [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [settings-system](settings-system.md) | [server-tools](server-tools.md) | [inline-and-embedded-content](inline-and-embedded-content.md) (Rich-Content-Output via `doc_link`-Tool + `vance:`-URIs, gehört per Default in jeden Engine-`promptPrefix`)

---

## 1. Begriffe und Abgrenzung

| Begriff | Was es ist | Cardinality | Ort |
|---|---|---|---|
| **Engine** | Algorithmus mit Lifecycle (start/resume/steer/stop), Tool-Loop, Streaming. Stateless in Bezug auf Instanzen. Java-Code. | wenige (3-5) | `vance-brain/.../<name>/` |
| **Recipe** | Rezept: welche Engine, welche Defaults, welcher Prompt-Prefix, welche Tools an/aus. Konfiguration. | viele (10-100) | YAML-Document unter `recipes/<name>.yaml` (Cascade) |
| **Process** | Laufende Instanz, geboren aus genau einem Recipe (oder ohne — direkter `engine`-Spawn ist weiter erlaubt). Persistiert als `ThinkProcessDocument`. | n pro Session | Mongo |

**Engines** sind selten und strukturell. Ein neuer Engine-Typ ist ein großes Feature: anderer Lifecycle (reactive vs. batch), andere Inbox-Verarbeitung, ggf. andere Persistenz. Wir haben heute `arthur` und `ford`; geplant ist `deep-think`.

**Recipes** sind viele und feature-getrieben. Ein neues Recipe ist eine Konfigurationsänderung: „spawn `analyze` mit ford, validation an, Sonnet-Modell, Prompt-Prefix für Analyse-Worker". Kein Code-Change.

---

## 2. Recipe-Schema (YAML)

Ein Recipe ist eine YAML-Datei mit folgenden Top-Level-Feldern. Der `name` kommt aus dem Dateinamen (`recipes/<name>.yaml`), nicht aus einem Feld:

| Feld | Typ | Pflicht | Bedeutung |
|---|---|---|---|
| `description` | `String` | ja | Eine Zeile, was das Recipe leistet — gerendert in `recipe_list` und im Arthur-Prompt |
| `engine` | `String` | ja | Engine-Name (`ford`, `arthur`, `marvin`, …) |
| `params` | `Map<String, Object>` | nein | Default-`engineParams`. Werden mit Aufrufer-Params gemerged (siehe §4). Verbreitete Keys: `model`, `validation`, `maxIterations`, `modelSize`, `rag.autoInject`, `rag.minScore`, `rag.topK` (siehe [rag.md §5](rag.md) — RAG-AutoInject ist heute in Arthur aktiv). LLM-Sampling-Knöpfe siehe §5c |
| `promptPrefix` | `String` (Pebble-Template) | nein | System-Prompt-Inhalt für die Engine — Single-Source-of-Truth für Engine-Persona. Wird **als Pebble-Template** durch den Renderer geschickt, mit Zugriff auf `tier`, `model`, `provider`, `mode`, `profile`, `recipe`, `engine`, `params` (siehe §5 für Render-Kontext und §5b für Syntax-Subset) |
| `promptMode` | `APPEND \| OVERWRITE` | default `APPEND` | Wie `promptPrefix` mit dem Engine-Default-Fallback kombiniert wird (siehe §5) |
| `dataRelayCorrection` | `String` | nein | Override für die "data-relay-gap" Validator-Korrektur (siehe §5a) |
| `allowedToolsAdd` | `List<String>` | nein | Tools, die dem Engine-Default hinzugefügt werden. Einträge mit `@`-Prefix werden als Label-Selektoren aufgelöst — über [server-tools](server-tools.md) **und** über die Client-Tool-Registrierung der Session (siehe §6.2) |
| `allowedToolsRemove` | `List<String>` | nein | Tools, die aus dem Engine-Default entfernt werden (gleiche `@`-Selektor-Syntax) |
| `allowedToolsKeep` | `List<String>` | nein | **Reine Rangordnung, keine Sichtbarkeit.** Diese Tools bleiben im Manifest, wenn das Tool-Surface-Budget schneiden muss ("wichtig"). Einträge dürfen Namen, `@`-Label-Selektoren oder Prefix-Muster (`doc_*`) sein. Ohne `maxTools` am Endpoint wirkungslos — siehe [server-tools §14](server-tools.md) |
| `allowedToolsDropFirst` | `List<String>` | nein | Gegenstück: diese Tools werden als erste nach deferred verschoben ("weniger wichtig"). Gleiche Eintrags-Syntax; `allowedToolsKeep` gewinnt bei Überschneidung |
| `defaultActiveSkills` | `List<String>` | nein | Skills, die ab Spawn sticky-aktiv sind (`fromRecipe=true`). Siehe §6c |
| `allowedSkills` | `List<String>` | nein | Whitelist: nur diese Skills dürfen je aktiv werden (Trigger / Default / `/skill`). Fehlend ⇒ keine Beschränkung. Leere Liste ⇒ Lockdown. Siehe §6c |
| `relevantSkills` | `List<String>` | nein | Welche Skills für das Recipe Sinn ergeben: Namen, `@label`, `!`-Ausschlüsse. Nicht ausgewählte sind `hidden` (ausgeblendet, kein Trigger, nicht in „Available skills“), aber bewusst aktivierbar. Fehlend ⇒ alles relevant. Siehe §6c |
| `locked` | `boolean` | default `false` | Bei `true`: Aufrufer-Overrides werden ignoriert (Recipe ist verbindlich) |
| `listed` | `boolean` | default `false` | Opt-in für den User-Facing Recipe-Picker (Web-UI Session-Start-Modal). Server filtert `internal: true` zusätzlich hart raus. Foot listet weiterhin alle Recipes — das Flag betrifft nur Discovery-Clients (siehe §6e) |
| `projectKind` | `String` | default `normal` | Picker-Filter nach Projektart: `normal` (Default) ⇒ nur in regulären Projekten wählbar, `system` ⇒ nur in SYSTEM-Hub-Projekten (`_user_*`, `_tenant`), `any` ⇒ überall. Grund: der Hub-Chat ist immer Eddie (`SessionChatBootstrapper` ignoriert dort Recipe-Overrides), reguläre Projekte laufen auf Arthur/Worker — ein Recipe im falschen Picker ist eine anklickbare Lüge. Unbekannte Werte scheitern den Recipe-Load (kein stilles Fallback). Nur ein Anzeige-Filter: explizite Namen über `--recipe`/`session-bootstrap`/Spawn-Tools bleiben frei (siehe §6e) |
| `web` | `boolean` | default `false` | Freigabe für **Web-Aufrufer**: nur mit `web: true` darf die generische Light-LLM-Route `POST /brain/{tenant}/light-llm/{project}` dieses Recipe ausführen. Zweites Gate **über** `internal` (das der `LightLlmService` ohnehin fordert), nicht dessen Alternative. Bewusst am Recipe und nicht am Aufrufer: eine Custom-App **ist** ein Web-Client, jeder Web-Client erreicht dieselbe Route mit derselben Session — eine per-App-Erlaubnis wäre eine Fiktion, die wie eine Grenze aussieht. Zweckgebundene Routen (`/follow-up`) behalten ihren eigenen Kontrakt und brauchen das Flag nicht. Siehe [light-llm-service.md](light-llm-service.md) |
| `tenants` | `List<String>` | nein | Für welche Mandanten dieses Recipe gilt. Fehlend oder leer ⇒ **alle** — jedes Recipe, das ohne dieses Feld geschrieben wurde, bleibt damit gültig. Nötig, weil ein gebündeltes Recipe im Classpath liegt und die Classpath-Schicht der Lookup-Cascade mandanten-agnostisch ist: was ein Addon mitliefert, findet **jeder** Mandant — für ein Recipe, das einen Agenten mit eigenen Credentials startet, die falsche Reichweite. **Durchgesetzt in `RecipeLoader.load`, nicht an einer Anzeigestelle** (siehe §2a) |
| `title` | `String` | nein | Anzeigename für Recipe-Picker-UIs. Fällt auf den Recipe-`name` zurück, wenn nicht gesetzt |
| `category` | `String` | nein | Picker-Gruppierungsschlüssel (kebab-case, beim Parse normalisiert auf trim + lowercase). Reine Anzeige-Metadaten für den User-Facing Recipe-Picker — Spawn-, Engine- und Tool-Logik lesen das Feld nie. Die Gruppenreihenfolge und lokalisierte Labels kommen aus [`_vance/config/recipe_categories.yaml`](#6e-user-facing-recipe-picker) (§6e). Fehlt das Feld, landet das Recipe in der letzten „Weitere"-Gruppe des Pickers |
| `surface` | `String` | default `standard` | Picker-Filter nach Oberflächen-Stufe: `standard` (Default) ⇒ für alle sichtbar, `expert` ⇒ im Recipe-Picker (neuer Chat) nur für Leser, die in ihrem Profil die Oberfläche `expert` gewählt haben (`webui.uiLevel`). Der Server listet beide mit dem Feld `surface`, der Client filtert (`visibleForLevel`). Unbekannte Werte scheitern den Recipe-Load. Nur ein Anzeige-Filter wie `projectKind`: explizite Namen (`--recipe`, `chatRecipe`, Spawn-Tools) bleiben frei |
| `webTheme` | `String` | nein | Chat-Theme-Name (`[a-z0-9-]+`, beim Load validiert) — das CSS, das die Web-UI über das Chat-Transcript der Session legt. Reine UI-Metadaten wie `title`/`category`: Spawn-, Engine- und Tool-Logik lesen das Feld nie; ein invalider Name **scheitert den Recipe-Load** (der Wert wird ein Pfad-Segment des Theme-Endpunkts), ein nicht auflösbarer Name degradiert beim Serve auf das regelfreie `default`-Theme. Siehe chat-themes |
| `tags` | `List<String>` | nein | Frei für Discovery (z.B. `[research, code, web]`) |
| `guard` | `List<Map>` | nein | **Engine-übergreifend** (Frankie, Arthur, Eddie). Liste von [Shooty-Guards](shooty.md): ein JS-Guard-Skript an einem **Point** — Yield-Punkt (`continueWith` injiziert einen Follow-up in die eigene Queue, sodass die Engine weiterarbeitet), Turn-Start (`activateSkill`) oder Command-Dispatch (`deny`, fail-closed). Pro Eintrag: `script` **oder** `scriptBody` (Pflicht, genau eines), `params` (optional, → `vance.params.*`), `trigger` (`start`\|`command`\|`stop`\|`terminate`\|`both`, default `stop`), `maxRounds` (nur stop/terminate), `allowTools`. Ohne Block = No-op. Vollständige Semantik in [shooty.md](shooty.md) |

> **Falle: `params` verschluckt verrutschte Top-Level-Felder.** `params`
> ist eine offene Map — unbekannte Keys landen als `engineParams` am
> Process. Ein Feld, das eine Ebene zu tief eingerückt ist, wird also
> anstandslos akzeptiert und wirkt nie. Das ist real passiert:
> `coding.yaml` und `trillian-worker-void.yaml` trugen ihren kompletten
> `promptPrefix` unter `params` und liefen ohne eine Zeile davon — das
> Symptom sah aus wie ein Modell, das Anweisungen ignoriert, statt wie
> Anweisungen, die nie ankamen. `RecipeLoader` warnt seitdem beim Laden,
> und `BundledRecipeStructureTest` prüft alle gebundelten Recipes auf
> diese Form.

Es gibt **keine Mongo-Collection** für Recipes. Persistenz, Versionierung, Audit kommen vom Document-Layer (Soft-Delete, `createdBy`, Storage-Backend für inline-vs-blob, etc.).

---

## 2a. `tenants:` — eine Ladeschranke, kein Anzeigefilter

Das Feld beantwortet eine Frage, die vorher nicht gestellt werden konnte: **wem gehört ein mitgeliefertes Recipe?** Ein Addon, das ein Recipe bündelt, legt es in den Classpath — und die Classpath-Schicht der Cascade (§3) ist mandanten-agnostisch. Damit findet es jeder Mandant. Für die meisten Recipes ist das richtig; für eines, das einen Agenten mit eigenen Zugangsdaten startet, ist es die falsche Reichweite.

**Geprüft wird in `RecipeLoader.load`.** Das ist die eine Stelle, durch die jede Nutzung geht — `RecipeResolver`, alle vier Spawn-Pfade, der `LightLlmService`. Ein dort abgelehntes Recipe ist damit **nicht erreichbar**, nicht bloß unsichtbar.

Die Unterscheidung ist der ganze Zweck: läge die Prüfung an einer Listen-Route, hieße „wird nicht angezeigt" etwas anderes als „kann nicht benutzt werden", und ein `process_create(recipe: "…")` aus einem fremden Mandanten liefe daran vorbei. `listAll` filtert mit — ein gelisteter Name, der beim Laden „gibt es nicht" antwortet, wäre eine Falle.

Drei Festlegungen, die dazugehören:

- **Fehlend oder leer heißt „alle".** Jede andere Wahl hätte jedes bestehende Recipe stillgelegt.
- **Abgelehnt wird als „nicht gefunden"**, nicht als eigener Fehler. Ein „existiert, aber nicht für dich" wäre ein Orakel über die Recipes fremder Mandanten.
- **Die Cascade sucht nicht weiter.** Trifft sie ein Recipe, das hier nicht gilt, ist das Ergebnis leer — der Selektor sagt „das gilt hier nicht", nicht „nimm ein anderes". Ein Mandant mit einem eigenen Recipe gleichen Namens bekommt seines ohnehin zuerst, weil die Cascade bei ihm beginnt.

**Was das Feld nicht leistet.** Es begrenzt die Reichweite, nicht die Wirkung. Das Recipe-Dokument liegt im Classpath des Brains; wer dort hinsieht, sieht es. Und was ein damit gestarteter Agent *tun* kann, hängt an seinen Settings und den Permissions seines Accounts — nicht am Recipe-Namen.

---

## 3. Cascade — wie ein Recipe-Name aufgelöst wird

Bei `process_spawn(recipe="analyze")` läuft der Resolver über `RecipeLoader`, der wiederum `DocumentService.lookupCascade` nutzt:

```
load(tenantId, projectId, name) → Optional<ResolvedRecipe> :=
  documentService.lookupCascade(tenantId, projectId,
                                "recipes/" + name + ".yaml")
    1. Project:  <project>/recipes/<name>.yaml         → source = PROJECT
    2. _tenant:   _vance/recipes/<name>.yaml            → source = VANCE
    3. Resource: classpath:vance-defaults/recipes/<name>.yaml → source = RESOURCE
    4. → empty
```

**Erstes-Treffer-gewinnt** — innermost wins. Project-Override schlägt `_tenant`-Override schlägt Resource-Default. Kein Field-Merge zwischen Stufen: wer überschreibt, schreibt alle Felder neu, sonst wird unübersichtlich, welche Werte gerade aktiv sind.

**Resource-Recipes sind die Quelle der Wahrheit für Standard-Funktionalität.** Sie liegen unter `vance-brain/src/main/resources/vance-defaults/recipes/<name>.yaml` und überleben Mongo-Datenverluste. `_tenant`- und Project-Recipes existieren nur, wenn sie aktiv konfiguriert wurden.

**Hot-Reload:**
- Resource-Recipes brauchen einen Brain-Restart (klassischer Classpath-Read).
- `_tenant`- und Project-Recipes werden bei jedem Lookup frisch gelesen — das ist die identische Cascade-Mechanik wie für Documents.

**Listing** (`recipe_list` und der eingebettete Catalog im Arthur/Marvin-Prompt) läuft über `DocumentService.listByPrefixCascade(tenantId, projectId, "recipes/")` und merged inner über outer per Pfad.

---

**Kind und Verwaltung.** Recipe-Dokumente tragen das Kind `vance-recipe` — der Ordner ist der Marker
(serverseitiger `RecipeDocKindHandler`, `detectsPath` auf `_vance/recipes/`, Slarts Arbeitsbäume
`_user/`/`_slart/` eingeschlossen). Die Validierung meldet genau das, was ein Recipe **still
unbrauchbar** macht — der Loader loggt WARN und tut dann so, als gäbe es das Recipe nicht: fehlende
`description`/`engine`, unbekannte Engine, `params` ohne Map-Form, ein `promptPrefix`, der Pebble
nicht kompiliert. Die Tiefen-Validierung (Profiles, Modes, Guards) bleibt beim Loader, dem einen
Ort, der Recipes für alle Aufrufer parst. Verwaltet wird der Ordner als **Bereich „Recipes“** auf
der Settings-Page ([settings-panel.md](settings-panel.md) §3): flaches, pfad-basiertes Inventar
(was der Loader namentlich auflöst — ohne die Slart-Unterordner), Anlegen mit Minimal-Body
(`description` + `engine` sind Pflicht), Bearbeiten im Rohtext-Editor **inline** (bewusst ohne
Form-View: Recipe-YAMLs sind die komplexesten Konfigurations-Dokumente des Systems; eine Form
würde entweder einen Bruchteil rendern oder den Loader-Parser duplizieren).

## 4. Aufrufer-Params und Override-Semantik

Beim Spawn kann der Aufrufer (Arthur via Tool, Foot via Bootstrap, REST-Client) zusätzlich zu `recipe` auch `params` mitgeben:

```
process_spawn(
    recipe = "analyze",
    name   = "pom-analyzer",
    goal   = "Analyze pom.xml structure",
    params = { "model": "claude-haiku-4-5" }    // override
)
```

**Merge-Regeln** (Recipe ungelockt, default):

```
effectiveParams = recipe.params ⊕ caller.params
                  // caller wins per key
```

Wenn `recipe.locked == true`: `caller.params` wird ignoriert und der Override mit einer Warnung im Log notiert. Das ist die „verbindliche Recipe"-Variante für Tenant-Compliance-Cases.

**Audit-Logging**: jeder Override wird auf INFO-Level geloggt:

```
INFO RecipeResolver: recipe='analyze' override applied
     overridden_keys=[model]
     caller=process:69e8c8d... tenant=acme
```

So lässt sich später nachvollziehen, welche Workers mit Recipe-Defaults und welche mit Overrides liefen.

---

## 5. Prompt-Komposition

**Recipes sind die Single Source of Truth für Engine-Prompts.** In Source-Code halten Engines nur noch einen einzeiligen Fallback-Prompt für den Edge-Case, dass kein Recipe-Override anliegt (passiert in der Praxis nicht, da `default`/`arthur`/`ford`-Recipes verpflichtend in `vance-defaults/recipes/` stehen).

### 5.1 Render-Kontext

`promptPrefix` ist ein **Pebble-Template**. Tier/Modell/Mode/Profile-Varianten leben **innerhalb** des Template-Bodys, nicht in separaten Feldern. Der Renderer (`PromptTemplateRenderer`) wird beim Turn-Start aufgerufen und befüllt folgenden Variablen-Kontext:

| Variable | Typ | Wert |
|---|---|---|
| `tier` | `String` | `"small"` / `"large"` — aus `ModelInfo.size` (lowercase) |
| `model` | `String` | Resolved-Modellname, z.B. `"claude-sonnet-4-6"`, `"gemini-2.5-flash"` |
| `provider` | `String` | `"anthropic"`, `"google"`, `"openai"`, … (lowercase) |
| `mode` | `String` | `"NORMAL"`, `"EXPLORING"`, `"PLANNING"`, `"EXECUTING"` (Plan-Mode) |
| `profile` | `String` | `"foot"`, `"web"`, `"default"` |
| `recipe` | `String` | Recipe-Name |
| `engine` | `String` | Engine-Name |
| `lang` | `String` | Chat-Sprache aus Memory-Cascade (leer bis Sprach-Settings landen) |
| `params` | `Map<String, Object>` | Gemergte Recipe-Params, lese-Zugriff via `{{ params.maxIterations }}` |
| `profileAppend` | `String` | Pre-rendered Inhalt des aktiven `profileBlock.promptPrefixAppend`. Recipe-Template kann `{{ profileAppend }}` an beliebiger Stelle einsetzen — z.B. **vor** den Hard-Rules statt am Ende. Wenn die Variable **nicht** referenziert wird UND der Append non-blank ist, klebt der Renderer ihn als Fallback ans Ende (Backwards-Compat). Siehe `planning/archive/prompt-inlining.md` §3 |

Effektiver Tier-Wert lässt sich pro Recipe-Aufruf via `params.modelSize` (`SMALL` / `LARGE` / `AUTO`, Default `AUTO`) erzwingen — z.B. um auf einem Large-Modell bewusst die Small-Variante zu fahren oder noch unklassifizierte Modelle zu testen. `AUTO` ⇒ Catalog gewinnt.

### 5.2 Pebble-Syntax & Sicherheitsgrenze

Es steht die **volle Pebble-Grammatik** zur Verfügung — `{{ var }}`, `{% if/elseif/else/endif %}` (beachte: `elseif`, **nicht** `elif`), `{% for %}`, `{% raw %}…{% endraw %}`, Boolean-Operatoren (`and`/`or`/`not`), Builtin- und die registrierten Custom-Filters (`slug`, `yamlIndent`) sowie der Jinja2-Kompat-Test `{% if model is matching("regex") %}`.

**Die Sicherheitsgrenze ist nicht ein Syntax-Subset, sondern die Deaktivierung von Method-/Reflection-Zugriff.** Prompt-/Recipe-/Setting-Form-/Wizard-/Template-Bodies stammen effektiv aus DB-Dokumenten, die jeder mit Doc-Write anlegen kann — sie sind also untrusted. Der Renderer pinnt deshalb einen **deny-all `MethodAccessValidator`** (`DenyMethodAccessValidator`): aus einem Template lässt sich **keine** Methode und **kein** Getter aufrufen. Damit ist die klassische SSTI→RCE-Kette (`{{ x.getClass().forName(…) }}`) zu und der Kontext-Inhalt für die Sicherheit irrelevant — ein Render, der eine Methode zu rufen versucht, scheitert fail-closed. Map-/Listen-/Array-Zugriff (`{{ m.key }}`, `{{ xs[0] }}`) und Filter laufen an dieser Prüfung vorbei und funktionieren normal.

Kontrollstrukturen (`for`/`if`/`include`) sind für einen untrusted Autor **keine** Rechte-Eskalation über `{{ }}` hinaus (gleiche Engine, gleicher gesperrter Validator) — sie bleiben daher erlaubt. Zwei bewusste **Stil**-Empfehlungen (keine harte Grenze): hand-geschriebene Recipe-Prompts sollten nicht iterativ sein (`{% for %}` bläht den Prompt), und `{% include %}` re-rendert einen Variablenwert als Template (Footgun bei indirekt-injizierten Daten) — vermeiden, wo nicht nötig. Interne Recipes (z.B. `zarniwoop-*`, `zaphod-*`, `fook`) nutzen `{% for %}` legitim zum Rendern von Kandidatenlisten.

> **DoS-Restrisiko (bewusst offen):** `{% for i in range(0, 10000000) %}` bleibt möglich (CPU/Heap). Method-Access ist zu, RCE damit nicht; ein Render-Timeout/Output-Cap ist ein separater, noch offener Härtungspunkt.

### 5.3 Komposition

Bei Turn-Start läuft `SystemPrompts.compose(process, engineDefault, renderer, ctx)`:

```
renderedDefault   = renderer.render(engineDefault, ctx)
renderedOverride  = renderer.render(process.promptOverride, ctx)

if renderedOverride is empty:
    finalSystemPrompt = renderedDefault                       // kein Recipe-Override
elif promptMode == APPEND:
    finalSystemPrompt = renderedDefault
                      + "\n\n--- recipe extension ---\n\n"
                      + renderedOverride
elif promptMode == OVERWRITE:
    finalSystemPrompt = renderedOverride
```

Profile-`promptPrefixAppend` (Pebble-Template) wird in `RecipeResolver.apply` schon vor der Render-Stufe an `recipe.promptPrefix` mit `\n\n`-Separator angeklebt — d.h. die Profile-Append nimmt am gleichen Render-Lauf teil. Profile-Append ist immer additiv, auch im OVERWRITE-Mode.

**Arthur-Spezialfall**: Arthur hängt nach dem Compose-Schritt zusätzlich den Recipe-Catalog an, sodass der LLM die Worker-Rezepte zur Wahl sieht. Marvin macht das ähnlich für seinen Planner.

### 5.4 Compile-Validation

`RecipeLoader` ruft `PromptTemplateRenderer.compile(promptPrefix)` und `compile(profileBlock.promptPrefixAppend)` beim Laden auf. Syntax-Fehler scheitern als `RecipeParseException` mit klarer Diagnose (Pebble-Linenummer, Token). `ValidatingPhase` (Slartibartfast) macht denselben Compile-Check für vom LLM erzeugte Drafts unter `RULE_PROMPT_PREFIX_TEMPLATE_VALID`.

Compile-Validation ist **Syntax-only** (Parse-Fehler früh abfangen). Die Sicherheitsgrenze (§5.2) ist der deny-all `MethodAccessValidator` und greift zur **Render-Zeit** — ein Template, das Method-/Reflection-Zugriff versucht, kompiliert, scheitert aber beim Render fail-closed.

### 5.5 Speicherung am Process

Beim Spawn werden auf den Process geschrieben: `recipeName`, `promptOverride` (unrendered Pebble-String), `promptMode`, `dataRelayCorrectionOverride`, `allowedToolsOverride`, `engineParams`. Render passiert pro Turn — Tier/Mode/Modell können sich zwischen Turns ändern (Modell-Switch, Plan-Mode-Übergang). Recipe-Edits beeinflussen laufende Processes nicht (Snapshot-Semantik).

### 5.6 Stance / Proaktivität

**Engine-Base** (`prompts/<engine>-prompt.md`) liefert den Default-Stance — wie das Modell auf Anfragen mit fehlender Detail-Information reagiert. Aktuell gilt:

- **Arthur**: balanced. Pflicht-Info (was, woran) → ASK_USER. Optionale Details (Pfad, Titel, Format) → sinnvoll wählen, direkt ausführen, gewählte Defaults in der ANSWER nennen.
- Andere Engines (Eddie, Ford, Marvin, …): Engine-Base gibt einen sinnvollen Default für die Engine-Rolle; Recipes overriden bei Bedarf.

**Recipe-Override per `promptPrefixAppend`**. Jedes Recipe (Profile-Block) kann den Default kippen, indem es eine eigene Stance-Sektion anhängt. Konvention:

- Eine Markdown-Subsektion (`## Stil — …`), die unmissverständlich beschreibt, wie das Modell mit Vagheit umgeht: aggressiver Defaults wählen, restriktiver ASK_USER, oder mit spezifischen Domain-Regeln (Zitierpflicht, Source-Validation, …).
- Klartext, keine Schema-Variable. Drift-Toleranz ist akzeptabel — jede Persönlichkeit darf eigene Nuancen haben.

**Beispiele in den bundled Recipes:**

- **eddie.yaml** — Frontman-Stance: bei kreativ-offenen Anfragen ("schreib ein Gedicht") autonom defaulten, Thema/Titel/Pfad selbst wählen, im ANSWER nennen. Frag nur nach, wenn die Antwort von User-Wissen abhängt. Der Block ist pro Profile (eddie, foot, web, default) wiederholt, weil `promptPrefixAppend` per-Profile lebt und einige Profile zusätzlich Client-Context-Sektionen haben — ein YAML-Anchor (`*frontman_stance`) deduplilziert wo möglich.
- **arthur.yaml** — kein Override, Engine-Default (balanced) reicht für den Orchestrator-Use-Case.
- **(zukünftig)** `analyze`, `web-research` — strict-Stance: Zitierpflicht, keine Annahmen, ASK_USER bei Lücken; Recipe-Author entscheidet pro Use-Case.

**Warum free-form statt Schema-Variable.** Ein Schema-Enum (`proactiveness: strict|balanced|creative`) wäre konsistenter, koppelt aber das Persönlichkeits-Vokabular an einen Engine-Edit, sobald eine neue Nuance gewünscht ist. Free-form `promptPrefixAppend` nutzt einen bestehenden Mechanismus, sieht im Recipe direkt was passiert, und lässt unterschiedliche Recipes unterschiedliche Persönlichkeiten ausdrücken. Drift-Risiko ist niedrig — Recipes sind selten und werden gemeinsam reviewed.

**Wann hochrücken auf einen Schema-Mechanismus.** Wenn 10+ Recipes ähnliche Stance-Texte wiederholen, oder Tenant/UI Auswahl zwischen Stances exposen will, lohnt sich ein Recipe-Top-Level-Append-Slot + benannte Stance-Konstanten. Bis dahin: free-form pro Recipe, YAML-Anchor für DRY.

---

## 5a. Validator-Korrekturen

Engines mit aktivierter Validation (`params.validation: true`) injizieren bei erkanntem Failure-Pattern einen korrektiven `SystemMessage`. Beide Trigger sind sprach-agnostisch (strukturell, nicht regex-basiert) — siehe [structured-engine-output](structured-engine-output.md):

- **No-Tool-Call** — der LLM-Reply enthält keinerlei Tool-Call (weder Work-Tool noch `respond`). Engine-default-Wortlaut, kein Recipe-Override (der Korrektur-Text ist eng an das `respond`-Tool gekoppelt).
- **Data-Relay-Gap** — Tool-Result groß (≥ 500 Zeichen), Reply kurz (≤ 200 Zeichen). Indiziert, dass der LLM die Tool-Daten nicht weitergegeben hat. Override via `dataRelayCorrection` (Format-String mit zwei `%d`-Placeholdern: `toolDataChars`, `replyLen`).

`null`/leer → Engine-Default (einzeiliger Fallback) wird verwendet. Die Bundled-Recipes `default`, `arthur`, `ford` carryieren ausführlichere, auf den Engine-Kontext zugeschnittene Wortlaute für die data-relay-Variante.

`formatSafe(...)` schützt vor falsch formatierten Templates: bei einer Format-Exception wird der Template-String wörtlich genommen statt den Turn zu crashen.

Die alte regex-basierte "intent-without-action"-Heuristik (`INTENT_PATTERNS`) ist abgelöst worden durch die strukturierte `respond`-Tool-Konvention plus den No-Tool-Call-Validator.

---

## 5c. LLM-Sampling-Params

Die folgenden `params`-Keys steuern die LLM-Wire-Parameter pro Call. Sie werden vom `EngineChatFactory` aus `EngineChatFactory.effectiveParams(process)` gelesen — dem Recipe-`engineParams` mit dem Runtime-Overlay `engineParamOverrides` davor gemergt (siehe Override-Semantik unten) — und auf `AiChatOptions` gelegt; die jeweiligen `AiModelProvider` mappen auf das Wire-Feld des Backends. Provider, die ein Feld nicht kennen, ignorieren es still — Recipes laufen also portable über Provider hinweg, ohne dass jede Mapping-Lücke einen Spawn bricht.

| Key | Typ | Default | Wirkung |
|---|---|---|---|
| `temperature` | `Double` (0..2) | `0.7` | Sampling-Temperatur. Recipe gewinnt über den Caller-Default (`temperature` hat keinen `null`-Default — daher keine Caller-Detection möglich). |
| `maxTokens` | `Integer` | `null` (Provider-Default) | Harter Cap auf generierte Tokens. Caller-explizite Werte gewinnen. |
| `topP` | `Double` (0..1) | `null` | Nucleus-Sampling. |
| `topK` | `Integer` | `null` | Top-K-Cutoff. |
| `stopSequences` | `List<String>` | `null` | Hard-Stop-Strings. YAML-Single-Strings werden zu einer Ein-Element-Liste gewrappt. Leere Einträge werden gefiltert. |
| `seed` | `Long` | `null` | Determinismus-Seed für Replay/QA. |
| `frequencyPenalty` | `Double` | `null` | Penalty proportional zur Häufigkeit. |
| `presencePenalty` | `Double` | `null` | Penalty für jedes bereits gesehene Token. |

### Override-Semantik

- **Nullable-Felder** (alle außer `temperature`): Recipe-Param wird nur geschrieben, wenn der Caller das Feld nicht bereits gesetzt hat. Aufruf-Code, der `AiChatOptions.builder().topP(0.1)…` baut, gewinnt.
- **`temperature`**: hat einen Non-Null-Default (`0.7`), Caller-explizit und Default sind nicht unterscheidbar. Hier gewinnt das Recipe immer, wenn `params.temperature` gesetzt ist. Das passt zur Single-Source-of-Truth-Regel für Recipes; Caller, die einen festen Wert erzwingen müssen, setzen ihn auf der Options-Instanz nach dem `EngineChatFactory.forProcess(...)`-Call.
- **Runtime-Overlay** (`engineParamOverrides`): live über das `//llm`-Engine-Command gesetzt (Reasoning zusätzlich via `//thinking`), gewinnt über den Recipe-Default — Precedence **Override > Recipe > Option-Default**. Pro Turn frisch gemergt, kein Respawn. Sub-Caller mit `lockSampling` (Judges/Validatoren) überspringen `applySamplingParams` und sind unberührt. Details: [engine-commands.md §9](engine-commands.md).

### Type-Tolerance

YAML-Parser liefern Zahlen je nach Pfad als `Integer`, `Long` oder `Double`. Der Reader akzeptiert jeden `Number`-Subtyp und parsed außerdem Strings (`"0.4"` → `0.4`). Ungültige Werte werden mit einer WARN-Logzeile fallengelassen, statt den Spawn zu crashen.

### Provider-Coverage

| Param | OpenAI | LM Studio | Anthropic | Gemini | Ollama / Ollama Cloud |
|---|---|---|---|---|---|
| `temperature` | ✓ | ✓ | ✓ | ✓ | ✓ |
| `maxTokens` | ✓ | ✓ | ✓ (Pflicht, Default 4096) | ✓ (als `maxOutputTokens`) | ✓ (als `numPredict`) |
| `topP` | ✓ | ✓ | ✓ | ✓ | ✓ |
| `topK` | ignoriert | ignoriert | ✓ | ✓ | ✓ |
| `stopSequences` | ✓ (`stop`) | ✓ (`stop`) | ✓ (`stop_sequences`) | ✓ | ✓ (`stop`) |
| `seed` | ✓ (Integer-Cast) | ✓ (Integer-Cast) | ignoriert | ✓ (Integer-Cast) | ✓ (Integer-Cast) |
| `frequencyPenalty` | ✓ | ✓ | ignoriert | ✓ | ignoriert |
| `presencePenalty` | ✓ | ✓ | ignoriert | ✓ | ignoriert |

**„Ignoriert"** heißt: der Wert wird auf der Java-Seite still verworfen, kein API-Call und kein Fehler. Recipe-Authoren können denselben YAML-Block über alle Provider deployen.

`seed` ist überall `Long` im Recipe, wird aber bei OpenAI/Gemini/Ollama auf `Integer` gecastet (die nativen SDKs erwarten `int`-Range). Werte > 2^31 verlieren stillschweigend ihre oberen Bits — das ist hinnehmbar, weil Seeds Werte zur Reproduktion sind, nicht semantische Zahlen.

### Beispiel — deterministischer Worker

```yaml
engine: ford
params:
  model: default:fast
  temperature: 0.0
  topP: 0.1
  seed: 1
  stopSequences:
    - "END_OF_REPORT"
  maxTokens: 2048
```

Anthropic ignoriert `seed`, alle anderen Provider geben mit diesen Settings reproduzierbare Outputs.

### Beispiel — kreatives Long-Form-Recipe (OpenAI/Gemini)

```yaml
engine: arthur
params:
  model: default:large
  temperature: 0.9
  topP: 0.95
  frequencyPenalty: 0.3
  presencePenalty: 0.2
```

Auf Anthropic werden `frequencyPenalty`/`presencePenalty` ignoriert; das Recipe läuft, der Long-Form-Effekt fehlt nur auf Claude.

---

## 6. Tool-Pool-Anpassung

Engines deklarieren über `allowedTools()` ihre Default-Tool-Whitelist. Recipes können diese justieren:

```
finalAllowed = (engine.allowedTools ∪ recipe.allowedToolsAdd) ∖ recipe.allowedToolsRemove
```

Bei einer leeren Engine-Whitelist (= unrestricted, Ford-Default) wirkt das Add nicht (alles ist eh da), aber Remove erzeugt eine konkrete Whitelist aus „all minus removed". Das ist der Pfad, um z.B. einen Ford-Worker temporär ohne Shell-Tools zu starten.

### 6.1 Konvention: Engine-Base leer, Recipe ist Single Source of Truth

Engines wie Arthur und Eddie deklarieren `allowedTools() = Set.of()` — keine hardcoded Java-Liste. Begründung:

- **Keine doppelte Pflege.** Ein neues Tool im Brain wird automatisch von `dispatcher.resolveAll(ctx)` mitgenommen; die Engine muss nicht in Java aktualisiert werden.
- **Single Source of Truth.** Das Recipe-YAML beschreibt vollständig, was die Engine sieht und wie sie's klassifiziert (`allowedToolsAdd / Remove / Defer`, plus Label-Selektoren wie `@write`, `@executive`).
- **Klassifizierung über Labels, nicht Listen.** Ein Recipe sagt z.B. *"defer @write, @executive, @side-effect; remove @destructive — Bulk-Wipes wie doc_purge / kit_apply"*, statt 80 Tool-Namen einzeln aufzuzählen. Neue Tools landen sofort korrekt klassifiziert, wenn sie ihre Labels setzen.

Bei `base.isEmpty() && filter` expandiert `ContextToolsApi.classify` zur Laufzeit auf die vollständige Dispatcher-Pool und wendet die Recipe-Overlays an (siehe Java-Doku der Methode). Specialty-Engines (Marvin-Worker, Vogon-Strategy, Zaphod) dürfen weiterhin enge statische Listen führen — bei denen ist der enge Scope Feature, nicht Wartungslast.

**Implikation für action-internal Tools.** Tools wie `project_create`, `project_chat_send`, die Engines nur via `invokeInternal` aus Action-Handlers rufen, sind im LLM-Catalog sichtbar (Recipe versteckt sie nicht). Das ist erlaubt — mit Auto-Activate-on-direct-call kann das LLM sie auch direkt rufen, der Action-Handler übersetzt dasselbe Vokabular (Endpoint-Einschränkung siehe server-tools.md §13: auf Endpoints mit eingeschränkter Tool-Call-Dekodierung schreibt der Prompt Activate-First vor, weil Direkt-Calls dort still fallen können). System-Prompt-Vorgaben (Arthur: *"DELEGATE statt process_spawn"*) lenken das Modell zum strukturierten Pfad, sind aber kein Zwang.

### 6.2 Label-Selektoren über Client-Tools

Ein `@<label>`-Selektor löst gegen **zwei** Quellen auf:

1. **Server-Tools** — `ServerToolService.findByLabel` (tenant-/projekt-gescoped, siehe [server-tools.md](server-tools.md)).
2. **Client-Tools der Session** — die Registrierung des verbundenen Clients (`ClientToolRegistry`). Foot pushed seine Labels auf `ToolSpec.labels`; ein MCP-Pack aus `foot-tools/*.json` (global und/oder projekt-lokal, siehe [foot-tool-packs.md](foot-tool-packs.md)) trägt die `labels:` aus der Pack-Datei plus automatisch `mcp`, `mcp:<pack>` und `side-effect`. Dasselbe gilt für die Desktop-App: deren Packs aus der `mcp.json` ([desktop-agent-tools](desktop-agent-tools.md) §12) registrieren dieselbe Label-Menge — ein `@browser`-Recipe greift foot- wie desktop-seitig unverändert.

Damit adressiert ein Recipe eine **Capability**, keine generierten Namen:

```yaml
allowedToolsAdd:
  - "@browser"        # → chrome__navigate_page, chrome__take_snapshot, … (29 Tools)
```

Zwei Eigenschaften fallen aus dem Design und sind gewollt:

- **Nur per-Turn, nie am Spawn.** Der Spawn-Pfad (`applyDefaulting` → `allowedToolsOverride`) hat keinen Session-Scope, expandiert Client-Labels also zu nichts. Auflösung passiert bei **jedem Turn** in `toolFilterFor`. Ein `/tools reload` im Foot (anderes Pack-Set) wirkt dadurch sofort, ohne dass eine im Process eingefrorene Namensliste veraltet. Fehlt das Pack (Client disconnected, Pack deaktiviert), expandiert das Label wie jeder unaufgelöste Selektor zu leer.
- **`add` erweitert den Dispatch-Pool.** Ein `allowedToolsAdd`-Eintrag, der ein Tool **außerhalb** von `base` benennt, wird von `ContextToolsApi.classify` in den Pool aufgenommen statt verworfen — sonst könnte ein per-Turn aufgelöstes Client-Tool die am Spawn eingefrorene Allow-Set nie erreichen. Namen, die schon in `base` liegen, behalten die alte Bedeutung („nach primary hochziehen"); neu aufgenommene behalten ihr **eigenes** `deferred()`-Flag. Ein Pack mit `defaultDeferred: true` ist damit über `tool_list` erreichbar, ohne 29 Schemas in jeden Turn zu legen. Role-Gate, Profile-Gate und `allowedToolsRemove` greifen unverändert auch auf neu aufgenommene Namen.

---

## 6a. Connection-Profile-Block

Recipes können je Connection-Profile einen optionalen Override-Block tragen. Der Profile-Block adjustiert das Recipe für die konkrete Client-Klasse, ohne dass das Recipe pro Client dupliziert werden muss.

**Profile-Wert kommt vom WebSocket-Handshake** als offener String (`?profile=…`, siehe [client-protokoll-erweiterbarkeit](client-protokoll-erweiterbarkeit.md) §2.1a). Profile-Block-Keys sind ebenfalls offene Strings — Tenants können eigene Profile (z.B. `ci-bot`, `kiosk`) per Recipe-Konfiguration einführen, ohne dass das Brain im Code geändert werden muss. Die kanonischen Werte (`foot`, `desktop`, `web`, `mobile`, `daemon`) sind in `de.mhus.vance.api.ws.Profiles` als String-Konstanten dokumentiert.

**Motivation:** `foot` (Terminal-Client) bringt Filesystem- und Shell-Tools mit und der Worker soll sie aktiv nutzen; `web` läuft im Browser ohne lokale Tools — `client_*`-Tools müssen entfernt werden, sonst halluziniert der LLM Aufrufe die nichts tun; `desktop` ist die Facelift-Desktop-App (Electron): Web-UI-Oberfläche, aber mit Electron-Bridge lokale Capabilities — die Coding-Recipes armen dort dieselben `client_file_*`/`client_exec_*` wie am Foot ([desktop-agent-tools](desktop-agent-tools.md) §3); `mobile` will kürzere/billigere Sessions. Drei Recipes (`foot_arthur`, `web_arthur`, `mobile_arthur`) wären Wildwuchs auf Recipe-Ebene — der Profile-Block hält das in einem Recipe.

### Schema

```yaml
arthur:
  engine: arthur
  promptPrefix: |
    You are Arthur, the coordinator...
  allowedToolsAdd: [...]                 # base
  params:
    manualPaths: [docs/]                 # base — siehe §6b
  profiles:
    foot:
      promptPrefixAppend: |
        You are connected to a terminal client. The user is editing
        local files; reach them via client_file_read / client_exec_run.
    web:
      allowedToolsRemove: [client_file_read, client_file_write, client_exec_run, …]
      promptPrefixAppend: |
        Web client — no local filesystem. Use workspace_* for project files.
    desktop:
      params:
        workTarget:
          kind: CLIENT                  # local machine via Electron bridge
      promptPrefixAppend: |
        You are connected to the Facelift desktop app. Use
        client_file_* / client_exec_* like at the CLI.
    mobile:
      allowedToolsRemove: [client_file_*, client_exec_*]
      params: { maxIterations: 6 }       # mobile: kürzere Sessions
    default:                             # Catch-all für unbekannte Profile-Werte
      allowedToolsRemove: [client_file_*, client_exec_*]
      promptPrefixAppend: |
        Non-CLI client — workspace_* only.
  protected: false                       # base-Sichtbarkeit (Such-/Spawn-Liste)
```

### Block-Felder

| Feld | Typ | Bedeutung |
|---|---|---|
| `allowedToolsAdd` | `List<String>` | Zusätzlich zu `recipe.allowedToolsAdd` (gleiche `@`-Selektor-Syntax) |
| `allowedToolsRemove` | `List<String>` | Zusätzlich zu `recipe.allowedToolsRemove` |

**Familien-Selektoren (`client_*`)** gelten in allen drei Sichtbarkeits-Listen
(`allowedToolsAdd` / `allowedToolsDefer` / `allowedToolsRemove`, auf Recipe-Base
**und** in Profile-/Mode-Blöcken): Ein Eintrag mit führendem `*` am Ende matcht
per Präfix **alle** Tools der Familie — exakte Namen weiterhin zuerst. `*` kann
in einem Tool-Namen nicht vorkommen, die Formen kollidieren also nie (dieselbe
Regel wie bei `allowedToolsKeep`/`allowedToolsDropFirst` im Budget). Der Sinn:
eine Familie, die wächst — etwa `client_*` um die Desktop-Agent-Tools — ist
mit einem Eintrag vollständig behandelt, statt dass jedes neue Tool in jedem
Recipe nachgetragen werden muss. Zusätzlich zu den `client_*`-Selektoren
funktioniert dasselbe Muster für jede Namens-Familie (`doc_*`, `runner_exec_*`).
Zwei Sonderfälle: Ein **Add**-Selektor kann erst per Turn expandieren
(dispatch-Abhängig, Session-Tools inklusive) — beim Spawn wird er
übersprungen; ein **Remove**-Selektor wirkt an beiden Stellen.
| `promptPrefixAppend` | `String` (Pebble-Template) | Wird **nach** `recipe.promptPrefix` angehängt — additiv, nicht ersetzend. Auch hier ist Pebble erlaubt (z.B. `{% if profile == "foot" %}…{% endif %}`-Verzweigungen). Für `OVERWRITE`-Mode bleibt das Recipe der Master, der Profile-Append wird trotzdem angehängt (Profile-Append ist immer additiv) |
| `params` | `Map<String, Object>` | Profile-spezifische Param-Defaults — werden zwischen Recipe-Defaults und Caller-Params gemerged. Häufig genutzt: `manualPaths` (siehe §6b), `maxIterations`, `model` |

### Profile-Block-Lookup mit Fallback

Der Resolver wählt den effektiven Profile-Block entlang einer Cascade:

```
profileBlock(connectionProfile) :=
  1. recipe.profiles.get(connectionProfile)         → exact match wins
  2. recipe.profiles.get("default")                 → catch-all-Block, falls definiert
  3. ∅                                              → Recipe-Base ohne Profile-Overlay
```

Damit greift der Fallback in zwei Fällen:
1. **Profile nicht angegeben** — Wire-Default `web` (siehe Erweiterbarkeits-Spec §2.1a) durchläuft denselben Lookup; ohne `profiles.web`-Block landet man bei `profiles.default` oder Recipe-Base.
2. **Profile angegeben, aber kein Block konfiguriert** — z.B. ein Tenant-Custom-Profil `ci-bot`, für das das Recipe noch keinen expliziten Block hat: greift `profiles.default`.

`profiles.default` ist der einzige Profile-Key mit reservierter Semantik (Catch-all). Alle anderen Keys sind frei wählbar.

### Recipe-Sichtbarkeit

Auf Recipe-Top-Level, nicht im Profile-Block:

| Feld | Typ | Bedeutung |
|---|---|---|
| `protected` | `boolean` | Bei `true`: Recipe nur als Login-/Bootstrap-Recipe wählbar, nicht in der Such-/Spawn-Liste sichtbar (für Default-Engines wie `arthur`, die nicht versehentlich als Worker-Recipe gewählt werden sollen) |

Eine Profile-spezifische Sichtbarkeit (`visibleTo: [foot, web]`) ist nicht im Schema — wer ein Recipe für ein Profil verbergen will, lässt einfach den Profile-Block weg und nutzt den `default`-Fallback, oder das Recipe ist generell `protected`.

### Merge-Semantik

```
effectiveTools     = (engine.allowed
                      ∪ recipe.allowedToolsAdd
                      ∪ profile.allowedToolsAdd)
                     ∖ (recipe.allowedToolsRemove
                        ∪ profile.allowedToolsRemove)

effectivePrompt    = render(recipe.promptPrefix, ctx + {profileAppend: rendered(profile.promptPrefixAppend)})
                     // Wenn das Template {{ profileAppend }} nicht referenziert UND
                     // profile.promptPrefixAppend non-blank ist, klebt der Renderer
                     // den gerenderten Append automatisch ans Ende (Auto-Append-
                     // Fallback). Siehe planning/archive/prompt-inlining.md §3.

effectiveParams    = recipe.params ⊕ profile.params ⊕ caller.params   // last wins
```

Bei `recipe.locked == true` werden Caller-Params ignoriert (siehe §4) — Profile-Params **werden weiter angewandt**, da sie Recipe-Author-Intent sind, nicht Caller-Override.

### Daemon

`daemon` ist als kanonischer Profile-Wert für `vance-foot -d` reserviert (geplant), hat aber im aktuellen Resolver keinen Sondereffekt — fließt durch dieselbe Block-Lookup-Cascade wie jedes andere Profil. Wenn Daemon-Mode implementiert wird, wandert die Sonderbehandlung in den Connect-Handler im Brain (kein Chat-Bootstrap, statt dessen `DaemonRegistry`-Eintrag), nicht in das Recipe-Schema.

---

## 6b. Manuals — recipe-konfigurierbare How-To-Doku

`manual_list` und `manual_read` sind die generischen Doku-Tools: sie lesen eine Ordner-Liste aus `params.manualPaths` und unionen die gefundenen Markdown-Dateien.

```yaml
params:
  manualPaths:
    - manuals/                # generelle Manuals
    - eddie/manuals/          # engine-spezifisch (Eddie-Hub)
profiles:
  web:
    params:
      manualPaths:         # web-Profile zeigt zusätzlich web-spezifische Manuals
        - manuals/
        - manuals/web/
        - eddie/manuals/
```

### Auflösung

Pro Pfad in `manualPaths`:

```
DocumentService.listByPrefixCascade(tenantId, projectId, "<folder>/")
```

— läuft also durch project → `_tenant` → classpath:vance-defaults/. Dann werden die Treffer aller Pfade in **Recipe-Reihenfolge** gemerged: erster Treffer pro `<name>` gewinnt. Damit kann ein engine-spezifischer Pfad einen gleich-benannten general-Pfad-Treffer überschreiben (Spezifika-Reihenfolge: spezifisch zuerst).

`manual_read(name)` walkt dieselbe Pfad-Liste, holt sich das erste `<folder>/<name>.md`, das die Cascade liefert.

### Abgrenzung zu anderen Doc-Quellen

| Tool | Was | Wo konfiguriert |
|---|---|---|
| `manual_list` / `manual_read` | Kuratierte How-To-Doku (Markdown-Files) | Recipe `params.manualPaths` |
| `workspace_*` | Project-eigene Files (vom User hochgeladen / vom Worker erzeugt) | Storage-Backend pro Project |
| `client_file_*` | Lokales FS auf dem Foot-Client | Foot-Process |
| Server-Tool `doc_lookup` | Einzelnes pinned Dokument als eigenes Tool | `ServerToolDocument` mit Type `doc_lookup` |

`manual_*` ersetzt die alten engine-spezifischen `docs_*` und `eddie_docs_*`-Tools — eine Implementation, mehrere Pfade, recipe-konfiguriert.

---

## 6c. Skill-Integration

Recipes steuern Skills auf zwei Achsen — *welche Skills sind ab Spawn aktiv* und *welche Skills dürfen überhaupt aktiv werden*. Beide Felder sind optional und unabhängig voneinander einsetzbar. Skills selbst sind in [skills.md](skills.md) beschrieben — Recipes legen nur fest, welcher Subset ihrer Spawn-Bubble in Frage kommt.

### Schema

```yaml
analyze:
  engine: ford
  defaultActiveSkills:
    - naming-conventions          # ab Spawn sticky aktiv
  allowedSkills:                  # Whitelist
    - naming-conventions
    - code-review
    - typescript-style
```

### `defaultActiveSkills`

Liste von Skill-Namen, die beim Spawn als sticky aktive Skills auf den frischen Process geschrieben werden. Jeder Eintrag wird zu einem `ActiveSkillRefEmbedded` mit:
- `fromRecipe: true` — der `/skill clear`-Pfad respektiert das (recipe-bound Skills lassen sich nicht clearen, sofern die Recipe locked ist; siehe `skills.md` §7a)
- `oneShot: false` — sticky, läuft bis Session-Ende
- `resolvedFromScope: RESOURCE` als safe Default; Engines re-resolven beim Turn

Einträge sind **exakte** Skill-Namen — Aktivierung ist immer eine benannte Entscheidung. Ein `@label`- oder `!`-Selektor ist hier ein Parse-Fehler; Selektoren entscheiden nur, welche Skills relevant sind (`relevantSkills`).

Wenn die Recipe-Cascade die genannten Skill-Namen zur Spawn-Zeit nicht findet, wird der Eintrag still mitgezogen — Engines (`Ford.resolveActiveSkills`) verwerfen ihn dann beim nächsten Turn mit einem Warn-Log. Recipe-Autor kann durch einen Spawn-Smoke-Test verifizieren.

### `relevantSkills` — welche Skills hier Sinn ergeben

Liste von exakten Skill-Namen, `@label`-Gruppen-Selektoren und `!`-Ausschlüssen beider Formen (Details [skills.md](skills.md) §7e). Das Recipe sagt, welche Skills für es **Sinn ergeben**; die Skill sagt per `activation:`, auf welcher Stufe sie dann erscheint (`manual` / `trigger` = Wort-Aktivierung / `agent` = Liste „Available skills“ für das Modell, [skills.md](skills.md) §4g). Was nicht ausgewählt ist, ist auf Prozessen dieses Recipes `hidden`: im Skill-Panel eingeklappt, kein Trigger, nicht in der Liste — bewusst aktivierbar bleibt es trotzdem. **Nichts wird aktiviert.**

```yaml
relevantSkills: ["!@coding"]   # Chat: alles außer der Coding-Gruppe
relevantSkills: ["@coding", "@design"]  # Coding-Worker: Coding + Design (Designer-Web-Dateien)
```

| Wert | Wirkung |
|---|---|
| Feld nicht gesetzt | alles relevant (abwärtskompatibel) |
| nur `!`-Ausschlüsse | alles außer den Ausgeschlossenen |
| mit Einschließungen | nur die Eingeschlossenen, abzüglich Ausschlüsse |
| `[]` | nichts relevant |

Ausgewertet wird pro Turn gegen den Prozess-Scope — neu getaggte Skills und Recipe-Edits wirken ohne Respawn, und jeder Worker bekommt die Relevanz seines eigenen Recipes. Der `RecipeLoader` prüft nur die Form (`@`, `!`, `!@` ohne Inhalt = Parse-Fehler). Das frühere Feld `advertisedSkills` ist ein Load-Fehler mit Hinweis auf `relevantSkills`.

### `allowedSkills` — Whitelist

| Wert | Wirkung |
|---|---|
| Feld nicht gesetzt / `null` | Keine Beschränkung — heutiges Verhalten. Trigger-Match, Default-Active und `/skill <x>` arbeiten gegen den vollen Skill-Cascade-Sichtbereich |
| Liste mit Einträgen | Whitelist. Trigger-Match-Iteration filtert auf diese Namen; `/skill <x>` mit nicht-gelistetem Skill schlägt fehl mit `SkillNotAllowedByRecipeException` ("Skill 'foo' is not allowed by recipe 'analyze'") |
| Leere Liste `[]` | Hard Lockdown — kein Skill kann je aktiv werden. Auch `defaultActiveSkills` muss dann leer sein, sonst Recipe-Parse-Fehler |

**Validation beim Recipe-Parse:** wenn `allowedSkills` gesetzt ist, muss `defaultActiveSkills ⊆ allowedSkills`. Sonst wirft `RecipeLoader.parse` `IllegalStateException`.

### Snapshot-Persistenz

Beim Spawn wird `allowedSkills` als `Set<String>` ins `ThinkProcessDocument.allowedSkillsOverride` geschrieben — Snapshot, gleiches Pattern wie `allowedToolsOverride`. Wenn das Recipe später editiert oder gelöscht wird, ändert sich am laufenden Process nichts. Die `defaultActiveSkills`-Einträge wandern direkt in `process.activeSkills` und unterliegen ab da der normalen Skill-Lifecycle-Logik.

### Verhältnis zu Recipe-Lock

`recipe.locked == true` schützt `engineParams` vor Caller-Overrides. Auf Skill-Ebene wirkt das anders: `defaultActiveSkills` werden so oder so geschrieben (Recipe-Author-Intent), und `allowedSkills` ist eine Spawn-Time-Snapshot-Decision — nach dem Spawn gibt's keinen "Caller", sondern nur User-Eingaben (`/skill`). Hier gilt: User darf Recipe-skills *nicht* clearen wenn Recipe locked ist, und neue Skills nur aus `allowedSkills` aktivieren. Beide Regeln sind in `SkillSteerProcessor` implementiert.

### Profile-Block-Override (nicht in v1)

Profile-Blocks (`profiles.foot:`) können heute keine `allowedSkills` / `defaultActiveSkills` overriden. Use-Case dünn: Skills sind meistens client-agnostisch. Falls ein konkreter Bedarf auftaucht (z.B. ein client-spezifischer Style-Skill nur für `foot`), kann das Schema erweitert werden — bricht keine bestehende Konfiguration.

---

## 6d. Completion-Guard-Block (`guard:`)

Ein Recipe kann einen oder mehrere **Completion-Guards** als Spawn-Default mitgeben. Ein Guard ist ein **JS-Skript**, das an einem Yield-Punkt (Frankie-Stop, Arthur/Eddie-Reply→IDLE) läuft und entscheidet, ob die Engine ausliefert oder weiterarbeitet — über `vance.guard.continueWith(prompt)` injiziert es einen Follow-up in die eigene Queue, und die Engine läuft erneut.

```yaml
guard:
  - script: _vance/guards/llm-judge.js   # Cascade-Pfad ODER inline scriptBody
    params:                              # optional → vance.params.*
      judge: "Ist damit eine Entwicklungsaufgabe fertiggestellt worden?"
      prompt: "Wurde auch build gemacht und die Spezifikation aktualisiert?"
    trigger: stop          # stop | terminate | both   (Default: stop)
    maxRounds: 2
    allowTools: false      # false: Supervisor-Surface; true: volle Process-Tools
```

Genau **eines** von `script`/`scriptBody` ist Pflicht. Das bundled `_vance/guards/llm-judge.js` ist ein reusable „LLM-Judge + fester Prompt"-Guard, konfiguriert über `params: {judge, prompt}` — der 90%-Fall ohne JS-Schreiben. Der Recipe-Block ist der **Spawn-Default**; im Betrieb ist ein zusätzlicher Runtime-Guard über die [`guard`-Command-Familie](engine-commands.md) (`//guard script <path>`) additiv installierbar — typischerweise durch einen Skill mit `activate:`-Sequenz ([skills.md §2a](skills.md)). Mechanik (Skript-Lauf, `continueWith`, Round-Cap, Fail-open, loop/session-Scratch, Per-User-Turn-Reset) vollständig in [shooty.md](shooty.md).

---

## 6e. User-facing Recipe-Picker

Die Web-UI öffnet beim Session-Start (`+`-Button im Picker) ein Modal mit auswählbaren Recipes. Welche Recipes dort erscheinen, steuert das `listed`-Flag aus §2 — keine Auto-Erfassung über die ganze Recipe-Liste, weil 90% der Recipes Helper / Validator / Light-LLM-Profile sind, die in einem User-Picker nichts verloren haben.

**REST-Surface:**

```
GET /brain/{tenant}/projects/{project}/recipes/listed
  → 200 {
       categories: [ { id, title? } ],   // Doc-Reihenfolge; title = Locale → Text
       recipes:   [ { name, title?, description?, category? } ]
     }
```

- Permission: `Resource.Project(tenant, project)` READ
- Cascade-Auflösung wie bei `recipe_list` (Project → `_vance` → Bundled), Merge per Recipe-Name
- Filter: `listed == true && internal == false` **plus Projektart-Filter** (`projectKind`, §2): `system`-Recipes (Eddie) erscheinen nur in SYSTEM-Hub-Projekten, `normal` (Default) nur in regulären Projekten, `any` überall. Der Hub-Chat ist immer Eddie — ein Arthur-Eintrag im Hub-Picker wäre eine Auswahl, die `SessionChatBootstrapper` still ignoriert; ein Eddie-Eintrag im regulären Projekt würde eine Hub-Engine ohne Hub spawnen
- Sortierung (serverseitig, `RecipeCategoriesService`): **(1)** Kategorie-Gruppe — dokumentierte Kategorien in Doc-Reihenfolge, dann undokumentierte Kategorien alphabetisch, Recipes ohne `category` zuletzt — **(2)** innerhalb `title || name`, case-insensitive. Die Liste bleibt flach; der Client gruppiert per Key nach Erstauftreten und vertraut der Server-Sortierung.

**Kategorien-Dokument `_vance/config/recipe_categories.yaml`:**

```yaml
categories:
  - id: coding
    title:
      en: Coding
      de: Programmierung
```

Das Dokument ist eine **Sortier-Hilfe, kein Registry** — bewusst weich:

- **Weder vollständig noch verpflichtend.** Kategorien, die es nicht nennt, erscheinen trotzdem (alphabetisch hinter den dokumentierten); ein fehlendes Dokument bedeutet alphabetische Gruppenordnung ohne Labels; Recipes ohne `category` bilden die letzte „Weitere"-Gruppe.
- **Fail-open.** Ein malformedes Dokument (falscher Typ, fehlende/leere `id`, doppelte `id`, leere Title-Einträge) wird mit WARN geloggt und ignoriert — der Picker zeigt dann den No-Document-Fallback, blockiert aber den Session-Start nie.
- **Locale-Map, keine Locale-Auflösung im Server.** `title` ist eine offene Sprache→Text-Map; der Server reicht sie durch, der Client löst auf: exakte UI-Locale → Basis-Sprache (`de-CH` → `de`) → `en` → humanisierte Id (`code-read` → `Code Read`). Tenant-Kategorien sind eine offene Vokabel, echte i18n ist dafür unmöglich — Humanize ist der einzige generische Fallback.
- **Cascade wie Recipes:** Project → `_vance` → Bundled (`vance-brain`-Resource `vance-defaults/_vance/config/recipe_categories.yaml`), erstes-Treffer-gewinnt, kein Field-Merge — wer überschreibt, schreibt alle Felder neu.
- **Kein Cache, kein Event-Listener:** das Dokument wird pro Picker-Request gelesen (Parse-on-every-read wie Recipes).

**Client-Verhalten:**

- Der Modal-Eintrag „Default" wird vom Client gerendert und sendet `chatRecipe: null` an `session-bootstrap` → Server-`RecipeResolver.applyDefaulting` greift wie bisher (`recipe → engine → default`). Dadurch reflektiert die „Default"-Auswahl automatisch jedes projekt-/tenant-weite Override des `default`-Recipes — kein eigener Sentinel nötig. „Default" steht ungruppiert über allen Kategorie-Gruppen.
- Über der Liste steht ein schmales Suchfeld, das die Anzeige eingrenzt: case-insensitiver Substring-Filter über `title || name` und `description` (`filterListedRecipes`). Gefiltert wird vor der Gruppierung — Gruppen ohne Treffer verschwinden, „Default" bleibt unabhängig vom Filter stehbar. Der Filter wird bei jedem Öffnen des Modals zurückgesetzt.
- Der bundled `default.yaml` ist deshalb **nicht** mit `listed: true` markiert; sonst gäbe es doppelte „Default"-Einträge.
- Foot hat denselben Picker als UI-Command: `/ui-new` (Fullscreen-Lanterna, Suchfeld, Default + Kategorie-Gruppen, Enter startet, Esc bricht ab) — es ruft denselben REST-Endpoint und startet den Pick per `session-bootstrap` mit `chatRecipe`. `/new [recipe]` ist der Text-Gegenstück ohne Dialog. Explizite Namen bleiben überall frei: `--recipe`, `/session-bootstrap` und Spawn-Tools akzeptieren weiterhin **alle** Recipes, nicht nur gelistete — `listed`/`category` steuern nur die Discovery-Picker.
**Bundled Defaults mit `listed: true`** (mit Kategorie): `arthur`, `eddie`, `discuss` (*chat*); `trillian-adam`, `trillian-void` (*agents*); `coding`, `benjy-coding`, `code-read`, `app-builder` (*coding*, App-Builder aus dem Bistromath-Addon); `web-research`, `analyze`, `quick-lookup` (*research*); `ford`, `frankie`, `benjy`, `marvin`, `creator` (*workers*). Davon trägt nur `eddie` **`projectKind: system`** — sie erscheint ausschließlich im Hub-Picker (`_user_*`, `_tenant`), alle anderen nur in regulären Projekten. **`surface: expert`** tragen davon `arthur`, alle `trillian-*`, `council-chat`, `app-builder`, `benjy`, `benjy-research`, alle *workers* sowie alle *experimental* (`nutrimat-*`); auf der Standard-Oberfläche bleiben `eddie`, `discuss`, `coding`, `code-read`, `benjy-coding`, `philosophical-council` und die *research*-Recipes `web-research`, `analyze`, `quick-lookup`. Tenant- und Project-Layer können beliebige weitere Recipes opt-in markieren oder Bundled-Einträge mit einem Override-File ohne `listed: true` aus dem Picker entfernen.

---

## 7. Felder am ThinkProcessDocument

Damit Engines beim Turn die Recipe-abgeleiteten Werte sehen, bekommen sie auf den Process projiziert:

| Feld | Quelle |
|---|---|
| `recipeName` | für Audit/UI — nicht für Engine-Logik |
| `connectionProfile` | aktiver Profile-Wert beim Spawn (`foot`/`web`/`mobile`) — für Audit, falls man später nachvollziehen will, unter welchem Profil ein Process erzeugt wurde |
| `activeSkills` | beim Spawn aus Recipe-`defaultActiveSkills` geseedet (jeder Eintrag mit `fromRecipe=true`, sticky). Danach normaler Skill-Lifecycle |
| `allowedSkillsOverride` | Snapshot von Recipe-`allowedSkills` als `Set<String>?`. `null` = keine Beschränkung; nicht-null = Whitelist gegen die Trigger-Match und `/skill` validieren. Spiegel zu `allowedToolsOverride` |
| `engineParams` | gefüllt mit `effectiveParams` (Recipe-Defaults + Profile-Defaults + Caller-Merge) |
| `promptOverride` | Recipe-`promptPrefix` + Profile-`promptPrefixAppend` als unrendered Pebble-Template (Render erfolgt pro Turn mit aktuellem Tier/Mode/Profile-Kontext) |
| `promptMode` | `APPEND` / `OVERWRITE` |
| `dataRelayCorrectionOverride` | Recipe-`dataRelayCorrection`, falls gesetzt |
| `allowedToolsOverride` | `effectiveAllowed`, falls != Engine-Default |

Das Recipe ist nach dem Spawn nicht mehr referenziert — der Process trägt seine effektive Konfiguration selbst. So überleben Processes, wenn das ursprüngliche Recipe später gelöscht oder editiert wird.

---

## 8. Discovery — wie Arthur Recipes findet

**Statisch im Prompt:** Beim Boot des Arthur-System-Prompts wird ein Abschnitt eingehängt:

```
## Available worker recipes

- `analyze` — Worker for substantive analysis: reads files, inspects state,
  returns findings with cited evidence. Use for "analyse X", "compare Y".
- `quick-lookup` — Cheap one-shot fact retrieval. Use when one tool call
  with a short answer suffices.
- `web-research` — Multi-source web research with summarization.
- `code-read` — Reads codebases, summarises structure, finds references.
```

Die statische Liste enthält genau die **bundled** Recipes (aus YAML). Tenant- und Project-Recipes sind dort nicht eingebettet — sie müssen über das Tool entdeckt werden (siehe unten). Vorteil: Bundled-Defaults sind dem LLM ohne extra Round-Trip bekannt; die Liste ändert sich nur bei Brain-Restart.

**Dynamisch via Tool:** `recipe_list` (primary für Arthur) liefert den effektiven Catalog für die aktuelle Tenant/Project-Sicht — also bundled + tenant + project mit korrekter Override-Aufrechnung. Arthur ruft es bei Bedarf, wenn der eingebaute Default-Set nicht reicht.

Schema:

```
recipe_list() → {
  recipes: [ { name, description, engine, tags, locked, source: BUNDLED|TENANT|PROJECT }, … ],
  count: int
}
```

Optionales `recipe_describe(name)` als Secondary-Tool — gibt das vollständige Recipe-Document zurück, falls Arthur die Default-Params/Prompt sehen will.

---

## 9. Spawn-Cascade — `RecipeResolver.applyDefaulting`

Jeder Spawn-Pfad außerhalb der Engine-Internas geht durch eine zentrale Defaulting-Methode. Nach der Trigger-Pipeline-Konsolidierung läuft der eigentliche `create + start` durch genau **einen** Executor (`SpawnActionExecutor` über die `ActionExecutorRegistry`); die `ProcessCreateTool` / `ProcessRunTool` / `SessionBootstrapHandler` / `ScriptCortexController` sind dünne Caller, die eine `TriggerAction.Recipe` bauen und dispatchen. `SessionChatBootstrapper` ist die einzige Spawn-Stelle, die direkt `thinkProcessService.create` ruft — sie braucht sehr enge Lifecycle-Kontrolle (siehe [arthur-engine](arthur-engine.md)). Siehe [trigger-actions](trigger-actions.md) für das Pipeline-Vokabular.

```
applyDefaulting(tenantId, projectId, recipeName, engineName, callerParams) →
  recipeName != null         → apply(recipeName)
                                (Fehler wenn Recipe unbekannt)
  recipeName == null,
  engineName == X            → if recipe X exists  → apply(X)
                                else                → empty Optional
                                (Caller fällt dann auf engine-direct zurück)
  beide null                 → apply("default")
                                (Fehler wenn `default`-Recipe fehlt — bundled, also immer da)
```

Spawn-Beispiele:

| Aufruf | Verhalten |
|---|---|
| `process_spawn(recipe="analyze", params={...})` | apply `analyze`, merge caller-params |
| `process_spawn(engine="ford", params={...})` | apply Recipe `ford` (bundled) — gibt prompt + validator overrides; merge caller-params |
| `process_spawn(engine="arthur")` | apply Recipe `arthur` |
| `process_spawn(name="foo")` (weder engine noch recipe) | apply Recipe `default` (ford-basiert, generischer Prompt) |
| `process_spawn(engine="custom-x")` (kein Recipe `custom-x`) | engine-direct fallback ohne Recipe-Override (Engine-Fallback-Prompt) |
| `process_spawn(engine="ford", recipe="analyze", ...)` | Konflikt — `recipe` gewinnt, `engine`-Argument wird logged-and-ignored |

Arthur's System-Prompt empfiehlt Recipe-Pfad als Standard. Engine-direct ist Fallback für nicht-katalogisierte Custom-Engines.

---

## 10. Initiales Repertoire (bundled Resources)

Aktuelle Lieferung als einzelne YAML-Dateien in `vance-brain/src/main/resources/vance-defaults/recipes/`. Drei Konventions-Recipes plus eine Reihe spezialisierter Worker:

| Name | Engine | Rolle | Verwendung |
|---|---|---|---|
| `default` | ford | Generalist-Fallback | Wird aufgerufen, wenn weder Recipe noch Engine gesetzt sind. Validation an, `default:analyze`-Modell |
| `arthur` | arthur | Engine-Default für Arthur | Volles Arthur-System-Prompt (Coordinator-Rolle), Validator-Override für Intent-Without-Action. Auto-applied bei `engine="arthur"` ohne Recipe |
| `ford` | ford | Engine-Default für Ford | Worker-Personality + beide Validator-Overrides. Auto-applied bei `engine="ford"` ohne Recipe |
| `quick-lookup` | ford | Schneller One-Shot | Validation an, `default:fast` (SMALL-Modell), 3 Iterationen |
| `analyze` | ford | Multi-Step-Analyse | Validation an, `default:analyze` (LARGE), 10 Iterationen, dedizierter Small-Variant-Prompt |
| `web-research` | ford | Multi-Source Web-Recherche | `default:web`, 12 Iterationen |
| `code-read` | ford | Read-only Codebase-Inspektion | `default:code`, removes write-tools (`client_file_write`, `client_file_edit`, `workspace_write`, `workspace_delete`) |

**Konvention:** Recipes mit dem Namen einer Engine (`arthur`, `ford`, später `deep-think`) sind ihre Default-Bundles und tragen die Source-of-Truth-Prompts. Spezialisierte Recipes (`analyze`, `code-read`, …) sitzen darauf — gleiche Engine, anderer Prompt-Prefix + andere Params.

Mit Einführung von `deep-think` kommen z.B. `deep-think` (Engine-Default), `task-tree-plan`, `deep-analyze` dazu — auf der gleichen Recipe-Schiene, neue Engine darunter.

---

## 11. Tenant- und Project-Customisation

Recipes sind Documents — Editing läuft daher über den Document-Layer:

- **Tenant-weiter Override:** Document mit Pfad `recipes/<name>.yaml` im `_tenant`-Project. Schlägt den Resource-Default ohne weitere Konfiguration.
- **Project-Override:** Document mit Pfad `recipes/<name>.yaml` im jeweiligen User-Projekt. Schlägt `_tenant` und Resource.
- **Rollback auf den Default:** Document löschen — der nächste Lookup fällt auf die nächst-äußere Cascade-Stufe zurück.

Es gibt keinen dedizierten Recipe-REST-Controller mehr — der Document-Editor (CLI / Web-UI Document-Editor) reicht. Wer was darf, kommt aus dem Document-ACL-Modell, sobald das definiert ist.

---

## 11a. Model-Alias-Resolution

Recipe-`params.model` referenziert idealerweise Aliase, nicht konkrete Provider-Modelle:

```yaml
params:
  model: default:analyze    # Alias, wird via Settings aufgelöst
```

Auflösungsregeln (siehe `llm-resource-management.md` für Details):

```
input := <prefix>:<rest>

  prefix ∈ registered providers (gemini, anthropic, …)
    → direkt verwenden: (prefix, rest)

  Setting `ai.alias.<prefix>.<rest>` gesetzt
    → rekursiv mit dem aufgelösten Wert auflösen

  prefix == "default" und kein Alias konfiguriert
    → fall back zu (ai.default.provider, ai.default.model)

  sonst
    → UnknownModelException
```

Damit:
- Recipes laufen out-of-the-box auf jedem Tenant — egal ob er Gemini-, Anthropic- oder OpenAI-Keys hat. `default:fast`/`default:analyze`/`default:deep` müssen vom Tenant nur als Aliase konfiguriert werden (oder fallen still auf `ai.default.*` zurück).
- Modelle gehen kommen ohne Recipe-Edit. `gpt-5` veröffentlicht? Tenant-Setting `ai.alias.default.deep = openai:gpt-5` setzen, fertig.
- Direkt provider-konkrete Specs (`anthropic:claude-sonnet-4-5`) bleiben gültig — z.B. wenn ein Recipe-Author absichtlich an ein bestimmtes Modell binden will.

---

## 12. Offene Punkte

- **Versionierung von Recipes**. Heute: Recipe ist mutable, Edits überschreiben in-place. Für Reproduzierbarkeit (welche Version eines Recipe lief am Tag X?) müsste das Recipe versioniert werden, mit Verweis vom Process auf die spezifische Version. Nicht v1, aber nicht durch das Schema verbaut.
- **Recipe-Composition**. Können Recipes andere Recipes erweitern (`extends: analyze`)? Nicht v1 — bei Bedarf nachträglich.
- **Schema-Validierung der `params`**. Heute frei `Map<String,Object>`. Wenn Engines ein typed `defaultSettings()`-Schema erhalten (siehe `think-engines.md` Punkt 4), kann der Recipe-Resolver gegen das Engine-Schema validieren, bevor er den Spawn auslöst.
- **Recipe-Kosten-Modell**. Recipes könnten ein `costClass` (`cheap/normal/expensive`) tragen, das in das Quota-System (`llm-resource-management.md`) reinwirkt. Saubere Anbindung wäre, das Quota-System pro Recipe-Aufruf zu fragen, bevor der Spawn erlaubt wird.
- **Recipe-Discovery aus einer Worker-Engine heraus**. Dürfen Worker (Ford, Deep-Think) selbst Recipes inspizieren oder Sub-Worker via Recipe spawnen? V1 nein — nur Arthur orchestriert; bei Mehrebenen-Orchestrierung (deep-think → sub-deep-think) muss das überdacht werden.
