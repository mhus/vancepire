# Dynamische Tool-Bundles mit LRU-Decay

> Ergänzung zu `planning/rejected/tool-schema-deferral.md`. Dort: per-Tool-Aktivierung
> via `describe_tool` mit TTL-Decay. Hier: **Bundle-basierte** Aktivierung
> (eine Aktivierung promotet mehrere Tools desselben Labels) plus
> cache-event-gebundenes LRU-Decay. Layer: `ContextToolsApi`,
> `ThinkProcessDocument`, `PromptComposer`.

## 1. Ziel und Abgrenzung

`tool-schema-deferral.md` hebt **einzelne** Tools per `describe_tool`-Call
aus dem Deferred-Pool in den Primary-Pool. Das ist korrekt, aber zu
feinkörnig:

- Wenn das Modell `rag_create` aktiviert, will es typisch danach auch
  `rag_add_text`, `rag_add_workspace_file`, `rag_list` nutzen — und ruft
  `describe_tool` viermal hintereinander.
- Jede Aktivierung bricht den Tool-Schema-Cache-Marker einmal (siehe
  `prompt-caching.md` §4) → Cache-Miss-Kaskade über vier Turns.

**Diese Erweiterung:** Tools tragen Label (`@rag`, `@kit`, `@exec`).
Aktiviert das Modell ein Tool, wird **das ganze Bundle desselben Labels**
in einem Zug primary. Decay läuft pro Bundle, nicht pro Tool, und greift
**nur an natürlichen Cache-Bruchstellen** — kein aktives Unload mitten in
einer Session.

**Was diese Erweiterung nicht ist:** kein Ersatz für Tool-Deferral,
sondern eine Schicht darüber. Tool-Klassifikation (`primary` /
`deferred`) und Label-Vergabe bleiben Source of Truth aus dem Code,
Recipe-Overrides (`allowedToolsAdd` / `allowedToolsDefer`,
`tool-schema-deferral.md` §14) bleiben unverändert.

## 2. Mechanik

### 2.1 Bundle = Label-Gruppe

Tool-Labels existieren in Vance bereits (`server-tools.md` §6,
`tool-schema-deferral.md` §14: Selektor `@<label>`). Jedes deferred Tool
trägt ein oder mehrere Bundle-Label:

```java
@Tool(name = "rag_create", labels = {"@rag", "@write"})
@Tool(name = "rag_add_text", labels = {"@rag", "@write"})
@Tool(name = "rag_list", labels = {"@rag", "@read-only"})
@Tool(name = "kit_install", labels = {"@kit"})
```

**Bundle-Label**: vorhandene Labels mit Bundle-Semantik. Nicht alle
Labels sind Bundle (`@read-only` ist Capability-Tag, kein Bundle).
Konvention: Bundle-Label sind **Domain-Namen** (`@rag`, `@kit`, `@exec`,
`@cross-doc`, `@team`). Capability-Tags (`@read-only`, `@write`,
`@executive`) sind keine Bundle. Konfigurierbar:

```yaml
vance:
  tooling:
    bundleLabels: ["@rag", "@kit", "@exec", "@cross-doc", "@team"]
```

Default-Liste in `application.yml`, Recipe-Override möglich.

### 2.2 Sticky Promotion

Auslöser ist nach wie vor `describe_tool(name)` (oder `find_tools` mit
Treffer). Side-Effect ändert sich:

- Heute: nur das angefragte Tool wird in `activatedDeferredTools` gehoben.
- Neu: das angefragte Tool **plus alle anderen deferred Tools mit
  identischem Bundle-Label** werden gemeinsam promotet.

```java
class DescribeToolTool {
  @Override
  public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
    String toolName = (String) params.get("name");
    Tool tool = toolDispatcher.find(toolName);
    if (tool == null || !tool.deferred()) {
      return describeOnly(tool);
    }

    Set<String> bundleLabels = tool.labels().stream()
        .filter(bundleConfig::isBundleLabel)
        .collect(toSet());

    Set<String> promoted = toolDispatcher.allDeferred().stream()
        .filter(t -> !Collections.disjoint(t.labels(), bundleLabels))
        .map(Tool::name)
        .collect(toSet());

    thinkProcessService.activateBundle(ctx.processId(), bundleLabels, promoted);

    return Map.of(
        "name", tool.name(),
        "description", tool.description(),
        "schema", tool.paramsSchema(),
        "activatedBundle", bundleLabels,
        "activatedTools", promoted
    );
  }
}
```

Modell sieht im Response, welche zusätzlichen Tools mit hochkommen —
es kann sie direkt nutzen, ohne weitere `describe_tool`-Calls.

### 2.3 Per-Bundle-Tracking statt per-Tool

`ThinkProcessDocument` führt eine **Bundle-Map** statt der bisherigen
Tool-Map:

```java
class ThinkProcessDocument {
  @Field("activatedBundles")
  private Map<String, BundleActivation> activatedBundles = new HashMap<>();

  static class BundleActivation {
    Instant activatedAt;
    Instant lastUsedAt;
    int useCount;
    Set<String> tools;  // Mitgliedstools zum Zeitpunkt der Aktivierung
  }
}
```

Begründung: Tools können zur Laufzeit neu klassifiziert werden (Recipe-
Override). Wir frieren beim Aktivieren ein, welche Tools im Bundle drin
waren, damit ein nachträgliches Recipe-Reload die Activation nicht
inkonsistent macht.

`lastUsedAt` wird bei jedem **erfolgreichen Tool-Call** mit einem Tool
aus dem Bundle aktualisiert. `useCount` ist Diagnostik (Insights).

## 3. Decay-Mechanik

### 3.1 Trigger: nur an Cache-Bruchstellen

Aktives Unload kostet einen Cache-Miss (Tool-Schema-Marker bricht), ohne
Nutzen für den gerade laufenden Turn. Deshalb:

**Decay läuft nur an Punkten, an denen der Cache sowieso flusht.**
Konkret:

1. **Context-Compaction** (Topic-Recompaction, `topic-recompaction.md`)
   — System-Prompt wird ohnehin neu aufgebaut.
2. **Recipe-Wechsel** im Process (selten, aber möglich) — Tool-Schema
   wird neu komponiert.
3. **Process-Idle-Resume** — wenn ein Process länger als TTL geschlafen
   hat und wieder geweckt wird, ist der Anthropic-Cache sowieso kalt.
4. **Mode-Wechsel** in Engines mit Modi (Arthur PLAN/EXECUTING) — siehe
   `tool-schema-deferral.md` §14.7.

**Was wir nicht tun:** keinen Cleanup-Job am Ende jedes Turns, kein
TTL-getriebenes Vergessen mitten in der Session. Anders als
`tool-schema-deferral.md` §6 (Per-Tool-TTL `deferralActivationTtl`)
läuft hier kein Wall-Clock-Timer.

### 3.2 Auswahl beim Rebuild: LRU

An einer Cache-Bruchstelle wird die Bundle-Map durchgegangen:

```java
class BundleDecayPolicy {
  /**
   * Bundles, die seit N Turns nicht mehr benutzt wurden, fliegen raus.
   * Aufruf nur an Cache-Bruchstellen (Compaction, Mode-Switch, Resume).
   */
  Set<String> decayBundles(ThinkProcessDocument process, int currentTurn) {
    return process.activatedBundles().entrySet().stream()
        .filter(e -> currentTurn - e.getValue().lastUsedTurn() > idleTurnsThreshold)
        .map(Map.Entry::getKey)
        .collect(toSet());
  }
}
```

**Konfiguration:**

```yaml
vance:
  tooling:
    bundleIdleTurnsThreshold: 10   # Turns ohne Benutzung
    bundleHardCap: 5               # max gleichzeitig aktive Bundles
```

`bundleHardCap` greift, wenn Threshold-Decay nicht reicht: bei
Überschreitung werden die am längsten ungenutzten Bundles bis zur Cap
gedroppt. Hardlimit gegen Bundle-Akkumulation in sehr langen Sessions.

### 3.3 Kern bleibt immun

Primary-Tools (gemäß `tool-schema-deferral.md` §5.1) sind nie Teil eines
Bundles — sie sind immer aktiv. Bundle-Decay betrifft ausschließlich
**zur Laufzeit promotete** deferred Tools.

## 4. Verworfen: Plan-Scope-Binding

Eine naheliegende Idee war: Bundle an Plan/Task binden — Plan endet,
Bundle wird Decay-Kandidat. Verworfen aus drei Gründen:

1. **Plan-Boundaries sind unscharf.** Viele Tasks haben keinen
   expliziten Plan-Mode. Eddie-Sessions sind frei strukturiert.
2. **Erfordert Modell-Kooperation.** Das Modell müsste am Plan-Ende ein
   `release-bundle`-Signal emittieren. Prompt-Engineering-Aufwand mit
   unklarem Payoff bei kleinen Modellen.
3. **LRU erfasst denselben Effekt automatisch.** Abgeschlossener Plan
   = Bundle wird nicht mehr benutzt = nach N Turns fliegt es raus.

**Faustregel:** mechanisch lösen, was mechanisch lösbar ist. Plan-
Boundaries als Signal sind verlockend, aber zu fragil. LRU braucht keine
Kooperation vom Modell.

## 5. Architektur-Eingriff

### 5.1 `ContextToolsApi.visibleTools()` erweitert

```java
List<Tool> visibleTools() {
  Set<String> activatedTools = process.activatedBundles().values().stream()
      .flatMap(b -> b.tools().stream())
      .collect(toSet());

  return Stream.concat(
      primaryTools().stream(),
      deferredTools().stream().filter(t -> activatedTools.contains(t.name()))
  ).sorted(Comparator.comparing(Tool::name)).toList();
}
```

Sortier-Invariante bleibt (siehe `prompt-caching.md` §5). Aktivierte
Tools tauchen nach Bundle-Promotion alphabetisch eingereiht im Schema
auf.

### 5.2 `ThinkProcessService.activateBundle()`

Neuer Service-Call (atomar via MongoTemplate, weil Bundle-Map und
Cross-Process-Race möglich):

```java
class ThinkProcessService {
  void activateBundle(String processId, Set<String> labels, Set<String> tools) {
    Update update = new Update();
    Instant now = Instant.now();
    int currentTurn = currentTurnOf(processId);
    for (String label : labels) {
      BundleActivation activation = new BundleActivation(now, now, currentTurn, 0, tools);
      update.set("activatedBundles." + sanitize(label), activation);
    }
    mongoTemplate.updateFirst(
        Query.query(Criteria.where("id").is(processId)),
        update, ThinkProcessDocument.class);
  }

  void recordBundleUse(String processId, String toolName, int currentTurn) {
    // Welches Bundle enthält das Tool? — Update lastUsedTurn dort.
    // ein DB-Roundtrip pro Tool-Call.
  }
}
```

`sanitize(label)` ersetzt Punkte und Sonderzeichen im Map-Key (siehe
Memory `mongo_map_keys.md`).

### 5.3 `PromptComposer` an Decay-Trigger anschließen

`TopicRecompactionService.recompact()` ruft am Ende:

```java
contextToolsApi.applyBundleDecay(processId, currentTurn);
```

Analog in `ModeSwitcher` (Arthur Plan/Execute), `RecipeApplier`,
`ProcessResumeHandler`.

### 5.4 Discovery-Block bleibt unverändert

System-Prompt-Discovery-Block (`tool-schema-deferral.md` §4.5) zeigt
weiter **alle** deferred Tools mit Hint. Das ist die Source-of-Truth
für das Modell, was verfügbar wäre. Welche Bundles gerade *aktiviert*
sind, sieht das Modell indirekt am Tool-Schema-Block — kein zusätzlicher
Status-Block nötig.

Optional (Stufe 6): am Discovery-Block-Ende einen kurzen Hinweis, welche
Bundles bereits aktiv sind:

```
## Aktuell aktive Bundles
- @rag (seit Turn 12, zuletzt genutzt Turn 17)
```

Streng genommen redundant, weil das Tool-Schema schon die Information
trägt. Nice-to-have, wenn Insights zeigen, dass Modelle wiederholt
`describe_tool` für bereits aktivierte Tools rufen.

## 6. Recipe-Steuerung

Recipes können Bundle-Verhalten überschreiben:

```yaml
recipes:
  rag-heavy:
    params:
      bundleConfig:
        preActivated: ["@rag"]              # bei Process-Start direkt promoten
        idleTurnsThreshold: 30              # längeres Gedächtnis
        bundleHardCap: 8
```

`preActivated` ist nützlich für Recipes, die ein Bundle praktisch immer
brauchen — spart den ersten `describe_tool`-Roundtrip pro Session. Default
ist leer.

`bundleConfig` ist orthogonal zu `allowedToolsAdd` /
`allowedToolsRemove` / `allowedToolsDefer` aus
`tool-schema-deferral.md` §14: erst greift die Recipe-Klassifikation
(was ist primary/deferred), dann legen Bundles fest, wie deferred Tools
gemeinsam wachsen und schrumpfen.

## 7. Implementation-Stufen

### Stufe 1 — Bundle-Konzept im Tool-Layer (1 Tag)
- `BundleConfig`-Bean mit `bundleLabels`-Liste aus `application.yml`.
- `Tool.labels()` muss existieren (Voraussetzung aus
  `tool-schema-deferral.md` §14.6 — Label-Vergabe in Tool-Audit-Phase).
- Helper `BundleResolver.bundleFor(tool)`.

### Stufe 2 — `BundleActivation` in `ThinkProcessDocument` (0,5 Tage)
- Neues Embedded `Map<String, BundleActivation>`.
- Migration: alte `activatedDeferredTools`-Map einlesen, in synthetische
  Bundles wandeln (ein Bundle pro Tool, label = `@migrated:<toolname>`).
  Nach 14 Tagen Code für Migration entfernen.

### Stufe 3 — `activateBundle` / `recordBundleUse` (0,5 Tage)
- `ThinkProcessService`-Methoden, atomare Mongo-Operations.
- `DescribeToolTool.invoke()` umstellen: statt einzelner Aktivierung
  jetzt Bundle-Aktivierung.

### Stufe 4 — Decay-Policy + Trigger-Anschluss (1 Tag)
- `BundleDecayPolicy` mit `idleTurnsThreshold` und `bundleHardCap`.
- Aufrufe in `TopicRecompactionService`, `ModeSwitcher`, `RecipeApplier`,
  `ProcessResumeHandler`.

### Stufe 5 — Recipe-`bundleConfig` (0,5 Tage)
- Parsing in `RecipeResolver`.
- `preActivated`-Anwendung beim Process-Spawn.

### Stufe 6 — Tests (1 Tag)
```java
@Test void describeToolPromotesEntireBundle();
@Test void bundleStaysAliveWhileAnyToolIsUsed();
@Test void decayHappensOnlyOnCacheBreakEvents();
@Test void hardCapEvictsLeastRecentlyUsedBundle();
@Test void preActivatedBundleIsAvailableFromFirstTurn();
```

Plus Integration-Test in `qa/ai-test/`: Eddie-Process mit explizitem
RAG-Workflow, Assertion auf Trace dass nach erstem `describe_tool` alle
RAG-Tools im nächsten Schema-Block stehen.

### Stufe 7 — Insights-Anbindung (optional, 0,5 Tage)
- Bundle-Activation-Events im Telemetry-Stream (`brain-context-assembler.md`).
- Counter `bundle_promoted_total`, `bundle_decayed_total`, Histogram
  `bundle_active_lifetime_turns`. Hilft bei der Frage, ob
  `idleTurnsThreshold` richtig gewählt ist.

**Gesamt-Aufwand:** 4–5 Tage. Setzt voraus, dass
`tool-schema-deferral.md` Stufe 1–4 implementiert sind (Tool-Labels
existieren, deferred-Klassifikation steht).

## 8. Trade-offs

### 8.1 Über-Promotion

Wenn ein Bundle viele Tools enthält (z.B. `@rag` mit 8 Tools), bläst
eine Bundle-Aktivierung den Tool-Schema-Block deutlich auf. Bei
schlechter Klassifikation könnte das Caching-Gewinne fressen.

Gegenmaßnahme: Bundle-Größe per Insights monitoren. Bundles >10 Tools
sollten in Sub-Bundles geteilt werden (`@rag:write`, `@rag:read`).

### 8.2 Konflikt mit Recipe-`allowedToolsAdd`

Recipe kann ein einzelnes Tool aus `@rag` per `allowedToolsAdd`
schon zu primary hochziehen. Bundle-Aktivierung für `@rag` würde die
übrigen Tools nochmal als deferred-aktiviert tracken — doppelt
gemoppelt, aber konsistent. `visibleTools()` macht ein `distinct()` auf
Tool-Namen.

### 8.3 Bundle-Hopping kleiner Modelle

`default:fast`-Triage-Calls könnten anfangen, mehrere Bundles
hintereinander zu aktivieren, ohne sie wirklich zu brauchen — pro
Aktivierung ein Cache-Miss. Lösung wie bei Tool-Deferral
(`tool-schema-deferral.md` §9.2): Triage-Calls auf small models
deaktivieren Bundle-Promotion (`bundleConfig.enabled: false` im Recipe).

### 8.4 Sticky-Promotion vs. False Positive

Modell könnte aus Neugier `describe_tool("kit_status")` aufrufen, ohne
das Bundle wirklich zu brauchen — alle `@kit`-Tools sind dann für 10
Turns drin. Akzeptiert: Cache-Cost ist überschaubar, und wenn das
Bundle wirklich nicht genutzt wird, fliegt es beim nächsten
Compaction-Punkt raus.

## 9. Offene Punkte

### 9.1 Bundle-Hierarchie

Sollten Bundles geschachtelt sein? (`@rag:write` ⊂ `@rag`)
Aktuell: flach, einfach. Geschachtelte Bundles erst, wenn ein konkretes
Bundle >10 Tools erreicht. Nicht in v1.

### 9.2 Cross-Process-Bundle-State pro Tenant

Wenn ein Tenant ein Bundle (`@rag`) in 90% seiner Processes nutzt:
könnte das Bundle tenant-weit „warm" sein und bei Process-Spawn schon
preActivated werden. Spart Roundtrips. Vermutlich nur relevant in
großen Deployments — Tuning-Feature, nicht in v1.

### 9.3 Decay-Threshold-Tuning

`idleTurnsThreshold: 10` ist Bauchgefühl. Nach Stufe 7 (Insights)
Histogramm auswerten und ggf. anpassen. Wahrscheinlich liegt der Sweet
Spot zwischen 5 und 20 Turns; abhängig von typischer Session-Länge.

### 9.4 Web-UI: Bundle-Visibility

Soll der Chat-Editor in `vance-face` sichtbar machen, welche Bundles
gerade aktiv sind? Aktuell: nein, das ist Brain-internes State. Wenn
sich herausstellt, dass User wissen wollen warum ein Tool plötzlich
verfügbar/weg ist, später nachziehen.

## 10. Referenz

- `planning/rejected/tool-schema-deferral.md` — Grundlage (per-Tool-Deferral,
  Discovery-Block, Recipe-Filter §14)
- `planning/archive/prompt-caching.md` — Cache-Marker-Layout, Tool-Schema-Block
  als Cache-Boundary (§4)
- `planning/archive/topic-recompaction.md` — Compaction als Decay-Trigger
- `planning/archive/arthur-plan-mode.md` — Mode-Switch als Decay-Trigger
- `specification/public/server-tools.md` §6 — Tool-Labels und Selektor-Syntax
- Memory: `mongo_map_keys.md` — Punkte in Map-Keys vermeiden
  (`sanitize(label)` in §5.2)
