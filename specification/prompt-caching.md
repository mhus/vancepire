# Vancetope — Prompt Caching

> Prompt-Caching im `vance-brain` LLM-Layer. Ziel: 60–85% Token-Cost-Reduktion bei mittellangen bis langen Sessions, ohne dass Engines (Eddie, Arthur, Ford, Marvin, …) ihren Code anfassen müssen. Zwei getrennte Dinge:
>
> 1. **Cache-Management** (Anthropic-explizit): `cache_control`-Marker, `CacheBoundary`, `CacheTtl`, Tool-Sortierung. Implementiert im **Provider-Layer** (`vance-brain/ai/anthropic/`), engine-agnostisch und transparent. OpenAI/Gemini cachen provider-seitig **implizit** — dort gibt es nichts zu steuern, nur die Prompt-Stabilität (§6, `planning/archive/tool-surface-stability.md`).
> 2. **Cache-Messung** (provider-agnostisch): jeder Wire, der Cache-Counter meldet, wird gezählt — Anthropic nativ, OpenAI (`cached_tokens`) und Gemini (`cachedContentTokenCount`) über den `CacheAwareTokenUsageAdapter`. Gateways, die einen Tail abrechnen ohne aufzuschlüsseln, werden geschätzt (`ImplicitCacheEstimator`) und getrennt ausgewiesen (§7.3). Auswertung in den Insights (Usage-Tab + Cache-Tab, §7.2/§10.4).
>
> Siehe auch: [llm-resource-management](llm-resource-management.md) | [recipes](recipes.md) | [java-cli-module-structure](java-cli-module-structure.md) | [arthur-engine](arthur-engine.md)

---

## 1. Begriffe

| Begriff | Was es ist |
|---|---|
| **Cache-Marker** | `cache_control: { type: "ephemeral" }` auf einem Block in der Anthropic-Anfrage. Anthropic cached **alles vor und einschließlich** dieses Blocks als Präfix. |
| **Cache-Boundary** | Vancetope-interne Enum (`CacheBoundary`) die sagt, **wo** im Request der Marker gesetzt wird (`SYSTEM_AND_TOOLS` ist Default). |
| **Cache-Hit** | Folge-Call mit identischem Präfix-Hash. Anthropic rechnet `cache_read_input_tokens` ab — ~10% Standard-Preis. |
| **Cache-Creation** | Erster Call eines Präfix. Anthropic rechnet `cache_creation_input_tokens` ab — ~125% Standard-Preis. |
| **TTL** | Cache-Lebensdauer. 5min (default, kein Aufpreis) oder 1h (~2× write-cost, beta-Header nötig). |

**Cache-Mechanik (Anthropic):**

- Bis zu 4 Cache-Marker pro Request.
- Cache-Schlüssel = vollständiger Präfix bis zum Marker. Bit-Identität nötig — eine geänderte Whitespace-Stelle bricht den Hit.
- Marker werden auf den **letzten** System-Block / das **letzte** Tool gesetzt; alle vorhergehenden Blöcke landen automatisch im selben Cache-Eintrag.
- Cache-Inhalt: `system`-Blocks, Tool-Definitionen, ggf. Message-Content-Blocks. Wo der Marker steht, dort endet der gecachte Präfix.

---

## 2. CacheBoundary — wo der Marker sitzt

Vier Stufen, in `de.mhus.vance.brain.ai.CacheBoundary`:

| Wert | Marker auf | Wann sinnvoll |
|---|---|---|
| `NONE` | nirgends | Debugging / Cache-feindliche Sessions / globaler Kill-Switch |
| `SYSTEM` | letzter System-Block | Tools wechseln häufig (Skills / Mode-Filter), nur System-Prompt soll cachen |
| `SYSTEM_AND_TOOLS` | letzter System-Block **und** letzte Tool-Definition | der Sweet-Spot ohne History-Marker |
| `SYSTEM_AND_TOOLS_AND_TAIL` | wie `SYSTEM_AND_TOOLS` **plus** letztes Content-Block der Konversations-Historie | **Default** — der wachsende Verlauf wird einmal geschrieben, danach nur noch gelesen |

`CacheBoundary` ist Feld auf `AiChatOptions`. Default `SYSTEM_AND_TOOLS_AND_TAIL`. Engines können per Builder überschreiben:

```java
AiChatOptions opts = AiChatOptions.builder()
    .cacheBoundary(CacheBoundary.SYSTEM)   // tools left dynamic
    .build();
```

**Demotion:** `…_TAIL` verlangt ein Modell mit der Capability `mid-conversation-system` (§5). Ohne demoted der `AnthropicRequestMapper` auf `SYSTEM_AND_TOOLS` — ein History-Marker vor einem mutierenden System-Tail würde jede Runde eine frische Full-Prefix-Entry schreiben (~1,25× statt 1×), und ein `{role: "system"}`-Frame wäre bei Modellen ohne die Capability ein harter 400.

`FULL` (Marker auch nach Skills-Block) ist im Plan benannt aber **nicht** im Code — Skills sind heute typisch <500 Tokens, der zusätzliche Marker spart kaum etwas. Wenn das ein Hot-Spot wird, kann der Enum erweitert werden.

---

## 3. CacheTtl — wie lange der Cache lebt

| Wert | Anthropic-Verhalten | Beta-Header |
|---|---|---|
| `DEFAULT_5MIN` | TTL 5 Minuten — Default, kein Aufpreis | — |
| `LONG_1H` | TTL 60 Minuten — write costet ~2× | `anthropic-beta: extended-cache-ttl-2025-04-11` |

Der `AnthropicProvider` setzt den Beta-Header automatisch wenn `cacheTtl == LONG_1H`. Das `cache_control`-Objekt bekommt zusätzlich `ttl: "1h"`.

**Status des Beta-Headers (Stand 2026-10):** die Anthropic-Doku zeigt `ttl: "1h"` ohne Beta-Header — vermutlich GA. Der Header wird weiter gesetzt (unkritisch, solange die API ihn akzeptiert); der Live-Gegencheck ist offen, solange kein Anthropic-Key vorhanden ist.

**Default: 5min für alle Recipes.** Recipes, die 1h TTL nutzen sollen, müssen in einer Tenant-Allowlist stehen — Setting `ai.cacheTtl.long`, Cascade `process → project → _tenant`, comma-separated Recipe-Namen. Beispiel: `analyze,deep-research`. `EngineChatFactory.applyDefaults` liest das Setting und setzt `cacheTtl=LONG_1H`, wenn der Recipe-Name des Process drin ist und Caching nicht via `disableCache`/`vance.ai.cache.enabled` deaktiviert wurde.

---

## 4. Provider-Verhalten

### 4.1 AnthropicProvider — direkter SDK-Pfad

Der `AnthropicProvider` baut **nicht** mehr `langchain4j-anthropic`, sondern den eigenen Direct-Adapter:

```
AnthropicProvider
  └── AnthropicDirectChatModel       implements ChatModel          (sync)
  └── AnthropicDirectStreamingChatModel implements StreamingChatModel (stream)
       ├── AnthropicRequestMapper    ChatRequest → MessageCreateParams
       └── AnthropicResponseMapper   Message     → ChatResponse (mit AnthropicTokenUsage)
```

Der Adapter nutzt das offizielle `anthropic-java` SDK (Maven `com.anthropic:anthropic-java`). Der Body wird als roher JSON-Map über `MessageCreateParams.builder().putAdditionalBodyProperty(...)` geschrieben — Begründung:

- `cache_control` braucht eine bit-stabile JSON-Form, die zwischen SDK-Versionen nicht driftet.
- Tool-Sortierung muss garantiert sein (siehe §5).
- Future-proof: zukünftige Anthropic-Header (extended-thinking, structured outputs) sind ohne SDK-Upgrade erreichbar.

**`messages` ist die Ausnahme — typisiert.** Das SDK behandelt `messages` als *required typed field* von `MessageCreateParams`; eine Additional-Body-Property serialisiert, besteht die Pflichtprüfung aber nicht — der erste Live-Call starb clientseitig mit ``messages` is required, but was not set`` (2026-10-05, gefunden genau deshalb: der Pfad war ohne Anthropic-Key nie live gefahren). `AnthropicMessageParams` übersetzt die Mapper-Maps deshalb an dieser Grenze in typisierte `MessageParam`s (`MessageParam.Role.SYSTEM` ist SDK-Vokabular, die Blöcke pro Shape: text/image/document/tool_use/tool_result). Verlustfrei geprüft per Wire-Äquivalenz-Test (`AnthropicMessageParamsTest`: serialisiertes Ergebnis == Ausgangs-Map). Alles andere (`system`, `tools`, `thinking`, Sampling) bleibt roh.

**Gateways mit Anthropic-Wire.** `ai.provider.<instance>.baseUrl` wird auf dem Chat-Pfad respektiert (`AnthropicProvider.newClient`) — ein Anthropic-kompatibles Gateway wie OpenRouter (`https://openrouter.ai/api` → `POST /api/v1/messages`) spricht dasselbe Protokoll hinter anderem Host; Auth bleibt `x-api-key`, das kompatible Gateways ebenfalls akzeptieren (geprüft). Damit ist der Adapter auch ohne direkten Anthropic-Key live abnehmbar.

`langchain4j-anthropic` ist aus dem POM entfernt — `langchain4j-core` (ChatModel-Interfaces, ChatRequest, ToolSpecification) bleibt drin. Die Engines reden weiter gegen das langchain4j-Interface, der Direct-Adapter ist für sie unsichtbar.

### 4.2 GeminiProvider — `cacheBoundary` ignoriert

Gemini hat eine eigene Caching-API (`cachedContents.create`), strukturell anders. v1: `GeminiProvider` ignoriert `cacheBoundary` schweigend. Erweiterung ist ein eigener Schritt — TODO im Code.

### 4.3 Embedding-Provider — kein Caching

Caching ergibt für Embeddings keinen Sinn. `cacheBoundary` wird ignoriert.

---

## 5. System-Prompt-Layout — Pflicht-Konvention

Damit Caching funktioniert, müssen **statische** Inhalte oben und **dynamische** unten stehen. Die Layout-Konvention für jede Engine:

```
┌─────────────────────────────────────────────────────────┐
│ [1] Engine-Default-System-Prompt              STATISCH  │
│     (z.B. arthur-prompt.md aus Cascade)                 │
├─────────────────────────────────────────────────────────┤
│ [2] Recipe-promptOverride / promptPrefix      STATISCH  │
│     (Recipe-Layer, identisch pro Recipe-Version)        │
├─────────────────────────────────────────────────────────┤
│ [3] Tool-Schemas                              STATISCH  │
│     (alphabetisch sortiert, siehe §6)                   │
│                                                         │
│   ─────── CACHE-MARKER (SYSTEM_AND_TOOLS) ───────       │
├─────────────────────────────────────────────────────────┤
│ [4] Skills-Block (aktive Skills)         SEMI-STATISCH  │
├─────────────────────────────────────────────────────────┤
│ [5] Working-Memory-Block (delegated workers)  DYNAMISCH │
├─────────────────────────────────────────────────────────┤
│ [6] TodoList-Block (Arthur Plan-Mode)         DYNAMISCH │
├─────────────────────────────────────────────────────────┤
│ [7] Mode-Indikator (Arthur Plan-Mode)         DYNAMISCH │
├─────────────────────────────────────────────────────────┤
│ [8] Chat-History (Messages)                   DYNAMISCH │
├─────────────────────────────────────────────────────────┤
│ [9] Aktuelle User-Message                     DYNAMISCH │
└─────────────────────────────────────────────────────────┘
```

**Regel:** Engines, die einen Timestamp, eine User-ID, eine Pod-IP oder sonst etwas Wechselndes in den Block oberhalb des Markers stecken, **brechen den Cache jeder ihrer Sessions**. Solche Inhalte gehören in den dynamischen Block (Position 5–9) oder in die Chat-History.

**Recipe-promptOverride** muss konstant sein. Recipes mit dynamischen Inhalten im `promptPrefix` (z.B. „aktuelles Projekt-Inventar", „Wetter") müssen den dynamischen Teil in einen separaten Block schieben, der hinter dem Marker liegt.

### 5.0 History-Breakpoint (`SYSTEM_AND_TOOLS_AND_TAIL`)

Mit der Default-Boundary sitzt ein zweiter Marker auf dem **letzten Content-Block der
Konversations-Historie** (Position 8/9). Voraussetzung: die Positionen 4–7 (Skills,
Working-Memory, Todo, Mode-Indikator) verlassen den System-Array. Anthropic invalidiert
bei jeder Änderung an `system` auch den Message-Cache — mutierende Blöcke dort würden
den History-Marker jede Runde zur teuren Full-Prefix-Entry machen.

Bei Modellen mit der Capability `mid-conversation-system` (`ai-model-catalog`, siehe
Manual) hängt der Mapper die dynamischen Blöcke deshalb **hinter** dem Marker als
`{role: "system"}`-Messages an — das dokumentierte Pattern für dynamische Blöcke neben
einer gecachten Konversation. Sie stehen damit hinter der letzten Cache-Position und
sind explizit vom Cache ausgenommen; die statischen Blöcke (Position 1–3) bleiben in
`system`. In diesem Modus rendert der Mapper **alle** Messages in Block-Array-Form
(keine String-Variante für Text-Only-User-Messages), damit die Form der letzten Message
nicht zwischen den Aufrufen klappt und die Präfix-Stabilität wahrt.

Ohne die Capability demoted der Mapper auf `SYSTEM_AND_TOOLS` (heutiges Layout, s.o.).
**Keines** der gebündelten Anthropic-Modelle (Haiku 4.5, Sonnet 4.5, Opus 4) trägt die
Capability — sie akzeptieren keine Mid-Conversation-System-Messages. Das Feature ist
damit gebaut und unit-getestet, für die gebündelten Modelle aber **dormant**:
Aktivierung ist eine Zeile in der Modell-YAML. Modell-Namen dürfen dafür nie geraten
werden (falsche Annahme = harter 400), die Capability wird explizit deklariert.

**Compaction/Rewrite** der Historie (Memory-Compaction, Arc-Pins) schreibt um, was vor
dem Marker liegt, und macht den Treffer tot — der nächste Turn schreibt den Präfix neu.
Akzeptiert (die Schreibseite ist vom Rewriting ohnehin betroffen).

**Nur ein Marker** (Boundary, nicht Stufen): die API vergibt Write-Credits nur für
gesetzte Marker, und das Segment hinter dem History-Marker ist leer. Ein zweiter Marker
am älteren Ende eines Fensters käme erst ab ≥20 Blöcken Lookback (API-Limit) in Frage
und würde die Ruhe-Grenze von 5 Minuten pro Marker erzwingen — vorerst nicht.

**Mess-Folge:** der History-Marker erzeugt gemessene `cache_creation`-Tokens über die
volle Historie. Genau diese Zahl lief vorher als Schätzung (§7.3) — gemessen und
geschätzt werden weiter nie addiert.

**Inhalt des Tails: Kontext, keine Imperative.** Modelle prüfen Inhalte, die nach der User-Message kommen, auf Plausibilität — eine synthetische „answer X when asked Y"-Anweisung im Tail wurde als Prompt-Injection verdächtigt und ignoriert (Live-Beobachtung 2026-10-05, §10.6). Working-Memory-, Todo- und Mode-Inhalte sind Kontext und laufen unbeanstandet; imperative Overrides gehören nicht in diesen Block.

### 5a. Mehrere System-Blöcke und `SystemBlockKind`

Engines geben mehrere `SystemMessage`-Blöcke ab — der `AnthropicRequestMapper` lifted sie alle in das top-level `system`-Array von Anthropic. Wo der Cache-Marker landet, steuert der **letzte STATIC-Block**:

| Engine-Pattern | Marker-Platzierung |
|---|---|
| Alle Blöcke `STATIC` (= Default für `SystemMessage.from(...)`) | Auf dem letzten Block — entspricht „klassisches" Verhalten |
| `STATIC` … `STATIC` … `DYNAMIC` … `DYNAMIC` | Auf dem letzten `STATIC` — dynamische Tail außerhalb des Cache-Hash |
| Alle Blöcke `DYNAMIC` | Kein System-Marker (Tools-Marker bleibt unabhängig je nach `CacheBoundary`) |

Engines markieren dynamische Blöcke explizit über die Wrapper-Klasse:

```java
// statisches Prefix — wird gecached
messages.add(SystemMessage.from(staticPrompt));
messages.add(SystemMessage.from(skillsBlock));
//   ────── Cache-Marker landet hier ──────
// dynamische Tail — turn-spezifisch, hinter dem Cache
messages.add(VanceSystemMessage.dynamic(workingMemory));
messages.add(VanceSystemMessage.dynamic(planTodos));
```

`SystemBlockKind.STATIC` ist Default — Engines, die nicht migriert sind, bleiben backwards-kompatibel (eine `SystemMessage`, Marker drauf, wie bisher).

**Heutige Engine-Aufstellung** (Stand der Migration):

| Engine | Statische Blöcke | Dynamische Blöcke | Status |
|---|---|---|---|
| Arthur | Engine-Default + Recipe-Prompt | Date-Block, Client-Env-Block, Scratchpad-Block, Recipe-Katalog, Memory-Cascade-Block, Persona/Facts, Active-Workers, TodoList, Tool-Hints | ✅ migriert |
| Eddie | Engine-Default + Recipe-Prompt + User-Context | Date-Block, Client-Env-Block, Scratchpad-Block, Persona-Block, Facts-Block, Memory-Cascade-Block, Delegated-Workers, Working-Project, Tool-Hints, TodoList | ✅ migriert |
| Ford | Engine-Default + Tool-Hints + Skills-Block | Date-Block, Client-Env-Block, Scratchpad-Block, ARCHIVED_CHAT (semi-statisch) | ✅ migriert |
| Frankie | Engine-Default (inkl. Memory) + Skills-Block | Date-Block, Client-Env-Block, Scratchpad-Block, TodoList (§9.2) | ✅ migriert |
| TrillianControl | Engine-Default + Nature-Addendum + Recipe-Prompt | Date-Block, Client-Env-Block, Scratchpad-Block | ✅ migriert |
| TrillianUser | Engine-Default + Nature-Addendum + Recipe-Prompt | Date-Block, Client-Env-Block, Scratchpad-Block | ✅ migriert |
| Marvin | Engine-Default | — | ✅ kein dynamischer Inhalt im System |

Drei der aufgeführten Blöcke sind **bedingt** und fehlen in einem Teil der Turns ganz: der
Date-Block, wenn das Recipe `promptDateGranularity: none` setzt (§5b); der Client-Env-Block, solange
keine CLIENT-Work-Target-Verbindung gebunden ist — also in allen headless- und Web-Turns
(`PromptEnvironmentBlock`); der Scratchpad-Block, solange der Prozess keine Slots angelegt hat
(§5c). Alle drei sind DYNAMIC, ihr Auftauchen und Verschwinden bricht den statischen Präfix also
nicht.

---

## 5b. Current-Date-Block

Engines können dem LLM das aktuelle Datum direkt im Prompt liefern, statt es per `current_time`-Tool-Call holen zu lassen — bei längeren Sessions spart das pro Turn einen Round-Trip. Der Block wird als **DYNAMIC** SystemMessage gerendert und ist daher cache-neutral: er sitzt hinter dem `cache_control`-Marker (Anthropic) und bricht den stabilen Präfix nicht.

**Position im Layout:** direkt am ersten DYNAMIC-Block, also vor allen anderen turn-volatilen System-Inhalten (Memory-Blöcken, Plan-Mode-TodoList, ARCHIVED_CHAT-Summaries).

**Granularität — tier-bewusst per Default.** Der Helper `PromptDateBlock.resolve(paramValue, tier)` rendert eine von drei Granularitäten:

| Wert | Format | Cache-Lebensdauer |
|---|---|---|
| `NONE` | (Block wird übersprungen) | — |
| `DAY` | `Current date: 2026-06-24` | 24h |
| `HOUR` | `Current date: 2026-06-24 14h UTC` oder `+02:00` | 1h |

**Steuerung über Recipe-Param `promptDateGranularity`:**

| Param-Wert | Verhalten |
|---|---|
| (nicht gesetzt) | `auto` — gleich wie `auto`-Wert unten |
| `auto`, `true` | Tier-basiert: `SMALL` → `DAY`, `LARGE` → `HOUR`, Tier-unset → `DAY` |
| `none`, `off`, `false` | Block wird unterdrückt |
| `day`, `date` | DAY erzwingen |
| `hour` | HOUR erzwingen |
| (unbekannter Wert) | Fällt auf `auto` zurück — eine Recipe-Typo deaktiviert das Feature nicht stillschweigend |

**Default ist `auto`** — alle Engines liefern den Block, bis ein Recipe explizit `none` setzt. Wer das Feature für Trim-Token-Recipes (z.B. Slart-/LightLlm-Helper) deaktivieren will, setzt `params.promptDateGranularity: none`.

**Timezone — die des Users, nicht des Servers.** Der Block wird in der **Display-Timezone des Process-Owners** gerendert, nicht in der Server-JVM-Zone. Das betrifft beides: bei `HOUR` den angehängten Offset (`14h +05:30`), bei `DAY` die Tagesgrenze (ein User in `Asia/Kolkata` sieht sein lokales Datum, nicht das UTC-Datum). `14h` allein wäre mehrdeutig — darum immer der Zone-Offset; UTC wird als `UTC` ausgegeben (statt dem ISO-Buchstaben `Z`), andere Zonen als Offset (`+02:00`, `-05:00`).

Die Zone kommt aus dem `TimezoneResolver` (Setting `display.timezone`, Cascade User → Tenant → `UTC`-Fallback — siehe [settings-system](settings-system.md)). Der `PromptDateContextResolver` liftet dafür `Process → Session → userId` und ist **headless-fest**: der Scheduler stempelt `session.userId = runAs`, sodass auch Auto-Wakeup-/Scheduler-Turns ohne offene Client-Verbindung die richtige Zone auflösen. Nur wenn der User (und der Tenant) keine Zone gesetzt haben, fällt der Block auf `UTC` zurück.

Dasselbe `display.timezone` ist auch die Default-Zone des `current_time`-Tools: ohne expliziten `zone`-Parameter antwortet es in der User-Zone statt in UTC.

**Code-Pfade:**

- Helper: `PromptDateBlock` — `resolve(...)`, `render(...)`, `appendDynamicMessage(...)`.
- Zone-Lift: `PromptDateContextResolver` (`brain/context`) → `TimezoneResolver` (`vance-shared`).
- Konstante: `PromptDateBlock.RECIPE_PARAM` (`"promptDateGranularity"`), Setting-Key `TimezoneResolver.Keys.DISPLAY_TIMEZONE` (`"display.timezone"`).
- Tests: `PromptDateBlockTest`, `TimezoneResolverTest`, `CurrentTimeToolTest`.

Trillian (Control + User) hatte vor dieser Migration keinen ModelCatalog-Zugriff — er wurde im Zuge der Date-Integration injiziert, sodass auch dort `tier` im Pebble-Kontext und für die Auto-Granularität verfügbar ist.

---

## 5c. Scratchpad-Block

Slots, die der Prozess über `scratchpad_set` angelegt hat, stehen als **DYNAMIC**-Block im Prompt
(`ScratchpadPromptBlock` + `ScratchpadPromptContributor`) — sonst müsste das Modell einen Titel
erraten, den es 30 Turns früher vergeben hat. Slot-Inhalte ändern sich pro Turn, der Block sitzt
deshalb wie der Date-Block hinter dem `cache_control`-Marker.

**Leeres Inventar rendert nichts.** Das ist die Bedingung dafür, dass der Block auf allen sechs
Engines mitläuft: die `scratchpad_*`-Tools sind non-primary, aber nicht gesperrt, also würde ein
bedingungsloser Block in jedem Turn jeder Engine Budget kosten. Bewusst anders als die
Plan-Mode-TodoList (§9.2), die bei leerer Liste eine Einladung rendert.

**Bounded by construction:** einzeilige Slots ≤200 Zeichen inline, alles andere als Größen-Hinweis
(`- \`findings\` — 1240 chars, read with \`scratchpad_get('findings')\``), Gesamt-Block ≤2000
Zeichen; was nicht mehr passt, wird als Anzahl ausgewiesen statt still zu verschwinden.

**Slot-Text ist untrusted.** Eine Engine parkt im Zweifel einen Auszug einer gefetchten Seite im
Slot — Text, der als Tool-Result korrekt gewrappt in der *User*-Rolle ankam. Unverpackt
wiedergegeben wäre er ab dem nächsten Turn *System*-Text. Die Slot-Liste liegt deshalb in einem
`UntrustedContent.wrap`-Block (`<scratchpad-notes>`), Titel werden whitespace-kollabiert (ein
Newline im Titel könnte sonst eine Überschrift am Zeilenanfang öffnen), und Inhalt mit einem
beliebigen Zeilenterminator wird nie inline gerendert.

**Reihenfolge-Falle.** Der Marker sitzt auf dem **letzten STATIC**-Block, und `buildSystemBlocks`
sammelt System-Messages aus der **ganzen** Message-Liste — auch solche, die erst hinter der
History stehen. Ein ungetaggtes `SystemMessage.from(...)` nach den Dynamic-Blöcken zieht diese
also in den gecachten Präfix, wo jede Änderung ihn bricht. Zwei Stellen liefen darauf zu und sind
gefixt: Ford hängte die `ARCHIVED_CHAT`-Summaries nach den Dynamic-Blöcken an (jetzt davor), und
Trillians `toLangchain` rendert Chat-Log-Zeilen mit `ChatRole.SYSTEM` — von
`MemoryCompactionService` geschrieben — jetzt als DYNAMIC.

Scope-Grenze v1: der Lookup ist prozess-gebunden — Slots eines beendeten Prozesses erscheinen in
keinem Block. Siehe `planning/archive/scratchpad-review.md` §7.

---

## 6. Tool-Schema-Stabilität

Tools werden gecached, also müssen Reihenfolge und Schema bit-identisch sein. `AnthropicRequestMapper.buildTools()` sortiert die Tool-Liste **alphabetisch nach Name** vor dem JSON-Aufbau:

```java
List<ToolSpecification> sorted = new ArrayList<>(raw);
sorted.sort(Comparator.comparing(ToolSpecification::name));
```

Engines, die Tool-Listen aus `Map`/`Set` zusammenstellen, hatten bisher keine Sortier-Garantie — gleiche Tools, andere Reihenfolge → anderer Cache-Hash. Die zentrale Sortierung im Mapper schließt diese Race-Condition.

JSON-Schemas der einzelnen Tools werden aus den `JsonSchemaElement`-Bäumen von langchain4j gemappt — strikt deterministisch (`LinkedHashMap` für Property-Order, sortierte `required`-Liste).

---

## 7. Response-Mapping & Cache-Token-Telemetrie

`AnthropicResponseMapper.toChatResponse(message)` baut aus dem SDK-`Message` ein langchain4j-`ChatResponse`. Die `TokenUsage` ist eine **`AnthropicTokenUsage`** (Subklasse) mit zusätzlichen Feldern:

```java
public class AnthropicTokenUsage extends TokenUsage {
    long cacheCreationInputTokens;
    long cacheReadInputTokens;
}
```

Die Cache-Counter werden aus `Usage._additionalProperties()` gelesen — die Keys `cache_creation_input_tokens` / `cache_read_input_tokens` stammen unverändert von Anthropic.

### 7.1 Trace-Logging

`AiTraceLogger` rendert die Cache-Tokens und eine Hit-Rate ins Trace-Log:

```
<<< [anthropic:claude-sonnet-4-7] response
[ai/text]
…
[tokens] TokenUsage { input=12340, output=523, total=12863 } cache_create=0 cache_read=8200 hit_rate=39.9%
[finish] STOP
```

Die Hit-Rate wird gegen den vollen Eingabe-Token-Counter berechnet:
`cache_read / (input_tokens + cache_creation + cache_read) × 100`.

### 7.2 Persistente Trace

`LlmTraceDocument` (Mongo) hat diese Felder:

| Feld | Typ | Belegung |
|---|---|---|
| `cacheCreationInputTokens` | `Integer?` | aus `AnthropicTokenUsage`, nur OUTPUT-Rows, nur cache-aware Provider |
| `cacheReadInputTokens` | `Integer?` | dito |
| `implicitCacheReadTokens` | `Integer?` | dito — die Schätzung aus §7.3, nie mit `cacheReadInputTokens` vermischt |
| `providerModel` | `String?` | `providerInstance:model` des antwortenden Wires (bei Fallback-Ketten der, der faktisch abgerechnet hat) |
| `modelAlias` | `String?` | der vom Engine konfigurierte Modellname (`request.parameters().modelName()`) |

`LlmTraceRecorder.recordResponse(...)` setzt die Counter via `instanceof`-Check. `null` heißt: der Provider meldet keine Cache-Counter (typisch Ollama/LM Studio, aber auch OpenAI/Gemini-Gateways, die `cached_tokens` nicht ausgeben). OUTPUT-Rows ohne Cache-Felder sind damit **kein** Anthropic-Merkmal — die Zählung ist provider-agnostisch, seit `CacheAwareTokenUsageAdapter` (OpenAI/Gemini) und `ImplicitCacheEstimator` (Tail-Billing-Gateways) daneben stehen.

`providerModel`/`modelAlias` stehen auf **jeder** Row des Round-Trips und beantworten „welcher Anbieter hat diese Cache-Zahlen produziert?" — die Frage, die der Cache-Tab ohne sie nicht beantworten konnte.

Diese Felder sind die Datengrundlage der Insights-Cache-Ansicht (Cache-Hit-Rate pro Process, aufgesplittet nach Wire, §10.4).


### 7.3 Implicit Cache — Erkennung nicht berichteter Cache-Tokens (Schätzung)

Manche Gateways servieren den Prompt aus einem eigenen Prefix-Cache und berichten nur den **uncached Tail** als `prompt_tokens` — ohne `cached_tokens`-Detail (beobachtet auf einer DeepSeek-Pro-Route: 226 berichtete Input-Tokens bei faktisch ~78k Tokens Request-Volumen). Das ist von außen nicht unterscheidbar von einem ehrlich voll gemeldeten kleinen Prompt — Vance kann die fehlenden Counter nicht messen, aber die Differenz **erkennen**.

**Regel (`ImplicitCacheEstimator`, `vance-brain/ai`):** Ein Call gilt als implizit gecacht, wenn beides gilt:

1. gemeldete Input-Tokens < 50 % des geschätzten Request-Volumens (Messages + Tool-Schemas, ~4 chars/Token), **und**
2. die Lücke > 1.000 Tokens (absoluter Floor gegen Tokenizer-Schätzrauschen).

Zusätzlich: Usage-Objekte, die selbst Cache-Counter tragen (`CacheAwareTokenUsage` — Anthropic direkt, OpenAI/Gemini via Bridge), werden **nie** geschätzt; die Messung schlägt die Schätzung, sonst würde doppelt gezählt.

**Verarbeitung als klar gekennzeichnete Schätzung, nicht als Messung:**

- Ledger: `UsageMeasurement.implicitCacheReadTokens` → `UsageWrite` → `LlmUsageDocument.implicitCacheReadTokens` (per Call) und `LlmUsageDailyDocument.implicitCacheReadTokens` (Tages-Bucket) → `UsageBucketDto.implicitCacheReadTokens` → Usage-Tab („From cache (est.)" / „≈ aus Cache (geschätzt)", nur angezeigt wenn > 0).
- **Kein Kostenanteil**: der Provider hat nur den Tail abgerechnet, die Kostenrechnung auf den gemeldeten Tokens ist bereits korrekt. Der Schätzwert ist rein informativ — er zeigt, wie viel Cache-Ersparnis das Gateway „verschenkt" hat, ohne sie zu melden.
- **Niemals gemischt** mit dem gemessenen `cacheReadTokens`; UI-Spalte und Totals trennen beide explizit ("(est.)"/"≈").

**Ein Rechenweg pro Attempt (Entscheidung 2026-10-05).** Die Schätzung wird genau einmal gerechnet: in der Cache-Normalisierungsschicht (`CacheAwareUsageChatModel` / Streaming-Zwilling), die sie an das Usage-Objekt hängt (`ImplicitCacheTokenUsage`). Ledger und Trace lesen dieselbe Zahl von dort ab (`ImplicitCacheEstimator.implicitCacheReads`) — kein zweiter Estimator-Lauf, keine zwei Wahrheiten. Fällt die Normalisierungsschicht aus (Tests, Sonder-Wires), rechnet der Aufrufer nach — dieselbe pure Funktion.

Die Schätzung ist bewusst konservativ (Threshold 50 % + absoluter Floor): ein falscher Schluss darf nie als Messung auftreten. Ein normaler kleiner Prompt oder Tokenizer-Jitter löst sie nicht aus.

### 7.4 Write-Split 5m/1h in der Abrechnung

Anthropic meldet die Schreib-Counter zweigeteilt: `usage.cache_creation.ephemeral_5m_input_tokens` / `ephemeral_1h_input_tokens` (Summe = `cache_creation_input_tokens`). Da 1h-Schreibzugriffe **~2×** kosten (5m: 1,25×), bucht das Ledger beide Anteile getrennt:

- `AnthropicTokenUsage.cacheCreation1hInputTokens` aus dem typisierten `Usage.cacheCreation()`.
- `UsageMeasurement` / `UsageWrite` / `LlmUsageDocument` / `LlmUsageDailyDocument` tragen `cacheWrite1hTokens` als Anteil an `cacheWriteTokens` (bleibt die Gesamtzahl).
- Kosten: `(cacheWrite − cacheWrite1h) × priceCacheWrite + cacheWrite1h × 2 × priceCacheWrite` in `LlmUsageService.Costs`.
- **Fallback**: fehlt das `cache_creation`-Objekt (alte SDKs, Proxies), bleibt `cacheWrite1hTokens = 0` und alles wird zum 5m-Preis abgerechnet — das alte Verhalten, ohne erfundene Anteile.

Die 1h-Anteile erscheinen als eigene Spalte in der Usage-Tabelle („Cache write (1h TTL)") und als eigene Zeile im Usage-Tab — neben der Gesamtzahl, nie stattdessen.

---

## 8. Cache-Disable — drei Ebenen

| Ebene | Wo | Wann |
|---|---|---|
| **Per-Call** | `AiChatOptions.cacheBoundary = NONE` | Engine setzt selbst, z.B. Debugging |
| **Per-Recipe** | YAML `params.disableCache: true` | Einzelnes Recipe ist cache-feindlich |
| **Global** | `application.yml` → `vance.ai.cache.enabled: false` | Operator kill-switch (Dev / Compliance / Provider-Issue) |

**Auswertungsreihenfolge:**

1. Engine baut `AiChatOptions` mit gewünschter Boundary (Default `SYSTEM_AND_TOOLS_AND_TAIL`).
2. `EngineChatFactory.applyDefaults` liest `process.engineParams.disableCache` — bei `true` → boundary auf `NONE`.
3. `AnthropicProvider.applyGlobalCacheKill` prüft `vance.ai.cache.enabled` — bei `false` → boundary auf `NONE`, immutable Copy via `toBuilder()`.

Drei Schalter sind absichtlich genug: ein Tenant-Setting (Cascade) ist denkbar, aber YAGNI — die Boundary-Lookup-Stelle ist zentral, nachträgliches Einziehen kostet wenig.

---

## 9. Tests

### 9.1 Unit-Tests (`vance-brain/src/test/java/...ai/anthropic/`)

- `AnthropicRequestMapperTest`
  - `cacheBoundary=SYSTEM` → `cache_control` nur auf letzten System-Block
  - `cacheBoundary=SYSTEM_AND_TOOLS` → zusätzlich auf letztes Tool
  - `cacheBoundary=NONE` → kein `cache_control` im Body
  - `cacheTtl=LONG_1H` → `ttl: "1h"` im Marker
  - Tools alphabetisch sortiert über zwei Calls mit unterschiedlicher Insertion-Order
  - `cacheBoundary=SYSTEM_AND_TOOLS_AND_TAIL` → Marker auf dem letzten History-Block, dynamische System-Blöcke als `{role:"system"}`-Messages dahinter (Modell mit `mid-conversation-system`)
  - dasselbe ohne die Capability → Demotion auf `SYSTEM_AND_TOOLS`, kein History-Marker, heutiges Layout
  - Tail-Modus → alle Messages in Block-Array-Form (die Form der letzten Message klappt nicht zwischen Calls)
  - Tool-Loop → Marker auf dem `tool_result`-Block
- `AnthropicResponseMapperTest`
  - Text-only-Response → `AiMessage` mit Text
  - Tool-use-Response → `AiMessage` mit `ToolExecutionRequest`
  - Cache-Counter aus `_additionalProperties` korrekt extrahiert
  - `stop_reason: tool_use` → `FinishReason.TOOL_EXECUTION`


### 9.1a Implicit-Cache-Tests (`vance-brain/ai`)

- `ImplicitCacheEstimatorTest`
  - Tail-Billing → Lücke wird als Schätzung erkannt
  - Tool-Schemas zählen zum Volumen
  - Voll gemeldeter Call → keine Schätzung (beide Thresholds)
  - Kleine Lücke = Rauschen, kein Cache
  - `CacheAwareTokenUsage` (Anthropic / OpenAiTokenUsage mit Details) → nie schätzen
  - `null`-Usage / 0 Input / `null`-Request → 0
- `CacheAwareUsageChatModelTest.accountingDetectsImplicitCacheFromTheBilledTail`
  - End-to-End über den Decorator-Stack: Schätzung landet in `implicitCacheReadTokens`, getrennt von gemessenem `cacheReadTokens`
### 9.2 Integration-Test (opt-in, kostet API-Calls)

In `qa/ai-test/`:

```java
@Test
@EnabledIfApiKeys
void cacheHit_secondCallWithSamePrefix_recordsReadTokens() {
    // 1. Spawn Arthur process, steer "hi"
    // 2. drainTraces; trace[0].cacheCreationInputTokens > 0
    //                 trace[0].cacheReadInputTokens == 0
    // 3. Steer "what's the time"
    // 4. drainTraces; trace[1].cacheReadInputTokens > 0
    //                 trace[1].cacheCreationInputTokens == 0
}
```

Test ist `@EnabledIfApiKeys`-getaggt — läuft nur lokal mit echten Keys, nicht in CI.

---

## 10. Offene Punkte

### 10.1 1h-TTL-Allowlist (✅ implementiert)

Setting `ai.cacheTtl.long` (Cascade `process → project → _tenant`),
comma-separated Recipe-Namen. `EngineChatFactory.applyDefaults` setzt
`cacheTtl=LONG_1H`, wenn der Recipe-Name des Processes in der
Allowlist steht. Greift nur wenn Caching nicht über
`vance.ai.cache.enabled=false` oder `params.disableCache=true`
deaktiviert wurde. Default leer = alle Recipes auf 5min.

### 10.2 Recipe-Audit auf Layout-Konvention (✅ erledigt)

Audit + Migration der Engines (Arthur, Eddie) auf `SystemBlockKind`-
basierte Mehrfach-Blöcke ist erfolgt — siehe §5a.

### 10.3 Sub-Agent-Cache-Vererbung

Bei `process_create_delegate` spawnt ein neuer Process mit eigenem System-Prompt — der erbt **nicht** den Cache des Parents. Das ist Design-Entscheidung: hierarchische Agents (Eddie → Arthur → Ford) haben eigene Personas, Cache-Vererbung wäre kompliziert. v1: nicht umsetzen.

### 10.4 Insights-Dashboard (✅ implementiert)

Cache-Tokens werden auf `LlmTraceDocument` persistiert (§7.2) und pro Process aggregiert:

```
GET /brain/{tenant}/admin/processes/{processId}/cache-stats
→ CacheStatsDto {
    roundTrips, inputTokens, outputTokens,
    cacheCreationInputTokens, cacheReadInputTokens,
    implicitCacheReadTokens,
    hitRate, hitRateIncludingEstimate,
    providers: [ { providerModel, roundTrips, …, hitRate,
                   minCacheableInputTokens } ] }
```

`hitRate = cacheReadInputTokens / (inputTokens + cacheCreation + cacheRead)` — gemessen, fraction in [0.0, 1.0].
`hitRateIncludingEstimate = (cacheRead + implicit) / (input + creation + read + implicit)` — die einzige Zahl, in der Messung und Schätzung zusammentreffen; überall als „≈ / inkl. Schätzung" gekennzeichnet.

`providers` ist der Slice pro `providerModel` (Fallback-Kette = eine Zeile pro antwortendem Wire) und beantwortet „ist das Anthropic-only?" direkt im Tab. `minCacheableInputTokens` kommt aus `ModelInfo` (YAML-Feld `minCacheableInputTokens`; Anthropic: 512–4.096 Tokens je Familie) und macht „0 %, weil zu klein für den Cache" von „0 %, weil der Provider nichts meldet" unterscheidbar — `null`, wenn der Catalog den Wire nicht kennt.

Aggregation in `LlmTraceService.cacheStatsByProcess` als pure-Java-Walk (TTL-bounded Collection, typisch < 100 Trace-Rows pro Process). Tenant-/Session-Scope-Aggregationen wären Mongo-`$group`-Pipelines — kommt, wenn Bedarf real wird. Die Anzeige ist umgesetzt (`vance-face/src/insights/CacheStatsTab.vue`): Hit-Rate mit Balken, Token-Aufschlüsselung (gemessen/geschätzt getrennt), Pro-Provider-Tabelle.

### 10.5 langchain4j-Upstream-PR

Optional langfristig: PR an `langchain4j-anthropic`, der Cache-Marker exposiert. Würde unsere Doppel-Dependency entfernen. Heute nicht relevant — der Direct-Adapter funktioniert und ist näher am SDK-Strom.

---

### 10.6 Live-Abnahme History-Breakpoint (✅ 2026-10-05 über Gateway, Rest offen)

Abgenommen mit `qa/ai-test/PromptCacheAcceptanceE2ETest` (`@Tag("manual")`, Start:
`scripts/qa.sh PromptCacheAcceptanceE2ETest`) gegen OpenRouters Anthropic-Messages-Endpunkt
(`https://openrouter.ai/api/v1/messages`, Modell `anthropic/claude-sonnet-5.5`) — zwei Turns
über den echten Produktweg (`AnthropicProvider.createChat`):

```
turn 1 (write): cacheCreate=4958  cacheRead=0     input=35  answer='READY'
turn 2 (read):  cacheCreate=17   cacheRead=4958  input=35  answer='WOMBAT'
```

- **Shape akzeptiert:** trailing `{role:"system"}`-Messages laufen durch. Die 35
  uncached `input`-Tokens pro Turn sind genau der dynamische Tail — er bleibt außerhalb
  des Caches.
- **Historie einmal geschrieben, dann gelesen:** der volle Turn-1-Präfix wird trotz
  mutiertem Tail gelesen (4.958 = 4.958), der Nachschreibbedarf pro Turn sind die neuen
  17 Token. Genau der Unterschied zum alten Layout: mit dem mutierenden Block in
  `system` invalidiert dessen Änderung den Message-Cache, und Turn 2 läge bei ~0.
- **Tail erreicht das Modell:** die umgezogene Context-Variable (Projekt-Codename) steht
  in der Antwort von Turn 2.

Beobachtet beim Abnehmen (konkret für §5.0): imperative Instruktionen im Tail werden
vom Modell als Prompt-Injection verdächtigt („answer X when asked Y" neben der
User-Message) und ignoriert; neutrale Fakten laufen unbeanstandet. Und Hybrid-Reasoning-
Modelle denken per Default — Output-Caps müssen Thinking-Tokens mitdenken (64-Token-Cap
→ 64 Thinking-Tokens, leere Antwort).

**Offen:**

- Beta-Header-Gegencheck für `ttl: "1h"` (§3) — Gateways nehmen `ttl` an, ob Anthropic den
  Beta-Header noch braucht, ist darüber nicht sichtbar.
- Wiederholung gegen die reine Anthropic-API: starkes Indiz, nicht der letzte Beweis —
  das Gateway normalisiert Requests. Provider-Routing auf `anthropic` pinnen, damit der
  Call nicht über Bedrock/Vertex läuft (anderes Cache-Management).

Der Test liest den Key aus `OPENROUTER_API_KEY` oder `confidential/openrouter-key.txt`,
Modell/URL sind per `VANCE_OPENROUTER_MODEL`/`VANCE_OPENROUTER_BASE_URL` überschreibbar —
und er bleibt `manual`, weil er modellabhängig ist (nur Modelle mit `mid-conversation-system`
fahren das Tail-Layout; sonst demoted der Mapper und die Assertionen messen das falsche).

## 11. Schnittstelle zu anderen Themen

- **Arthur-Plan-Mode** (`arthur-engine.md`): TodoList und Mode-Indikator gehören in den dynamischen Block (Position 5–7 in §5). Plan-Mode-System-Prompts (`arthur-prompt-exploring.md`, `arthur-prompt-planning.md`) bleiben statisch, Cache greift.
- **Eddie-Triage** (`eddie-engine.md`): Working-Memory-Block landet im dynamischen Block (Position 5).
- **Reactive Compaction** (zukünftig): Compaction ändert die Chat-History. Ohne History-Marker ist der Cache nicht betroffen (alles hinter dem Marker); mit `SYSTEM_AND_TOOLS_AND_TAIL` stirbt der History-Treffer beim Rewrite und wird im nächsten Turn neu geschrieben (§5.0, akzeptiert).
- **Recipes** (`recipes.md`): Recipe-Property `disableCache: true` ist die Recipe-Eskape; siehe §8.
- **LLM-Resource-Management** (`llm-resource-management.md`): Per-Call-Provider-Auswahl ist orthogonal zum Caching — pro `AiChat` wird der Cache-Boundary einmal beim Build entschieden und bleibt für alle Calls dieser Instanz fest.

---

## 12. Referenz

- Anthropic Prompt Caching: https://docs.anthropic.com/en/docs/build-with-claude/prompt-caching
- Anthropic Java SDK: https://github.com/anthropics/anthropic-sdk-java
- Implementation: `vance-brain/src/main/java/de/mhus/vance/brain/ai/anthropic/`
- Trace-Schema: `vance-shared/src/main/java/de/mhus/vance/shared/llmtrace/LlmTraceDocument.java`
