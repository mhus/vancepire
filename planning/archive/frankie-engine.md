# Frankie — Focused-Worker Engine (Pi-style Loop)

> Status: **DRAFT 2026-06-20.** Backlog. Neue Engine, fokussiert auf
> Task-driven Multi-Turn-Workers. Inspiriert vom Pi-Coding-Agent
> (`packages/agent/src/agent-loop.ts`) als minimaler, terminate-driven
> Loop ohne Hub-Mechanik.
>
> **Vision.** Frankie ist der **generische Executor**. Er kann Dinge
> tun — Tools aufrufen, Files anfassen, Subprozesse spawnen, in Turns
> arbeiten bis er fertig ist. **Coding ist der erste Beweis**, dass
> dieses Pattern in Vance trägt. Wenn Frankie coden kann, kann er
> später auch Tickets abarbeiten, MCP reparieren, Document-Cleanup
> machen — das sind alles Recipes auf derselben Engine, kein neuer
> Engine-Code.
>
> Orchestrierung (wer sagt Frankie *was* zu tun, wer prüft das
> Ergebnis) ist **spätere Compose-Arbeit** — andere Engines (Arthur
> als Plan-Geber, eine Quality-Judge-Engine danach) sitzen davor und
> nutzen Frankie als Worker. Das ist Recipe + Wiring, kein
> Engine-Bau mehr.

## 1. Motivation

Arthur ist **Gastgeber** (Hub, User-Conversation, Worker-Delegation,
Mode-System, Peer-Notifications) — ~3150 Zeilen. Kein Worker.

Was fehlt: ein **fokussierter Leaf-Worker** der einen Task in
mehreren Turns abarbeitet, Tools nutzt, sich beendet wenn er fertig
ist. Pi-Pattern.

**Use-Cases (priorisiert):**

| # | Use-Case | Trigger | Tools | Status |
|---|---|---|---|---|
| 1 | **Coding-Worker** | User (chat) | client_file_*, client_exec_*, process_create | **erster Recipe, der Frankie validiert** |
| 2 | (später) Fook-Upstream-Ticket-Worker | Queue (system) | GitHub-API, manual_read | Variante — gleicher Loop, anderes Tool-Set |
| 3 | (später) MCP-Repair-Actor | Queue (system) | tool_probe, token_refresh | Variante — gleicher Loop, anderes Tool-Set |

Alle wollen das **gleiche** Loop-Pattern: drainPending → LLM →
Tools → repeat bis Stop-Signal. Keiner braucht Arthurs Hub-Mechanik.

Arthur dafür umkonfigurieren ist machbar — aber:
- 3000 Zeilen Code laufen mit, von denen 80% irrelevant sind
- Stop-Pattern ist Arthur-spezifisch (Mode-aware Floors, ANSWER/BLOCKED-Logik)
- Subtile Bugs durch ungewollte Hub-Behaviors

Eigene Engine: **800-1200 Zeilen**, fokussiert, klar auditierbar.

## 2. Was Frankie ist (und was nicht)

**Ist:**
- Leaf-Worker: arbeitet einen Task bis Ende, dann `DONE`
- Multi-Turn-Loop: LLM-Stream → Tool-Calls → Tool-Results → next-Turn
- Recipe-spezialisiert: Pi-style Coding *oder* GitHub-Ticket-Work *oder*
  MCP-Repair — alle auf demselben Loop
- Service-fähig: kann system-spawned + queue-fed sein (Service-Engine-
  Pattern aus think-engines.md §7) oder user-spawned aus Chat

**Ist nicht:**
- Kein Hub — keine User-Konversation, keine Worker-Delegation als
  Identität. (Process_create-Tool darf er trotzdem aufrufen, aber das
  ist Tool-Use, kein Hub-Layer.)
- Kein Mode-System (EXPLORING/PLANNING/EXECUTING) — das ist Arthurs
  Vance-Plan-Mode, semantisch nicht passend
- Kein Reply-Channel-Setup für Children — wenn Frankie ein Child
  spawnt, wartet er auf einen `ProcessEvent.REPLY` wie jeder
  Tool-Result, ohne Arthur's WorkerLinkSnapshot-Bookkeeping
- Kein Multi-Mode (Validation-Loop wie Slartibartfast) — Frankie liefert
  freien Text + Tool-Calls, kein strukturiertes Schema-Output

## 3. Loop-Skizze

```java
public TurnResult runTurn(ThinkProcessDocument process, EngineContext ctx) {
    FrankieRecipe recipe = recipeResolver.resolve(process);
    long wallclockDeadline = process.getStartedAt().toEpochMilli()
            + recipe.maxWallclockMillis();
    LinkedList<String> toolCallHistory = new LinkedList<>();

    while (true) {
        // ── Stop-Condition 1: External Interrupt ──
        // User-Stop (UI/REST), Session-Suspend-Cascade, Lane-Kill.
        // Status wird von außen auf STOPPED/SUSPENDED gesetzt;
        // Frankie exit-t graceful zwischen den Turns.
        ThinkProcessStatus current = thinkProcessService.readStatus(process.getId());
        if (current == STOPPED) {
            return TurnResult.STOPPED;
        }
        if (current == SUSPENDED) {
            return TurnResult.SUSPENDED;
        }

        // ── Safety-Net 1: Wallclock ──
        if (System.currentTimeMillis() > wallclockDeadline) {
            blockWithReason(process, "wallclock exceeded");
            return TurnResult.BLOCKED;
        }

        List<SteerMessage> drained =
                engineMessageService.drainInbox(process.getId(), recipe.drain());
        appendToHistory(process, drained);

        if (compactionTrigger.evaluate(history(process), modelInfo) != NONE) {
            memoryCompactionService.compact(process, recipe);
        }

        // LLM-Call mit Streaming. Token-Usage landet via LlmTraceRecorder
        // automatisch in LlmTraceDocument — kein Frankie-Code dafür nötig.
        EngineChatBundle bundle = chatFactory.bundle(process, recipe);
        ChatResponse response = llmCaller.stream(bundle, history(process), allowedTools(recipe));

        if (response.isError()) {
            blockWithError(process, response.error());
            return TurnResult.BLOCKED;
        }

        List<ToolCall> toolCalls = response.toolCalls();

        // ── Stop-Condition 2: natürlicher Stop (kein Tool-Call) ──
        if (toolCalls.isEmpty()) {
            persistFinalAnswer(process, response.text());
            markStatus(process, Status.DONE);
            return TurnResult.DONE;
        }

        // ── Safety-Net 2: Idle-Stuck (gleiche Tool-Calls in Folge) ──
        String batchHash = hashToolCalls(toolCalls);
        toolCallHistory.addLast(batchHash);
        if (toolCallHistory.size() > recipe.idleStuckThreshold()) {
            toolCallHistory.removeFirst();
        }
        if (toolCallHistory.size() == recipe.idleStuckThreshold()
                && toolCallHistory.stream().allMatch(batchHash::equals)) {
            blockWithReason(process, "idle-stuck: " + batchHash);
            return TurnResult.BLOCKED;
        }

        ToolBatchResult batch = toolExecutor.execute(toolCalls, process, recipe);
        appendToolResultsToHistory(process, batch);

        // ── Stop-Condition 3: Tool-driven terminate ──
        if (batch.anyTerminate()) {
            markStatus(process, Status.DONE);
            return TurnResult.DONE;
        }

        // Auto-Wakeup: Tool-Results sind in der Inbox, drainPending im
        // nächsten Loop-Iter zieht sie. Kein expliziter Sleep nötig.
        //
        // KEIN maxIterations-Cap: Frankie ist endless-by-design.
        // Stop kommt aus natural-stop, tool-terminate, external-interrupt
        // oder Safety-Nets — nie aus einer Turn-Zahl.
    }
}
```

Gesamtumfang **~150 Zeilen produktiver Loop**. Drumherum:
File-Awareness-Tracking (welche Files wurden angefasst), Progress-
Reporting (PROCESS_PROGRESS-Emit), Lifecycle-Hooks — geschätzt nochmal
500-700 Zeilen. **Zielgröße gesamt: 800-1200 Zeilen.**

## 4. Recipes auf Frankie

### 4.1 Erstes Recipe: `coding.yaml` (User-spawned)

**Der Frankie-Validator.** Pi-Style Coding-Worker, volle Skizze in
[coding-recipe.md](coding-recipe.md). `engine: frankie`. Tools:
`client_file_*`, `client_exec_*`, `process_create`, `manual_read`,
`vance_notify`. Trigger: User-Chat-Spawn oder Wizard.

Wenn Coding läuft → Frankie-Pattern in Vance bewiesen. Alles weitere
sind Varianten desselben Patterns mit anderem Tool-Set und anderem
Trigger.

### 4.2 Spätere Varianten (kein Engine-Bau, nur Recipe + Manuals)

Wenn der Bedarf konkret wird, kommen weitere Recipes auf demselben
Engine-Loop dazu — jeweils ein Recipe-File + Manual-Set, **kein
Engine-Code**:

| Recipe | Use-Case | Tools | Trigger |
|---|---|---|---|
| `frankie-fook-upstream` | GitHub-Ticket-Worker (siehe fook-upstream.md) | GitHub-API-Set, `manual_read`, `fook_status_update` | Fook-Queue (system) |
| `frankie-repair` | MCP-Reparatur-Actor (siehe think-engines.md §7) | `tool_probe`, `token_refresh`, `mcp_reconnect` | Agrajag-Diagnose (system) |
| weitere | z.B. Document-Cleanup, Inbox-Summarizer, Daily-Briefing | je nach Bedarf | je nach Bedarf |

**Wichtig:** diese Varianten sind keine Voraussetzungen für Frankie.
Sie demonstrieren später, dass die Engine mehrfachverwendbar ist —
aber das Pattern muss zuerst über `coding` validiert sein.

## 5. Stop-Pfade (keine Recipe-Konfiguration)

Frankie ist **endless-by-design**. Es gibt keinen `maxIterations`-Cap
und keine Recipe-Konfiguration für Stop-Bedingungen — das wäre eine
Arthur-Idee, die zu Frankies Loop-Charakter nicht passt. Stop kommt
aus vier hartcodierten Quellen:

| Pfad | Quelle | Aktion |
|---|---|---|
| **Natural Stop** | LLM antwortet ohne Tool-Calls | `DONE`, finale Antwort persistieren |
| **Tool-Terminate** | Tool-Result enthält `_terminate: true` | `DONE` nach aktuellem Batch |
| **External Interrupt** | Process-Status wird von außen auf `STOPPED`/`SUSPENDED` gesetzt | `STOPPED` / `SUSPENDED`, graceful exit |
| **Safety-Nets** | Wallclock-Timeout oder Idle-Stuck-Detection | `BLOCKED` + Inbox-Item |

**External Interrupt** ist Pflicht (sonst läuft Frankie bei einem
"refactor das ganze Projekt" stundenlang ohne Stopp-Knopf). Die
Mechanik existiert schon — Vance hat eine vollständige
Worker-Steuerungs-Toolfamilie (`vance-brain/.../tools/process/`):

| Tool | Effekt auf Frankie |
|---|---|
| `ProcessStopTool` | `status = STOPPED` → Frankie exit-t bei nächstem Iter |
| `ProcessPauseTool` | `status = SUSPENDED` → graceful pause |
| `ProcessResumeTool` | `status = RUNNING` → Loop nimmt Arbeit wieder auf |
| `ProcessSteerTool` | sendet Steer-Message in Inbox (drainPending zieht sie) |

**Trigger-Pfade:**
- User sagt im Arthur-Chat "stopp" → Arthur ruft `ProcessStopTool`
- Arthur entscheidet autonom (Worker obsolet, Plan geändert) → ruft
  `ProcessStopTool` oder `ProcessPauseTool` selbst
- UI-Stop-Button (bestehender REST/WS-Pfad)
- Session-Suspend-Cascade (Session pausiert → alle Children erben)
- Lane-Kill (Operator-Direkteingriff)

Frankie liest den Process-Status am Anfang **jeder** Loop-Iteration
nach (1 Mongo-Read, billig) und exit-t graceful zwischen den Turns —
kein Thread-Interrupt mitten im LLM-Stream nötig.

Detail in [agent-stop-conditions.md](agent-stop-conditions.md) §2.

**Safety-Nets** (Wallclock, Idle-Stuck) kommen aus Tenant-Settings,
nicht aus dem Recipe — siehe
[agent-stop-conditions.md](agent-stop-conditions.md) §1/§4.

**Cost-Tracking** läuft transparent über `LlmTraceRecorder` →
`LlmTraceDocument`, sobald Frankie `EngineChatFactory` /
`ResilientStreamingChatModel` nutzt. Kein eigener Code.

## 6. Was Frankie teilt mit Arthur (Service-Wiederverwendung)

**Pflicht-Wiederverwendung** (sonst Drift-Risiko):

| Service | Wofür |
|---|---|
| `EngineMessageService` | Inbox-Drain + markDrained |
| `CompactionTriggerService` | 3-tier-Compaction-Decision |
| `MemoryCompactionService` | Tatsächliche Compaction |
| `EngineChatFactory` | Prompt-Render + Modell-Bind + Tool-Allowed-Set |
| `ToolPermissionService` | Recipe-Check pro Tool-Call |
| `ToolResultStorage` | Output-Truncation (head/tail modes, siehe tool-output-truncation-modes.md) |
| `ResilientStreamingChatModel` | LLM-Stream mit Retry/Idle-Timeout (llm-stream-idle-timeout.md) |
| `MetricService` | Counter / Timer / Distribution |

**Nicht geteilt** (mit Arthur, weil Frankie-spezifisch):
- Eigene `FrankieService`-Fassade pro Process für Lifecycle-Operationen
- Eigener Prompt-Build (kein Mode-Block, kein WorkerLinkSnapshot-Block)
- Eigene `FrankieProperties` mit Defaults (Frankie-spezifische Floors)

## 6a. Engine-spezifischer Manual-Pool

Analog zu Eddie (`_vance/eddie/manuals/` neben `_vance/manuals/`) bekommt
Frankie einen eigenen Manual-Pool unter
`vance-brain/src/main/resources/vance-defaults/_vance/frankie/manuals/`.

**Begründung:** Frankie-Manuals beschreiben den Pi-style Loop, das
`task_complete`-Tool, File-Touch-Semantik, Spawn-Empfehlungen. Andere
Engines (Arthur, Ford, Marvin, Slartibartfast, ...) haben weder den
passenden Loop-Charakter (kein natural-stop), noch die gleichen Tools
(z.B. kein `_terminate`-honoring). Manuals dort einzustreuen würde nur
verwirren.

**Layer-Trennung:**

| Pool | Pfad | Inhalt |
|---|---|---|
| Engine-intrinsisch (Frankie-weit) | `_vance/frankie/manuals/frankie-*.md` | Loop-Mechanik, Stop-Konventionen, Spawn-Strategie |
| Recipe-spezifisch | `_vance/frankie/manuals/<recipe>-*.md` (z.B. `coding-bug-fix.md`) | Domain-Workflows pro Recipe |
| Global Vance | `_vance/manuals/` | Cross-Engine-Themen (Plan-Mode, Embeds, ...) |

**Recipe-Konvention:** `manualPaths` listet engine-spezifisch zuerst,
dann global:

```yaml
manualPaths:
  - frankie/manuals/
  - manuals/
```

**Recipe-Präfix-Pflicht:** Recipe-spezifische Manuals tragen den
Recipe-Namen als Präfix (`coding-bug-fix.md`, `repair-mcp-reconnect.md`,
`fook-upstream-comment-threading.md`). Damit ist beim Lazy-Load über
`manual_read('coding-bug-fix')` sofort klar, zu welchem Recipe das
gehört — keine Pollution zwischen Coding/Repair/Fook-Upstream.

## 7. File-Awareness (Coding-Recipe-spezifisch, generisch nutzbar)

Frankie trackt pro Turn, welche **Pfade** durch File-Tools angefasst
wurden. Use-Cases:

- Progress-Reporting an Web-UI: „Frankie hat 3 Files geändert: X, Y, Z"
- Compaction-Branch-Summary (analog zu Pi): bei Compaction die
  File-Set-Liste im Summary mitführen, damit ein resumed Process weiß
  welche Files schon angefasst sind
- Approval-Hook: bei >5 File-Modifikationen ohne explizite User-
  Bestätigung → Inbox-Item

Implementierung: `FileTouchTracker` als Spring-Bean,
`tool_result_handler` für `client_file_edit`/`client_file_write`/
`client_file_*` ruft `tracker.recordRead(path)` / `.recordWrite(path)`.
Snapshot wird auf `ThinkProcessDocument.metadata.frankieFilesTouched`
persistiert.

Bei `frankie-repair` und `frankie-fook-upstream` irrelevant — der
Tracker ist no-op wenn keine File-Tools im Recipe sind.

## 8. Tool-Terminate-Konvention

Tools können in ihrem Result-Map setzen:

```java
return Map.of(
    "summary", "Refactor done. 4 files changed.",
    "_terminate", true
);
```

Frankie (mit `honorToolTerminate: true`) bricht den Loop nach dem
aktuellen Batch ab und markiert `DONE`.

Konkrete Use-Cases pro Recipe:
- **Coding**: `task_complete(summary=...)`-Tool — LLM ruft auf wenn fertig
- **Repair**: `repair_complete(component=..., status=...)`-Tool
- **Fook-Upstream**: `ticket_handed_off(ticketId=..., action=...)`-Tool

Definition der Konvention zentral in `vance-api`:
```java
public final class ToolResultConventions {
    /** When present and == true: engine ends current turn after batch. */
    public static final String TERMINATE_KEY = "_terminate";
}
```

## 9. Lifecycle / Status-Transitions

Frankie-Status-Modell ist **minimaler** als Arthurs:

```
READY → RUNNING → (DONE | BLOCKED | STOPPED)
            ↓
        SUSPENDED (von außen, z.B. Lane-Pause)
            ↓
        RUNNING (resume)
```

Keine Mode-Übergänge (kein EXPLORING/PLANNING/EXECUTING). Keine
PAUSED-Subzustände. Status-Logik teilt `ThinkProcessStatus`-Enum mit
allen Engines.

## 10. Migration / Rollout

Frankie ist eine **additive** Engine. Bestehende Engines (Arthur,
Eddie, Ford, Marvin, Slartibartfast, Vogon, Zaphod) bleiben
unverändert. Kein Framework-Refactor.

### Stufe 1 — Engine-Skeleton
- `FrankieEngine.java` + `FrankieProperties.java` + `FrankieService.java`
- Loop-Header mit StopConditions/Wallclock/Idle-Stuck + External-Interrupt
  **intern** (kein vance-api-Schema, kein extrahierter SafetyNetService)
- Tool-Terminate-Konvention als interne Konstante (`FrankieTermination.RESULT_TERMINATE_KEY`)
- Unit-Tests gegen Mock-LLM
- Registry-Eintrag

### Stufe 2 — `coding.yaml` als erster Beweis
- Recipe + Manuals (`_vance/frankie/manuals/coding-*`)
- ToolPermission-Wiring (File-/Exec-Tools auf `coding`-Recipe einschränken)
- E2E-Tests in `qa/ai-test/`
- Foot-Sandbox-Verification (siehe [coding-recipe.md](coding-recipe.md) §5.1)
- Spec `specification/public/frankie-engine.md` schreiben sobald Engine läuft

### Danach — spätere Varianten on demand
Weitere Recipes (`frankie-fook-upstream`, `frankie-repair`, …) sind
**kein Engine-Bau** mehr. Jeweils Recipe-File + Manual-Set + ggf.
Service-Trigger-Wiring (Queue-Pattern wie Agrajag). Kommen wenn der
konkrete Bedarf konkret wird.

### Orchestrierung (Phase 4, nicht jetzt)
Andere Engines davor schalten — z.B. Arthur spawnt Frankie für Subtask,
eine Quality-Judge-Engine prüft den Output. **Compose-Arbeit, kein
Engine-Code.** Realistisch erst nach `coding` produktiv.

### Extraktion ins Framework — erst on demand
Wenn ein zweiter Engine-Konsument das Pi-Pattern braucht (z.B. Arthur
will `_terminate`-Tools honorieren): dann erst `FrankieTermination`
nach `vance-api/.../tools/ToolResultConventions` hochziehen und
Safety-Nets ggf. als Service extrahieren. Bis dahin: alles
Frankie-intern.

## 11. Tests

### Unit (`vance-brain/src/test/java/.../frankie/`)
- `FrankieEngineTest`:
  - Natural-Stop bei leerem Tool-Call
  - Tool-Terminate-Stop (`_terminate: true`)
  - External-Interrupt: Status-Wechsel auf STOPPED/SUSPENDED zwischen Turns
  - Wallclock-Safety-Net greift
  - Idle-Stuck-Safety-Net greift bei N gleichen Tool-Call-Hashes
  - Compaction triggert nach Threshold
- `FileTouchTrackerTest`: Read/Write/Edit-Aufzeichnung, no-op bei
  irrelevanten Tools

### E2E (`qa/ai-test/`)
- `FrankieCodingSimpleEditTest`: User-Edit-Anfrage, Frankie liest +
  ediert + bestätigt
- `FrankieCodingTerminateToolTest`: `task_complete` triggert Stop
- `FrankieCodingExternalStopTest`: Process läuft >30 Turns, Stop-Tool
  von außen terminiert sauber

E2E-Tests für spätere Recipes (`frankie-repair`,
`frankie-fook-upstream`) kommen mit den jeweiligen Recipes — nicht in
diesem Plan.

### Smoke
- Lifecycle: Suspend → Resume → DONE
- Lane-Lock: Parallel-Spawn von zwei Frankies im gleichen Project
  serialisiert korrekt

## 12. Offene Fragen

1. **Frankie als Service-Engine + User-spawned-Engine im selben
   Process-Document?** Bisher unterscheidet Vance Service-Processes
   (`userId: _system`, `system: true`, kurzer Idle-Timeout) von
   User-Processes. Frankie kann beides sein — abhängig vom Recipe.
   Lösung: das ist eine **Recipe-Property** (`category: service` vs
   `category: user`), nicht Engine-Property. Bestehende
   Service-Engine-Properties (idleTimeoutMs etc.) übernehmen.
2. **Frankie spawnt Marvin — verloren wir den Reply?** Wenn Coding-
   Frankie `process_create(recipe='marvin')` aufruft und Marvin
   antwortet via `ProcessEvent.REPLY` — sieht Frankie den im
   drainPending? Sollte ja, weil es das gleiche Inbox-Pattern ist wie
   bei Arthur. Test schreiben.
3. **Conversation-History vs. Task-History.** Arthur hält
   `ChatMessageDocument`-History als Konversation. Frankie hat
   konzeptuell eher *Task-History* (Tool-Calls + Tool-Results +
   System-Notes). Selbe Document-Type oder ein eigenes? Vorschlag:
   gleiche `ChatMessageDocument` mit `kind: TASK_LOG` als
   Discriminator. Bestehende Tooling (Compaction, History-Read)
   funktioniert unverändert.
4. **Output-Format für „natürliches Ende".** Wenn LLM keinen
   Tool-Call mehr macht, ist sein Text die finale Antwort. Wo wird
   die persistiert? Bei Arthur in `ChatMessageDocument` (role=ASSISTANT).
   Bei Frankie: gleich, oder als `TaskResultDocument`? Vorschlag:
   gleich, Web-UI rendert nach `kind: TASK_LOG` anders als chat.
5. **Voice-Mode irrelevant?** Frankie ist nicht konversational,
   Voice macht keinen Sinn. Recipe-Default: `voiceMode: false`.
6. **Wer schreibt die FrankieService-Fassade?** Analog zu
   `MarvinService` oder direkt Engine-Methoden? Wenn Service-Spawn-
   Patterns aus `agrajag-engine.md` greifen sollen, brauchen wir
   einen Service. Aufwand klein, lohnt sich.

## 13. Out of Scope

- Multi-User-Collaboration (mehrere User editieren parallel via Frankie
  in gleicher Session) — Spätfeature, eigener Plan
- IDE-Plugin (VSCode/JetBrains-Bridge) — eigene Roadmap
- Audit-Engine `prak` als Frankie-Recipe — möglich, aber Prak ist
  eher Read-Scan + Anomaly-Detection, separate Engine-Charakteristik
  (mehr Heuristik, weniger LLM)
- Workflow-Templates für Frankie (Pre-baked Task-Trees) — orthogonal

## 14. Aufwand-Schätzung

| Stück | Aufwand |
|---|---|
| Engine-Skeleton + Loop + Lifecycle | 5-7 Tage |
| Service-Wiring (Compaction, Tools, Permissions, Metrics) | 2-3 Tage |
| File-Touch-Tracker | 1 Tag |
| StopConditions-Block (intern, ~30 Zeilen Loop-Code) | ½ Tag |
| Tool-Terminate-Konvention (interne Konstante + Prüfung) | ½ Tag |
| Wallclock + Idle-Stuck Safety-Nets (intern) | 1 Tag |
| Engine-Manuals `frankie-loop`, `frankie-task-complete`, `frankie-spawn` | 1 Tag |
| `coding.yaml` + Coding-Manuals | 3-5 Tage (siehe coding-recipe.md §9) |
| Spec-Update (`specification/public/frankie-engine.md`) | 1-2 Tage |
| E2E-Tests | 2-3 Tage |
| **Summe für Coding-Use-Case produktiv** | **15-22 Tage** |

**Spätere Varianten** (`frankie-fook-upstream`, `frankie-repair`,
weitere) kommen separat wenn der Bedarf konkret wird — jeweils 5-10
Tage. Kein Engine-Bau mehr, nur Recipe + Manuals + Service-Trigger.

**Orchestrierung** (Plan-Geber davor, Quality-Judge danach) ist
spätere Compose-Arbeit — kein Aufwand in diesem Plan.

**Keine Framework-Vorarbeit:** kein vance-api-Schema, kein
extrahierter SafetyNetService — alles Frankie-intern, Extraktion erst
bei zweitem Konsumenten.

## 15. Bezug

- `instructions/pi-analyse.md` — Pi-Vergleichs-Notizen
- `packages/agent/src/agent-loop.ts` — Pi-Loop-Referenz
- `planning/archive/coding-recipe.md` — erstes Recipe auf Frankie
- `planning/archive/agent-stop-conditions.md` — Stop-Pfad-Katalog
- `planning/rejected/tool-output-truncation-modes.md` — Output-Polish (orthogonal)
- `planning/archive/llm-stream-idle-timeout.md` — Stream-Safety
- `specification/public/think-engines.md` §7 — Service-Engine-Pattern (Frankie war hier schon vorgesehen)
- `specification/fook-upstream.md` — bestehender Frankie-Mention
- `specification/public/arthur-engine.md` — Vergleichs-Engine („Gastgeber")
- `specification/public/marvin-engine.md` — Vergleichs-Engine („Plan-Tree")
- `specification/public/ford-engine.md` (falls existent) — Vergleichs-Engine
  („Strukturierter Single-Shot")
