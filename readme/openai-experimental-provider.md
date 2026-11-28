# OpenAI Experimental Provider (`openai-experimental`)

## Kontext — warum es diesen Provider gibt

OpenAIs Reasoning-native Modelle der `gpt-5.*`-Familie (`gpt-5.6-sol`,
`gpt-5.6-luna`, `gpt-5.6-terra`, `gpt-5`, `gpt-5-mini`, `gpt-5-nano`)
lehnen die Kombination von `reasoning_effort` mit Function-Tools auf dem
`/v1/chat/completions`-Endpoint mit HTTP 400 ab (verifiziert
2026-08-10):

```
"Function tools with reasoning_effort are not supported for
 gpt-5.6-sol in /v1/chat/completions. To use function tools, use
 /v1/responses or set reasoning_effort to 'none'."
```

Da jeder Engine-Turn bei Vance ein Tool-Manifest schickt, sind diese
Modelle auf dem Chat-Completions-Endpoint nur im „stummen" Modus
(`reasoning_effort: none`) nutzbar — sie *sind* Reasoning-Modelle, dürfen
aber nicht denken. Der Workaround in der bundled Quirk-Rule
(`model-quirks.yaml`: `gpt-5*` → `reasoningEffortWhenOff: "none"`)
hält die Turns am Leben, macht aber die zentrale Fähigkeit der Modelle
unnutzbar.

Der saubere Weg wäre, dass langchain4js `OpenAiChatModel` selbst
`/v1/responses` spricht (wo die Kombination supported ist). Upstream ist
das nicht absehbar; der Stand 1.18.1 liefert jedoch bereits zwei
`@Experimental`-Klassen, die genau diesen Endpoint sprechen:
`OpenAiResponsesChatModel` (sync) und `OpenAiResponsesStreamingChatModel`
(streaming). Beide exposeen `reasoningEffort(...)`,
`toolSpecifications(...)`, `reasoningSummary(...)` als Builder-Methoden
— die Kombination, die auf `/chat/completions` abgelehnt wird, ist auf
`/v1/responses` supported.

## Lösung — ein eigener, additive Provider

Vance bekommt einen zweiten OpenAI-Provider-Typ `openai-experimental`,
der den `/v1/responses`-Endpoint über `OpenAiResponsesChatModel`
spricht. Er ist **additiv**: der bestehende `openai`-Provider
(`/chat/completions`) bleibt unangetastet, alle Nicht-Reasoning-native-
Modelle (gpt-4o, gpt-4.1, glm-*, kimi-*, …) laufen weiterhin darüber.
Tenant/Projekt wählt den Endpoint pro Modell-Instance via
`ai.provider.<instance>.type=openai-experimental`.

### Warum „experimental" im Namen

Der Provider ist ein **temporärer Brückenbau**, kein dauerhaftes
Architekturelement. Er verschwindet, sobald entweder

- langchain4j `OpenAiResponsesChatModel` als `@Experimental` fallen
  lässt, **oder**
- `OpenAiChatModel` selbst `/v1/responses` spricht, **oder**
- Vance auf einen Upstream-Pfad wechselt, der Reasoning+Tools auf
  Chat-Completions erlaubt.

Der Name `openai-experimental` (statt `openai-responses`) macht diesen
Status im `ProviderType`-Enum, in Settings, in Logs und in der
Persistenz sichtbar. Ein Tenant, der ihn konfiguriert, sieht sofort:
„das ist experimentell, nicht production-grade".

### Warum ein eigener Provider-Typ, nicht ein Flag am `openai`-Provider

Ein Flag am bestehenden `OpenAiProvider` hätte zwei Clients in einer
Klasse vereint (unterschiedliche Builder, unterschiedliche
`OutputTokenParam`-Semantik: `max_tokens` vs `maxOutputTokens`,
unterschiedliche Unsupported-Params: Responses kennt kein `stop`,
`frequency_penalty`, `presence_penalty`). Das gibt Verzweigungen an
vielen Stellen und macht die bestehende, getestete
`/chat/completions`-Logik instabil. Ein eigener Provider-Typ hält die
beiden Pfade sauber getrennt — und `AbstractChatProvider` gibt jedem
gratis: Resilience, Usage-Accounting, Response-Sanitizer,
Message-Parser, System-Message-Merge, Unsupported-Params-Strip.

## Architektur

### `ProviderType.OPENAI_EXPERIMENTAL`

Eine neue Konstante im closed Enum, `wireName: "openai-experimental"`,
`requiresApiKey: true`. Lazy by design: der Enum-Wert ist nur ein Key in
`AiModelService.providers`; die Provider-Bean wird beim Boot von Spring
instanziiert (unvermeidlich für `@Component`s), aber die Modell-YAMLs
werden lazy beim ersten Zugriff geparst (Document-Cascade) und der
Chat-Client pro `createChat`-Aufruf gebaut.

### `OpenAiExperimentalProvider`

Neue Klasse in `vance-brain/.../ai/openaiexperimental/`, erbend von
`AbstractChatProvider`. Bauplan ist `LmStudioProvider` (der ebenfalls
den OpenAI-Stack über einen eigenen Provider-Typ nutzt). Überschreibt
nur:

- `getType()` → `ProviderType.OPENAI_EXPERIMENTAL`
- `buildModels(config, options, modelInfo)` → baut
  `OpenAiResponsesChatModel.builder()` / `OpenAiResponsesStreamingChatModel.builder()`
  mit `baseUrl`, `apiKey`, `modelName`, `temperature`, `topP`,
  `maxOutputTokens`, `reasoningEffort`, `reasoningSummary`,
  `promptCacheKey`/`promptCacheRetention`, `httpClientBuilder` (mit
  `connectTimeout`/`readTimeout`), `logRequests`/`logResponses`.
  Der Responses-Builder hat keine `timeout(...)`-Convenience (wie
  `OpenAiChatModel`) — der Timeout wird direkt am `HttpClientBuilder`
  gesetzt, dieselben Defaults wie `OpenAiChatModel` (connectTimeout =
  timeout, Fallback 15 s; readTimeout = timeout / streamTimeout).
- `listAvailableModels(req)` → `GET /v1/models` (shared Route,
  identische Shape wie `OpenAiProvider`; Responses-API sharet die
  `/models`-Route).

Alles andere (`createChat`-Template, accounting, sanitizer, parser,
merge, stripUnsupported) erbt er von `AbstractChatProvider`.

### Reasoning-Mapping

`ThinkingLevel` (Vance: `OFF/MINIMAL/LOW/MEDIUM/HIGH`) →
`reasoning_effort` (lowercase wire form). Das entspricht der
Besteh-Logik in `OpenAiProvider.mapReasoningEffort`, die wir für diesen
Provider wiederverwenden. Werte `xhigh`/`max` (die pi kennt) gibt es in
Vance nicht und werden für v1 nicht gebraucht.

**`reasoningSummary`**: setzen wir auf `"auto"` (Default-Wert), damit
die Reasoning-Summary zurückkommt. `OpenAiResponsesClient` mappt die
Summary auf `AiMessage.thinking()` (siehe lc4j-Quelle Zeile 516:
`AiMessage.builder().text(text).thinking(thinking)...`). Das ist
derselbe Kanal wie `OpenAiProvider`'s `returnThinking(true)` —
Foot's „💭 thoughts" funktioniert ohne Änderung. **Nur wenn Reasoning
an ist** — bei `reasoning_effort: "none"` (Quirk-Rule-Off-Wert) wird
keine Summary angefordert, weil es nichts zusammenzufassen gibt.

### Output-Tokens

`OpenAiResponsesChatModel` nutzt einheitlich `maxOutputTokens(...)` —
kein Wechsel zwischen `max_tokens` und `max_completion_tokens` mehr wie
beim `/chat/completions`-Pfad (`OutputTokenParam`). Das ist sogar
sauberer. `OutputTokenParam` wird für `openai-experimental`-Modelle
ignoriert (kann in den YAMLs entfallen).

### Unsupported Params

Der Responses-Endpoint kennt *kein* `stop`, `frequency_penalty`,
`presence_penalty` (sie werfen `UnsupportedFeatureException` in
`OpenAiResponsesChatModel.validate`); der Builder hat außerdem keine
`seed`-Methode. Die `unsupportedParams`-Liste in den YAMLs muss das
reflektieren, sonst crashen die Builder-Validate. Default für die
gpt-5.6-YAMLs: `unsupportedParams: [frequency_penalty, presence_penalty,
stop, seed]`. `temperature` und `top_p` unterstützt der
Responses-Endpoint (im Gegensatz zu `/chat/completions` für die
gpt-5-Familie) — sie bleiben abgeschaltet nur, wenn die Quirk-Rule
greift; die YAML übersteuert das explizit.

### Prompt-Caching

`OpenAiResponsesChatModel` expose `promptCacheKey(...)` und
`promptCacheRetention(...)` als native Builder-Methoden (keine
Custom-Params mehr). Der Provider übersetzt
`OpenAiProvider.buildCacheParameters`-Logik in die nativen Builder,
wieder via `vance.ai.cache.enabled`-Switch und `CacheBoundary`.

### Modell-YAMLs

Die drei `gpt-5.6-*`-Modelle werden unter `_vance/model/openai-experimental/`
angelegt (die alten unter `openai/` bleiben unangetastet — Tenants, die
`gpt-5.6-sol` noch unter `openai` betreiben, kriegen weiterhin das
stumme Verhalten). Änderungen an der neuen YAML:

- `capabilities: [thinking, vision]` (statt nur `[vision]`) — der
  Provider akzeptiert Thinking jetzt wirklich.
- `reasoningEffortWhenOff` wird *nicht* gesetzt — die `gpt-5*`-Quirk-Rule
  liefert `"none"` provider-agnostisch, was auf dem Responses-Endpoint
  gültig ist (siehe Quirk-Rule-Absatz).
- `outputTokenParam` entfällt — `maxOutputTokens` ist der einzige Weg.
- `unsupportedParams: [frequency_penalty, presence_penalty, stop, seed]`
  explizit — übersteuert die Quirk-Rule, die sonst `temperature`/`top_p`
  strippen würde (siehe Quirk-Rule-Absatz).
- Pricing/Context-Window/defaultMaxOutputTokens/size bleiben identisch.

Neue `_provider.yaml` unter `openai-experimental/`:
`wireType: openai`, `authType: api-key`, `maxTools: 128` (derselbe Cap
wie `openai`).

### Quirk-Rule

Die `gpt-5*`-Rule in `model-quirks.yaml` setzt
`reasoningEffortWhenOff: "none"` und `unsupportedParams: [temperature,
top_p, frequency_penalty, presence_penalty, stop]` (für
`/chat/completions`). Das Matching ist **provider-agnostisch** — die Rule
matcht auf Model-Wire-Name, greift also auch für `gpt-5.6-sol` unter
`openai-experimental`.

**`reasoningEffortWhenOff: "none"`** ist auf dem Responses-Endpoint ein
gültiger Wert („kein Reasoning") und stört nicht. Die neue YAML setzt
das Feld nicht — die Quirk-Rule liefert es, und das ist korrekt: ein
Recipe ohne `thinking:`-Param bekommt `reasoning_effort: "none"`, und
der Provider fragt keine `reasoningSummary` an. Wenn ein Recipe
`thinking: medium` verlangt, gewinnt `gateThinkingLevel → MEDIUM →
"medium"` über den Off-Wert.

**`unsupportedParams`** müsste die Quirk-Rule `temperature`/`top_p`
strippen — die der Responses-Endpoint aber supportet. Die neue YAML
setzt `unsupportedParams` explizit (`[frequency_penalty,
presence_penalty, stop, seed]`) und übersteuert die Rule. YAML gewinnt
über Quirk (Merge: per-Modell schlägt Rule). Die Quirk-Rule bleibt für
`openai`-Instanzen von `gpt-5*`-Modellen unverändert aktiv.

## Tests

- **Unit-Test** `OpenAiExperimentalProviderCacheParametersTest` (9
  Tests): Cache-Parameter-Mapping (`buildCacheParameters`: globaler
  Switch, `CacheBoundary`, `CacheTtl`), `deriveCacheKey` (deterministisch,
  differs by model/apiKey, leakt keinen Key), Cross-Check dass der
  Cache-Key identisch zum legacy `OpenAiProvider` ist (Cache-Locality
  beim Provider-Wechsel). Pattern wie `OpenAiProviderCacheParametersTest`.
  `buildModels` selbst wird nicht direkt getestet — der Bau des
  `OpenAiResponsesChatModel`-Paars brauchte einen Live-HTTP-Client.
- **Catalog-Contract-Tests** in `ModelCatalogTest` (3 neu): `gpt-5.6-sol`
  unter `openai-experimental` hat `THINKING`-Capability, `unsupportedParams`
  übersteuert die Quirk-Rule (behält `temperature`/`top_p`),
  `reasoningEffortWhenOff` ist `"none"` (Quirk-Rule greift).
- **IT (Tag `llm`, opt-in)**: echter `gpt-5.6-sol`-Call mit
  `thinking: medium` + Tool-Manifest — der Test, der heute 400 werfen
  würde und nach dem Fix grün wird. Braucht
  `confidential/init-settings.yaml` mit OpenAI-Creds. Aufruf nur via
  `scripts/qa.sh all` oder `scripts/qa.sh <TestName>`. **Noch offen** — wartet auf
  Credentials.

## Doku / Migration

Dieses `readme`-Dokument ist die Referenz. Die bundled YAML-Notizen in
den `gpt-5.6-*.yaml` werden ersetzt — statt „NOT thinking, Revisit when
Vance speaks /v1/responses" steht dort „Runs via
`openai-experimental` (Responses-Endpoint); thinking supported". Die
Spec-Referenz in `CLAUDE.md` (Abschnitt „Modell-Metadaten") wird nicht
erweitert — der Provider ist ein Implementierungsdetail, kein
Produktfeature; das `readme` reicht.

## Verfallsdatum

Wenn langchain4j `OpenAiResponsesChatModel` stable ist oder
`OpenAiChatModel` selbst `/v1/responses` spricht: Provider entfernen,
Modell-YAMLs zurück nach `openai/` verschieben, `ProviderType`-Konstante
entfernen (mit Settings-Migration für Tenants, die
`openai-experimental` konfiguriert hatten). Ein `@Deprecated`-Marker
auf dem Provider markiert den Übergang.
