# Vancetope — Prompts und Manuals

> Wie Engine- und Recipe-Prompts kompakt bleiben: Capabilities, How-Tos und Domänen-Wissen liegen in **Manuals**, die der LLM bei Bedarf via `manual_read('name')` lädt. Der Prompt benennt nur **was es gibt** und **wann es zu laden ist**, nicht den Inhalt selbst.
>
> Diese Spec definiert die Konvention — Manual-Anatomie, Prompt-Hook-Schreibweise, Wann-zu-splitten, Engine- vs. Skill-Scope. Sie gilt für **alle** Engines (Arthur, Eddie, Ford, Marvin, Vogon, Slartibartfast, …) und alle Skills (`repos/vance-kits/`).
>
> Siehe auch: [recipes](recipes.md) | [skills](skills.md) | [arthur-engine](arthur-engine.md) | [eddie-engine](eddie-engine.md) | [tool-availability](tool-availability.md)

---

## 1. Problem und Prinzip

**Problem:** Engine-Prompts wachsen linear mit jeder neuen Capability. Drei harte Effekte:

1. **Token-Kosten linear** — jeder Turn zahlt den vollen Prompt. Auch dann, wenn die jeweilige Capability in 99% der Turns irrelevant ist.
2. **Attention-Verdünnung** — empirisch fällt ab ~5–8k Tokens System-Prompt die Instruction-Following-Qualität ("lost in the middle"). Mehr Regeln → weniger zuverlässige Befolgung der wichtigen.
3. **Wartbarkeit** — jede neue Capability bedeutet: alle relevanten Prompts anfassen + Doku-Drift garantiert.

**Prinzip:** **Lazy Loading via Manuals.** Der Prompt enthält nur stabile Identität, Anti-Patterns, Tool-Inventory und **Hooks** auf Manuals. Manuals werden vom LLM via `manual_read('name')` on-demand geladen. Was beim 99-von-100-Turns ungenutzt ist, gehört nicht in den Prompt.

**Lehre aus dem Lisbon-Vorfall** (2026-05-26, Arthur sagte zum User "Ich kann keine Bilder einbetten" obwohl die Web-UI Markdown-Images out-of-the-box rendert):

Der Bug war nicht "Capability fehlt", sondern "Capability war im Prompt nicht beschrieben — und es gab kein Manual, das das Modell hätte konsultieren können". Anstatt den Arthur-Prompt um 30 Zeilen "wie man Bilder einbettet" zu erweitern, schreiben wir ein Manual + Hook. Drei Vorteile: zukünftige Capabilities folgen dem gleichen Pattern, der Prompt bleibt klein, das Wissen lebt thematisch bei sich.

---

## 2. Layered Picture

Wir haben **vier** Schichten, wie LLM-Kontext entsteht. Jede hat einen klaren Zweck:

| Layer | Was drin steht | Wann eingespeist | Optimiert für |
|---|---|---|---|
| **Prompt** | Identität, Anti-Patterns, Tool-Inventory, Action-Schema, Manual-Hooks | jeder Turn | stabile, fixe Regeln |
| **Manual** | How-Tos, Capability-Details, Domain-Konventionen, Beispiele | LLM ruft `manual_read('name')` | thematisch fokussiert, kompakt |
| **RAG** | Project-Dokumente, Memory-Learnings (später) | semantischer Match auf Inhalt | unbegrenzte Skalierung, nutzergenerierter Inhalt |
| **User-Memory** (Eddie) | Fakten über User & Session | jeder Turn (klein, fix) | user-spezifischer Kontext |

**Wo gehört was hin?**

- **Prompt:** Regeln, die für **jeden** Turn gelten und das Modell nicht in Eigenregie ableiten kann (Identität, Validation-Schema, Aktionspflicht).
- **Manual:** Capability-spezifisches "wie macht man X" das nur in **manchen** Turns relevant ist.
- **RAG:** Nutzer-Inhalte, die der LLM nie auswendig wissen muss.
- **User-Memory:** Fakten über *diesen* User, die in jedem Turn relevant sein können.

**Faustregel:** Wenn eine Prompt-Sektion >5 Zeilen Capability-Detail beschreibt und in einer Mehrheit der Turns nicht gebraucht wird → raus aus dem Prompt, rein in ein Manual + Hook.

---

## 3. Manual-Anatomie

**Dateiformat:** Reines Markdown. Optional vorne ein **Manual-Header** — ein einfacher Key-Value-Block zwischen `---`-Linien. Der Header ist **kein YAML**: kein YAML-Parser nötig, keine Listen, kein Quoting, keine nested Objects. Eine Zeile pro Feld, `key: value`. Reine Metadata (nicht für Runtime-Konfiguration), wird aber von Discovery (`how_do_i`) und dem LoRA-Trainset-Generator gelesen.

**Header-Felder:**

```markdown
---
audience: eddie
triggers: keyword1, Schlüsselwort, kw2, …
summary: Ein-Zeilen-Beschreibung des Themas.
requires-tools: research_investigate, web_fetch
requires-capabilities: workspace
---
```

- **`audience:`** — Engine-Name (`eddie`, `arthur`, …), wenn das Manual nur für eine bestimmte Engine sinnvoll ist. **Fehlend** ist der Default und bedeutet "gilt für alle Engines". Auch Engine-spezifische Manuals (z.B. unter `eddie/manuals/`) sollten den Marker tragen, damit Trainings-/Doku-Pipelines ihn maschinenlesbar finden — die Ordner-Konvention allein ist nicht zuverlässig.
- **`triggers:`** — bilinguale Keyword-Liste (Deutsch + Englisch), Komma-getrennt. Wird vom Discovery-Service als Routing-Hinweis genutzt; je präziser, desto seltener wird das falsche Manual geladen.
- **`summary:`** — eine Zeile, was das Manual abdeckt. Wird in der Source-Liste (`how_do_i`-Catalog) angezeigt — wenn der LLM entscheiden muss, welches Manual zu laden ist, liest er nur die Summary, nicht das ganze File.
- **`requires-tools:`** — komma-getrennte Tool-Namen. Optional. Wenn gesetzt, blendet `how_do_i` das Manual aus Suggestions/Catalog aus, sobald **eines** der Tools nicht im Engine-Allow-Set des aufrufenden Workers ist. Fehlend = "passt überall". Beispiel: ein Manual über `research_*`-Workflows trägt `requires-tools: research_investigate, research_search` — Engines ohne Recherche-Tools sehen es gar nicht erst.

- **`requires-capabilities:`** — komma-getrennte Fähigkeiten **des Pods** (`ToolCapabilities`, heute nur `local-exec`). Optional. Fehlt eine davon (z.B. `vance.exec.isolation.strict=true`), ist das Manual weder in `manual_list` noch im `how_do_i`-Catalog, und `manual_read` lehnt es ab (`ManualCapabilityGate`). Dieselbe Quelle wie das Tool-Gate (`PodCapabilities`) — Tools und Manual verschwinden zusammen. Anders als `requires-tools` hängt das nicht an der aufrufenden Engine: ein Manual über Python-Tools bleibt für Arthur lesbar, der einen Python-Worker beauftragt, solange der Pod Python kann.

Alle Felder sind **optional**, aber für neue Manuals erwartet (mindestens `triggers` + `summary`). Bestehende Manuals ohne Header sind Legacy — beim nächsten Edit nachziehen.

**Größendisziplin:**

- **Ziel:** unter 100 Zeilen.
- **Hartes Limit:** ~200 Zeilen. Wer drüber kommt, **muss** splitten (siehe §5).
- **Routing-Overview:** unter 50 Zeilen, enthält ausschließlich "wenn X → `manual_read('Y')`"-Verweise.

**Inhaltsstruktur (Empfehlung):**

```markdown
# <Topic>

<1-2 Sätze: was dieses Manual abdeckt, was nicht.>

## Wann verwenden

<1-3 Bullet-Points: konkrete Auslöser/Situationen.>

## Anleitung / Beispiele

<Der eigentliche Inhalt. Konkrete Beispiele > abstrakte Regeln.>

## Cross-References (optional)

- Für X siehe `manual_read('sibling')`
```

**Keine** redundante Wiederholung des Hooks aus dem Prompt — der Hook im Prompt sagt, *wann* zu laden ist; das Manual selbst sagt, *was* zu tun ist.

---

**Prompt-Overrides und ihre Verwaltung.** Die gebündelten Engine-Prompts liegen als
Markdown-Dateien unter `_vance/prompts/<engine>-prompt.md` (Plan-Mode-Varianten
`…-exploring/-planning/-executing`) und werden pro Turn als **Pebble-Template** gerendert
(`EnginePromptResolver`, tiered cascade: Projekt → `_vance`-Projekt → Classpath — Tenants
schattieren die gebündelte Version by Name, Recipes können die Pfade pro Process swappen).
Der Kontext der Engine ist die Quelle der Template-Variablen; es gibt keine Pod-globalen Variablen mehr (`workspaceMode` ist mit dem Brain-Workspace entfallen). Pod-abhängige Absätze gehören in Manuals mit `requires-capabilities`, nicht in Prompt-Templates.
Verwaltet wird der Override-Baum als **Bereich „Prompts“** auf der Settings-Page
([settings-panel.md](settings-panel.md) §3): flaches, pfad-basiertes Inventar, Anlegen mit dem
Namen des zu überschreibenden Prompts, Bearbeitung im Rohtext-Editor inline. Serverseitig
validiert der `PromptDocKindHandler`: ein Template-Syntaxfehler ist ein **Fehler** — er bricht
den Turn, nicht einen Fallback; ein leeres Override ist ein Hinweis — der Resolver filtert
leeren Inhalt und die gebündelte Version bleibt am Zug.

## 4. Prompt-Hook-Konvention

Drei harte Regeln für den Hook im Prompt:

### Regel 1: Tool-Call-Syntax exakt

Im Prompt steht die **konkrete Call-Form**, nicht eine Prosa-Referenz.

| ❌ Schwach (Modell ignoriert) | ✅ Stark (Modell ruft) |
|---|---|
| "Für UI-Embedding siehe das Embedding-Manual." | `manual_read('embed-images')` |
| "Konsultiere die Manuals zum Thema X." | "Vor dem Antworten zu X: `manual_read('X')`." |

Begründung: das Modell sieht die exakte Tool-Signatur und kopiert sie. Prosa-Verweise verschwinden in der Attention.

### Regel 2: Trigger pro Manual

Jedes Manual im Hook bekommt eine Zeile **wann zu laden**, nicht *was drin steht*. Das Manual erklärt sich selbst — der Hook ist nur die Triage.

```markdown
- `manual_read('embed-images')` — wenn der User Bilder/Fotos/Screenshots sehen will
- `manual_read('embed-fences')` — für mindmap, chart, youtube und andere Inline-Renderer
- `manual_read('embed-documents')` — beim Verlinken eigener Project-Documents
```

### Regel 3: Anti-Pattern / Negation explizit abfangen

Wenn ein Manual eine Failure-Mode adressiert, die das Modell **häufig** durchläuft, explizit verbieten:

```markdown
**Never say "I cannot show / display / embed X"** without first
checking the relevant manual. The UI renders more than you think.
```

Begründung: Modelle haben Default-Reflexe ("I'm a text model, I can't show images") die das **Vancetope-Setup widerlegt**. Der Negationsblock hindert das Modell daran, vorzeitig "geht nicht" zu sagen, ohne den Manual-Check durchgeführt zu haben.

### Vollständiges Hook-Beispiel

```markdown
## Showing things to the user

When the user wants to see images, diagrams, videos, documents,
or any embedded content — **before** answering, consult the
relevant manual:

- `manual_read('embed-overview')` — entry point, routes to specifics
- `manual_read('embed-images')` — external URLs, web_search results, project images
- `manual_read('embed-fences')` — mindmap, chart, youtube inline blocks
- `manual_read('embed-documents')` — vance: URIs, doc_link

**Never say "I cannot show/display/embed X"** without first
checking. The UI renders more than you think.
```

---

## 5. Wann ein Manual splitten

**Kriterien (irgendein "Ja" → splitten):**

- Manual >150 Zeilen.
- Drei oder mehr distinkte Themen, die jeweils standalone Sinn ergeben.
- "Lade-Häufigkeit" der Themen divergiert stark (Thema A in 80% der Turns relevant, Thema B in 5%).
- Cross-References innerhalb des Manuals häufen sich (>3 Selbst-Verweise).

**Split-Pattern: Routing-Overview + Spezial-Manuals**

```
manuals/embedding/
  overview.md       ~40 Zeilen — nur "wenn X → manual_read('Y')"-Tabelle
  images.md         ~70 Zeilen
  fences.md         ~70 Zeilen
  documents.md      ~70 Zeilen
```

**Vorgehen:**

1. Schreibe das Routing-Overview-Manual zuerst. Es ist die billigste Erst-Anlaufstelle.
2. Sub-Manuals enthalten **1–2 vollständige Beispiele**, nicht nur Regeln. Beispiele sind im LLM-Kontext mächtiger als abstrakte Anleitungen.
3. Im Prompt-Hook das Overview **plus** die häufigsten Spezial-Manuals listen. Das Overview ist nicht obligatorisch — wenn der Hook schon präzise routet, kann das Modell direkt das Spezial-Manual laden.

**Anti-Patterns beim Splitten:**

- Splitten in <30-Zeilen-Fragmente. Manual-Overhead (Header, Cross-Refs) zerstört die Verdichtung.
- "API-Reference-Stil" mit einem Manual pro Konstante/Funktion. Manuals sind thematisch gruppiert, nicht alphabetisch.

---

## 6. Engine-Manual vs. Skill-Manual

Manuals leben an zwei Orten — die Wahl ist **architektonisch**, nicht stilistisch.

| Eigenschaft | **Engine-Manual** | **Skill-Manual** |
|---|---|---|
| Ort | `vance-brain/.../vance-defaults/_vance/manuals/` oder `vance-addon-brain-<id>/.../vance-defaults/_vance/manuals/` (Cascade) | `<kit>/documents/skills/<skill>/manuals/` (Skill-bundled) |
| Aktivierung | Recipe `manualPaths` — immer verfügbar | Skill-Trigger (Keywords/Intent) — nur wenn Skill aktiv |
| Verfügbar in | jedem Worker mit dem Recipe | nur in Turns mit aktivem Skill |
| Bestes Beispiel | UI-Embedding, Tool-Familien (rest/imap/smtp), Process-Lifecycle | Synthese-Methodik, Threat-Modeling, Test-Craft, Code-Review-Stil |

**Entscheidungsbaum:**

- **Capability ist intrinsisch zum Client oder Server** (UI rendert X, Tool-Familie macht Y) → **Engine-Manual**.
- **Capability ist Domain-Methode** (so macht man Synthese; so führt man ein Threat-Modeling-Workshop) → **Skill-Manual**.
- **Capability ist user-/projekt-spezifisch** (Styleguide eines Kunden) → **Skill-Manual** im Kit.

**Engine-Manuals leben in der Document-Cascade.** Tenants/Projects können sie via Document-Editor überschreiben (`_vance/manuals/<topic>/...` oder `<project>/manuals/<topic>/...`). Recipe-Order in `manualPaths` bestimmt Precedence bei Namenskonflikten.

### 6.1 Kind-Manuals — Zwei-Formen-Konvention

Manuals für **inline-renderbare** Document-Kinds (`kind-chart`, `kind-graph`, `kind-mindmap`, `kind-diagram`) müssen für das LLM **beide Formen** explizit unterscheiden, weil dasselbe Payload je nach Kontext mit oder ohne Fence-Wrapper geliefert werden muss:

| Kontext | Form | Konsequenz |
|---|---|---|
| User will rendern *jetzt im Chat* | ` ```<kind>\n<payload>\n``` ` Fence | Web-UI rendert inline (live in der Assistant-Message) |
| User will *speichern* via `doc_write` | Raw JSON oder YAML (Body **ohne** Fence) | Codec persistiert, Web-UI rendert im Document-Tab |

Falsche Form → User sieht entweder Plain-Text (Fence im stored Body → Web-UI fällt auf Raw-Editor zurück) oder Markdown-Code-Fence statt Render (raw Body als Inline-Message). Beide Modi geben "kein Render", aber aus unterschiedlichen Gründen.

**Mandatory Manual-Struktur** für inline-renderable Kind-Manuals:

1. **Decision-Table am Top** mit klaren User-Phrasierungen pro Pfad
2. **Inline-Form ZUERST** — vollständiges Code-Beispiel im ` ```<kind> ` Block, plus expliziter Reminder *"The reply must CONTAIN this fence verbatim — narrating without the actual fenced block leaves the user with no render."*
3. **Stored-Form ZWEITES** — `doc_write(kind="<kind>", content=<raw>)`-Call mit raw Content, plus expliziter Warning *"The content must NOT be wrapped in a ```<kind> fence."*
4. **Anti-Pattern-Sektion** nennt mindestens (a) Library-Defaults aus Trainings-Daten (Chart.js statt Vancetope-Chart, Cytoscape statt Vancetope-Graph, OPML/Freemind statt Vancetope-Mindmap) und (b) Wrap-the-stored-body-Fehler

**Reihenfolge-Begründung:** LLMs pattern-matchen oft das *zuerst gesehene* Code-Beispiel. Wenn das Stored-Beispiel zuerst steht, wird das Modell für Inline-Anfragen den Fence weglassen. Wenn das Inline-Beispiel zuerst steht, ist die Decision-Table am Top das Sicherheitsnetz für Stored-Anfragen — verstärkt durch die Hard-Rule im Engine-Prompt (siehe §6.2).

**Ausnahme — `kind-diagram`:** Diagram ist der einzige Vancetope-Kind, bei dem der Fence im stored Body **gewünscht** ist (Markdown mit einer `\`\`\`mermaid`-Fence ist die kanonische On-Disk-Form per `doc-kind-diagram` §1.5). Das Manual macht diese Ausnahme explizit; der Engine-Prompt-Hard-Rule (§6.2) referenziert sie als Sonderfall.

### 6.2 Hard-Rule-Pattern im Engine-Prompt

Manche Tools haben Konventionen die der Manual-Lazy-Load-Pfad **nicht von alleine** erzwingt. Beispiel: `doc_write(kind=X, content=…)` mit dem falschen Body-Format produziert ein syntaktisch gültiges Document, das aber im Web-UI nicht rendert — kein Compile-Fehler, kein Codec-Error, nur eine kaputte UX. Modelle ohne starkes Bias auf Vancetope-Konventionen (insb. Cloud-Modelle, die NICHT auf Vancetope fine-tuned sind) raten dann nach Trainings-Daten und treffen meist daneben.

**Lösung:** eine **„Hard rule"** im Engine-Prompt (Arthur, Eddie, …), die das Modell zwingt, vor dem Tool-Call `how_do_i('…')` oder `manual_read('<topic>')` zu rufen. Die Hard-Rule liefert:

- den **Trigger** (welcher Tool-Call löst sie aus)
- die **konkrete Aktion** (`how_do_i(…)` mit empfohlenem Intent-String)
- die **Begründung mit konkreten Library-Defaults**, gegen die abgegrenzt wird (Chart.js, Cytoscape, OPML, harmony-format) — sonst denkt das Modell „ich kenne das Format" und überspringt
- die **Symptome** des Failure-Falls in einer Zeile ("User opens the chart doc and sees plain text instead of a chart") — gibt dem Modell ein konkretes Bild
- ggf. **Exceptions** explizit (`kind: diagram` mit `\`\`\`mermaid`-Fence ist genau richtig im stored Body — siehe §6.1)

**Wann eine Hard-Rule sinnvoll ist** (nicht für jeden Tool-Call!):

- Tool-Call darf nur **einmal pro Session** für einen bestimmten Topic den Manual laden — Hard-Rule sagt "before the first time this session, …"
- Trainings-Daten-Bias ist stark genug, dass die Decision-Table im Manual allein nicht reicht (typisch wenn populäre OSS-Libs ein abweichendes Schema definieren)
- Konsequenz eines Fehlers ist eine silently-broken UX, kein klarer Codec-Error

**Existierende Hard-Rules:**
- **Inline-Fence-Hard-Rule** in `arthur-prompt.md` / `eddie-prompt.md` (Inline-Fence ≠ Trainings-Daten — bevor erstem ` ```mindmap `/` ```graph `/` ```chart `/` ```mermaid `, ` ```records `/` ```tree `/` ```list ` → `how_do_i('show a <kind> inline')`)
- **Stored-Doc-Hard-Rule** in beiden Prompts (Stored-Schema ≠ Trainings-Daten — bevor erstem `doc_write(kind=X, content=…)` → `how_do_i('save a <X> as a stored document')` oder `manual_read('kind-<X>')`)

Beide Rules sitzen direkt neben der „Quick channel choice"-Sektion im Prompt, damit sie beim Lesen des Tool-Inventars als nächstes greifen.

**Strukturell entschärft via Tool-Konsolidierung:** Ein früher dritter Hard-Rule-Kandidat („Modell wählte Text-Tool wegen `.md`-Datei-Endung statt kind-typisiertem Tool") fiel weg mit der Vereinheitlichung der ehemaligen drei Legacy-Tools (`doc_create_text` / `doc_create_kind` / `doc_write_text`) auf das einzelne `doc_write(kind, path, content)`-Upsert-Tool. Mit nur einem Tool und Pflicht-`kind`-Param ist die Entscheidung „welches Tool" weg — das Modell muss nur noch den richtigen Kind-Wert wählen, was strukturell zuverlässiger ist als ein Prompt-Hinweis (siehe Benchmark `MermaidVarietyBenchmark` — 3/9 → 9/9 nach der Konsolidierung). Die alten Aliase sind seit 2026-06-09 vollständig entfernt.

---

## 7. Verzeichnis-Konventionen

**Engine-Manuals** unter `vance-defaults/_vance/manuals/` im jeweiligen
Modul:

- **Core-Manuals** (zur Host-Capability): `vance-brain/src/main/resources/vance-defaults/_vance/manuals/`
- **Addon-spezifische Manuals**: `vance-addon-brain-<id>/src/main/resources/vance-defaults/_vance/manuals/`

Beide werden vom Cascade-Loader gleich behandelt — Spring scannt mit
`classpath*:vance-defaults/...` über alle JARs (Brain + Loader-Path-
Addons), keine zentrale Registrierung. Addons MIGRIEREN ihre Manuals
mit, wenn sie aus `vance-brain` rausgeschnitten werden (Beispiel:
Calendar Etappe 2.x — `git mv` von 6 Manuals reichte). Details siehe
[addon-system §7a](addon-system.md).

- **Flach:** ein Topic, ein File (`processes.md`, `python.md`).
- **Hierarchisch:** Sub-Verzeichnis pro Topic-Familie (`embedding/overview.md`, `embedding/images.md`, `slartibartfast/zaphod-architect/SHAPE.md`).
- **Engine-spezifisch:** `eddie/manuals/<topic>.md` für Manuals, die nur einer Engine etwas sagen.

**Manual-Name in `manual_read`:** der **Basename ohne Extension**. Aus `manuals/embedding/images.md` wird `manual_read('images')`. Konflikte zwischen Sub-Directories werden durch Recipe-`manualPaths`-Order aufgelöst (erstes-Treffer-gewinnt).

**Recipe-Patch** zur Aktivierung:

```yaml
params:
  manualPaths:
    - manuals/embedding/   # ← neuer Topic
    - manuals/             # ← bestehende
```

Recipe-Order = Precedence. Beim Erweiterung neue Topic-Dirs **vor** den fallback-Wildcards listen.

---

## 7a. Addon-Fragmente — Pebble-Snippets pro Engine

Manuals decken den on-demand-Pfad ab (Hook im Prompt → `manual_read` bei Bedarf). Manche Capabilities brauchen aber **immer-sichtbare Trigger-Anweisungen** im Prompt — z.B. *"wenn User `Kalender` sagt → nutze `calendar_create`"*. Diese Zeilen sind nutzlos, wenn das passende Addon (Calendar, Kanban, …) nicht installiert ist, und falsche Versprechen, wenn der Engine-Default-Prompt sie unkonditional einlegt. Lösung: **Addon-Fragmente**.

**Konvention** — Ein Markdown-Snippet pro Engine pro Addon, im Addon-JAR:

```
vance-addon-brain-<id>/src/main/resources/vance-defaults/_vance/prompts/<engine>/<addon-id>.md
```

Beispiel: `vance-addon-brain-calendar/.../prompts/arthur/calendar.md` injiziert die Calendar-Trigger-Anweisungen in den Arthur-Prompt, sobald das Calendar-Addon-JAR im Classpath ist. Engines, für die das Addon kein Fragment liefert (z.B. Marvin), bleiben unangefasst.

**Mechanik** — `AddonPromptFragmentRegistry` scannt beim Boot via `classpath*:vance-defaults/_vance/prompts/*/*.md` über alle JARs, validiert jedes Fragment per Pebble-Compile (fail-fast), cached pro Engine sortiert nach Addon-ID (deterministisch). `SystemPromptComposer` (`@Service` in `vance-brain.thinkengine`) bündelt Pebble-Renderer + Fragment-Registry, sodass Engines **einen** Bean injizieren statt zwei und die Fragment-Verdrahtung **nicht selbst kennen müssen**.

**Composer-API — vier Render-Pfade:**

| Methode | Wann | Wer nutzt es heute |
|---|---|---|
| `compose(process, engineDefault, ctxBuilder)` | Standard-Pfad — ein LLM-Call pro Turn mit Engine-Default + Recipe-Override + Profile-Append + Addons gemerged | Arthur, Eddie, Ford (über `StructuredActionEngine.composer`) |
| `withAddons(engine, ctxBuilder)` | Engine baut ihren System-Prompt selbst, will nur den Addon-Block als Pebble-Variable | Zaphod (Synthese), Marvin (Worker-Knoten) |
| `renderAddons(engine, ctxMap)` | Engine arbeitet mit einer **Map** statt einem Builder (Custom-Variablen wie `goal`, `toolInventory`) | Hactar/DraftingPhase, Hactar/FramingPhase |
| `render(template, ctx)` / `compile(template)` | Pure Pebble-Pass-Through ohne Addon-Mechanik | Marvin (postAction-Templates), Slart/MarvinArchitect (compile-Validation) |

**Heute addon-fähige Engines** (Fragment unter `prompts/<engine>/<addon-id>.md` wird beim Boot ausgespielt): `arthur`, `eddie`, `ford`, `zaphod`, `marvin`, `hactar`. Andere Engines (`jeltz`, `vogon`, `agrajag`, `slartibartfast`) sind bewusst **nicht** addon-fähig — sie sind interne Mechanik-Pipelines (Schema-Loop, Architecture-Validation, Strategy-Runner) und kein User-facing Prompt-Loop.

`SystemPrompts.compose` bleibt static Pure-Logik (Override-Mode-Blending, Auto-Append-Fallback) — der Composer-Service ist die Spring-Orchestrierung darüber.

**Platzierung im Engine-Default-Prompt** — Das Engine-Default-Template referenziert die Variable explizit:

```
{% if addonSections %}

{{ addonSections }}
{% endif %}
```

Wenn das Template `{{ addonSections }}` **nicht** referenziert, hängt `SystemPrompts.compose` den Block automatisch am Ende an (analog `profileAppend`). Recipe-Overrides dürfen die Variable auch referenzieren — eine OVERWRITE-Recipe ohne Referenz droppt die Addon-Inhalte bewusst.

**Fragment vs. Manual — wann was?**

| Inhalt | Wo |
|---|---|
| Trigger-Anweisung *"wenn User X sagt → nutze Tool Y"* | Fragment (immer im Prompt) |
| Hard-Rule *"Before first call this session, `manual_read('Z')`"* | Fragment (Hook bleibt im Prompt) |
| Schema-Details, RRULE-Syntax, Farbpalette | Manual (on-demand) |
| Cross-Reference zwischen Tools | Manual |

Fragmente sind kompakt (≤50 Zeilen pro Engine): Trigger-Wortliste, Tool-Call-Pattern, Anti-Hand-Write-Warnung, Hook auf das Detail-Manual. Alles darüber gehört ins Manual.

**Pebble-Kontext** — Fragmente sehen denselben Render-Kontext wie der Engine-Default (`tier`, `provider`, `mode`, `profile`, `recipe`, `engine`, `lang`, `params`, `voiceMode`), können also tier-spezifisch verzweigen wenn nötig.

---

## 8. Anti-Patterns

Was im Prompt **nicht mehr** stehen soll, wenn die Konvention angewendet wird:

| Anti-Pattern | Statt dessen |
|---|---|
| 30 Zeilen Capability-Erklärung im Prompt | Hook + Manual |
| "Siehe das Manual zu X" (ohne Tool-Call-Syntax) | `manual_read('X')` |
| Manual-Liste ohne Trigger-Beschreibung | Eine Zeile pro Manual mit *wann zu laden* |
| Riesiges Monolith-Manual (>200 Zeilen) | Routing-Overview + Sub-Manuals |
| Hook fehlt für bekanntes Failure-Pattern | Negationsblock ("Never say 'I cannot' without checking") |
| Engine-spezifisches Manual ohne `audience:`-Marker | Manual-Header mit `audience: <engine>` (§3) |
| Manual-Doppelung (gleicher Inhalt unter zwei Namen) | Eine Quelle, Cross-Refs |
| Capability-Listen pro Engine duplizieren | Engine-Manual (einmal zentral) |
| Trigger-Anweisungen für Addon-Tools (`calendar_create`, `kanban_move`, …) im Core-Engine-Prompt | Addon-Fragment unter `prompts/<engine>/` im Addon-JAR (§7a) |

---

## 9. Migration bestehender Prompts

Bestehende Engine-Prompts (Arthur ~700 Zeilen, Eddie ~600 Zeilen) sind **nicht** in einem Schwung umzubauen. Iteratives Vorgehen:

1. **Identifizieren:** Welche Prompt-Sektionen sind >5 Zeilen Capability-Detail und in der Mehrheit der Turns irrelevant?
2. **Manual schreiben** unter `manuals/<topic>/<name>.md` (Konvention §3).
3. **Hook in den Prompt** einfügen nach §4. Alte Sektion **vollständig** ersetzen, nicht parallel halten.
4. **Recipe-Patch** falls neuer Topic-Pfad nötig (`manualPaths`).
5. **Anti-Pattern bekannt?** Negationsblock im Hook ergänzen.
6. **Ein Prompt pro PR.** Keine Sammel-Refactorings — Risiko, dass Behavior-Regressions sich überlagern.

**Validation:** Pro Migration einen End-to-End-Test in `qa/ai-test/` ergänzen, der den Manual-Pull verifiziert (Beispiel: `manual-pull-test` Skill in `repos/vance-kits/qa/`). Optional: ChatLog-Assertion *"`manual_read('name')` wurde aufgerufen"*.

---

## 10. Tool-Kontrakt

`manual_list()` und `manual_read(name)` sind die zwei Tools, über die das Pattern läuft. Implementierung:

- `vance-brain/.../tools/manual/ManualListTool.java` — listet Manuals aus `params.manualPaths` (Recipe + aktive Skills additive).
- `vance-brain/.../tools/manual/ManualReadTool.java` — lädt einzelnes Manual aus dem Cascade. Cascade berücksichtigt automatisch Classpath-Resources aus Addon-JARs (Spring `classpath*:`).
- `vance-brain/.../tools/manual/ManualPaths.java` — sammelt Pfade aus Recipe + Skill-Frontmatter.

**Tool-Beschreibung** (vom Modell gesehen, in `ManualListTool.java`):

> *"List the manuals available in this scope (see params.manualPaths). Read one with `manual_read(name)`. Consult these whenever the user …"*

Das ist die **Selbst-Dokumentation** des Tools — Modelle, die ein Tool-Inventory bekommen, lernen den Aufruf bereits hier. Der Prompt-Hook ist die **zusätzliche** Triage pro Topic.

---

## 11. Skalierungsgrenze — wann Manual-Hooks nicht mehr reichen

Das `manual_read('name')`-Pattern skaliert gut bis ~20 Manuals. Darüber wachsen die Prompt-Hooks linear mit der Capability-Zahl und die ursprünglichen drei Probleme (§1) kehren zurück — diesmal pro Hook statt pro Sektion.

**Eskalations-Pfad:** Ab ~30 Engine-Manuals plus den Skill-Manuals (also wenn die Discovery-Frage echt nicht-trivial ist) ergänzt das Discovery-Tool `how_do_i(intent)` das Pattern. Der Prompt bekommt **eine** Discovery-Zeile statt N Manual-Hooks; intern nutzt der `DiscoveryService` das Recipe `how-do-i` als Config-Profil und ruft `ChatModel` direkt auf (Jeltz-style Single-Shot mit Schema-Loop — kein Process-Spawn). Der vollständige Source-Catalog (Manuals + Skills + Tool-Descriptions) wird per Pebble-Variable `{{ sources }}` injiziert; Prompt-Caching macht das kosteneffektiv. Der LLM antwortet mit `{ loaded }`, `{ alternatives }` oder `{ hint }`.

Spec dazu: [how-do-i](how-do-i.md). Spec-Entscheidung 2026-05-26: in v1 läuft `how_do_i` **parallel** zu den Manual-Hooks — keine Prompt-Migration. Hot-Path-Topics mit Negations-Trap (z.B. `embed-*`) bleiben explizit gehookt, weil der Trap topic-spezifisch ist.

---

## 12. Status & nächste Schritte

Spec ist Stand 2026-05-26 verbindlich für **neue** Capabilities. Geplante Migrationen, iterativ:

| Schritt | Was | Status |
|---|---|---|
| M1 | UI-Embedding: 4 Manuals + Arthur-Prompt-Hook | erledigt 2026-05-26 |
| M2 | Eddie- und andere Engine-Prompts auf >5-Zeilen-Capability-Sektionen scannen | offen |
| M3 | Konvention in Pre-Commit oder Linter prüfen (Manuals >200 Zeilen warnen) | später |
| L1–L4 | `LightLlmService` als zentraler Single-Shot-Helper (siehe [light-llm-service](light-llm-service.md)) | erledigt 2026-05-26 — 18 Tests grün |
| D1–D5 | `how_do_i`-Tool implementieren (siehe [how-do-i §12](how-do-i.md#12-phased-rollout)) | erledigt 2026-05-26 — Unit-Tests + E2E (Gemini-2.5-flash) grün |
| D8 | Manual-Hooks im Prompt durch `how_do_i` ersetzen, soweit kein Negations-Trap nötig | offen (v2) |
| F1 | Addon-Prompt-Fragment-Mechanismus (`AddonPromptFragmentRegistry`, `{{ addonSections }}`, Arthur + Eddie verdrahtet) | erledigt 2026-06-05 |
| F2 | Calendar- und Kanban-Trigger-Blöcke aus `arthur-prompt.md` in `vance-addon-brain-{calendar,kanban}` ausgegliedert | erledigt 2026-06-05 |
| F3 | `SystemPromptComposer` als Spring-Service eingeführt — bündelt Renderer + Registry, `StructuredActionEngine` reicht ihn an Subclasses durch | erledigt 2026-06-05 |
| F4 | Composer-Verdrahtung für alle render-aktiven Engines: Ford, Zaphod (Synthese), Marvin (Worker + postAction), Hactar (Drafting + Framing), Slart/MarvinArchitect (compile-Validation) | erledigt 2026-06-05 |
