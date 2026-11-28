# Vancetope — `how_do_i` Discovery-Tool

> Ein Discovery-Tool, mit dem Engines bei Unsicherheit über die richtige Vorgehensweise eine natürlichsprachliche Intent-Beschreibung an einen internen `DiscoveryService` geben. Der Service nutzt ein Recipe (`how-do-i`) als Config-Layer (Modell-Alias + Pebble-Template), ruft das LLM **direkt** auf (kein Process-Spawn) und übergibt den vollen Source-Catalog (alle Engine-Manuals + Skills + Tool-Descriptions) per Pebble-Variable `{{ sources }}`.
>
> Zweck: Prompt-Skalierung. Statt für jede neue Capability einen Manual-Hook im Engine-Prompt zu erwähnen, bekommt der Prompt **eine einzige** Discovery-Zeile — O(1) im Prompt-Footprint, egal wie viele Manuals/Skills/Tools existieren.
>
> Siehe auch: [prompts-and-manuals](prompts-and-manuals.md) | [skills](skills.md) | [recipes](recipes.md) | [prompt-caching](prompt-caching.md) | [jeltz-engine](jeltz-engine.md)

---

## 1. Zweck & Abgrenzung

**Problem.** Mit jeder neuen Capability wächst der Engine-Prompt um einen Manual-Hook. Bei 15 Manuals geht das. Bei 50+ kollabiert das Pattern an drei Stellen: Token-Kosten pro Turn (linear), Attention-Verdünnung im LLM, Wartbarkeit (Drift zwischen Prompt-Hooks und tatsächlichen Manuals).

**Lösung.** Ein Tool, das vom Caller-LLM aufgerufen wird, wenn es nicht sicher ist wie es etwas tun soll. Das Tool ruft intern einen `DiscoveryService` auf, der das Recipe `how-do-i` als Config-Layer (Modell, Pebble-Template) nutzt und das LLM **direkt** aufruft (Jeltz-style Single-Shot-Call mit Schema-Validation-Loop — **kein** Process-Spawn, **kein** Lane-Lock). Der Worker-LLM sieht den vollen Source-Catalog im Prompt (per `{{ sources }}`) und antwortet mit dem passenden Treffer in einem von drei JSON-Shapes. Caller-Prompt enthält nur **eine** Zeile dazu (plus den Negations-Trap aus [prompts-and-manuals §4](prompts-and-manuals.md#regel-3-anti-pattern--negation-explizit-abfangen)).

**Was es nicht ist:**
- Kein Ersatz für `manual_read('name')` — diese Tools bleiben primitive für direkten Lookup, wenn der Manual-Name schon bekannt ist.
- Kein RAG-Endpoint für Projekt-Documents — siehe [rag](rag.md). Discovery ist für **Capability-Wissen**, nicht für Nutzerinhalt.
- Kein Recipe-Selector für `DELEGATE`-Entscheidungen — Recipe-Auswahl bleibt im Engine-Code (`RecipeResolver`). Recipes sind in v1 **nicht** indexiert.

### 1a. `DISCOVER`-Action vs. `how_do_i`-Tool (zwei Eintrittspunkte, ein Backend)

Discovery hat heute **zwei Eintrittspunkte**, beide laufen auf denselben `DiscoveryService`:

| Eintrittspunkt | Wann | Wo definiert |
|---|---|---|
| `DISCOVER`-Action (`type: "DISCOVER"`, `intent: …`) | **User nennt einen Begriff den die Engine nicht kennt** — Vancetope-Jargon, Kit-Feature, erfundenes Wort, mehrdeutige Metapher. Top-Level-Entscheidung: „bevor ich überhaupt eine Antwort baue, muss ich nachschauen". | `ArthurActionSchema.TYPE_DISCOVER` / `EddieActionSchema.TYPE_DISCOVER` |
| `how_do_i`-Tool | **Engine kennt den Begriff, aber will ein Detail validieren** — z.B. vor dem ersten Fence-Block die Fence-Syntax checken, oder vor `doc_write` das Schema des Kinds bestätigen. Mid-Turn-Tool-Call, kein eigener Action-Type. | `tools/discovery/HowDoITool.java` |

**Engine-Lifecycle für DISCOVER (continuing action):** LLM emittiert `arthur_action(type=DISCOVER, intent=…)`; Engine ruft `DiscoveryService.discover(intent)` synchron, formatiert das Result als JSON (gleiche Shape wie `how_do_i`: `loaded` / `alternatives` / `hint`), reicht es als Tool-Result an den Action-Loop zurück. Nächste Iteration sieht das Result und wählt die echte Action (ANSWER / DELEGATE / ASK_USER / …).

**Warum zwei Pfade?** Strukturelle Trennung im Modell-Prompt. Die `DISCOVER`-Action zwingt das LLM, „weiss ich das oder nicht?" als **erste** Frage zu beantworten, bevor es überhaupt zur Tool-Pick-Phase kommt. Das Tool bleibt für In-Flight-Verfeinerung. Benchmark `HowDoIReflexBenchmark` validiert: 1/5 → 4/5 nach der Einführung von DISCOVER.

---

## 2. API

```
Tool: how_do_i

Parameters:
  intent  string, required. One-sentence description of what you
                            want to do, in natural language.
                            Example: "show the user a picture from
                            a web search result". Max 500 chars.

Returns (parsed from the DiscoveryService's structured LLM reply):
  {
    intent: "show the user a picture from a web search result",
    loaded: {                                      // confident match
      type: "manual" | "skill" | "tool",
      name: "embed-images",
      source: "engine" | "skill-bundled" | "project" | "user",
      summary: "How to show a picture in chat.",
      content: "<full manual body>"               // type:manual only,
                                                  // server-side loaded
    } | null,
    alternatives: [                                // ambiguous
      { type: "manual", name: "embed-overview",
        source: "engine",
        summary: "Routing index for embedding visual content",
        score: 0.71 }
    ],
    hint: null   // or "no match — be more specific" when nothing fits
  }

  Two-stage server-side contract:
  - LLM picks a pointer (`type` + `name` + optional `summary`).
  - DiscoveryService validates the name against the catalog and,
    for `loaded` + `type:manual`, loads `manuals/<name>.md` via the
    document cascade and inlines the body as `loaded.content`.
  - Hallucinated names (or names that resolve in the catalog but
    fail to load from disk) trigger a retry — up to 3 attempts —
    with a correction note that lists the bad picks. After the
    budget is exhausted the response degrades to a `hint`.

  Alternatives carry name + summary only; the caller picks one and
  calls `manual_read('<name>')` itself.

Errors:
  CatalogUnavailable      — Source-catalog snapshot not yet built
                            (early boot). Caller retry or fall back
                            to manual_list/manual_read.
  LlmCallFailed           — Underlying LLM call errored (provider 5xx,
                            quota exhausted, etc.). Surface the
                            provider's error message.
  SchemaValidationFailed  — LLM reply did not match the expected JSON
                            shape after maxAttempts retries.
  InvalidIntent           — Intent is empty or longer than 500 chars.
```

---

## 3. Sources of Truth — was in den Catalog kommt (v1)

Drei Quellen, alle pre-computebar pro Tenant:

| Quelle | Was kommt in den Catalog | Update-Trigger |
|---|---|---|
| **Engine-Manuals** (`vance-defaults/manuals/*.md` + Sub-Folder) | **Summary-Card**: H1-Title + Front-Matter-`triggers` + Front-Matter-`summary` (Fallback: erster Absatz nach H1, gekürzt auf ~400 Zeichen) | Spring-Boot-Start (idempotent via Content-Hash); Document-Save-Hook für Tenant-/Project-Overrides |
| **Skill-Definitionen** (`SKILL.md` aus Kits) | `title` + `description` + `triggers.keywords` + `promptExtension` (gekürzt auf ~150 Zeichen) | Kit-Install/Update |
| **Tool-Descriptions** (`@Component`-Tools) | `name()` + `description()` aus Java-Code | Spring-Boot-Start |

**Manual-Header-Konvention** (optional, kein YAML — siehe [prompts-and-manuals §3](prompts-and-manuals.md#3-manual-anatomie)):

```markdown
---
triggers: image, picture, screenshot, Bild
summary: How to show a picture in chat.
requires-tools: image_generate, doc_write
---
# Embedding — Images

<full body — only shown by manual_read, not in the catalog>
```

- `triggers` ist eine komma-getrennte Schlüsselwort-Liste, mehrsprachig wo sinnvoll. Hilft dem Discovery-LLM, den Manual über Schlüsselwort-Match zu finden.
- `summary` ist eine einzeilige Beschreibung, die im Catalog als Description-Block landet. Fehlt sie, fällt der Builder auf den ersten Prosa-Absatz nach der H1 zurück (gekürzt auf ~400 Zeichen).
- **`requires-tools`** ist eine komma-getrennte Tool-Namens-Liste. Wenn gesetzt, blendet der `DiscoveryService` das Manual aus dem Catalog aus, sobald **eines** der Tools nicht im Engine-Allow-Set des aufrufenden Workers ist — der LLM sieht dann nur Manuals deren Voraussetzungen er auch tatsächlich erfüllen kann. Fehlend = keine Bedingung. Implementierung: `CatalogFilter.filter(snapshot, allowedTools)` im 5-arg `discover(intent, tenantId, projectId, processId, allowedTools)`-Pfad; der 4-arg-Pfad bleibt unverändert (kein Filter).
- Manuals ohne Header funktionieren weiter — nur Title + First-Paragraph landen im Catalog. Header ist additive Anreicherung, keine Pflicht.

**Allow-Set-Filter für Tools:** Tool-Einträge im Catalog werden im 5-arg `discover`-Pfad ebenfalls gegen die Allow-Set gefiltert. Jeder Tool-Eintrag "fordert" trivial sich selbst — wenn der Tool-Name nicht im Allow-Set ist, fliegt der Eintrag aus dem an den LLM gereichten Catalog. So schlägt `how_do_i` nie einen Tool vor, den der aufrufende Worker nicht aufrufen kann. Skill-Einträge bleiben immer drin (eigene Aktivierungs-Mechanik).

**Was v1 NICHT indexiert (bewusst):**

- Recipes — Auswahl bleibt programmatisch (`RecipeResolver`). Wäre Doppelpfad.
- RAG-Documents (Projekt-Inhalt) — anderes Subsystem mit anderer Cache-Semantik.
- Memory-Learnings — existiert noch nicht produktiv.
- Workflow-Snippets (Vogon-Strategies etc.) — kommt in v2 wenn der Bestand wächst.

**Catalog-Format** (Markdown, vom Worker konsumierbar):

```markdown
## Manuals

### embed-overview

**Title:** Embedding — Overview
**Triggers:** embed, embedding, einbetten, render, show, surface, …
**Summary:** Routing index for showing visual / structured content.

### embed-images

**Title:** Embedding — Images
**Triggers:** image, picture, photo, screenshot, Bild, Foto, …
**Summary:** How to show a picture in chat — external URLs, project
Documents, or image_search results.

…

## Skills

Skills landen als Karten (Name, Title, Description, Trigger-Keywords) im Katalog und passieren den `CatalogFilter` immer. **Ergänzung:** Skills mit effektiver Stufe `agent` (Modus `agent` und vom Prozess-Recipe als relevant ausgewählt) werden zusätzlich als Karte in die „Available skills"-Sektion des Turn-Kontexts injiziert ([skills](skills.md) §4g) — der Agent findet sie dann ohne `how_do_i`-Roundtrip. Discovery bleibt die Fläche für alles, was nicht in der Liste steht: `manual`/`trigger`-Skills, Details zu Argumenten und Reference-Docs.

**`hidden`-Skills werden gerankt, nicht gefiltert.** Ist eine Skill auf dem aufrufenden Prozess `hidden` (Modus `hidden`, oder vom Recipe per `relevantSkills` nicht ausgewählt), verschiebt `DiscoveryService` ihre Karte **pro Aufruf** in eine Schluss-Sektion „Hidden skills (not meaningful in this context — pick one only when the intent asks for it explicitly)“ hinter alles andere (`CatalogFilter.demoteEntries`, Namen aus `SkillLevelResolver.hiddenSkillNames(processId)`). Eine bewusste Frage findet sie also weiterhin; der gecachte Katalog bleibt prozess-unabhängig. Ohne `processId` oder bei einem Fehler bleibt der Katalog unverändert.

### synthesis
**Triggers:** synthesis, synthese, aggregate, zusammenführen, …

The user has gathered material — sources, notes, quotes, data —
and needs to turn it into one coherent thing. …

…

## Tools

### web_search
Search the web for information about a topic. Returns titles,
URLs, and snippets. …

### doc_link
Build a Markdown link to a Document. Resolves path, kind, project. …

…
```

Der Worker bekommt diesen Block als `{{ sources }}` per Pebble in den Prompt — siehe §4.

---

## 4. Backend — DiscoveryService auf LightLlmService

Kein Process-Spawn. Discovery ist der **erste Konsument** des zentralen [`LightLlmService`](light-llm-service.md) — ein Recipe-Config-driven Single-Shot-Caller mit Jeltz-style Schema-Loop. Der `DiscoveryService` wird dadurch ein dünner Wrapper.

**Pfad pro Aufruf:**

```
how_do_i(intent)
  → DiscoveryService.discover(intent, ctx)
       1. load catalog snapshot for tenant (cached, hash-invalidated)
       2. lightLlm.callForJson(LightLlmRequest{
            recipeName:  "how-do-i",
            userPrompt:  intent,
            pebbleVars:  { intent, sources },
            schema:      DISCOVERY_SCHEMA,
            ctx:         ctx
          })
       3. cross-check returned `name` against catalog (anti-hallucination)
       4. return structured result
```

Der `LightLlmService` übernimmt: Recipe-Resolve, Pebble-Render, ChatModel-Build mit Fallbacks, Schema-Loop. `DiscoveryService` bringt **nur** das, was Discovery-spezifisch ist: Catalog-Rendering und Name-Cross-Check gegen Halluzinationen.

**Recipe `how-do-i.yaml`:**

```yaml
title: How Do I — Discovery
description: |
  Configuration profile for the DiscoveryService. Defines the model
  alias, prompt template, and schema retry budget. Not spawned as a
  worker — the service calls ChatModel directly with these settings.
engine: jeltz                    # documentary only — not actually spawned;
                                  # signals "single-shot schema-validated call"
params:
  model: default:fast
  maxAttempts: 3                  # schema-retry budget
promptPrefix: |
  You are the Discovery component of Vancetope. The caller's LLM has an
  intent it needs to resolve — point it to the right capability
  (manual, skill, or tool) from the catalog below.

  Available capabilities:

  {{ sources }}

  Caller's intent (verbatim):

  > {{ intent }}

  Respond with **one** of these JSON shapes:

  - When you're confident about a single match (the catalog
    contains a clear best fit):

    {
      "loaded": {
        "type": "manual",
        "name": "embed-images",
        "source": "engine",
        "content": "<full content of that capability — copy verbatim from the catalog above>"
      }
    }

  - When two or three could fit and the caller should decide:

    {
      "alternatives": [
        { "type": "manual", "name": "embed-overview", "source": "engine",
          "summary": "Routing index for embedding visual content", "score": 0.7 },
        { "type": "tool", "name": "image_search", "source": "engine",
          "summary": "Search the web for images …", "score": 0.6 }
      ]
    }

  - When nothing in the catalog matches:

    {
      "hint": "no match — describe more concretely, or call manual_list"
    }

  Rules:
  - Do not invent capability names not in the catalog.
  - Prefer the manual that directly addresses the intent over a
    related tool or skill.
  - Scores are your subjective confidence (0–1). Be honest.
  - Respond with exactly one JSON object. No prose, no markdown
    fences, no commentary outside the JSON.
```

**Service-Sketch (Java):**

```java
@Service
@RequiredArgsConstructor
public class DiscoveryService {
    private final SourceCatalogService catalogService;
    private final LightLlmService lightLlm;

    public Map<String, Object> discover(String intent, ToolInvocationContext ctx) {
        String catalog = catalogService.renderForTenant(ctx.tenantId());

        Map<String, Object> raw = lightLlm.callForJson(
            LightLlmRequest.builder()
                .recipeName("how-do-i")
                .userPrompt(intent)
                .pebbleVars(Map.of("intent", intent, "sources", catalog))
                .schema(DISCOVERY_SCHEMA)
                .ctx(ctx)
                .build());

        return crossCheckAgainstCatalog(raw, catalog);
    }
}
```

Alles, was nicht Discovery-spezifisch ist, steckt im `LightLlmService` — Details siehe [light-llm-service](light-llm-service.md).

**Engine-Feld im Recipe** ist nur dokumentarisch — der Service spawnt nichts. Wir setzen `engine: jeltz` als Signal *"single-shot, schema-validated call"*; das Feld könnte ebenso `engine: discovery-service` heißen. Wichtig ist nur, dass das Recipe nicht versehentlich vom Standard-Spawn-Pfad gepickt wird (dafür wird das Recipe ohnehin **nicht** im public Recipe-Catalog gelistet, sondern als internes Config-Profil markiert — Detail in §9).

**Pebble-Render-Kontext.** Der `PromptTemplateRenderer` (siehe `recipes.md` §5) bekommt **zwei** zusätzliche Variablen für diesen Pfad:

- `intent` — der unveränderte Intent-String des Callers.
- `sources` — der gerenderte Catalog-Markdown-Block.

Die übrigen Standard-Render-Variablen (`tier`/`model`/`provider`/`mode`/…) bleiben verfügbar.

---

## 5. Return-Mode

Das LLM antwortet mit **einer der drei JSON-Formen** (siehe Recipe-Prompt). `DiscoveryService` parst, validiert gegen `DISCOVERY_SCHEMA`, prüft Capability-Namen gegen den Catalog und — bei `loaded` + `type: manual` — lädt den Manual-Body serverseitig nach. Endzustände:

| LLM-Output | Server-Verhalten | Tool-Response (Caller sieht) |
|---|---|---|
| `{ "loaded": { name, type:manual, summary } }` mit gültigem Namen | `documentService.lookupCascade("manuals/<name>.md")` → Body in `loaded.content` | `{ loaded: { …, content: "<body>" }, alternatives: [], hint: null }` |
| `{ "loaded": { name, type:skill\|tool } }` | Kein Auto-Load (keine on-disk Body), Pointer durchgereicht | `{ loaded: { name, type, summary }, alternatives: [], hint: null }` |
| `{ "alternatives": [ … ] }` | Unbekannte Namen verworfen, Rest durchgereicht | `{ loaded: null, alternatives: […], hint: null }` |
| `{ "hint": "…" }` | Direkt durchgereicht | `{ loaded: null, alternatives: [], hint: "…" }` |
| `loaded.name` nicht im Catalog **oder** Cascade-Lookup leer | **Retry** — neuer LLM-Call mit Correction-Variable (`{{ correction }}`) bis `MAX_DISCOVERY_ATTEMPTS = 3` | nach erschöpften Versuchen: `{ hint: "Discovery couldn't resolve a usable manual after 3 attempts. Bad picks: …" }` |

Caller verarbeitet:
- `loaded` mit `content` (type:manual) → **direkt nutzen**, kein weiterer Tool-Call. Backend hat den Body schon geladen.
- `loaded` ohne `content` (type:skill/tool) → die jeweilige skill/tool-API nutzen.
- `alternatives` → eines auswählen (per `summary`/`score`), dann `manual_read(name)` für den Body.
- `hint` gesetzt → Intent anpassen oder `manual_list()` als Last-Resort-Enumeration.

**Warum trotz Summary-Card-Catalog Volltext inline?** Saubere Trennung: der **LLM** sieht nur Summary-Cards (Catalog bleibt klein, Token-Effizient, ~5 KB), der **Server-Code** lädt den Body aus der gleichen Document-Cascade die der Catalog summarisiert hat. Damit:

- Catalog skaliert (LLM sieht O(KB) statt O(MB) bei 100+ Manuals).
- Kein Halluzinations-Risiko beim Body — Server-Pfad ist deterministisch, kein LLM-Token-Generierung des Inhalts.
- Happy-Path bleibt 1 Tool-Call (`how_do_i` → fertig).
- Anti-Hallucination-Retry-Schleife sichert die ID-Selektion gegen LLM-Erfindung von Namen ab.

**Konfidenz-Heuristik** liegt im LLM, nicht in einer Score-Tabelle. Vorteil: kontext-sensitiv (z.B. wenn das Manual den Intent direkt addressiert, ist die Confidence höher als bei einem entfernten Match).

---

## 6. Source-Catalog — Storage & Lifecycle

**v1 (aktueller Stand): In-Memory-Cache.** `SourceCatalogService` hält pro `(tenantId, projectId)`-Schlüssel ein `CatalogSnapshot` in einer prozesslokalen `ConcurrentHashMap`. Lazy gebaut beim ersten `renderForTenant`-Aufruf, bleibt warm bis `invalidate(tenantId)` oder `invalidateAll()`. Reicht für Single-Pod-Deployments.

```java
public record CatalogSnapshot(String markdown, String contentHash) {}
```

**Build-Verhalten:**

| Trigger | Aktion |
|---|---|
| Erster Aufruf pro Tenant/Projekt | `SourceCatalogBuilder.build(tenantId, projectId)` rendert Manuals (via `DocumentService.listByPrefixCascade("manuals/")`) + Skills (via `SkillResolver.listAvailable`) + Tools (alle Spring-`@Component` Tool-Beans, nur `primary()`). Alphabetisch sortiert → stabiler Hash. |
| Folgeaufruf | Cache-Hit, kein Re-Build. |
| Manuelle Invalidierung | `invalidate(tenantId)` per Code-Aufruf — Document-Save-Hook ist noch nicht verdrahtet. |

**v2 (geplant): Mongo-Persistierung.** Wenn Vancetope multi-pod läuft, ergänzt sich die Lokal-Cache-Schicht um eine `DiscoveryCatalogDocument`-Mongo-Collection als shared source of truth:

```java
@Document("discovery_catalog")
class DiscoveryCatalogDocument {
    @Id String tenantId;
    String markdown;
    String contentHash;
    Map<String, String> sourceHashes;
    Instant updatedAt;
}
```

Plus Document-Save-Hook auf `manuals/`-Cascade und Kit-Install-Events für automatische Invalidierung.

**Snapshot-Größe:** Pro Tenant je nach Inhalt ~5–15 KB Markdown. Bei 200 Manuals + 50 Skills + 100 Tools wäre der Snapshot ~50 KB — immer noch unkritisch für Mongo und für Prompt-Caching.

---

## 7. Prompt-Konvention im Caller-Prompt

Das Tool lebt **parallel** zu `manual_read`/`manual_list`. Keine Migration der bestehenden Hooks in v1 (Spec-Entscheidung 2026-05-26).

Empfohlene Hook-Zeile im Engine-Prompt — **eine** kompakte Sektion:

```markdown
## When you're not sure how to do something

Before saying "I cannot X" or guessing — ask the system:

  how_do_i('<one-sentence description of what you want to do>')

The tool returns one of three shapes:
- `loaded` — confident single match. For `type:manual` the body is
  **already inlined** as `loaded.content` (server-side load). Use
  the content directly; no follow-up `manual_read` needed.
- `alternatives` — ranked candidates (`name` + `summary` + `score`).
  Pick one and call `manual_read('<name>')` for the body.
- `hint` — no match; refine the intent.

**Never claim something is impossible** without calling
`how_do_i` first. The system often knows more than your training
data does.
```

Hooks für **Hot-Path-Topics** mit bekanntem Failure-Mode (z.B. `embed-*`) **bleiben** zusätzlich im Prompt — Begründung: der Negations-Trap (*"Never say 'I cannot show images' without …"*) ist topic-spezifisch und nicht durch generisches `how_do_i` ersetzbar.

---

## 8. Failure-Modes

| Situation | Verhalten |
|---|---|
| Intent leer / >500 Zeichen | `InvalidIntent` |
| Catalog-Snapshot noch nicht ready (Boot läuft) | `CatalogUnavailable`, Tool-Description rät zu Retry-in-30s oder `manual_list` als Fallback |
| LLM-Call schlägt fehl (Provider 5xx, Timeout, Quota) | `LlmCallFailed` mit Provider-Begründung; Standard-Resilient-Layer (Fallback-Models aus Recipe) greifen vorher |
| LLM antwortet nicht-parseable (kein gültiges JSON) | Schema-Validator-Loop: Correction-Message angehängt, Retry bis `maxAttempts`. Bei wiederholtem Fail: `SchemaValidationFailed` |
| LLM erfindet Capability-Namen | `DiscoveryService` cross-checked den zurückgegebenen `name` gegen den Catalog. Bei Mismatch wird eine neue LLM-Iteration mit `{{ correction }}`-Pebble-Variable gefahren, die die bisherigen Fehlversuche nennt — bis `MAX_DISCOVERY_ATTEMPTS = 3`. Danach `hint` mit Liste der Fehlversuche. |
| `loaded.name` ist im Catalog-Header, aber `manuals/<name>.md` lässt sich nicht laden (Catalog/Filesystem-Drift) | gleiche Retry-Schleife wie bei Halluzination — der Name landet im `badPicks`-Buffer, nächste Iteration bekommt die Correction. |
| LLM liefert dennoch ein `content`-Feld | wird vom `DiscoveryService` ignoriert. `content` wird ausschließlich server-seitig vom `documentService.lookupCascade` befüllt. |

**Trust-Signal:** der Tool-Response enthält `source` (engine/tenant/project) — der Caller kann erkennen, woher die Information kommt.

---

## 9. Settings

**v1 (aktueller Stand):** Discovery-spezifische Settings sind bewusst minimal — Recipe-Name + Schema-Retry werden über die `LightLlmService`-Cascade `lightllm.*` kontrolliert; ein Tenant-Override des Discovery-Recipes ist heute über die Document-Cascade (`_vance/recipes/how-do-i.yaml`) möglich, nicht über ein eigenes Setting.

- `DiscoveryService.DEFAULT_RECIPE_NAME = "how-do-i"` (hardcoded Konstante).
- Schema-Retry läuft über `LightLlmRequest.maxAttempts` (3) bzw. `lightllm.maxAttempts.default`.
- Master-Switch ist der globale `lightllm.enabled`.

**v2 (geplant): eigener `discovery.*`-Namespace,** Cascade Project → Tenant → System-Default:

| Key | Typ | Default | Status | Bedeutung |
|---|---|---|---|---|
| `discovery.enabled` | bool | true | v2 | Discovery-spezifischer Switch (zusätzlich zu `lightllm.enabled`) |
| `discovery.recipe` | string | `how-do-i` | v2 | Tenant-Override des Recipe-Namens (heute über Document-Cascade) |
| `discovery.catalog.maxBytes` | int | 60_000 | v2 | Hard-Limit für Catalog-Größe — Kürzungs-Heuristik wenn überschritten |
| `discovery.maxAttempts` | int | 3 | v2 | Discovery-spezifischer Override über `lightllm`-Defaults |

Das Recipe `how-do-i` ist als **internes Config-Profil** mit `internal: true` markiert. Damit wird es nicht im public Recipe-Catalog des Selectors aufgeführt und kann nicht versehentlich via `process_spawn(recipe="how-do-i")` gespawnt werden. Recipe-eigene Einstellungen (Modell, Prompt, Fallback-Models) gehen über das Standard-Recipe-System.

---

## 10. Beziehung zu `manual_list` / `manual_read`

| Tool | Use-Case | Wann verwenden |
|---|---|---|
| `manual_list()` | Enumeration aller Manuals im Scope | Selten — Debug oder generelle Übersicht |
| `manual_read(name)` | direkter Lookup mit bekanntem Namen | Wenn der Prompt-Hook explizit den Namen nennt, oder `how_do_i` einen Namen empfohlen hat (via `alternatives`) |
| `how_do_i(intent)` | semantische Suche bei Unsicherheit | Default-Path für "wie tue ich X" |

`how_do_i` ist nicht obligatorisch — wenn das LLM den Manual-Namen schon hat (via Prompt-Hook), ruft es direkt `manual_read`. `how_do_i` ist die Anlaufstelle für *neue* oder *unsichere* Intents.

---

## 11. Cost-Modell

**Pro Aufruf (ohne Cache, Summary-Card-Catalog):**

- Catalog: ~1–3 K Tokens als Input. Cache-Creation-Surcharge ~25%.
- Intent + Recipe-Boilerplate: ~300 Tokens.
- LLM-Output: 50–200 Tokens (`{ loaded: { name, summary } }` oder `{ alternatives: [...] }`).
- Latenz: ~400–1200 ms je nach Modell. Kein Spawn-/Lane-Overhead, weil direkter `ChatModel.chat`-Call.

**Plus pro Erfolgsfall ein `manual_read('<name>')`:** ~500–3000 Tokens für den eigentlichen Manual-Body. Damit ist der Gesamt-Hop-Pfad zwei Tool-Calls, lädt aber nur den **einen** wirklich gebrauchten Body, nicht alle 30 Manuals im Discovery-Catalog.

**Pro Aufruf mit Anthropic-Prompt-Cache-Hit (innerhalb 5 min TTL):**

- Catalog: ~10% des Standard-Preises (Cache-Read).
- Intent + Output: full price.
- Effektive Token-Cost: ~500–1000 Tokens-Equivalent für den Discovery-Call.

**Vergleich gegenüber dem alten Volltext-Catalog (vor 2026-05-28):**

| | Volltext-Catalog | Summary-Card-Catalog |
|---|---|---|
| Catalog-Tokens | 5–15 K (skaliert mit Manual-Anzahl) | 1–3 K (skaliert linear, langsamer) |
| Discovery-Output | bis 2000 Tokens (`content` inline) | 50–200 Tokens (nur name + summary) |
| Hops bei Treffer | 1 | 2 (how_do_i → manual_read) |
| Cache-Invalidations | jeder Manual-Edit invalidiert alles | nur Edits an Manual-Frontmatter oder ersten Absatz beeinflussen den Hash |
| Routing-Genauigkeit | sinkt mit Manual-Anzahl (Attention-Verdünnung) | konstant höher (kuratierte Triggers + Summary) |

**Index-Build-Kosten:** einmalig beim Boot/Source-Edit. Pro Snapshot ein einziger String-Render — kein LLM-Call.

**Index-Build-Kosten:** einmalig beim Boot/Source-Edit. Pro Snapshot ein einziger String-Render — kein LLM-Call.

---

## 12. Phased Rollout

**Voraussetzung:** [`LightLlmService`](light-llm-service.md) aus L1–L4 produktiv. ✓

| Phase | Ergebnis | Status |
|---|---|---|
| **D1** | `CatalogSnapshot` + `SourceCatalogBuilder` + `SourceCatalogService.renderForTenant`. **In-memory** Cache (Mongo-Persistierung in v2). | erledigt 2026-05-26 — 13 Tests grün |
| **D2** | Recipe `how-do-i.yaml` als internes Config-Profil (`internal: true`), Pebble-Render-Kontext um `intent` + `sources` erweitert | erledigt |
| **D3** | `DiscoveryService` als @Service: Catalog-Render + `LightLlmService.callForJson` + Name-Cross-Check gegen Halluzinationen | erledigt — 10 Tests grün |
| **D4** | `HowDoITool` als @Component, dünner Wrapper um `DiscoveryService.discover`. **Hinweis:** Konstruktor nutzt `@Lazy DiscoveryService` — sonst ergäbe `DiscoveryService → SourceCatalogService → Builder → List<Tool> → HowDoITool → DiscoveryService` einen Bean-Cycle beim Spring-Startup. Der Lazy-Proxy wird erst bei der ersten `invoke()` aufgelöst. | erledigt — 9 Tests grün |
| **D5** | Prompt-Hook in Arthur-Prompt (parallel zu bestehenden Hooks). E2E-Test `HowDoIDiscoveryAiTest` in `qa/ai-test/`: 4 realistische Intents + Catalog-Sanity + Garbage-Intent. | erledigt — 6/6 grün gegen Gemini-2.5-flash |
| **D5.1** | **Summary-Card-Refactor 2026-05-28:** `SourceCatalogBuilder` rendert pro Manual nur noch Title + Frontmatter-`triggers` + Frontmatter-`summary` (Fallback: erster Absatz). 22 Routing-Manuals haben Frontmatter-Konvention. Caller-Prompts (Arthur/Eddie/Ford) aktualisiert. Catalog ~150 KB → ~5 KB. | erledigt — 46 Tests grün |
| **D5.2** | **Server-Side Auto-Load + Retry-Loop 2026-05-28:** Trotz Summary-Card-Catalog liefert das Tool für `loaded` + `type: manual` den Body inline — `DiscoveryService` ruft `documentService.lookupCascade("manuals/<name>.md")` direkt auf und füllt `loaded.content`. Bei Hallucination (Name nicht im Catalog ODER Cascade-Lookup leer) erfolgt Retry mit `{{ correction }}`-Pebble-Variable, bis 3 Versuche. Caller bekommt 1-Hop-Verhalten wie früher, ohne dass der LLM dem Body-Generation traut. | erledigt — 32 Tests grün |
| **D6** *(v2)* | RAG-Documents als Source dazu (selektive Snippet-Extraktion, nicht volle Docs). | offen |
| **D7** *(v2+)* | Mongo-persistierter `DiscoveryCatalogDocument` mit Document-Save-Hook (siehe §6). Settings-Namespace `discovery.*` (siehe §9). | offen, niedrige Priorität (single-pod tut's) |
| **D8** *(v2+)* | Migration: bestehende `manual_read`-Hooks im Prompt durch `how_do_i` ersetzen, soweit kein Negations-Trap nötig ist. Pro Engine ein PR. | offen |

---

## 13. Open Questions (für später)

- **Multi-Tenant-Cache-Sharing:** Wenn 100 Tenants identische Bundled-Defaults haben, lohnt sich ein gemeinsamer Catalog-Snapshot. Heute pro Tenant getrennt — Storage trivial, also nicht prioritär.
- **Discovery für Wizards/Workflows:** Sollen Vancetope-Wizards und gespeicherte Workflows weitere Catalog-Sources sein?
- **Per-User-Catalog:** Soll der Catalog User-Memory-Quellen kennen? Privacy-Grenzen klären.
- **Catalog-Size vs. Selective-Inclusion:** Falls Catalog >60 KB wird, müssen Manuals selektiv reingehen (z.B. nach Tenant-Häufigkeit). Heuristik dann nötig.
- **Catalog-Sync zwischen Pods:** Bei Multi-Pod-Deployment — pro Pod neu bauen (idempotent) oder shared Mongo-Snapshot? Vermutlich shared (eine Quelle der Wahrheit).

---

## Status

**v1 produktiv seit 2026-05-26.** Spec-Entscheidungen:

- Quellen v1: Engine-Manuals + Skills + Tools (nicht Recipes, nicht RAG).
- Parallel-Coexistenz mit `manual_read`-Hooks; keine Prompt-Migration in v1.
- **Backend ist ein `DiscoveryService`**, der den zentralen `LightLlmService` nutzt (Recipe `how-do-i` als Config-Profil, `ChatModel`-Call mit Jeltz-style Schema-Loop) — **kein** Process-Spawn.
- **Source-Catalog wird per Pebble-Variable `{{ sources }}` in den System-Prompt injiziert** — **Summary-Cards** (Title + Triggers + Summary), keine Volltexte. LLM picks only names. **Server lädt** den Manual-Body bei confident `loaded`-Treffer via `documentService.lookupCascade` und inline't ihn in `loaded.content` — 1-Hop für den Happy-Path. Anti-Hallucination-Retry-Loop mit `{{ correction }}` bis 3 Versuche (Stand 2026-05-28).
- Pure Recipe-Config-Pfad, kein Embedding-Quickpath.
- v1 Cache ist in-memory (`ConcurrentHashMap`); Mongo-Persistierung v2.
- v1 Settings minimal (`lightllm.*` reichen); eigener `discovery.*`-Namespace v2.
