# Vancetope — Tool Availability

> Modell für den **Gesundheitszustand von Tools** zur Laufzeit: wann ist ein Tool benutzbar, wann nicht, wie lange, und warum. Das ist die State-Schicht, auf der die Agrajag-Service-Engine (siehe [agrajag-engine](agrajag-engine.md)) operiert. Diese Spec definiert ausschließlich das **Datenmodell** und die **Schreib-/Lese-Pfade** — Diagnose-Logik gehört in agrajag-engine.md.

---

## 1. Drei treibende Probleme

Die heutige Tool-Schicht kennt nur „Tool-Call hat geklappt" vs. „Tool-Call hat eine Exception geworfen". Daraus entstehen drei wiederkehrende Schmerzen:

1. **Client-Tools verschwinden mit dem Client.** Wenn ein Foot-Client per WebSocket bricht, sind `client_file_read` & Co. weg. Die LLM ruft sie weiter, bekommt `Unknown tool: client_file_read` zurück — irreführend, denn das Tool ist nicht unbekannt, sondern temporär nicht erreichbar.
2. **Externe Services sind unzuverlässig.** MCP-Server, externe HTTP-APIs (Jira, Confluence, GitHub) haben Outages, Rate-Limits, abgelaufene Tokens. Heute knallt jeder Aufruf in derselben generischen `ToolException` — die LLM kann nicht zwischen „warte 30 s und probier's nochmal" und „das Tool ist seit 2 h kaputt, plan ohne" unterscheiden.
3. **User-Permission ≠ Tool-Problem.** Wenn User A keine Schreibrechte hat, kommt 403 zurück. Das ist keine Tool-Krankheit, sondern eine Konfigurationsfrage. Es darf nicht den Health-State des Tools verseuchen und nicht jedes Mal eine teure LLM-getriebene Diagnose triggern.

Diese Spec definiert den State, mit dem alle drei Fälle sauber abbildbar werden.

---

## 2. Modell-Übersicht

Drei orthogonale Achsen:

```
Status             OK ⇄ DEGRADED ⇄ DOWN          (ob das Tool benutzbar ist)
                                ↘
                                  expectedRecoveryAt → automatisches RETESTING

Cooldown           pro Fehler-Signatur ein TTL    (ob wir Agrajag noch fragen)
                   orthogonal zum Status

Scope              SESSION / USER / PROJECT / TENANT / GLOBAL
                   wer ist betroffen
```

**Status** sagt: kann/soll die LLM das Tool im nächsten Turn überhaupt sehen.
**Cooldown** sagt: wenn ein bestimmter Fehler kommt, sollen wir nochmal diagnostizieren oder reicht der direkte Reflect an die LLM.
**Scope** sagt: betrifft das diese Session, diesen User, dieses Projekt, oder die ganze Welt.

Status und Cooldown sind unabhängig. Ein Tool kann `status=OK` haben *und* gleichzeitig einen `cooldown(USER_PERMISSION, 24h)` für User Alice — die LLM bekommt das Tool gelistet, ruft es, Backend antwortet 403, Tool-Result fließt zurück, kein Agrajag-Spawn.

---

## 3. Vokabular: Codes und Klassifikationen

Zwei verwandte Enums in `vance-api`. Der `code` entsteht direkt aus dem Tool-Dispatch-Pfad (synchron, programmatisch). Die `classification` ist die LLM-Diagnose-Ausgabe der Agrajag-Engine.

### 3.1 Dispatch-Codes (`ToolErrorCode`)

| Code | Bedeutung | Wer setzt ihn |
|---|---|---|
| `NOT_REGISTERED` | Tool steht in keiner Source der Registry | `ToolDispatcher` direkt |
| `BACKEND_UNREACHABLE` | Tool ist registriert, Backend antwortet nicht / ist weg (Foot disconnected, MCP-Connection geschlossen, Timeout) | `ClientToolSource` / `McpEndpointTool` |
| `BACKEND_FAILED` | Backend hat geantwortet, mit Fehler — Standard-Tool-Exception | `ToolDispatcher` / Tool-Implementierung |
| `DISALLOWED` | Tool existiert, aber Recipe/Profile schließt es aus | `ContextToolsApi` (Pre-Invocation-Filter) |

### 3.2 Diagnose-Klassifikationen (`ToolHealthClassification`)

Agrajags Output. Bestimmt, ob und wie der Health-Doc-Eintrag aktualisiert wird.

| Klassifikation | Beschreibung | Health-Doc? | An Caller reflektiert? |
|---|---|---|---|
| `TECHNICALLY_BROKEN` | Tool ist generell down — alle User/Sessions betroffen | Ja, `status=DOWN`, Scope passend (PROJECT/TENANT/GLOBAL) | Inbox-Item optional |
| `USER_SPECIFIC_TECHNICAL` | Technisches Problem nur für diesen User (Token abgelaufen, Account suspended bei externer Plattform) | Ja, `status=DOWN`, **Scope=USER** | Inbox-Item an *den* User |
| `USER_PERMISSION` | User hat das Recht nicht (403/Forbidden/Scope-Mismatch) | **Nein** — kein Health-Issue | Cooldown setzen, Original-Error an LLM weiterreichen |
| `USER_INPUT` | Tool funktioniert, aber Input passt nicht (Schema-Mismatch, ungültige Parameter) | **Nein** | Cooldown (kurz) setzen, an LLM reflektieren |
| `INTERMITTENT` | Sporadisch — manchmal geht's, manchmal nicht | Ja, `status=DEGRADED`, kurzes `expectedRecoveryAt` | optional |
| `WORKING` | Probe hat geklappt — Tool ist OK | Räumt alten DOWN-Eintrag | — |

Die Klassifikation ist **das Vokabular zwischen Agrajag und Tool-Health-Doc** — sie ist auch das, was im History-Array für künftige Diagnosen zur Verfügung steht.

---

## 4. Scope-Cascade

Tool-Health ist nicht universell — verschiedene Tools sind in verschiedenen Reichweiten betroffen. Lookup folgt der Cascade von eng nach weit:

```
SESSION   (sessionId, toolName)        Foot-bind-state (client_*-Tools)
   ↓
USER      (userId,  toolName)          User-spezifische Credentials/Token
   ↓
PROJECT   (projectId, toolName)        MCP-Server, Projekt-Workspace-Tools
   ↓
TENANT    (tenantId,  toolName)        Tenant-weite Auth/Quota-Probleme
   ↓
GLOBAL    (toolName)                   "Jira-Cloud hat Outage" — alle Tenants
   ↓
default   OK
```

Der engste vorhandene Eintrag gewinnt. Beim Schreiben wählt der Schreibende (System-Code oder Agrajag) den passenden Scope:

| Tool-Klasse | Typischer Scope für Status-Updates |
|---|---|
| `client_*` (Foot, IDE-Bridge) | SESSION |
| MCP-Tools | PROJECT |
| Externe-Service-Tools (Jira, GitHub) mit User-Tokens | USER (bei Token-Problemen) oder PROJECT (bei Service-Outage) |
| Service-Outage einer öffentlichen API | GLOBAL |
| Tenant-weit konfigurierte Tools | TENANT |

**Cross-Scope-Kombinationen sind erlaubt.** Beispiel: Jira-Cloud hat einen globalen Outage (`GLOBAL: status=DOWN`) → die LLM sieht das Tool als unavailable. Außerdem hat User Alice schon vorher einen Cooldown wegen 403 (`USER, cooldown(USER_PERMISSION)`). Beide Einträge bleiben unabhängig nebeneinander, der Manifest-Render zeigt das engere DOWN.

---

## 5. Tool-Health-Document

```
Collection: tool_health
Doc-Key:    (scope, scopeId|null, toolName)
            — unique compound index

{
  scope: SESSION | USER | PROJECT | TENANT | GLOBAL,
  scopeId: <sessionId | userId | projectId | tenantId>,   # null only for GLOBAL
  toolName: "mcp_search",

  status: OK | DEGRADED | DOWN,
  since: 2026-05-23T14:00,                # status set at
  lastCheckedAt: 2026-05-23T14:02,         # last Agrajag-Probe or success
  expectedRecoveryAt: 2026-05-23T14:30,    # null when not estimated

  lastDiagnosis: {
    classification: TECHNICALLY_BROKEN,
    note: "MCP server returns 502 since 14:00, gateway timeout pattern",
    by: "agrajag-process-id",
    at: 2026-05-23T14:02
  },

  history: [
    {classification, note, by, at, recoveryAt},   # ringbuffer, last ~20
    ...
  ],

  cooldowns: [
    {
      errorSignature: "http-403",
      userId: "alice" | null,              # null = scope-wide
      nextSpawnAllowedAt: 2026-05-24T14:00,
      hits: 7,
      lastClassification: USER_PERMISSION,
      lastTriggeredAt: 2026-05-23T14:02
    },
    ...
  ],

  createdAt, updatedAt
}
```

**Indizes:**

```
{ scope: 1, scopeId: 1, toolName: 1 }                          unique
{ scope: 1, scopeId: 1, status: 1 }                            list by status
{ toolName: 1, status: 1 }                                     global tool overview
{ "cooldowns.nextSpawnAllowedAt": 1 }                          sweep-ready
```

**Lifetime:** Health-Docs werden nie automatisch gelöscht — Historie ist wertvoll. Hard-Delete nur über Admin-API.

---

## 6. Cooldown-Mechanik

### Schlüssel

`(toolName, scope, scopeId, userId?, errorSignature)`

- `errorSignature` ist ein **stabiler kurzer String** aus dem Dispatch — typisch HTTP-Status + Exception-Klasse (z.B. `"http-403"`, `"timeout-30s"`, `"connect-refused"`). Definiert vom `AgrajagChecker` aus dem konkreten Fehler.
- `userId` nur dann gesetzt, wenn der Cooldown user-spezifisch ist (typisch bei `USER_PERMISSION`). Sonst null = scope-weit.
- Bob wird nie durch Alices `USER_PERMISSION`-Cooldown gestoppt — die Schlüssel unterscheiden sich.

### Default-Cooldowns nach Klassifikation

| Klassifikation | Default-Cooldown | Backoff bei Wiederholung |
|---|---|---|
| `USER_PERMISSION` | 24 h | konstant (ändert sich selten) |
| `USER_INPUT` | 5 min | konstant |
| `USER_SPECIFIC_TECHNICAL` | 15 min | × 2 bis max 24 h |
| `TECHNICALLY_BROKEN` | gekoppelt an `expectedRecoveryAt` | aus History via Agrajag bestimmt |
| `INTERMITTENT` | 30 s | × 4 bis max 2 h |
| `WORKING` | räumt alle Einträge | — |

Beim Coalescing-Check (Agrajag-Queue) und beim Cooldown-Check sind die Werte aus dem Doc maßgeblich — Defaults werden nur beim ersten Eintrag gesetzt.

### Auto-Clear bei Success

Jeder erfolgreiche Tool-Call räumt automatisch:
- den `cooldowns[]`-Eintrag mit passendem `errorSignature` + `userId` (falls userId == aktueller User), und
- wenn `status != OK` und der erfolgreiche Call den engsten passenden Scope-Eintrag matcht → `status=OK`, History-Push mit `WORKING`.

Damit korrigiert sich das System ohne aktive Polling-Cron.

---

## 7. Schreib-Pfade

| Pfad | API | Was darf geschrieben werden | Wann |
|---|---|---|---|
| **System-Code (synchron)** | `ToolHealthService` (Java) — `markUnavailable(scope, key, code, since)`, `markAvailable(...)`, `markIntermittent(...)` | `status` + History-Push | Binäre Events: Foot-Disconnect, MCP-Connection-Close, OOM-Killed-Subprocess |
| **AgrajagChecker (sync, kein LLM)** | `ToolHealthService.setCooldown(scope, key, signature, classification, duration)` | nur `cooldowns[]` | Bei klar klassifizierbarem Tool-Error (z.B. `http-403`) — auch wenn kein Agrajag-Spawn erfolgt |
| **AgrajagEngine (async, LLM)** | Spezial-Tools `tool_health_set_unavailable`, `tool_health_set_available`, `tool_health_set_cooldown`, `tool_health_clear` | `status`, `cooldowns[]`, History — alles | Nach Diagnose-Turn |
| **Erfolgreicher Tool-Call** | Pre-Hook in `ToolDispatcher` | Auto-Clear `cooldowns[]`-Eintrag + ggf. `status=OK` | Bei jedem geglückten Call |

Die LLM-facing Tools (Agrajag-Variante) tragen die Audience-Marker aus §8 — andere Engines können sie nicht aufrufen.

---

## 8. Audience: SAFE_PROBE und Engine-Rollen

Tool-Manifeste tragen zwei orthogonale Marker:

```yaml
ToolManifest:
  name: tool_health_set_unavailable
  safety: SAFE_PROBE                    # nicht-mutierend in Bezug auf externes Backend
  requiresEngineRoles: [tool-health-writer]
```

Engine-Recipes deklarieren ihre Rollen:

```yaml
agrajag:
  engine: agrajag
  roles: [tool-health-writer]
  ...
```

Manifest-Builder filtert Tools mit `requiresEngineRoles` — nur Engines mit passender Rolle sehen sie. Damit ist `tool_health_set_unavailable` für Arthur unsichtbar; selbst wenn die LLM auf die Idee käme, es zu rufen, existiert es nicht im Manifest.

Plus: Agrajag hat eine harte Engine-interne Regel — in einem Probe-Turn dürfen **nur** `SAFE_PROBE`-Tools aufgerufen werden. `tool_probe_as_user` und `tool_probe_as_system` (siehe [agrajag-engine §6](agrajag-engine.md)) prüfen ihrerseits, ob das Target-Tool `SAFE_PROBE` ist oder zumindest read-only-konfigurierbar.

Das Rollen-Konzept ist generisch — Frankie (Repair) wird später `roles: [tool-health-writer, repair-actor]` haben, Prak (Audit) `roles: [audit-reader]` etc.

---

## 9. Lese-Pfad: Manifest-Annotation

Beim Tool-Manifest-Build für einen konkreten Turn schlägt der Builder pro Tool die Cascade durch:

```
toolHealthLookup(toolName, sessionId, userId, projectId, tenantId)
  → liefert engsten passenden Eintrag oder default OK
```

Pro Tool-Eintrag im Manifest:

- `status == OK`: normal gelistet, keine Annotation.
- `status == DEGRADED`: gelistet mit Description-Suffix („intermittent — last failure 2 min ago, retry tolerated").
- `status == DOWN`:
  - wenn `expectedRecoveryAt > now`: **gelistet mit Suffix** („currently unavailable — expected back at HH:MM"). Tool ist im Manifest sichtbar, damit die LLM weiß *dass* es existiert. Recipe-Hint sagt: nicht aufrufen, plane ohne.
  - wenn `expectedRecoveryAt <= now`: gelistet **ohne** Suffix (Status implizit `RETESTING` — nächster Call probiert es naiv, Auto-Clear bei Success).
  - wenn `expectedRecoveryAt == null`: gelistet mit Suffix („unavailable since HH:MM").

Cooldown-Einträge fließen **nicht** in die Manifest-Annotation — die LLM soll das Tool nutzen, sie wird halt den Backend-Fehler reflektiert bekommen ohne dass Agrajag gespawnt wird.

---

## 9a. Admin-Oberfläche

Zwei REST-Endpunkte unter `/brain/{tenant}/admin/` (Tenant-`ADMIN`-gated):

| Endpunkt | Zweck |
|---|---|
| `GET /tool-health?scope=&scopeId=` | alle Records eines `(scope, scopeId)`-Tupels, `activeCooldowns` auf noch nicht abgelaufene gefiltert |
| `POST /tool-health/clear-cooldown` | löscht **einen** Cooldown; `scope`/`scopeId`/`toolName`/`errorSignature` sind Pflicht |

Die `errorSignature` ist Pflicht und nicht ableitbar: Cooldowns werden pro Fehlerart geführt (§6), ein 404 und ein Timeout sind zwei Einträge unter demselben Subject. Wer clearen will, muss vorher lesen.

Dazu zwei Sichten in `insights.html`:

- **Tools** — Health-Spalte pro Tool, aufklappbar auf die Cooldowns. Der Join geht über den Tool-Namen und zeigt deshalb nur Records, zu denen ein Tool gleichen Namens existiert.
- **Health** — dieselben Records **health-first**, also ohne Tool-Join, plus Scope-Umschalter (`PROJECT` / `TENANT`). Das ist die einzige Oberfläche, die Cooldowns auf Subjects erreicht, die keine Tools sind: `centauri:<instance>` (centauri-service) und `research:<instance>:<MODALITY>` ([zarniwoop-service](zarniwoop-service.md)) — beide schreiben auf `PROJECT`. Ein Badge markiert die Herkunft (tool / feed source / search provider).

Der Research-Tab zeigt den Cooldown einer Such-Instanz zusätzlich an der Stelle, an der die Instanz steht, samt Clear-Knopf. Dafür trägt `ZarniwoopInsightsDto` neben Signatur und Ablaufzeit auch das **Subject** (`activeCooldownSubject`) — eine Instanz bedient mehrere Modalitäten und jede hat ihr eigenes Record, das Subject ist aus der Instanz-Id allein nicht rekonstruierbar.

Nicht in v1: Status zurücksetzen (`DOWN → OK`) über REST. Das Gate ist der Cooldown, nicht der Status — ein `DOWN`-Record ohne aktiven Cooldown blockiert nichts und bleibt als Diagnose-Historie stehen. Wer den Status wirklich umschreiben muss, hat die Agrajag-Tools aus §7.

---

## 10. Was diese Spec nicht regelt

- **Diagnose-Logik:** wie Agrajag entscheidet, in welche Klasse ein Fehler fällt. Siehe [agrajag-engine](agrajag-engine.md).
- **Pattern-Matching im Checker:** welche HTTP-Status / Exception-Klassen auf welchen Code abbilden. Die Regel-Tabelle liegt als YAML im Document-Cascade (`_vance/agrajag/error-patterns.yaml`) und ist Tenant-/Project-tunbar — siehe [agrajag-engine §4.2](agrajag-engine.md).
- **Probe-Tool-Implementierung:** wie `tool_probe_as_user` intern eine User-Identität annimmt. [agrajag-engine §6](agrajag-engine.md) + identity-credentials.
- **History-Retention:** Ringbuffer-Größe für `history[]` ist Engine-Default, kann per Tenant-Setting tunbar.
- **Override von Provider-Gates:** dass eine Such-/Feed-Instanz komplett aus- und wieder eingeschaltet werden kann, ist Sache der jeweiligen Gate-Spec, nicht des Health-States. Das Clear eines Cooldowns ist in §9a.

---

## 11. Bezug zu anderen Specs

- [agrajag-engine](agrajag-engine.md) — Diagnose-Engine, die auf diesem State operiert. Definiert AgrajagChecker (sync) + AgrajagEngine (async) + Queue + Probe-Tools.
- [think-engines §7b](think-engines.md) — Service-Engine-Topologie, Engine-Rollen-Konzept.
- [recipes §6a](recipes.md) — Recipe-Profile speisen heute schon `allowedToolsRemove`. Health-Annotation ist ein zusätzlicher orthogonaler Layer über der Allow-Liste.
- [mcp-tool-routing](mcp-tool-routing.md) — MCP-Connection-Close ist ein Standard-Trigger für System-Pfad-Schreiben (§7).
- identity-credentials — User-spezifische Credentials, die Agrajags `tool_probe_as_user`-Tool nutzt.
- [session-lifecycle §8](session-lifecycle.md) — Foot-Disconnect ist ein Standard-Trigger für `client_*`-Tools auf SESSION-Scope auf DOWN.
