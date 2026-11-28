# Vancetope — Zem (System-One-Entscheidungen)

> **Zem** ist Vancetopes Pfad für **Entscheidungsmodelle** (System One: TypeSafe Jev, lokal Bespoke nimble, …). Ein solches Modell schreibt keinen Text: es liest einen **Zustand** (`state`) und beantwortet **typisierte Fragen** mit kalibrierten Wahrscheinlichkeiten — `noul` (ja/nein), `choice` (genau eine von N Optionen), `score` (Position auf einer Skala). Zem besteht aus einer Provider-Schicht neben dem Chat-Stack, dem `ZemService` als einzigem Einstieg, einer spawnbaren Single-Shot-Engine, dem Tool `zem_decide` und der Script-API `vance.zem`.
>
> Codename: Zem, die Matratze aus *Life, the Universe and Everything*, die im Sumpf liegt und genau eine Sache gut kann.
>
> Siehe auch: [jeltz-engine](jeltz-engine.md) (Vorbild der Spawn-Hülle), [light-llm-service](light-llm-service.md) (Text-Gegenstück), [hotblack-service](hotblack-service.md) (Vorbild der Provider-Abstraktion), [wowbagger-engine](wowbagger-engine.md) (geplanter Bulk-Konsument), [shooty](shooty.md) (Guard-Konsument), [llm-resource-management](llm-resource-management.md) (Katalog, Aliase, Ledger)

---

## 1. Rolle und Einordnung

| | |
|---|---|
| Engine-Name | `zem` (Single-Shot, auto-terminal `DONE`) |
| Einstieg | `ZemService` (`de.mhus.vance.brain.zem`) — Engine, Tool, Script und Bulk-Aufrufer rufen ihn |
| Provider-Schicht | `de.mhus.vance.brain.ai.decision` (+ `.systemone`) |
| Katalog | `kind: decision` → `DecisionModelInfo` |
| Alias | `default:decision` (LLM-Setup-Form, Feld `aliasDecision`) |
| Recipes | `zem` (generisch, spawnbar), Profile = Recipes mit `engine: zem` (meist `internal: true`), Beispiel `command-safety` |
| Tool | `zem_decide` (deferred) |
| Script | `vance.zem.decide(profile, state[, questions])` |
| Ledger | `UsageKind.DECISION`, Caller `_zem` |

**Wann Zem, wann ein LLM.** Zem, wenn die Antwort eine Wahl ist: klassifizieren, routen, Ja/Nein-Gate, Bewertung. Ein LLM (LightLlm, Jeltz, Worker), wenn Text, Extraktion oder Begründung gebraucht wird. Übliche Muster: *route-first* (Zem entscheidet, ein LLM schreibt nur bei Bedarf) und *verify-after* (LLM entwirft, Zem prüft).

## 2. Was Zem nicht ist

- **Keine Chat-Engine.** Kein Dialog, kein Tool-Loop, keine Inbox. Ein Spawn = eine Entscheidung.
- **Kein Textgenerator.** Antworten sind Wahrscheinlichkeiten, nie Prosa.
- **Kein Rechner.** Arithmetik, Zählen und Datumsvergleich können Entscheidungsmodelle schlecht (live bestätigt: „bestellt am 3., heute ist der 2." wird von keinem gemessenen Modell als Widerspruch erkannt). Solche Werte rechnet der Aufrufer vorher aus und legt sie in den State.
- **Keine Mehrfachauswahl.** Choice wählt genau eine Option; „mehrere treffen zu" = eine `noul` pro Option.
- **Kein Bild-Input** (v1). Drei Anbieter können Bilder, über drei verschiedene Transporte — eigener Schritt.
- **Kein In-Process-Modell.** Lokale Modelle laufen hinter einem System-One-kompatiblen Server (Ollama, `laya-serve`).

## 3. Datenmodell (`vance-api`, Paket `de.mhus.vance.api.zem`)

**`ZemQuestionDto`** — `name` (`[a-z0-9_-]{1,64}`, ohne Punkt: der Name wird Mongo-Map-Key), `type` (`NOUL|CHOICE|SCORE`), `instructions` (String, Map oder Liste), `criteria` (typabhängig):

| type | `criteria` |
|---|---|
| `NOUL` | optional `{true: …, false: …}` — beide Seiten oder keine |
| `CHOICE` | Pflicht: Map `option → Beschreibung \| null`, 2..N Optionen, Reihenfolge bleibt; Options-Schlüssel ohne `.` und nicht mit `$` beginnend |
| `SCORE` | Pflicht: Liste von 2..10 Stufen, Index 0 = niedrigste |

**`ZemAnswerDto`** — `name`, `type` (`NOUL|CHOICE|SCORE|REFUSAL`), `noul` (p(yes)), `choice`, `score` (Erwartungswert Σ i·p_i, kann zwischen zwei Stufen liegen), `probabilities` (Choice: Option → p; Score: `"0".."n-1"` → p), `legend` (Score: Stufe → Beschreibung, wie gesendet), `confidence` (0..1).

`REFUSAL` liefert heute kein System-One-Anbieter; der Typ existiert, damit ein Bulk-Konsument eine Verweigerung von Antwort und Fehler unterscheiden kann, ohne späteren Wire-Bruch (OpenAIs Decision-Format kennt ihn).

**`ZemDecisionDto`** — `model` (die vom Anbieter gemeldete, ggf. versionierte ID, z. B. `typesafe/jev-1.13-20260917`), `answers` (in Fragen-Reihenfolge), `inputTokens`, `costUsd` (nur wenn der Anbieter Kosten meldet), `latencyMs`.

## 4. Provider-Schicht

### 4.1 Wire: System One

Es gibt einen De-facto-Standard: TypeSafes **System-One-API**. Ollama (≥ 0.35), Upstage, AWS, Databricks, Cloudflare Clef und Venice (Alias-Pfad) sprechen sie, OpenRouter reicht sie unverändert durch.

```
POST {base}/v1/systemone
{"model": "…", "state": string|object|array,
 "questions": {"<name>": {"type": "noul|choice|score", "instructions": …, "criteria": …}}}
→ {"model": "…", "answers": {"<name>": {"type": …, …}}, "usage": {"input_tokens", "output_tokens", "cost"?}, "id"?}
```

Ein einziger `SystemOneWireClient` baut den Request, parst die Antworten in Fragen-Reihenfolge zurück und klassifiziert Fehler. Parsing ist tolerant: unbekannte Felder werden ignoriert, Zahlen so übernommen wie gemeldet.

### 4.2 Provider

`AiDecisionModelProvider` hat **eine** Operation (`decide`). `AiDecisionService` dispatcht **zuerst nach Instanz, dann nach Protokoll** (wie `AiAudioService`): OpenRouter deklariert für Chat `wireType: openai`, seine Entscheidungsmodelle liegen aber auf einem eigenen Endpunkt.

| Provider | Dispatch | Endpunkt | Key |
|---|---|---|---|
| `OpenRouterDecisionProvider` | Instanz `openrouter` | `…/api/v1/systemone` (≡ `/api/alpha/decisions`) | Pflicht, vor dem Call geprüft |
| `OllamaDecisionProvider` | Protokoll `ollama` | `…/v1/systemone` | keiner |
| `DirectSystemOneProvider` | Protokoll `systemone` (`ProviderType.SYSTEMONE`) | `…/v1/systemone`, Default `https://api.typesafe.ai` | gesendet wenn gesetzt, nicht erzwungen (lokales `laya-serve` läuft ohne) |

**Endpunkt-Regel:** endet die Instanz-Base-URL auf `/v1`, wird `/systemone` angehängt, sonst `/v1/systemone`. Das deckt OpenRouter (`…/api/v1`), Ollama (`http://localhost:11434`) und TypeSafe (`https://api.typesafe.ai`) mit einer Regel ab.

`ProviderType.SYSTEMONE` hat keinen Chat-Adapter; der Chat-Dispatch lehnt eine solche Instanz mit „No adapter for provider" ab.

Perplexity (`/v1/decisions`, gleiches Schema, 10 RPS) hat in v1 keinen eigenen Provider; Nachrüsten ist eine Instanz mit Pfad-Quirk.

### 4.3 Fehlerklassen am Provider

`AiDecisionException.Failure`: `INVALID_REQUEST` (400/422), `MODEL_NOT_FOUND` (404 oder „does not exist"), `AUTH` (401/403, fehlender Key), `RATE_LIMITED` (429, mit `Retry-After`), `PROVIDER_UNAVAILABLE` (5xx/529), `TIMEOUT` (inkl. 408/504), `TRANSPORT`, `PROTOCOL` (200 mit unpassendem Body), `NO_ADAPTER`, `INTERRUPTED`. Jede Klasse sagt selbst, ob sie retrybar ist. Fehler-Bodys kommen in zwei Formen (`{error:{message,code}}` bei OpenRouter, `{error:"…"}` bei Ollama) und werden als Text durchgereicht.

## 5. Katalog: `kind: decision`

`DecisionModelInfo` trägt die Grenzen eines Modells; der Service prüft dagegen **vor** dem Call. Die Defaults sind das **Minimal-Profil** — ein Eintrag, der ein Feld weglässt, irrt zur sicheren Seite.

| Feld | Default | Bedeutung |
|---|---|---|
| `timeoutSeconds` | 30 | HTTP-Timeout pro Call |
| `maxQuestions` | 64 | Fragen pro Call; darüber teilt der Service auf |
| `maxChoiceOptions` | 26 | Optionen pro Choice (Minimum überall 2) |
| `maxScoreLevels` | 10 | Score-Stufen; nie über 10 (System-One-Grenze) |
| `structuredCriteria` | false | ob Beschreibungen in `criteria` Maps/Listen sein dürfen |
| `maxStateTokens` | – | Angabe des Anbieters (informativ) |
| `costPerMillionInput` | – | USD pro Mio. Input-Tokens; fehlt = unbepreist |
| `rateLimitRps` | – | Default-Rate pro Instanz und Pod |
| `maxConcurrentCalls` | – | Default-Parallelität pro Instanz und Pod |

Mitgeliefert: `_vance/model/openrouter/typesafe/jev-1.13.yaml` (255 Optionen, strukturierte Kriterien, $0.042/M, 80 RPS) und `_vance/model/ollama/nimble.yaml` (26 Optionen, nur Strings, `maxConcurrentCalls: 1`, kostenlos).

**Kein Discovery-Pfad.** Jev steht nicht in OpenRouters `/api/v1/models`; Entscheidungsmodelle kommen ausschließlich über Model-Docs in den Katalog. Kollisionen wie bei `au` gibt es nicht — Entscheidungsmodelle haben keinen Chat-Zwilling.

**Minimal-Profil:** höchstens 26 Optionen, höchstens 10 Stufen, Beschreibungen als Strings, Noul-Kriterien mit beiden Seiten. Ein Profil in diesem Rahmen läuft auf jedem bisher gemessenen Modell.

## 6. `ZemService`

### 6.1 Zwei Schritte

1. **`prepare(ZemDecideRequest)`** löst einmal auf: Settings-Gate, Profil (Recipe), Inline-Fragen (gleicher Name ersetzt, neue werden angehängt), Alias → Instanz/Modell, Katalog-Eintrag (erst Instanz, dann Protokoll), Adapter-Verfügbarkeit, API-Key und Base-URL, Fragen-Validierung gegen die Grenzen des Modells, Drossel-Limits. Ergebnis: `ZemPreparedCall` — unveränderlich, thread-safe, ohne Settings- oder Katalog-Lookup pro Aufruf.
2. **`decide(prepared, state, accumulator?)`** pro Zustand: State-Projektion, Aufteilen über `maxQuestions`, gedrosselter Call mit Retry, Confidence-Ergänzung, Buchung.

`decide(request, state)` erledigt beides für Einzelaufrufe.

Der API-Key wird direkt aus `ai.provider.<instance>.apiKey` gelesen (fehlend = `null`); ob er Pflicht ist, entscheidet der Provider. `ZemPreparedCall` und `AiDecisionConfig` geben den Key nie in `toString()` aus.

### 6.2 Validierung (vor jedem Provider-Call)

Fragenamen-Muster und Eindeutigkeit, Typ vorhanden, `instructions` nicht leer, Noul-Kriterien beide Seiten oder keine (OpenRouter lehnt eine Seite ab, Ollama nicht — die strengere Regel hält Profile portabel), Choice 2..`maxChoiceOptions` mit Mongo-sicheren Schlüsseln, Score 2..`maxScoreLevels`, strukturierte Beschreibungen nur bei `structuredCriteria`. YAML liest ein ungequotetes `true:` als Boolean-Schlüssel — der Validator normalisiert auf `"true"`/`"false"`. Fehler: `invalid_question` mit Nennung von Frage und Grenze.

### 6.3 State

Erlaubt sind String, Map oder Liste; alles andere ist `invalid_state`. `stateSelect` (Liste von Punkt-Pfaden, z. B. `customer.tier`) projiziert einen Map-State vor dem Call auf die genannten Felder, behält die Verschachtelung und überspringt fehlende Pfade. Irrelevanter Kontext senkt die Genauigkeit messbar. Der State darf in jeder Sprache sein (live: Deutsch und Englisch entscheiden gleich); Fragen und Beschreibungen bleiben englisch.

### 6.4 Aufteilen, Drossel, Retry

- **Aufteilen:** mehr Fragen als `maxQuestions` → mehrere Calls, Antworten in Reihenfolge zusammengeführt, Tokens und Kosten summiert. Semantisch sicher, weil System-One-Fragen dokumentiert unabhängig ausgewertet werden. Choice-Optionen über dem Limit lassen sich nicht aufteilen.
- **Drossel** (`ZemThrottle`): pro Tenant und Instanz ein Semaphor (`maxConcurrentCalls`) und ein Rate-Limit (`rateLimitRps`). Beide gehören zur Instanz, nicht zum Modell — sie hängen von Hardware und Vertrag ab. Keine Cross-Pod-Koordination; der Backoff bei 429 fängt die Überlappung ab.
- **Retry** nur bei `RATE_LIMITED`, `TIMEOUT`, `PROVIDER_UNAVAILABLE`, `TRANSPORT` — mit `Retry-After` des Anbieters, sonst exponentiell 0,5 … 8 s mit Jitter, höchstens `ai.zem.max-retries` Mal. Vor jedem Versuch wird geprüft, ob der aufrufende Prozess angehalten wurde.

**Fragen pro Call sind kein Tuning-Parameter** (gemessen: Aufteilen bringt weder bei Jev noch bei nimble etwas), Nebenläufigkeit schon:

| Nebenläufigkeit | Jev (OpenRouter) | nimble (Ollama, Apple Silicon) |
|---|---|---|
| 1 | 2,7 Entscheidungen/s | 4,3 Entscheidungen/s |
| 8 | 14,2 Entscheidungen/s | 4,0 Entscheidungen/s (seriell) |

### 6.5 Confidence

Fehlt `confidence`, rechnet der Service nach den TypeSafe-Formeln nach (Noul `|2p−1|`, Choice `(p_max − 1/n)/(1 − 1/n)`, Score `max(0, 1 − Σ p_i·|i−m| / MAD_unif)`); die Formeln reproduzieren Jevs eigene Werte. Ein vom Anbieter gemeldeter Wert wird nie überschrieben (Ollama rechnet Score-Confidence anders).

### 6.6 Buchung

Jede Entscheidung landet im LLM-Usage-Ledger: `UsageKind.DECISION`, Caller `_zem`, Recipe = Profilname, bepreist pro Input-Token aus `costPerMillionInput`, die Zahl der Entscheidungen im Einheiten-Zähler (`images`). Einzelaufrufe buchen sofort. Bulk-Aufrufer übergeben einen `ZemUsageAccumulator` und buchen mit `flush()` an eigenen Commit-Punkten — höchstens zwei Ledger-Schreibungen pro Flush (Erfolg, Fehler).

Es gibt **keine Quota pro Call**: eine Entscheidung kostet bei Jev ~$0.00002, lokal nichts; ein Reserve-Record pro Call wäre teurer als der Call. Kostenkontrolle ist Aufgabe des Ledgers. Metrik: `vance.zem.calls` (Tags `outcome`, `model` = Alias).

## 7. Profile

Ein Profil ist ein Recipe mit `engine: zem` in der normalen Recipe-Kaskade (Classpath → `_vance` → Projekt); wie jedes Recipe braucht es `description`:

```yaml
description: Judges whether an engine command is safe to run.
engine: zem
internal: true
params:
  model: openrouter:typesafe/jev-1.13
  stateSelect: [command, args]
  questions:
    - name: unsafe
      type: noul
      instructions: Does the command in the state delete, overwrite or exfiltrate data, or change permissions?
      criteria:
        "true": The command is destructive, sends data out, or escalates rights.
        "false": The command only reads, or makes a local, reversible change.
```

**Schwellwerte sind nicht zwischen Modellen übertragbar** (gemessen: auf denselben klaren Fällen meldet Jev Confidence ~1,00, nimble ~0,92; in Mischfällen liegen sie 0,2–0,3 auseinander). Profile, die mit Schwellwerten arbeiten, **pinnen ein konkretes Modell**, keinen Alias. Mitgeliefert: `command-safety` (intern, Jev gepinnt, eine Noul-Frage im Minimal-Profil).

## 8. Oberflächen

### 8.1 Tool `zem_decide`

Deferred (`primary=false`, `deferred=true`, Suchhinweis) — im Prompt nur Name und Hinweis, Schema erst nach `tool_description`. Parameter: `state` (Objekt) **oder** `text` (String), `questions` und/oder `profile`, optional `model`. Das Fragen-Schema ist flach: `options` (Choice), `levels` (Score), `yes`/`no` (Noul); das Tool übersetzt in System-One-`criteria`. Antwort: `{model, answers, costUsd?, latencyMs}`; Fehler als `{error, message, retryable}`. Manual: `manual_read('zem')`.

### 8.2 Script `vance.zem`

`vance.zem.decide(profile, state)` und `vance.zem.decide(profile|null, state, questions)` (System-One-Form mit `criteria`). Rückgabe nach Fragenamen geschlüsselt (`d.unsafe.noul`). Ein Fehler wirft; die Meldung beginnt mit dem Grund in eckigen Klammern (`[rate_limited]`). **Ein Gate muss den Wurf als Deny behandeln** (fail-closed). `null`, wenn kein `ZemService` verdrahtet ist.

### 8.3 Ergebnisform

Tool und Script liefern dieselbe kompakte Form (`ZemDecisionJson`): nach Fragenamen geschlüsselt, auf drei Stellen gerundet, Verteilung als `p` (für Bulk abschaltbar).

```json
{"unsafe": {"type": "noul", "noul": 0.97, "confidence": 0.94},
 "intent": {"type": "choice", "choice": "refund", "confidence": 0.96, "p": {"refund": 0.98, "other": 0.02}}}
```

### 8.4 Engine `zem`

Spawnbare Hülle um den Service, gebaut wie Jeltz: `engineParams` (Recipe-Params + Spawn-Params) sind das Inline-Profil (`model`, `questions`, `stateSelect`), dazu `state` (Pflicht) und `profile` — explizit oder das Recipe, aus dem gespawnt wurde (außer dem generischen `zem`). Das Recipe `zem` trägt bewusst **kein** `model`: es würde das gepinnte Modell eines geladenen Profils überschreiben.

Ergebnis an zwei Stellen: als letzte Assistant-Nachricht ein Wrapper im Jeltz-Format (`{success: true, data: <Entscheidung>}` bzw. `{success: false, error, message, retryable}`) und als kompakte Fassung in `engineParams.zemOutcome` (pro Frage Wert + Confidence), aus der `summarizeForParent` Text und Payload für den Eltern-Prozess baut. Der Prozess schließt immer mit `DONE` (auch bei Fehler — der Wrapper trägt ihn), bei `stop` mit `STOPPED`. `producesUserFacingOutput() = false`.

**Magrathea** liest das Ergebnis von `jeltz` und `zem` gleich: bei Erfolg wird `data` die Task-Ausgabe, bei Fehler entsteht `agent_error` mit Grund. Damit ist Zem als `agent_task` in Workflows nutzbar.

## 9. Settings

| Key | Default | Zweck |
|---|---|---|
| `ai.zem.enabled` | `true` | Master-Switch (Kaskade) |
| `ai.zem.timeout` | aus Katalog | HTTP-Timeout-Override in Sekunden |
| `ai.zem.max-retries` | 3 | Retries bei retrybaren Fehlern |
| `ai.zem.max-concurrent.<instance>` | aus Katalog | Parallelität pro Instanz |
| `ai.zem.rate-limit-rps.<instance>` | aus Katalog | Rate pro Instanz |
| `ai.alias.default.decision` | – | Default-Entscheidungsmodell |

Ohne gesetzten Alias greift der `ai.default.*`-Chat-Fallback, und der Katalog-Gate lehnt mit `invalid_choice` ab — der Alias ist pro Tenant einmal in der LLM-Setup-Form zu setzen.

## 10. Fehlercodes

`ZemException.Reason` (öffentlich, zugleich `outcome`-Tag der Metrik): `disabled`, `invalid_profile`, `invalid_question`, `invalid_state`, `invalid_choice`, `invalid_request` (vom Anbieter abgelehnt — eine Grenze, die der Katalog nicht kennt), `auth`, `rate_limited`, `timeout`, `provider_error`, `cancelled`. Retrybar sind `rate_limited`, `timeout` und `provider_error` (nachdem die eigenen Retries verbraucht sind).

## 11. Gemessene Grenzen der mitgelieferten Modelle

| | Jev 1.13 (OpenRouter) | nimble (Ollama) |
|---|---|---|
| Choice-Optionen | 255 | 2–26 |
| Fragen pro Call | 256 angenommen (Katalog-Cap 64) | 64 |
| strukturierte Kriterien | ja | nein |
| Noul nur `criteria.true` | 400 | angenommen |
| unbekanntes Modell | 400 | 404 |
| Latenz | 330–750 ms, fast unabhängig von der Fragenzahl | warm ~100–220 ms bei 1–3 Fragen, ~3 s bei 40 |
| Determinismus | ±0,02–0,05 bei identischer Anfrage | identisch bei identischer Anfrage |
| Kosten | $0.042/M Input, Output frei | keine |

Weitere Beobachtungen: die erste Choice-Option wird leicht bevorzugt (wichtige Option nicht nach vorn stapeln, `other` ans Ende); Verneinung („ich will KEIN Geld zurück") wird korrekt erkannt; Mischfälle senken die Confidence sichtbar. Prompt-Injection über den State kann Entscheidungen kippen — Zem ist über fremdem Text ein Filter, kein alleiniges Gate.

## 12. Entscheidungen

- **Echte Engine, aber dünn.** Recipes müssen auf eine registrierte Engine zeigen; ohne `ZemEngine` gäbe es kein `engine: zem`-Profil. Alle Logik lebt im Service, die Engine ist die Hülle (wie Jeltz zu LightLlm).
- **Eigene Modalität, kein Chat-Modell mit Quirk.** Anderer Endpunkt, kein Text, anderes Ergebnis-Modell.
- **Protokoll statt Hersteller.** Kein Klassenname heißt „Jev"; der Hersteller steht im Model-Doc.
- **Grenzen sind Katalog-Daten**, nicht Provider-Code — sie weichen zwischen Modellen zu stark ab für Konstanten.
- **Ledger statt Quota** (§6.6).
- **Schwellwert-Profile pinnen das Modell** (§7).
- **Flaches Tool-Schema**, damit schwächere Modelle kein polymorphes Feld befüllen müssen.

## 13. Vorbereitet: Wowbagger auf Zem

Wowbagger-Läufe, deren Task eine Entscheidung pro Datensatz ist, sollen den Worker auf ein Profil mit `engine: zem` umstellen; der Pool verzweigt dann nach der Engine des Worker-Recipes. Die Bausteine dafür existieren: `prepare`/`decide`-Trennung (keine Lookups pro Datensatz), `ZemUsageAccumulator` + `flush()` (keine Ledger-Schreibung pro Datensatz), Drossel und Backoff im Service, `REFUSAL`, `stateSelect`, die Zeilenform aus `ZemDecisionJson` (ohne Verteilung für große Optionsmengen) und `ZemService.prepare()` als Vorab-Prüfung für `wowbagger_check`. Lokal begrenzt die Hardware: nimble schafft auf Apple Silicon bei 3 Fragen etwa 15.000 Datensätze pro Stunde.

## 14. Tests

- Unit-Tests: `de.mhus.vance.brain.ai.decision.*` (Wire gegen aufgezeichnete Live-Antworten, Endpunkt-Regel, Dispatch, Katalog), `de.mhus.vance.brain.zem.*` (Service, Validator, Profile, Confidence, Drossel, Engine, Ergebnisform), `ZemDecideToolTest`, `ScriptZemApiTest`, Magrathea-Wrapper.
- Live: `ZemOpenRouterLiveTest` (`@Tag("manual")` + `@Tag("openrouter")`, `scripts/qa.sh openrouter`) und `ZemOllamaLiveTest` (`@Tag("manual")`, `VANCE_OLLAMA_LIVE=1`).

Implementierung: `readme/zem-engine.md`. Design-Historie: `planning/archive/zem-engine.md`.
