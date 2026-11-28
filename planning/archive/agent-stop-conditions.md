# Agent-Stop-Conditions: Frankie-internes Loop-Termination-Pattern

> Status: **DRAFT 2026-06-20.** Backlog. Loop-Termination als
> **Frankie-internes Konzept** — kein vance-api-Schema, keine
> Framework-weite Erweiterung. Extraktion erst wenn ein zweiter
> Konsument den Bedarf nachweist.
>
> Auslöser: Pi-Vergleich. Pi hat **kein** `maxIterations`-Cap — der Loop
> läuft bis der LLM keinen Tool-Call mehr macht oder ein Tool
> `terminate: true` signalisiert. Vance-Engines haben heute fixe Caps
> (Arthur: `arthurProperties.getMaxToolIterations()`, ~6, Mode-aware
> hochgesetzt) — Arthur-Konzept, nicht universell.
>
> Frankie (siehe [frankie-engine.md](frankie-engine.md)) ist
> **endless-by-design**. Kein Hard-Cap, kein Recipe-Switch für
> `maxIterations`. Stop kommt aus natürlicher Konversations-Endung,
> Tool-Signal, External-Interrupt oder Safety-Net — nie aus einer
> Turn-Zahl.

## 1. Was Frankie braucht

Vier Stop-Pfade im Loop, alle Frankie-intern:

| Pfad | Quelle | Aktion |
|---|---|---|
| **Natural Stop** | LLM antwortet ohne Tool-Calls | `DONE`, finale Antwort persistieren |
| **Tool-Terminate** | Tool-Result enthält `_terminate: true` | `DONE` nach aktuellem Batch |
| **External Interrupt** | Process-Status wird von außen auf `STOPPED`/`SUSPENDED` gesetzt | `STOPPED` / `SUSPENDED`, graceful exit |
| **Safety-Nets** | Wallclock-Timeout oder Idle-Stuck-Detection | `BLOCKED` + Inbox-Item |

**Bewusst NICHT vorhanden:**

- **`maxIterations`-Cap.** War ein Arthur-Konzept gegen Runaway-Hubs.
  Frankie braucht es nicht — der Loop ist by-design endlos, ein
  hartes Turn-Limit würde Refactor-Sessions oder lange Repair-
  Routinen mitten in der Arbeit abbrechen.
- **Cost-Quota.** Token-Tracking läuft schon über `LlmTraceRecorder` →
  `LlmTraceDocument`. Insights aggregiert. Frankie rides for free,
  kein eigener Code, kein Enforcement.
- **vance-api-Schema.** Kein typisierter `StopConditions`-Record,
  keine `RecipeDocument`-Felder. Stop-Logik ist in Frankie
  hartcodiert (vier Pfade, kein Schalter).

## 2. External Interrupt — Pflichtfeature

Frankie ist endless, also **muss** es einen Stop-Knopf von außen
geben. Die Mechanik existiert bereits — Vance hat eine vollständige
Worker-Steuerungs-Toolfamilie in `vance-brain/.../tools/process/`:

| Tool | Setzt Status auf | Caller |
|---|---|---|
| `ProcessStopTool` | `STOPPED` | Parent-Engine (Arthur), UI, Admin |
| `ProcessPauseTool` | `SUSPENDED` | Parent-Engine, UI |
| `ProcessResumeTool` | `RUNNING` (von SUSPENDED) | Parent-Engine, UI |
| `ProcessSteerTool` | unchanged (sendet Steer-Message in Inbox) | Parent-Engine |
| `ProcessStatusTool` | read-only | Parent-Engine |
| `ProcessListTool` | read-only | Parent-Engine |

**Trigger-Quellen** (alle gehen über dieselben Tools / dieselbe
Status-Mutation):

| Quelle | Wer ruft was |
|---|---|
| User sagt im Arthur-Chat „stopp" | Arthur ruft `ProcessStopTool(id=frankieProcessId)` |
| Arthur entscheidet autonom (Worker dreht durch, Plan obsolet) | Arthur ruft `ProcessStopTool` oder `ProcessPauseTool` |
| UI-Stop-Button | bestehender REST/WS-Pfad → setzt Status |
| Session-Suspend-Cascade | Session pausiert → alle Children erben `SUSPENDED` |
| Lane-Kill (Operator) | Admin-Tool / Direct-Mongo |

**Frankie-Pflicht:** am Anfang jeder Loop-Iteration den Process-Status
aus Mongo nachlesen. Wenn `STOPPED` oder `SUSPENDED` → graceful exit
zwischen den Turns:

```java
ThinkProcessStatus current = thinkProcessService.readStatus(process.getId());
if (current == STOPPED || current == SUSPENDED) {
    return TurnResult.fromStatus(current);
}
```

Kein Thread-Interrupt mitten im LLM-Stream, kein Cancellation-Token —
LLM-Streams dauern Sekunden, der nächste Iter-Check fängt das ab.

**Kosten pro Iteration:** ein indexed Mongo-Read auf `_id`. < 1 ms.
Vernachlässigbar gegen LLM-Latenz.

**Was Frankie NICHT bauen muss:** keine neuen REST-Endpoints, kein
neues Tool, keine neue Permission — alles ist da.

## 3. Tool-Terminate-Konvention

Tool-Result kann optional `_terminate: true` setzen:

```java
return Map.of(
    "summary", "Refactor done. 4 files changed.",
    "_terminate", true
);
```

Frankie prüft das in der Tool-Result-Verarbeitung. Wenn mindestens ein
Tool im Batch terminiert → Loop-Exit nach diesem Batch.

Konvention wird in **Frankie** definiert (nicht in vance-api), als
einfache String-Konstante:

```java
// in vance-brain/.../frankie/FrankieTermination.java
static final String RESULT_TERMINATE_KEY = "_terminate";
```

Wenn ein zweiter Konsument das Pattern braucht: dann hochziehen.

Konkrete Tools pro Recipe:
- **Coding**: `task_complete(summary=...)` — LLM ruft auf wenn fertig
- **Repair**: `repair_complete(component=..., status=...)`
- **Fook-Upstream**: `ticket_handed_off(ticketId=..., action=...)`

## 4. Safety-Nets — Implementierung

Beide Nets sind **Frankie-internes** Code (~30 Zeilen gesamt).

### 4.1 Wallclock-Timeout

Pro Loop-Iteration:
```java
if (System.currentTimeMillis() - process.getStartedAt().toEpochMilli()
        > maxWallclockMillis) {
    blockWithReason(process, "wallclock exceeded");
    return TurnResult.BLOCKED;
}
```

Eine Konfig-Property, ein Check. Kein Service nötig.

Default-Setting:
```yaml
vance.frankie.maxWallclockMinutes: 60
```

### 4.2 Idle-Stuck-Detection

`LinkedList<String>` der letzten N Tool-Call-Hashes (Tool-Name +
JSON-Hash der Args). Wenn alle N Einträge identisch:
→ Loop dreht sich.

```java
if (toolCallHistory.allEqual(idleStuckThreshold)) {
    blockWithReason(process, "idle-stuck detected: " + lastHash);
    return TurnResult.BLOCKED;
}
```

Lokal in Frankie-Loop-State, nicht persistiert.

Default-Setting:
```yaml
vance.frankie.idleStuckThreshold: 5
```

## 5. Migration / Rollout

**Eine Stufe.** Frankie wird gegen dieses Pattern gebaut, von Anfang
an. Bestehende Engines (Arthur, Eddie, Ford, Marvin, ...) bleiben
unverändert mit ihren eigenen `maxIterations`-Caps.

**Wenn später** ein zweiter Konsument das Pattern braucht:

1. Tool-Terminate-Konvention aus `FrankieTermination` hochziehen
   nach `vance-api/.../tools/ToolResultConventions`
2. External-Interrupt-Check ist ohnehin ein generisches Pattern —
   bestehende Engines können das übernehmen ohne Schema-Pflicht
3. Safety-Nets als eigener Service extrahieren wenn zwei Engines den
   gleichen Code wollen

Bis dahin: **YAGNI**.

## 6. Tests

In `vance-brain/src/test/java/.../frankie/`:

- `FrankieNaturalStopTest`: LLM macht keinen Tool-Call → DONE
- `FrankieToolTerminateTest`: Tool returnt `_terminate:true` → DONE
- `FrankieExternalStopTest`: anderer Thread setzt `status = STOPPED`,
  Loop exit-t bei nächster Iteration
- `FrankieExternalSuspendTest`: Session-Suspend-Cascade greift
- `FrankieWallclockTest`: künstlich langsame Modell-Calls,
  Wallclock-Net greift
- `FrankieIdleStuckTest`: Mock-LLM ruft 5× gleichen Tool-Call,
  Idle-Net greift

In `qa/ai-test/`:
- `FrankieEndlessLoopExternalStopTest`: Process läuft >30 Turns,
  Stop-Button am Ende terminiert sauber

## 7. Offene Fragen

1. **Status-Read Cache?** Bei sehr aktiven Loops könnte der Mongo-Read
   pro Iter cumulativ kosten. Vorschlag v1: ungecached (1 ms ist
   irrelevant). Wenn Profiling Probleme zeigt: TTL-Cache 500 ms in
   `thinkProcessService.readStatus()`.
2. **Idle-Hash-Granularität.** Tool-Name + JSON-Hash der Args sind
   sicher. Edge-Case: `client_file_read(path=X)` 5× in Folge ist
   legitim (z.B. Re-Read nach Edit). Lösung: Hash nur als Indikator,
   nicht hart — bei Trigger ein Inbox-Item ERROR mit "fortfahren?"
   statt direkter BLOCKED. v1: hart, v2 ggf. weicher.
3. **Wallclock vs. Suspend-Resume.** Wenn Process suspended ist und
   resumed wird, soll die Wallclock-Uhr weiterlaufen? Vorschlag:
   ja — Wallclock zählt Process-Lebenszeit, nicht aktive Loop-Zeit.
   Verhindert Spielereien mit Suspend.

## 8. Was nicht in dieses Doc gehört

- Plan-Mode-spezifische Stop-Logik (Marvin's Status-Aggregation) —
  Engine-intern
- Tool-Level-Rate-Limits — eigenes Thema (Tool-Permission-Service)
- Per-Tool Timeout — eigenes Item (relevant für `client_exec_run`)
- Cost-Quota-Enforcement — explizit weggelassen, nur Tracking via
  bestehendem `LlmTraceRecorder`
- `maxIterations`-Cap — explizit weggelassen, Frankie ist
  endless-by-design

## 9. Bezug

- `packages/agent/src/agent-loop.ts:196-262` — Pi's Stop-Logik
- `planning/archive/frankie-engine.md` — Engine die das Pattern verwendet
- `planning/archive/coding-recipe.md` §3 — erstes Recipe ohne `maxIterations`
- `planning/archive/llm-stream-idle-timeout.md` — verwandtes Safety-Net
  (Stream-Idle ≠ Loop-Idle)
- `vance-shared/.../LlmTraceDocument.java` — existierendes Token-Tracking
- `specification/public/architektur-scopes-clients.md` — Status-Cascade
  (Session-Suspend → Process-Suspend)
- `instructions/pi-analyse.md` — Vergleichsnotizen
