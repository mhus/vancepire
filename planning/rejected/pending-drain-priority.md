# Pending-Drain Priority & Mode

> Status: **PARKED / DRAFT 2026-06-20.** Ursprünglich als Frankie-
> Voraussetzung gedacht — **gestrichen.** Dieser Plan würde alle
> bestehenden Engines (Arthur, Eddie, Ford, Marvin, Slartibartfast,
> Vogon, Zaphod) anfassen. Leitlinie aktuell: **bestehende Engines
> bleiben unverändert**, sie funktionieren für ihren Zweck gut.
>
> Frankie startet mit dem bestehenden FIFO-Drain. Wenn die Coding-UX
> sich später als spürbar schlechter erweist (User-Steering geht in
> Event-Storms unter), wird neu bewertet — bis dahin ist dieses Doc
> Ideen-Speicher, keine geplante Arbeit.
>
> Auslöser: Vergleich mit Pi-Coding-Agent (`steeringQueue` vs
> `followUpQueue`, Drain-Modes `"all"` vs `"one-at-a-time"`).
> Ursprüngliche Annahme war "Vance braucht Queue-Trennung". Nach
> Code-Recherche: Vance hat schon **7 typisierte PendingMessages** —
> mehr Differenzierung als Pi. Was fehlt wäre die **Drain-Order-Wahl**:
> heute strikt FIFO nach `createdAt`, ohne Priority oder
> Engine-spezifische Strategie.

## Stand heute

`PendingMessageType` (in `vance-shared/.../thinkprocess/PendingMessageType.java`)
hat 7 Varianten:

| Type | Bedeutung |
|---|---|
| `USER_CHAT_INPUT` | User typt in Chat |
| `EXTERNAL_COMMAND` | UI-Button / Slash-Command |
| `INBOX_ANSWER` | Antwort auf blockierende Inbox-Frage |
| `TOOL_RESULT` | Result eines async-Tool-Calls |
| `REPLY` | Semantische Antwort eines Child-Workers |
| `PROCESS_EVENT` | Lifecycle-Marker eines Siblings/Childs |
| `PEER_EVENT` | Hub: anderer Vance-Session vom selben User |

`EngineMessageService.drainInbox(processId)` zieht alle ungedrainten
Messages, **strikt FIFO** nach `createdAt`. Jede Engine (Arthur, Eddie,
Ford, Marvin, Slartibartfast, Vogon, Zaphod) iteriert die Liste selbst
und dispatcht via `instanceof SteerMessage.X` an die jeweilige
Behandlungslogik.

## Problem

**Drei Symptom-Klassen:**

### 1. User-Input verliert gegen Event-Storm

Ein User tippt `USER_CHAT_INPUT` rein während gleichzeitig 5 Child-Worker
`PROCESS_EVENT`s emittieren. Wenn die Events zuerst angekommen sind
(per Timestamp), drained die Engine erst alle Events, dann den User.
Bei manchen Engines (Eddie, Arthur) ist das richtig — die wollen den
Event-Kontext beim Antworten kennen. Bei anderen (Marvin auf
Plan-Ebene) wäre **User-Input-First** richtiger: "Stopp, mach das jetzt
nicht mehr."

Heute kein Knopf.

### 2. Tool-Result-Race mit Sibling-Event

Eddie spawnt einen Worker, der Tool X aufruft. Während Tool X läuft,
emittiert ein anderer Worker einen `PROCESS_EVENT`. Beide landen in
der Inbox. Wer zuerst gedrained wird, prägt den Turn. Heute: Zufall
abhängig von Mongo-Insert-Timing.

### 3. Kein "one-at-a-time"-Mode

Marvin / Vogon / Slartibartfast wollen manchmal **eine** PendingMessage
verarbeiten und sofort den nächsten Turn starten, statt erst alle
abzuräumen. Heute: `drainPending()` zieht immer alles. Engines simulieren
"one-at-a-time" durch internes Queue-Restoring oder Continuation-Counters
— umständlich.

## Vorschlag

### A. Drain-Strategie als Engine-Property

Jede Engine deklariert (im `recipes.yaml` oder als Bean-Property) ihre
Drain-Strategie:

```yaml
drain:
  order: USER_FIRST | EVENTS_FIRST | FIFO  # default FIFO
  mode:  ALL | ONE_AT_A_TIME               # default ALL
  groupToolResults: true                   # default false
```

**Order-Modi:**
- `FIFO`: heute, strikt nach `createdAt`
- `USER_FIRST`: alle `USER_CHAT_INPUT` + `EXTERNAL_COMMAND` zuerst,
  dann Rest in FIFO
- `EVENTS_FIRST`: alle `PROCESS_EVENT` + `REPLY` zuerst, dann Rest —
  für Engines die ihren Plan an Worker-Status anpassen wollen
  (Slartibartfast)

**Mode-Modi:**
- `ALL`: heute
- `ONE_AT_A_TIME`: zieht nur die nächste Message nach gewählter Order,
  Rest bleibt für nächsten Turn

**Group-Tool-Results:**
- Wenn `true`: alle `TOOL_RESULT`s eines `requestId`/Batches werden
  als Block aneinander gehängt gedrained, statt einzeln. Verhindert
  Half-Batch-Render.

### B. Drain-API erweitern

`EngineMessageService.drainInbox(processId, DrainOptions)` mit:

```java
public record DrainOptions(
    DrainOrder order,
    DrainMode mode,
    boolean groupToolResults,
    int maxBatchSize  // 0 = unlimited
) {
    public static DrainOptions fifo() { ... }
}
```

Default `DrainOptions.fifo()` für Backwards-Compat. Engines passen ihre
Aufrufstellen an.

### C. Per-Type Drain (Convenience)

Manche Engines wollen explizit "nur User-Input drainen":

```java
List<EngineMessageDocument> drainInboxFiltered(
    String processId, Set<PendingMessageType> types);
```

Use-Case: ein Plan-Phase will erst die Worker-Replies abräumen, *bevor*
sie User-Input überhaupt anfasst.

## Code-Touchpoints

| Datei | Änderung |
|---|---|
| `EngineMessageService.java` (vance-shared) | `drainInbox(id, DrainOptions)`-Overload + `drainInboxFiltered` |
| `DrainOptions.java`, `DrainOrder.java`, `DrainMode.java` (neue Klassen, vance-shared) | Records + Enums |
| `EngineMessageRepository` | Sortier-Queries pro Order. Mongo-`@Query` mit conditional sort |
| `RecipeDocument` / `recipes.yaml` | Drain-Config-Block (optional, default FIFO) |
| `RecipeResolver.applyDefaulting` | Drain-Defaults pro Engine-Default-Recipe |
| `ArthurEngine.runTurn` | Verwendet `recipe.drain()` statt `drainPending()` |
| dito `EddieEngine`, `FordEngine`, `MarvinEngine`, `Slartibartfast`, `VogonEngine`, `ZaphodEngine` | |
| `DefaultThinkEngineContext.drainPending()` | Default-Path bleibt FIFO; neuer Overload mit Options |

## Engines & Empfehlung

| Engine | Order | Mode | Begründung |
|---|---|---|---|
| Arthur | FIFO | ALL | Reactive Chat — Kontext-Reihenfolge zählt, keep simple |
| Eddie | USER_FIRST | ALL | User-Steering muss bei Hub-Engine durchschlagen |
| Ford | FIFO | ALL | Single-purpose Chat — heutiges Verhalten OK |
| Marvin | EVENTS_FIRST | ONE_AT_A_TIME | Plan-Tree, jeder Event triggert Re-Plan |
| Slartibartfast | EVENTS_FIRST | ALL | Phase-Runner, Replies sind Phase-Input |
| Vogon | FIFO | ALL | Strategy-Runner, deterministisch |
| Zaphod | FIFO | ALL | Synthesizer, kein Conflict-Potenzial |

Empfehlung sind nur **Defaults** — pro Recipe überschreibbar.

## Migration

1. Neue Klassen + erweiterte API einführen, **ohne** Default-Verhalten zu
   ändern. Bestehende `drainInbox(id)` ruft `drainInbox(id, FIFO)` auf.
2. Engine für Engine umstellen (Arthur zuerst — kleinste Surface).
3. `recipes.yaml` Defaults eintragen.
4. Pro Engine ein E2E-Test in `qa/ai-test/` (User-Input während
   Event-Storm, ONE_AT_A_TIME-Drain).

Kein Schema-Migration nötig — `PendingMessageType` bleibt unverändert,
nur die Drain-Logik wird konfigurierbar.

## Tests

- `EngineMessageServiceTest`: Order-Modi mit Mix-Inbox
- `EngineMessageServiceTest`: ONE_AT_A_TIME mit Continuation
- `EngineMessageServiceTest`: Group-Tool-Results aus mehreren Batches
- Pro Engine ein Turn-Test mit gemischter Inbox

## Offene Fragen

1. **Wie wird Group-Tool-Results gemerkt?** `requestId` auf
   `EngineMessageDocument`? Existiert das? Falls nein: Spawn-ID + Batch-Counter
   als zweites Sort-Key.
2. **Soll PEER_EVENT eine eigene Order-Klasse bekommen?** Für Hub-Engines
   ist das wichtiger als für Worker-Engines. Vermutlich: Default in
   `EVENTS_FIRST`-Klasse, aber separat optional.
3. **Soll der Drain mit Lane-Lock interagieren?** `ONE_AT_A_TIME` darf
   nicht zu Lane-Starvation führen wenn der Process pausiert wird. Continuation-Budget aus
   `planning/archive/llm-stream-idle-timeout.md` müsste das ohnehin schon abfangen
   — querprüfen.
4. **Engine-Override im laufenden Turn?** Eine Skill könnte sagen "ab
   jetzt USER_FIRST" — Aufwand vs. Nutzen unklar. Vorschlag: v1 ohne
   Runtime-Override, nur Recipe-Static.

## Out of Scope

- Echte Queue-Trennung (zwei Mongo-Collections) — der typisierte Single-
  Collection-Ansatz ist überlegen, kein Grund zu splitten.
- Pi's `followUpQueue` als separates Konzept — Vance löst das anders
  über Auto-Wakeup + Continuations.
- UI für Pending-Inbox-Sortierung in der Web-UI — eigener Featurewunsch.

## Bezug

- `packages/agent/src/agent.ts` (Pi: PendingMessageQueue mit drainMode)
- `packages/agent/src/agent-loop.ts:170-266` (Pi: outer Follow-up + inner
  Steering)
- `vance-shared/.../EngineMessageService.java:137` (heute: strikt FIFO)
- `specification/public/arthur-engine.md` (Auto-Wakeup-Pattern)
- `instructions/pi-analyse.md` (Vergleichs-Notizen)

## Was NICHT in dieses Doc gehört

- **Compaction-Trigger**: bereits gelöst in `CompactionTriggerService`
  (3-tier SOFT/HARD/EMERGENCY, model-context-aware). Kein Pi-Learning hier.
- **Errors-as-Data**: separate Frage; `ResilientStreamingChatModel`
  nutzt schon `onError`-Callback statt throw. Was die Engines oberhalb
  damit machen ist eine eigene Diskussion — entstehen Symptome, dann
  eigenes Doc.
