# Zaphod Session-Mode — Reaktiver Council-Chat

> Status: **PLAN** (nicht umgesetzt). Design für Variante „Zaphod um einen
> reaktiven Session-Chat-Mode erweitern" aus der Diskussion vom
> 2026-09-11: Der User startet eine Session mit einem Council-Recipe,
> und **jede** User-Nachricht wird deterministisch durch das Council
> getrieben — nicht per Arthur-Prompt-Discretion.
>
> Produkt-Wahrheit nach Umsetzung: `specification/public/zaphod-engine.md`
> (neuer Abschnitt), Implementierungsdoku: `readme/`. Diese Datei bleibt
> Design-Plan und Design-Historie.

---

## 0. Auslöser und Ziel

**Ist:** Zaphod ist eine Batch-Engine — Spawn mit `goal`, einmal alle Köpfe
treiben, Synthese, `closeProcess(DONE)`. Der Eintrittspfad „Session mit
Recipe booten" existiert bereits komplett (`SessionBootstrapRequest.chatRecipe`
→ `SessionChatBootstrapper.ensureChatProcess(..., chatRecipeOverride)`,
UI-Picker listet `listed: true`-Recipes, foot `FootConfig.chatRecipe`) —
funktioniert mit einem Zaphod-Recipe heute aber nicht (§1).

**Ziel:** Ein Session-Chat, bei dem

1. der Chat-Process beim Bootstrap **nicht** sofort losläuft (goal=null),
2. **jede** User-Nachricht einen Council-Lauf triggert (deterministisch,
   kein LLM-Decision-Dazwischen),
3. die Synthese als einzelne ASSISTANT-Antwort im Chat landet,
4. der Chat-Process **offen bleibt** — die Session überlebt beliebig viele
   Turns.

**Nicht-Ziel (v1):** Per-Head-Steering durch den User mitten im Lauf
(„lass den Skeptiker nochmal anders argumentieren
— zaphod-engine.md §14), **mutierende** Engine-Verbs (`//zaphod add
<head>`, `//zaphod reset`) und parallele Köpfe. Das read-only
Diagnose-Verb `//zaphod info` (§7a) ist **im Scope** — es verändert
keinen Lauf und ist die Grundlage, auf der §14-Verbs später wachsen.

---

## 1. Warum es heute nicht geht (Ist-Analyse)

| # | Hindernis | Ort |
|---|---|---|
| 1 | Chat-Process wird mit `goal=null` erzeugt; `ZaphodEngine.start()` scheduled sofort den ersten Turn → Köpfe laufen gegen einen leeren Task | `SessionChatBootstrapper.ensureChatProcess`, `ZaphodEngine.start` |
| 2 | `runTurn` verwirft User-Input: `for (SteerMessage ignored : ctx.drainPending())` | `ZaphodEngine.runTurn` |
| 3 | Nach der Synthese `closeProcess(DONE)` — der Session-Chat-Process (fixer Router-Target `"chat"`, `session.chatProcessId`) ist CLOSED, weitere Nachrichten landen in der Queue eines toten Processes (Drain status-gated), kein Re-Create-Pfad | `ZaphodEngine.runTurn` / `ThinkProcessService.appendPending` |
| 4 | Keine Re-Arm-Semantik: `ZaphodState` ist einmalig (DONE terminal, replies wachsen pro Run) | `ZaphodState` |
| 5 | Council-Recipes haben kein `listed: true` → unsichtbar im Session-Picker | `_vance/recipes/council-*.yaml` |
| 6 | Kein Greeting; `emitFinalReply` braucht `parentProcessId` (Session-Chat hat keinen — unkritisch, `runSynthesis` appended selbst in die Chat-History) | `ZaphodEngine` |

Punkte 1–4 sind Engine-Arbeit, 5 ist Recipe-Arbeit, 6 fällt mit ab.

---

## 2. Kernidee

> **Ein Session-Turn ist ein Batch-Lauf.** Die gesamte existierende
> Round-/Head-/Synthese-Maschinerik bleibt unverändert; der Session-Mode
> macht drei Dinge zusätzlich: Er **wartet** statt autostartet, er faltet
> User-Input am Turn-Boundary in ein `turnGoal`, und er **re-armt** statt
> zu terminieren.

Drei Design-Entscheidungen:

### 2.1 Mode als Recipe-Param, nicht als Heuristik

Neuer Enum `ZaphodMode { BATCH, SESSION }` in `vance-api` (neben
`ZaphodPattern`), gesetzt aus Recipe-Param `sessionMode: true` in
`start()`. **Kein** Implizieren aus `parentProcessId == null` oder
`goal == null` — die gleiche Engine bleibt per Recipe steuerbar, ein
Recipe-Edit genügt, kein Spawn-Pfad muss mitwissen. Default `BATCH`
hält alle bestehenden (auch persistierten) States kompatibel.

### 2.2 Langlebige Köpfe (Persona-Kontinuität)

Die Debate-Wiederverwendungs-Mechanik (Kopf-Process einmal spawnen,
über Rounds per `steer(...)` weiter treiben, `spawnedProcessId` bleibt)
wird auf **Turns** gehoben:

- Köpfe werden beim Session-Start einmal gespawnt und leben über alle
  Turns. Ihr Chat-History trägt die Konversation — der Optimist
  *erinnert sich*, was er letzte Turn gesagt hat. Das ist genau der
  Kontext, den frisch gespawnte Köpfe teuer per Prompt-Injection
  nachgebaut kriegen müssten.
- Pro Turn werden die Per-Turn-Felder zurückgesetzt (`status=PENDING`,
  `replies=[]`), `spawnedProcessId` bleibt.
- Ein Kopf, der in einem Turn failed (leere Reply, Drive-Error,
  Child verschwunden), wird im **nächsten** Turn neu gespawnt
  (`spawnedProcessId=null` + reset) — Turn-Failure ist nicht
  Session-Failure.
- `stop()` ruft `stopAllHeads()` (heute fehlt das in `stop()` — Batch
  räumt über die runTurn-Pfade ab; SESSION braucht es für die
  Session-Close-Kaskade).

### 2.3 Turn-Boundary-Inbox-Disziplin

Der heikle Punkt: `drainPending()` konsumiert. Eine User-Nachricht, die
**mitten** in einem Turn ankommt (während Head 2 von 3 getrieben wird),
darf nicht im laufenden Turn verschwinden oder ihn stören. Regel:

- **Turn-Start** (State nicht mid-turn): drainen, alle `UserChatInput`
  seit dem letzten Turn zu einer Frage falten (Reihenfolge
  Eingangsreihenfolge, `\n\n`-Join — analog Arthur's Inbox-Fold),
  nicht-User-Messages (ProcessEvent etc. — in SESSION nicht erwartet)
  loggen und verwerfen. **Kein User-Input → nichts tun, IDLE bleiben.**
- **Mid-turn**: **nicht** drainen, kein `scheduleTurn`-Follow-up
  anstoßen — die Nachricht bleibt in der Queue liegen. Der Lane-Turn,
  den der `ProcessSteerHandler` pro Nachricht submitted, läuft in
  `runTurn` als No-Op durch.
- **Turn-Ende** (Synthese fertig): Status auf IDLE, dann
  `thinkProcessService.pendingSize(processId) > 0` → `scheduleTurn`
  (nächster Turn nimmt die wartende Nachricht auf).

`pendingSize(String)` existiert bereits in `ThinkProcessService`.

---

## 3. State-Modell (`ZaphodState`, vance-api)

Neue Felder (alle mit Default, rückwärtskompatibel zu persistierten
Batch-States):

```
ZaphodState {
  mode              ZaphodMode      // BATCH | SESSION, aus Recipe-Param
  turnIndex         int             // 0-basiert; +1 pro gestartetem Turn
  turnGoal          String?         // gefaltete User-Frage des laufenden/letzten Turns
  … (bestehende Felder unverändert)
}
```

Semantik-Änderungen im SESSION-Mode (keine Feld-Änderungen):

- `status` DONE/FAILED bedeutet „letzter Turn fertig/fehlgeschlagen",
  nicht mehr „Process terminiert".
- `synthesis*`-Felder tragen die Synthese des letzten Turns — sie dienen
  zugleich der Synthese-Kontinuität (§6).
- `replies` pro Head sind per-Turn-Flüchtig (am Turn-Start geleert);
  die persistente Sicht jedes Head-Beitrags bleibt die eigene
  Chat-History des Head-Processes (UI-einsichtbar, überlebt Chat-
  Compaction des Session-Chats). **Der SESSION-Mode schreibt KEINE
  Draft-Dokumente** (§5).
Denkzettel: `failureReason` pro Turn am Turn-Ende ins Chat schreiben und
resetten, damit es nicht den nächsten Turn „verschmutzt".

---

## 4. Lifecycle

```
start(process, ctx):
  mode := engineParams.sessionMode ? SESSION : BATCH
  state := buildInitialState(process)          // Validierung wie bisher:
                                              // pattern + heads + maxRounds
  state.mode := mode
  wenn SESSION:
      GREETING als ASSISTANT-Chat-Message appenden   // analog Arthur.start
      updateStatus(IDLE)
      KEIN scheduleTurn                              // warten auf Input
  sonst:
      (bisheriges Verhalten unverändert)

runTurn(process, ctx):                       // eine Aktion pro Aufruf
  state := loadState
  wenn BATCH: (unverändert — inkl. DONE/FAILED → closeProcess)

  // ── SESSION ──
  wenn state.status == DONE | FAILED:              // letzter Turn abgeschlossen
      updateStatus(IDLE)
      wenn pendingSize > 0: scheduleTurn           // wartende Nachricht → neuer Turn
      sonst wenn state.status == FAILED: Fehler-Hinweis als Chat-Note
      return

  wenn state nicht mid-turn (IDLE / erster Aufruf):   // ── Turn-Boundary ──
      pending := ctx.drainPending()
      question := fold(pending als UserChatInput)     // newest last
      wenn question leer: return                      // nichts zu tun
      state.turnGoal := question
      state.turnIndex++
      heads reset: status=PENDING, replies=[], failureReason=null;
          failed/verlorene Children: spawnedProcessId=null (→ Respawn)
      state.currentHeadIndex := 0; currentRound := 0
      setTodos(kopf-item je head + 'Conclusion', alle PENDING) + emitTodosUpdated
      state.status := RUNNING; persistState()
      scheduleTurn; return

  sonst:                                           // ── mid-turn: Batch-Maschinerik ──
      NICHT drainen
      … nächsten Kopf treiben: vor dem Drive dessen Todo auf IN_PROGRESS,
          nach erfasster Reply auf COMPLETED (+emitTodosUpdated);
          vor runSynthesis das Conclusion-Item auf IN_PROGRESS
      … consensus-check: unverändert

  // Turn-Abschluss (nach runSynthesis), nur SESSION:
      state.status := DONE (oder FAILED)           // Turn-, nicht Process-Ende
      persistState()
      updateStatus(IDLE)                           // KEIN closeProcess
      setTodos([]) + finales todos-updated (leer)     // Liste zu, auch bei FAILED
      wenn pendingSize > 0: scheduleTurn

stop(process, ctx):
  stopAllHeads(state, process)                      // SESSION: Köpfe mit sterben lassen
  closeProcess(STOPPED)                            // (wie bisher)
```

Unverändert übernommen: Lane-Disziplin (eine Aktion pro runTurn),
`OrchestratorInterrupt.check` (ESC parkt mitten im Turn PAUSED; die
nächste User-Nachricht triggert den Auto-Resume im `ProcessSteerHandler`
und der Turn läuft weiter), Kopf-Tool-Restriktion
(`HEAD_ORCHESTRATION_EXCLUDES`), `restrictHeadTools`.

**Achtung, eine Kleinigkeit im bestehenden Code:** die Terminal-Checks
ganz oben im heutigen `runTurn` (`DONE → closeProcess(DONE)`) müssen
hinter die Mode-Verzweigung — im SESSION-Mode darf `DONE` nie mehr
`closeProcess` erreichen. Der `replyEmitted`-Guard bleibt Batch-only
relevant (SESSION hat keinen Parent, `emitFinalReply` no-op wie heute
schon bei fehlendem Parent).

**Steer-Content im SESSION-Mode:** `buildSteerContent` nutzt für Round 0
`state.turnGoal` statt `process.getGoal()`. Der Single-Voice-Framing-Block
(„You are ONE member of a council …") bleibt unverändert. Der Kopf sieht
die neue Nachricht + seine eigene History = Konversationskontext.

---

## 5. Was der User sieht

| Kanal | Inhalt |
|---|---|
| Chat (ASSISTANT, **interim**) | **pro Head-Antwort eine lesbare, attribuierte Notiz** (2026-09-11 Feldtest-Feedback): `**Socrates:**\n\n<reply>` als `KIND_INTERIM`-Nachricht auf dem Council-Chat-Process — live sichtbar, im Scrollback (gedimmt), aus jedem LLM-Replay/Compaction-Pfad ausgeschlossen (Frankies `persistInterimAssistantReply`-Muster). Der User liest, was jeder Kopf sagte, ohne dass es als echtes Gesprächszählpayload zählt. Die Roh-Transcripts der Head-Prozesse bleiben **silent** (neues `ThinkProcessDocument.silent`-Flag: Live-Push + Scrollback filtern sie — dort steht auch der interne Steer-Framing-Text drin, den niemand sehen soll) |
| Chat (ASSISTANT) | genau **eine** „echte" Nachricht pro Turn: die Synthese (Titel + Markdown — **ohne** den „Synthesis saved under `_zaphod-drafts/…`"-Footer, da der SESSION-Mode keine Draft-Dokumente schreibt) |
| Chat (ASSISTANT) | Greeting einmalig beim Session-Start |
| TodoList (`todos` auf dem Chat-Process) | **Turn-Fortschritt**: pro Turn eine Liste aus einem Item je Kopf („Consult the optimist", `activeForm` „Optimist is thinking…") plus einem `Conclusion`-Item. Turn-Start: Liste per `ThinkProcessService.setTodos` (atomarer Full-Replace) + `emitTodosUpdated`; pro Kopf-Wechsel `IN_PROGRESS` → `COMPLETED`; Synthese = `Conclusion`-Item. Turn-Ende (done **oder** failed): `setTodos([])` + finales `todos-updated` mit leerer Liste — das Muster, das `TodoUpdateTool` fürs saubere Plan-Verlassen schon fährt. Persistenz schlägt ephemere Progress-Frames: nach Restart/ESC-Suspend steht die Liste exakt da, welche Köpfe fertig sind. Die UI rendert die Box engine-agnostic (`PlanModeIndicator.vue`: `showTodos = todos.length > 0`) — null Frontend-Arbeit. Granularität erfüllt die Pflichtkonvention 3–8 aus plan-mode.md §4 (7 Philosophen + Conclusion = 8) |
**Keine Draft-Dokumente im SESSION-Mode (Entscheidung 2026-09-11):** Der
User sitzt direkt im Chat — Synthese (Chat-Reply) und Head-Beiträge
(Head-Process-Histories bleiben audit-lesbar via `//zaphod info`; die
lesbare Sicht ist die Interim-Notiz, s. Tabelle) sind die
redundanter vierter Abzug und müllten bei 4 Dokumenten **pro
User-Nachricht** den Projekt-Dokumentbaum zu; die komplette
Retention-Maschinerie entfällt damit (kein `draftRetentionTurns`,
kein `DocumentService.delete`-Work-Item). **BATCH bleibt unverändert**:
gespawnte Councils haben keinen direkten Chat-User, dort sind die
Drafts das etablierte Audit-Artefakt (Vogon-Phasen-Drafts parallel),
Testabdeckung existiert — an ihnen wird hier nichts geändert.

---

## 6. Synthese-Kontinuität

Der Synthesizer-Call ist stateless. Damit die Antwort einer Follow-up-Frage
die vorige Ratschlusslage kennt, bekommt die User-Message im SESSION-Mode
ab `turnIndex > 1` einen Kontext-Block:

```
[Previous council conclusion (turn <N-1>)]
Title: <synthesisTitle>
Summary: <synthesisSummary>
```

Die Köpfe brauchen den Block nicht — ihre eigene History trägt ihn.
Damit bleibt der Zuwachs pro Turn konstant klein (2 Zeilen), egal wie
lang die Session läuft.

---

## 7. Recipe-Schema und Bundled-Recipes

### 7.1 Schema-Zusatz

```yaml
params:
  sessionMode: true        # → ZaphodMode.SESSION
```

Validierung in `start()`: `sessionMode` nur zusammen mit `pattern:
COUNCIL` erlaubt in v1 (DEBATE pro Turn wäre mechanisch möglich — die
Kosten-N-to-one-Antwort ist aber ein bewusster Ausschluss; siehe §12).
`maxRounds` bleibt Batch-only.

### 7.2 Neues Bundled-Recipe `council-chat.yaml`

```yaml
- name: council-chat
  title: Council Chat
  description: |
    Interactive session where every message is evaluated by a
    three-head council (optimist, skeptic, pragmatist) and answered
    with a synthesis.
  engine: zaphod
  listed: true
  category: chat
  params:
    sessionMode: true
    pattern: COUNCIL
    heads:
      - name: optimist
        recipe: council-member
        persona: …
      - name: skeptiker
        recipe: council-member
        persona: …
      - name: pragmatiker
        recipe: council-member
        persona: …
    synthesisPrompt: |
      Summarise the three perspectives and answer the user's
      question. Structure: consensus, differences, recommendation.
  triggers:
    keywords: []          # strukturell (Session-Picker), nicht über Goal-Text
```

### 7.3 Neues Bundled-Worker-Recipe `council-member.yaml`

Kosten-Regulator: ein Ford-Recipe mit `model: default:fast` (bzw.
Tenant-Alias). Ohne ihn erben die Köpfe das teure Default-Modell —
3 Heads + Synthese **pro Nachricht** auf dem Large-Default wären ein
Quota-Brandsatz. `council-member` ist bewusst generisch gehalten
(Persona kommt aus dem Zaphod-Head), damit eigene Council-Recipes es
referenzieren können. Nicht `listed` (nicht direkt spawnbar gemeint,
`internal` ist es deshalb nicht — es darf explizit spawnbar bleiben).
Anforderung an das gebundene Modell: es muss im ModelCatalog ein
`contextWindowTokens > 0` tragen (Bundled-Einträge tun das, Auto-
Discovery schreibt ihn als Beobachtung) — sonst feuert Fords Auto-
Compaction still nie und der Kopf stirbt bei langen Sessions am
Provider-Overflow (§8).

Die bestehenden Batch-Recipes (`council-three-perspectives`,
`zaphod`, …) bleiben unverändert und ohne `listed`.

---

## 7a. Engine-Command: `//zaphod info [<kopf>]`

Read-only Diagnose-Verb nach dem Engine-Commands-Vertrag
(`engine-commands.md`): Control-Plane, kein LLM-Turn, kein Token.
Guard-Stil — **ein** Verb `zaphod` mit Subcommands im `text`-Arg,
statt eines flachen `//info` (Verb-Kollisionen sind hart erzwungen,
engine-scoped Namen sind Spec-Konvention; `//zaphod` ohne Argument
fällt auf `info` — analog `//guard` leer auf `get`).

| Aufruf | Ausgabe |
|---|---|
| `//zaphod` / `//zaphod info` | Kopf-Liste: pattern, mode (BATCH/SESSION),
| | turnIndex, round/`currentHeadIndex`, pro Kopf: name, status,
| | recipe, replies-Anzahl, `spawnedProcessId`-Name, `failureReason`
| | bei FAILED; plus Titel/Summary der letzten Synthese (falls da) |
| `//zaphod info <kopf>` | Kopf-Details: name, persona (gekürzt),
| | recipe, status, alle `failureReason`s, letzte Reply als Preview
| | (~300 Zeichen), Name des Head-Processes (Pointer für Runs-View /
| | `process_history`) |
| `//zaphod info <unbekannt>` | ERROR-Outcome: unbekannter Kopf +
| | Liste der gültigen Namen |

Handler-Design (`ZaphodCommandHandler implements EngineCommandHandler`,
Package `brain.command`):

- **`verb()` = `zaphod`**, eindeutig, Boot-Fail bei Kollision.
- **`runsOnLane() = false`** — pure Lesen, mutiert nichts. Das ist
  der Diagnose-Fall, für den das Lane-Opt-out existiert: auf der Lane
  würde das Verb genau dann blockieren, wenn ein Kopf-Turn hängt —
  also genau dann, wenn man wissen will, *welcher* Kopf hängt. State-
  Writes sind atomare Mongo-Replaces; ein bypassed Read sieht immer
  einen konsistenten letzten persistierten Schritt.
- **State-Zugang ohne Engine-Abhängigkeit:** Deserialisierung von
  `process.getEngineParams().get("zaphodState")` → `ZaphodState`
  (vance-api) via ObjectMapper — der Handler importiert die Engine
  nicht. Fehlender State / fremde Engine → ERROR-Outcome mit Meldung,
  kein Crash (Dispatch-Vertrag).
- **Modus-agnostisch:** funktioniert in BATCH und SESSION gleichermaßen —
  für gespawte Councils ist die Kopf-Liste genauso nützlich wie im Chat.
- Response: `outcome=ACK`, `message` = gerenderte Liste (menschlich
  lesbar), `value` = strukturierte Map (heads-Array mit name/status/
  recipe/replyCount/spawnedProcessId) für programmatische Konsumenten.

Spätere §14-Verbs (`//zaphod add`, `//zaphod reset`, `//zaphod steer`,
…) wachsen als Subcommands im selben Handler — dann mit
`runsOnLane() = true`, weil sie mutieren.
---

## 8. Bounds und Kosten

- **Fix pro Turn:** N Kopf-Turns + 1 Synthese-LLM-Call (Council) —
  im `council-chat`-Default also 4 Calls pro User-Nachricht. Alle Calls
  laufen ohnehin über `llmCallTracker` → bestehende Quota-/Metrik-
  Abdeckung greift ohne Zusatzarbeit.
- **Kontextwachstum — verifiziert, kein Engine-Eingriff nötig
  (2026-09-11):** Köpfe sind Ford-Worker und kompaktieren ihre eigene
  History pro Turn selbst (`MemoryCompactionService.compactIfNeeded` im
  Ford-Turn-Loop; Trigger bei 90 % des Kontextfensters laut
  `FordProperties.compactionTriggerRatio`, die letzten 10 Nachrichten
  bleiben verbatim, der Rest wird zur Summary verdichtet). Degradation
  langer Sessions ist damit sanft und by design: ältere Turns sind im
  Kopf nur noch Summary — derselbe Tradeoff wie in jedem langen
  Arthur-Chat. Einzige Bedingung: `contextWindowTokens > 0` im
  ModelCatalog, sonst feuert der Trigger still nie (§7.3). Die History
  des Zaphod-Chat-Processes selbst (Greeting + 1 Synthese pro Turn)
  wird in kein LLM-Prompt gereicht — reines UI-Scrollback, wächst nur
  in der DB wie jeder Chat.
- **Turn-Isolation:** Status/Statusflackern wie Batch (RUNNING während
  eines Lane-Turns, IDLE zwischen Turns) — die Session-UI zeigt
  „denkt nach" phasenweise pro Kopf statt pauschal.
- **Kein Turn-Cap:** ein Chat ist unbounded by design; das Quota-System
  ist der Dämpfer, kein künstliches `maxTurns`.

---

## 9. Komponenten und Dateien (Arbeitsliste)

| # | Komponente | Arbeit |
|---|---|---|
| 1 | `vance-api` `zaphod/` | `ZaphodMode`-Enum; `ZaphodState` + `mode`, `turnIndex`, `turnGoal` |
| 2 | `ZaphodEngine.start` | Mode-Auslesen, SESSION: Greeting + IDLE ohne scheduleTurn |
| 3 | `ZaphodEngine.runTurn` | Mode-Verzweigung: Terminal-Checks nur BATCH; Turn-Boundary-Fold; mid-turn no-drain; Turn-Ende IDLE + pending-Re-Check statt closeProcess |
| 4 | `ZaphodEngine.buildSteerContent` | Round-0-Goal aus `turnGoal` im SESSION-Mode |
| 5 | `ZaphodEngine.runSynthesis` | Kontext-Block „Previous council conclusion" ab Turn 2; im SESSION-Mode **kein** Draft-Write (`writeRoundDraft`/`writeDraftDocument` überspringen) und kein „Synthesis saved under …"-Footer im Chat-Reply; SESSION-Mode schreibt stattdessen pro Head-Antwort eine `KIND_INTERIM`-Notiz (`appendHeadReplyNote`) |
| 6 | `ZaphodEngine.stop` | `stopAllHeads` ergänzen |
| 7 | `ZaphodEngine` (neu, klein) | Turn-Reset-Helfer (heads reset, failed-respawn), TodoList-Wiring-Helfer |
| 8 | Bundled-Recipes | `council-chat.yaml` (listed, category chat), `council-member.yaml` |
| 9 | TodoList-Wiring | Turn-Todos setzen/ticken/clearen über `ThinkProcessService.setTodos` + `emitTodosUpdated` (§5); `todos`-Feldkommentar auf `ThinkProcessDocument` („owned by Arthur in PLANNING/EXECUTING“) auf generische Chat-Checklist-Semantik korrigieren — seit Frankie überholt, mit Zaphod endgültig; `PlanStateInitialPusher` greift unverändert (bewusst nicht engine-gefiltert, Resume-Push läuft automatisch mit) |
| 10 | `ZaphodCommandHandler` (`brain.command`) | Verb `zaphod`, read-only Subcommand `info` (§7a): `runsOnLane()=false`, State aus `engineParams.zaphodState` via ObjectMapper, ACK + message + strukturiertes `value`; ERROR bei unbekanntem Kopf / fremder Engine / fehlendem State |
| 11 | Unit-Tests | siehe §10 |
| 12 | Specs/Doku **nach** Umsetzung | `specification/public/zaphod-engine.md` (neuer §Session-Mode + §Command-Verb), `readme/zaphod-*.md`, ggf. `agent/subsystems.md`-Fallstricke |

Nicht angetastet: `SessionChatBootstrapper` (chatRecipe-Pfad passt
bereits), `ProcessSteerHandler` (PAUSED-Auto-Resume passt), Recipe-Routing
(Session-Picker ist strukturell, kein Trigger-Fall), Web-UI (Picker
rendert `listed`-Recipes generisch).

**Explizit offen gelassen:** `session.defaultChatEngine` bleibt ein
Engine-Name (Notausgang) — wer Council als Tenant-Default will, setzt
ein Tenant-Recipe `arthur`-artig um oder nutzt den Picker. Kein Code.

---

## 10. Tests

- **`ZaphodSessionModeTest`** (Unit, gemockte Services, Muster folgt
  `ZaphodHeadToolRestrictionTest`):
  1. `start` mit `sessionMode` erzeugt Greeting, kein scheduleTurn,
     Status IDLE.
  2. Turn-Boundary: eine `UserChatInput` → Turn startet, `turnGoal`
     gesetzt, heads reset, Köpfe werden mit `turnGoal` (nicht
     `process.goal`) gestriert.
  3. Turn-Ende: keine `closeProcess`-Calls, Status IDLE; `pendingSize>0`
     → scheduleTurn.
  4. Mid-Turn-Ankunft: zweite User-Nachricht während Kopf-Phase wird
     **nicht** gedraint, kein Turn-Reset; nach Turn-Ende startet Turn 2
     mit ihr.
  5. Mehrere User-Nachrichten in einem Drain → gefaltetes `turnGoal`.
  6. Head failed in Turn 1 → Turn 2 respawnt den Kopf
     (`spawnedProcessId=null`-Reset).
  7. SESSION + DONE-Status ruft nie `closeProcess`.
  8. BATCH-Regression: ohne `sessionMode` Verhalten byte-identisch
     (Terminal-Close, Auto-Start).
  9. TodoList pro Turn: Turn-Start N+1 Items (PENDING), Kopf-Wechsel
     IN_PROGRESS→COMPLETED, Turn-Ende (done und failed) `setTodos([])`
     + empty-emit; BATCH ruft setTodos nie.
 10. SESSION ruft `writeRoundDraft`/`writeDraftDocument` **nie** (keine
     Draft-Dokumente, §5); BATCH weiterhin (Regression).
- **`ZaphodStateRoundTripTest`**: persistierter Batch-State (ohne
  `mode`) deserialisiert als BATCH — alte Prozesse laufen nach Deploy
  weiter.
- **`ZaphodCommandHandlerTest`** (Unit): verb `zaphod` + `runsOnLane()=false`;
  `info` ohne Argument → Kopf-Liste (ACK, strukturiertes `value` mit
  heads-Array); `info <kopf>` → Details inkl. Head-Process-Name;
  `info <unbekannt>` → ERROR mit gültigen Namen; fremde Engine /
  fehlender `zaphodState` → ERROR, kein Crash; SESSION- und BATCH-
  State liefern beide ACK.
- **E2E (qa/ai-test, kostenbewusst):** eine Session mit
  `chatRecipe: council-chat`, zwei Nachrichten senden, asserten: zwei
  ASSISTANT-Synthesen, Session-Chat-Process nach Turn 1 nicht CLOSED,
  **keine** Dokumente unter `_zaphod-drafts/` entstanden (SESSION
  schreibt keine Drafts, §5). Nur auf Aufforderung (`wb qa`).

---

## 11. Entscheidungsweg (alle Punkte geklärt 2026-09-11)

1. ~~Progress-Channel-Format~~ — **entschieden (2026-09-11, User-Idee):** die
   `todos`-Checkliste des Chat-Processes zeigt den Turn-Fortschritt
   (§5) statt PROCESS_PROGRESS-Frames: persistente Checkliste
   (überlebt Restart/Suspend) statt flüchtiger Kanal-Events, null
   Frontend-Arbeit, Granularität erfüllt plan-mode.md §4 (3–8 Items).
2. ~~DocumentService-Delete-API~~ — **entfallen (2026-09-11):** der
   SESSION-Mode schreibt gar keine Draft-Dokumente mehr (§5), damit ist
   die Retention obsolet. (Nebenbei verifiziert: `delete(id, WriteActor)`
   existierte ohnehin — falls Batch-Drafts je aufgeräumt werden müssen,
   wäre der Weg schon da.)
3. ~~Ford-Kontextfenster der Köpfe~~ — **erledigt (2026-09-11, verifiziert):**
   Ford kompaktiert seine History selbst pro Turn (`compactIfNeeded`,
   Trigger bei 90 % des Kontextfensters, hält die letzten 10 Nachrichten
   verbatim) — Köpfe erben das als Ford-Worker, Zaphod muss nichts
   anstoßen. Rest-Bedingung (kein Code, Recipe-Anforderung): das
   `council-member`-Modell muss ein `contextWindowTokens > 0` im
   ModelCatalog haben, sonst feuert der Trigger still nie und der Kopf
   stirbt irgendwann am Provider-Overflow (graceful: Fail → Respawn im
   nächsten Turn, aber ohne Persona-Kontinuität). Details §8.
4. **Multi-User-Mentions — kein v1-Aufwand, v2-Idee vertagt (2026-09-11
   geklärt):** Der bestehende Mention-Mechanismus greift unverändert —
   `@zaphod` steht schon in der `ChatMentionParser`-Whitelist, er weckt
   den Chat-Process; in Collab-Sessions steuern mehrere User in denselben
   Fold, der die Sender-Identity (`fromUser`) mit in das `turnGoal` nimmt,
   damit Köpfe/Synthesizer auseinanderhalten, wer was gefragt hat
   (Design-Hinweis für den Fold, kein Work-Item). Vertagt: Head-Level-
   Mentions (`@council-skeptiker`) — der Parser adressiert heute nur den
   Process, Head-Namen sind Recipe-dynamisch, und Per-Head-Routing bricht
   das v1-Versprechen „jede Nachricht → ganzes Council → Synthese“
   (welches Reply-Format für Ein-Kopf-Antworten?). Semantisch ist es
   eine Facette von zaphod-engine.md §14 „User-Steering“ — beides
   zusammen designen, statt jetzt eine Einzel-Lösung vorzuziehen.

---

## 12. Verworfene Wege

- **Arthur-Recipe mit „route alles durchs Council"-Prompt.** Funktioniert
  heute ohne Code, ist aber LLM-Discretion — genau das Nicht-Deterministische,
  das der Anwendungsfall ausschließen soll. Zudem doppelter LLM-Stack
  (Arthur-Turn + Council) pro Nachricht.
- **Zaphod-Child pro Nachricht, Chat-Engine bleibt Arthur** (Trillian-
  artiger Bootstrap-Hook). Deterministisch, aber: Arthur-Antwort + Council-
  Synthese konkurrieren um die gleiche Chat-Antwort, und die Köpfe würden
  pro Nachricht frisch gespawnt — Persona-Kontinuität und Konversations-
  kontext müssten per Prompt-Injection nachgebaut werden. Mehr Moving
  Parts für dasselbe Ergebnis.
- **`sessionMode` aus `goal == null` implizieren.** Magic-Pfad; ein Batch-
  Spawn ohne Goal (Fehlerfall) würde still zum Chat-Mode mutieren.
- **DEBATE pro Turn in v1.** Mechanisch gratis (Turn = Run), aber bis zu
  `maxRounds`×N Kopf-Turns + Konsens-Checks **pro Nachricht** — Kosten-
  Profil, das erst mit Erfahrung aus dem Council-Chat justiert werden
  sollte. Der Mode-Parameter schließt es später ein, ohne Schema-Änderung.
- **Turn-History im ZaphodState persistieren** (alle turnGoals/replies
  akkumulieren). Doppelt gehalten (Kopf-Histories + Chat-History sind die
  Wahrheit), sprengt `engineParams`-Embedding bei langen Sessions —
  zaphod-engine.md §14 „Persistierte Round-Histories" warnt für Rounds
  schon heute.
- **Draft-Dokumente pro Turn im SESSION-Mode** (`_zaphod-drafts/…/
  turn-<N>/`, anfangs im Plan vorgesehen inkl. keep-last-N-Retention).
  Verworfen 2026-09-11: der User sitzt direkt im Chat — Synthese-Reply
  und Head-Process-Histories (UI-einsichtbar, compaction-fest) decken
  Audit ab; 4 Dokumente pro User-Nachricht müllten den Projekt-
  Dokumentbaum, und die Retention hätte eigenes Engine-Werk erfordert.
  BATCH unverändert — dort sind Drafts das Artefakt (§5).
- **Stille Heads ohne lesbare Head-Ausgaben** (erste Silent-Iteration,
  2026-09-11 im Feldtest verworfen): die Roh-Transcripts der Heads via
  `silent`-Flag aus Chat zu filtern, ohne eine lesbare Ersatzfläche, war
  zu viel Stillstand — der User will sehen, was jeder Kopf sagt.
  Behalten: `silent` gegen die Roh-Transcripts (interner Steer-Framing);
  ergänzt: attribuierte `KIND_INTERIM`-Notizen pro Head-Antwort (§5).
