# Vancetope — Agrajag (Tool-Health-Diagnose-Engine)

> Agrajag prüft Tools, klassifiziert ihre Fehler, schreibt den Health-State. Im Adams-Universum ist Agrajag der eine Hälfte des Diagnose-Duos „Agrajag & Frankie"; in Vancetope ist es die erste **Service-Engine** (siehe [think-engines §7b](think-engines.md)) — eine Engine, die nicht im User-Chat lebt, sondern als systemgetriebener Spezialist asynchron arbeitet.
>
> Diese Spec definiert die **Diagnose-Logik**. Das State-Modell, auf dem Agrajag schreibt, liegt in [tool-availability](tool-availability.md). Das Service-Engine-Pattern, das Agrajag stellvertretend für künftige Verwandte (Frankie, Prak, Agrajag) konkretisiert, liegt in [think-engines §7b](think-engines.md).

---

## 1. Auftrag

Wenn ein Tool-Call schiefgeht, ist nicht immer klar warum. Manche Fehler sind eindeutig:

- Foot-WebSocket disconnected → `client_*` ist offensichtlich weg.
- MCP-Connection-Close-Frame → das eine MCP-Tool ist weg.
- Tool nicht in der Registry → echtes „Unknown".

Andere sind mehrdeutig:

- Ein Tool antwortet mit `500 Internal Server Error` — Server-Bug? Daten-Problem? Auth abgelaufen?
- Sporadische Timeouts — Netzwerk-Glitch? Rate-Limit? Server hängt?
- Schema-Violation in der Antwort — Server-Update? Falscher Input? Übergangs-State?

Agrajag ist der Spezialist für **mehrdeutige technische Symptome**. Drei Fragen, die Agrajag beantwortet:

1. Ist das Tool wirklich kaputt — oder ist es ein User-spezifisches Problem?
2. Wenn kaputt: wie lange voraussichtlich (kurzer Glitch, längerer Outage, dauerhaft)?
3. Kann der User selbst etwas tun (Token erneuern, anderen Account, Permissions klären)?

Agrajag schreibt seine Antworten ins Tool-Health-Document (siehe [tool-availability §5](tool-availability.md)) und ggf. ein Inbox-Item an den User.

---

## 2. Was Agrajag nicht ist

- **Kein Repair-Tool.** Agrajag diagnostiziert, repariert aber nicht (kein MCP-Reconnect-Trigger, kein Token-Refresh). Reparatur ist Frankies Job in einer späteren Iteration.
- **Kein Health-Cron.** Agrajag prüft nicht periodisch von selbst. Diagnose wird durch konkrete Tool-Fehler oder explizite User-Anfragen ausgelöst.
- **Kein Tool-Inventar-Tracker.** Welche Tools im Projekt verfügbar sind, weiß die Tool-Registry. Agrajag arbeitet *auf* dieser Liste.
- **Keine Permission-Diagnose im klassischen Sinn.** Permissions sind Konfigurationsfragen, kein Health-Issue — Agrajag erkennt sie (`USER_PERMISSION`-Klassifikation), setzt einen Cooldown, schreibt aber **keinen** Health-Doc-Status.

---

## 3. Zwei Schichten

Agrajag bricht in zwei klar getrennte Komponenten mit unterschiedlichen Kosten:

```
                         Tool-Call wirft Exception
                                    ↓
                          ┌─────────────────────┐
                          │   AgrajagChecker       │   sync, kein LLM
                          │   (Java, im         │   Pattern-Matching
                          │   ToolDispatcher)   │   Cooldown-Check
                          └──────────┬──────────┘
                                     │
              ┌──────────────────────┼──────────────────────┐
              │                      │                      │
       klar binär           klar nicht-Health        mehrdeutig
              │                      │                      │
   Direct Health-Doc       Reflect an LLM,        Enqueue in
       (System-Pfad)        Cooldown setzen,      Agrajag-Queue
                           kein Spawn                       │
                                                            ↓
                                                  ┌──────────────────┐
                                                  │   AgrajagEngine     │   async, LLM
                                                  │   spawn-per-task │   Probe + Diagnose
                                                  └────────┬─────────┘
                                                           ↓
                                              Health-Doc + Cooldown
                                              + ggf. Inbox-Item
```

Schicht 1 (Checker) macht 80–90 % der Arbeit, kostenlos. Schicht 2 (Engine) ist der teure LLM-Spezialist für den schwierigen Rest.

---

## 4. AgrajagChecker (sync)

Sitzt im Fehlerpfad des `ToolDispatcher`. Reine Java-Logik, kein LLM-Call, läuft auf der Lane des aufrufenden Engine-Turns.

### 4.1 Entscheidungsbaum

```
ToolDispatcher.invoke(...) wirft Exception
    ↓
AgrajagChecker.handle(toolName, callerUserId, callerSessionId, exception, response)
    ↓
1. errorSignature = computeSignature(exception, response)
   — typisch: "http-403", "http-5xx", "timeout-30s", "connect-refused",
              "schema-violation", "auth-expired-marker"

2. classification = classifyByPattern(errorSignature, exception, response)
   — eine der ToolHealthClassifications, oder UNCLEAR

3. cooldown = lookupCooldown(toolName, scope, callerUserId, errorSignature)

4. switch:
   - cooldown aktiv:
       → return original error to LLM, kein Spawn
   - classification ∈ {TECHNICALLY_BROKEN binär-erkennbar wie BACKEND_UNREACHABLE}:
       → ToolHealthService.markUnavailable(...) direct
       → setCooldown(..., default für Klasse)
       → return typed error to LLM
   - classification ∈ {USER_PERMISSION, USER_INPUT}:
       → setCooldown(..., default für Klasse)
       → return typed error to LLM, KEIN Health-Doc-Update
   - classification == UNCLEAR:
       → enqueue Agrajag-Auftrag (Coalescing-Key beachten)
       → setCooldown(..., kurzer Default ~30s)
       → return original error to LLM mit Hinweis "diagnosis pending"
```

### 4.2 Pattern-Regeln — Document-Cascade

Die Klassifikations-Regeln des Checkers sind **kein hartcodierter Java-Switch**, sondern liegen als YAML im Vancetope-Document-System und werden über die normale Tenant→Project-Cascade gemerged. Damit kann ein Tenant-Admin Regeln anpassen ohne Brain-Code zu fassen, und projekt-spezifische Eigenheiten (z.B. „in diesem Projekt liefert das Tool X seinen Auth-Fehler als 200 mit JSON-Marker") können lokal überschrieben werden.

**Pfade in der Cascade** (erstes Treffer gewinnt — Standard-Vancetope-Cascade analog [recipes §3](recipes.md)):

```
<project>/_vance/agrajag/error-patterns.yaml         Projekt-spezifisch (selten)
   ↓
_vance/agrajag/error-patterns.yaml                   Tenant-weit (Standard-Override-Punkt)
   ↓
classpath:vance-defaults/agrajag/error-patterns.yaml Bundled, mit Vancetope ausgeliefert
```

**Format:**

```yaml
# Erste-Treffer-gewinnt — die Reihenfolge ist semantisch.
patterns:
  - id: http-401-expired-token
    match:
      httpStatus: 401
      bodyContains: ["expired_token", "token_expired"]
    signature: http-401-expired
    classification: USER_SPECIFIC_TECHNICAL
    cooldown: PT24H
    locked: true                              # darf von Auto-Pflege nicht angefasst werden
    note: "Refresh-Token-Pfad ist tool-spezifisch; manueller User-Hint."

  - id: http-403
    match: { httpStatus: 403 }
    signature: http-403
    classification: USER_PERMISSION
    cooldown: PT24H
    locked: true

  - id: http-429
    match: { httpStatus: 429 }
    signature: http-429
    classification: INTERMITTENT
    cooldown: header:retry-after              # Spezial-Wert: aus Response-Header lesen

  - id: connect-refused
    match:
      exceptionType: ["java.net.ConnectException", "java.net.UnknownHostException"]
    signature: connect-refused
    classification: TECHNICALLY_BROKEN
    healthAction: markUnavailable             # direkt Health-Doc schreiben, nicht queue
    cooldown: PT5M
    locked: true

  - id: http-5xx
    match: { httpStatusRange: [500, 599] }
    signature: http-5xx
    classification: UNCLEAR                   # → Queue an AgrajagEngine

  - id: socket-timeout
    match: { exceptionType: ["java.net.SocketTimeoutException"] }
    signature: timeout
    classification: UNCLEAR

  # Fallback — wenn nichts passt
  - id: fallback
    match: {}
    signature: unclassified
    classification: UNCLEAR
    locked: true
```

**Feld-Semantik:**

| Feld | Pflicht | Bedeutung |
|---|---|---|
| `id` | ja | Stabiler Bezeichner. Eindeutig in der Datei. Wird beim Cascade-Merge als Schlüssel verwendet (eine `id` in einem höheren Layer ersetzt den Eintrag aus tieferem Layer mit gleicher `id` komplett — kein Feld-Merge). |
| `match` | ja | Selektor. Mehrere Felder = AND. Erlaubt: `httpStatus`, `httpStatusRange`, `exceptionType` (Array, OR), `bodyContains` (Array, OR substring-match), `errorCode` (Tool-Result-JSON `error.code`). Leeres Objekt `{}` = Fallback. |
| `signature` | ja | Stable String für Cooldown-Key. Sollte kurz und sprechend sein. |
| `classification` | ja | Eine von `ToolHealthClassification` plus `UNCLEAR` (= an AgrajagEngine eskalieren). |
| `cooldown` | nein | Duration ISO-8601 oder Spezial-Wert `header:<name>`. Default je nach Klassifikation (siehe [tool-availability §6](tool-availability.md)). |
| `healthAction` | nein | `none` (Default), `markUnavailable`, `markDegraded`. Bei `markUnavailable`/`markDegraded` schreibt der Checker direkt ins Health-Doc, ohne Queue-Hop. |
| `locked` | nein | Default `false`. Bei `true` wird die Regel von künftigem Auto-Pflege-Mechanismus nicht angefasst. Admins können sie weiterhin manuell editieren — `locked` ist eine Marke, kein ACL. Siehe „Lerning" unten. |
| `note` | nein | Audit-Kommentar, wird beim Match optional ins Health-Doc-`note`-Feld kopiert. |

**Cascade-Merge:** beim Brain-Boot (oder bei Setting-Change-Hot-Reload) wird die effektive Pattern-Liste pro `(tenantId, projectId)` zusammengesetzt:

1. Bundled-Patterns als Basis.
2. Tenant-Layer ersetzt Bundled-Einträge mit gleicher `id` und hängt neue Einträge **vor** dem Bundled-Fallback an.
3. Project-Layer macht dasselbe gegen die Tenant-Stufe.

Die finale Reihenfolge entscheidet, welche Regel zuerst matcht. Neue Tenant-Regeln können vor Bundled-Regeln priorisiert werden, indem sie eine bekannte `id` ersetzen — oder zusätzliche Regeln werden mit eigener `id` direkt vor der `fallback`-Regel eingehängt.

**„Locked"-Konzept:** im jetzigen Stand (kein Auto-Lerning) ist `locked` reine Dokumentation. Sobald wir später eine Lerning-Schicht bauen (Agrajag beobachtet, dass eine bestimmte 5xx-Variante 20 Mal in Folge als `TECHNICALLY_BROKEN` klassifiziert wurde → schlägt automatisch eine neue Pattern-Regel vor / passt eine bestehende an), respektiert sie das Flag: eine Regel mit `locked: true` wird vom Auto-Pflege weder geändert noch entfernt. Tenant-Admins setzen `locked` auf Regeln, deren Klassifikation sie für endgültig halten — auch dann, wenn die Praxis-Daten anderes nahelegen.

**Default-Patterns (Bundled)** — die folgende Liste ist die mit Vancetope ausgelieferte Erstausstattung. Sie spiegelt sich 1:1 in `classpath:vance-defaults/agrajag/error-patterns.yaml`:

| `id` | Match | `signature` | `classification` | `cooldown` | `locked` |
|---|---|---|---|---|---|
| `http-401-expired-token` | HTTP 401 + body marker | `http-401-expired` | `USER_SPECIFIC_TECHNICAL` | 24 h | ✓ |
| `http-401-generic` | HTTP 401 (kein Marker) | `http-401` | `UNCLEAR` | — | — |
| `http-403` | HTTP 403 | `http-403` | `USER_PERMISSION` | 24 h | ✓ |
| `http-404-endpoint` | HTTP 404 (Tool-Endpoint selbst) | `http-404` | `UNCLEAR` | — | — |
| `http-429` | HTTP 429 | `http-429` | `INTERMITTENT` | `header:retry-after` | ✓ |
| `http-5xx` | HTTP 500-599 | `http-5xx` | `UNCLEAR` | — | — |
| `socket-timeout` | `SocketTimeoutException` | `timeout` | `UNCLEAR` | — | — |
| `connect-refused` | `ConnectException` / `UnknownHostException` | `connect-refused` | `TECHNICALLY_BROKEN` (`healthAction: markUnavailable`) | 5 min | ✓ |
| `schema-violation` | Tool-Result-Schema fehlerhaft | `schema-violation` | `UNCLEAR` | — | — |
| `manual-read-not-found` | `ToolException` + body `"Manual not found"` | `manual-not-found` | `USER_INPUT` | 5 min (default) | ✓ |
| `tool-exception-generic` | `ToolException` ohne weitere Info | `tool-exception` | `UNCLEAR` | — | — |
| `fallback` | leeres `match: {}` | `unclassified` | `UNCLEAR` | — | ✓ |

**Prinzip — User-Input-Fehler dürfen die Tool-Health nicht degradieren.** Das `manual-read-not-found`-Pattern ist die kanonische Implementierung der Regel: ein `ToolException("Manual not found: '<name>'")` entsteht, wenn das LLM `manual_read` mit einem Namen aufruft, der weder im Projekt, noch im Tenant-`_vance`, noch im Bundled-Classpath existiert — typisch wenn ein Addon-Manual wie `doc-kind-calendar` referenziert ist, aber das Addon nicht installiert wurde. Das ist kein Tool-Versagen sondern eine **falsche Eingabe vom Model**.

Ohne den expliziten Pattern würde der generische `tool-exception-generic` greifen → `UNCLEAR` → Diagnose-Worker spawnt → Worker führt `tool_probe_as_system(tool='manual_read')` ohne `name`-Parameter aus → Probe wirft *"'name' is required"* → Health-Doc geht auf `TECHNICALLY_BROKEN → DOWN` → `manual_read` ist für die restliche Session/Projekt unbenutzbar. Verhindert wird das, weil `USER_INPUT` weder Diagnose spawnt noch das Health-Doc anfasst — das Modell sieht den Fehler verbatim und kann unmittelbar mit einem korrigierten Namen retryen.

**Wann eine neue `*-not-found`-Regel sinnvoll ist:** wenn ein bestehender Tool eine "USER hat etwas Existierendes vorausgesetzt"-Fehlermeldung wirft (typisch `scratchpad_get`, `doc_read`, `recipe_describe`, …), und der Tool ansonsten technisch verfügbar ist. Pattern: `bodyContains: ["…not found"]` + `classification: USER_INPUT` + `signature: <tool>-not-found`. Generisches `"not found"` als Match-Substring würde alle Konvergenz-Fehler einsammeln — daher pro Tool eine eigene Regel mit der exakten Fehlermeldung des Tools.

**Nicht über die Pattern-Tabelle, sondern als System-Event** (siehe §9):
- Foot-Disconnect → `client_*` auf SESSION-Scope direkt `DOWN`.
- MCP-Connection-Close-Frame → MCP-Tool auf PROJECT-Scope direkt `DOWN`.

Diese Events kommen nicht aus einem fehlgeschlagenen Tool-Call sondern aus der Connection-Schicht und gehen direkt durch `ToolHealthService.markUnavailable(...)`, ohne den Checker zu involvieren.

### 4.3 Was der Checker nicht macht

- Kein LLM-Call.
- Kein Probe-Versuch (kein `tool_probe_as_*`).
- Kein History-Lookup über den Cooldown-Schlüssel hinaus.
- Keine Inbox-Items (das ist Agrajags Job).

---

## 5. AgrajagEngine (async)

Eine Think-Engine wie alle anderen (siehe [think-engines](think-engines.md)), aber mit Service-Topologie und engerem Verhaltens-Rahmen.

### 5.1 Lifecycle

- **Spawn-per-task.** Ein Agrajag-Process pro Auftrag. Kein langlebiges Drain-Loop.
- **Status-Pfad:** `INIT → RUNNING → CLOSED(DONE|STALE)`. Kein `BLOCKED`, kein `PAUSED`, kein `SUSPENDED` (Agrajag fragt nicht zurück, wartet nicht).
- **Typische Dauer:** 1–4 LLM-Turns (Probe-Loop, siehe §5.2). Bei klarer History-Auswertung evtl. ein einziger Turn ohne Probe.
- **Owner:** System-Session pro Projekt (siehe §7). Kein User-Chat sieht den Process direkt.
- **Implementierungsstand:** v0.3.0 — LLM-driven Probe-Loop + deterministischer Apply-Pfad sind implementiert.

### 5.2 Diagnose-Sequenz

Pro Agrajag-Spawn läuft ein **langchain4j-style Tool-Loop**:

1. **Eingangs-Snapshot.** Engine lädt Auftrag (`engineParams.toolName/scope/scopeId/errorSignature/originatingUserId/note`) plus den engsten Health-Doc-Eintrag inkl. History (max die letzten `HISTORY_CONTEXT_LIMIT` Einträge) und aktiven Cooldowns.
2. **Prompt-Aufbau.** System-Prompt erklärt den Output-Vertrag (§5.3) und beschreibt die Probe-Tools. User-Prompt enthält den Eingangs-Snapshot in Markdown — Failure-Block + History-Block + Cooldown-Block.
3. **Tool-Loop.** Chat-Call mit den Probe-Tools als `toolSpecifications`:
   - **LLM ruft Probe-Tool** → Engine führt aus über `ContextToolsApi.invoke`, hängt `ToolExecutionResultMessage` an die Konversation an, ruft erneut.
   - **LLM antwortet ohne Tool-Call** → diese Antwort enthält den strukturierten Output, Schritt 4.
   - **Iteration-Limit** (`maxProbes` aus `engineParams`, default 3, hardcap 6): wenn überschritten und LLM trotzdem Tool-Calls erzeugt, schickt die Engine eine letzte Nachricht „probe-limit reached — summarise now" und holt einen finalen no-tool-Turn ein.
4. **Output parsen.** Aus der finalen Antwort wird der JSON-Block extrahiert (Markdown-Fence oder erstes/letztes `{...}`); der String wird via Jackson zu `Map<String,Object>` deserialisiert. Bei nicht-parseable Output: Fallback DEGRADED + 15 min Recovery + Audit-Note.
5. **Deterministisch anwenden.** Engine ruft je nach `classification`:
   - `TECHNICALLY_BROKEN` / `USER_SPECIFIC_TECHNICAL` → `markUnavailable`
   - `INTERMITTENT` → `markDegraded`
   - `WORKING` → `markAvailable`
   - `USER_PERMISSION` / `USER_INPUT` → **kein Health-Doc-Update** (der Cooldown lag schon beim Checker)
   - `UNCLEAR` → `markDegraded` mit Fallback-Recovery wenn keine ETA geliefert
   - `cooldownAdjustments[]` → eine `setCooldown`-Aufruf pro Eintrag
   - Alle Writes mit Audit-Label `agrajag-engine/<processId>`.

Probe-Tools (§6.1) verifizieren **vor dem Aufruf**, dass das Target-Tool `safety: SAFE_PROBE` ist — Schreiboperationen kommen niemals durch.

### 5.2a Warum LLM keine Health-Write-Tools sieht

`AgrajagEngine.allowedTools()` enthält **nur** `tool_probe_as_user`, `tool_probe_as_system`, `tool_health_read`. Die Schreib-Tools (`tool_health_set_*`, `tool_health_clear_cooldown`) sind im Tool-Manifest aktiv, aber per Engine-Rolle (`tool-health-writer`) für die Engine selbst freigeschaltet — die LLM bekommt sie nicht zu sehen. Begründung: trennt die Verantwortung sauber. LLM diagnostiziert (Output-Schema), Engine handelt deterministisch. Das verhindert „halb-Diagnose" wo die LLM mehrere `set_*`-Tools ruft und dann doch keinen Final-Output liefert.

Die Schreib-Tools bleiben in der Registry für (a) zukünftige Service-Engines (Frankie, Prak) die andere Schreib-Pfade brauchen, (b) Admin-/REST-getriebene manuelle Health-Updates.

### 5.3 Diagnose-Output-Schema

Agrajag produziert strukturierten Output, nicht freien Text. Output wird im Recipe als `outputSchema` durchgesetzt (analog zu Vogon, siehe [structured-engine-output](structured-engine-output.md)):

```json
{
  "classification": "TECHNICALLY_BROKEN",
  "scope": "PROJECT",
  "expectedRecoveryAt": "2026-05-23T15:00Z",
  "humanNote": "MCP gateway returns 502 since 14:00; matches earlier incident on 2026-05-19",
  "userActionHint": null,
  "cooldownAdjustments": [
    {"errorSignature": "http-502", "userId": null, "duration": "PT30M"}
  ]
}
```

- `classification`: aus dem Enum (siehe [tool-availability §3.2](tool-availability.md)).
- `scope`: wo der Status geschrieben wird.
- `expectedRecoveryAt`: optional, kann null sein bei „unknown".
- `humanNote`: für `lastDiagnosis.note` + ggf. Inbox-Item-Text.
- `userActionHint`: nicht-null bei `USER_SPECIFIC_TECHNICAL` — kurzer Klartext für den User („Atlassian-Token in Settings erneuern").
- `cooldownAdjustments`: erlaubt Agrajag, mehrere Cooldowns gleichzeitig zu setzen (z.B. `http-5xx` 30 min, daneben `timeout-30s` 5 min).

**Output-Parsing-Toleranz:** die Engine extrahiert den JSON-Block aus dem Antwort-Text (Markdown-Fence ` ```json … ``` ` oder brace-balanced Slice). `classification` mit unbekanntem Wert fällt auf `UNCLEAR` zurück; `expectedRecoveryAt` mit nicht-parseable Wert wird `null`. Verletzungen führen also nicht zu Re-Prompts, sondern zum Fallback-Verhalten — der Diagnose-Job soll bounded sein.

Strenge Schema-Validierung wie Jeltz/Vogon (`validatePlanChildren` mit Re-Prompt-Hint, siehe [structured-engine-output](structured-engine-output.md) §3) ist hier bewusst nicht angeschraubt — Diagnose-Output ist niemals user-facing und ein 10-min-degradiertes Tool ist akzeptabler als ein hängender Diagnose-Prozess.

---

## 6. Tools

Agrajag hat Zugriff auf eine kleine Menge spezieller Tools, die durch Engine-Rolle gegen andere Engines abgeschirmt sind. Alle tragen `safety: SAFE_PROBE`.

### 6.1 Probe-Tools

```yaml
- name: tool_probe_as_user
  description: |
    Probe a tool as a specific user. Read-only — target tool's invocation
    is forced to a safe-probe mode (read-only call signature only).
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-prober]
  params:
    toolName: string
    userId: string                 # null = system / no credentials
    sampleInput: object            # minimal valid input for the tool
  returns:
    success: boolean
    durationMs: int
    statusCode: int|null           # for HTTP-backed tools
    errorSignature: string|null
    rawResponse: string            # truncated, audit only

- name: tool_probe_as_system
  description: |
    Probe a tool with no user credentials (tenant defaults if available).
    Used to distinguish user-specific from generic-technical issues.
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-prober]
  params:
    toolName: string
    sampleInput: object
  returns: <same as above>
```

`tool_probe_as_user` läuft das Target-Tool über einen speziellen Dispatcher-Pfad an, der die Probe-Identität annimmt (siehe identity-credentials). Schreib-Operationen werden auf Manifest-Ebene blockiert — nur Tools mit `safety: SAFE_PROBE` oder explizitem `read-only-probe-call`-Marker dürfen.

### 6.2 Health-Write-Tools

> **Hinweis:** Die Schreib-Tools sind in der Registry vorhanden und durch die Engine-Rolle `tool-health-writer` abgeschirmt, werden aber von `AgrajagEngine` **nicht** im LLM-Manifest exponiert (siehe §5.2a). Sie sind für (a) zukünftige Service-Engines (Frankie, Prak), (b) Admin- und REST-getriebene Pfade reserviert.


```yaml
- name: tool_health_set_unavailable
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-health-writer]
  params:
    scope: SESSION|USER|PROJECT|TENANT|GLOBAL
    scopeId: string|null
    toolName: string
    classification: enum            # ToolHealthClassification
    expectedRecoveryAt: instant|null
    note: string

- name: tool_health_set_available
  requiresEngineRoles: [tool-health-writer]
  params: {scope, scopeId, toolName, note}

- name: tool_health_set_cooldown
  requiresEngineRoles: [tool-health-writer]
  params:
    scope, scopeId, toolName,
    errorSignature, userId|null,
    duration, classification, note

- name: tool_health_clear_cooldown
  requiresEngineRoles: [tool-health-writer]
  params: {scope, scopeId, toolName, errorSignature, userId|null}
```

In der Praxis wird die Engine fast immer einen Output via Schema produzieren statt diese Tools direkt zu rufen — Engine-Code übersetzt das Schema-Output in die Tool-Calls in einem deterministischen Post-Step (analog Vogons `postActions`).

### 6.3 History-Read-Tool

```yaml
- name: tool_health_read
  description: Read the current health document + history for a tool.
  safety: SAFE_PROBE
  requiresEngineRoles: [tool-health-reader]
  params: {scope, scopeId, toolName}
  returns: <ToolHealthDocument as JSON>
```

Damit kann Agrajag die Historie im Diagnose-Turn lesen — „war vor 5 min schon kaputt" wird konkret.

---

## 7. System-Session und Bootstrap

Agrajag lebt nicht in einer User-Session, sondern in einer **System-Session pro Projekt**:

- Eine Session pro `(tenantId, projectId)` mit `system: true`, `userId: _system`, `displayName: _agrajag`. Analog zum Scheduler-Pattern.
- `_system` (`SessionService.SYSTEM_OWNER`) ist **kein Principal**, sondern der Platzhalter für „kein menschlicher Owner" — `SessionDocument.userId` ist non-null, der Fall braucht also einen Namen. `SessionService.actingUserId(session)` löst ihn (nur zusammen mit `system: true`) auf `null` auf, was der Tool-Pfad als „kein User" liest und auf `SecurityContext.SYSTEM` abbildet; `UserService` verweigert das Anlegen eines Accounts mit diesem Namen. Ohne diese Auflösung liefe Agrajag als User-Subject ohne jeden Grant und jeder Probe-Call würde am Permission-Gate scheitern. System-Sessions mit echtem Owner (Scheduler-`runAs`, Hooks) bleiben davon unberührt und User-Subjects.
- Beim Bootstrap (Brain-Boot oder lazy beim ersten Agrajag-Auftrag) wird die Session erzeugt, falls noch nicht da.
- Die Session ist `system: true` → versteckt in der User-Session-Liste, kein Auto-Title, kein Abandoned-Detection.
- `onIdle: SUSPEND` mit kurzem `idleTimeoutMs` (z.B. 5 min) — eine Agrajag-Session frisst keine Pod-Ressourcen, wenn nichts zu tun ist.

**User-Context-Threading:** auch wenn die Session selbst System-Owner hat, trägt der **Agrajag-Process** den `originatingUserId` aus dem Auftrag. Der `ThinkEngineContext` exponiert diesen als „Identity-für-Tool-Probes" — `tool_probe_as_user` mit `userId=originatingUserId` nutzt dann diese User-Credentials. Wenn die Engine `userId=null` setzt, fällt sie auf Tenant-Defaults zurück. Das ist die Mechanik, mit der Agrajag „mal mit anderem User testen" kann.

**Lifecycle-Position:** das Bootstrapping einer Agrajag-Session ist Verantwortung des Brain-Prozesses.

---

## 8. Queue und Coalescing

Pro Projekt eine logische Queue für Agrajag-Aufträge. In v1 als persistente Sub-Collection oder als `pendingMessages` auf einem langlebigen Agrajag-Coordinator-Process (zur Vereinfachung wahrscheinlich letzteres — Standard-`pendingMessages`-Mechanik wird wiederverwendet, der Coordinator-Process selbst macht keine Diagnose, sondern spawnt jeweils ein Agrajag-Child).

### 8.1 Auftrags-Schema

```json
{
  "serviceType": "agrajag",
  "scope": "PROJECT",
  "scopeId": "essay-pipeline",
  "toolName": "mcp_search",

  "originatingUserId": "alice",
  "originatingSessionId": "sess_abc",
  "originatingProcessId": "proc_xyz",

  "trigger": "tool_call_error",        # or "user_request", "scheduled_recheck"
  "errorSignature": "http-5xx",
  "errorDetail": "...",                # truncated tool result

  "createdAt": "..."
}
```

### 8.2 Coalescing-Key

`(serviceType, scope, scopeId, toolName, errorSignature, originatingUserId)`

Beim Append: wenn ein Auftrag mit gleichem Key bereits queued ist → kein zweiter Eintrag, optional Merge des `errorDetail` (Liste der bisherigen Signale, max N).

Wenn das Tool-Health-Doc einen frischen `lastCheckedAt < N min` für die gleiche Klassifikation hat → der Auftrag wird gar nicht erst angenommen, der Checker bekommt direkt „bereits diagnostiziert" zurück und reflektiert den vorhandenen State an die LLM.

---

## 9. Trigger-Quellen

Drei legitime Wege, einen Agrajag-Auftrag zu erzeugen:

| Trigger | Schicht | Wer | Wann |
|---|---|---|---|
| **Tool-Call-Fehler** (häufigster) | `AgrajagChecker` im Dispatcher | jede User-Engine indirekt | bei Klassifikation `UNCLEAR` |
| **System-Event** | `ToolHealthService` | Lifecycle-Code | optional, als Audit-Trail bei binären Events |
| **User-Request** | `process_spawn(recipe="agrajag", params={toolName})` aus Chat oder REST | Arthur / direkter REST-Call vom UI-Button | User fragt explizit „check ob X geht" |

Bei User-Request agiert Agrajag als Worker mit Response (Parent ist die anrufende Engine bzw. der REST-Caller wartet auf das Process-Result). Bei Tool-Call-Fehler und System-Event ist Agrajag fire-and-forget — der Health-Doc-Write ist das Ergebnis.

---

## 10. Recipe

```yaml
agrajag:
  engine: agrajag
  description: Tool-health diagnostic service engine.
  category: service                    # UI-/List-Filter-Marker
  roles: [tool-prober, tool-health-writer, tool-health-reader]

  params:
    model: default:agrajag,default:fast # eigener Alias, sonst generisch fast
    maxProbes: 3                       # harter Probe-Limit pro Diagnose
    maxIterations: 3
    aiScope: tenant                    # AI-Config nur aus `_tenant`, s.u.

  outputSchema:
    type: object
    required: [classification, scope, humanNote]
    properties:
      classification: {enum: [...]}
      scope: {enum: [SESSION, USER, PROJECT, TENANT, GLOBAL]}
      expectedRecoveryAt: {type: string, format: date-time, nullable: true}
      humanNote: {type: string, maxLength: 500}
      userActionHint: {type: string, nullable: true, maxLength: 200}
      cooldownAdjustments: {type: array, items: {...}}

  postActions:
    - on: schema-valid-output
      do: writeHealthDoc                # deterministic translator
                                        # outputSchema → tool_health_set_*

  allowedTools:
    - tool_probe_as_user
    - tool_probe_as_system
    - tool_health_read
    # tool_health_set_* implizit über postActions

  promptPrefix: |
    You are Agrajag, a tool-health diagnostic engine. You investigate a single
    tool error report and produce a structured classification.

    Available investigative actions: probe the tool as the originating user,
    probe it as system (no user credentials), or rely on the recent history
    if it is informative.

    Output schema:
      classification: one of TECHNICALLY_BROKEN, USER_SPECIFIC_TECHNICAL,
                      USER_PERMISSION, USER_INPUT, INTERMITTENT, WORKING
      scope:          where the status applies (engest passender Scope)
      expectedRecoveryAt: estimate based on the history pattern, or null
      humanNote:      short audit note, ≤ 500 chars
      userActionHint: only for USER_SPECIFIC_TECHNICAL, ≤ 200 chars,
                      addressed to the user (German if user prefers, else English)
      cooldownAdjustments: any additional cooldown entries to set

    Guidelines:
    - Prefer reading history over probing when the same signature appeared
      recently. Pattern of repeated INTERMITTENT in the last hour → suggest
      a longer expectedRecoveryAt.
    - If probe as user fails but probe as system succeeds → USER_SPECIFIC_TECHNICAL.
    - Never call write tools directly — your output schema is the only contract.
    - Never speculate beyond evidence. Unknown is allowed: expectedRecoveryAt=null.
```

**Recipe-Anwendung:** `AgrajagSpawnerService` reicht den Fehler-Kontext (`toolName`, `scope`, `scopeId`, `errorSignature`, …) als Caller-Params in `RecipeResolver.applyDefaulting` und spawnt mit dem Ergebnis — derselbe Weg wie jeder andere Spawn-Pfad. Das Recipe ist damit Source of Truth für `model`, `maxProbes` und `aiScope`; ohne diesen Schritt wäre der Recipe-Name nur ein Label und die Engine fiele auf `ai.default.provider`/`ai.default.model` zurück. Der Prozess bleibt lane-serialisiert im diagnostizierten Projekt. Bricht die Recipe-Auflösung (defekter Projekt-Override), gibt es **keine** Diagnose statt einer auf undefinierter Config — Agrajag ist ohnehin best-effort.

**AI-Config ist tenant-gepinnt** (`aiScope: tenant`, siehe [llm-resource-management.md §3](llm-resource-management.md)). Zwei Gründe: (1) Agrajags Output ist Control-Data — er markiert Tools UNAVAILABLE und setzt Cooldowns, die fremde Prozesse gaten, und braucht dafür verlässliches Tool-Calling; das darf nicht am Experimentiermodell eines Projekts hängen. (2) Modellname und Endpoint sind getrennte Cascade-Lookups; ohne Pinning bekäme ein Projekt, das nur `ai.provider.<instance>.baseUrl` überschreibt, das Tenant-Modell an seinen eigenen Endpoint geschickt. Gepinnt wird ausschließlich die AI-Config: Tool-Surface (Packs, Credentials) und Health-Dokument bleiben projekt-scoped, sonst würde Agrajag ein anderes Tool-Inventar diagnostizieren als das gescheiterte.

**Der System-Prompt gehört der Engine** (`AgrajagEngine.SYSTEM_PROMPT`) — der obige `promptPrefix` ist Design-Skizze, das gebündelte Recipe trägt bewusst keinen: Die Engine fährt eine feste Probe-/Diagnose-Schleife mit strengem Output-Schema, ein Recipe-Prompt würde am Prozess gespeichert, aber nie gelesen.

---

## 11. Direkter User-Trigger

Zwei Variante:

**Über Chat / LLM-Tool-Call:**

Arthur (oder eine andere User-facing Engine) hat im Tool-Pool ein `process_spawn`. Der User sagt „Frag mal Agrajag ob Google noch geht". Arthur ruft `process_spawn(recipe="agrajag", params={toolName: "google_search", scope: "PROJECT", scopeId: <currentProject>})`. Das spawnt einen Agrajag-Process unter Arthur (Parent = Arthur), Agrajag macht seine Diagnose, antwortet via `ParentReport` (siehe [think-engines §7a](think-engines.md)) zurück an Arthur, Arthur synthesisiert die Antwort im Chat.

Hier ist Agrajag im **Worker-Modus** — request-response, Parent wartet.

**Über REST:**

```
POST /brain/{tenant}/tools/{toolName}/recheck?scope=PROJECT&scopeId={projectId}
```

UI-Button „Test connection". Endpoint enqueued einen Agrajag-Auftrag mit `trigger=user_request`, pollt nach kurzem Timeout das Health-Doc, liefert das aktualisierte Ergebnis. Hier ist Agrajag im **Service-Modus** — fire-and-forget, der Aufrufer prüft selbst.

---

## 12. Generalisierung — Service-Engine-Pattern

Das hier eingeführte Pattern ist explizit nicht Agrajag-spezifisch. Drei weitere Service-Engines sind absehbar (im Adams-Universum bereits benannt):

| Engine | Adams | Auftrag | Rollen |
|---|---|---|---|
| **Frankie** | Frankie | Reparatur — z.B. MCP-Reconnect, Token-Refresh-Trigger, Cache-Invalidation | `tool-health-writer`, `repair-actor` |
| **Prak** | Prak | Audit — periodischer Read-Scan über Tool-Calls + Tool-Results, Anomaly-Detection | `audit-reader`, `audit-writer` |
| **Agrajag** | Agrajag | Failure-Tracking — kategorisiert wiederkehrende Engine-Failures, gibt Diagnose-Trends | `audit-reader`, `failure-tracker` |

Gemeinsame Infrastruktur, die alle teilen (und die Agrajag konkretisiert):

1. **Auftrags-Queue** mit Coalescing über typed Idempotency-Key.
2. **System-Session pro Projekt** mit `system: true`, kurzem Idle-Suspend.
3. **Spawn-per-task** Service-Process mit System-User-Owner und ggf. User-Context-Threading.
4. **Engine-Rollen** als Audience-Filter für Tools.
5. **Strukturiertes Output-Schema** statt freier Chat-Antwort.
6. **`category: service`-Recipe-Marker** für UI-/Listing-Filter.

Implementierung dieser Bausteine erfolgt im Zuge der Agrajag-Phase — Frankie etc. können sie wiederverwenden, sobald sie kommen.

---

## 13. Was diese Spec nicht regelt

- **Probe-Tool-Implementierung:** wie `tool_probe_as_user` intern eine User-Identität annimmt — siehe identity-credentials (User-Credentials-Vault, Probe-Identity-Switch).
- **History-Retention-Policy:** Default-Ringbuffer-Größe und Tenant-Override — siehe [tool-availability §10](tool-availability.md).
- **Cron-getriebener Recheck:** bewusst nicht. Reactivate passiert organisch via `expectedRecoveryAt` + naive Retry durch nächsten echten Tool-Call.
- **Frankie / Prak / Agrajag Detail-Specs.** Eigene Specs, wenn die Engines tatsächlich gebaut werden — nicht vorwegnehmen.
- **Auto-Lerning der Pattern-Regeln:** §4.2 sieht ein `locked`-Flag vor, das ein zukünftiges Lerning-System respektieren wird. Der Lerning-Mechanismus selbst (wann darf eine neue Regel automatisch vorgeschlagen werden, wer bestätigt sie, wie wird sie versioniert) ist Scope einer eigenen späteren Spec — heute werden Pattern-Regeln ausschließlich von Hand gepflegt.
- **Editor-UI für die Pattern-Datei:** ein Web-UI zum Editieren von `_vance/agrajag/error-patterns.yaml` ist nicht v1. Tenant-Admins editieren die YAML-Datei direkt (über den vorhandenen Document-Editor in der Web-UI oder per CLI).
- **Cross-Pod-State-Sync:** nicht nötig. Tool-Health lebt in Mongo.

---

## 14. Bezug zu anderen Specs

- [tool-availability](tool-availability.md) — State-Modell, auf dem Agrajag schreibt.
- [think-engines §7b](think-engines.md) — Service-Engine-Topologie + Engine-Rollen-Konzept.
- [structured-engine-output](structured-engine-output.md) — Output-Schema-Validation, dieselbe Mechanik wie Vogon.
- [recipes](recipes.md) — `roles:` und `category:` als neue Recipe-Felder.
- identity-credentials — User-Credentials für `tool_probe_as_user`.
- [session-lifecycle §7](session-lifecycle.md) — Idle-Suspend für die System-Session pro Projekt.
- [mcp-tool-routing](mcp-tool-routing.md) — MCP-Connection-Lifecycle-Events triggern direkten System-Pfad-Write.
- [server-tools](server-tools.md) — `safety: SAFE_PROBE`-Marker im Tool-Manifest.
