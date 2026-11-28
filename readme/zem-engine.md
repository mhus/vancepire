# Zem — Entscheidungsmodelle (System One)

> Implementiert nach [specification/public/zem-engine.md](../specification/public/zem-engine.md)
> (Spec) und planning/archive/zem-engine.md
> (Plan, Live-Messungen Z0, Abweichungen pro Phase). How-to für Agenten:
> gebündeltes Manual `_vance/manuals/zem.md` (`manual_read('zem')`).

## Was es tut

Zem lässt ein Entscheidungsmodell typisierte Fragen über einen Zustand
beantworten — `noul` (ja/nein), `choice` (eine von N), `score` (Skala) —
mit Wahrscheinlichkeiten statt Text. Erreichbar über das Tool
`zem_decide`, `vance.zem.decide(...)` in Scripts, die Engine `zem`
(Spawn, Magrathea-`agent_task`) und direkt über `ZemService`.

Mitgelieferte Modelle: Jev über OpenRouter
(`openrouter:typesafe/jev-1.13`) und lokal `ollama:nimble`. Default ist der
Alias `default:decision` (LLM-Setup-Form).

## Wo der Code liegt

| Bereich | Ort (`repos/vance/server/…`) |
|---|---|
| DTOs | `vance-api/…/api/zem/` — `ZemQuestionDto`, `ZemAnswerDto`, `ZemDecisionDto`, Enums (TS generiert nach `client/packages/generated/src/zem/`) |
| Provider-Interface + Dispatch | `vance-brain/…/brain/ai/decision/` — `AiDecisionModelProvider`, `AiDecisionService`, `AiDecisionConfig`, `AiDecisionException`, `DecisionRequest/Result`, `DecisionModelInfo` |
| System-One-Wire + Provider | `…/ai/decision/systemone/` — `SystemOneWireClient`, `SystemOneProviderSupport`, `OpenRouterDecisionProvider`, `OllamaDecisionProvider`, `DirectSystemOneProvider` |
| Katalog | `ModelCatalog.lookupDecision/listAllDecision`, `kind: decision`; `ProviderType.SYSTEMONE` |
| Service | `…/brain/zem/` — `ZemService`, `ZemPreparedCall`, `ZemDecideRequest`, `ZemUsageAccumulator`, `ZemThrottle`, `ZemQuestionValidator`, `ZemProfileParser`, `ZemStateSelector`, `ZemConfidence`, `ZemDecisionJson`, `ZemException` |
| Engine | `…/brain/zem/ZemEngine.java` |
| Tool | `…/brain/tools/zem/ZemDecideTool.java` |
| Script | `VanceScriptApi.ScriptZemApi`, verdrahtet per optionaler Feld-Injektion in `GraaljsScriptExecutor` |
| Ledger | `UsageKind.DECISION`, `LlmUsageService.CALLER_ZEM`, `UsageMeasurement.decision(...)` |
| Bundled | `_vance/model/openrouter/typesafe/jev-1.13.yaml`, `_vance/model/ollama/nimble.yaml`, `_vance/recipes/zem.yaml`, `_vance/recipes/command-safety.yaml`, `_vance/manuals/zem.md`, Feld `aliasDecision` in `_vance/setting_forms/llm-setup.yaml` |
| Magrathea | `MagratheaThinkProcessCompletionListener` — Wrapper-Engines `jeltz`, `zem` |

## Kernpunkte der Implementierung

- **Ein Wire, drei dünne Provider.** Alle drei Provider teilen
  `SystemOneProviderSupport` (Endpunkt-Regel `/v1` → `/systemone`, sonst
  `/v1/systemone`; Key-Politik). Neue System-One-Anbieter sind eine Instanz
  mit `type: systemone` und `baseUrl`, kein neuer Code.
- **`prepare` einmal, `decide` oft.** `ZemPreparedCall` hält Config, Grenzen,
  validierte Fragen und Drossel-Limits; `decide` macht keine Settings- oder
  Katalog-Lookups mehr. Das ist der Haken für Bulk-Aufrufer.
- **Validierung vor dem Call** gegen `DecisionModelInfo`: ein für Jev
  geschriebenes Profil scheitert an nimble mit „30 options — ollama:nimble
  takes 2–26", nicht mit einem Provider-400.
- **Drossel pro Tenant/Instanz** (Semaphor + Rate). nimble ist mit
  `maxConcurrentCalls: 1` gebündelt, weil Ollama seriell abarbeitet.
- **Ledger statt Quota.** `UsageKind.DECISION`, Token-bepreist; die Zahl der
  Entscheidungen im `images`-Zähler. Der Accumulator bucht gesammelt.
- **Ergebnis der Engine** als Jeltz-Wrapper im Chat-Log plus
  `engineParams.zemOutcome` (kompakt, Mongo-sicher) für
  `summarizeForParent`.
- **Keys nie in Logs:** `AiDecisionConfig.toString()` und
  `ZemPreparedCall.toString()` maskieren den Key.

## Vorbereitet, noch nicht drin

- **Wowbagger-Worker auf Zem** (Spec §13): Pool-Verzweigung nach der Engine
  des Worker-Recipes, Zeilenform aus `ZemDecisionJson.answers(decision, false)`,
  `wowbagger_check` über `ZemService.prepare()`.
- **Bild-Input** (Perplexity im State, Clef als `images[]`, OpenAI als Parts).
- **OpenAI-Decision-Format** als eigener Provider (`REFUSAL` ist schon im Enum).
- **Hooks in Engine-Prompts** (Arthur/Eddie/Ford) — bisher finden `how_do_i`
  und die Deferred-Liste Tool und Manual.

## Verifikation

- `mvn install` — Unit-Tests unter `ai/decision/`, `zem/`, `tools/zem/`,
  `script/ScriptZemApiTest`, Magrathea-Listener; die Wire-Tests laufen gegen
  die aufgezeichneten Live-Antworten aus `planning/zem-z0/out/`.
- Live, OpenRouter (Credits, wenige Cent-Bruchteile):
  `VANCE_OPENROUTER_LIVE=1 scripts/qa.sh ZemOpenRouterLiveTest` oder alle
  OpenRouter-Livetests mit `scripts/qa.sh openrouter` (Tag `openrouter`).
- Live, lokal: `ollama pull nimble`, dann
  `VANCE_OLLAMA_LIVE=1 scripts/qa.sh ZemOllamaLiveTest`.
- Zuletzt grün am 2026-10-12: `ZemOpenRouterLiveTest` 6/6,
  `ZemOllamaLiveTest` 2/2.
