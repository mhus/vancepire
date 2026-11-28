# Prompt-Template-Migration — Pebble statt Small/Normal-Duplikate

> Ziel: die heutige Aufteilung `promptPrefix` + `promptPrefixSmall` (an
> Recipes wie an Markdown-Files) durch **eine** Pebble-templatisierte
> Variante mit Render-Kontext (`tier`, `model`, `provider`, `mode`,
> `profile`, `lang`, `params`) ersetzen.
>
> Begründung: Recipes brauchen kleine Anpassungen pro Modell/Family
> (Gemini-Flash hat andere Quirks als Claude-Haiku, OpenAI-`o4` braucht
> wieder anderes), aber komplette zweite Prompts zu pflegen lohnt
> nicht. Mit Conditions kann der Recipe-Author punktuell variieren,
> ohne den Hauptprompt zu duplizieren.
>
> Engine-Wahl: Pebble (Jinja2-nahe Syntax, ~150 KB, slf4j-Dep, sonst
> nichts; LLMs schreiben aus dem Training quasi-Jinja2 — Pebble parst
> 95% davon). Custom-Function `matching(regex)` füllt die
> verbleibende Lücke zu echtem Jinja2.

## 1. Bestand (vor Migration)

### Zwei parallele Prompt-Quellen

**A) Recipe-Strings im YAML.** Top-Level `promptPrefix` und
`promptPrefixSmall` werden in `RecipeLoader` (vance-brain/recipe/
RecipeLoader.java:156-174) geparst, in `ResolvedRecipe` (Felder
`promptPrefix`, `promptPrefixSmall`) geführt, in `RecipeResolver.apply`
(Zeile 168-172) jeweils mit `profileBlock.promptPrefixAppend`
verheiratet. Beide Varianten landen auf dem `ThinkProcessDocument`
als `promptOverride` / `promptOverrideSmall`.
`SystemPrompts.compose(process, default, modelSize)` (vance-brain/
thinkengine/SystemPrompts.java:44-58) wählt zur Laufzeit anhand
`ModelSize.SMALL` zwischen den beiden.

**B) Markdown-Files im Document-Cascade.** `prompts/<engine>-prompt.md`
und `prompts/<engine>-prompt-small.md` werden über
`EnginePromptResolver.resolveTiered` (vance-brain/thinkengine/
EnginePromptResolver.java:93-122) aufgelöst — `variantPath()` derived
den `-small`-Suffix automatisch. Plus `modeVariantPath()` für
`-exploring` / `-planning` / `-executing` (Arthur Plan-Mode) und
`resolveTieredForMode()` als Kombination.

### Profile-Cascade hat heute nur eine Variante

`profileBlock.promptPrefixAppend` ist ein einziger String, der auf
beide Recipe-Varianten gleich appended wird. Damit gibt es heute
**keinen** Weg, im foot-Profile etwas Small-spezifisches zu sagen —
ein leiser Bug-Vektor, der mit der Migration verschwindet.

### Asset-Inventar

**Recipe-YAMLs (13 Dateien)** in `vance-defaults/recipes/`:
`analyze`, `arthur`, `code-read`, `council-bmad-build`,
`council-three-perspectives`, `default`, `ford`, `marvin`,
`marvin-worker`, `quick-lookup`, `waterfall-feature`, `web-research`,
`zaphod`. Davon **nur `default.yaml`** mit beiden Varianten — der Rest
hat höchstens `promptPrefix`.

**Markdown-Prompts (12 Dateien)** in `vance-defaults/prompts/`:
- Size-Paare: `arthur-prompt(-small).md`, `eddie-prompt(-small).md`,
  `ford-prompt(-small).md` → 3 Paare zu mergen.
- Mode-Varianten: `arthur-prompt-{exploring,planning,executing}.md` →
  bleiben (Entscheidung E2 unten).
- Engine-spezifisch ohne Size: `marvin-aggregate.md`,
  `marvin-plan.md`, `zaphod-synthesis.md` → unangetastet.

**Java-Code:** `RecipeLoader`, `RecipeResolver`, `ResolvedRecipe`,
`AppliedRecipe`, `ProfileBlock`, `RecipeModeBlock`, `SystemPrompts`,
`EnginePromptResolver`, alle Engines (Arthur, Ford, Eddie, Marvin,
Zaphod, Vogon, Slartibartfast), `ThinkProcessDocument`,
`RecipeDescribeTool`, `InsightsAdminController`, `RecipeDraft`
(vance-api), `EffectiveRecipeDto` (vance-api).

**Slartibartfast** (`ProposingPhase` + `ValidatingPhase`) ist das
Sonderkapitel: er **schreibt selbst Recipes** via LLM und muss neu
trainiert werden auf die Pebble-Syntax.

### Pre-Migration-Check

`grep -rn '{{' vance-defaults/recipes/ vance-defaults/prompts/` →
keine Treffer. `grep -rn '{%'` → keine Treffer. Pebble-Syntax
kollidiert mit nichts Bestehendem; eine harte Migration ist möglich.

## 2. Bestätigte Entscheidungen

| ID | Frage | Entscheidung |
|----|-------|--------------|
| E1 | Profile-Append (`promptPrefixAppend`) auch templatisierbar? | **Ja.** Konsistente Render-Stelle; foot-Profile kann z.B. `{% if tier == "small" %}…{% endif %}` einsetzen. |
| E2 | Mode-Files (`-exploring`, `-planning`, `-executing`) zusammenfassen? | **Nein, lassen.** Plan-Mode-Prompts unterscheiden sich um 150-300 Zeilen — eine If/Else-Kette wäre 800-Zeilen-Monster. Mode-Suffix-Lookup bleibt. |
| E3 | Pre-Migration-Grep auf `{{` / `{%` durchgeführt? | **Ja, sauber.** Keine Konflikte. |
| E4 | DB-Migration für `promptOverrideSmall` auf laufenden Processes? | **Nein.** Keine Live-Daten. Feld auf `ThinkProcessDocument` ersatzlos raus, Mongo schreibt das Feld einfach nicht mehr; bestehende Documents tragen ein totes Feld, das nicht mehr gelesen wird. |
| E5 | Pebble-Cache-Invalidierung bei Recipe-Reload? | **Per-Recipe-Identifier in der Cache-Key-Composition.** Pebble cached compiled Templates über einen `name`-Schlüssel; der Loader nutzt `<source>:<recipeName>:<version-or-checksum>` als Schlüssel und wirft den Eintrag bei Reload weg. |

### Naming der Branching-Variable

Primary: **`tier`** — String `"small"` / `"large"`. Konsistent zu
`ModelSize.SMALL`/`LARGE`, forward-kompatibel auf 3+ Tiers,
symmetrisch zu `mode == "EXPLORING"`. Kein paralleler `isSmall`-Bool
(gäbe zwei Wege fürs gleiche Ergebnis).

## 3. Render-Context (was Templates sehen)

| Variable | Typ | Quelle | Beispiel |
|----------|-----|--------|---------|
| `tier` | String | `ModelCatalog.size(model)` lowercase | `"small"`, `"large"` |
| `model` | String | resolved-Modellname nach `AiModelResolver` | `"claude-sonnet-4-6"`, `"gemini-2.5-flash"` |
| `provider` | String | `ModelCatalog.provider(model)` lowercase | `"anthropic"`, `"google"`, `"openai"` |
| `mode` | String | `ThinkProcessDocument.processMode` (Name) | `"NORMAL"`, `"EXPLORING"`, `"PLANNING"`, `"EXECUTING"` |
| `profile` | String | Connection-Profile auf der Session | `"foot"`, `"web"`, `"default"` |
| `recipe` | String | Recipe-Name | `"default"`, `"arthur"` |
| `engine` | String | Engine-Name | `"arthur"`, `"ford"` |
| `lang` | String | `chat.language` aus Memory-Cascade (Phase 5+, optional bis Sprach-Settings landen) | `"de"`, `"en"` |
| `params` | Map | Gemergte Recipe-Params (read-only) | `params.maxIterations` etc. |

**Custom-Functions:**
- `matching(regex)` — Jinja2-Kompat-Wrapper. Pebble nutzt nativ
  `matches "regex"`; `matching("regex")` ist eine Function, die
  dieselbe Semantik liefert. Damit funktionieren beide Schreibweisen
  und LLM-generierte Templates müssen nicht geprüft werden.

**Convention für Templates:**
```jinja2
{% if tier == "small" %}…{% else %}…{% endif %}
{% if model matches "gemini-.*flash.*" %}…{% endif %}
{% if provider == "openai" and mode == "EXECUTING" %}…{% endif %}
```

## 4. Phasen-Plan

### Phase 1 — Pebble-Integration (0,5 Tag)

- `vance-brain/pom.xml`: Pebble-Dep (`io.pebbletemplates:pebble`,
  Version aus den letzten stabilen 3.2.x).
- Neue Klasse `de.mhus.vance.brain.prompt.PromptTemplateRenderer`:
  Wraps `PebbleEngine`, registriert `matching`-Function (regex), legt
  `LoaderCache` an, bietet API:
  ```java
  String render(String templateText, String cacheKey, Map<String,Object> ctx);
  String renderInline(String templateText, Map<String,Object> ctx); // no cache
  void compile(String templateText) throws TemplateSyntaxException; // validation
  void invalidate(String cacheKey);
  ```
- Helper `PromptContextBuilder`: `from(ThinkProcessDocument, ResolvedModel, ProcessMode, String connectionProfile)` baut die Context-Map.
- Tests: `PromptTemplateRendererTest` — Variable, If/Else, Regex via
  `matches`, Regex via `matching()`, Cache-Hit, Compile-Fehler.

### Phase 2 — Recipe-Schema vereinfachen (1 Tag)

- `ResolvedRecipe`: Feld `promptPrefixSmall` raus.
- `AppliedRecipe`: Feld `effectivePromptOverrideSmall` raus.
- `ProfileBlock`: `promptPrefixAppend` bleibt String; bei Render in
  `RecipeResolver.apply()` wird er **nicht mehr** appended, sondern
  als zweite Render-Stelle behandelt — siehe Phase 3.
- `RecipeLoader`:
  - `promptPrefixSmall`-Parsing raus.
  - `promptPrefix` (und `profileBlock.promptPrefixAppend`) wird beim
    Load via `renderer.compile()` validiert → Fehler reichen sauber
    durch wie bei YAML-Parse-Fehlern (fail-fast beim Boot, deutliche
    Diagnose im Log).
- `RecipeResolver.apply()`:
  - `effectivePromptOverrideSmall` raus.
  - `effectivePromptOverride` ist jetzt der unprozessierte
    Template-String (Render erfolgt später, weil Tier/Mode/Profile zur
    Spawn-Zeit teilweise noch unbekannt sind — Mode wechselt z.B.).
- `ThinkProcessDocument`: Feld `promptOverrideSmall` raus.
- `RecipeDraft` (vance-api): Feld `promptPrefixSmall` raus.
- `EffectiveRecipeDto` (vance-api): Feld raus.
- Spawn-Pfade (`ProcessCreateTool`, `ProcessCreateHandler`,
  `SessionBootstrapHandler`, `SessionChatBootstrapper`): `Small`-Felder
  raus.

### Phase 3 — SystemPrompts + EnginePromptResolver umbauen (0,5 Tag)

- `SystemPrompts.compose(...)`:
  - Signatur: `compose(ThinkProcessDocument process, String engineDefaultRendered, PromptRenderContext ctx, PromptTemplateRenderer renderer)`.
  - Pickt ein einziges `process.getPromptOverride()` (kein Small-Branch).
  - Rendert Override **plus** Profile-Append-Template (siehe E1 — beide
    werden separat gerendert und mit dem bisherigen `\n\n`-Separator
    konkateniert; Reihenfolge: `promptPrefix` zuerst, dann
    `promptPrefixAppend`).
  - PromptMode-Logik (`OVERWRITE` / `APPEND`) bleibt wie heute, nur
    auf einer Variante statt zwei.
  - Convenience-Overload mit hartcodiertem LARGE entfällt — Aufrufer
    gibt jetzt immer einen Context.
- `EnginePromptResolver`:
  - `variantPath(basePath, ModelSize)` raus.
  - `resolveTiered(...)` und `resolveTieredForMode(...)` werden zu
    `resolve(...)` und `resolveForMode(...)` — kein Size-Suffix-Lookup
    mehr, dafür Render mit Context am Ende.
  - `modeVariantPath()` bleibt (Mode-Files bleiben getrennt — E2).
  - Resolution-Order pro Aufruf:
    1. Mode-Suffix-Variante via `modeVariantPath` (wenn Mode != NORMAL)
    2. Base-Pfad
    3. `javaFallback`
  - Geladenes Markdown wird durch `renderer.render()` geschickt mit
    dem PromptRenderContext der aktuellen Turn.

### Phase 4 — Engine-Aufrufstellen (0,5 Tag)

- `ArthurEngine`, `Ford`, `EddieEngine`, `MarvinEngine`,
  `ZaphodEngine`: jeweils 5-15 Zeilen — `compose`/`resolveTiered`-
  Aufrufe gegen die neue API tauschen, Context aus dem Engine-Setup
  bauen (`buildPromptContext()`-Helper im jeweiligen Engine bei
  Bedarf).
- `Vogon` und `Slartibartfast`: prüfen ob betroffen (Slartibartfast
  ist Phase 6).

### Phase 5 — YAML + Markdown-Migration (1 Tag)

- `default.yaml`: einzige Recipe mit beiden Varianten →
  `promptPrefixSmall` raus, `promptPrefix` wird zu Pebble-Template mit
  `{% if tier == "small" %}…{% else %}…{% endif %}`. Geltende Inhalte
  beider heutiger Varianten 1:1 übernommen, nur eingeklammert.
- 12 weitere Recipes: nichts zu mergen, aber visueller Sweep, dass
  keine zufälligen `{` / `}`-Sequenzen Pebble-Probleme machen.
- 3 Markdown-Paare mergen: `arthur-prompt.md`, `eddie-prompt.md`,
  `ford-prompt.md` bekommen je einen `{% if tier == "small" %}`-Block;
  die `*-small.md`-Files werden gelöscht.
- Mode-Files unverändert.
- `marvin-aggregate.md`, `marvin-plan.md`, `zaphod-synthesis.md` —
  rein als Pebble-Templates registriert, Inhalt unverändert.

### Phase 6 — Slartibartfast (1 Tag)

- `ProposingPhase`: das LLM-Proposing-Prompt um eine Erklärung der
  Pebble-Syntax und der Render-Variablen ergänzen — was es darf
  (`{% if tier == "small" %}`, `{{ params.foo }}`), was nicht
  (Loops, Includes — bewusst nicht erlaubt für Recipe-Templates).
- `ValidatingPhase`: für jedes vom LLM erzeugte `promptPrefix` einmal
  `renderer.compile()` aufrufen; Syntax-Errors als
  `ValidationFailure(MARVIN_RECIPE_PROMPT_PREFIX_INVALID)` zurück.
  Keine Render-Validation hier (Context ist erst zur Spawn-Zeit
  vollständig).
- Tests: `ValidatingPhaseTest` Cases für gültiges Template, Pebble-
  Syntax-Error, Template ohne Conditions (Klartext).

### Phase 7 — Tests + DTOs (0,5 Tag)

- `RecipeResolverTest`: `Small`-Cases raus, neue Cases für Render-
  Pfad — Recipe mit If/Else, Recipe mit `matching`-Function, Recipe
  mit `params.foo`-Zugriff.
- `RecipeResolverModeFilterTest`: keine Änderung erwartet (Mode-
  Filter-Logik unberührt).
- `ValidatingPhaseTest`: siehe Phase 6.
- `ProposingPhaseTest` (falls existent): synthetische LLM-Outputs mit
  Pebble-Templates füttern.
- `PromptTemplateRendererTest`: aus Phase 1 (sollte vorhanden sein).
- DTOs in `vance-api` werden vom TS-Generator beim nächsten
  `wb build face` automatisch nachgezogen — kein manueller Eingriff
  in `client/`.

### Phase 8 — Spec + Doku (0,5 Tag)

- `specification/public/recipes.md` §5.x: `promptPrefixSmall` raus, Pebble-
  Syntax-Block, verfügbare Variablen-Tabelle (Spiegelung von §3 oben),
  Liste der erlaubten Sprach-Features (kein Loop, kein Include).
- `specification/public/think-engines.md`: Prompt-Resolution-Kapitel
  überarbeiten — neue Resolution-Order, Mode-Files bleiben.
- `CLAUDE.md`: §"Recipes — User-Facing Worker-Configuration"-Block
  aktualisieren (kein `promptPrefixSmall` mehr erwähnen).
- README falls vorhanden für die Änderung.

## 5. Risiken & Mitigation

| Risiko | Mitigation |
|--------|-----------|
| Bestehende `ThinkProcessDocument`s in Mongo haben `promptOverrideSmall` | Auf Dev-Branch egal — Feld wird ignoriert beim Read, neu nicht mehr geschrieben (E4). |
| Slartibartfast-LLM produziert ungültige Pebble-Syntax | `ValidatingPhase` kompiliert das Template; Syntax-Error führt zu sauberem Validation-Fail mit Re-Try. |
| Recipe-Author in Tenant-DB erstellt fehlerhaftes Template | `RecipeLoader` failt fail-fast beim Boot mit klarer Diagnose; Tenant-Recipes werden beim Create/Update ebenfalls compile-validiert (zusätzlicher Hook in `RecipeService`). |
| Pebble-Cache cached eine Recipe nach Edit weiter | Cache-Key enthält `<source>:<recipeName>:<checksum>`; Loader invalidiert beim Reload (E5). |
| `{% raw %}` / Escape-Bedarf, falls Prompt-Text zufällig Pebble-Syntax enthält | In den heute existierenden Files keine Treffer (E3); falls künftig nötig, `{% raw %}…{% endraw %}` ist Pebble-Standard. |
| Ein Engine vergisst, den Renderer aufzurufen | Erkennbar dadurch, dass `{% if`-Strings unaufgelöst im LLM-Prompt landen — Smoke-Test reicht. |

## 6. Roll-back-Strategie

Migration ist als ein Feature-Branch implementierbar. Roll-back =
Branch verwerfen. Recipe-YAMLs sind im Git, Mongo-Tenant-Recipes
haben keine Live-Daten. Markdown-Files genauso. Kein Mongo-Schema-
Migration nötig.

## 7. Aufwand

| Phase | Aufwand |
|-------|---------|
| 1. Pebble-Integration | 0,5 Tag |
| 2. Recipe-Schema | 1 Tag |
| 3. SystemPrompts + EnginePromptResolver | 0,5 Tag |
| 4. Engine-Aufrufstellen | 0,5 Tag |
| 5. YAML + Markdown-Migration | 1 Tag |
| 6. Slartibartfast | 1 Tag |
| 7. Tests + DTOs | 0,5 Tag |
| 8. Spec + Doku | 0,5 Tag |
| **Σ** | **~5,5 Tage** |

Realistisch eher 6-7 Tage durch Slartibartfast-Iterationen und einen
manuellen Smoke-Test pro Engine.
