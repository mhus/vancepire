# Provider-Abstraktion aufräumen: ProviderType-Enum + CacheAwareTokenUsage

> Zwei kleine, orthogonale Eingriffe in `vance-brain/ai/`, die die
> Anthropic-Sonderfälle aus dem generischen Code ziehen, ohne die
> Cache-Mechanik selbst anzufassen. Voraussetzung für den nächsten
> Provider-Adapter (OpenAI / Self-Hosted), ohne den `instanceof`-Wildwuchs
> zu wiederholen. Stand: 2026-05-07.

---

## 1. Executive Summary

Der Cache-Flow (`AiChatOptions.cacheBoundary` / `cacheTtl` →
`AnthropicRequestMapper` → `cache_control` am Anthropic-SDK) ist sauber
durchgereicht. Was windig ist, sind **vier Stellen mit String-`"anthropic"`
oder `instanceof AnthropicTokenUsage`** — Symptome derselben fehlenden
Abstraktion an zwei verschiedenen Achsen:

- **Identifikation/Dispatch** (welcher Provider ist das?) — heute über
  String-Keys (`"anthropic"`).
- **Datenform** (kommen Cache-Counter mit der Antwort?) — heute über
  `instanceof` auf eine konkrete Subklasse.

Der Plan löst beide:

| # | Eingriff | Behebt | Aufwand |
|---|----------|--------|---------|
| A | `CacheAwareTokenUsage`-Interface | `instanceof AnthropicTokenUsage` an 2 Stellen | ~0.5 Tage |
| B | `ProviderType`-Enum + Provider-/Chat-API-Erweiterung | String-Konstanten an ≥4 Stellen | ~1.5 Tage |

Beide sind unabhängig deploybar. Reihenfolge **A vor B** empfohlen, weil
A trivial ist und sofort den Trace-Code sauberer macht.

---

## 2. Befund: was sauber ist

Die Capability-Schicht für Caching steht. Nicht anfassen:

- `AiChatOptions.cacheBoundary: CacheBoundary` (`NONE`,
  `SYSTEM_AND_TOOLS`, `SYSTEM`, …) — anbieter-neutrales Feld. Engines
  setzen, Adapter interpretieren.
- `AiChatOptions.cacheTtl: CacheTtl` (`DEFAULT_5MIN`, `LONG_1H`) —
  ebenso neutral; nur der Anthropic-Adapter verwertet `LONG_1H` heute.
- `AnthropicProvider` baut `AnthropicDirectChatModel` /
  `AnthropicDirectStreamingChatModel` direkt am Anthropic-SDK vorbei
  an langchain4j-anthropic, weil dort `cache_control` nicht zugänglich
  ist. Bewusste Entscheidung, kein Hack.
- `AnthropicRequestMapper.applyCacheMarkers()` setzt `cache_control` auf
  System- und Tool-Blocks gemäß `CacheBoundary`. Layout-Konvention aus
  `specification/public/prompt-caching.md` §5.
- `EngineChatFactory.applyDefaults()` zieht zwei Konfigurations-Quellen
  auf die Options:
  - Recipe-Param `disableCache: true` → `CacheBoundary.NONE`
  - Setting-Cascade `ai.cacheTtl.long` (Recipe-Allowlist) →
    `CacheTtl.LONG_1H`
- `AnthropicProvider.applyGlobalCacheKill()` lässt `vance.ai.cache.enabled`
  immer gewinnen — Operator-Kill-Switch, sticht Recipe und Engine.

**Folge:** Dieser Plan ändert *kein* Verhalten und *keine* Wire-Form. Er
zieht nur die Provider-Sonderfälle aus generischen Klassen heraus.

---

## 3. Befund: was windig ist

### 3.1 String-Konstanten für Provider-Identität

| Datei | Stelle | Form |
|---|---|---|
| `ai/anthropic/AnthropicProvider.java:40` | `public static final String NAME = "anthropic";` | String-Konstante |
| `ai/AiModelService.java:25` | `Map<String, AiModelProvider> providers` | String-keyed Map |
| `ai/AiChatConfig.java` | `provider()` als `String` | String über die ganze Cascade |
| `memory/MemoryCompactionService.java:79` | `private static final String DEFAULT_PROVIDER = "anthropic";` | String-Default |

Tippfehler-anfällig, kein Compile-Time-Check, kein typsicheres Switch.
Sobald ein zweiter Provider-Adapter dazu kommt, vermehrt sich das.

### 3.2 `instanceof`-Provider-Type-Check für Cache-Counter

| Datei | Stelle |
|---|---|
| `ai/LlmTraceRecorder.java:134` | `if (usage instanceof AnthropicTokenUsage atu) { cacheCreate = …; cacheRead = …; }` |
| `ai/AiTraceLogger.java:78` | exakt derselbe Check, eine Codezeile später nochmal |

Der `instanceof`-Pattern ist nicht falsch, nur **die geprüfte Klasse ist
zu konkret**. Wenn `OpenAiTokenUsage` mit `prompt_tokens_details.cached_tokens`
dazu kommt, brauchen beide Stellen einen zweiten Zweig.

---

## 4. Eingriff A — `CacheAwareTokenUsage`-Interface

### 4.1 Ziel

`instanceof` bleibt — aber gegen eine **Capability** statt gegen einen
konkreten Provider-Typ. Damit können beliebig viele Provider denselben
Trace-Code bedienen, ohne dass `LlmTraceRecorder` /
`AiTraceLogger` etwas davon wissen.

### 4.2 Neue Datei

```
vance-brain/src/main/java/de/mhus/vance/brain/ai/CacheAwareTokenUsage.java
```

```java
package de.mhus.vance.brain.ai;

/**
 * Capability-marker for {@link dev.langchain4j.model.output.TokenUsage}
 * subclasses that expose prompt-cache counters. Adapters whose backend
 * reports cached input tokens (Anthropic's {@code cache_creation_input_tokens}
 * / {@code cache_read_input_tokens}, OpenAI's
 * {@code prompt_tokens_details.cached_tokens}, …) implement this on
 * their {@code TokenUsage}-subclass so the trace layer can read counters
 * uniformly via {@code usage instanceof CacheAwareTokenUsage}.
 *
 * <p>Counters are <b>additive</b> to {@code inputTokenCount}: the
 * standard {@code TokenUsage.inputTokenCount} carries uncached input,
 * cache-creation and cache-read tokens come on top. Total billable
 * input = {@code inputTokenCount + cacheCreation + cacheRead} (with
 * provider-specific multipliers — Anthropic: 1.25× write / 0.1× read).
 */
public interface CacheAwareTokenUsage {

    /** Tokens written to the prompt cache on this call. {@code 0} when none. */
    long cacheCreationInputTokens();

    /** Tokens read from the prompt cache on this call. {@code 0} when none. */
    long cacheReadInputTokens();
}
```

### 4.3 Änderung an `AnthropicTokenUsage`

```java
public class AnthropicTokenUsage extends TokenUsage implements CacheAwareTokenUsage {
    // bestehende Felder + Konstruktor unverändert

    @Override public long cacheCreationInputTokens() { return cacheCreationInputTokens; }
    @Override public long cacheReadInputTokens()     { return cacheReadInputTokens; }
}
```

Die `@Getter`-Lombok-Methoden bleiben — Interface-Methoden delegieren
(oder Lombok-Methoden umbenennen und Interface-Methoden direkt
generieren lassen). Bestehende Aufrufer von `getCacheCreationInputTokens()` /
`getCacheReadInputTokens()` werden auf die Interface-Methoden umgestellt
(siehe 4.4).

### 4.4 Trace-Code anpassen

**`LlmTraceRecorder.java` (~Zeile 134):**

```java
// vorher
if (usage instanceof AnthropicTokenUsage atu) {
    cacheCreate = (int) atu.getCacheCreationInputTokens();
    cacheRead = (int) atu.getCacheReadInputTokens();
}

// nachher
if (usage instanceof CacheAwareTokenUsage cau) {
    cacheCreate = (int) cau.cacheCreationInputTokens();
    cacheRead = (int) cau.cacheReadInputTokens();
}
```

**`AiTraceLogger.java` (~Zeile 78):**

Analog. Die Hit-Rate-Berechnung bleibt unverändert — sie liest dieselben
Werte.

### 4.5 Aufwand & Tests

- **Aufwand:** ~0.5 Tage (1 neues Interface, 1 Klasse erweitert, 2
  Stellen umgestellt).
- **Tests:** Bestehende Tests, die `AnthropicTokenUsage`-Instanzen
  bauen, laufen unverändert. Optional ein neuer Unit-Test, der einen
  Mock-`CacheAwareTokenUsage` an den Trace-Recorder gibt und prüft,
  dass die Counter korrekt landen.
- **Migrations-Risiko:** keins. Reine additive Schnittstelle.

---

## 5. Eingriff B — `ProviderType`-Enum

### 5.1 Ziel

String-Identifikation in den Provider-Adaptern, dem Service-Lookup, dem
`AiChatConfig` und in den Defaults durch ein Enum ersetzen — typsicher,
mit Compile-Time-Check, ohne den YAML-Wire-Namen kaputt zu machen.

### 5.2 Neue Datei

```
vance-brain/src/main/java/de/mhus/vance/brain/ai/ProviderType.java
```

```java
package de.mhus.vance.brain.ai;

import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Closed set of LLM provider backends Vance speaks to. Each constant
 * carries the {@code wireName} that appears in YAML settings, recipe
 * configs, MongoDB documents and trace records — the existing
 * lower-case strings ({@code "anthropic"}, {@code "gemini"}, …)
 * are preserved verbatim so no migration is needed on the persistence
 * layer.
 *
 * <p>New backends are added by appending a constant. Resolving from
 * an arbitrary inbound string (settings cascade, REST payload) goes
 * through {@link #fromWireName(String)} which is case-insensitive but
 * fails fast on unknown values.
 */
public enum ProviderType {
    ANTHROPIC("anthropic"),
    OPENAI("openai"),
    GEMINI("gemini"),
    OLLAMA("ollama"),
    AZURE_OPENAI("azure-openai");

    private final String wireName;

    ProviderType(String wireName) { this.wireName = wireName; }

    public String wireName() { return wireName; }

    private static final Map<String, ProviderType> BY_WIRE = Stream.of(values())
            .collect(Collectors.toUnmodifiableMap(p -> p.wireName, p -> p));

    /** Case-insensitive lookup; {@link Optional#empty()} on unknown. */
    public static Optional<ProviderType> fromWireName(String s) {
        if (s == null) return Optional.empty();
        return Optional.ofNullable(BY_WIRE.get(s.trim().toLowerCase(Locale.ROOT)));
    }

    /** Strict variant for boot-time / config validation. */
    public static ProviderType requireWireName(String s) {
        return fromWireName(s).orElseThrow(() ->
                new IllegalArgumentException("Unknown provider wire-name: '" + s + "'"));
    }
}
```

### 5.3 `AiModelProvider`-Interface erweitern

Neue Pflichtmethode `getType()`. `getName()` bleibt **vorerst**, defaulted
auf `getType().wireName()`:

```java
public interface AiModelProvider {
    /** Typed identity. Replaces the loose {@link #getName()} string. */
    ProviderType getType();

    /** Wire-name (lowercase). Matches {@code AiChatConfig.provider()}. */
    default String getName() {
        return getType().wireName();
    }

    AiChat createChat(AiChatConfig config, AiChatOptions options);
}
```

`AnthropicProvider`:

```java
@Override public ProviderType getType() { return ProviderType.ANTHROPIC; }
// die bestehende NAME-Konstante kann bleiben oder als
//   public static final String NAME = ProviderType.ANTHROPIC.wireName();
// stehen — ein Schritt sanfter als sofort entfernen
```

### 5.4 `AiModelService` umbauen

```java
private final Map<ProviderType, AiModelProvider> providers;

public AiModelService(List<AiModelProvider> providerBeans) {
    this.providers = providerBeans.stream().collect(
            Collectors.toUnmodifiableMap(
                AiModelProvider::getType,
                p -> p,
                (a, b) -> { throw new IllegalStateException(
                        "Duplicate AiModelProvider type: " + a.getType()); }));
    log.info("Registered AI providers: {}", providers.keySet());
}

public AiChat createChat(AiChatConfig config, AiChatOptions options) {
    ProviderType type = ProviderType.requireWireName(config.provider());
    AiModelProvider provider = providers.get(type);
    if (provider == null) {
        throw new AiChatException(
                "No adapter for provider " + type
                        + " — registered: " + providers.keySet());
    }
    return provider.createChat(config, options);
}
```

`hasProvider(String)` bleibt für Rückwärts-Kompatibilität. Optional eine
zweite Variante `hasProvider(ProviderType)` für neue Aufrufer.

### 5.5 `AiChatConfig` — neuer Convenience-Getter

`provider()` bleibt `String` (Settings-Cascade liefert Strings, Persistenz
liefert Strings). Zusätzlich:

```java
public ProviderType providerType() {
    return ProviderType.requireWireName(provider());
}
```

Damit ist die Validierung am Boot-Pfad — Recipes / Settings mit
unbekanntem Provider scheitern beim ersten Build des `AiChatConfig`,
nicht erst beim Dispatch.

### 5.6 `AiChat`-Interface erweitern

```java
public interface AiChat {
    String getName();
    ProviderType providerType();   // NEU — ergänzt die bisherige String-Identität
    String ask(String question);
    String askStream(String question, Consumer<String> tokenConsumer);
    ChatModel chatModel();
    StreamingChatModel streamingChatModel();
    boolean isAvailable();
}
```

`StandardAiChat` kriegt das Feld:

```java
public class StandardAiChat implements AiChat {
    private final ProviderType providerType;
    // …
    public StandardAiChat(String name, ProviderType providerType,
                          ChatModel sync, StreamingChatModel streaming,
                          AiChatOptions options) {
        this.name = name;
        this.providerType = providerType;
        // …
    }
    @Override public ProviderType providerType() { return providerType; }
}
```

`AnthropicProvider.createChat()` reicht `ProviderType.ANTHROPIC` ans
`StandardAiChat`-Construct durch.

### 5.7 `MemoryCompactionService` aufräumen

```java
// vorher
private static final String DEFAULT_PROVIDER = "anthropic";

// nachher
private static final ProviderType DEFAULT_PROVIDER = ProviderType.ANTHROPIC;

// und an der Verwendungsstelle
String providerWire = settings.getStringValue(...).orElse(DEFAULT_PROVIDER.wireName());
```

Dieselbe Behandlung für jede weitere String-Default-Konstante, die
beim Grep auftaucht (`grep -rn '"anthropic"' vance-brain/src/main/java/`).

### 5.8 Was nicht angefasst wird

- **YAML / MongoDB / REST-Wire-Form** bleibt unverändert — `wireName()`
  liefert dieselben Lower-Case-Strings, die der Bestand schon schreibt
  und liest.
- **Recipes (`vance-defaults/recipes/*.yaml`)** — keine Änderung.
- **Settings-Schlüssel** (`ai.default.provider`) — keine Änderung.
- **`AiChatOptions.cacheBoundary` / `cacheTtl`** — keine Änderung.
  Caching ist Kapselungs-frei.

### 5.9 Aufwand & Tests

- **Aufwand:** ~1.5 Tage (1 Enum, 4 Interface-/Klassen-Erweiterungen,
  1 String-Default-Konstante umstellen, 1 zusätzlicher Konstruktor-Param
  in `StandardAiChat` und Aufrufer).
- **Tests:**
  - Neuer Unit-Test `ProviderTypeTest` — Lookup-Fälle (case-insensitive,
    Trim, Unknown).
  - Bestehende `AiModelService`-Tests laufen — sie nutzen nur
    `createChat(...)`. Eine zusätzliche Assertion, dass ein Recipe mit
    unbekanntem `provider`-String nicht mehr beim Dispatch, sondern
    beim Config-Build scheitert.
- **Migrations-Risiko:** gering. Wenn ein Test einen `AiModelProvider`-
  Mock hat, kriegt der eine zusätzliche `getType()`-Stub-Methode (sonst
  Compile-Fehler). Schnell auffindbar.

---

## 6. Reihenfolge & Roll-out

1. **A1** — `CacheAwareTokenUsage` einziehen + `AnthropicTokenUsage`
   `implements`-Klausel ergänzen. (1 Commit, ~30 min.)
2. **A2** — `LlmTraceRecorder` und `AiTraceLogger` umstellen. (1 Commit,
   ~15 min, plus Tests.)
3. **B1** — `ProviderType`-Enum + `AiModelProvider.getType()`. (1 Commit,
   alle Provider-Beans kriegen die Methode.)
4. **B2** — `AiModelService` auf `Map<ProviderType, …>` umbauen. (1 Commit.)
5. **B3** — `AiChat.providerType()` + `StandardAiChat`-Konstruktor +
   `AiChatConfig.providerType()`. (1 Commit.)
6. **B4** — `MemoryCompactionService` und sonstige String-Defaults
   umstellen. (1 Commit.)

Jeder Commit grünt für sich. Reihenfolge (1)–(2) und (3)–(6) sind
unabhängig, können in beliebiger Reihenfolge laufen.

---

## 7. Was dieser Plan **nicht** tut

- **Kein neues Capability-Feld** in `AiChatOptions` — kein Thinking, kein
  JSON-Schema, kein Multimodal. Diese Erweiterungen sind separat geplant
  (siehe Diskussion in `claude-code-compare.md` §7 + Capability-Pattern-
  Skizze in der Konversation vom 2026-05-07).
- **Kein OpenAI-Adapter** — der Plan macht das Gerüst nur freundlich für
  einen späteren Adapter, fügt ihn aber nicht hinzu.
- **Kein langchain4j-Bypass-Refactor** — die `chatModel()` / `streamingChatModel()`-
  Escape-Hatch in `AiChat` bleibt. Sie bleibt der Weg an
  langchain4j-Features dran zu kommen, die wir nicht durchreichen.
- **Keine Änderung an Wire-Form / Persistenz / Settings-Keys**.

---

## 8. Akzeptanzkriterien

- `grep -rn '"anthropic"' vance-brain/src/main/java/` liefert nur noch
  Treffer in `ProviderType.java` (das Enum selbst) und ggf. in
  `AnthropicProvider.NAME` (falls die Konstante als Convenience
  stehen bleibt).
- `grep -rn 'instanceof AnthropicTokenUsage' vance-brain/src/main/java/`
  liefert keine Treffer mehr.
- `grep -rn 'instanceof CacheAwareTokenUsage' vance-brain/src/main/java/`
  liefert genau zwei Treffer (`LlmTraceRecorder`, `AiTraceLogger`).
- `mvn -pl vance-brain test` grün.
- `wb build` grün.
- Manuelle Probe: ein Recipe mit `provider: tippfehler` scheitert beim
  Process-Spawn mit `IllegalArgumentException: Unknown provider wire-name:
  'tippfehler'` — nicht erst beim ersten LLM-Call.
