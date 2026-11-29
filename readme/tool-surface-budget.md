# Tool-Surface-Budget — Implementierung

> Gebaut 2026-08-12. Spec: [`specification/public/server-tools.md` §14](../specification/public/server-tools.md).
> Design-Historie und offene Punkte: `planning/archive/tool-surface-budget.md`.

Hält das per-Turn-Tool-Manifest innerhalb zweier Budgets: der harten
`tools`-Array-Grenze, die OpenAI-Wire-Endpoints per Request-Validierung
erzwingen, und eines weichen Token-Budgets für die Schemas
(`vance.tools.budget.max-schema-tokens`, Default 20000). Auslöser war ein
Produktionsfehler: 163 Tool-Schemas gegen ein Limit von 128, HTTP 400, beide
Chain-Einträge verbrannt, Turn ohne Antwort.

## Dateien

| Datei | Rolle |
|---|---|
| `vance-brain/.../ai/ModelInfo.java` | neues Feld `maxTools` (`@Nullable Integer`, 0/negativ ⇒ `null`); Legacy-Konstruktor ohne das Feld bleibt für die vorhandenen Call-Sites |
| `vance-brain/.../ai/ModelCatalog.java` | parst `maxTools` aus dem Modell-Document, fällt auf das Provider-Sidecar (`_provider.yaml`) zurück; `providerSpec(...)` reicht das Sidecar in `buildInfo` |
| `vance-defaults/_vance/model/openai/_provider.yaml` | `maxTools: 128` für alle OpenAI-Wire-Instanzen (bundled) |
| `vance-brain/.../ai/ToolLimitError.java` | erkennt „too many tools" providerunabhängig, parst die Zahl, faltet die Cause-Chain zu einem Text |
| `vance-brain/.../ai/ToolLimitLearner.java` | Hook-Interface; `EngineChatFactory` bindet es wie `userNotifier` / `llmTraceWriter` |
| `vance-brain/.../ai/ResilientStreamingChatModel.java` | erkennt den Fall **vor** der Retry-Policy, meldet ans Lernen und **bricht ab statt die Chain weiterzuschalten** |
| `vance-brain/.../tools/budget/ObservedToolLimitRegistry.java` | lernt das echte Limit pro `providerInstance:modelName` (in-memory, per Pod), Versions-Counter für Cache-Invalidierung |
| `vance-brain/.../tools/budget/ToolBudgetService.java` | `min` über Primary + `fallbackModels`, gemischt mit dem gelernten Wert; memoisiert 2 min bzw. bis der Registry-Counter springt |
| `vance-brain/.../tools/budget/ToolFamily.java` | Familien-Ableitung: Pack-Prefix vor `__`, sonst erstes `_`-Segment |
| `vance-brain/.../tools/budget/ToolTriage.java` | reine Funktion: demotiert ganze Familien bis das Surface passt |
| `vance-brain/.../tools/budget/ToolBudget.java` | Limit + Reserve + Messsignale (Aktivierungs-Zeitstempel, Nachfrage-Zähler) |
| `vance-brain/.../tools/budget/ToolBudgetProperties.java` | `vance.tools.budget.*` |
| `vance-brain/.../tools/ContextToolsApi.java` | Budget-Stufe am Ende von `classify`, inkl. Materialisierung für unrestricted Engines; `withBudget` trägt Limit + Hints an der Surface mit, `withAdditional` justiert über `refitToBudget` nach; Log |
| `vance-brain/.../tools/ToolInvocationListeners.java` | Composite + Usage-Recorder (Progress-Pings und Zählung bleiben getrennte Concerns) |
| `vance-shared/.../toolusage/` | `ToolUsageDocument` / `ToolUsageRepository` / `ToolUsageService` — Collection `tool_usage_stats`, Schlüssel inkl. `recipeName` |
| `vance-brain/.../recipe/` | `allowedToolsKeep` / `allowedToolsDropFirst` durch `ResolvedRecipe`, `ProfileBlock`, `RecipeModeBlock`, `RecipeLoader`, `RecipeResolver.ToolFilter` |
| `vance-defaults/_vance/recipes/arthur.yaml` | erste Anwendung: App-Query-Familien als `allowedToolsDropFirst`, Chat-/Delegations-Kern als `allowedToolsKeep` |
| `vance-api/.../insights/ToolUsage{Role,Entry}InsightsDto.java` + `InsightsAdminController#listToolUsage` | REST `GET /brain/{tenant}/admin/projects/{project}/insights/tool-usage` — Zähler nach Rolle gruppiert |
| `client/packages/vance-face/src/insights/ToolUsageTab.vue` | Insights-Tab „Tool Usage": pro Rolle eine Tabelle (Calls, Discovery-Lookups, Demand-Balken, letzte Nutzung), Filter über Tool/Familie |

## Ablauf pro Turn

1. `DefaultThinkEngineContext.tools()` liest die Aktivierungen **mit Zeitstempel**
   (`liveActivations()` — vorher nur die Namen) und holt Budget + Familien-Hints
   vom `ToolBudgetService`.
2. `ContextToolsApi.classify(...)` macht wie bisher Role-Gate → Profile-Gate →
   Remove → Add → Defer → Floor.
3. Ist `primary ∪ activated` größer als `maxTools − reserved` oder übersteigen
   die geschätzten Schema-Tokens (4 Zeichen je Token,
   `ContextToolsApi.withSchemaSizes`) das Token-Budget, ruft
   `classify` `ToolTriage.apply(...)`. Demotierte Namen wandern in den
   deferred-Bucket derselben `Classification` — der Allow-Set bleibt unberührt,
   die Discovery-Zeile bleibt stehen.
4. Log: INFO mit Vorher/Nachher-Zahlen und den betroffenen Familien, TRACE mit
   jedem demotierten Tool in Demotions-Reihenfolge plus dem behaltenen Set.

Fällt in Schritt 1 die Limit-Ermittlung aus (Alias nicht auflösbar,
Katalog-Lookup wirft), gibt es keine Anzahl-Grenze; das Token-Budget wirkt
unabhängig davon. Mit `max-schema-tokens: 0` und ohne Limit läuft alles ohne
Budget.

## Rangordnung

Grobe Klasse zuerst, gemessene Nachfrage nur innerhalb einer Klasse:
`mandatory` → `activated` → `keep` → `add` → built-in → pack → `dropFirst`.
Innerhalb einer Klasse: jüngste Aktivierung, dann höhere Nachfrage, dann
Familienname (damit gleiche Eingabe dasselbe Ergebnis liefert).

Zwei Feinheiten, die im Code stehen und leicht übersehen werden:

- **Ein namentlicher Hinweis schneidet ein Tool aus seiner Familie heraus.** Die
  Gruppierung ist `(Klasse, Familie)`, nicht nur Familie — `doc_note_add` in
  `dropFirst` trennt sich von `doc_*`, statt die Familie mitzuziehen.
- **Das Ranking entscheidet Mitgliedschaft, nicht Sortierung.** Das gesendete
  Array bleibt alphabetisch (`visibleResolved`), weil daran die
  Prompt-Cache-Prefix-Stabilität hängt.

Zwei Regeln des Token-Budgets: aktivierte Tools bleiben unabhängig von ihrer
Größe (die Anzahl-Grenze gilt auch für sie), und der Floor wird nie demotiert.

## Zählung

`tool_usage_stats` pro `(tenantId, projectId, recipeName, toolName)`,
`$inc`-Upserts, best-effort (ein verlorener Zähler darf keinen Tool-Call
kippen). Der **`recipeName` gehört in den Schlüssel**, weil die Nachfrage
rollen-spezifisch ist: ein Coding-Worker mit 153 `file_read` sagt nichts über
den Bedarf des Chat-Orchestrators.

- `calls` — erfolgreiche Dispatches, über den Composite-Listener in
  `ThinkEngineService`. **Ohne** die delegierte Hälfte eines Wrapper-Calls:
  `ToolInvocationListener.beforeDelegate`/`afterDelegate` wirken per Default wie
  die normalen Hooks (Progress-Pings unverändert), der Zähler legt sie still.
- `discoveryHits` — `tool_description`-Lookups, in `ToolDescriptionTool.describe`.
  Ohne diesen Zähler wäre das Budget selbstverstärkend: was demotiert ist, wird
  seltener gerufen und bliebe demotiert.

Schlüssel ist `(tenantId, projectId, recipeName, toolName)` — Rolle first, Engine
als Fallback, `_unknown` wenn nichts zuzuordnen ist. Der Rollen-Schlüssel kam
wenige Stunden nach der ersten Fassung; die eine Instanz mit dem alten,
projekt-scoped Unique-Index wurde von Hand geleert, eine Migration braucht es
dafür nicht (die Collection war nie released, jede andere DB legt direkt den
neuen Index an). `ThinkEngineService.usageRole`,
`ToolBudgetService.usageRole` und `ToolDescriptionTool.usageRole` müssen dieselbe
Ableitung fahren, sonst liest die Triage an den Schreibern vorbei.

Lesend: `demandByTool(tenant, project, recipe)` = `calls + discoveryHits`, 5 min
memoisiert (die Zahlen brechen nur Gleichstände, und `tools()` läuft pro
Action-Loop-Iteration). Für Menschen: `listByProject` (nicht memoisiert, kein
Hot-Path) hinter dem Insights-Tab **Tool Usage** — dort sieht man pro Rolle,
was tatsächlich benutzt wurde, inklusive der Discovery-Spalte, die zeigt, ob ein
demotiertes Tool nachgefragt wird.

## Der Discovery-Block ist zweigeteilt

Ein demotiertes Tool bleibt sichtbar — aber **nicht im cache-verankerten Teil des
Prompts**. `discoveryBlockMarkdown()` rendert nur den stabilen Teil,
`demotedDiscoveryBlockMarkdown()` die vom Budget demotierten Namen; Arthur hängt
den zweiten als `VanceSystemMessage.dynamic` an. Grund: welche Familien demotiert
werden, ändert sich mit der gemessenen Nachfrage, also von Turn zu Turn. Stünden
sie im statischen Prefix, würde jede Demotion das Neulesen von Engine-Prompt +
Recipe-Prefix + Manual-Hooks erzwingen — und damit genau die Eigenschaft
zerstören, für die das Array überhaupt alphabetisch sortiert wird.

## Was bewusst *nicht* gebaut ist

- **Keine Retention auf `tool_usage_stats`.** Die Collection wächst mit
  `(tenant, projekt, recipe, tool)` und damit gegen eine endliche Obergrenze, nicht
  mit der Zeit; die Werte sind außerdem *vergleichend* gemeint — ein Prune würde
  die Ordnung verzerren, nicht nur kürzen. Wenn ein Pruning kommt, gehört es an
  den Projekt-Lösch-Pfad, den es im Baum noch nicht gibt.
- **Kein In-Place-Retry desselben Turns.** Der Resilient-Layer lernt das Limit und
  bricht mit klarer Meldung ab; der nächste Turn schneidet passend. Ein
  Mid-Flight-Rebuild hätte die Ranking-Information in den AI-Layer gezogen, wo sie
  nicht hingehört.
- **Kein `priority`-Feld an `Tool` / `ServerToolDocument`.** 343 Tool-Klassen zu
  annotieren wäre viel Fleischarbeit für den Versuch, Wichtigkeit statisch
  festzuschreiben. Die Ableitung plus zwei Property-Listen und die Recipe-Felder
  decken die bekannten Fälle.
- **Kein separater Check im Aktivierungspfad.** Aktivierungen laufen durch dieselbe
  Triage-Stufe im nächsten `classify`; jenseits von `max-activated-tools` verlieren
  die ältesten ihre Vorrangklasse, statt hart wegzufallen.
- **Kein stehendes Headroom-Polster.** `activation-headroom` ist 0. Beide Pfade, die
  das Manifest nach der Klassifikation vergrößern, justieren selbst nach: die
  Aktivierung über das nächste `classify`, `withAdditional` über `refitToBudget`.
  Reserviert bleibt nur der Slot für das außerhalb angehängte Engine-Action-Tool,
  also 127 von 128.


## Turn-Stabilität (2026-09-17)

Nachbesserung aus `planning/archive/tool-surface-stability.md`: alphabetische Sortierung
und zweigeteilter Discovery-Block stabilisieren den Token-Strom nicht allein —
Mitgliedschafts-Änderungen busten den Präfix-Cache des OpenAI-Wire, denn dort
steht das `tools`-Array am Anfang des Token-Stroms. Drei Ergänzungen:

- **Demand-Snapshot pro Process** — `ToolBudgetService.frozenDemand()` pinnt die
  Nachfrage-Zahlen pro `(tenant, processId, role)` für die Lebensdauer des Processes
  (LRU wie der Limit-Cache). Vorher re-rankte jedes Turn mit den nach jedem Tool-Call
  mutierten Zählern und flippte dadurch das demotierte Set; jetzt entscheidet der
  einmalige Cut mit den Inputs der ersten Fläche. Live bleiben Limit (Learn =
  Neu-Frierung), Aktivierungs-Recency (Wachstum) und der Mode-Filter (Plan-Mode).
  Ein neuer Process sampelt frisch.
- **Pack-Materialisierung gecacht** — `ServerToolRegistry.ResolvedTool` hält das
  materialisierte Pack-Listing pro `(Config, User-Scope)` 60 s und liefert bei einem
  Materialisierungs-Fehler die letzte gute Liste statt die Fläche still zu verkleinern
  (die Fläche ist eine Deklaration, kein Liveness-Probe). Nie materialisierte Packs
  fallen weiterhin per Fail-Open raus. Konfigurations-Changes droppen den Cache per
  Entry-Austausch (Reload/Bootstrap bauen neue Instanzen).
- **Drift messbar im Trace** — `LlmTraceRecorder` schreibt `toolsCount`/`toolsBytes`
  auf die erste Zeile jedes Round-Trips; `estimateToolsBytes` ist deterministisch,
  gleiche Fläche ⇒ gleiche Zahl. Verifikationsmetrik: `cacheReadTokens` im Ledger
  muss bei zwei konsekutiven Turns desselben Processes ansteigen.

Offen (B4): Health-Suffixe an Tool-Beschreibungen (`primaryAsLc4j` +
`ToolHealthService`) ändern Schemas mid-process — Verschieben in den dynamischen
Discovery-Block ist der verbleibende Schritt.

## Tests

`ToolTriageTest` (Kernlogik: Familien-Granularität, Floor-Immunität,
Aktivierungs-Cap, Hints, Determinismus), `ToolFamilyTest`, `ToolBudgetServiceTest`
(Minimum über die Chain, Lernen, Fail-open), `ObservedToolLimitRegistryTest`,
`ToolLimitErrorTest` (Original-Fehlerbodies), `ResilientStreamingChatModelToolLimitTest`
(kein Chain-Advance; normale 400er weiterhin mit Advance), Budget-Fälle in
`ContextToolsApiClassifyTest`, `maxTools`-Fälle in `ModelCatalogTest`,
Prioritäts-Union in `RecipeResolverModeFilterTest`; Turn-Stabilität in
`ToolBudgetServiceTest` (Demand-Freeze), `ServerToolRegistryTest`
(Materialisierungs-Cache, Stale-on-Error) und `LlmTraceRecorderTest`
(toolsCount/toolsBytes auf der ersten Turn-Zeile).
