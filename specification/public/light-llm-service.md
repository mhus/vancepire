# Vancetope — Light LLM Service

> Zentraler Helper-Service für **Single-Shot-LLM-Calls** mit Recipe als Config-Profil. Kein Process-Spawn, kein Lane-Lock, kein eigener Chat-Audit-Trail. Wer einen schnellen LLM-Call braucht (Klassifikation, Title-Generierung, Discovery, Anti-Halluzinations-Check, Summary), nutzt diesen Service statt einer eigenen `ThinkEngine` zu schreiben oder `ChatModel` direkt zu wiren.
>
> Das Recipe-System dient als **Konfigurations-Layer** (Modell-Alias, Pebble-Template, Schema-Retry-Budget, Fallback-Models) — exakt der gleiche Mechanismus den Engines heute schon nutzen. Tenants können einzelne Light-LLM-Use-Cases per Recipe-Override umkonfigurieren ohne Code-Eingriff.
>
> Siehe auch: [recipes](recipes.md) | [llm-resource-management](llm-resource-management.md) | [jeltz-engine](jeltz-engine.md) | [how-do-i](how-do-i.md)

---

## 1. Zweck & Abgrenzung

**Problem.** Mehrere Use-Cases brauchen einen Single-Shot-LLM-Call mit tenant-konfigurierbarer Modellwahl, Pebble-templated Prompt und optionaler JSON-Schema-Validierung:

- Discovery (`how_do_i` — Source-Catalog matching, siehe [how-do-i](how-do-i.md))
- Title-Generation für Sessions
- Intent-Classification für Routing
- Inbox-Summary-Generation
- Anti-Halluzinations-Cross-Check
- Künftig: Pseudonymisierung, Keyword-Extraktion, Sentiment-Check

Jeder dieser Calls als eigene Mini-`ThinkEngine` zu bauen ist teurer Overkill: Spawn-Lifecycle, Chat-History-Schreibe, Lane-Lock, Process-Event-Routing. Die meisten Use-Cases brauchen nichts davon — nur den LLM-Call selbst.

`JeltzEngine` macht intern genau das, was wir hier wollen — aber als gespawnte Engine, weil sie als User-Facing Worker gedacht war. Wir brauchen das gleiche Pattern als **nicht-spawn** Service-API.

**Lösung.** Ein `@Service`-Bean, der das Pattern *"Recipe als Config-Profil → ChatModel.chat → Schema-Loop"* zentral kapselt. Erster Konsument: `DiscoveryService`. Weitere Use-Cases können später ergänzen, ohne dass das Pattern dupliziert wird.

**Was es nicht ist:**

- Kein Ersatz für `ThinkEngine` — wo User-Facing Worker mit Lifecycle/Audit/Chat-History gebraucht werden, bleiben Engines.
- Kein Streaming — `LightLlmService` ist synchron, gibt das Endresultat zurück. Streaming-Use-Cases (Chat-Replies) gehen über Engines.
- Kein Tool-Use-Loop — der LLM darf in diesem Call keine Tools aufrufen. Ein-Eingabe-Eine-Ausgabe-Modell.

---

## 2. API

```java
public interface LightLlmService {

    /** Raw single-shot call. Returns the LLM's reply text verbatim. */
    String call(LightLlmRequest req);

    /**
     * Schema-validated single-shot call. Runs a Jeltz-style retry loop
     * until the LLM returns a JSON object that satisfies the schema.
     * Throws SchemaValidationException on persistent failure.
     */
    Map<String, Object> callForJson(LightLlmRequest req);

    // Raw call with cost telemetry: reply text, the model that actually
    // answered (fallbacks name themselves) and its token usage. Bulk
    // engines meter per-call cost from it.
    LightLlmTextAnswer callWithUsage(LightLlmRequest req);

    /**
     * Wie callForJson, zusätzlich mit der Identität des Modells, das
     * geantwortet hat — als `<providerInstance>:<modelName>`, also in
     * derselben Form wie `modelAlias` im Usage-Ledger.
     */
    LightLlmJsonAnswer callForJsonWithModel(LightLlmRequest req);
}

public record LightLlmJsonAnswer(Map<String,Object> json, @Nullable String model) {}

@Builder
public class LightLlmRequest {
    String recipeName;             // required — recipe used as config profile
    String userPrompt;             // required — user-message content
    Map<String,Object> pebbleVars; // optional — for promptPrefix rendering
    Map<String,Object> schema;     // optional — passed to callForJson()
    Integer maxAttempts;           // optional — overrides recipe.params.maxAttempts
    Integer maxTokens;             // optional — overrides recipe.params.maxTokens (output cap)
    String tenantId;               // required — tenant scope for settings + API keys
    String projectId;              // optional — project scope for settings cascade
    @Nullable String userId;       // optional — USER tier of the skill cascade (§2a)
    String processId;              // optional — innermost scope (caller's process)
    List<String> skills;          // optional — single-shot skill composition (§2a)
}

public class SchemaValidationException extends LightLlmException {
    int attempts;
    Object lastInvalidValue;
    String lastError;
}

public class LightLlmException extends RuntimeException { … }
```

**Convention:** `recipeName` MUSS ein Recipe sein, das als *internes Config-Profil* markiert ist (Frontmatter `internal: true` oder Tag). Der Standard-Recipe-Selector (für `DELEGATE`-Pfad) ignoriert diese Recipes; sie sind nur per Service-API zugreifbar.

### 2a. Skill-Komposition (`skills`)

Ein Single-Shot-Call hat **keinen Tool-Loop** — `skill_activate`-Advertising und Auto-Trigger
sind dort sinnlos, das Modell kann nichts aktivieren. Was ein Caller (z.B. Benjys Controller-Stages,
[benjy-engine](benjy-engine.md) §4) stattdessen braucht, ist **Komposition**: die Bodies und INLINE-Reference-Docs
konfigurierter Skills wandern direkt in den System-Prompt, hinter den gerenderten `promptPrefix`.

- `skills`: Skill-Namen, per `SkillResolver`-Cascade aufgelöst (`userId` öffnet die USER-Stufe;
null wie überall bei System-Calls). Der **Aktivierungs-Modus** ([skills](skills.md) §4g) spielt keine Rolle — die
Selektion ist eine bewusste Caller-Entscheidung wie `defaultActiveSkills`, kein Aktivierungspfad.
- **Fail-fast, nie still:** ein Skill, der im Scope nicht auflöst, disabled ist, `ON_DEMAND`-Reference-Docs deklariert
(es gibt kein `manual_read` im Single-Shot) oder nur `tools:`/`manualPaths:`/`activate:` trägt (wirken dort nicht),
schlägt den Call mit klarer Meldung fehl (`LightLlmException`). Die Validierung lebt in
`SingleShotSkillComposer` — dieselbe Prüfung führt Benjy beim Prozess-Start aus, damit ein kaputtes
Recipe den Lauf BLOCKED parkt, bevor der erste Controller-Call Geld verbrennt.
- `tools:`/`manualPaths:`/`activate:`/`deactivate:`/`run:` sind dokumentierte No-Ops — der Single-Shot hat weder
Tool-Loop noch Lane.
- `args`-Binding entfällt: kein Aktivierungspfad mit Argumenten; Compose-Zeit ist der Call.

---

## 3. Recipe als Config-Profil

Der `LightLlmService` liest folgende Felder aus dem Recipe:

| Recipe-Feld | Bedeutung im Light-LLM-Pfad |
|---|---|
| `params.model` | Modell-Alias (z.B. `default:fast`, `default:analyze`) |
| `params.fallbackModels` | Resilient-Layer-Fallback-Liste |
| `params.maxAttempts` | Schema-Retry-Budget (Default 3) |
| `params.temperature`, `topP`, `topK` | Standard-LLM-Parameter (durchgereicht an `ChatModel`) |
| `promptPrefix` | Pebble-Template → wird mit `pebbleVars` und Standard-Render-Kontext gerendert; bildet die **System-Message** |
| `engine` | **dokumentarisch** — wird nicht zum Spawn verwendet (sollte `jeltz` oder `light-llm` lauten als Konvention) |
| `internal` *(neu)* | Frontmatter-Marker `true` — der Recipe-Selector überspringt diese Recipes |
| `allowedTools`, `manualPaths` | **ignoriert** — Light-LLM-Calls haben kein Tool-Use, keine Manual-Loads |

**Was nicht gelesen wird:** alle Engine-Lifecycle-Felder (Validators, Action-Schemas, Plan-Mode-Hinweise) — Light-LLM ist Single-Shot ohne Engine-Verhalten.

---

## 4. Pebble-Rendering

Der `promptPrefix` des Recipes ist ein Pebble-Template. Beim Render bekommt es:

- Alle Standard-Variablen (`tier`, `model`, `provider`, `mode`, `lang`, `params` — siehe [recipes §5](recipes.md#5)).
- Plus die `pebbleVars` aus dem `LightLlmRequest`.

Beispiel (Discovery):

```yaml
promptPrefix: |
  You are the Discovery component. Catalog:
  
  {{ sources }}
  
  Caller's intent:
  
  > {{ intent }}
  
  Respond with one of these JSON shapes: …
```

Wenn der Caller `pebbleVars=Map.of("sources", catalogMarkdown, "intent", intentString)` mitgibt, sind beide Variablen verfügbar.

**Conflict-Verhalten:** Caller-Vars überschreiben Standard-Vars wenn gleicher Key. Defensive Konvention: Custom-Vars in einem Namespace (z.B. `vars.sources` statt `sources`) wenn Kollisionsrisiko besteht.

---

## 5. Schema-Validation-Loop

Für `callForJson(...)`:

```
attempt = 1
loop:
  reply = ChatModel.chat(systemMessage, userMessage + corrections)
  parsed = parseJson(reply.text)          // strip code fences if present
  if parsed not a JSON object:
    correction = "reply must be a JSON object"
    attempt++; continue
  result = JsonSchemaLight.validate(parsed, schema)
  if result.valid:
    return parsed
  correction = "Schema validation failed: " + result.errorsJoined()
  attempt++; continue
if attempt > maxAttempts:
  throw SchemaValidationException(attempts, lastInvalid, lastError)
```

**Default `maxAttempts`:** 3. Aus `recipe.params.maxAttempts` oder `LightLlmRequest.maxAttempts` overridable.

**JSON-Extraction:** der LLM schreibt manchmal Markdown-Code-Fences oder Prosa drum herum. Wir extrahieren den ersten validen JSON-Objekt-Block — gleicher `extractJson`-Heuristik wie in `JeltzEngine.extractJson`.

**Correction-Message-Append:** wird als zusätzliche `AiMessage` + `UserMessage("Schema validation failed: ...")` an die `messages`-Liste angehängt, sodass der LLM sieht was er beim ersten Mal falsch hatte. Identisches Pattern wie Jeltz.

**Schema-Format:** `Map<String,Object>` im JSON-Schema-light-Dialekt (siehe `JsonSchemaLight.java`). Unterstützt: `object`, `array`, `string`, `boolean`, `integer`, `number`, `enum`, `required`, `properties`, `items`. Kein full-JSON-Schema-Support (kein `oneOf`, `allOf`, …) — bewusst minimal.

---

## 6. Resilient-Layer & Fallback-Models

Ein Light-Call laeuft synchron (`AiChat.chatModel()`), und der Sync-Pfad
hatte lange **weder Retry noch Kette** — `ResilientStreamingChatModel`
haengt nur am Streaming-Zweig. Ein einzelner 429 kam damit ungefiltert
bei Discovery, Follow-Up und jedem anderen Light-Konsumenten an, und die
vom Tenant konfigurierten `fallbackModels` wurden nie erreicht.

Seit `ResilientChatModel` gilt fuer synchrone Calls dasselbe wie fuer
Engines: dieselbe `RetryPolicy`, dieselbe Empty-Response-Regel, dieselbe
`finish=LENGTH`-Ausnahme, dieselbe Ketten-Semantik (innen die Versuche
pro Modell, aussen der Vorrueck-Schritt zwischen Modellen). Ein Sync-Call
ist dabei **atomar** — es gibt keinen halb ausgelieferten Output —, ein
Retry ist hier also uneingeschraenkt sicher, anders als beim Streaming.

**Deadline.** `AiChatOptions.syncCallDeadline` begrenzt, wie lange der
Layer **weiterprobiert** (ein laufender Request gehoert dem HTTP-Timeout).
Fuer Engine-Turns bleibt sie leer; `LightLlmService` setzt 90 Sekunden,
weil Light-Konsumenten typisch hinter einer synchronen HTTP-Anfrage
sitzen, deren Aufrufer laengst aufgegeben hat, bevor die Default-Leiter
(5 Versuche, 5/10/20/40s) durch ist.

**Welches Modell geantwortet hat**, weiss danach nur noch dieser Layer —
nach einem Fallback ist es nicht das angefragte. Er meldet es ueber
`AiChatOptions.syncAnsweredBy`; `callForJsonWithModel` reicht es als
`LightLlmJsonAnswer.model` durch.

Davon unberuehrt: Pro-Call-Client (kein shared session state), gleicher
Anthropic-Prompt-Cache-Layer.

---

## 7. Metrics & Audit

**Metrics** (Micrometer, Tags low-cardinality):

| Metric | Tags | Was |
|---|---|---|
| `vance.lightllm.calls` | `recipe`, `outcome` (`success`, `schema_failed`, `llm_error`) | Counter aller Light-LLM-Aufrufe |
| `vance.lightllm.attempts` | `recipe` | DistributionSummary über Anzahl Attempts pro Call |
| `vance.lightllm.duration` | `recipe`, `outcome` | Timer |

**Audit:** standardmäßig kein eigener Chat-History-Eintrag (das ist der Punkt — kein Process-Spawn, kein eigener Lane). Bei Bedarf können einzelne Use-Cases (Discovery z.B.) das Result in ein eigenes Audit-Document schreiben — das ist Caller-Verantwortung, nicht des Service.

---

## 8. Settings

Alle unter `lightllm.*`, Cascade Project → Tenant → Default:

| Key | Typ | Default | Status | Bedeutung |
|---|---|---|---|---|
| `lightllm.enabled` | bool | true | v1 | Master-Switch |
| `lightllm.maxAttempts.default` | int | 3 | v1 | Schema-Retry-Default wenn weder Recipe noch Request override |
| `lightllm.timeoutSeconds` | int | 30 | v2 | Per-Call-Timeout (vor Provider-Layer-Timeouts). Aktuell nicht implementiert — langchain4j hat keinen direkten Timeout-Hook; Provider-eigene Timeouts greifen. |

Per-Use-Case-Settings (z.B. `discovery.recipe`) leben in den jeweiligen Konsumenten-Specs.

---

## 9. Failure-Modes

| Situation | Verhalten |
|---|---|
| `recipeName` unbekannt | `LightLlmException("recipe not found: …")` |
| `recipeName` nicht als `internal: true` markiert | `LightLlmException("recipe is not an internal config profile")` — verhindert versehentlichen Aufruf eines Spawn-Recipes |
| `userPrompt` leer | `LightLlmException("userPrompt required")` |
| `ctx.tenantId` fehlt | `LightLlmException("tenant scope required")` |
| Pebble-Render-Error (Syntax-Fehler im Template) | `LightLlmException` mit Template-Position |
| `skills`-Eintrag löst nicht auf / disabled / ON_DEMAND-Docs / nichts Komponierbares | `LightLlmException` mit Skill-Name und Grund (§2a — fail-fast, nie still) |
| Primary-Model error → Fallbacks erfolgreich | success, geloggt `vance.llm.calls{outcome=fallback}` |
| Primary + alle Fallbacks fehlgeschlagen | `LightLlmException("LLM call failed: …")` |
| Schema-Loop scheitert nach `maxAttempts` | `SchemaValidationException(attempts, lastInvalidValue, lastError)` |

---

## 10. Beziehung zu ThinkEngines

`LightLlmService` und `ThinkEngine` sind **orthogonal**:

| Eigenschaft | LightLlmService | ThinkEngine |
|---|---|---|
| Lifecycle | none — Service-Call | Spawn → Lane → Status-Übergänge → Termination |
| Chat-History | keine | eigene Mongo-Doc-Spur |
| Tool-Use | nein | ja |
| Multi-Turn | nein | ja |
| Audit-Trail | optional via Caller | obligatorisch via Process |
| Use-Case | Klassifikation, Discovery, Title-Gen, … | User-Facing Chat, Worker, Plan-Execution |

**Langfristig (nicht v1):** Jeltz, Hactar-Framing/Drafting, Zaphod-Synthese könnten ihre internen Schema-Loops auf `LightLlmService` konsolidieren — der Spawn-Wrapper bleibt für Audit-Trail-Use-Cases. Migration **erst** wenn `LightLlmService` in Produktion stabil ist.

---

## 11. Phased Rollout

| Phase | Ergebnis | Status |
|---|---|---|
| **L1** | `LightLlmService` interface + impl + `LightLlmRequest` + Exceptions. Pebble-Render via existierendem `PromptTemplateRenderer`. Schema-Loop adaptiert aus `JeltzEngine.extractJson` + `JsonSchemaLight.validate`. Recipe-`internal: true`-Marker. | erledigt 2026-05-26 |
| **L2** | Unit-Tests: Mock-ChatModel, Schema-Validation-Cases (valid/invalid/markdown-wrapped), Provider-Error-Pfad | erledigt — 18 Tests grün |
| **L3** | Metrics (`vance.lightllm.calls`/`attempts`/`duration`) + Master-Switch-Setting + Spring-Configuration | erledigt |
| **L4** | Erster Konsument: `DiscoveryService` (siehe [how-do-i](how-do-i.md)) | erledigt — Discovery läuft auf LightLlm |
| **L5** *(v2)* | `lightllm.timeoutSeconds` durch HttpClient-Wrapper umsetzen | offen, niedrige Priorität |

Nach L1–L4 ist der Service produktiv und Discovery läuft darauf. Weitere Konsumenten (Title-Generation, Intent-Classification, …) folgen on-demand.

---

## Generische REST-Route (`web: true`)

`POST /brain/{tenant}/light-llm/{project}` mit `{ recipe, prompt, vars? }` →
`{ recipe, text }`. Der Gegenpol zu zweckgebundenen Routen wie `/follow-up`:
hier benennt **der Aufrufer** das Recipe.

**Zwei Gates, die verschiedene Fragen beantworten.** `internal: true` erzwingt
der Service (Config-Profil, kein spawnbarer Worker) — ohne das könnte ein
Aufrufer ein volles Worker-Recipe als One-Shot-Prompt fahren. `web: true`
erzwingt die Route: ist dieses Recipe überhaupt dafür gedacht, aus einem Browser
getriggert zu werden? Das weiß nur, wer das Recipe geschrieben hat, und der
Default ist nein.

**Warum das Flag am Recipe hängt und nicht am Aufrufer.** Der naheliegende
Entwurf war eine per-App-Erlaubnis — aber eine Custom-App *ist* ein Web-Client,
und jeder Web-Client erreicht dieselbe Route mit derselben Session. Ein
per-App-Flag wäre eine Fiktion, die sich wie eine Grenze liest. Entscheidbar ist
nur, welche Recipes exponiert sein sollen, und diese Entscheidung gehört in das
Dokument, in dem Modell, Template und Retry-Budget schon stehen.

Autorisierung ist `Project READ`, wie bei `/follow-up`. Was das kauft und was
nicht: es hält Fremde draußen, es misst niemanden. Die Kostenkontrolle **ist**
das Recipe — es fixiert Modell, Prompt-Template und Versuchsbudget. Ein
per-Aufrufer-Ratenlimit gibt es hier bewusst noch nicht; das gehörte neben die
übrige Quota-Maschinerie, nicht in diesen Controller.

Fehlerbilder, absichtlich unterschiedlich: unbekannter Name `404`, defektes
Recipe-Dokument `422` (der Fix liegt im Dokument, nicht im Aufruf), fehlende
Web-Freigabe `403` mit der fehlenden Zeile in der Meldung, Service-Ablehnung
(inkl. `internal`) `422`.

Erster Konsument: eine Bistromath-App über `vance.rest`, mit `light-llm` in
ihrem `custom.rest`. Siehe `_vance/manuals/bistromath/rest.md`.

**Schwester-Route, gleiches Flag.** `POST /brain/{tenant}/processes/{project}`
startet einen **Worker** aus dem Web und honoriert dasselbe `web: true`. Ein
zweites Flag wäre nötig gewesen, wenn die Fälle kollidieren könnten — sie
können es nicht: ein Config-Profil ist `internal: true` und hier abgelehnt (mit
Verweis auf `/light-llm`), ein spawnbares Recipe ist `internal: false` und dort
abgelehnt. Ein Flag, eine Bedeutung („ein Web-Client darf dieses Recipe
triggern"), das *Wie* folgt aus `internal`. Autorisierung dort `Project WRITE`
statt `READ` — es startet Arbeit. Der Spawn-Kern selbst
(`ProcessSpawnService`: Recipe auflösen → Prozess anlegen → Engine **auf der
Prozess-Lane** starten) ist aus dem WS-Handler herausgezogen und wird von beiden
Aufrufern geteilt; eine zweite Kopie der Lane-Invariante wäre eine zweite
Gelegenheit, sie zu verletzen.

## Status

Spec ist Stand 2026-05-26 in Draft. Designentscheidungen:

- **Single-Shot, kein Tool-Use, kein Streaming** — bewusst minimaler Scope.
- **Recipe als Config-Profil, nicht als Spawn-Vehikel** — neuer Frontmatter-Marker `internal: true` verhindert versehentlichen Spawn.
- **Schema-Loop identisch zu `JeltzEngine`** — keine zweite Validations-Implementation.
- **Resilient-Layer + Prompt-Caching kostenlos mitnutzen** — kein Sonderpfad.
- **Engines bleiben getrennt** — Migration erst wenn LightLlmService stabil ist.
