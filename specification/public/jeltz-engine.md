# Vancetope — Jeltz Think Engine

> **Jeltz** ist die strukturierte Single-Shot-Engine des Vancetope-Engine-Sets — der Vogon-Constructor-Captain, der nichts ohne Formular tut. Sie nimmt eine Frage und ein JSON-Schema entgegen, ruft ein LLM, prüft die Antwort gegen das Schema und liefert das geprüfte JSON als Result. Bei Schema-Verstößen retried sie bis zu einer konfigurierbaren Obergrenze und gibt sonst einen strukturierten Fehler zurück.
>
> Siehe auch: [ford-engine](ford-engine.md) (Single-LLM-Vorbild), [marvin-engine](marvin-engine.md) (nutzt heute eine Prompt-basierte Variante des Patterns), [think-engines](think-engines.md) (Registry, Lifecycle), [recipes](recipes.md)

---

## 1. Zweck

Jeltz beantwortet eine **einzelne** Frage mit einem **schema-validierten** JSON-Objekt. Ein Spawn = eine Frage = ein Result, dann terminal `done`. Damit deckt sie einen Use-Case ab, den heute weder Ford noch Marvin sauber bedienen:

- **Caller braucht maschinenlesbare Struktur**: ein Tool oder eine Orchestrator-Engine möchte aus einer LLM-Antwort eine Liste, ein Record, ein Decision-Object herausziehen — ohne Free-Text-Parsing.
- **Caller liefert das Schema zur Laufzeit**: das Zielformat ist nicht Recipe-fix, sondern vom konkreten Aufrufkontext bestimmt (z.B. „erstelle 5 Kapitel" → Schema mit `chapters[]`, „extrahiere User-Action" → Schema mit `userId/action/timestamp`).

Marvin's `marvin-worker` löst einen verwandten Fall (strukturierte Worker-Antwort innerhalb eines Task-Trees), aber mit **fixem** Schema im System-Prompt und ohne native Provider-Response-Format-Nutzung. Jeltz ist die Generalisierung: dynamisches Schema + nativer Structured-Output-Pfad + harter Validator-Loop.

---

## 2. Was Jeltz NICHT kann (bewusst)

- **Keine Chat-Konversation.** Kein Multi-Turn-Dialog mit dem User. Result kommt zurück, Process ist `done`. Für Dialog gibt es Ford/Arthur.
- **Keine Orchestrierung.** Jeltz startet keine Sub-Processes, baut keinen Task-Baum.
- **Kein freier Tool-Loop.** Default ist „kein Tool", weil das Ziel strukturierte Synthese ist, nicht Recherche. Recipes können Tools aktivieren (z.B. `web_search` für „fasse Top-N-Suchresultate als JSON zusammen"), aber das ist die Ausnahme, nicht der Default.
- **Keine User-Interaktion.** Kein Inbox-Item, kein `awaiting_user_input`. Jeltz ist auto-terminal — entweder Schema-konformes Result oder Schema-Fehler.

---

## 3. Caller-Kontrakt

### 3.1. Spawn-Params

Caller spawnt Jeltz über `process_spawn` / `process_create_delegate` mit Recipe `jeltz`. Die operativen Eingaben kommen als **Process-Params**:

| Param | Typ | Pflicht | Beschreibung |
|-------|-----|---------|--------------|
| `prompt` | String | ja | Die User-facing Frage / Anweisung. Wird als einzige `UserChatInput` in den LLM-Call gehängt. |
| `schema` | Object | ja | JSON Schema (Draft 2020-12 Subset, siehe §6) der erwarteten Antwortstruktur. Top-Level muss ein Object-Schema sein. |
| `maxAttempts` | Integer | nein (Default 3) | Maximale Anzahl LLM-Aufrufe inkl. Korrektur-Retries. |
| `model` | String | nein | Modell-Alias-Override (z.B. `default:fast`). Sonst Recipe-Default. |

Initial-Steer ist **leer** — Jeltz zieht alles aus `context.params()`. Eine initiale `UserChatInput` wird vom Engine-Code synthetisiert (aus `prompt`), sodass die LLM-Conversation natürlich aussieht (System + User + Assistant).

### 3.2. Result-Format

Jeltz schreibt das finale Result als **einzelne `ChatMessage.assistant`** mit strukturiertem Body. Der Body ist immer ein JSON-Object mit folgendem Wrapper:

```json
{
  "success": true,
  "attempts": 2,
  "data": { /* schema-konforme Payload, vom Caller-Schema bestimmt */ }
}
```

Im Fehlerfall:

```json
{
  "success": false,
  "attempts": 3,
  "error": "schema_violation" | "llm_error" | "max_attempts_exceeded",
  "message": "Required field 'timestamp' missing in details object",
  "lastInvalid": { /* letzte, schema-verletzende LLM-Antwort */ }
}
```

`success` und `attempts` sind Pflichtfelder im Wrapper. `data` nur bei Erfolg, `error`/`message`/`lastInvalid` nur bei Misserfolg. Der Wrapper steht **außerhalb** des Caller-Schemas — Caller-Schema beschreibt nur den Inhalt von `data`.

### 3.3. Wie der Caller das Result einsammelt

Da Jeltz `asyncSteer = false` ist, kann der Caller (eine andere Engine via `process_create_delegate`) den Result-Wrapper direkt aus dem Steer-Reply lesen — der Tool-Result enthält die `newMessages` des Sub-Processes. Bei rein client-seitigen Aufrufen (z.B. später ein `jeltz_query`-Tool, das einen Sub-Process spawnt) liest der Tool-Handler die letzte Chat-Message des Processes nach Status-Übergang `done`.

---

## 4. Was Jeltz kann

Ein Lane-Turn macht exakt das:

1. `context.drainPending()` — wirft alles weg außer der ersten synthetischen `UserChatInput` (alle weiteren Inputs nach Spawn sind Programming-Errors → Warning + verworfen).
2. `prompt` + `schema` aus `context.params()` lesen. Fail-fast wenn fehlend.
3. Schema kompilieren: `JsonSchemaLight.compile(schema)` (Validator) und `Lc4jSchema.toObjectSchema(schema)` (langchain4j-Tree).
4. System-Prompt aus Recipe rendern (Pebble-Template, mit `{{ schema_json }}` als verfügbarer Variable für inline-Beispiele falls gewünscht).
5. Validator-Loop, max `maxAttempts` Durchläufe:
   1. LLM-Call mit `ResponseFormat = JsonSchema(<langchain4j-tree>)` falls Provider das unterstützt; sonst Fallback auf Prompt-Forcing (Schema im System-Prompt + Plain-Text-Mode).
   2. Antwort parsen als JSON.
   3. Validieren gegen `JsonSchemaLight`.
   4. Bei Erfolg → Result-Wrapper mit `success: true, attempts: N, data: <parsed>` → Chat-append → `closeProcess(DONE)` → return.
   5. Bei Fehler → Korrektur-Message als `system` an Conversation hängen (mit konkreten Validator-Errors), continue.
6. Wenn die Schleife durchläuft ohne Erfolg → Result-Wrapper mit `success: false, error: "max_attempts_exceeded"` → Chat-append → `closeProcess(DONE)`.

Streaming: während der LLM-Calls werden Token-Chunks per `context.events().publish(CHAT_MESSAGE_STREAM_CHUNK, ...)` rausgeschickt — primär für Debugging-Visibility, da der Caller eh erst das finale Result interessiert.

---

## 5. Lifecycle-Verhalten

| Methode | Verhalten |
|---------|-----------|
| `start(process, ctx)` | Validiert `params.prompt` und `params.schema` (Pflicht, Form). Bei Fehlern: Result-Wrapper mit `error: "invalid_params"` schreiben, `closeProcess(DONE)`. Bei OK: führt den Validator-Loop direkt aus und schließt am Ende mit `closeProcess(DONE)`. |
| `resume(process, ctx)` | Bei bereits geschlossenem Process: no-op. Sonst: behandelt wie `start` — der Loop ist idempotent gegen Neueinstieg, weil er nur die ursprünglichen Params braucht. |
| `suspend(process, ctx)` | Keine Aufräumarbeit. Chat-History persistent. Status → `SUSPENDED`. |
| `steer(process, ctx, msg)` | Externe `SteerMessage` nach Spawn ist ein Programming-Error → Warning, verworfen. Jeltz ist nicht steerbar. |
| `stop(process, ctx)` | `closeProcess(STOPPED)`. Result-Wrapper mit `error: "stopped"` schreiben falls noch kein finales Result vorliegt. |

Status-Verlauf real: `INIT` → `RUNNING` → `CLOSED` (mit `CloseReason.DONE` im Normalfall, `STOPPED` bei `stop()`). Jeltz erreicht **immer** den terminalen `CLOSED`-Status — entweder mit Erfolgs- oder Fehler-Wrapper im finalen Assistant-Message. Anders als Ford/Arthur, die nie schließen.

`asyncSteer = false` — Caller wartet synchron, kriegt das Result als `newMessages` zurück.

---

## 6. Schema-Format

**Wire-Format:** JSON Schema (Draft 2020-12 Subset). Industriestandard, vom Caller mitgelieferte Schemas sind direkt kompatibel mit externen Tools (OpenAPI-Schemas, langchain4j, OpenAI Structured Outputs, Anthropic Tool-Schemas).

**Unterstützte Konstrukte (deckt sich mit `Lc4jSchema`/`JsonSchemaLight`):**

- Primitive: `string`, `integer`, `number`, `boolean`
- Container: `object` (mit `properties` + `required`), `array` (mit `items`)
- Constraints: `description`, `enum` (für String-Enums), `pattern` (Regex), `format` (z.B. `date-time` — Validator-Hint, kein hartes Gate)
- Verschachtelung beliebig tief

**Bewusst nicht im v1-Scope:**

- `oneOf` / `anyOf` / `allOf` — kann später, braucht eigene Validator-Logik in `JsonSchemaLight`.
- `$ref` / `$defs` — vermeidet rekursive Schemas. Caller muss flach senden.
- Numerische Constraints (`minimum`, `maximum`, `multipleOf`). Wenn nötig: per `description` + Prompt.

Schema-Validation passiert beim Spawn (fail-fast) und bei jedem LLM-Reply. Compile-Errors im Schema werden im Result-Wrapper als `error: "invalid_schema"` mit konkretem Validator-Output gemeldet.

### 6.1. Prompt-Forcing in v1, native ResponseFormat als v2

**v1 (initial):** Jeltz läuft im Prompt-Forcing-Mode — das Schema landet als formatiertes JSON im System-Prompt, zusammen mit der Anweisung „antworte ausschließlich mit JSON ohne Markdown-Fences". Der Validator-Loop fängt Abweichungen ab. Vorteil: funktioniert auf allen Providern identisch, kein Capability-Branch, gleiche Mechanik wie `marvin-worker` heute. Nachteil: ein Schema-Verstoß kostet einen weiteren LLM-Roundtrip.

**v2 (geplant):** native `ResponseFormat = JsonSchema(...)`-Unterstützung für Provider, die's können (OpenAI: `response_format`-Feld; Anthropic: über Tool-Schema). Der Provider stellt dann **garantiert** Schema-konformes JSON zu — der Validator-Loop bleibt als Sicherheitsnetz. Erkennung über die `ai-models.yaml`-Capability-Liste (Field `capabilities.structured_output`).

Der v1 → v2 Übergang ist additiv: Provider mit `structured_output: true` nehmen den nativen Pfad, alle anderen bleiben im Prompt-Forcing-Mode. Der Validator-Loop bleibt in beiden Varianten unverändert.

---

## 7. Recipe-Konvention

Recipe `jeltz` lebt unter `vance-brain/src/main/resources/vance-defaults/recipes/jeltz.yaml`:

```yaml
description: |
  Single-shot structured-query engine. Caller provides a prompt
  and a JSON schema; Jeltz returns one schema-validated JSON
  object as result.
engine: jeltz
params:
  model: default:fast
  maxAttempts: 3
  validation: false   # Jeltz brings its own validator, no generic one
promptPrefix: |
  You are Jeltz. You answer one question with one JSON object
  that conforms to the schema below.

  ## Schema

  {{ schema_json | raw }}

  ## Rules

  - Output a single JSON object that matches the schema exactly.
  - No commentary, no markdown fences, no prose around the JSON.
  - All required fields must be present and well-typed.
  - String fields with a `pattern` must match the regex.
  - String fields with `enum` must use one of the listed values.
  - If you cannot answer with valid data, return a JSON object
    that is still schema-conformant (e.g. empty arrays, the most
    appropriate enum value) rather than commentary.
tags:
  - structured
  - engine-default
```

Pebble-Variablen verfügbar im Render-Kontext: `schema_json` (formatiertes JSON-Schema), `prompt`, sowie die Standard-Variablen aus `recipes.md` §5 (`tier`, `model`, `provider`, `mode`, …).

Override-Cascade läuft wie üblich (Project → `_tenant` Tenant → Bundled). Tenants können `maxAttempts` heraufsetzen oder eigene `promptPrefix`-Varianten hinterlegen, ohne den Engine-Code anzufassen.

---

## 8. Einsatzformen

**Als Sub-Worker aus Engine:** Arthur, Marvin, Vogon, Zaphod können Jeltz spawnen, wenn ein Workflow-Schritt eine strukturierte Zwischenantwort braucht. Beispiel: Vogon-Phase „Anforderungen extrahieren" spawnt Jeltz mit einem `requirements[]`-Schema; das Result wird in den nächsten Phase-Input gemappt.

**Als Tool-Backend:** ein späteres Built-in-Tool `structured_query(prompt, schema)` kann intern einen Jeltz-Subprocess spawnen und das Result-Wrapper-`data`-Feld zurückgeben. Damit haben auch freie LLM-Loops (Ford, Arthur) eine saubere Brücke zu strukturierten Outputs ohne die Engine-Auswahl auf den User durchzuschlagen.

**Als Top-Level-Session:** technisch möglich (Session.create mit Recipe `jeltz`), praktisch ohne Mehrwert — die User-UX einer Single-Shot-JSON-Engine ist unbedienbar im Chat. Wird nicht aktiv unterstützt, aber auch nicht hart blockiert.

---

## 9. Was diese Spec **nicht** löst

- **Cost-Bound für lange Validator-Loops.** Default `maxAttempts: 3` ist eine Heuristik. Quota-Verbrauch pro Jeltz-Call sollte beim LLM-Resource-Management mit eingerechnet werden (siehe `llm-resource-management.md`).
- **Streaming-API für Caller.** Caller bekommt das Result als Ganzes — kein partielles Schema-Result während des Loops. Kann später nachgezogen werden, falls UI das fordert.
- **Mehrere Schemas in einem Call (Union-Style).** Wenn nötig: Caller spawnt mehrere Jeltz-Subprocesse parallel, oder formuliert ein Wrapper-Schema mit `outcome`-Discriminator.
- **Schema-Output-Caching.** Identisches Schema + identischer Prompt könnten gecacht werden (Hash-basiert). Nicht im v1-Scope.

---

## 10. Bezug zu anderen Specs

- [ford-engine](ford-engine.md) — strukturell verwandt (Single-LLM-Engine, keine Orchestrierung), aber Ford ist chat-orientiert und Free-Text. Jeltz ersetzt Ford nicht.
- [marvin-engine](marvin-engine.md) — `marvin-worker`-Recipe ist heute eine Prompt-only-Variante des Jeltz-Patterns. Mittelfristig könnte Marvin's WORKER-Knoten Jeltz-basiert laufen (mit Marvin's Outcome-Schema als Caller-Schema).
- [structured-engine-output](structured-engine-output.md) — `respond`-Tool ist orthogonal: regelt das *Ende* eines Chat-Turns. Jeltz hat kein `respond` (kein Chat).
- [recipes](recipes.md) — Recipe-Mechanik, Pebble-Templating, Cascade.
- [think-engines](think-engines.md) — Engine-Registry, Lifecycle, Status-Modell. Jeltz's terminale `done`-Transition ist regulär (anders als Ford/Arthur, die nie `done` erreichen).
