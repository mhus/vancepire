# Structure Tool

> Das **`structure`-Tool** wandelt unstrukturierten Content in ein schema-konformes JSON-Objekt. Eingabe ist ein freier Text-Prompt plus eine Ziel-Struktur; Ausgabe ist validiertes JSON. Das Schema kann direkt mitgegeben werden, aus einer Schema-Registry per Name geladen oder aus einer textuellen Beschreibung inferiert werden. Das Tool ist ein **Built-in Server-Tool** (kein Engine, kein Process) — atomar, synchron aus Caller-Sicht, kein Lifecycle. Bei Schema-Verstoß läuft intern ein Validation-Loop mit Reason-Feedback an das LLM; bei zu wenig Eingabe-Information liefert das Tool ein `need-more-input`-Result, das der Caller (typischerweise eine Chat-Engine) sprachlich an den User weiterreicht.
>
> Siehe auch: [server-tools](server-tools.md) | [structured-engine-output](structured-engine-output.md) | [recipes](recipes.md) | [llm-resource-management §3a](llm-resource-management.md) | [knowledge-graph](knowledge-graph.md)

---

## 1. Rolle und Use-Cases

Andere Engines, Tools oder Recipes brauchen oft strukturierte Daten aus freier LLM-Konversation:

- **Records aus User-Statements** — „Wile hat heute den Build kaputt gemacht" → `{ "actor": "Wile", "action": "broke_build", "ts": "2026-05-06T..." }`
- **Form-Filling aus Dokumenten** — PDF-Extract → typisierte Felder
- **Tool-Argument-Vorbereitung** — Worker-Engine ruft ein Tool, dessen Argumente erst aus Free-Text destilliert werden müssen
- **Knowledge-Graph-Insertion** — Free-Text-Insight → typisierte Triples
- **Recipe-/Settings-Builder** — sprachliche Beschreibung „ich brauche eine Engine die X tut" → Recipe-YAML

Provider-Strict-Output-Modi der LLM-APIs allein reichen nicht: sie haben Subset-Restriktionen (siehe §4), und in vielen Fällen muss das Schema selbst erst gebaut werden.

### 1.1 Warum Tool und nicht Engine

Frühere Spec-Iterationen hatten `structure` als One-Shot-Engine („Jeltz") modelliert. Dagegen sprechen drei Punkte:

1. **Atomar.** Input → Output. Keine User-Interaktion außer dem `_need`-Edge-Case — und der wird sauberer vom Caller gehandhabt: Arthur sieht das Tool-Result, fragt selbst beim User nach (in seiner Sprache, mit seinem Domänen-Kontext), retryt das Tool. Ein eigener Engine-Lifecycle dafür wäre Doppelung.
2. **Sub-Sekunde bis ~10 s Laufzeit.** Klar Tool-Territorium. Restart-Resilienz, Activity-Log-Sichtbarkeit, eigener Process — kein realer Mehrwert.
3. **Keine eigene Persona.** `structure` hat kein eigenes „Ich" gegenüber dem User. Es ist eine reine Transformation. Engines haben ein Goal, einen Plan, ein Lifecycle; das Tool nicht.

Konsequenz: kein Eintrag in der Think-Engine-Registry, kein Recipe `structure`, kein `ThinkProcessDocument`. Stattdessen ein interner Service `StructureService` und ein Built-in Tool, das ihn aufruft.

### 1.2 Was das Tool NICHT ist

- **Kein Schema-Validator.** Wer JSON gegen ein bekanntes Schema prüfen will, ruft den Validator (`networknt/json-schema-validator`) direkt auf — das Tool brennt LLM-Tokens und wäre dafür Overkill.
- **Kein Daten-Extractor mit Fuzzy-Matching.** Wenn Pflichtfelder im Prompt fehlen, signalisiert das Tool `need-more-input`. Kein Halluzinieren von Plausiblem.
- **Kein Streaming-Output.** Das JSON wird atomar geliefert.
- **Keine Multi-Record-Pipeline.** Ein Aufruf → ein JSON-Objekt. Wenn ein Caller 100 Records aus einem Text ziehen will, chunkt er selbst.

---

## 2. Public-Interface

### 2.1 Tool-Definition

`structure` ist ein **Built-in Server-Tool** (Spring-Bean, code-only, keine Mongo-Persistenz — siehe [server-tools §1](server-tools.md)):

```yaml
name: structure
description: |
  Convert free-form content into a validated JSON object. Provide a
  prompt describing what should be extracted, plus a schema (JSON
  Schema, registry name, or natural-language description). Returns
  the validated JSON, or an error indicating missing information.
params:
  prompt:
    type: string
    required: true
    description: "Free-form input text to be structured."
  schema:
    oneOf:
      - { type: object, description: "JSON Schema 2020-12, inline." }
      - { type: string, description: "Schema name in registry (when schemaMode=named) OR natural-language description (when schemaMode=text)." }
  schemaMode:
    type: string
    enum: ["json", "named", "text"]
    default: "json"
    description: "Disambiguate when 'schema' is a string. Ignored when 'schema' is an object (always 'json')."
  maxLoops:
    type: integer
    default: 3
    minimum: 1
    maximum: 10
returns:
  status:        { type: string, enum: ["ok", "need-more-input", "stale"] }
  data:          { type: object, description: "Validated JSON, present iff status=ok." }
  need:          { type: string, description: "Human-readable description of missing input, present iff status=need-more-input." }
  errors:        { type: array, items: { type: string }, description: "Validator messages from the last failed iteration, present iff status=stale." }
  schemaOrigin:  { type: string, description: "'inline' | 'registry:bundled' | 'registry:tenant:<id>' | 'registry:project:<id>' | 'inferred'. Useful for debugging." }
  iterations:    { type: integer, description: "Number of content-stage iterations consumed." }
```

### 2.2 Service-API (intern)

Das Tool ist ein dünner Wrapper um `StructureService`:

```java
public interface StructureService {
    StructureResult runStructured(StructureRequest request, ScopeContext scope);
}

public record StructureRequest(
    String prompt,
    SchemaInput schema,
    int maxLoops
) {}

public sealed interface SchemaInput {
    record InlineJsonSchema(JsonNode schema) implements SchemaInput {}
    record NamedSchema(String name) implements SchemaInput {}
    record TextDescription(String description) implements SchemaInput {}
}

public record StructureResult(
    Status status,
    @Nullable JsonNode data,
    @Nullable String need,
    List<String> errors,
    String schemaOrigin,
    int iterations
) {
    public enum Status { OK, NEED_MORE_INPUT, STALE }
}
```

Der Service kann auch direkt von Brain-Code aufgerufen werden, wenn kein LLM-Caller dazwischen liegt (z.B. ein REST-Endpoint, der einen User-Request strukturiert weiterverarbeitet). Tool und Service sind dieselbe Funktionalität, nur unterschiedliche Zugänge.

### 2.3 Caller-Pattern (Beispiel: Arthur)

```
[Arthur LLM-Turn N]
  → Tool-Call: structure(prompt="...", schema="user-action-record", schemaMode="named")

[StructureService]
  → Result: { status: "need-more-input", need: "the timestamp of the action is not in the input" }

[Arthur LLM-Turn N+1]
  → Tool-Result eingehängt, LLM sieht den `need`-Text
  → respond(message: "Ich kann den Eintrag bauen — wann ist das passiert?")

[User]
  → "heute um 14:30"

[Arthur LLM-Turn N+2]
  → Tool-Call: structure(prompt="<original> + heute um 14:30", schema="user-action-record", schemaMode="named")
  → Result: { status: "ok", data: { ... } }
```

**Wichtig:** Der `need`-Pfad ist eine reine Tool-Result-Form, kein eigener `BLOCKED`-Status. Arthur (oder welche Engine auch immer) entscheidet, ob sie den User fragt, automatisch retryt oder den Call aufgibt. Das Tool selbst ist nach jedem Call abgeschlossen.

---

## 3. Schema-Modi

Drei Wege, das Schema zu spezifizieren — alle münden vor der Content-Stage in einer kanonischen JSON-Schema-Repräsentation (Draft 2020-12).

### 3.1 `json` — inline

Caller kennt das Schema. Schnellster Pfad — keine LLM-Interaktion in der Schema-Stage.

```json
{
  "$schema": "https://json-schema.org/draft/2020-12/schema",
  "type": "object",
  "title": "user-action-record",
  "description": "A single audit entry of a user-performed action.",
  "properties": {
    "userId":    { "type": "string", "pattern": "^[a-zA-Z0-9_-]{3,16}$" },
    "action":    { "type": "string", "description": "verb-phrase, snake-case, past tense" },
    "timestamp": { "type": "string", "format": "date-time" },
    "status":    { "type": "string", "enum": ["success", "failure"] },
    "tags":      { "type": "array", "items": { "type": "string" }, "uniqueItems": true }
  },
  "required": ["userId", "action", "timestamp", "status"],
  "additionalProperties": false
}
```

**Warum JSON Schema und kein Eigenformat:** JSON Schema Draft 2020-12 ist die einzige Schema-Sprache, die alle drei großen LLM-Provider als nativen Structured-Output-Input akzeptieren (Anthropic `tools[].input_schema`, OpenAI `response_format.json_schema`, Gemini `responseSchema`). Ein Eigenformat würde immer eine Übersetzungsschicht erzwingen — und die kostet Korrektheit. Caller, die lieber lesbar formulieren wollen, nutzen `text`-Mode (§3.3).

### 3.2 `named` — aus der Schema-Registry

Caller kennt nur einen Namen. Das Tool lädt das Schema aus der **Schema-Registry** (siehe §5). Hier kommt das **Manual** dazu — eine textuelle Beschreibung, die dem LLM in der Content-Stage als zusätzlicher System-Prompt-Block mitgegeben wird (Domänenwissen, das in Schema-Constraints nicht ausdrückbar ist).

Lookup-Cascade entlang Scope-Hierarchie: Project → Tenant → Bundled. Erstes-Treffer-gewinnt, analog zu Recipes.

### 3.3 `text` — aus Free-Text inferieren

Caller liefert eine sprachliche Beschreibung des gewünschten Outputs:

> „Ich brauche `name` (string), `description` (string) und `priority` (integer 1-5) — alles auf englisch."

Das Tool fährt eine **Schema-Builder-Stage**:

1. Eigener LLM-Call mit System-Prompt „Convert the following description to JSON Schema 2020-12. Output only the schema, no prose."
2. Provider-Structured-Output mit **Meta-Schema** (Schema, das gültiges JSON Schema beschreibt — vereinfachtes Subset, siehe §8.1) erzwingt Form.
3. Ergebnis wird per `JsonSchemaValidator` gegen das Meta-Schema geprüft.
4. Bei Erfolg: Schema steht für die Content-Stage bereit. Bei Fehlschlag: Loop-Reason an LLM, max 2 Versuche; danach `stale`.

**Caching:** Builder-Output wird unter `Hash(normalized text)` in einer kurzlebigen Mongo-Collection (`structure_schema_cache`, TTL 7 Tage) abgelegt. Wer zweimal „name (string), description (string), priority (integer)" sagt, brennt nicht zweimal LLM-Tokens.

**Schema-Confidence:** Builder-Output trägt ein `confidence`-Feld plus optionale `clarifyingQuestions`. Bei `confidence < 0.8` oder vorhandenen Rückfragen liefert das Tool `need-more-input` mit der Frage als `need`-Text — ohne in die Content-Stage zu gehen.

---

## 4. Pipeline

```
┌────────────────────────────────────────────────────────────────────────┐
│ Schema-Stage                                                            │
│   - json:    passthrough                                                │
│   - named:   Registry-Lookup → Schema + Manual                          │
│   - text:    Schema-Builder LLM-Call → Schema                           │
│ Bei Confidence-Mangel oder Builder-Fail → status=need-more-input/stale  │
├────────────────────────────────────────────────────────────────────────┤
│ Content-Stage (Loop, max maxLoops Iterationen)                          │
│   1. LLM-Call mit Provider-Strict-Output, input_schema = Schema'        │
│      (Schema' = oneOf[Schema, NeedSchema], siehe §4.2).                 │
│      System-Prompt: Manual (falls vorhanden) + `_need`-Konvention.      │
│   2. Response parsen.                                                   │
│      - Hat _need-Feld?      → return need-more-input                    │
│      - Sonst:                                                           │
│   3. Lokale Schema-Validierung (networknt/json-schema-validator)        │
│      gegen Schema (alle Constraints, auch die nicht von Provider-       │
│      Strict abgedeckten — pattern, minimum, maximum, format, …).        │
│      - Valid?                → return ok mit data                       │
│      - Invalid?              → Reason zusammenstellen, Loop fortsetzen  │
│   4. Loop-Counter inkrementieren. Bei maxLoops überschritten:           │
│      → return stale mit aggregierten errors                             │
└────────────────────────────────────────────────────────────────────────┘
```

### 4.1 Reason-Aufbereitung

Bei Validator-Fail wird die Validator-Output (Liste von `ValidationMessage` mit JSON-Pointer und Constraint-Type) zu einer LLM-tauglichen Reason umgesetzt:

```
The previous output did not conform to the schema:
- /priority: value must be ≤ 5 (was 7)
- /tags/2: value must match pattern "^[a-z][a-z0-9-]+$" (was "Camel-Case")
- /timestamp: value must match format "date-time"

Please correct these and try again. Do not change fields that were valid.
```

Reason wird als User-Message in den (tool-internen, kurzlebigen) Conversation-Kontext eingehängt; der frühere LLM-Output bleibt als Assistant-Message stehen, damit das LLM die Fehlerstelle vor seinem Korrektur-Versuch sieht. Dieser Conversation-Kontext lebt nur für die Dauer des Tool-Calls — keine Persistenz.

### 4.2 `_need`-Konvention

Wenn das LLM erkennt, dass der Prompt die Information für Pflichtfelder nicht hergibt, antwortet es mit:

```json
{ "_need": "the timestamp of the action is not in the input" }
```

`_need` ist ein **out-of-band-Feld** — das eigentliche Schema enthält es nicht. Damit Provider-Strict-Output trotzdem aktiv bleibt, wird das an den Provider geschickte Schema zu:

```json
{
  "oneOf": [
    <TargetSchema>,
    { "type": "object", "properties": { "_need": { "type": "string" } }, "required": ["_need"], "additionalProperties": false }
  ]
}
```

So ist `_need` ein gültiger Output-Pfad, ohne dass das Target-Schema verwässert wird. Der Service prüft den Output **vor** der Schema-Validation auf `_need`-Existenz; wenn vorhanden, wird `need-more-input` zurückgeliefert.

System-Prompt erzwingt die Konvention explizit:

> If — and only if — the input does not contain enough information for a required field, output `{"_need": "<short description of what's missing>"}` and nothing else. Do not invent values to satisfy the schema.

---

## 5. Validierung — zwei Stufen

### 5.1 Provider-Strict-Output (Stufe 1)

Das LLM-Provider erzwingt Schema-Konformität auf Top-Level-Struktur:

| Provider | Mechanismus | Restriktionen |
|---|---|---|
| Anthropic | `tools[].input_schema` | Voll JSON-Schema-tauglich, aber Strikturklassifizierung weicher als OpenAI; `pattern`/`minimum` werden vom Model meist befolgt, sind aber nicht hart erzwungen |
| OpenAI | `response_format: { type: "json_schema", strict: true }` | Subset: kein `pattern`, kein `minimum`/`maximum`, kein `minLength`. Nur Strukturelles + `enum` + `required` |
| Gemini | `responseSchema` mit `responseMimeType: application/json` | OpenAPI-Subset, eigene Lücken bei `format` und `pattern` |

Wirkung: 80-90 % aller Schema-Verstöße werden schon an der Provider-API abgefangen — `type`-Mismatch, fehlende Pflichtfelder, ungültige `enum`-Werte. Konfiguration läuft über die langchain4j-Adapter-Schicht.

### 5.2 Lokale Vollvalidierung (Stufe 2)

Nach Provider-Output durchläuft das Ergebnis einen lokalen JSON-Schema-Validator (`networknt/json-schema-validator`, JSON Schema Draft 2020-12). Hier werden auch die Constraints geprüft, die der Provider-Strict-Modus nicht abdeckt:

- `pattern` (regex)
- `minimum`, `maximum`, `exclusiveMinimum`, `exclusiveMaximum`, `multipleOf`
- `minLength`, `maxLength`
- `minItems`, `maxItems`, `uniqueItems`
- `format` (`date-time`, `email`, `uri`, …)

Validator-Fail → Loop-Reason (§4.1). Validator-Pass → `ok` mit `data`.

**Beide Stufen sind nötig** und nicht redundant: Stufe 1 garantiert wohlgeformtes JSON in der richtigen Top-Struktur (Stufe 2 müsste sonst Free-Text-Output handlen, was die Reason-Loop-Logik verkompliziert). Stufe 2 schließt die Provider-spezifischen Lücken bei semantischen Constraints.

---

## 6. Schema-Registry & Manuals

Schemas mit Wiederverwendungswert leben in einer **Schema-Registry** mit Cascade Project → Tenant → Bundled, analog zu Recipes:

```
vance-brain/src/main/resources/schemas/      # bundled
  user-action-record.json
  user-action-record.manual.md
  insight-record.json
  insight-record.manual.md
  ...

mongo: structure_schemas (collection)         # tenant + project overrides
  - tenantId, projectId, name, schema, manual, version
```

### 6.1 Manual-Datei

Pro Schema gibt es optional eine `<name>.manual.md`-Datei. Inhalt fließt als zusätzlicher System-Prompt-Block in die Content-Stage:

```markdown
# user-action-record

A single audit entry of a user-performed action.

- `userId` is the login name (not the Mongo ID).
- `action` is a verb-phrase in past tense, lower-case, snake-case
  (e.g. `created_project`, `updated_settings`).
- `tags` is an open vocabulary; common tags are `auth`, `api`,
  `data-mutation`. Add more if useful.
- `timestamp` is the time the action happened, not the time of recording.
```

Das Manual ersetzt nicht die Schema-Beschreibungen (`description`-Felder im Schema), sondern liefert **Domänenwissen**, das in Constraints schwer ausdrückbar ist. Schema bleibt die formale Wahrheit, Manual die sprachliche Präzisierung.

### 6.2 Registry-API

```java
public interface StructureSchemaRegistry {
    Optional<RegisteredSchema> findByName(String name, ScopeContext scope);
    List<RegisteredSchema> listAvailable(ScopeContext scope);
}

public record RegisteredSchema(
    String name,
    JsonNode schema,
    @Nullable String manual,
    String version,
    String origin   // "bundled" | "tenant:<id>" | "project:<id>"
) {}
```

`origin` wird im Tool-Result (`schemaOrigin`) mitgegeben — bei Konflikten („dachten wir bekommen das bundled-Schema, aber Tenant-Override hat gewonnen") sieht der Caller, welche Stufe greift.

### 6.3 Versionierung

Schema-Updates sind Major/Minor:
- **Minor**: backward-compatible (neue optionale Felder, gelockerte Constraints) — `version` springt von `1.2` auf `1.3`. Bestehende Caller bekommen weiter `1.3`-Output, das ist subset-kompatibel.
- **Major**: breaking — neuer Schema-Name (`user-action-record-v2`). Alte Schemas bleiben in der Registry. Auto-Migration alter Outputs ist v2 (siehe §8).

---

## 7. Recipe- und Tool-Integration

`structure` ist **kein eigenes Recipe** — Tools sind Bausteine in Recipes, nicht eigenständige Konfigurationen.

### 7.1 Tool-Pool-Aufnahme

Jedes Recipe, das `structure` braucht, listet es im `allowedToolsAdd`:

```yaml
- name: arthur
  engine: arthur
  allowedToolsAdd: [structure, ...]
  promptPrefix: |
    ... You can use the `structure` tool to convert user input into
    structured records. Available named schemas: user-action-record,
    insight-record, ...
```

Ob das Tool Default für eine Engine ist, entscheidet die Engine-Allowed-Tool-Whitelist (siehe [think-engines §2](think-engines.md)).

### 7.2 Eigene Modell-Konfiguration

Der Service hat zwei Modell-Touchpoints, beide über Settings/Aliase steuerbar (siehe [llm-resource-management §3a](llm-resource-management.md)):

| Setting | Default | Zweck |
|---|---|---|
| `structure.model` | `default:fast` | Content-Stage |
| `structure.schemaBuilderModel` | `default:fast` | Schema-Builder-Stage (`text`-Mode) |
| `structure.confidenceThreshold` | `0.8` | Cutoff für `need-more-input` aus dem Builder |
| `structure.requireProviderStrictOutput` | `true` | Disable nur für Modelle, die das nicht können |

Settings folgen der Standard-Cascade Tenant → Project → Session.

---

## 8. Was NICHT in v1

- **Cross-field-Constraints aus Manual-Text durchsetzen.** Wenn das Manual sagt „wenn `status=failure`, muss `errorMessage` gesetzt sein", übersetzt das Tool das **nicht** automatisch in Schema-`if/then`-Klauseln. Solche Constraints gehören ins Schema selbst.
- **Schema-Inferenz aus Beispielen.** Mode `text` ist beschreibungsbasiert. „Hier sind drei JSON-Beispiele, gib mir das Schema" ist v2.
- **Streaming-Output.** JSON wird atomar geliefert.
- **Multi-Record-Aggregation.** Ein Aufruf → ein JSON-Objekt. Listen → Caller chunkt.
- **Auto-Retry mit anderem Modell.** Wenn `default:fast` versagt, wird **nicht** automatisch auf `default:analyze` eskaliert — der Caller entscheidet (z.B. zweiter Tool-Call mit anderem `model`-Override).
- **Schema-Versions-Migration.** Wenn ein Schema in der Registry ein Major-Bump bekommt, müssen Caller den neuen Namen explizit referenzieren. Auto-Migration alter Outputs ist v2.
- **Long-Running-Variante als Engine.** Wenn ein Use-Case kommt, der Background-Verarbeitung mit Activity-Log braucht (z.B. „strukturiere mir 10.000 Inbox-Items batchweise"), dann ist das ein eigener Engine-Wrapper — nicht dieses Tool.

---

## 9. Offene Punkte

1. **Meta-Schema für die `text`-Builder-Stage.** Wir brauchen ein JSON-Schema, das gültiges JSON Schema Draft 2020-12 beschreibt, um den Builder-Output strikt zu erzwingen. Ein vereinfachtes Subset reicht (object/array/string/number/integer/boolean + enum/pattern/range/required/additionalProperties). Vollständiges Meta-Schema wäre zu reichhaltig für zuverlässige LLM-Generierung. First-Iteration in `vance-brain/src/main/resources/schemas/_meta-schema.json`.
2. **Manual-Größenlimit & Prompt-Caching.** Wenn das Manual lang wird (Domain-Definition über mehrere Seiten), bläht es jeden Content-Stage-Call auf. Anthropic-Prompt-Caching für den System-Prompt-Block ist nötig — Cache-Key über Schema-Name+Version.
3. **Confidence-Threshold der Builder-Stage.** Default `0.8` ist gewählt, nicht gemessen. Sollte nach erstem Einsatz justiert werden.
4. **Schema-Registry-Editor in der Web-UI.** Aktuell nur File/Mongo-Direct-Edit. Editor unter `vance-face` möglich, aber nicht v1.
5. **Beobachtbarkeit.** Loop-Counter, durchschnittliche Iterations-Zahl, häufigste Reason-Categories pro Schema-Name — gehört in den Insights-Editor (siehe [knowledge-graph](knowledge-graph.md)).
6. **Provider-Capability-Detection.** Statt hardgekodet anzunehmen „OpenAI strict kann kein `pattern`", sollte die langchain4j-Adapter-Schicht ein Capability-Bitset pro Provider/Model exponieren, damit das Tool beim Schema-Forwarding automatisch die nicht unterstützten Constraints aus dem Provider-Schema entfernen kann (für Stufe 2 bleiben sie aktiv).
7. **Idempotency.** Zwei Calls mit identischem `prompt` + `schema` sollten dasselbe `data` liefern (modulo LLM-Stochastik). Caching der Content-Stage analog zur Builder-Stage ist erwogen, aber semantisch heikler — der Prompt enthält oft dynamische Daten, die auch bei kleinem Wording-Unterschied anders strukturiert werden sollen. Erstmal kein Cache auf der Content-Stage.

---

## 10. Bezug zu anderen Specs

- [server-tools.md](server-tools.md) — `structure` ist ein Built-in Server-Tool (Spring-Bean, code-only).
- [structured-engine-output.md](structured-engine-output.md) — `respond`-Konvention; `structure` darf nicht im selben Turn wie `respond` gerufen werden.
- [recipes.md](recipes.md) — Tool-Pool-Aufnahme via `allowedToolsAdd`.
- [llm-resource-management §3a](llm-resource-management.md) — Model-Aliase, Prompt-Caching, Per-Call-Client-Instanziierung.
- [knowledge-graph.md](knowledge-graph.md) — Insight-Records sind ein typischer Konsument; Caller schreibt das `data` selbst in den KG.
- [user-interaction.md](user-interaction.md) — wenn der Caller das `data` in die User-Inbox stellen will, ist das seine Entscheidung; das Tool selbst liefert nur das JSON.
- [mcp-tool-routing.md](mcp-tool-routing.md) — Abgrenzung zu Client-Tools; `structure` ist server-side, kein Client-Routing.
