# Prompt-Caching für Vance

> Implementation-Plan für Anthropic-Prompt-Caching im `vance-brain` LLM-Layer.
> Hervorgegangen aus der Claude-Code-Vergleichs-Diskussion
> (`planning/archive/claude-code-compare.md` §7.1). Layer: `AiChat` /
> `AnthropicProvider`. **Engine-agnostisch** — wird sofort von allen
> Engines (Eddie, Arthur, Ford, Marvin, …) genutzt, ohne dass diese
> ihren Code ändern müssen.

## 1. Ziel

Anthropic-`cache_control: ephemeral`-Marker werden auf statische Teile
der LLM-Anfrage gesetzt (System-Prompt + Tool-Definitionen). Bei
Folge-Calls innerhalb der TTL (5 min Standard, 1h optional) wird der
gecachte Präfix mit `cache_read_input_tokens` abgerechnet — **~10%**
des Standard-Input-Preises.

**Erwartete Wirkung:** 60–85% Token-Cost-Reduktion bei mittellangen bis
langen Sessions. Konkretes Beispiel: Eddie-Session mit 8.000 Token
System-Prompt + Tools, 20 Turns. Heute 160.000 Input-Tokens, mit
Caching ~25.000 → ~85% Ersparnis.

## 2. Hintergrund

**Caching-Mechanik (Anthropic):**
- Bis zu **4 Cache-Marker** pro Anfrage erlaubt.
- Cache-Schlüssel = kompletter Präfix bis zum Marker (Bit-Identität nötig).
- Erster Call: `cache_creation_input_tokens` mit ~25% Aufschlag.
- Folge-Calls: `cache_read_input_tokens` mit ~10% des Normal-Preises.
- TTL: 5 min Default, 1h optional (per `cache_control: { type: "ephemeral", ttl: "1h" }`).
- Cache-Inhalt: System-Block, Tools-Definitionen, einzelne Messages —
  wo der Marker steht, dort endet der gecachte Präfix.

**Was Vance heute hat:** nichts. `vance/vance-brain/src/main/java/de/mhus/vance/brain/ai/`
enthält keinen einzigen Treffer für `cache_control` / `promptCache`.
langchain4j abstrahiert die Anthropic-API auf einen kleinsten gemeinsamen
Provider-Nenner; Cache-spezifische Header werden nicht durchgereicht.

**Was Vance dafür braucht:** entweder einen langchain4j-Patch (Upstream
oder lokal) oder einen direkten Anthropic-Adapter neben dem
langchain4j-Standard. Empfehlung: **direkter Adapter mit
Anthropic-Java-SDK** für Anthropic-Calls; langchain4j bleibt für andere
Provider (Gemini etc.).

## 3. Architektur-Eingriff

### 3.1 `AiChatOptions.cacheBoundary`

Neues Feld in `vance-brain/ai/AiChatOptions`:

```java
public enum CacheBoundary {
  NONE,                  // kein Caching (Fallback / Debugging)
  SYSTEM,                // Cache-Marker nach System-Prompt
  SYSTEM_AND_TOOLS,      // zusätzlich nach Tool-Definitionen
  FULL                   // System + Tools + Skills-Block
}

public class AiChatOptions {
  // existing fields...
  private CacheBoundary cacheBoundary = CacheBoundary.SYSTEM_AND_TOOLS;
  private CacheTtl cacheTtl = CacheTtl.DEFAULT_5MIN;  // oder LONG_1H
}
```

**Default `SYSTEM_AND_TOOLS`** ist der wirtschaftliche Sweet-Spot —
deckt System-Prompt und Tool-Schemas ab, lässt dynamische Inhalte
(Working-Memory, TodoList, Chat-History) hinter dem Marker.

### 3.2 Provider-Abstraktion

`AiModelProvider`-Interface bleibt unverändert. Implementierungen
entscheiden, ob/wie sie `cacheBoundary` umsetzen:

- **`AnthropicProvider`** — setzt `cache_control` auf passende Blöcke.
  Verwendet **direkten Anthropic-Java-SDK-Aufruf**, nicht langchain4j.
- **`GeminiProvider`** — Context-Caching ist eine eigene API
  (`gemini.cachedContents.create`). v1: ignoriert `cacheBoundary`,
  spätere Erweiterung. Als TODO im Code markieren.
- **`embedding/`-Provider** — kein Caching, ignoriert.

### 3.3 Anthropic-Adapter neben langchain4j

Neue Klasse `AnthropicDirectChatModel` in
`vance-brain/ai/anthropic/AnthropicDirectChatModel.java`. Implementiert
langchain4j-Interfaces `ChatModel` + `StreamingChatModel`, ruft aber
intern direkt das Anthropic-Java-SDK (`com.anthropic:anthropic-java`).

Vorteile:
- Cache-Marker setzbar
- Beta-Header zugänglich (für extended-thinking etc., zukunftssicher)
- Strukturierte Outputs (JSON-Mode)
- Tool-Use-Streaming nativ

Nachteile:
- Doppelte Abhängigkeit (langchain4j-anthropic + anthropic-java).
  → Lösung: langchain4j-anthropic für Anthropic *aus* dem POM, nur
  anthropic-java behalten. langchain4j-Core (ChatModel-Interfaces)
  bleibt drin.

`AnthropicProvider.createChat()` baut `AnthropicDirectChatModel` statt
langchain4j's `AnthropicChatModel`.

### 3.4 `StandardAiChat` und Resilience

`StandardAiChat` muss `cacheBoundary` an den Provider weiterreichen.
Resilient-Wrapping (`ResilientStreamingChatModel`, `LoggingChatModel`)
bleibt unverändert — Cache-Setup ist eine Eigenschaft des Models, kein
Wrapping-Concern.

## 4. System-Prompt-Layout-Konvention (PFLICHT)

Damit Caching funktioniert, müssen statische Inhalte **oben** und
dynamische **unten** stehen. Verpflichtende Layout-Konvention für alle
Engines:

```
┌─────────────────────────────────────────────────────────────┐
│ [1] Engine-Default-System-Prompt                  STATISCH  │
│     (z.B. arthur-prompt.md aus Cascade)                     │
├─────────────────────────────────────────────────────────────┤
│ [2] Recipe-promptOverride / promptPrefix          STATISCH  │
│     (Recipe-Layer, identisch pro Recipe-Version)            │
├─────────────────────────────────────────────────────────────┤
│ [3] Tool-Schemas                                  STATISCH  │
│     (Engine.allowedTools() + Mode-Filter, alphabetisch)     │
│                                                             │
│   ────────── CACHE-MARKER 1 (SYSTEM_AND_TOOLS) ─────────    │
├─────────────────────────────────────────────────────────────┤
│ [4] Skills-Block (aktive Skills, prompt-Extension)          │
│     SEMI-STATISCH (ändert sich nur bei Skill-Aktivierung)   │
│                                                             │
│   ────────── CACHE-MARKER 2 (FULL) ─────────────────────    │
├─────────────────────────────────────────────────────────────┤
│ [5] Working-Memory-Block (Thema B)                DYNAMISCH │
│     <delegated_workers>...</delegated_workers>              │
├─────────────────────────────────────────────────────────────┤
│ [6] TodoList-Block (Arthur Plan-Mode)             DYNAMISCH │
│     <current_tasks>...</current_tasks>                      │
├─────────────────────────────────────────────────────────────┤
│ [7] Mode-Indikator (Arthur Plan-Mode)             DYNAMISCH │
│     "## Aktueller Modus: PLANNING"                          │
├─────────────────────────────────────────────────────────────┤
│ [8] Chat-History (Messages)                       DYNAMISCH │
├─────────────────────────────────────────────────────────────┤
│ [9] Aktuelle User-Message                         DYNAMISCH │
└─────────────────────────────────────────────────────────────┘
```

**Engines, die diese Konvention verletzen, brechen das Caching ihrer
gesamten Session.** Beispiel: wenn Eddies System-Prompt einen
Timestamp enthält („Heute ist 2026-05-06 14:32"), bricht der Cache
bei jedem Turn. → Timestamps gehören in die Chat-History oder einen
dynamischen Block, nicht ins System-Prompt-Präfix.

**Recipe-promptOverride** muss beim Layout konstant bleiben. Recipes,
die heute dynamische Inhalte (z.B. aktuelles Projekt-Inventar) im
`promptPrefix` haben, müssen das in einen separaten dynamischen Block
verschieben.

## 5. Tool-Schema-Stabilität

Tool-Schemas werden gecached, also muss die Reihenfolge identisch sein.
Vorschlag (Cache-Stabilitäts-Garantie):

```java
class ContextToolsApi {
  List<ToolSpecification> visibleToolsSorted() {
    return visibleTools().stream()
        .sorted(Comparator.comparing(Tool::name))  // alphabetisch
        .map(t -> Lc4jSchema.toSpec(t))
        .toList();
  }
}
```

Heute werden Tools wahrscheinlich aus einem `Map`/`Set` geliefert, ohne
Sortier-Garantie. Das **bricht Caching** intermittierend (gleiche Tools,
unterschiedliche Reihenfolge → unterschiedlicher Cache-Hash).

→ **Sortierung als Pflichtkonvention durchsetzen.** Test:
`assertThat(call1.tools).isEqualTo(call2.tools)` bei zwei Aufrufen mit
gleicher Tool-Sicht.

## 6. Telemetrie

`LlmTraceWriter` und `LlmTraceRecorder` erweitern um Cache-Tokens:

```java
record LlmTraceEntry(
  // existing fields...
  int inputTokens,
  int outputTokens,
  int cacheCreationInputTokens,   // neu
  int cacheReadInputTokens,       // neu
  CacheBoundary cacheBoundary     // neu
) {}
```

Logging-Output pro Turn:

```
[arthur-1] LLM call: model=claude-sonnet-4-7
  in=12340 cache_creation=8200 cache_read=4140 out=523
  cache_hit_rate=33.5% saved=$0.0023
```

**Insights-Dashboard** (späterer Schritt): aggregiert Cache-Hit-Rate pro
Tenant/Project/Engine. KPI für Tuning.

## 7. Implementation-Stufen

### Stufe 1 — Direct-Adapter (3 Tage)

1. POM anpassen: `anthropic-java` als Dependency hinzu, langchain4j-anthropic
   raus. langchain4j-core bleibt.
2. `AnthropicDirectChatModel` schreiben — implementiert langchain4j's
   `ChatModel` + `StreamingChatModel`-Interfaces, ruft intern Anthropic-SDK.
3. `AnthropicProvider.createChat()` umstellen.
4. Smoke-Test: bestehende Eddie-Session muss laufen (ohne Cache-Marker
   zunächst, nur Adapter-Wechsel).

### Stufe 2 — Cache-Boundary-API (1 Tag)

1. `AiChatOptions.cacheBoundary` + `cacheTtl` einführen.
2. Engines erweitern: `aiModelService.createChat(cfg, options.withCache(SYSTEM_AND_TOOLS))`.
   Default in `EngineChatFactory` setzen.

### Stufe 3 — Cache-Marker setzen (1 Tag)

1. `AnthropicDirectChatModel.doChat()`: setzt `cache_control` auf den
   letzten System-Block (boundary >= SYSTEM) und auf die Tool-Liste
   (boundary >= SYSTEM_AND_TOOLS).
2. Tools alphabetisch sortieren (siehe §5).
3. TTL-Mapping: `DEFAULT_5MIN` → kein zusätzlicher Header, `LONG_1H` →
   `extra_headers: { "anthropic-beta": "extended-cache-ttl-2025-04-11" }`
   plus `ttl: "1h"` im Marker.

### Stufe 4 — Telemetrie (1 Tag)

1. `LlmTraceEntry` erweitern.
2. `LoggingChatModel` extrahiert Cache-Tokens aus Anthropic-Response,
   reicht weiter.
3. Logging-Format anpassen.

### Stufe 5 — Engines auf Layout-Konvention bringen (1–2 Tage)

1. Audit aller Engine-System-Prompts auf dynamische Inhalte im Präfix.
   Verdächtig: Timestamps, Projekt-IDs, User-Namen, Pod-IPs.
2. Wo nötig: Inhalte in dynamischen Block am Ende verschieben.
3. Audit aller Recipes auf `promptPrefix`/`promptOverride`-Dynamik.
4. Test: Cache-Hit-Rate >= 70% in einer 5-Turn-Session.

**Gesamt-Aufwand:** 6–8 Tage.

## 8. Tests

### 8.1 Unit-Tests

```java
@Test
void anthropicAdapter_setsSystemCacheControl_whenBoundaryIsSystem() {
  // Build request with cacheBoundary=SYSTEM
  // Assert: API request body has cache_control on last system block
  // Assert: tools have NO cache_control
}

@Test
void anthropicAdapter_setsToolsCacheControl_whenBoundaryIsSystemAndTools() {
  // Assert: cache_control on last system block AND on last tool definition
}

@Test
void toolsAreAlphabeticallySortedAcrossCalls() {
  // Make two calls with same tool set, different insertion order
  // Assert: tool list in API request is identical
}
```

### 8.2 Integration-Test (opt-in, kostet API-Calls)

In `qa/ai-test/`:

```java
@Test
@EnabledIfApiKeys
void cacheHit_secondCallWithSamePrefix_recordsReadTokens() {
  // 1. Spawn Arthur-Process
  // 2. Steer "hi"
  // 3. Wait, drainTraces
  // 4. Assert: trace[0].cacheCreationInputTokens > 0
  //    Assert: trace[0].cacheReadInputTokens == 0
  // 5. Steer "what's the time"
  // 6. Assert: trace[1].cacheReadInputTokens > 4000
  //    Assert: trace[1].cacheCreationInputTokens == 0
}
```

Test ist opt-in via Tag `@EnabledIfApiKeys` — läuft nur lokal mit
gesetzten API-Keys, nicht in CI.

## 9. Fallback-Verhalten

- **Cache-Setup-Fehler** (z.B. Anthropic-Server lehnt Marker ab): Adapter
  fällt auf `cacheBoundary=NONE` zurück, loggt Warning. Kein Build-Break.
- **Recipe-Eskape:** Recipe-Property `disableCache: true` (default
  `false`) für Notfall, wenn ein bestimmtes Recipe Cache-feindlich ist.
- **Provider-Wechsel:** Wenn Tenant auf Gemini umkonfiguriert ist, wird
  `cacheBoundary` ignoriert (Gemini-Adapter logged Info, kein Fehler).

## 10. Provider-Wechsel & Multi-Provider

**Heute:** Anthropic ist Hauptprovider, Gemini optional, Embedding für RAG.

**Morgen, falls Gemini caching nutzbar wird:** `GeminiProvider`
implementiert `cacheBoundary` über die Gemini-Context-Caching-API
(`cachedContents.create` → `cachedContent`-Referenz im Request).
Das ist semantisch ähnlich, API-strukturell anders. `AiChatOptions`
bleibt provider-agnostisch.

**OpenAI**: hätte automatisches Prompt-Caching (kein Marker nötig).
Wenn ein OpenAI-Provider hinzukommt, ignoriert er `cacheBoundary` oder
verwendet ihn als Hint. Funktioniert ohne Code-Änderung am Engine-Layer.

## 11. Offene Punkte

### 11.1 1h-TTL-Allowlist

Anthropic erlaubt 1h-TTL nur für ausgewählte Use-Cases (höhere Cache-Costs).
Wer entscheidet, welche Recipes/Engines 1h bekommen? Vorschlag: Setting
`ai.cacheTtl.long` mit Liste von Recipe-Namen (default: leer = alle
nutzen 5min).

### 11.2 Cache-Aware-Recipe-Migration

Audit der existierenden Recipes (in `vance-brain/src/main/resources/recipes.yaml`
und in `_vance/recipes/`) — welche haben dynamische Inhalte im
`promptPrefix`? Liste machen, einer nach dem anderen migrieren.

### 11.3 Skills-Block-Position

Skills-Block ist semi-statisch. Position 4 im Layout (zwischen Marker 1
und Marker 2). Frage: ist das Block-Caching mit `FULL`-Boundary den
Aufwand wert, oder reicht `SYSTEM_AND_TOOLS` und Skills landen mit der
dynamischen Sektion? Empfehlung: erst messen (Skills sind oft <500
Tokens), bei Bedarf optimieren.

### 11.4 Sub-Agent-Cache-Vererbung

In Claude Code: Sub-Agents erben Parent's Cache-Bytes (siehe
`forkSubagent.ts`). Bei Vance-Sub-Agent-Spawn (`process_create_delegate`)
wird ein neuer ThinkProcess gespawnt mit eigenem System-Prompt — der
erbt **nicht** Parent's Cache. Das ist Design-Entscheidung: bei
hierarchischen Agents (Eddie → Arthur → Ford) hat jeder seinen eigenen
System-Prompt-Kontext. Cache-Vererbung wäre kompliziert und nur in
speziellen Forking-Szenarien wertvoll. **In v1 nicht umsetzen.**

### 11.5 Cache-Token-Kosten-Reporting

Pro Tenant aggregieren: wie viele Cache-Read-Tokens vs. Cache-Creation
vs. Standard. KPI für Customer-Reporting. Erweiterung `insights/`.

### 11.6 langchain4j-Upstream-PR?

Alternative zum direkten Adapter: PR an langchain4j-anthropic, der
Cache-Marker exposiert. Vorteil: keine Doppel-Dependency, profitiert
auch der Java-Community. Nachteil: PR-Roundtrip dauert Wochen, blockiert
Vance.

Empfehlung: **direkten Adapter zuerst** (sofort produktiv), PR
gleichzeitig stellen (für Community + Mittelfrist sauberere Architektur).

## 12. Schnittstelle zu späteren Themen

- **Arthur-Plan-Mode** (`planning/archive/arthur-plan-mode.md`): TodoList und
  Mode-Indikator gehören laut §4 in den dynamischen Block (Position 5–7).
  Plan-Mode-System-Prompts (`arthur-prompt-exploring.md`,
  `arthur-prompt-planning.md`) bleiben statisch — Cache greift.
- **Eddie-Triage** (`planning/archive/eddie-moderator-erweiterung.md`):
  Working-Memory-Block gehört auch in den dynamischen Block (Position 5).
  Triage-Service hat eigene LLM-Calls auf `default:fast` — diese können
  natürlich auch gecached werden, lohnen aber wegen Kürze (~200 Token
  Input) kaum.
- **Reactive Compaction** (zukünftig): Compaction würde alte Chat-History
  zusammenfassen. Cache-Auswirkung: nach Compaction ändert sich der
  History-Block-Hash → das ist OK (History ist hinter dem Cache-Marker).

## 13. Referenz

- Anthropic Prompt Caching Docs: https://docs.anthropic.com/en/docs/build-with-claude/prompt-caching
- Anthropic Java SDK: https://github.com/anthropics/anthropic-sdk-java
- Vergleichsdoc: `planning/archive/claude-code-compare.md` §3.3 + §7.1
- Aktuelle Provider-Struktur: `vance/vance-brain/src/main/java/de/mhus/vance/brain/ai/`
- Trace-Logging-Konvention: `readme/vance-brain-logging.md` (bestehend)
