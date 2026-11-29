# Vancetope — Ford Think Engine

> **Ford** ist die vollwertige Single-LLM-Engine — der Field-Researcher des Guide. Schnelle Antwort, kein Schnickschnack, weiß wo sein Handtuch liegt: Er empfängt eine User-Message, ruft ein LLM (mit Tools, Memory-Zugriff, RAG/Knowledge-Graph), schreibt die Antwort in den Chat. **Keine Workflow-Eigenschaften** — kein Orchestrieren von Sub-Processes, kein Task-Baum, keine Phasen-Gates. Default-Worker für alle Orchestrator-Engines (Arthur/Marvin/Vogon/Zaphod) und zugleich direkt einsetzbar, wenn man keinen Workflow braucht.
> Siehe auch: [arthur-engine](arthur-engine.md) (Framework-API, die Ford implementiert), [think-engines](think-engines.md) (Registry, Lifecycle)

---

## 1. Zweck

Ford ist die **Single-LLM-Engine** im Vancetope-Engine-Set: ein Turn = ein LLM-Call (mit Tool-Loop), keine Steuerung über mehrere Phasen oder Sub-Processes. Damit deckt sie zwei Rollen ab:

- **Generalist-Worker** für die Orchestrator-Engines. Arthur, Marvin, Vogon und Zaphod spawnen Ford-Recipes (`analyze`, `quick-lookup`, `web-research`, `code-read`, `marvin-worker`, …) für die operativen Einzelaufgaben, die im jeweiligen Workflow anfallen.
- **Direkter Top-Level-Chat** für Sessions, die keinen Workflow brauchen — kurze Recherchen, schnelle Auskünfte, Tool-getriebene Lookups. In diesen Fällen ist Ford die Session-Engine und kein Orchestrator dazwischen.

Historisch war Ford zusätzlich das **Walking Skeleton** für das Think-Engine-Framework: Registry-Discovery, Auto-Start bei Session-Create, Pending-Queue, Lane-Turn, `ThinkEngineContext`, LLM-Aufruf, `ChatApi`, WebSocket-Streaming, Suspend/Resume — alles wurde mit Ford zuerst End-to-End validiert. Diese Funktion bleibt als Nebeneffekt erhalten, ist aber nicht mehr der primäre Daseinsgrund.

---

## 2. Was Ford NICHT kann (bewusst)

Ford hat **keine Workflow-Eigenschaften**. Was ein Turn nicht enthält:

- **Keine Orchestrierung.** Ford steuert keine fremden Processes und führt keinen Workflow. Ein einzelner Sub-Worker für eine Teilaufgabe ist über `process_spawn` erlaubt (Teil der Engine-Baseline) — die Koordination mehrerer Worker ist aber Arthur's Job (oder eines der anderen Orchestratoren), die ihrerseits Ford spawnen.
- **Kein Task-Baum.** Keine `Node`-Persistenz, keine Planung, keine Sub-Tasks. Marvin macht das.
- **Keine Phasen / Gates / Checkpoints.** Kein deterministischer Multi-Step-Ablauf. Vogon macht das.
- **Keine Multi-Head-Konsultation.** Keine parallelen Personas auf derselben Frage. Zaphod macht das.
- **Keine Foreground-/Background-Logik auf Session-Ebene.** Wenn Ford Top-Level ist, ist er der einzige Process der Session.

> Memory-Zugriff (RAG, Knowledge-Graph, Projekt-Dokumente) und Tools sind **erlaubt** und werden über Recipe konfiguriert — Ford ist kein "dummer" LLM-Wrapper mehr. Was ihn von Arthur unterscheidet, ist die Abwesenheit von Orchestrierung und persistenter Task-Struktur, nicht die Fähigkeit, externe Daten zu konsultieren.

---

## 3. Was Ford kann

Ein Lane-Turn macht exakt das:

1. `drainPending()` → die gesammelte Inbox wird **ein** Turn. `UserChatInput` landet in der Chat-History; `ProcessEvent`, `ToolResult` und `ExternalCommand` sind turn-lokal und gehen als `<process-event>`/`<tool-result>`/`<external-command>`-XML in den Prompt (ein von Ford gespawnter Sub-Worker meldet sich so zurück).
2. START-Guards (Shooty), Skill-Trigger, aktive Skills.
3. System-Prompt aus dem Recipe (Pebble, Dokument-Kaskade) plus Memory-Block, Tool-Hinweise, Skill-Sektion, Compaction-Summaries, Datum/Client-Env/Scratchpad, dann die aktive Chat-History.
4. Memory-Compaction, wenn der Prompt das Kontextfenster zu füllen droht — danach Prompt-Neubau.
5. **Tool-Loop** (§4a) mit Streaming: Text-Chunks per `CHAT_MESSAGE_STREAM_CHUNK` live zum Client.
6. Nach dem Loop: Assistant-Message persistieren, History-Tags flushen, Reply über `emitReply` an Parent-Inbox und Session-Clients.
7. Exit-Status nach Rolle (§4).

Persistiert werden nur User-Input und finale Reply. Tool-Calls und -Ergebnisse leben nur im Turn — sie steuern **diesen** Turn, nicht den nächsten.

---

## 4. Lifecycle-Verhalten im Detail

| Methode | Verhalten |
|---------|-----------|
| `start(process, ctx)` | Keine Begrüßung (ein mit `steerContent` gespawnter Worker drained seinen Auftrag sofort). Status → `idle`. Kein LLM-Call. |
| `resume(process, ctx)` | Status → `idle`; die Queue weckt den nächsten Turn. |
| `suspend(process, ctx)` | Keine Aufräumarbeit. Status → `suspended`. |
| `steer` / `runTurn` | Kernroutine (§3). `runTurn` drained in einer Schleife; vor jedem Drain wird `haltRequested` geprüft (Pause-Vertrag: die Inbox bleibt für den Resume in der Queue). Nach einem Turn, der den Prozess geschlossen oder geparkt hat (Worker-Safety-Stop, ESC/`/pause`, CLOSED/PAUSED/SUSPENDED), endet die Schleife — Mid-Turn-Nachrichten feuern keinen weiteren Turn auf einem toten Prozess. |
| `stop(process, ctx)` | Schließt den Prozess (`stopped`). |

Ford erreicht **nie** `done` (genauso wie Arthur). Ford hat **zwei Modi**, abgeleitet aus der Rolle — es gibt kein Modus-Flag:

| Turn-Ende | **Worker** (Parent vorhanden) | **Chat** (Primary, kein Parent) |
|---|---|---|
| Natural-Stop (Antwort) | Reply → `idle` (der Parent kann erneut steuern) | Reply → `idle` (bereit für die nächste Message) |
| Safety-Stop (§4a) | Reply „⚠️ TASK FAILED — …" mit Grund + Teilarbeit → **terminal `incomplete`** (FAILED-ProcessEvent an den Parent) | Reply „⚠️ I stopped this turn because …" mit Grund + Teilarbeit → `blocked`; „continue" setzt fort |
| ESC / `/pause` | keine Reply; Halt-Flag → `paused`, Status-Flip → bleibt wie gesetzt | gleich |

**`blocked` heißt „Hindernis", nicht „fertig".** Eine Antwort lässt Ford in beiden Modi `idle` (wie Frankie); `blocked` gibt es nur beim Chat-Safety-Stop. Orchestratoren lesen `blocked` als Frage: Magrathea mappt `RUNNING → BLOCKED` auf `needs_input` (→ `gate_task`), `RUNNING → IDLE` auf `success` — ein Ford-`agent_task` (gespawnt ohne Parent) liefert damit für eine Antwort `success` und nur für einen feststeckenden Agenten `needs_input`. (Bis 2026-10 parkte ein Primary-Ford auch nach einer Antwort `blocked`, jeder Magrathea-Ford-Schritt endete so als `needs_input`.)

Warum der Worker **schließt** statt fortsetzbar zu parken: Ein `blocked` Worker ist für die Orchestratoren ein fragender Worker — Arthur leitet die nächste User-Message automatisch an ihn weiter (`activeDelegationWorkerId`), synchrone Treiber (Marvin `CALL_RECIPE`, Zaphod-Köpfe, `process_spawn wait=true`) lesen den Stop-Text als Ergebnis, und der Delegation-Watchdog räumt ihn nach Inaktivität als `stopped` ab. Ein Worker, der seine Aufgabe nicht schafft, meldet das daher eindeutig und endet; weitermachen heißt: frischer Worker mit engerem Scope. Im Chat-Modus ist der User selbst da — dort ist Fortsetzen der richtige Ausgang.

Ford ist `asyncSteer = false` — der Default. `process_steer` blockiert die aufrufende Lane bis Ford's Turn fertig ist und gibt den Reply als `newMessages` zurück. Genau das, was Arthur und andere Orchestratoren erwarten. Terminal-Kontrakt-Details: [structured-engine-output §3](structured-engine-output.md).

### 4a. Tool-Loop und Safety-Nets

Der Turn endet per **Natural-Stop**: Solange das Modell Tool-Calls emittiert, werden sie ausgeführt und der Loop iteriert; die erste Assistant-Message **ohne** Tool-Call **ist** die Reply. Es gibt kein Pflicht-Terminal-Tool und **kein routinemäßiges Runden-Limit** — eine lange, gesunde Aufgabe läuft bis zu ihrem Natural-Stop.

Jede Runde prüft zuerst den **Interrupt** (Status SUSPENDED/PAUSED/CLOSED oder Halt-Flag) — vor dem nächsten LLM-Call, also prompt. Die Safety-Nets messen **Feststecken, nicht Volumen**; das Zeit-Netz ist der großzügige letzte Ausweg:

| Netz | Auslöser | Konfiguration |
|---|---|---|
| Idle-Stuck | derselbe Tool-Batch (Name + Argumente) N-mal hintereinander. Reine Status-Polls (`exec_status`, `client_exec_status`, `exec_status`) sind ausgenommen und werden stattdessen gedrosselt (wachsende Pause zwischen Polls, ESC-fähig) | `vance.engine-loop.idle-stuck-threshold` (Default 5, `0` = aus); `vance.engine-loop.poll-throttle-step-ms` / `poll-throttle-max-ms` |
| Leere Antwort | weder Text noch Tool-Call — kein sauberer Stopp, sondern Collapse; ohne Netz endete der Turn ohne Reply und ein asynchroner Parent wartete ewig | — |
| LLM-Fehler | Stream-Fehler / Retry-Budget erschöpft — auch ohne bisherigen Text gibt es einen Stop-Text (früher: Exception) | — |
| Wallclock | pro **Turn** (nicht pro Prozess-Lebenszeit) | `vance.engine-loop.max-wallclock-minutes` (Default 60), pro Recipe `params.maxWallclockMinutes` |
| Runden-Limit | **opt-in**: nur Recipes mit bewusst harter Grenze | `params.maxIterations` (fehlt/`0` = aus); gesetzt von `quick-lookup` (3), `council-member` (15), `feeds-digest` (8), Benjy-Doer (`maxToolCalls`) |

Jeder Safety-Stop trägt den **besten Freitext** der Runden als Teilarbeit heraus und hat immer einen nicht-leeren Stop-Text — die Reply ist für den Parent oft das einzige Signal (bei Working-WS-Parents ist das FAILED-Event unterdrückt).

Die Netze sind eine gemeinsame Komponente (`thinkengine/loop`: `ToolLoopSafetyNet`, `LoopLimits`, `SafetyStop`, Properties `vance.engine-loop.*`), die auch der Ford-adaptierte Wowbagger-Agent (Pool-Status-Polls `wowbagger_status` zusätzlich ausgenommen, gleiche Ausgänge wie Ford) und die Session-Identitäten über `AbstractEngineSessionLoop` (Hactar/Vogon/Marvin) nutzen — dort parkt ein Safety-Stop die Identität in **beiden** Formen fortsetzbar `blocked`, weil die Maschine (Run, Phasen, Baum) den Lebenszyklus besitzt, nicht der Agent-Turn. Frankie hat eigene, gleichartige Netze (`vance.frankie.*`); Nutrimat bleibt bewusst unabhängig.

Optional (`params.validation: true`) korrigiert Ford einen verdächtig knappen Natural-Stop nach großen Tool-Ergebnissen bis zu zweimal (Data-Relay-Gap), bevor er akzeptiert wird.

---

## 5. Heutige Rolle in der Architektur

Ford hat zwei produktive Einsatzformen:

**Als Worker für Orchestrator-Engines:**

- **Arthur** → spawnt Ford-Recipes (`analyze`, `quick-lookup`, `web-research`, `code-read`) für operative User-Anfragen.
- **Marvin** → spawnt `marvin-worker` (Engine: ford, mit JSON-Output-Schema im System-Prompt) für jeden WORKER-Knoten im Tree.
- **Vogon** → spawnt Phase-spezifische Ford-Recipes (eines pro Phase).
- **Zaphod** → spawnt Ford-Recipes pro Kopf (mit per-Kopf-Persona-Append).

**Als Top-Level-Engine ohne Workflow:** Sessions, in denen kein Orchestrator, kein Task-Tree und keine Phasen gebraucht werden — typisch für schnelle Recherchen, Tool-getriebene Lookups und einfache Chat-Aufgaben mit Memory-/RAG-Kontext.

Ford selbst weiß von keiner dieser Konstellationen — er macht einfach „eine Frage → eine Antwort" mit Tool-Loop und optionalem Memory-Kontext. Welche Tools erlaubt sind, welcher System-Prompt, welche Persona, welche Memory-Quellen — alles Recipe-Sache.

**Tool-Fläche.** Ford teilt mit Frankie den Worker-Kern (`WorkerEngineTools.CORE` — das Manifest) und nimmt per Turn den Worker-Pool dazu: jedes Tool mit Label `worker` ist deferred erreichbar ([server-tools.md §15](server-tools.md)). Die Recipes `ford` und `default` setzen `params.toolPool: all`: dann ist jedes Tool deferred erreichbar, destruktive Operationen ausgenommen (§15.3). Die deferred Tools stehen namentlich im Prompt; ein per `tool_description` aktiviertes Tool ist in der nächsten Runde aufrufbar. Recipes ziehen Tools per `allowedToolsAdd` ins Manifest oder entfernen sie per `allowedToolsRemove`; `params.toolPool: false` hält einen Worker bewusst schlank (Zaphod-Heads und Magrathea-`agent_task` setzen es, weil sie Delegation entfernen).

---

## 6. Was Ford als Test validiert

Wenn Ford in einer echten CLI-Session läuft, sind folgende Pfade bewiesen funktionsfähig:

- [x] `ThinkEngineRegistry` findet Beans, indexiert nach `name()`.
- [x] `SessionService.create(type=INTERACTIVE)` legt atomar Session + Process an.
- [x] CLI verbindet per WebSocket, Handshake inkl. Client-Fingerprint.
- [x] `process-steer`-Command landet atomar in `ThinkProcessDocument.pendingMessages`.
- [x] Lane-Scheduler startet Turn → Status `running` → Engine-Steer → Status `ready`.
- [x] `ThinkEngineContext` wird pro Turn frisch gebaut, alle Sub-APIs erreichbar.
- [x] `AiChat`-Provider liefert funktionierenden Client (Settings-Kaskade, Trace-Logging).
- [x] `ChatMessageService` schreibt/liest in MongoDB geordnet.
- [x] `ClientEventPublisher.publish(CHAT_MESSAGE_STREAM_CHUNK)` landet live beim Client.
- [x] Client-Disconnect → Session/Process `suspended`. Reconnect → resume.

Der Tool-Loop selbst ist doppelt abgesichert:

- `FordLoopTest` (vance-brain, Unit, scripted Streaming-Modell) — jedes Safety-Net in beiden Modi, Status-Poll-Ausnahme, Halt am Drain-Kopf, Drain-Abbruch nach Close; dazu ein 60-Runden-Turn ohne Cap.
- `FordLoopLlmTest` (qa/ai-test, `@Tag("llm")`, echter Provider) — Chat-Turn mit Tool-Runde endet per Natural-Stop → `idle`; opt-in `maxIterations: 1` erzwingt den Safety-Stop: im Chat fortsetzbar `blocked` mit Stop-Text, als Arthur-Worker „⚠️ TASK FAILED" + `closed`/`incomplete`.

Das ist die **Fundamentplatte**. Auf ihr stehen Arthur (Tools + Orchestrierung), Marvin (Tree-Runner), Vogon (Strategy), Zaphod (Multi-Head).

---

## 7. Übergang zu Arthur (historisch)

Solange Arthur nicht fertig war, war **Ford der Default** für Interactive Sessions. Mit Arthur produktionsfähig wurde dieser Default umgestellt — Arthur übernimmt Sessions, die Orchestrierung brauchen. Ford bleibt aber sowohl als Worker-Engine im Pool **als auch** als Top-Level-Engine für Sessions ohne Workflow-Anspruch verfügbar (siehe §5).

---

## 8. Offene Punkte

- **Memory-Compaction.** Erste Implementation existiert (`MemoryCompactionService` triggert via Token-Estimate, einmal pro Turn vor dem Loop — nicht mid-loop wie Frankie). Validation des Pfads gehört noch in den Test-Plan.
- **Validator-Loop.** Heute pattern-basiert (data-relay-gap). Strukturierter JSON-Output-Validator wie Marvin's `marvin-worker` ist Recipe-spezifisch, kein Engine-Konzept.
- **Fehler-Marker auf der Reply.** Synchrone Treiber (Marvin `CALL_RECIPE`, Zaphod-Köpfe, `process_spawn wait=true`) erkennen einen Safety-Stop heute nur am Text bzw. am Prozess-Status, nicht an einem strukturierten Flag.
