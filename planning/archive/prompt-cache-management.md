# Plan — Prompt-Cache-Management: Anthropic-Steuerung behalten, Messung generisch machen

> **Status:** S1–S6 umgesetzt und live abgenommen (2026-10-05 — S6 über Anthropic-Wire-Gateway abgenommen, `PromptCacheAcceptanceE2ETest`); S7 optional. Hervorgegangen aus der Insights-Analyse
> vom **2026-10-05** (`insights.html?view=cache-stats`, Prozess
> `6a8c19a9c5bad973753a5d95`): der Cache-Tab *sieht* Anthropic-only aus, die
> Usage-Tab trackt Cache-Hit-Rates aber für alle Anbieter. Die Analyse zeigt:
> die **Messung** ist seit `83aec30ce` (2026-09-17) provider-agnostisch, nur
> Wording, Dokumentation und zwei Auswertungs-Lücken sind liegengeblieben —
> und der **größte Sparhebel** (Cache der Message-History) fehlt komplett.
>
> Spec: `specification/public/prompt-caching.md`
> Verwandt: `planning/archive/tool-surface-stability.md` (OpenAI-Präfix-Cache),
> `planning/archive/cache-layout-migration.md` (STATIC/DYNAMIC-System-Blöcke)
>
> **Entschieden (2026-10-05):** die offenen Punkte P1–P4 (Antworten des
> Users, Details in §5) — P1 ein Rechenweg über Response-Metadata, P2 wie
> heute, P3 ja (S3a), P4 ohne Anthropic-Key / Abnahme über Unit-Tests.

## 0. Auslöser

Frage des Users (2026-10-05): „In Insights werden Cache-Infos ausgegeben, die
scheinen nur für Anthropic zu sein. Haben wir für Anthropic ein eigenes Cache
Management? Aber wir tracken doch auch für andere Anbiete die Cache-Hit-Rates.
Ist hier ggf. etwas auseinandergelaufen?"

Antwort in Kurzform (dieser Plan macht daraus Arbeit):

1. **Eigenes Cache-Management für Anthropic: ja, das gibt es und es bleibt
   nötig.** Anthropic cacht nur an explizit markierten Stellen; unsere
   Engine-Prompts haben dynamische System-Blöcke, die jede Automatik
   zunichtemachen würden (siehe D1/D2).
2. **Cache-Messung für alle Anbiete: ja, die gibt es auch** — auf zwei Ebenen
   (Ledger + Trace). „Anthropic-only" ist ein **Textproblem**, kein Datenproblem.
3. **Auseinandergelaufen ist einiges** — B1–B6 unten, priorisiert in §4.

## 1. Ausgangslage — zwei Ebenen, absichtlich getrennt

| Ebene | Zweck | Umfang | Code |
|---|---|---|---|
| **Management** (Anthropic-explizit) | `cache_control`-Marker setzen, TTL wählen, Cache freischalten/sperren | Anthropic-Direct-Adapter; OpenAI/Gemini cachen provider-seitig implizit | `vance-brain/ai/anthropic/*`, `CacheBoundary`, `CacheTtl`, `SystemBlockKind`, `AiChatOptions`, `EngineChatFactory.applyDefaults` |
| **Messung** (provider-agnostisch) | Zählen, was der Provider an Cache-Reads/-Writes meldet — plus Schätzung für Gateways, die nicht aufschlüsseln | alle Wires | zwei Auswertungs-Pfade, s.u. |

Messpfad 1 — **Ledger** (`llm_usage_records`, `llm_usage_daily`), pro
Provider/Modell, mit Kosten:

```
UsageAccounting → UsageMeasurement → LedgerUsageSink → LlmUsageService
  → LlmUsageDocument / LlmUsageDailyDocument → UsageBucketDto
  → Insights „Usage/Cost"-Tab (UsageCostTab / UsageBreakdownTable)
```

Felder: `cacheReadTokens`, `cacheWriteTokens`, `implicitCacheReadTokens`
(Schätzung des `ImplicitCacheEstimator` für tail-billing Gateways), plus
`costCacheRead`/`costCacheWrite`.

Messpfad 2 — **Trace** (`llm_traces`), pro Process/Round-Trip:

```
LoggingChatModel/LoggingStreamingChatModel → LlmTraceWriter
  → LlmTraceRecorder.recordResponse → LlmTraceDocument
  → LlmTraceService.cacheStatsByProcess → InsightsAdminController.getCacheStats
  → CacheStatsDto → Insights „Cache"-Tab (CacheStatsTab)
```

Felder: `cacheCreationInputTokens`, `cacheReadInputTokens`, `hitRate`.

Der Provider-agnostische Kern ist `CacheAwareTokenUsage` +
`CacheAwareTokenUsageAdapter` (normalisiert OpenAI
`input_tokens_details.cached_tokens` und Gemini `cached_content_token_count`
in den additiven Anthropic-Vertrag, inkl. Zähl-Korrektur: OpenAI/Gemini zählen
die cached Tokens **in** `prompt_tokens`, Anthropic additiv).
Verdrahtet in `AbstractChatProvider.createChat`:
`withAccounting(withCacheAwareUsage(mergeSystemMessages(buildModels(...))))`
— also innerhalb von Accounting, damit das Ledger die bereinigten Zahlen
abrechnet. Commit `83aec30ce`, 2026-09-17.

## 2. Befunde (alle belegt)

### B1 — „Anthropic-spezifisch" steht überall im Wording, ist aber falsch

Seit `83aec30ce` liefert jeder Wire Cache-Counter, der welche meldet. Die
Texte behaupten das Gegenteil:

| Datei | Stelle | Text |
|---|---|---|
| `client/packages/vance-face/src/i18n/en.ts:2103` / `de.ts:2113` | `insights.cacheStats.emptyBody` | „Cache tracking is Anthropic-specific today" / „Cache-Tracking ist heute Anthropic-spezifisch" |
| `en.ts:2107` / `de.ts:2117` | `headlineHint` | „…served from the Anthropic prompt cache" |
| `vance-api/.../insights/CacheStatsDto.java` | Javadoc-Klasse | „Aggregated Anthropic prompt-cache statistics … populated by `AnthropicResponseMapper`" |
| `vance-shared/.../llmtrace/LlmTraceDocument.java` | Feldkommentare | „Tokens written to the Anthropic prompt cache … only populated … for cache-aware providers (Anthropic)" |
| `vance-shared/.../llmtrace/LlmTraceService.java` | `cacheStatsByProcess` | „Aggregate Anthropic cache-token counters" |
| `vance-brain/.../insights/InsightsAdminController.java` | `getCacheStats` | „Aggregated Anthropic cache statistics" |
| `client/.../insights/InsightsApp.vue:1478` | Template-Kommentar | „aggregated Anthropic prompt-cache hit rate" |
| `specification/public/prompt-caching.md` | Intro + §7.2 | „Andere Provider (Gemini, Embedding) ignorieren die Cache-Konfiguration heute", „Andere Provider lassen sie `null`" |

Das ist die Beobachtung des Users: der Tab *liest* sich Anthropic-only.
Ironie am Rande: §7.3 derselben Spec ist korrekt („Anthropic direkt,
OpenAI/Gemini via Bridge").

### B2 — Cache-Tab und Usage-Tab widersprechen sich

`CacheStatsDto`/`CacheStatsAccumulator` summieren nur
`cacheReadInputTokens`/`cacheCreationInputTokens`; **`implicitCacheReadTokens`
ist im Cache-Tab nicht sichtbar**, obwohl der Usage-Tab „≈ aus Cache
(geschätzt)" anzeigt. Im Dev-Bestand heißt das gleichzeitig „0,0 % Hit-Rate"
und „≈1,9 Mio. Tokens aus Cache (geschätzt)" — für einen Operator sieht das
nach kaputter Zählung aus, ist aber die bewusste Trennung Messung/Schätzung
(nie mischen), die nur in *einer* der beiden Sichten auftaucht.

### B3 — Trace-Rows tragen nie `providerModel`/`modelAlias`

`LlmTraceDocument.providerModel` und `.modelAlias` sind tote Felder:
`LlmTraceRecorder.baseEntry()` setzt nur tenant/session/process/engine/
turnId/sequence; `LoggingChatModel` kennt den `provider:model`-Namen, wirft
ihn aber nicht in die Row. Folge: `CacheStatsDto` hat keine
Provider-Dimension — der Cache-Tab kann nicht sagen, *welcher* Anbieter die
Zahlen liefert. Verstärkt B1.

### B4 — Datenlage Dev-Bestand (kein Bug, aber erklärt die Nullen)

Messung in `mongodb://localhost:27017/vance` am 2026-10-05:

- **7.795** OUTPUT-Trace-Rows, **0** mit gesetzten Cache-Feldern
  (`cacheReadInputTokens`/`cacheCreationInputTokens` durchgängig `missing`).
- `llm_usage_records` kennt nur `openai` (glm-5.2, deepseek-v4-*, kimi-k3,
  gpt-5.6-*), `gemini` (2.5-flash/pro), `coding-proxy` (coding-pro) —
  **keine Anthropic-Calls**, obwohl der Direct-Adapter im Classpath liegt.
- `cacheReadTokens`/`cacheWriteTokens` = 0 über alle Provider; nur
  `implicitCacheReadTokens` ist gesetzt (deepseek-v4-pro **14,9 Mio.**,
  coding-proxy 0,8 Mio. am 04.10.) — die Gateways rechnen Tail ab und
  schlüsseln nicht auf.
- Der angeschauten Prozess-URL liegt ein Lauf vom **24.08.2026** zugrunde,
  also *vor* `83aec30ce` — damals war die Zählung tatsächlich Anthropic-only.

Ergänzend aus `planning/archive/tool-surface-stability.md`: Cortecs/DeepSeek
*meldden* in Roh-Tests `cached_tokens` (2.048 von 2.176) — die Vance-Pipeline
bucht trotzdem 0, weil der volatile `tools`-Array-Präfix den impliziten
OpenAI-Cache permanent bustet. Das ist derselbe Effekt wie B6, nur
provider-seitig.

### B5 — 1h-Writes werden zum halben Preis abgerechnet

Anthropic unterscheidet `ephemeral_5m_input_tokens` (1,25×) und
`ephemeral_1h_input_tokens` (2×) in `usage.cache_creation.{…}`;
`cache_creation_input_tokens` ist deren Summe. Wir lesen nur die Summe
(`AnthropicResponseMapper`, ~Zeile 145) und buchen einen einzigen
`priceCacheWritePerMTok`. Damit sind die 1h-Allowlist-Recipes
(`ai.cacheTtl.long`) um bis zu **2× unterkalkuliert**.

**Nachtrag (bei der Umsetzung gefunden):** der Tages-Bucket hat `cacheWriteTokens` nie mitgezählt — die `$inc`-Liste in `LlmUsageService.incrementDaily` sprang von `cacheReadTokens` direkt zu `implicitCacheReadTokens`. Jede Cache-Write-Last stand also als 0 in den Reports, während die Detail-Rows die Zahl trugen. Gefixt in S4, Test `dayBucket_incrementsTheWriteCountersAlongsideTheReadOnes`.

### B6 — Die Message-History wird nie gecacht (der große Hebel)

`AnthropicRequestMapper` setzt Marker auf den letzten **STATIC**-System-Block,
das letzte Tool und den letzten Attachments-Block einer multimodalen
User-Message — **nie auf die Message-History**. Cache-Writes entstehen laut
Anthropic-Doku *nur an Breakpoints*; ohne Marker auf dem letzten Block jeder
Runde wird der wachsende Kontext pro Turn/Tool-Loop-Iteration zum vollen
Input-Preis abgerechnet. Bei 40–100k Kontext und 10–20 Iterationen ist das
der mit Abstand größte Posten — und der Doku-Standardfall
(„Continuing a multi-turn conversation") macht daraus 0,1×.

Hindernis: jede Mutation der dynamischen System-Blöcke (Skills,
Working-Memory, Todo, Mode — Spec §5, Positionen 4–7) invalidiert laut
Anthropic-Invalidationstabelle den System- **und** den Message-Cache. Ein
Marker auf dem letzten History-Block liefert also genau dann 0 % Treffer,
wenn sich der System-Tail pro Turn ändert. Deshalb ist B6 **an die
System-Stabilität gekoppelt** (Phase 2, Schritt S6), nicht isoliert machbar.

## 3. Entscheidungen

### D1 — Eigenes Cache-Management für Anthropic bleibt

Anthropic cached nicht automatisch an sinnvollen Stellen: ohne explizite
Marker gibt es keinen Cache, und mit dem automatischen Marker (top-level
`cache_control`, Breakpoint wandert auf den letzten Block) landet der
Breakpoint exakt auf dem sich änderten System-Tail → 0 % Treffer. Unsere
Steuerung (`CacheBoundary`, `SystemBlockKind`-Marker auf dem letzten
*statischen* Block, alphabetisch sortierte Tools, byte-stabile Schemas,
TTL-Allowlist, drei Kill-Schalter) ist damit keine historische
Eigenbaulast, sondern die Voraussetzung dafür, dass der Cache überhaupt
trifft. **Keine Abschaffung, keine Ablösung durch Automatic Caching.**

### D2 — Automatic Caching wird nicht übernommen (Stand 2026-10)

Das top-level `cache_control` („automatic caching", empfohlen für einfache
Multi-Turn-Chats) ist mit expliziten Breakpoints kombinierbar, belegt aber
einen der 4 Slots und hilft uns nichts, solange das `system`-Array pro Turn
mutiert (System-Änderung invalidiert alles hinter sich). Nachgelagerte
Option, wenn S6 die System-Stabilität herstellt — dann aber vermutlich als
zusätzlicher Breakpoint auf dem letzten History-Block (B6), nicht als
Automatik.

### D3 — History-Breakpoint als Phase 2, gekoppelt an System-Stabilität · ✅ entschieden 2026-10-05 (P5–P8)

Neuer `CacheBoundary`-Wert `SYSTEM_AND_TOOLS_AND_TAIL`: Marker zusätzlich auf dem
letzten Content-Block der History pro Runde. Voraussetzung: das `system`-Array muss
bit-stabil über Turns sein — jede Änderung an `system` invalidiert bei Anthropic auch
den Message-Cache. Die dynamischen Blöcke (Skills, Working-Memory, Todo, Mode)
wandern deshalb raus aus dem Top-Level-`system`.

**Entscheidungen (2026-10-05, nachgereicht als P5–P8):**

- **P5 (Umzug im Mapper, nicht in den Engines).** Die dynamischen Blöcke hängt der
  `AnthropicRequestMapper` als trailing `{role:"system"}`-Messages **hinter** den
  History-Marker an (Doku-Pattern für dynamische Blöcke neben gecachter Konversation).
  Engines bleiben unverändert — was dynamisch ist, entscheidet `SystemBlockKind`
  (STATIC vs. alles andere). Damit ist die ursprünglich geplante Engine-Migration
  (Arthur/Eddie/Frankie/Ford/StructuredAction) gegenstandslos.
- **P6 (Modell-Gate als `ModelCapability.MID_CONVERSATION_SYSTEM`).** Nur Modelle, die
  Mid-Conversation-System-Messages akzeptieren, bekommen das neue Layout; die
  Capability wird **explizit** in `ai-model-catalog.md` deklariert — kein Raten aus dem
  Modell-Namen, eine falsche Annahme ist ein harter 400 auf jedem Call. Unterstützt
  laut Doku (Stand 2026-10): Opus 4.8, Opus 5/5.5, Sonnet 5.5, Fable 5/5.1, Mythos
  5/5.1 — **nicht** Haiku, nicht die 4.x-Familien, nicht Sonnet 5. Keines der
  gebündelten Modelle (Haiku 4.5, Sonnet 4.5, Opus 4) trägt die Capability → Feature
  gebaut und getestet, aber dormant; Aktivierung = eine YAML-Zeile.
- **P7 (Default `…_TAIL`, automatische Demotion).** Der Boundary ist ab Werk
  `SYSTEM_AND_TOOLS_AND_TAIL`; ohne Capability demoted der Mapper auf `SYSTEM_AND_TOOLS`
  (heutiges Layout). Denn ein Marker vor einem mutierenden System-Tail ist schlimmer
  als keiner: jeder Turn schreibt eine frische Full-Prefix-Entry (~1,25× statt 1×).
- **P8 (ein Marker, Compaction akzeptiert).** Keine Marker-Stufen: die API vergibt
  Write-Credits nur für gesetzte Marker, und das Segment hinter dem History-Marker ist
  leer. Ein zweiter Marker am älteren Ende eines ≥20-Block-Fensters (Lookback-Limit
  der API) bleibt Option für später. Compaction/Rewrite der Historie macht den
  History-Treffer tot (nächster Turn schreibt neu) — akzeptiert, die Schreibseite ist
  vom Rewriting ohnehin betroffen. Live-Abnahme ohne Key wie überall (P4):
  aufgezeichnete Payloads in Unit-Tests, Hit-Rate-Messung nachzuholen.

### D4 — 1h/5m-Write-Split wird abgerechnet

`usage.cache_creation.ephemeral_{5m,1h}_input_tokens` aus
`_additionalProperties` lesen, getrennt ablegen und abpreisen (1h = 2×).
Klein, unabhängig, sofort sinnvoll — die Allowlist existiert ja schon.

## 4. Schritte

Alle Schritte ohne eigenen Vermerk sind „offen". Java-Änderungen bekommen
Unit-Tests mit, TS entsteht neu über die `@GenerateTypeScript`-Generierung
(`wb build`).

### S1 — Wording/Dokumentation an die Realität angleichen (B1) · ✅ erledigt 2026-10-05

Aufwand: 0,5 Tag. Voraussetzung: keine.

- `client/packages/vance-face/src/i18n/en.ts` + `de.ts`
  (`insights.cacheStats.*`): Aussage „Cache-Tracking ist
  provider-agnostisch; *gesteuert* wird nur Anthropic-Caching (Marker/TTL),
  OpenAI/Gemini cachen implizit und melden ggf. eigene Counter".
  `emptyBody` zusätzlich um den Fall „Provider meldet keine Cache-Tokens"
  vs. „tracing.llm aus" vs. „Call unter der Mindest-Cache-Länge" erweitern
  (512–4.096 Tokens je Modell — kleine LightLlm-Calls cachen nie).
- Javdocs: `CacheStatsDto`, `LlmTraceDocument` (Feldkommentare),
  `LlmTraceService.cacheStatsByProcess`, `InsightsAdminController.getCacheStats`
- Template-Kommentar `InsightsApp.vue:1478`
- Spec `specification/public/prompt-caching.md`: Intro (Management vs.
  Messung trennen), §7.2 („andere Provider lassen sie `null`" → „nur wenn der
  Provider keine Counter meldet; OpenAI/Gemini werden über
  `CacheAwareTokenUsageAdapter` normalisiert"), §10.4 (UI existiert inzwischen).
- Prüfen: `agent/subsystems.md` hat ggf. einen Prompt-Cache-Abschnitt, der
  mitzieht (Regel: eine Autorität pro Fläche).

### S2 — `implicitCacheReadTokens` in den Cache-Tab (B2) · ✅ erledigt 2026-10-05

Aufwand: 0,5 Tag. Voraussetzung: keine.

- `CacheStatsDto`: Feld `implicitCacheReadTokens` (ergänzt, nie gemischt)
  + optional `hitRateIncludingEstimate` (klar als ≈ gekennzeichnet).
- `LlmTraceService.CacheStatsAccumulator` + `LlmTraceRecorder.recordResponse`:
  der Trace bekommt dieselbe Schätzung wie das Ledger. **Entscheidung P1
  (2026-10-05): ein Rechenweg** — `UsageAccounting`/`ImplicitCacheEstimator`
  rechnet einmal, das Ergebnis geht über die Response-Metadata an den
  Recorder; kein zweiter Estimator-Lauf im Trace.
- `CacheStatsTab.vue`: zusätzliche Zeile „≈ aus Cache (geschätzt)" +
  `savingsHint` anpassen.
- Generated TS (`packages/generated/src/insights/CacheStatsDto.ts`) neu.

### S3 — `providerModel`/`modelAlias` im Trace befüllen (B3) · ✅ erledigt 2026-10-05

Aufwand: 0,5 Tag. Voraussetzung: keine.

- `LlmTraceRecorder.baseEntry()` (bzw. der `LlmTraceWriter`-Lambda in
  `EngineChatFactory`/`LightLlmServiceImpl`) bekommt den `provider:model`-
  Alias, den `LoggingChatModel` bereits führt.
- `CacheStatsDto` um eine Aufschlüsselung nach `providerModel` erweitern
  (kleine Liste `[{providerModel, cacheRead, cacheCreate, roundTrips}]`) —
  damit die Frage „nur Anthropic?" im Tab beantwortbar wird.
- Danach sind die bisher toten Felder in `LlmTraceDocument` belegt.

### S3a — Mindest-Cache-Länge im ModelCatalog abbilden (P3) · ✅ erledigt 2026-10-05

Aufwand: 0,5 Tag. Voraussetzung: keine. **Entscheidung P3 (2026-10-05): ja.**

- `ModelInfo`/`ModelCatalog`: Feld `minCacheableInputTokens` — Anthropic
  512–4.096 Tokens je Modell-Familie, andere Provider `null` (unbekannt/kein
  Limit). Die Doku-Werte wandern als Default ins Catalog-Modell, überschreibbar
  wie die anderen Modell-Fakten.
- `CacheStatsDto`/`CacheStatsTab.vue`: unterscheidbar machen zwischen „0 %,
  weil zu klein für den Cache“, „0 %, weil der Provider keine Counter meldet“
  und „tracing.llm aus“ — die Differenzierung liefert die Zahlen für die
  `emptyBody`-Texte aus S1 (S1 kann vorab generisch formuliert werden).

### S4 — 1h/5m-Write-Split abrechnen (B5, D4) · ✅ erledigt 2026-10-05

Aufwand: 1 Tag. Voraussetzung: keine.

- `AnthropicTokenUsage`: Felder `ephemeral5mInputTokens`/`ephemeral1hInputTokens`
  (aus `usage.cache_creation`), Summenfeld bleibt.
- `AnthropicResponseMapper`: `_additionalProperties` auslesen.
- `UsageMeasurement`/`UsageAccounting`/`LedgerUsageSink`/`LlmUsageService`/
  `LlmUsageDocument`/`LlmUsageDailyDocument`/`UsageBucketDto` +
  `LlmUsageReportService`: zwei Write-Zähler, zwei Preise
  (`priceCacheWritePerMTok` + `priceCacheWrite1hPerMTok` oder Multiplikator).
- Usage-Tab: getrennte Spalten („Cache write 5m" / „Cache write 1h").
- Fallback: fehlt das `cache_creation`-Objekt (alte SDKs/Proxies), bleibt der
  heutige Summen-Preis — also kein Verhalten ohne Daten.

### S5 — 1h-Beta-Header prüfen (Kleinigkeit) · ✅ entschieden 2026-10-05: Header bleibt, Gegencheck ohne Key offen

Aufwand: 0,25 Tag. `AnthropicDirectChatModel`/`AnthropicDirectStreamingChatModel`
setzen `anthropic-beta: extended-cache-ttl-2025-04-11` bei `CacheTtl.LONG_1H`.
Die Anthropic-Doku (Stand 2026-10) zeigt `ttl:"1h"` **ohne** Beta-Header →
vermutlich GA. Ohne Anthropic-Key (P4) ist der Live-Test nicht möglich —
Entscheidung über Doku/Release-Notes; Header im Zweifel behalten (unkritisch,
solange die API ihn akzeptiert), Nachtrag sobald ein Key existiert (Spec §3).

### S6 — (Phase 2) History-Breakpoint + System-Stabilität (B6, D3) · ✅ erledigt + live abgenommen 2026-10-05

**✅ erledigt 2026-10-05 — ohne Anthropic-Key gebaut, live abgenommen 2026-10-05 über ein Anthropic-Wire-Gateway (OpenRouter)** — Details und Zahlen siehe Spec
`prompt-caching.md` §10.6). Umgesetzt abweichend vom ursprünglichen Plan:
**keine Engine-Migration** (P5 — der Umzug der dynamischen Blöcke passiert im Mapper),
Modell-Gate als `ModelCapability.MID_CONVERSATION_SYSTEM` (P6), Default `…_TAIL` mit
automatischer Demotion (P7), ein Marker statt Stufen (P8). Code:
`CacheBoundary.SYSTEM_AND_TOOLS_AND_TAIL`, `AnthropicRequestMapper.placeTailMarker` +
trailing-`system`-Messages + uniforme Block-Form im Tail-Modus, `ModelInfo`-Threadung
durch die Anthropic-Modelle. Tests: `AnthropicRequestMapperTest` (Marker-Position,
Demotion, Tool-Loop, Block-Form), `ModelCatalogTest` (Capability-Parsing kebab-case).
Spec: §2 (Vier Stufen + Demotion), §5.0, §9.1, §10.6; Manual `ai-model-catalog.md`.
**Live-Abnahme 2026-10-05** (nachgereicht): über OpenRouters Anthropic-Messages-Endpunkt, weil ein direkter Anthropic-Key fehlt — `qa/ai-test/PromptCacheAcceptanceE2ETest` (`@Tag("manual")`), zwei Turns über den echten Produktweg: Write 4.958 → Read 4.958 trotz mutiertem Tail, 17 Token Nachschreib pro Turn, der umgezogene Tail erreicht das Modell. Dabei **zwei Altlasten des Direct-Adapters gefunden und gefixt**: (1) `messages` wurde nur als Additional-Body-Property geschrieben, das SDK verlangt das Feld aber typisiert — der Pfad war ohne Key nie live gefahren und starb clientseitig; Fix `AnthropicMessageParams` + Wire-Äquivalenz-Tests. (2) `ai.provider.<instance>.baseUrl` wurde auf dem Chat-Pfad ignoriert (nur Model-Listing) — Fix `AnthropicProvider.newClient`, damit Anthropic-Wire-Gateways erreichbar sind.
Der ursprüngliche Schritte-Plan (1–4) bleibt als Referenz stehen — Punkt 3 ist
gegenstandslos (P5), Punkt 4 ist über das Gateway abgenommen (offen: Beta-Header-Gegencheck + Wiederholung gegen die reine Anthropic-API, Spec §10.6):

Aufwand: 3–5 Tage. Voraussetzung: Spec-Entscheidung D3, danach
Engine-Migration. Vor Beginn die vorhandene Hit-Rate-Messung aus
`planning/archive/tool-surface-stability.md` weiterfahren — dieselbe Stabilität
schützt den OpenAI-Präfix-Cache.

1. Spec `prompt-caching.md` §2/§5 erweitern: neuer Boundary-Wert,
   dynamische System-Blöcke als mid-conversation `{role:"system"}`-Messages
   (Modell-Gate: nur Opus 4.5+/Sonnet 4.6+ — für ältere Modelle und
   Haiku gilt das nicht), Layout-Diagramm anpassen.
2. `CacheBoundary` + `AnthropicRequestMapper.buildMessages()`: Marker auf
   dem letzten Content-Block der History (Ressourcen-Ausnahme: sehr lange
   Tool-Loop-Runden wegen des 20-Block-Lookbacks prüfen, ggf. zweiter Marker).
3. Engines migrieren (Arthur, Eddie, Frankie, Ford/StructuredAction, …):
   dynamische Blöcke aus dem Top-Level-`system` raus — **nur dort, wo die
   Modell-Familie mid-conversation system messages unterstützt** (P2: alles
   andere bleibt wie heute, mit Marker auf dem letzten statischen System-Block).
4. Abnahme: ohne Anthropic-Key (P4) **keine Live-Hit-Rate-Messung** — der
   History-Breakpoint wird gegen aufgezeichnete Requests in
   `AnthropicRequestMapperTest` abgenommen (Marker-Position, Lookback-
   Konstellationen). Sobald eine Anthropic-Strecke existiert: Hit-Rate
   vorher/nachher messen, Ziel ≥ 70 % wie in Spec §10.4.

### S7 — (optional) Anthropic-Neuheiten einplanen

- **Cache Diagnostics** (API vergleicht Requests und sagt, wo der Prefix
  abweicht) — ersetzt/ergänzt die `toolsCount`/`toolsBytes`-Heuristik im
  Trace und beantwortet „warum 0 %?" direkt.
- **`inline-tools-2026-09-15` (Beta):** Tools mid-conversation per
  `tool_addition` nachlegen, ohne das `tools`-Array zu ändern → der Cache
  überlebt Tool-Surface-Wachstum. Direkte Entlastung für
  `planning/archive/tool-surface-stability.md` (Budget-Demotion als Cache-Killer).
- **Pre-Warm (`max_tokens: 0`):** System+Tools vorgewärmt, spart
  First-Turn-Latenz; erfordert bewusst einen expliziten Breakpoint.

## 5. Offene Punkte — entschieden (2026-10-05)

- **P1 — Schätzungsweg in den Trace:** über die Response-Metadata, ein
  Rechenweg (`UsageAccounting`/`ImplicitCacheEstimator`). Umgesetzt in S2.
- **P2 — Modelle ohne mid-conversation system messages:** bleiben wie heute —
  nur System+Tools gecacht, History zum vollen Preis. Als Modell-Gate in S6.
- **P3 — Mindest-Cache-Länge im `ModelCatalog`/`ModelInfo`:** ja, eigener
  Schritt S3a; liefert die Zahlen für die Drei-Fälle-Unterscheidung im Cache-Tab.
- **P4 — Anthropic-Referenz-Strecke:** bleibt vorerst weg — kein Anthropic-Key
  vorhanden, wurde nie getestet (User-Entscheidung 2026-10-05). Abnahme der
  Anthropic-spezifischen Schritte (S4, S5, S6) deshalb über Unit-Tests mit
  aufgezeichneten Payloads; `@EnabledIfApiKeys`-Lane bleibt dormant. Nachtrag,
  sobald ein Key existiert: Live-Hit-Rate-Messung (S6), Beta-Header-Test (S5).

## 6. Referenzen

- Anthropic Prompt Caching (Doku, Stand 2026-10):
  https://platform.claude.com/docs/en/build-with-claude/prompt-caching
  — Automatic vs. explicit breakpoints, Invalidationstabelle, 20-Block-
  Lookback, `usage.cache_creation.{ephemeral_5m,ephemeral_1h}_input_tokens`,
  1h-TTL, Pre-Warm, Cache Diagnostics, Mindest-Cache-Längen.
- TTL-Regression 2026-03-06 (Default 3600s → 300s, Kosten-Postmortem):
  https://particula.tech/blog/anthropic-prompt-cache-ttl-5-minute-regression-debugging
- Preis-Multiplikatoren (Stand 2026-10): Write 5m = 1,25×, Write 1h = 2×,
  Read = 0,1× (Opus 5.5: 0,05×; Fable/Mythos 5.1: 0,025×).
- Intern: `specification/public/prompt-caching.md` §2/§3/§5/§7/§10,
  `planning/archive/tool-surface-stability.md`,
  `planning/archive/cache-layout-migration.md`.