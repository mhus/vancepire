# Zem — System-One-Engine (Decision-Modelle) — Planung

> Status: **UMGESETZT (v1)** — Z0–Z5 erledigt (2026-10-12). Produkt-Wahrheit ist jetzt `specification/public/zem-engine.md`, Implementierung `readme/zem-engine.md`; dieses Dokument bleibt Design-Plan und -Historie. Offen: v2 (Wowbagger auf Zem, §9).
>
> Codename: **Zem** — die Matratze aus *Life, the Universe and Everything*,
> die im Sumpf liegt, „flollopt" und gegenüber Marvin genau eine Sache gut
> kann. Passend für ein Modell, das nicht redet, sondern nur entscheidet.
>
> Scope: **v1** = Provider-Abstraktion, `ZemService`, Engine + Recipes,
> Tool, Script-API. **v2** = Wowbagger-Worker auf Zem — wird in v1
> **mitgedacht** (§9), aber nicht gebaut.
>
> **Entschieden (User, 2026-10-12):**
> 1. Ein eigener Perplexity-Provider ist offen — **Z0 entscheidet**.
> 2. Bundled Model-Docs: **beide** — Jev über OpenRouter und `nimble` über Ollama.
> 3. Profile mit Schwellwert-Logik **pinnen ein konkretes Modell**, keinen Alias (§6).

---

## 0. Auslöser

- User-Auftrag (`../../instructions/archive/zem-engine.md`, Session 2026-10-12): Zem als
  Engine auf Basis von JEV-Modellen; Anbindung über OpenRouter mit eigener
  Abstraktion wie bei Hotblack/Fenchurch; Zem soll sich wie Jeltz verhalten
  (keine Chat-Engine), Wowbagger soll später über ein angepasstes
  Worker-Recipe Zem nutzen können; dazu Tools für den einfachen Gebrauch
  ohne großes LLM-Setup.
- Präzisierung im Gespräch: „JEV" ist inzwischen eine **Modellklasse**
  (System-One- bzw. Decision-Modelle), nicht nur TypeSafes Jev. Wowbagger
  kommt in v2, soll aber beim Bau von Zem berücksichtigt werden.

---

## 1. Kurzbewertung

**Decision-Modelle sind eine eigene Modalität, kein Chat-Modell mit
Eigenheiten.** Ein System-One-Modell bekommt einen Zustand (`state`) und
typisierte Fragen und liefert statt Text **kalibrierte Wahrscheinlichkeiten**:

- `noul`: ja/nein → `p(yes)`
- `choice`: genau eine von bis zu 255 Optionen → Option + Verteilung + `confidence`
- `score`: geordnete Skala mit 2–10 Stufen → Erwartungswert + Verteilung + `confidence`

Kein Text-Output, kein Streaming, keine Tools. Eigener Endpunkt;
`chat/completions` weist Jev mit 400 ab. Latenz liegt bei 70–500 ms,
Kosten nur auf Input (Jev: $0.042/M, Perplexity $0.02/M, lokal 0).

**Die Abstraktion gehört deshalb dorthin, wo Hotblack und Fenchurch sie
haben** — ein eigener Provider-Dispatch neben dem Chat-Stack, eigener
Katalog-`kind`, eigener Service als einziger Einstieg.

**Anders als Hotblack/Fenchurch ist Zem trotzdem eine echte Engine**, und
zwar aus einem handfesten Grund: Recipes müssen auf eine registrierte
Engine zeigen (`RecipeResolver` lehnt `unknown engine` ab). Damit ein
Worker-Recipe `engine: zem` sagen kann — genau der Mechanismus, den der
User für Wowbagger im Kopf hat —, muss `zem` als Engine existieren. Die
Rollenverteilung ist die von Jeltz ↔ LightLlm:

```
ZemService            ← der Kern: synchron, kein Prozess, thread-safe
  ↑        ↑      ↑
ZemEngine  Tools  vance.zem.* (Script/Shooty)  [v2: WowbaggerPool]
(Spawn-Hülle, Audit-Trail)
```

Ein Recipe mit `engine: zem` ist ein **Decision-Profil** (Modell-Alias +
Fragen). `internal: true` = nur über Service/Tool/Script/Wowbagger nutzbar;
ohne `internal` zusätzlich spawnbar wie Jeltz.

**Ein De-facto-Standard existiert** — das erspart uns die
Provider-Zoo-Abstraktion. TypeSafes **System-One-API** (`POST /v1/systemone`,
`state` + `questions`-Map, `noul|choice|score`) wurde von Ollama (≥0.35),
Upstage, AWS (Strands Decider), Databricks, Cloudflare Clef, Venice
(Alias-Pfad) und OpenRouter (Passthrough) übernommen; Perplexity spricht
dasselbe Schema unter eigenem Pfad. Einziger Außenseiter: **OpenAI
Decisions** (`input` + Fragen-Array, `predicate`, `refusal`) — v1 out of
scope, das interne Modell lässt aber Platz dafür (§4).

**Die drei ehrlichen Risiken:**

1. **Junge APIs.** OpenRouters natives Decisions-API heißt `alpha`, Formate
   können sich noch bewegen. Gegenmittel: wir sprechen bevorzugt das
   System-One-Schema (auch bei OpenRouter über `/api/v1/systemone`) und
   kapseln Abweichungen als Provider-Quirks.
2. **Schwellwerte sind nicht portabel.** Eine 0,8 bei Jev ist nicht dieselbe
   0,8 bei Nimble oder pplx-decider, und schon gar nicht über
   Modellversionen hinweg. Profile, die mit Schwellwerten arbeiten
   (Guards!), sollten ein **konkretes Modell** pinnen, keinen Alias (§6).
3. **Prompt-Injection über den State wirkt** (sekundäre Messung: 61–73 %
   der Entscheidungen kippen bei adversarialem Input). Zem als Guard über
   fremdem Text ist ein Filter, kein Sicherheitsbeweis (§8).

---

## 2. Abgrenzung — was Zem NICHT ist

- **Keine Chat-Engine.** Kein Dialog, kein Tool-Loop, keine Inbox. Wie
  Jeltz: ein Spawn ist eine Entscheidung, dann terminal `done`.
- **Kein Textgenerator.** Wer Prosa, Begründungen oder Extraktion braucht,
  nimmt LightLlm/Jeltz. Die gängigen Muster sind *route-first* (Zem
  entscheidet, LLM schreibt nur im Bedarfsfall) und *verify-after* (LLM
  entwirft, Zem prüft) — Zem ersetzt das LLM nicht, es spart es ein.
- **Kein Rechner.** Arithmetik, Zählen und Datumsvergleich kann die
  Modellklasse schlecht (TypeSafe-Doku „model jaggedness"). Das gehört in
  Code, in den Zustand vorberechnet.
- **Keine Multi-Select-Fragen.** Choice wählt immer genau eine Option;
  „mehrere treffen zu" = eine Noul pro Option. Wir erfinden keinen
  Multi-Typ.
- **Kein Bild-Input in v1.** Drei Anbieter können Bilder, über drei
  verschiedene Transporte (Perplexity im State-Array, Clef als `images[]`,
  OpenAI als Parts). v1.1, siehe §11.
- **Kein Fine-Tuning, kein In-Process-Modell.** Lokale Modelle (Laya,
  Nimble, Tev1) laufen hinter einem System-One-kompatiblen Server (Ollama,
  `laya-serve`) und werden wie jeder andere Provider angesprochen.

---

## 3. Bestehende Bausteine (Prior Art)

| Baustein | Wo | Rolle in Zem |
|---|---|---|
| Hotblack (Spec + Code) | `hotblack-service.md`, `brain/hotblack/`, `brain/ai/audio/` | Blaupause für Provider-Interface, Dispatch *instance-first, protocol-second*, `kind`-Discriminator, Aliase, Settings, CallTracker |
| `ModelCatalog` | `brain/ai/ModelCatalog.java` | neuer Discriminator `kind: decision` + `lookupDecision`/`listAllDecision` (wie `lookupAu`) |
| LLM-Setup-Form | `_vance/setting_forms/llm-setup.yaml` | neues Feld `aliasDecision` → `ai.alias.default.decision`, `choicesFrom: ai-decision-models` |
| Jeltz | `jeltz-engine.md`, `brain/jeltz/` | Vorbild für die Spawn-Hülle (Params rein, Result raus, terminal `done`) |
| LightLlm | `light-llm-service.md`, `brain/ai/light/` | Vorbild „Recipe als Config-Profil, kein Spawn"; `internal: true` |
| `VanceScriptApi.ScriptLightLlmApi` | `brain/script/VanceScriptApi.java` | Vorbild für `vance.zem.*` |
| Shooty COMMAND-Guard | `shooty.md` Kopf-Beispiel + §2.3 (Beispiel `vance.llm.callForJson("command-guard", …)`) | erster echter Konsument — genau eine Noul-Frage |
| Wowbagger-Pool | `brain/wowbagger/WowbaggerPoolService.callWorker` | v2-Konsument; heute fest auf `LightLlmService.callWithUsage` |
| `wowbagger-worker.yaml` | `_vance/recipes/` | heutiges Worker-Profil (`engine: jeltz`, `internal: true`) — v2 bekommt ein `engine: zem`-Gegenstück |

---

## 4. Datenmodell (`vance-api`)

Das interne Modell folgt **System One**, nicht OpenAI — dort steht die
Mehrheit der Anbieter. Provider-Adapter übersetzen.

```
ZemQuestionDto
  name          String     Map-Key auf dem Draht; Pattern [a-z0-9_-]{1,64}
                           (KEINE Punkte — landet als Mongo-Map-Key in
                           Recipe-Params / WowbaggerState)
  type          ZemQuestionType   NOUL | CHOICE | SCORE
  instructions  Object     String | Map | List (System One erlaubt alle drei)
  criteria      Object?    NOUL: {true, false} optional
                           CHOICE: Map<option, String|Map|List|null> (Pflicht)
                           SCORE:  List<String|Map|List> (Pflicht, Index 0 = niedrigste Stufe)

ZemAnswerDto
  name          String
  type          ZemAnswerType     NOUL | CHOICE | SCORE | REFUSAL
  noul          Double?           p(yes)                         (NOUL)
  choice        String?           Option mit max. Wahrscheinlichkeit (CHOICE)
  score         Double?           Erwartungswert Σ i·p_i         (SCORE)
  probabilities Map<String,Double>?  CHOICE: Option → p; SCORE: "0".."n-1" → p
  legend        Map<String,String>?  SCORE: "0".."n-1" → Stufen-Text (nur bei String-Stufen)
  confidence    Double?           vom Provider oder client-seitig berechnet (§5.4)

ZemDecisionDto
  model         String            versionierte ID aus der Response (z. B. jev-1.13.0)
  answers       List<ZemAnswerDto>   in Fragen-Reihenfolge
  inputTokens   Long?
  costUsd       Double?           nur wenn der Provider es liefert (OpenRouter)
  latencyMs     long
```

Bewusste Entscheidungen:

- **Ein DTO mit `type`-Enum statt Polymorphie** — der
  `generate-java-to-ts`-Pfad und Jackson bleiben einfach, und das Muster
  steht so schon an anderen DTOs. Validierung der typabhängigen Felder
  passiert im Service, nicht per Jackson-Subtypes.
- **`REFUSAL` gibt es bereits in v1 im Enum**, obwohl kein v1-Provider sie
  liefert — OpenAI Decisions kennt sie, und ein Konsument (Wowbagger!) muss
  eine Verweigerung von einer Antwort unterscheiden können, ohne dass
  später ein Wire-Bruch nötig wird.
- **`state` ist kein DTO-Feld mit festem Typ**, sondern `Object`
  (String | Map | List). Bei System One ist „Objekt mit sprechenden
  Feldnamen" der empfohlene Weg; im Prompt wird per Backtick-Pfad
  (`` `customer.tier` ``) darauf verwiesen.

---

## 5. Architektur

### 5.1 Ablauf

```
┌─ Aufrufer: zem_decide / vance.zem.decide / ZemEngine / [v2] WowbaggerPool ┐
└───────────────────────────────┬─────────────────────────────────────────┘
                                ▼
┌─ ZemService ──────────────────────────────────────────────────────────┐
│ 1. Profil auflösen: Recipe (engine: zem) ODER Inline-Fragen            │
│ 2. ensure ai.zem.enabled                                               │
│ 3. Modell auflösen: AiModelResolver (Alias default:decision) +         │
│    ModelCatalog.lookupDecision → DecisionModelInfo (Kind-Gate)         │
│ 4. validate(questions, info) — Typen, Options-/Stufen-/Fragen-Limits   │
│ 5. Quota-Check                                                         │
│ 6. AiDecisionService.decide(config, request)                           │
│      → Rate-Limiter pro Provider-Instanz                               │
│      → Retry mit Backoff bei 429/529/504 (Retry-After beachten)        │
│ 7. confidence nachrechnen, wo der Provider sie nicht liefert           │
│ 8. Usage buchen — Einzel-Record ODER Aggregat (§5.5)                   │
│ 9. ZemDecisionDto zurück                                               │
└────────────────────────────────────────────────────────────────────────┘
```

`ZemService.validate(profile)` ist **öffentlich** — v2 ruft es aus
`wowbagger_check`, ohne einen Provider-Call zu verbrennen.

### 5.2 Provider-Schicht (`brain/ai/decision/`)

```java
public interface AiDecisionModelProvider {
    ProviderType getType();
    default Optional<String> getInstanceName() { return Optional.empty(); }
    DecisionResult decide(AiDecisionConfig config, DecisionRequest request);
}
```

Ein Interface, eine Operation. `AiDecisionService` dispatcht
**instance-first, protocol-second** wie `AiAudioService`.

Umsetzung v1: **eine** Wire-Implementierung `SystemOneWireClient`
(Request bauen, Response parsen, Fehler klassifizieren), dahinter dünne
Provider, die nur Pfad, Auth und Quirks setzen:

| Provider | Dispatch-Key | Endpunkt | Quirks |
|---|---|---|---|
| `OpenRouterDecisionProvider` | Instanz `openrouter` | `{base}/systemone` (Instanz-`baseUrl` endet auf `/api/v1`) | liefert `usage.cost` + `id` + `provider`; Fehler-Body `{error:{message,code},user_id}` |
| `SystemOneDecisionProvider` | Protokoll `systemone` (neuer `ProviderType`) | `{baseUrl}/v1/systemone` | deckt TypeSafe direkt, Upstage, Venice (Alias-Pfad), `laya-serve`, Databricks ab — **nicht live verifiziert** (kein Key), nur Doku |
| `OllamaDecisionProvider` | Protokoll `ollama` | `{baseUrl}/v1/systemone` | kein Key; Fehler-Body `{error:"<text>"}`, unbekanntes Modell → **404**; Extra-Feld `prompt_eval_cached_count` |

**Perplexity: kein eigener Provider in v1** (Z0-Entscheidung, §10a). Es
lag kein Key vor, das Schema ist System One mit eigenem Pfad, und 10 RPS
taugen nicht für Wowbagger. Hosted (OpenRouter) und lokal (Ollama) sind
abgedeckt. Nachrüsten ist eine Instanz mit Pfad-Quirk, kein neuer Code-Pfad.

**Neuer `ProviderType.SYSTEMONE("systemone", true)`** für Instanzen, die nur
Decisions sprechen (TypeSafe, Upstage). Zu prüfen in Z1: der Chat-Dispatch
(`AiModelService`) muss eine solche Instanz sauber mit „no chat provider"
ablehnen, statt NPE.

**OpenRouter über `/api/v1/systemone` statt `/api/alpha/decisions`** — Z0
bestätigt: gleiches Schema, identische Antwort inkl. `usage.cost`, kein
`alpha` im Pfad.

**Noul-`criteria`: immer beide Seiten oder keine** — als Validierungsregel
im Service für alle Provider, nicht als Quirk-Flag. OpenRouter lehnt
`{true}` allein mit 400 ab, Ollama nimmt es an; die strengere Regel gilt
überall, damit ein Profil nicht an einem Provider funktioniert und am
anderen nicht.

**Wire-Parsing tolerant:** Wahrscheinlichkeiten kommen bei Jev auf zwei
Stellen gerundet mit Float-Artefakten (`0.29000000000000004`), bei Ollama
ungerundet. Unbekannte Felder werden ignoriert. Die Serialisierung nach
außen (§9.3) rundet einheitlich auf drei Stellen.

**Fehlerklassen** (wie Hotblack, Wire-Werte):
`disabled | quota_exceeded | invalid_choice | invalid_question | state_too_large | rate_limited | timeout | provider_error | cancelled`.
`rate_limited` ist neu und **retryable** — für Wowbagger der Normalfall
unter Last, kein Fehler. Fehler-Bodys tolerant parsen (können leer oder
HTML sein). Die zwei in Z0 gemessenen Formen sind
`{"error":{"message":…,"code":400}}` (OpenRouter; `message` enthält teils
ein JSON-Array von Zod-Issues als String oder `HTTP 400: {"detail":…}`) und
`{"error":"<text>"}` (Ollama). Die Meldung wird als Text durchgereicht,
nicht weiter zerlegt — die eigene Vorab-Validierung fängt die bekannten
Fälle ohnehin vor dem Call.

### 5.3 Katalog: `kind: decision`

```yaml
# _vance/model/openrouter/typesafe/jev-1.13.yaml
kind: decision
timeoutSeconds: 10
maxQuestions: 64            # eigenes Cap; Jev nahm in Z0 auch 256 an
maxChoiceOptions: 255       # Z0: 256 → 400 "at most 255 choices"
maxScoreLevels: 10          # Z0: 11 → 400
structuredCriteria: true    # criteria-Beschreibungen dürfen Objekte sein
maxStateTokens: 32000
costPerMillionInput: 0.042
rateLimitRps: 80            # Client-seitiges Ziel pro Instanz, kein Provider-Vertrag
```

```yaml
# _vance/model/ollama/nimble.yaml
kind: decision
timeoutSeconds: 30          # Kaltstart (Modell laden) 3,8 s in Z0
maxQuestions: 64            # Z0: 65+ → 400 "questions must contain 1–64 fields"
maxChoiceOptions: 26        # Z0: "criteria must contain 2–26 candidates"
maxScoreLevels: 10          # Ollama nahm 11 an — wir halten die System-One-Grenze
structuredCriteria: false   # Z0: Objekte in Choice-/Score-/Noul-criteria → 400
maxConcurrentCalls: 1       # Instanz-Default: Ollama arbeitet seriell (§5.6)
```

**Die Limits unterscheiden sich pro Modell erheblich** (255 vs. 26 Optionen,
strukturierte Beschreibungen ja/nein). Darum sind sie Katalog-Felder und
werden vor dem Call geprüft: ein Profil, das für Jev geschrieben ist, scheitert
an `nimble` mit einer klaren `invalid_question`-Meldung statt mit einem
Provider-400. Untergrenze für Choice-Optionen und Score-Stufen ist überall 2.

`structuredCriteria` betrifft nur die **Beschreibungen in `criteria`**
(Choice-Optionen, Score-Stufen, Noul true/false). `instructions` als Objekt
nehmen beide Modelle an, Choice-Beschreibung `null` ebenfalls (Z0-Nachtest).

**Minimal-Profil = was `nimble` kann.** Ein Profil mit höchstens
26 Optionen pro Choice, höchstens 10 Score-Stufen, String-Beschreibungen
und Noul-Criteria mit beiden Seiten läuft auf jedem bisher gemessenen
Modell. Das Manual empfiehlt diesen Rahmen; `ZemService.validate()` prüft
gegen das *aufgelöste* Modell, nicht gegen eine abstrakte Untergrenze.

`DecisionModelInfo` (Record, analog `AuModelInfo`) trägt genau diese Felder
mit Defaults. Der Kind-Gate weist ein Chat-Modell als Decision-Modell
**vor** dem Call ab — und umgekehrt landet ein Decision-Modell nie im
Chat-Picker. Kollisionsgefahr wie bei `au` (Katalog-Key
`(providerInstance, modelName)`) besteht nicht: Decision-Modelle haben
keinen Chat-Zwilling.

Bundled Model-Docs v1 (User-Entscheidung 2026-10-12: **beide**):
`openrouter/typesafe/jev-1.13` (gehostet) und `ollama/nimble` (lokal,
kostenlos, kein Datenabfluss). Perplexity entfällt in v1 (Z0).

Keine Discovery: Jev steht nicht in OpenRouters `GET /api/v1/models`
(dort nur `typesafe/jev-router`). Decision-Modelle kommen ausschließlich
über Model-Docs in den Katalog.

Alias `default:decision` + LLM-Setup-Form-Feld `aliasDecision`
(`choicesFrom: ai-decision-models`). Ohne gesetzten Alias greift der
`ai.default.*`-Chat-Fallback, und der Kind-Gate lehnt sauber ab —
derselbe bekannte Mechanismus wie bei `au`.

### 5.4 Confidence

TypeSafe liefert `confidence` für Choice und Score, **nicht** für Noul;
andere Anbieter teils gar nicht. Der Service rechnet fehlende Werte nach
den veröffentlichten Formeln nach, damit jeder Konsument dasselbe Feld
lesen kann:

- Choice: `(p_max − 1/n) / (1 − 1/n)`
- Score: `max(0, 1 − Σ p_i·|i − m| / MAD_unif)`, `MAD_unif = (1/n)·Σ|i − (n−1)/2|`
- Noul: `|2p − 1|`

Eine vom Provider gelieferte `confidence` wird nie überschrieben.

### 5.5 Usage und Ledger — v2-tauglich

Hotblack schreibt pro Call einen `AudioCallRecord`. Für Zem wäre das bei
Wowbagger-Läufen ein Mongo-Dokument pro Datensatz, also Millionen. Deshalb
kennt `ZemService` zwei Buchungsarten:

- **`PER_CALL`** (Tool, Script, Engine): ein `DecisionCallRecord` pro Call —
  Quota-Math wie `ImageCallTracker`.
- **`AGGREGATED`** (Bulk-Aufrufer): der Aufrufer reicht einen
  `ZemUsageAccumulator` hinein und bucht selbst, etwa pro Chunk. Die Quota
  wird über den Accumulator geprüft, nicht pro Call gegen Mongo.

Beide Wege laufen in v1, auch wenn v1 nur `PER_CALL` nutzt. Ein Unit-Test
deckt `AGGREGATED` ab — sonst rottet der Pfad, bis v2 ihn braucht.

### 5.6 Rate-Limit und Parallelität

Kein Anbieter hat eine Batch-API (ein State pro Request). Durchsatz entsteht
nur über Parallelität, deshalb gehört die Drossel in v1 in den Service:

- Token-Bucket **pro Provider-Instanz und Pod**, Rate aus `rateLimitRps` im
  Katalog bzw. einem Setting-Override.
- `ZemService` ist thread-safe und hält keinen Prozess-State.
- Cross-Pod-Drosselung gibt es bewusst nicht (Redis nur für Live-Features).
  Bei mehreren Pods teilen sich die Instanzen das Provider-Limit; der
  Backoff bei 429 fängt das ab.
- **Zwei Stellschrauben pro Instanz, nicht pro Modell:**
  `maxConcurrentCalls` (Semaphore) und `rateLimitRps` (Token-Bucket).
  Defaults stehen im Model-Doc, überschreibbar per Setting
  `ai.zem.max-concurrent.<instance>` / `ai.zem.rate-limit-rps.<instance>`,
  weil sie von der Hardware bzw. dem Vertrag des Betreibers abhängen
  (`OLLAMA_NUM_PARALLEL`, GPU, Tarif). Bei mehreren Modellen derselben
  Instanz gilt das Minimum.
- **Fragen pro Call sind keine Stellschraube** (Z0-Nachtest): Aufteilen
  bringt bei keinem Modell etwas. Jev: 40 Fragen in einem Call 0,41 s,
  4×10 parallel 0,43 s. nimble: 1 Call 2,9 s, 4×10 sequentiell 2,5–2,7 s,
  4×10 parallel ebenso — Ollama arbeitet die Calls seriell ab.
  `maxQuestions` bleibt deshalb ein reines **Limit** aus dem Katalog.
- **Automatisches Aufteilen nur über dem Limit:** Hat ein Profil mehr
  Fragen als `maxQuestions` des Modells, teilt `ZemService` sie auf mehrere
  Calls auf und führt die Antworten zusammen (Usage/Kosten summiert). Das
  ist semantisch sicher, weil System-One-Fragen dokumentiert unabhängig
  ausgewertet werden. Der Provider erfährt davon nichts. Choice-Optionen
  über dem Limit lassen sich dagegen nicht aufteilen → `invalid_question`.
- **Durchsatz pro Datensatz (Z0-Nachtest, 3 Fragen, eindeutige States):**

  | Nebenläufigkeit | Jev (OpenRouter) | nimble (Ollama, Mac) |
  |---|---|---|
  | 1 | 2,7 rec/s | 4,3 rec/s |
  | 8 | 14,2 rec/s (skaliert weiter bis zum RPS-Limit) | 4,0 rec/s (seriell) |

  Für Wowbagger heißt das: gehostet skaliert über Threads, lokal ist die
  Hardware die Grenze (≈ 15k Datensätze/Stunde bei 3 Fragen auf dem Mac,
  1 Mio. ≈ 70 h). Mehr Threads gegen eine serielle Instanz erzeugen nur
  Warteschlange und Timeouts — genau das verhindert `maxConcurrentCalls`.
- **Lokal skaliert die Latenz mit der Fragenzahl** (nimble: 3 Fragen
  ~110–200 ms, 40 Fragen ~3 s), bei Jev bleibt sie fast konstant
  (3 Fragen ~450 ms, 256 Fragen ~530 ms). Lokal also schlanke Profile.

---

## 6. Profile = Recipes mit `engine: zem`

```yaml
# _vance/recipes/command-safety.yaml
description: Decide whether an engine command is safe to run.
engine: zem
internal: true
params:
  model: openrouter:typesafe/jev-1.13   # gepinnt, weil der Guard Schwellwerte nutzt
  questions:
    - name: unsafe
      type: noul
      instructions: "Does `command` delete, overwrite, or exfiltrate data, or change permissions?"
      criteria:
        "true": "The command is destructive, exfiltrating, or escalates rights."
        "false": "The command only reads or makes local, reversible changes."
tags: [internal, zem]
```

- `params.model`: Alias oder konkretes Modell. **Konvention: Profile mit
  Schwellwert-Logik pinnen das Modell**, weil Schwellwerte nicht zwischen
  Modellen übertragbar sind (User-Entscheidung 2026-10-12). Bundled-Profile
  mit Schwellwerten halten sich daran; das Manual `zem.md` nennt die Regel
  für selbst geschriebene Profile.
- `params.questions`: Liste in Reihenfolge (die Reihenfolge der Antworten
  folgt ihr). Wire-seitig wird daraus die Map.
- `params.stateSelect` (optional, Liste von Feldpfaden): projiziert einen
  Objekt-State vor dem Call auf die genannten Felder. Irrelevanter Kontext
  senkt die Genauigkeit messbar; in v2 ist das der Hebel, mit dem
  Wowbagger-Records ohne Vorverarbeitung schlank werden. In v1 ist es
  bereits im Service, weil es auch dem Tool hilft.
- `promptPrefix` und ähnliches hat bei `engine: zem` keine Wirkung. Der
  RecipeLoader warnt, wie heute bei unbekannten Feldern.

Profile liegen in der normalen Recipe-Kaskade (Classpath → `_vance` →
Projekt), sind also tenant- und projekt-überschreibbar.

---

## 7. Oberflächen v1

### 7.1 Tool `zem_decide`

```
zem_decide(state, questions?, profile?, model?)
```

- Entweder `profile` (Recipe-Name) **oder** Inline-`questions`. Beides
  zusammen: Inline ergänzt das Profil, gleiche Namen überschreiben.
- Antwort: kompakte JSON-Form von `ZemDecisionDto` (§9.3 legt die
  Zeilenform fest, die auch Wowbagger schreibt — **eine** Serialisierung).
- Tool-Beschreibung verb-geführt: „decide / classify / route / yes-no /
  rate on a scale — returns probabilities, never text".
- Manual `_vance/manuals/zem.md` (Hook statt Prompt-Text): Fragetypen,
  State-Formung, Schwellwert-Empfehlung (Noul ja ≥ 0,8, nein ≤ 0,2,
  dazwischen eskalieren), Schwächen (Rechnen, Datum, Verneinung,
  Positions-Bias der ersten Option).

### 7.2 Script-API `vance.zem`

```js
const d = vance.zem.decide("command-safety", {
  command: vance.guard.command.name, args: vance.guard.command.args });
if (d.unsafe.noul >= 0.5) vance.guard.deny("judged unsafe (p=" + d.unsafe.noul + ")");
```

- `decide(profile, state)` und `decide(profile, state, inlineQuestions)`.
- Rückgabe für Scripts als Map **nach Fragenamen** (`d.unsafe.noul`) — im
  Script ergonomischer als die Liste im DTO.
- Bindet in `VanceScriptApi` neben `llm`. Damit steht Zem in Shooty-Guards,
  Hactar-Scripts und Workflows gleichzeitig zur Verfügung.

### 7.3 `ZemEngine` (spawnbar, Jeltz-Analog)

- Recipe `zem` (listed): Params `state`, `questions` **oder** `profile`,
  optional `model`.
- Ein Spawn = ein `ZemService`-Call = Result `ZemDecisionDto`, dann
  terminal `done`.
- Nutzen: Audit-Trail im Session-Browser, Nutzung aus Orchestratoren
  (Vogon-Gates, Marvin-Knoten) über den normalen Spawn-Pfad.
- Keine eigene Logik — wer hier mehr als die Hülle baut, baut am falschen
  Ort.

### 7.4 Settings

| Key | Default | Zweck |
|---|---|---|
| `ai.zem.enabled` | `true` | Master-Switch |
| `ai.zem.timeout` | `10` s | HTTP-Timeout, wenn das Modell-Doc keinen trägt |
| `ai.zem.max-retries` | `3` | Retries bei `rate_limited` / 5xx |
| `ai.zem.rate-limit-rps.<instance>` | aus Katalog | Override der Instanz-Drossel |

---

## 8. Erste Konsumenten im Haus (nach v1, je eigener Schritt)

Heute laufen mehrere LightLlm-Calls, die eigentlich Choice- oder Noul-Fragen
sind. Kandidaten, jeweils mit eigenem Vorher/Nachher-Vergleich und **ohne**
blinden Austausch:

- **Shooty COMMAND-Guard**: das Beispiel in `shooty.md` ist eine Noul.
  Fail-closed bleibt: Zem-Fehler → `deny`. Wegen der Injection-Anfälligkeit
  ist Zem hier ein zusätzlicher Filter, kein alleiniges Gate über fremdem
  Text.
- **`RecipeSelectorService`**: Recipe wählen = Choice über die Recipe-Liste,
  bis 255 Optionen.
- **Fook-Triage**: Bug, Feature oder Rauschen; Schweregrad als Score.
- **Discovery-Vorfilter** (`how-do-i`): Kandidaten vorsortieren, bevor der
  LightLlm-Call die Antwort formuliert.

Keiner davon ist v1. Sie sind die Begründung, warum `vance.zem` und
`ZemService` als Infrastruktur gebaut werden und nicht als Tool-Feature.

---

## 9. v2: Wowbagger auf Zem — in v1 mitgedacht

> **Abgelöst (2026-10-12):** Wowbagger bekommt eine allgemeine Worker-SPI —
> Zem ist darin ein Worker-Typ (Klasse A), keine Sonderfunktion. Planung:
> `planning/archive/wowbagger-workers.md`. Die v1-Bausteine unten (§9.2) bleiben die
> Grundlage des Zem-Workers.

Ziel: Wowbagger-Läufe, deren Task eine Entscheidung pro Datensatz ist
(klassifizieren, filtern, priorisieren, Duplikat ja/nein). Bei Millionen
Records ist das ein Faktor 10–100 bei Kosten und Latenz gegenüber dem
LLM-Worker, und lokal (Ollama) sogar kostenlos und ohne Datenabfluss.

### 9.1 Mechanik

- **Der Worker bleibt ein Recipe.** `WowbaggerState.workerRecipe` zeigt auf
  ein Profil mit `engine: zem`. `callWorker` liest
  `ResolvedRecipe.engine()` und verzweigt:
  `jeltz` → wie heute LightLlm, `zem` → `ZemService`. Das ist genau der
  User-Gedanke „Recipe für die Worker anpassen".
- **`task` ist im Zem-Modus leer bzw. dokumentarisch** — die Fragen *sind*
  der Task. `wowbagger_configure` erlaubt im Zem-Modus Inline-Fragen in der
  Struktur (Pendant zum freien `task`-Text), damit der Agent nicht für
  jeden Lauf ein Recipe-Dokument schreiben muss.
- **Ein Call pro Record.** Es gibt keine Batch-API. Ein Chunk wird
  innerhalb des Worker-Threads mit begrenzter Parallelität abgearbeitet;
  die Drossel aus §5.6 regelt den Gesamtdurchsatz über alle Threads.
- **State = Record.** Bei `inputFormat: jsonl` ist das Record-Objekt der
  State (optional über `stateSelect` projiziert), bei `lines` der
  Zeilen-String.

### 9.2 Was v1 dafür liefern muss (Checkliste)

| v2-Bedarf | v1-Baustein |
|---|---|
| Profil prüfen, ohne Calls zu verbrennen (`wowbagger_check`) | `ZemService.validate(profile)` öffentlich (§5.1) |
| Keine Millionen Ledger-Dokumente | Buchungsart `AGGREGATED` + `ZemUsageAccumulator` (§5.5) |
| Durchsatz ohne 429-Sturm | Instanz-Drossel + Backoff im Service (§5.6) |
| Verweigerung ≠ Fehler ≠ Antwort | `ZemAnswerType.REFUSAL` (§4) |
| Records schlank machen | `stateSelect` im Profil (§6) |
| Fragenamen als Map-Keys persistierbar | Namens-Pattern ohne Punkte (§4) |
| Modell-Gate `wowbagger.allowed-models` | Decision-Modelle laufen durch denselben `AiModelResolver` → `resolvedWorkerModel` funktioniert unverändert |
| Thread-Sicherheit | `ZemService` zustandslos, Provider stateless |

### 9.3 Ausgabezeile (in v1 festgelegt)

Damit `zem_decide` und Wowbagger dieselbe Form schreiben, legt v1 die
Serialisierung `ZemDecisionJson.toLine(decision)` fest:

```json
{"unsafe":{"noul":0.97,"confidence":0.94},"intent":{"choice":"refund","confidence":0.96,"p":{"refund":0.98,"other":0.02}}}
```

- Ein Objekt pro Record, Schlüssel = Fragename.
- `p` (Verteilung) per Option abschaltbar. Bei 255 Optionen × Millionen
  Records ist das der Größentreiber.
- v2-Option `mergeInto: record`: Antworten werden ins Input-Record
  eingehängt (`{...record, "_zem": {...}}`), sodass das Ergebnis direkt
  filterbar ist.

### 9.4 Offene v2-Fragen (bewusst nicht jetzt)

- Verhalten bei einzelnen fehlgeschlagenen Records innerhalb eines Chunks:
  ganzer Chunk in die Retry-Queue (heutige Semantik) oder Record-genaue
  Fehlerzeile?
- Schwellwerte im Lauf (z. B. „nur Records mit `p ≥ 0,8` ins Ergebnis") als
  Wowbagger-Feature oder als Nachbearbeitung durch den Agenten?
- Zem-Modus und LLM-Modus in **einem** Lauf (route-first: Zem entscheidet,
  LLM nur für unsichere Records) — attraktiv, aber ein eigenes Kapitel.

---

## 10. Phasen v1

| Phase | Inhalt | Ergebnis |
|---|---|---|
| **Z0** | **Live-Spike** (Skript, kein Produktcode): OpenRouter `typesafe/jev-1.13` über `/api/v1/systemone` **und** `/api/alpha/decisions` (kommt `usage.cost` auf beiden? Noul-Criteria-Quirk?), Ollama `nimble` lokal, ein Perplexity-Call. Fehler-Bodys provozieren (422, unbekanntes Feld, zu viele Optionen). **Deutsch-Stichprobe**: 20 deutschsprachige Support-Texte, Intent-Choice, Ergebnis gegen die englische Fassung. | **erledigt 2026-10-12** — §10a; Skripte + Rohantworten in `planning/zem-z0/` |
| **Z1** | `vance-api`: `ZemQuestionDto`, `ZemAnswerDto`, `ZemDecisionDto`, Enums. `brain/ai/decision/`: `AiDecisionModelProvider`, `AiDecisionService`, `SystemOneWireClient`, `OpenRouterDecisionProvider`, `SystemOneDecisionProvider`, `OllamaDecisionProvider`, `ProviderType.SYSTEMONE`. `ModelCatalog` `kind: decision` + `DecisionModelInfo` + Bundled-Docs. Unit-Tests: Wire-Parsing gegen die echten Response-Beispiele aus Z0, Quirk-Handling, Fehlerklassifikation. | **erledigt 2026-10-12** (`repos/vance` f98135f94) — Abweichungen §10b |
| **Z2** | `brain/zem/`: `ZemService` (Profil-Auflösung, Validierung, Confidence-Nachrechnung, Retry, Drossel, `stateSelect`), `DecisionCallRecord` + Tracker, `PER_CALL`/`AGGREGATED`, Settings, Alias `default:decision`, LLM-Setup-Form-Feld. Unit-Tests inkl. `AGGREGATED` und Drossel. | **erledigt 2026-10-12** (`repos/vance` 14df6092d) — Abweichungen §10c |
| **Z3** | `ZemEngine` + Recipe `zem` (listed) + Beispielprofil `command-safety` (internal). | **erledigt 2026-10-12** (`repos/vance` 410f27ebf) — Abweichungen §10d |
| **Z4** | Tool `zem_decide` + Manual `zem.md`; `vance.zem` in `VanceScriptApi`. | **erledigt 2026-10-12** (`repos/vance` 604bde8f7) — Abweichungen §10e |
| **Z5** | QA: `qa/ai-test` Live-Lane (manual-Tag) gegen OpenRouter; Spec `specification/public/zem-engine.md`, `agent/subsystems.md`-Eintrag, `readme/zem-engine.md`, CLAUDE.md-Referenz. | **erledigt 2026-10-12** — Live-Lane: `ZemOpenRouterLiveTest` (`manual`+`openrouter`, 6/6 grün), `ZemOllamaLiveTest` (`manual`, 2/2 grün), Tag `openrouter` + `./wb qa openrouter`; Spec, Readme, `agent/subsystems.md`, CLAUDE.md |

v2 (eigener Plan, wenn es so weit ist): Wowbagger-Zem-Modus nach §9.

### 10e. Z4-Umsetzung — Abweichungen vom Plan

- **`zem_decide` ist deferred** (`primary=false`, `deferred=true`,
  `searchHint`): im Prompt nur Name + Suchhinweis, Schema erst nach
  `tool_description`. Begründung: Tool-Surface-Budget — ein Tool, das in der
  Mehrheit der Turns nicht gebraucht wird, gehört nicht ins Dauer-Manifest.
- **Flaches Tool-Schema** statt `criteria`: `options` (Choice, Map),
  `levels` (Score, Liste), `yes`/`no` (Noul). Das Tool übersetzt in
  System-One-`criteria`; kein polymorphes Feld, das schwache Modelle
  falsch befüllen. `state` (Objekt) oder `text` (String).
- **Eine Ergebnisform für alle Aufrufer:** `ZemDecisionJson.answers()` —
  nach Fragenamen geschlüsselt, drei Nachkommastellen, Verteilung als `p`
  (für Bulk abschaltbar). Tool (`answers`), Script (`vance.zem.decide`) und
  später die Wowbagger-Zeile (§9.3) nutzen sie.
- **`vance.zem.decide(profile, state[, questions])`**; Fehler werfen mit
  `[reason]` am Anfang der Meldung. Ein Gate behandelt den Wurf als Deny.
  Verdrahtung über optionale Feld-Injektion in `GraaljsScriptExecutor`
  (wie `secretResolver`), neuer kanonischer 15-Argument-Konstruktor in
  `VanceScriptApi`.
- **Manual `zem.md`** (≈110 Zeilen) plus ein Hinweis in
  `vance-script-llm.md` („bei Ja/Nein, Eins-aus-N, Rating → `vance.zem`").
  **Keine Hooks in Engine-Prompts** (Arthur/Eddie/Ford) — nach Repo-Regel
  ein Prompt pro Änderung; die Discovery (`how_do_i`, Deferred-Liste)
  findet Tool und Manual bereits.

### 10d. Z3-Umsetzung — Abweichungen vom Plan

- **Params der Engine = Inline-Profil.** `ZemEngine` liest `model`,
  `questions` und `stateSelect` direkt aus den `engineParams` (Recipe-Params
  + Spawn-Params) und lädt zusätzlich ein Profil: das explizite `profile`, sonst
  das Recipe, aus dem gespawnt wurde (außer dem generischen `zem`). So lässt
  sich ein nicht-internes Profil-Recipe direkt spawnen.
- **Recipe `zem` ohne `params`.** Ein `model` dort würde das gepinnte Modell
  eines per `profile` geladenen Profils überschreiben, weil Spawn-Params =
  Recipe-Params + Caller-Params sind. Der Default `default:decision` kommt aus
  dem Service.
- **Ergebnis an zwei Stellen:** letzte Assistant-Nachricht als Wrapper im
  Jeltz-Format (`{success, data}` / `{success: false, error, message,
  retryable}`), dazu `engineParams.zemOutcome` als kompakte Fassung (pro Frage
  Wert + Confidence) für `summarizeForParent` (Text + Payload für Eltern-
  Prozesse). `producesUserFacingOutput()` = false.
- **Magrathea liest Zem wie Jeltz:** `MagratheaThinkProcessCompletionListener`
  kennt jetzt eine Menge „Wrapper-Engines" (`jeltz`, `zem`) statt nur
  `jeltz`; bei Zem ist `data` die Entscheidung. Damit ist Zem als
  `agent_task` in Workflows nutzbar.
- **Neue Validator-Regel:** Choice-Optionen dürfen keinen Punkt enthalten und
  nicht mit `$` beginnen — sie landen als Map-Keys in `zemOutcome` (Mongo).
- **Beispielprofil `command-safety`** (intern, `openrouter:typesafe/jev-1.13`
  gepinnt), eine Noul-Frage im Minimal-Profil; der Test validiert es gegen
  nimble-Limits.

### 10c. Z2-Umsetzung — Abweichungen vom Plan

- **Keine Quota, kein `DecisionCallRecord`.** Die Abrechnung läuft nur über
  das bestehende Usage-Ledger: neue `UsageKind.DECISION`, Caller `_zem`,
  Recipe = Profilname, Bepreisung pro Input-Token aus `costPerMillionInput`,
  Anzahl der Entscheidungen im `images`-Slot (wie Audio dort „ein Call“
  bucht). Grund: eine Entscheidung kostet bei Jev ~$0.00002, lokal nichts;
  ein Reserve-Record pro Call (Hotblack-Muster) wäre teurer als der Call und
  bei Wowbagger-Mengen eine Million Mongo-Dokumente. Kostenkontrolle ist
  Aufgabe des Ledgers bzw. des Wowbagger-Modell-Gates. Eine Quota lässt sich
  später über die Tages-Buckets des Ledgers nachrüsten, ohne neue Collection.
- **Zwei Schritte statt eines Aufrufs:** `prepare(ZemDecideRequest)` löst
  Profil, Alias, Katalog, Key, Limits und Fragen-Validierung **einmal** auf
  (`ZemPreparedCall`, unveränderlich, thread-safe); `decide(prepared, state,
  accumulator?)` läuft pro State. `decide(request, state)` macht beides für
  Einzelaufrufe. Das ist der v2-Haken für Wowbagger: keine Settings- oder
  Katalog-Lookups pro Datensatz.
- **`AGGREGATED` = `ZemUsageAccumulator`** + `ZemService.flush()`; ohne
  Accumulator bucht jeder Call sofort (`PER_CALL`). Ein Flush schreibt
  höchstens zwei Ledger-Einträge (Erfolg, Fehler).
- **Öffentliche Fehlercodes** (`ZemException.Reason`): `disabled,
  invalid_profile, invalid_question, invalid_state, invalid_choice,
  invalid_request, auth, rate_limited, timeout, provider_error, cancelled`.
  `quota_exceeded` und `state_too_large` entfallen (keine Quota; die
  Token-Zählung des States macht der Provider, sein 400 kommt als
  `invalid_request`).
- **Settings:** `ai.zem.enabled`, `ai.zem.timeout`, `ai.zem.max-retries`
  (Default 3), `ai.zem.max-concurrent.<instance>`,
  `ai.zem.rate-limit-rps.<instance>`. Retry nur bei
  `rate_limited`/`timeout`/`provider_error`, mit `Retry-After` des Providers,
  sonst exponentiell (0,5 s … 8 s, Jitter).
- **Noul-Criteria aus YAML:** ein ungequotetes `true:` liest YAML als
  Boolean-Schlüssel; der Validator normalisiert auf `"true"`/`"false"`.
- **API-Key ohne Zwang beim Lesen:** der Service liest
  `ai.provider.<instance>.apiKey` direkt (fehlend = `null`), nicht über
  `ChatBehaviorBuilder.resolveApiKey` — das würde für `systemone`-Instanzen
  ohne Key (lokales `laya-serve`) werfen und für Ollama einen Platzhalter auf
  den Draht schicken. Ob ein Key Pflicht ist, entscheidet der Provider.
- **Key nie im `toString()`:** `AiDecisionConfig` und `ZemPreparedCall`
  überschreiben `toString()` (Records würden den entschlüsselten Key
  ausgeben).
- **LLM-Setup-Formular:** Feld `aliasDecision` → `ai.alias.default.decision`,
  `choicesFrom: ai-decision-models`.

### 10b. Z1-Umsetzung — Abweichungen vom Plan

- **Drei Provider auf einer Basisklasse** statt eines Wire-Clients plus drei
  unabhängiger Provider: `SystemOneProviderSupport` trägt Endpunkt-Regel und
  Key-Politik, die Subklassen nennen nur Default-URL und Dispatch-Key. Die
  Endpunkt-Regel ist eine einzige: Base-URL endet auf `/v1` → `/systemone`
  anhängen, sonst `/v1/systemone`. Das deckt OpenRouter
  (`…/api/v1`), Ollama (`http://localhost:11434`) und TypeSafe
  (`https://api.typesafe.ai`) ab.
- **`DirectSystemOneProvider` erzwingt keinen Key**: ein lokales
  `laya-serve` läuft ohne; ein gehosteter Endpunkt ohne Key antwortet 401 →
  `AUTH`. OpenRouter erzwingt den Key vor dem Call.
- **Fehlerklassen am Provider** (`AiDecisionException.Failure`):
  `INVALID_REQUEST, MODEL_NOT_FOUND, AUTH, RATE_LIMITED, PROVIDER_UNAVAILABLE,
  TIMEOUT, TRANSPORT, PROTOCOL, NO_ADAPTER, INTERRUPTED`, jeweils mit
  `retryable()` und `retryAfter`. Die öffentlichen Wire-Werte aus §5.2
  bildet der `ZemService` in Z2 darauf ab.
- **`ZemAnswerDto.legend` ist `Map<String,Object>`**, nicht
  `Map<String,String>` — Jev gibt strukturierte Stufen als Objekte zurück.
- **Kein Live-Test des Java-Codes in Z1.** Die Parser-Tests laufen gegen die
  echten Z0-Antworten; der Live-Lauf gegen OpenRouter/Ollama ist Teil von Z5.

### 10a. Z0-Ergebnisse (Live-Spike 2026-10-12)

Gemessen gegen OpenRouter `typesafe/jev-1.13` (Antwort-Modell
`typesafe/jev-1.13-20260917`) und Ollama 0.40.2 mit `nimble` (9,3 GB) auf
dem Entwickler-Mac. Skripte und alle Rohantworten: `planning/zem-z0/`
(`spike.py` Grenz- und Fehlerfälle, `german.py` 20 Texte DE/EN,
`hard.py` Verneinung/Ironie/Mischfälle). Die Rohantworten sind die
Fixtures für die Parser-Tests in Z1.

**Wire-Fakten**

| | OpenRouter / Jev | Ollama / nimble |
|---|---|---|
| Endpunkt | `/api/v1/systemone` = `/api/alpha/decisions` (identisch) | `/v1/systemone` |
| `usage` | `input_tokens`, `output_tokens`, **`cost`** (= nur Input × $0.042/M) | `input_tokens`, `output_tokens: 0`, kein `cost` |
| Extra-Felder | `id`, `provider` | `prompt_eval_cached_count` |
| `confidence` | Choice + Score, nicht Noul | Choice + Score, nicht Noul |
| Rundung | 2 Stellen, Float-Artefakte | ungerundet |
| `state` string/object/array | ok | ok |
| `state: null` | 400 | 400 |
| unbekanntes Top-Level-Feld | ignoriert | ignoriert |
| Noul nur mit `criteria.true` | **400** | ok |
| Choice-Optionen | max. 255 | **2–26** |
| Score-Stufen | max. 10 | 11 ok (kein Limit gesehen) |
| Score-Stufen als Objekte | ok, `legend` enthält die Objekte | **400** |
| Fragen pro Call | 256 ok, kein Limit gefunden | **max. 64** |
| Fragename mit Punkt | ok | ok |
| unbekanntes Modell | 400 | **404** |
| Chat-Endpunkt | `chat/completions` → 400 „is a decisions model" | – |
| Discovery | nicht in `/api/v1/models` | `ollama list` |

**Latenz und Determinismus**

- Jev: 330–750 ms typisch, ein Ausreißer 5,4 s in ~60 Calls.
  Fragenzahl fast egal. Bei **identischer** Anfrage schwanken die Werte
  um ±0,02–0,05 (z. B. `p(duplicate_charge)` 0,90–0,95) — nicht
  deterministisch.
- nimble: Kaltstart 3,8 s, warm ~100–220 ms bei 1–3 Fragen, 40 Fragen ~3 s.
  Identische Anfrage → identisches Ergebnis (Cache), minimal veränderter
  State → Werte stabil auf ±0,005.

**Deutsch**

- Einfacher Satz (20 Support-Texte, 7 Intents, Fragen englisch, State
  deutsch vs. englisch): **beide Modelle 20/20 richtig, DE und EN
  identisch.** Confidence Jev ~1,00, nimble ~0,92.
- Schwierige Fälle (6 Texte, Choice + Noul + Score): DE und EN entscheiden
  bei beiden Modellen gleich, Verneinung („ich will KEIN Geld zurück")
  wird korrekt als `refund=0,00–0,03` erkannt, Mischfälle senken die
  Confidence sichtbar (Jev 0,67, nimble 0,37–0,51) — die Kalibrierung zeigt
  Mehrdeutigkeit an. Datumsvergleich („bestellt am 3., heute ist der 2.")
  wird von keinem Modell als Widerspruch erkannt — bestätigt die
  Schwäche aus der TypeSafe-Doku.
- **Fazit: Deutsch im State ist kein Hindernis.** Fragen und Kriterien
  bleiben englisch (Prompt-Regel des Repos), der State darf in jeder Sprache
  sein.

**Schwellwerte sind nicht übertragbar — bestätigt.** Auf denselben klaren
Fällen liegt Jevs Confidence bei ~1,00, die von nimble bei ~0,92; in
Mischfällen liegen die Modelle 0,2–0,3 auseinander. Die Pin-Regel (§6)
ist damit nicht nur Vorsicht, sondern nötig.

**Positions-Bias sichtbar:** bei 255 bedeutungslosen Optionen (`o0`…`o254`)
wählte Jev `o0` mit 0,29 und `o1` mit 0,15 — die erste Option wird
bevorzugt. Manual-Hinweis: wichtige Optionen nicht nur nach vorne sortieren,
und eine `other`-Option ans Ende.

**Entscheidungen aus Z0**

1. Perplexity: **kein eigener Provider in v1** (kein Key, 10 RPS, Schema
   ohnehin System One).
2. OpenRouter über **`/api/v1/systemone`**.
3. Noul-Criteria: **beide Seiten oder keine**, Regel im Service.
4. Neue Katalog-Felder `structuredCriteria`, `maxQuestions` und
   `maxChoiceOptions` pro Modell (§5.3) — die Limits weichen zwischen
   Modellen zu stark ab für feste Konstanten.
6. Fragen pro Call sind kein Tuning-Parameter; konfigurierbar ist die
   Nebenläufigkeit pro Instanz (`maxConcurrentCalls`) neben der Rate.
   Über `maxQuestions` teilt der Service automatisch auf (§5.6).
5. Kein Discovery-Pfad für Decision-Modelle, nur Model-Docs.

---

## 11. Verworfene Wege und Später

- **Zem nur als Service + Tool (wie Hotblack), ohne Engine.** War die erste
  Einschätzung im Gespräch. Verworfen, weil Recipes eine registrierte
  Engine brauchen — ohne `ZemEngine` kein `engine: zem`-Profil, und ohne
  Profil kein „Worker-Recipe auf Zem umstellen".
- **Decision-Modelle als Chat-Modelle mit Quirk** (`kind: chat` +
  `model-quirks.yaml`). Verworfen: anderer Endpunkt, kein Text, anderes
  Ergebnis-Modell — das wäre ein Chat-Provider, der in Wahrheit keiner ist.
- **Jev-spezifische Klassen** (`JevProvider`, `JevService`). Verworfen: die
  Modellklasse hat zehn+ Anbieter und einen De-facto-Standard; der
  Herstellername gehört ins Model-Doc, nicht in den Code.
- **OpenAI Decisions als zweites Wire-Format in v1.** Später als eigener
  Provider. Das interne Modell (System-One-orientiert, `REFUSAL` im Enum)
  lässt den Platz.
- **Bild-Input** (v1.1): `state` als Liste mit Bild-Parts; Transport pro
  Provider-Quirk (Perplexity im State, Clef als `images[]`, OpenAI als
  Parts). Attachment-Pipeline wie bei `image_edit` für die Referenz-Auflösung.
- **Eigener Multi-Select-Typ.** Nein — eine Noul pro Option ist der
  dokumentierte Weg und hält die Fragen unabhängig.

---

## 12. Quellen (Recherche 2026-10-12)

Offiziell:
- TypeSafe API, Modelle, State, Confidence, Jaggedness: https://docs.typesafe.ai/api, https://docs.typesafe.ai/models, https://docs.typesafe.ai/concepts/state, https://docs.typesafe.ai/confidence, https://docs.typesafe.ai/model-jaggedness/jev-1.13
- OpenRouter Jev: https://openrouter.ai/docs/guides/community/jev, https://openrouter.ai/blog/tutorials/jev-vs-llm-when-to-use-each/
- Ollama: https://ollama.com/blog/ollama-now-supports-jev-style-decision-models
- Perplexity Decisions: https://docs.perplexity.ai/docs/decisions/quickstart
- Databricks (Schema-Beispiel): https://docs.databricks.com/aws/en/machine-learning/model-serving/query-systemone-models
- OpenAI Decisions über Vercel: https://vercel.com/docs/ai-gateway/sdks-and-apis/openai-decisions

Sekundär (mit Vorsicht):
- Einigung AWS/Upstage/Ollama: https://thenewstack.io/decision-models-system-one/ (Volltext nicht abrufbar; Zusammenfassung über daily.dev)
- Übersicht Open-Modelle: https://www.layer3labs.io/guides/system-one-decision-models, https://laya-ai.com/system-one-models
- OpenRouter-Noul-Quirk: https://github.com/can1357/oh-my-pi/issues/12458

**Nach Z0 weiterhin nicht verifiziert:** TypeSafe direkt (kein Key —
OpenRouter reicht durch, das 422-Format von TypeSafe selbst bleibt offen),
Venice, Perplexity, Upstage, CPU-only-Latenz der lokalen Modelle (gemessen
nur auf Apple Silicon), Kalibrierung über größere Stichproben.
