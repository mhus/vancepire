# Tool-Schema-Deferral für Vance

> Implementation-Plan für Tool-Schema-Lazy-Loading im `vance-brain`
> Tool-Layer. Hervorgegangen aus der Claude-Code-Vergleichs-Diskussion
> (`planning/archive/claude-code-compare.md` §3.4 + §7.4). Layer:
> `ContextToolsApi` / `Lc4jSchema` / `ThinkProcessDocument`. **Engine-
> und provider-agnostisch** — funktioniert mit Anthropic, Gemini,
> OpenAI ohne provider-spezifischen Code.

> **Status-Update (umgesetzt + vereinfacht).** Die strikte
> `describe_tool` → Aktivierung → nächster Turn-Sequenz, die §4 / §7
> dieses Plans beschreibt, ist umgesetzt **und** dann gelockert
> worden. Aktueller Stand:
>
> - **Auto-activate-on-direct-call.** Ein LLM-Direkt-Call auf ein
>   deferred Tool wird in `ContextToolsApi.invoke` nicht mehr
>   abgelehnt. Stattdessen wird die Aktivierung on-the-fly via
>   `activationRefresh` in Mongo gestempelt, dann das Tool sofort
>   ausgeführt. Der Discovery-Block wirkt damit als günstige
>   Tool-Übersicht (Name + searchHint, kein Schema), `describe_tool`
>   bleibt für komplexe Parameter-Schemas optional.
> - **Engine-Klassifikation, nicht statischer Flag.** `DescribeToolTool`
>   liest den Deferred-Status aus der `ContextToolsApi` der laufenden
>   Engine (per `ToolBus`-Downcast), nicht aus `Tool.deferred()`. Ein
>   Tool kann engine-spezifisch deferred sein (Recipe schiebt's per
>   `allowedToolsDefer: [@write]`), auch wenn sein Default-Flag
>   `false` ist.
> - **Aktivierung sofort sichtbar.** Der Action-Loop in
>   `StructuredActionEngine` refresht `tools` + `allSpecs` nach jeder
>   Iteration mit Read-Tool-Calls; `DefaultThinkEngineContext.tools()`
>   liest `activatedDeferredTools` live aus Mongo. „Effect from next
>   turn" gilt nicht mehr — Effekt ist ab nächster Action-Loop-
>   Iteration, also innerhalb desselben Turns.
>
> Die ursprüngliche Sequenz unten ist als Plan-Historie erhalten;
> sie beschreibt den Discovery-Mechanismus weiterhin korrekt (Pool-
> Klassifikation, Sliding-TTL, Mongo-Persistenz). Nur der „LLM darf
> nicht direkt rufen, bis describe_tool durchgelaufen ist"-Teil ist
> aufgehoben.

## 1. Ziel

LLM bekommt nicht mehr alle Tool-Schemas in voller Länge in jedem Turn.
Stattdessen: **wenige primäre Tools** voll geladen, **viele seltene Tools**
nur als Name + Kurzhinweis. Volles Schema wird **on-demand** geladen,
wenn das Modell `describe_tool(name)` aufruft.

**Erwartete Wirkung:** 40–60% Tool-Token-Reduktion bei großen Tool-Pools
(>30 Tools). Multiplikativ mit Prompt-Caching kombinierbar (siehe
`planning/archive/prompt-caching.md`).

## 2. Hintergrund

**Wie Claude Code es macht:** Anthropic-API-Beta-Feld
`defer_loading: true` an Tool-Definition. Server zeigt Modell nur
Name + `searchHint`. Modell ruft `ToolSearchTool` → bekommt Treffer →
nutzt Tool, der Server lädt das Schema spät und führt aus.

**Wie Vance es machen kann:** **provider-unabhängig**, komplett
server-seitig. Deferred Tools werden gar nicht erst in die `tools`-Liste
der LLM-Anfrage aufgenommen; sie tauchen nur als Discovery-Block im
System-Prompt auf. Wenn das Modell ein deferred Tool aktiviert (per
`describe_tool(name)`-Call), wird es ab dem nächsten Turn in die
`tools`-Liste hinzugefügt — solange der Activation-State im Process
gilt.

Bonus: das funktioniert mit jedem Provider (Anthropic, Gemini, OpenAI),
und Vance braucht **kein** Anthropic-Beta-Header.

## 3. Wann lohnt sich Deferral?

| Bedingung | Effekt |
|---|---|
| Tool-Pool > 30 sichtbare Tools | Spürbar |
| Tool-Schemas mit komplexen `params` (RAG, Kit, Cross-Doc) | Spürbar |
| Sessions mit wenigen Tool-Aufrufen (<5 verschiedene Tools) | Spürbar |
| Tool-Pool < 20 | Vernachlässigbar |
| Caching aktiv mit hoher Hit-Rate (>70%) | Reduziert die Dringlichkeit |

**Vance heute:** ~25 Tools im typischen Eddie-Set, einige davon mit
großen Schemas (kit_*, rag_*, exec_*, cross_doc_*). Grenzfall — relevant,
aber nicht akut.

**Empfehlung: Deferral nicht in v1.** Erst wenn Tool-Pool weiter wächst
(>40) oder Caching nicht ausreicht. Dieser Plan steht parat als
Folge-Iteration.

## 4. Architektur-Eingriff

### 4.1 `Tool`-Interface erweitern

```java
public interface Tool {
  // existing fields...

  /**
   * Bei {@code true} wird das Tool nicht ins Tool-Manifest jedes
   * LLM-Calls aufgenommen. Stattdessen taucht es im System-Prompt
   * Discovery-Block als Name + searchHint auf. Volles Schema wird
   * geladen, wenn das Modell {@code describe_tool(name)} aufruft.
   */
  default boolean deferred() {
    return false;
  }

  /**
   * Kurzer Hinweis (5–15 Wörter) für den Discovery-Block. Sollte dem
   * Modell genug Information geben, um zu erkennen wann das Tool
   * relevant ist. Wird nur bei {@code deferred() == true} benötigt.
   *
   * Beispiele:
   *  - "Kit installieren (Git-Bundle aus Workspace)"
   *  - "Vector-Collection für RAG-Suche anlegen"
   *  - "Shell-Job auf User-Workspace starten"
   */
  default String searchHint() {
    return "";
  }
}
```

### 4.2 `ContextToolsApi` unterscheidet zwei Pools

```java
class ContextToolsApi {

  /** Voll im Schema, immer geladen. */
  List<Tool> primaryTools();

  /** Nur Name + searchHint im System-Prompt-Discovery-Block. */
  List<Tool> deferredTools();

  /** Pro Process aktivierte deferred Tools (per describe_tool). */
  Set<String> activatedDeferredTools();

  /**
   * Effektive Tools für den nächsten LLM-Call:
   * primary + (deferred ∩ activated).
   */
  List<Tool> visibleTools() {
    Set<String> activated = activatedDeferredTools();
    return Stream.concat(
        primaryTools().stream(),
        deferredTools().stream().filter(t -> activated.contains(t.name()))
    ).sorted(Comparator.comparing(Tool::name)).toList();
  }
}
```

Sortier-Konvention: alphabetisch — Pflicht, sonst bricht Caching (siehe
`planning/archive/prompt-caching.md` §5).

### 4.3 `ThinkProcessDocument` erweitern

```java
class ThinkProcessDocument {
  // existing fields...

  /**
   * Tools, die per describe_tool aktiviert wurden und ab nächstem Turn
   * im LLM-Schema sichtbar sind. Mit Last-Use-Timestamp für Auto-Decay.
   */
  @Field("activatedDeferredTools")
  private Map<String, Instant> activatedDeferredTools = new HashMap<>();
}
```

### 4.4 `DescribeToolTool` erweitern

Aktuelle Funktion: gibt das Schema eines Tools per Name zurück. Neu:
**Side-Effect** — fügt das Tool zum `activatedDeferredTools`-Set hinzu.

```java
class DescribeToolTool implements Tool {
  @Override
  public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
    String toolName = (String) params.get("name");
    Tool tool = toolDispatcher.find(toolName);
    if (tool == null) {
      return Map.of("error", "Unknown tool: " + toolName);
    }

    // Side-Effect: bei deferred Tools, aktivieren
    if (tool.deferred()) {
      thinkProcessService.activateDeferredTool(ctx.processId(), toolName);
    }

    return Map.of(
        "name", tool.name(),
        "description", tool.description(),
        "schema", tool.paramsSchema(),
        "activated", tool.deferred()  // Hinweis ans Modell
    );
  }
}
```

### 4.5 System-Prompt Discovery-Block

Neuer Block im System-Prompt (nach Cache-Marker 1, vor dynamischen Inhalten):

```
## Verfügbare versteckte Tools

Folgende Tools sind verfügbar, aber das volle Schema ist nicht geladen.
Wenn du eines davon nutzen möchtest, rufe zuerst:

  describe_tool(name="<name>")

Du bekommst dann das Schema und kannst das Tool ab dem nächsten Turn
aufrufen.

- kit_install — Kit installieren (Git-Bundle aus Workspace)
- kit_apply — Kit-Konfiguration auf Project anwenden
- kit_export — Kit-Definition exportieren
- rag_create — Vector-Collection für RAG-Suche anlegen
- rag_add_text — Text zu Vector-Collection hinzufügen
- rag_add_workspace_file — Workspace-Datei zu Vector-Collection
- exec_run — Shell-Job auf User-Workspace starten
- exec_status — Status eines Shell-Jobs abfragen
- exec_kill — Shell-Job beenden
- cross_doc_copy — Document zwischen Projekten kopieren
- cross_doc_move — Document zwischen Projekten verschieben
- ...
```

Block ist **statisch pro Engine** (deferred Tools-Liste ändert sich
nicht innerhalb einer Session) und gehört damit **vor** den
Cache-Marker.

Token-Kosten: ~10–15 Tokens pro deferred Tool (Name + Hint). Bei 17
deferred Tools: ~200 Tokens. Vergleich: ~3.000–5.000 Tokens, die ohne
Deferral für die vollen Schemas anfallen würden.

## 5. Tool-Klassifikation: was ist primary, was deferred?

**Faustregel:** „häufig genutzt" → primary, „seltener Spezialfall" →
deferred. Vorschlag für Vance-Default-Klassifikation:

### 5.1 Primary (volles Schema, immer geladen)

Tools, die in fast jedem Eddie/Arthur-Turn relevant sind:

```
current_time, whoami,
doc_read, doc_list, doc_find,
glob, grep,
web_search, web_fetch,
scratchpad_get, scratchpad_set,
project_list, recipe_list,
process_create, process_create_delegate, process_status,
find_tools, describe_tool,
respond  (für Engines mit Respond-Pattern)
```

→ ~15–20 primary Tools.

### 5.2 Deferred (nur Discovery-Block)

Tools, die in Sonderfällen relevant sind:

```
kit_install, kit_apply, kit_status, kit_export
rag_create, rag_add_text, rag_add_workspace_file, rag_list, rag_delete
exec_run, exec_status, exec_kill
cross_doc_copy, cross_doc_move, cross_doc_list_projects
relations_add, relations_find
inbox_post
team_list, team_create, team_delete
data_get, data_set
manual_list, manual_read
workspace_execute_javascript, git_checkout, workspace_delete
```

→ ~25 deferred Tools.

### 5.3 Engine-spezifische Anpassung

Recipes können per Property `deferralOverride: { primary: [...], deferred: [...] }`
die Default-Klassifikation überschreiben — z.B. eine Kit-Verwaltungs-Recipe
könnte `kit_*` ins primary-Set holen, weil sie ständig damit arbeitet.

## 6. Auto-Decay aktivierter deferred Tools

Wenn ein Tool aktiviert, aber nicht genutzt wird, soll es nach N Turns
wieder rausfliegen. Sonst wächst der primary-effektiv-Pool über die
Zeit.

```java
class ContextToolsApi {
  Set<String> activatedDeferredTools() {
    Map<String, Instant> activated = process.activatedDeferredTools();
    Instant cutoff = Instant.now().minus(Duration.ofMinutes(15));
    return activated.entrySet().stream()
        .filter(e -> e.getValue().isAfter(cutoff))
        .map(Map.Entry::getKey)
        .collect(toSet());
  }
}
```

**Konfiguration:**
- `vance.tooling.deferralActivationTtl: 15min` (Default)
- Recipe-Override: `deferralActivationTtl: 1h`

Bei jedem Tool-Use wird der Last-Use-Timestamp aktualisiert. Ein
aktivierter Tool, der häufig genutzt wird, bleibt also dauerhaft
sichtbar.

## 7. Schnittstelle zu Caching

Damit Deferral und Caching zusammen funktionieren, muss die
System-Prompt-Layout-Konvention von `planning/archive/prompt-caching.md` §4
strikt eingehalten werden:

```
[1] Engine-Prompt                         STATISCH
[2] Recipe-promptOverride                 STATISCH
[3] Discovery-Block (deferred Tools)      STATISCH      ← neu
[4] Tool-Schemas (primary + activated)    SEMI-STATISCH ← ändert sich, wenn Activation-Set ändert
    ────────── CACHE-MARKER 1 ──────────
[5] Skills, Working-Memory, TodoList      DYNAMISCH
[6] Chat-History                          DYNAMISCH
```

**Wichtig:** Tool-Schemas (4) sind „semi-statisch" — sie ändern sich,
sobald ein deferred Tool aktiviert wird. Beim Aktivieren bricht der
Cache **einmal**. Beim nächsten Turn ist der Cache mit dem erweiterten
Tool-Set wieder warm. Das ist OK — Aktivierung passiert selten und
spart in Summe Token-Kosten.

Alternative: Tool-Schemas hinter den Cache-Marker. Dann zahlst du sie
voll bei jedem Turn, aber Cache bricht nie. Schlechter Trade-off →
nicht empfohlen.

## 8. Implementation-Stufen

### Stufe 1 — Tool-API (1 Tag)

1. `Tool.deferred()` + `Tool.searchHint()` als Default-Methoden.
2. `ContextToolsApi.primaryTools()` / `deferredTools()` /
   `activatedDeferredTools()` / `visibleTools()`.
3. Embedded Map in `ThinkProcessDocument` mit Repository-Methoden
   `activateDeferredTool(processId, name)`, `cleanupDecayed(processId)`.

### Stufe 2 — DescribeToolTool-Erweiterung (0,5 Tage)

1. Side-Effect: bei deferred Tools `activateDeferredTool()` aufrufen.
2. Response um Feld `activated` erweitern.

### Stufe 3 — Discovery-Block (0,5 Tage)

1. `EnginePromptResolver.composeSystemPrompt()` um Discovery-Block
   erweitern. Zwischen Tool-Schemas und Cache-Marker.
2. Format: Markdown-Liste (siehe §4.5).

### Stufe 4 — Default-Klassifikation (1 Tag)

1. Audit aller existierenden Tools in `tools/` und Subpackages.
2. `deferred()` und `searchHint()` Implementations je Tool entsprechend
   §5.1 / §5.2 setzen.
3. Smoke-Test: Eddie-Session muss weiterhin funktionieren, Discovery-Block
   sichtbar im LLM-Trace.

### Stufe 5 — Recipe-Override (1 Tag)

1. `recipe.params.deferralOverride` parsen.
2. Bei Recipe-Anwendung: `ContextToolsApi.classifyTools(recipe)`.

### Stufe 6 — Auto-Decay (0,5 Tage)

1. Cleanup-Job in `LaneScheduler` (nach jedem Turn): alte Activations
   entfernen.
2. Konfiguration `vance.tooling.deferralActivationTtl`.

### Stufe 7 — Tests (1 Tag)

```java
@Test
void deferredToolNotInVisibleToolsBeforeActivation();

@Test
void describeToolActivatesDeferredTool();

@Test
void activatedToolDecaysAfterTtl();

@Test
void activatedToolStaysAliveOnUse();

@Test
void primaryAndActivatedToolsAreSortedAlphabetically();
```

Plus Integration-Test in `qa/ai-test/`:

```java
@Test
@EnabledIfApiKeys
void modelCanInvokeDeferredToolViaDescribeAndActivate() {
  // 1. Spawn Arthur-Process
  // 2. Steer "lege eine RAG-Collection für meine Tests an"
  // 3. Assert: trace shows describe_tool("rag_create") call
  // 4. Assert: next call has rag_create in tool list
  // 5. Assert: rag_create wird tatsächlich aufgerufen
}
```

**Gesamt-Aufwand:** 5–6 Tage.

## 9. Trade-offs

### 9.1 Latenz vs. Token-Kosten

Deferral kostet pro **erstem** Aufruf eines deferred Tools eine zusätzliche
LLM-Iteration (`describe_tool` → eigentlicher Aufruf). Das ist Latenz,
kein Geld.

**Konsequenz:** Tools, die in 80%+ der Sessions genutzt werden, sollten
**primary** bleiben, auch wenn ihr Schema groß ist. Lieber Tokens zahlen
als 500ms zusätzliche Latenz pro Turn.

### 9.2 Modell-Komplexität

Das Modell muss verstehen, wie `describe_tool` zu nutzen ist. Bei
schwachen Modellen (z.B. `default:fast` für Triage-Calls) kann das zu
Confusion führen. Lösung: Triage-Calls auf small models nutzen
**niemals** Deferral — `cacheBoundary=NONE`, alles primary.

### 9.3 Audit-Komplexität

Wenn ein Tool deferred ist und nie aufgerufen wurde, weiß man nicht, ob
das Modell es nicht **gekannt** hat oder ob es nicht **relevant** war.
Insights muss zwischen den beiden Fällen unterscheiden können →
zusätzlich loggen, welche Tools im Discovery-Block standen.

## 10. Vergleich Cache vs. Deferral

| | Caching | Deferral |
|---|---|---|
| Wirkung | Standard-Token → Cache-Token (10x billiger) | Token gar nicht erst gesendet |
| Provider-spezifisch | Anthropic-only (heute) | Provider-agnostisch |
| Latenz | gleich | +1 Iteration für ersten Aufruf eines deferred Tools |
| Implementierungs-Aufwand | 6–8 Tage | 5–6 Tage |
| Wirkung bei kleinem Tool-Pool | Mittel | Klein |
| Wirkung bei großem Tool-Pool | Mittel | Groß |
| Kombinierbar | ja, multiplikativ | ja, multiplikativ |

**Reihenfolge:** Caching zuerst (in Arbeit), Deferral als Folge-Iteration
sobald Tool-Pool wächst oder Cache-Hit-Rate trotz Caching unter 60%
bleibt.

## 11. Schnittstelle zu späteren Themen

- **Arthur-Plan-Mode** (`planning/archive/arthur-plan-mode.md`): Mode-Filter
  (Read-Only-Tools in EXPLORING) wirkt **nach** dem Deferral-Filter.
  Wenn ein deferred Tool im EXPLORING-Mode aktiviert wird, aber nicht
  in der Read-Only-Liste steht, bleibt es trotzdem unsichtbar — keine
  Konflikte.
- **Eddie-Triage** (`planning/archive/eddie-moderator-erweiterung.md`):
  Triage-Service nutzt `default:fast` ohne Deferral (siehe §9.2).
  Eddies eigener LLM-Call profitiert genauso von Deferral wie Arthur.
- **Servertool-Layer** (`vance-brain/servertool/`): Dynamisch geladene
  Tools (aus MongoDB-Documents) sind per default `deferred = true`,
  weil sie nur von speziellen Use-Cases genutzt werden. Recipes können
  überschreiben.

## 12. Offene Punkte

### 12.1 Anthropic-Beta-Feld zusätzlich nutzen?

Anthropic hat das `defer_loading: true`-Feld. Wenn vorhanden, könnte
Vance es zusätzlich nutzen — Anthropic-Server würde dann auch sein eigenes
Lazy-Loading machen. Aktuell unklar, ob das **on top** zur Vance-eigenen
Deferral-Mechanik Mehrwert bringt. Wahrscheinlich nicht — Vance hat ja
schon Discovery-Block + Activation. Der Anthropic-Mechanismus wäre
duplikat.

→ **In v1 nicht nutzen.** Wenn Anthropic die Deferral-Mechanik mal
optimiert (z.B. mit besserem Discovery-UI), neu prüfen.

### 12.2 Globale Tool-Activation-State pro Tenant?

Idee: wenn Tool oft genutzt wird, könnte es projekt-/tenant-weit
„default-aktiviert" werden, ohne dass jeder Process es einzeln per
`describe_tool` ankicken muss. Spart die `describe_tool`-Iteration im
N+1ten Process.

→ Späteres Tuning-Feature. Erst messen, ob's relevant ist.

### 12.3 Discovery-Block-Größe

Bei 50+ deferred Tools könnte der Discovery-Block selbst >1000 Tokens
groß werden. Dann lohnt sich eine **zweite Deferral-Schicht**: nur
Kategorien im System-Prompt (`kit_*`, `rag_*`, `exec_*`), volle
Tool-Liste per `find_tools(category)` abrufbar. Kategorien-Mechanik
existiert in Vance (Tool-Labels via `@<label>`). Erweiterung wäre
geringfügig.

→ Nicht für v1. Erst wenn Tool-Pool wächst.

### 12.4 Migration-Pfad

Existierende Recipes setzen heute `allowedToolsAdd` / `allowedToolsRemove`
auf konkrete Tool-Namen. Kein Konflikt mit Deferral — Recipe-Whitelist
ist orthogonal zum primary/deferred-Split. Aber: einige Recipes setzen
heute viele Tools auf primary (volle Sichtbarkeit), die nach v1-
Klassifikation deferred wären. Das verändert ihr Verhalten geringfügig
(zusätzliche `describe_tool`-Iteration beim ersten Aufruf).

→ Recipe-Audit nach Stufe 4. Bei Bedarf `deferralOverride: { primary: [...] }`
setzen, um historisches Verhalten zu erhalten.

## 13. Referenz

- Claude Code Defer-Loading: `tools/ToolSearchTool/` und
  `services/api/claude.ts` (`willDefer()`, `defer_loading: true`)
- Vance Tool-Layer: `vance/vance-brain/src/main/java/de/mhus/vance/brain/tools/`
- Vergleichsdoc: `planning/archive/claude-code-compare.md` §3.4 + §7.4
- Komplementär: `planning/archive/prompt-caching.md` (Layout-Konvention)
- Komplementär: `planning/archive/arthur-plan-mode.md` (Mode-Tool-Filter)
- Existierende Discovery-Tools: `tools/builtins/FindToolsTool.java`,
  `tools/builtins/DescribeToolTool.java`

## 14. Recipe-gesteuerte Tool-Anpassung pro Mode

Komplementär zum Deferral-Filter (§4) braucht es eine Recipe-Achse, mit
der Tool-Sichtbarkeit pro Profile **und** pro Engine-Mode justiert werden
kann. Heute hardkodiert `ArthurEngine` `READ_ONLY_TOOLS` für die Modi
EXPLORING/PLANNING (siehe `arthur-plan-mode.md` §6); das wird durch die
generische Mode-Achse abgelöst. Tool-Labels (Punkt 3+4 der ursprünglichen
offenen-Punkte-Liste) sind in `server-tools.md` §6 spezifiziert und
werden hier nur als Selektor-Syntax (`@<label>`) referenziert — keine
eigene Spec.

### 14.1 Default-Klassifikation als Basis

`Tool.deferred()` (§4.1) setzt die initiale Bucket-Zuordnung pro Tool:
`primary` oder `deferred`. Das ist die Source of Truth aus dem Code.
Recipes manipulieren dieses Default-Set über drei Operationen — nicht
mehr und nicht weniger.

| Feld | Effekt |
|---|---|
| `allowedToolsRemove` | Tool ganz aus dem Pool nehmen (weder primary noch deferred sichtbar) |
| `allowedToolsAdd` | als **primary** rein — oder von deferred zu primary hochpromoten |
| `allowedToolsDefer` | als **deferred** rein — oder von primary zu deferred runterdemoten |

`allowedToolsAdd` / `allowedToolsRemove` sind die heutigen Felder aus
`recipes.md` §6 mit unveränderter Semantik. Neu ist nur
`allowedToolsDefer`. Label-Selektoren (`@write`, `@read-only`) gelten in
allen drei Listen.

### 14.2 Apply-Order pro Schicht

Innerhalb einer Schicht (Recipe-Base / Profile-Base / Mode-Block):

```
1. Remove-Set anwenden
2. Add-Set anwenden    → Tool landet/bleibt primary
3. Defer-Set anwenden  → Tool landet/bleibt deferred
```

Bei Konflikt zwischen `Add` und `Defer` für dasselbe Tool **innerhalb
derselben Schicht** gewinnt die später angewandte Operation, also
`Defer`. Wer das anders will, schreibt es in eine spezifischere Schicht
(Mode-Block überschreibt Profile-Base überschreibt Recipe-Base).

### 14.3 Schema-Erweiterung am Recipe

Existierender Profile-Block (`recipes.md` §6a) bekommt einen optionalen
`modes`-Substruktur:

```yaml
profiles:
  foot:
    allowedToolsAdd: [...]                  # Profile-Base (heute)
    allowedToolsRemove: [...]
    allowedToolsDefer: [...]                # neu
    modes:
      EXPLORING:
        allowedToolsRemove: ["@write", "@executive", respond]
      EXECUTING: {}                         # explizit leer = Profile-Base ungeändert
      default:
        allowedToolsDefer: [respond]        # gilt für alle nicht explizit gelisteten Modi
```

Mode-Namen sind freie Strings — Engine kennt ihre Modi und greift selbst
in den Block.

### 14.4 Resolver-Cascade

Engine ruft pro Turn `RecipeResolver.toolFilterFor(profile, mode)`. Die
Lookup-Cascade greift erstes-Treffer-gewinnt:

```
1. recipe.profiles[profile].modes[mode]      → exact match
2. recipe.profiles[profile].modes["default"] → Mode-Catch-all
3. recipe.profiles[profile]                  → Profile-Base ohne Mode-Overlay
4. recipe.profiles["default"]                → Profile-Catch-all (§6a)
5. recipe-base                               → kein Profile-Overlay
```

Recipe ist Override, nicht Akkumulation: gefundener Block wird komplett
angewandt, äußere Schichten werden nicht zusätzlich gemerged. Wer einen
Mode bewusst „leeren" will, schreibt `modes.<X>: {}` (Profile-Base
wirkt durch die Cascade-Stufe 3).

### 14.5 Engine-Integration

Engines, die Modi haben (Arthur), holen sich den Tool-Filter über die
Cascade — kein Engine-eigenes `READ_ONLY_TOOLS` mehr im Code. Engines
ohne Modi (Ford, Marvin) übergeben `null`/leeren Mode-String und landen
auf Cascade-Stufe 3 (Profile-Base).

`ContextToolsApi.visibleTools()` wird damit:

```
base       = engine.allowedTools()                 # roher Pool
defaults   = classify(base, Tool::deferred)        # → (primary, deferred)
recipe     = resolver.toolFilterFor(profile, mode) # → (remove, add, defer)
applied    = apply(defaults, recipe)               # Remove → Add → Defer
activated  = process.activatedDeferredTools()      # zur Laufzeit aktivierte
return       applied.primary
            ∪ (applied.deferred ∩ activated)
```

### 14.6 Migration aus arthur-plan-mode.md

`READ_ONLY_TOOLS`-Konstante in `ArthurEngine` und die Recipe-Properties
`readOnlyToolsAdd/Remove` (§11 dort) entfallen. Default-Recipe `arthur`
trägt dann:

```yaml
profiles:
  default:
    modes:
      EXPLORING:
        allowedToolsRemove: ["@write", "@executive", "@side-effect", respond]
      PLANNING:
        allowedToolsRemove: ["@write", "@executive", "@side-effect", respond]
```

Voraussetzung: flächige Label-Vergabe in der Tool-Audit-Phase (Stufe 4
in §8) — `read-only`, `write`, `executive`, `side-effect`. Migration in
`arthur-plan-mode.md` wird in dem Schritt nachgezogen.

### 14.7 Cache-Layout-Konsequenz

Mode-Wechsel zur Laufzeit (`START_PLAN` / `START_EXECUTION`) ändert die
Tool-Liste und bricht damit den Cache-Marker einmal — gleiches Muster wie
deferred-Tool-Aktivierung (§7). Akzeptabel, weil Mode-Wechsel selten
sind. Doku-Update in `cache-layout-audit.md` einplanen.

