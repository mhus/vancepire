# Vogon × Magrathea — eine Mechanik, zwei Aufgaben

Status: **Gebaut (A–J), `./wb build` grün.** Die Zielarchitektur (§3) steht wie beschrieben; wo die
Umsetzung vom Konzept abweicht, steht es in §15. Die offenen Punkte in §13 sind teils entschieden —
siehe ebenfalls §15.

**Vogon bleibt eine eigene Engine mit eigener Spec.** Was verschwindet, ist der zweite Runner
darunter — nicht der Begriff, nicht die Rolle und nicht das Dokument (§9).

> **Leitsatz: sauber, nicht schnell.** Wo dieser Plan zwei Wege kennt, ist der einfachere nur dann
> der richtige, wenn er auch der korrekte ist. Ein Zähler, der in der zweiten Runde falsch zählt,
> eine Emission, die nachträglich zurechtgebogen wird, ein Kompatibilitätspfad, der „erstmal" bleibt
> — das sind die Formen, in denen Tempo hier Schulden macht. Die Etappen (§10) sind entsprechend
> geschnitten: jede ist abgeschlossen, keine liefert eine Hälfte, die eine spätere gerade rückt.

## 0. Problem

Vogon und Magrathea sind mechanisch dieselbe Sache in zwei Implementierungen: eine deklarative
State-Machine in YAML, mit Frozen Snapshot beim Start, Gates auf Inbox-Items, `bounds`, Sub-Spawn
von Recipes, Variablen-Substitution und Verzweigung nach Outcome. Wer die beiden YAML-Formate
nebeneinanderlegt, sieht zweimal dasselbe Genre in unterschiedlicher Grammatik.

Die **Aufgaben** sind trotzdem verschieden (§3.4), und man sieht es daran, dass die Lücken exakt
komplementär sind:

| | hat | fehlt |
|---|---|---|
| **Magrathea** | Retry, ErrorKind, Timer, Shell/Tool/Script | Zähler, Scorer, Decider |
| **Vogon** | Zähler, Scorer, Decider | Retry, ErrorKind, Timer, Shell/Tool/Script |

Das ist kein beidseitiges Versäumnis, sondern zweimal jemand, der gebaut hat, was seine Aufgabe
verlangt. Am deutlichsten dort, wo beide dasselbe Wort benutzen: **Magratheas Schleife ist ein
Retry** — dasselbe nochmal, weil es technisch fehlschlug. **Vogons Schleife ist eine Iteration** —
nochmal, weil es besser werden soll. Deshalb braucht das eine `maxAttempts` + `backoffSeconds` und
das andere einen Zähler und einen Scorer.

Was daraus folgt: jede Fähigkeit der geteilten Mechanik muss heute zweimal gebaut werden. Magrathea
hat Fristen, Watchdog, Retry, Cross-Pod-Recovery, Run-Sicht und Flow-Diagramm; Vogon hat davon
nichts. Das sind Dauerkosten für eine Verdopplung, die keiner Aufgabe dient.

Ziel: **ein** Runner unter beiden Aufgaben. Nicht ein Begriff für beide.

## 1. Bestandsaufnahme

### 1.1 Vogon

| | |
|---|---|
| Code | `vance-brain/.../brain/vogon/` — 9 Klassen, ~4.035 Zeilen; `VogonEngine` allein 1.965 |
| DTOs | `vance-api/.../api/vogon/` — 15 Records (`PhaseSpec`, `GateSpec`, `CheckpointSpec`, `LoopSpec`, `ScorerSpec`, `DeciderSpec`, `BranchAction`, `ResultSpec`, `StrategySpec`, `StrategyState`, …) |
| Zustand | mutable auf dem ThinkProcess: `engineParams.{strategy, strategyPlanYaml, strategyState}` |
| Antrieb | eigener Lane-Turn; Worker synchron über `spawnAndAwaitWorker` → `driveWorkerTurn` → `laneScheduler.submit(child).get()` |
| Tool-Pool | **leer** (`allowedTools() == Set.of()`) — Vogon entscheidet deterministisch, ruft selbst kein Modell |
| Bundled | eine Strategie (`_vance/strategies/waterfall.yaml`), ein Recipe (`waterfall-feature.yaml`) |
| Tests | 9 Unit-Klassen unter `brain/vogon/`, ein E2E (`VogonInlinePlanTest`) |
| Lücken | §2.8 Escalation ist Stub (`"sub-strategy spawn not yet implemented"`); keine Fristen, kein Watchdog, kein Retry, kein Flow-Diagramm |

### 1.2 Magrathea

| | |
|---|---|
| Code | `brain/magrathea/` 35 Klassen, `shared/magrathea/` 20, `api/magrathea/` 15 |
| Zustand | append-only `magrathea_journal`, projiziert über `MagratheaStateProjector`; Tasks in `magrathea_tasks` |
| Antrieb | `MagratheaTaskClaimer` (2 s) → `MagratheaProjectLane` → `MagratheaTaskExecutor` → `MagratheaTypeExecutor`; Completion über Listener |
| SPI | `MagratheaTypeExecutor`: `type()` + `execute(ctx) → Optional<TaskOutcome>` — `empty()` heißt „Completion kommt später" |
| Kontext | `MagratheaTaskContext` (record): tenant/project/runId/taskId/startedBy/workflow/state/params/vars — **kein** `sessionId`, **kein** `parentProcessId` |
| Session | `MagratheaSessionResolver` legt pro Run `_magrathea_<runId>` an (`system=true`, Profil `SCHEDULER`, `userId = startedBy` bzw. `@system`) |
| Betrieb | Reclaim (60 s), Timer-Scanner, Watchdog (stündlich, master-only), Typ-Default-Fristen |
| Lücken | kein Zähler, keine Score-Konvention, kein Rückkanal an einen Prozess, keine Prozess-Eigenschaften (§4.6) |

### 1.3 Die entscheidende Beobachtung

`MagratheaStateSpec` trägt die typspezifischen Felder als `Map<String, Object> spec` **verbatim aus
dem YAML**. Ein neuer Task-Typ oder ein neuer Block auf einem bestehenden Typ braucht deshalb keine
Änderung an Parser, Journal oder Persistenz — nur einen Executor. Das ist der Grund, warum dieser
Merge überhaupt in vertretbarer Größe machbar ist.

## 2. Die Trennlinie ist Besitz, nicht Verbindung

Naheliegend, aber falsch: „Vogon-Tasks brauchen eine Session, Magrathea hat keine." Magrathea hat
eine — `_magrathea_<runId>`. Eine Prüfung auf *Session vorhanden* würde nie feuern.

Ebenfalls falsch: „der Client ist verbunden." Das ist eine Momentaufnahme. Sie ist beim Start
zufällig wahr oder falsch und wechselt während des Laufs beliebig oft. Ein Gate, das darauf prüft,
macht denselben Plan mal lauffähig und mal nicht.

Das Warten selbst ist verbindungsunabhängig, und das ist bereits so gebaut: Vogon blockiert keinen
Thread, sondern geht auf `BLOCKED`, legt sein `pendingCheckpoint` in den State und wartet auf ein
`appendPending`. Ob der Mensch dazwischen offline war, spielt keine Rolle — die Inbox macht es
genauso (`NotificationDispatcher`: Push wenn online, sonst Pending-Summary beim nächsten Resume).

Die stabile, beim Start bestimmbare und über die Laufzeit unveränderliche Eigenschaft ist:

> **Gehört dieser Lauf zu einer Session mit einem menschlichen Owner** (`SessionDocument.system == false`),
> **und gibt es einen Parent-Prozess, der ihn vertritt?**

| Capability | Bedeutung | Vogon | Magrathea |
|---|---|---|---|
| `USER_SESSION` | Es gibt eine nicht-System-Session mit einem menschlichen Owner. | ja | nein |
| `PARENT_PROCESS` | Es gibt einen ThinkProcess, der auf ein Ergebnis wartet und den Lauf nach außen vertritt. | ja | nur bei Sub-Runs |

## 3. Zielarchitektur

### 3.1 Ein Substrat: das Journal

Vogons mutable `strategyState` verschwindet, das Journal bleibt. Nicht aus Geschmack: Run-Sicht,
Reclaim, Watchdog und Audit hängen am Journal, und ein mutabler Snapshot ist daraus jederzeit
ableitbar und cachebar. Umgekehrt geht es nicht — aus einem überschriebenen Feld lässt sich keine
Historie rekonstruieren.

### 3.2 Ein Antrieb: event-getrieben, mit lokalem Fast-Path

Vogon treibt Worker synchron (`submit().get()`), Magrathea gibt die Lane frei und wird von einem
Listener geweckt. Nur eines kann bleiben, und der synchrone Weg ist der schlechtere: er überlebt
keinen Pod-Wechsel sauber (die Wiederaufnahme-Logik in `VogonEngine` — „existierender Worker
gefunden, nicht neu spawnen" — ist genau dafür da) und er ist der Grund, warum die
Sub-Strategy-Eskalation bis heute Stub ist.

Der Preis wäre Latenz: fünf Phasen à 2 s Claim-Tick statt eines Lane-Durchlaufs. Der ist vermeidbar,
und zwar aus einem Grund, der über die Latenz hinausgeht: **der `TaskClaimer` ist ein
Recovery-Scanner, und Recovery ist die falsche Rolle für einen Antrieb.** Dass ein Pod einen Task
auf `PENDING` setzt, um ihn zwei Sekunden später selbst wiederzufinden, ist ein Umweg über einen
Mechanismus, der für den Fall gedacht ist, dass genau dieser Pod stirbt.

Legt der Pod, der die Completion verarbeitet, den Folge-Task direkt auf seine eigene `ProjectLane`,
gibt es Journal-Persistenz *und* Durchlauf in Millisekunden, und der Claimer tut wieder, wofür er da
ist: einsammeln, was liegen geblieben ist. Die Idempotenz-Garantie (`appendIfAbsent` auf
`TaskResultRecord`) trägt das bereits — sie ist die Bedingung dafür, dass ein doppelter Anlauf
harmlos bleibt. Eine eigene, unabhängige Etappe.

Dieser Fast-Path nützt Magrathea auch ohne den Merge.

### 3.3 Capabilities am Task-Typ, geprüft beim Start

`MagratheaTypeExecutor` bekommt eine Default-Methode:

```java
default Set<RunCapability> requires() { return Set.of(); }
```

Der Run bringt sein Capability-Set beim Start mit. `MagratheaWorkflowService.startResolved` läuft
einmal über alle States des Plans, bildet die Vereinigung der `requires()` und vergleicht.

**Fail-fast beim Start, nicht in State 7 am Mittwoch.** Ein Plan, der einen menschlichen Owner
verlangt und headless gestartet wird, wird beim `start()` abgelehnt. Das ist konservativ — es
verbietet auch einen Zweig, der vielleicht nie betreten würde. Die Alternative ist ein Plan, der je
nach genommenem Pfad läuft oder stirbt, und das ist die schlechtere Eigenschaft: der Fehler
erscheint dann dort, wo niemand mehr zuschaut.

> Marvin beantwortet dieselbe Frage heute zur **Laufzeit** und schlechter: `spawnUserInputSibling`
> prüft `ctx.userId() == null` und lässt den Knoten mitten im Lauf scheitern
> (`"NEEDS_USER_INPUT requires session-owner userId; none resolved"`). Genau der Fall, den die
> Start-Validierung vermeidet — Marvin könnte später davon profitieren.

**Escape über `catch:`.** Wer den Fall behandeln *will*, deklariert am State
`catch: { capability_missing: <state> }`. Dann ist es ein regulärer Outcome im bestehenden
`MagratheaErrorKind`-Vokabular statt eines Startfehlers, und die Validierung lässt den Plan durch.
Wer den Fehler abfängt, darf ihn haben.

### 3.4 Zwei Aufgaben — und warum die Mechanik trotzdem teilbar ist

Die Rollen unterscheiden sich darin, **wer den Fortschritt trägt**:

- Bei **Magrathea trägt der Plan den Fortschritt**, die Tasks liefern Werte. Der Plan ist die
  Wahrheit; ein Task ist gelungen oder nicht, und Erfolg ist ein Exit-Code. Das Produkt ist ein
  Effekt in der Welt.
- Bei **Vogon trägt die Modellarbeit den Fortschritt**, der Plan hält sie in Form. Ob ein Schritt
  gelungen ist, ist selbst eine Beurteilung — Erfolg ist eine Qualität. Das Produkt ist ein Ergebnis
  von Denkarbeit, das an jemanden zurückgeht.

Das ist keine Konfigurationsdifferenz, und es ist auch der Grund, warum Vogon **keine Recipe** sein
kann: Recipes konfigurieren, was eine Engine tut — sie können nicht bestimmen, *was beim Spawn
gebunden wird*. Genau das ist hier der Unterschied (Session, Parent-Prozess), und aus der Bindung
folgen Fähigkeiten, die ein Parameter nicht herbeiführt.

**Die Abgrenzung zu Marvin ist dabei wichtig, weil sie erklärt, warum der Merge überhaupt geht.**
Marvin ist eine Think Engine im vollen Sinn: er plant seinen Task-Tree per Modell-Call, expandiert
ihn dynamisch, entscheidet unterwegs — und hat entsprechend einen eigenen Tool-Pool
(`whoami`, `recipe_list`, `manual_read`, `web_search`, …). Vogon fährt einen vorab geschriebenen
Plan ab und entscheidet nichts; sein `allowedTools()` ist leer und bleibt leer.

Vogon ist damit **mechanisch näher an Magrathea als an Marvin**. Was ihn zur Think Engine macht, ist
nicht sein eigenes Denken, sondern woran er hängt und wofür seine Schritte da sind. Bei Marvin wäre
dieselbe Zusammenlegung nicht möglich.

### 3.5 Vogon als Adapter

`VogonEngine` bleibt eine `ThinkEngine` und schrumpft auf:

- `start()` startet einen Run mit `parentProcessId = process.getId()` und der User-Session des
  Prozesses; Capabilities `{USER_SESSION, PARENT_PROCESS}`.
- `runTurn()` reicht gedrainte `UserChatInput`-Nachrichten an ein wartendes Gate des Runs weiter
  (§4.1).
- Der terminale Record schließt den Prozess; das Ergebnis geht über `summarizeForParent` an den
  Parent (§4.4).

Was ein Recipe ausdrückt, ändert sich kaum:

```yaml
- name: waterfall-feature
  engine: vogon
  params:
    workflow: waterfall        # statt strategy:
```

## 4. Was neu gebaut werden muss

### 4.1 Gate: Parent-Vertretung und zweiter Antwortweg

**Es gibt kein `via:`-Feld und keinen Chat-Zusteller.** Ein Vogon-Gate stellt seine Frage nicht im
Gespräch — Vogon ist kein Agent, er sitzt nicht im Chat, er hängt darunter. Marvin macht es genauso:
`spawnUserInputSibling` erzeugt einen `USER_INPUT`-Knoten, der ein Inbox-Item wird, und redet nicht
selbst.

Das Gate erzeugt also **immer** ein Inbox-Item, in beiden Betriebsarten. Was im Vogon-Betrieb
dazukommt, sind zwei additive Eigenschaften, beide gebunden an `PARENT_PROCESS`:

1. **Vertretung nach außen.** Zusätzlich zum Inbox-Item geht ein `ProcessEvent(BLOCKED)` an den
   Parent-Prozess. Der Parent (typisch Arthur) kann den User im Chat darauf hinweisen — der Lauf
   selbst tut das nicht. Der `ParentNotificationListener` macht das heute schon für Vogon.
2. **Zweiter Antwortweg.** Neben der strukturierten Inbox-Antwort wird ein vom Parent
   durchgereichter `UserChatInput` als Antwort akzeptiert, ausgewertet über den Vogon-Klassifikator:
   `APPROVAL` per Wortliste (`ja`/`ok`/`weiter` → approved), `DECISION` per Options-Match,
   `FEEDBACK` als Volltext. Passt nichts, bleibt das Gate offen und die Frage wird wiederholt.

Beides ist deutlich weniger Bauarbeit als ein eigener Zusteller, und es ist die ehrlichere
Modellierung: derselbe Wartepunkt, nur mit einem Fürsprecher davor.

**Fristen gelten unverändert**: ein Gate ist ein Gate, `vance.magrathea.default-gate-timeout` (7 d)
und der Watchdog dahinter greifen. Das ist ein Gewinn — ein Vogon-Checkpoint, den nie jemand
beantwortet, wartet heute unbegrenzt.

### 4.2 Zähler

Der einzige Vogon-Primitiv ohne Magrathea-Entsprechung. Magrathea kann Rückkanten ziehen, aber
nichts zählen — es gibt keinen Increment-Ausdruck, nur `storeAs` durch einen Task.

Kein neuer Task-Typ. Ein Feld am State genügt:

```yaml
writer:
  type: agent_task
  enterCounter: writer_rounds     # Dispatcher inkrementiert beim StateEnteredRecord
  …

check_rounds:
  type: condition_task
  transitions:
    - if: "#state['writer_rounds'] >= 5"
      to: escalate
    - else: writer
```

Der Zähler ist eine gewöhnliche Variable (`VarRecord`), lesbar über die bestehende SpEL. Vogons
`maxIterations` + `onMaxReached: escalate|exit_ok|exit_fail` ist damit als Transition ausdrückbar,
ohne dass ein zweites Kontrollfluss-Konzept neben `on:`/`catch:` entsteht.

### 4.3 Scorer und Decider — als Outcome, nicht als Verzweigung

Vogons Scorer/Decider bringen zwei Dinge mit: eine Auswertung des Worker-Outputs (Schema- bzw.
Token-Prüfung mit `maxCorrections`-Reprompt) und eine Verzweigung (`cases:` mit
`BranchAction`-Liste). Nur das Erste fehlt Magrathea. Das Zweite **ist** Magratheas
Transition-Mechanik — `on:` ist bereits ein Switch über einen String.

Deshalb kein neuer Task-Typ, sondern ein optionaler Block auf `agent_task`, der den **Outcome**
bestimmt:

```yaml
lector:
  type: agent_task
  recipe: ${params.lectorRecipe}
  decide:                        # Outcome = das klassifizierte Token
    options: [unambiguous, ambiguous, contradictory]
    maxCorrections: 2
  storeAs: outline_clarity
  on:
    unambiguous:   write
    ambiguous:     ask_human
    contradictory: rebuild
```

```yaml
lector:
  type: agent_task
  score:                         # Outcome = das getroffene Band
    schema: { score: float, summary: string, issues: array }
    bands:
      - { atLeast: 0.7, outcome: approved }
      - { atLeast: 0.2, outcome: revise }
      - { default: true, outcome: rejected }
    maxCorrections: 2
  storeAs: lector                # volles Objekt in die Variablen
  on: { approved: publish, revise: writer, rejected: escalate }
```

Der Score-Vertrag `[0.0, 1.0]` bleibt und wird validiert — er ist der Grund, warum Schwellen über
Recipes hinweg vergleichbar sind.

Damit fällt Vogons gesamtes `BranchAction`-Vokabular ersatzlos weg; es ist bereits ausdrückbar:

| `BranchAction` | Magrathea-Entsprechung |
|---|---|
| `setFlag` | `storeAs` + Variable |
| `jumpToPhase` | `on:` / `catch:` auf den Zielstate |
| `exitLoop: ok` | `on:` auf den State hinter der Schleife |
| `exitLoop: fail` | `on:` auf ein `terminal` mit `outcome: failure` |
| `exitStrategy` | `on:` auf ein `terminal` |
| `escalateTo` | `workflow_task` |
| `pause` | `gate_task` |
| `notifyParent` | §4.4 |

### 4.4 Rückkanal an den Parent-Prozess

Auf der ThinkEngine-Seite existiert der Mechanismus bereits:
`ThinkEngine.summarizeForParent(process, eventType) → ParentReport`, von Marvin überschrieben
(Root-WORKER-Ergebnis, Fallback Child-Roll-up). Was fehlt, ist die Magrathea-Seite.

`MagratheaWorkflowService.start` bekommt neben `parentMagratheaProcessId` ein
`parentThinkProcessId` (plus die Session, in der der Run läuft). Beim terminalen Record: wenn
gesetzt, geht der `result:`-Block an den Parent — dieselbe Semantik wie heute
`VogonEngine.emitFinalReply`, inklusive Typ-Erhaltung im Payload und `onFailure:`-Zweig.

Das ist der Punkt, an dem ein Arthur einen Lauf spawnen und die Antwort im Chat bekommen kann.
Heute ist `workflow_start` fire-and-forget und liefert nur eine `workflowRunId`.

### 4.5 Kontext-Erweiterung

`MagratheaTaskContext` bekommt `@Nullable String sessionId` und `@Nullable String parentProcessId`.
Die Session-Auflösung wandert aus `AgentTaskExecutor` in den Dispatcher — im Vogon-Betrieb ist sie
gegeben, sonst kommt sie weiter aus `MagratheaSessionResolver`.

### 4.6 Prozess-Eigenschaften: was Vogon als ThinkProcess behält

Vogon ist mehr als ein Workflow-Lauf, aber weniger als ein Agent. Die Liste dessen, was daraus
folgt, ist kurz — und fast alles davon ist Spawn-Zeit, nicht Laufzeit. Marvin ist die Vorlage:

**Kontext-Vererbung ist ein Prompt-Wrap, keine Kopplung.** `inheritContext` kommt als Recipe-Param
in `engineParams`, wird zu `InheritLevel` geparst (`None` / `SummaryOnly` / `All` /
`ByStrength(min)` / `Last(n)`), und `ParentContextSpawnHelper.wrap(raw, callerProcessId, prompt)`
hängt einen `## Parent context`-Block vor den Worker-Prompt. Gibt es nichts zu vererben, kommt
stattdessen ein Einzeiler, der auf `process_history_text` verweist — Pull statt Push. Für uns:
`AgentTaskExecutor` liest ein `inheritContext:` aus der State-Spec und ruft den Helper. **Ein
Aufruf**, kein Substrat-Thema. Ohne das wäre ein Denk-Plan eine Pipeline, deren Schritte nichts
voneinander wissen außer den durchgereichten Variablen.

**Fortschritt in die Session.** Marvin meldet über
`progressEmitter.emitStatus(process, StatusTag.DELEGATING, …)`, woran er gerade ist. Ein
Magrathea-Run meldet nichts, und für einen Cron-Lauf ist das richtig. Im Vogon-Betrieb sieht der
User sonst ein stummes „läuft" — deshalb emittiert der Dispatcher bei gesetztem
`parentThinkProcessId` pro State-Eintritt einen Status.

**Was Vogon ausdrücklich nicht bekommt**, weil er kein Agent ist: einen eigenen Tool-Pool
(`allowedTools()` bleibt leer), eine eigene Chat-Historie, eine Memory-Kaskade für sich selbst. Er
denkt nicht, also braucht er kein Gedächtnis — seine Worker brauchen eines, und das bekommen sie
über den Wrap oben.

Aus dem Lifecycle kommt der Rest ohne Zutun: Prozessbaum-Sichtbarkeit, Suspend-Kaskade, Stop.

## 5. Keine Migration

**Vorgabe: es wird kein Migrationscode geschrieben.** Weder für Daten noch für Dokumente noch für
laufende Prozesse. Das ist keine Sparmaßnahme, sondern die Bedingung, unter der der Umbau klein
bleibt: jeder Kompatibilitätspfad hält beide Welten am Leben und macht aus dem Merge eine
Erweiterung.

Konkret:

- **Keine `SchemaMigration`-Klasse.** Weder für `magrathea_journal` noch für ThinkProcess-`engineParams`.
  Das Journal-Schema wird additiv erweitert (neue Record-Felder, neue Var-Keys); alte Records bleiben
  lesbar, ohne dass jemand sie anfasst.
- **Kein Konverter Strategie → Plan.** Die eine gebundelte `waterfall.yaml` wird von Hand neu
  geschrieben. Autorenarbeit an einer Datei, kein Code, der danach für immer im Baum steht.
- **Kein Lese-Pfad für das alte Schema.** `StrategyResolver` und `api/vogon/*` fallen ersatzlos.
  Ein zweiter Parser mit Deprecation-Warnung würde die Ersparnis auffressen und die Frage „welche
  Grammatik gilt?" offen halten.
- **Kein Lazy-Upgrade laufender Prozesse.** Vogon hat heute so etwas (`strategy:` ohne
  `strategyPlanYaml` → beim ersten `runTurn` nachziehen); nichts davon wird nachgebaut.
- **Laufende Vogon-Prozesse werden beim Deploy von Etappe H beendet**, nicht überführt. Sie sterben
  mit dem Code, der sie fahren kann — danach gibt es keine Engine mehr, die ein `strategyState`
  interpretiert. Vertretbar, weil Vogon-Läufe als Worker gestartet werden, kurzlebig sind und Vogon
  heute praktisch nur über das eine gebundelte Recipe erreichbar ist.

**Deploy-Vorbedingung für Etappe H:** vorher prüfen, ob Vogon-Prozesse laufen
(`ThinkProcessDocument` mit `engineName = vogon`, Status nicht `CLOSED`), und sie auslaufen lassen
oder stoppen. Betriebshandlung, kein Feature.

Projekt-eigene Strategien unter `_vance/strategies/` sind ebenfalls Betriebssache: wer welche hat,
schreibt sie neu. Vor Etappe H einmal erheben, ob es überhaupt welche gibt.

## 6. Eine Grammatik, ein Inventar

Magratheas Grammatik gewinnt (`states:` / `on:` / `catch:`), weil sie die reichere ist und weil
Kind-Validierung (`WorkflowKindHandler`), Flow-Ansicht, Run-Sicht und `startFromDocument` daran
hängen. Vogon-Pläne bekommen dadurch Diagramm und Validierung geschenkt.

**Das Task-Inventar bleibt offen — beide Aufgaben dürfen alle Typen.** Ein Denk-Plan, der
zwischendurch ein Skript laufen lässt, um Zahlen zu holen, ist legitim; ein nächtlicher Report, der
ein Modell bewerten lässt, ebenso. Die Rollentrennung aus §3.4 ist ein **Leitbild für Autoren**, kein
Validator.

Der Grund ist nicht Bequemlichkeit: die Grenze ließe sich nicht sauber ziehen. „Kein Systemzugriff im
Denk-Plan" ist falsch, „Systemzugriff ist nicht der Zweck" ist richtig — aber das ist eine Aussage
über Absicht, und Absicht lässt sich nicht in eine Typ-Liste übersetzen. Eine Regel, die man nicht
sauber ziehen kann, richtet als Verbot mehr Schaden an als als Empfehlung: sie blockiert legitime
Fälle und wird ohnehin umgangen.

**Hart erzwungen wird nur, was ohne die Bindung nicht funktioniert** — die Capabilities aus §3.3.
Das ist „kann nicht", nicht „darf nicht": ein Task, der einen Parent-Prozess braucht, hat ohne einen
niemanden zum Vertreten. Alles Weitere ist Führung, und ihr Ort ist der Architekt-SHAPE (§7) und die
Spec (§9), nicht die Start-Validierung.

## 7. Slartibartfast-Architekt

Slartibartfast erzeugt beide Artefakt-Typen über die `SchemaArchitect`-SPI, mit je einem Preset.
**Beide bleiben.** Einen Plan für Denkarbeit zu entwerfen und eine Automation zu entwerfen sind zwei
Autoren-Aufgaben mit verschiedenen Fragen an den Nutzer — der Größenunterschied der beiden SHAPE.md
(309 vs. 142 Zeilen) ist kein Altlast-Artefakt, sondern inhaltlich begründet.

`VogonArchitect` wird also **umgestellt, nicht gestrichen**: gemeinsame Syntax-Validierung mit
`MagratheaArchitect`, aber eigener Prompt und eigener SHAPE. Da das Inventar offen ist (§6),
unterscheiden sich die beiden Presets **rein inhaltlich** — welche Muster sie vorschlagen, welche
Fragen sie stellen, worauf sie den Autor stoßen. Genau dort gehört die Rollentrennung hin.

| Stelle | Was passiert |
|---|---|
| `OutputSchemaType.VOGON_STRATEGY` | → **`VOGON_PLAN`** (entschieden). Meint das neue Schema. Es ist **der Default** (`RecipeDraft`, `ArchitectState`, `SlartibartfastEngine`-Fallback), das Rename betrifft also drei sichtbare Stellen plus Tests |
| `VogonArchitect.validateDraftShape` | von `StrategyResolver.parseStrategy` auf `MagratheaWorkflowLoader.validateYaml` umstellen; `RULE_VOGON_STRATEGY_PARSES` → `RULE_VOGON_PLAN_PARSES` |
| `RULE_VOGON_WORKER_RECIPES_EXIST` | bleibt — prüft künftig die `recipe:` der `agent_task`-States statt der Phasen-Worker |
| `VogonArchitect.persistsAtFlatPath` / `outputPathSegment` | angleichen an `MagratheaArchitect`; Vogon-Pläne landen künftig ebenfalls unter `_vance/workflows/` (eine Cascade, §6) |
| `GatheringPhase` | Preset-Mapping bleibt (`VOGON_STRATEGY → vogon-architect`) |
| `manuals/slartibartfast.md` | Auswahl-Heuristik neu formulieren: nicht mehr „Retries/Sub-Workflows → magrathea", sondern nach der Aufgabe aus §3.4 |
| `vogon-architect/SHAPE.md` | **umschreiben**: die Primitive-Namen ändern sich (Phase→State, Loop→Zähler+Transition, Scorer-Cases→`score:`-Bänder), die Muster bleiben |
| `magrathea-architect/SHAPE.md` | weitgehend unverändert |
| Slart-Tests | `ValidatingPhaseTest`, `PersistingPhaseTest`, `GatheringPhaseTest`, `FramingPhaseTest`, `SlartibartfastEngine*Test` — Fixtures auf die neue Grammatik |

Ob der Architekt einen erzeugten Vogon-Plan auch gleich als Worker starten darf, ist §13.4.

## 8. Run-Sicht

Heute erscheint ein Vogon-Lauf über `ThinkProcessRunSource`, weil `VogonEngine.planShaped()` `true`
liefert. Nach dem Merge ist der Vogon-Prozess nur noch die Hülle; der Lauf mit Schritten, Variablen
und Ergebnis ist der Run darunter.

**Entscheidung: aufgeben, nicht doppelt zeigen.** `VogonEngine.planShaped()` wird `false`. Der
Prozess verschwindet aus `ThinkProcessRunSource`, der Lauf erscheint über `MagratheaRunSource`.
Beides zu zeigen wäre schlechter als eines: derselbe Lauf zweimal, einmal mit Phasen und einmal mit
States, und der Nutzer müsste raten, welche Ansicht die echte ist.

Damit dabei nichts verlorengeht:

- **Vogon-Läufe müssen unterscheidbar bleiben.** Weil die Aufgaben verschieden sind (§3.4), ist ein
  Denk-Lauf neben Cron-Läufen ohne Kennzeichnung schlicht falsch — das ist eine Anforderung, keine
  Erwägung. Ob es ein eigener `source`-Wert, ein Feld auf `RunSummaryDto` oder der Session-Link
  (unten) trägt, ist §13.5.
- **Absprung zur Session.** `RunDetailDto` hat bereits `links: List<RunLinkDto>`
  (`label`/`rel`/`target`) — `MagratheaRunSource` gibt einen Session-Link aus, wenn der Run einen
  `parentThinkProcessId` hat. Kein DTO-Umbau.
- **`waitingOnInboxItemId` trägt weiter.** Da ein Vogon-Gate immer ein Inbox-Item erzeugt (§4.1),
  entsteht hier — anders als in der früheren `via: chat`-Fassung — keine Lücke.
- **Autorisierung.** `RunSource` verlangt ausdrücklich, dass eine Quelle, deren Läufe hinter einer
  *engeren* Ressource als dem Projekt sitzen, das selbst durchsetzt — `RunController` prüft nur
  `Resource.Project`. Session-gebundene Runs sind genau dieser Fall: sie gehören zur Session eines
  bestimmten Nutzers. `MagratheaRunSource` muss das ab Etappe H mitprüfen. **Die einzige
  sicherheitsrelevante Stelle im ganzen Merge.**

## 9. Dokumentation: `vogon-engine.md` wird ausgedünnt, nicht aufgelöst

Die Spec bleibt, weil die Aufgabe bleibt (§3.4). Sie verliert alles, was Runner-Mechanik ist — heute
die mit Abstand meisten der 721 Zeilen.

| Heutiger Abschnitt | Wohin |
|---|---|
| §1 Rolle und Einordnung | **bleibt** — wird der Kern, ergänzt um die Abgrenzung zu Marvin und Magrathea aus §3.4 |
| §2 Primitive (Phase, Gate, Checkpoint, Loop, Scorer, Decider, Fork, Escalation) | → `workflows.md` als Task-Typen und Blöcke |
| §3 Plan-Schema, §3.1 Spawn-Modi, §3.2 Result-Block | → `workflows.md`; **bleibt** nur, wie man einen Vogon-Prozess spawnt (Recipe mit `workflow:`) |
| §4 Bundled-Registry und Cascade | → `workflows.md` §6 |
| §5 Lifecycle und runTurn | **schrumpft** auf den Adapter aus §3.5 |
| §6 State auf dem Process | entfällt — der State liegt im Journal |
| §7 Worker-Spawning aus einer Phase | → `workflows.md` (`agent_task`); **bleibt** die Kontext-Vererbung aus §4.6 |
| §8 Checkpoint-Antwort-Auswertung | **bleibt** — der zweite Antwortweg und der Klassifikator gelten nur im Vogon-Betrieb (§4.1) |
| §9 Discovery | **bleibt** (Recipes, `recipe_list`) |
| §10 Komposition mit Workflows | **wird ersetzt**: die Sektion begründet heute, dass Strategies und Workflows auf verschiedenen Ebenen sitzen. Das stimmt nicht mehr. Neu: die Aufgabentrennung aus §3.4 |
| §11 Bounds und Quotas | → `workflows.md` §9; **bleibt** die Frage Session-Quota vs. `bounds` (§13.3) |
| §12 Open Points | neu geschrieben |

Zielgröße: ~120–150 Zeilen. Das Dokument beantwortet danach fünf Fragen — was Vogon ist, wann man
ihn statt Ford/Marvin nimmt, was er als Prozess mitbringt (§4.6), was ein reiner Workflow nicht kann
(Parent-Vertretung, zweiter Antwortweg, Rückkanal), und wie man ihn spawnt.

`workflows.md` bekommt im Gegenzug einen kurzen Abschnitt „Prozess-gebundener Betrieb", der auf
`vogon-engine.md` zeigt — damit ein Leser, der bei den Capabilities landet, den Weg findet.

## 10. Etappen

Jede Etappe ist für sich lauffähig und ändert nichts an bestehendem Verhalten, solange sie nicht
benutzt wird. Vogon bleibt bis Etappe H unverändert in Betrieb.

| # | Inhalt | Abhängig von |
|---|---|---|
| **A** | **Lokaler Fast-Path.** Completion legt den Folge-Task direkt auf die eigene `ProjectLane` statt auf `PENDING`; Claimer wird reiner Recovery-Pfad. Nützt Magrathea sofort. | — |
| **B** | **Kontext + Capabilities.** `sessionId`/`parentProcessId` im `MagratheaTaskContext`; `RunCapability` in `vance-api`; `requires()` auf dem SPI; Start-Validierung mit `capability_missing` als `MagratheaErrorKind`. Noch nutzt es niemand — Gerüst plus Tests. | — |
| **C** | **Gate-Erweiterung** (§4.1): `ProcessEvent(BLOCKED)` an den Parent, zweiter Antwortweg über durchgereichten `UserChatInput` + Klassifikator. | B |
| **D** | **Zähler.** `enterCounter:` am State, Increment im Dispatcher beim `StateEnteredRecord`. | — |
| **E** | **`score:` / `decide:` auf `agent_task`.** Output-Validierung mit Reprompt, Outcome-Ableitung. | — |
| **F** | **Rückkanal.** `parentThinkProcessId` am Start, Ergebnis über `summarizeForParent` beim Terminal. | B |
| **G** | **Prozess-Eigenschaften** (§4.6): `inheritContext:` am `agent_task` via `ParentContextSpawnHelper`, Progress-Emission pro State-Eintritt bei gesetztem Parent. | B |
| **H** | **Vogon wird Adapter + Run-Sicht.** `VogonEngine` auf §3.5 reduziert, `planShaped()` → `false`, Marker/Session-Link und Autorisierung in `MagratheaRunSource`; `brain/vogon/` und `api/vogon/` entfallen bis auf die Engine. Deploy-Vorbedingung aus §5. | A–G |
| **I** | **Slartibartfast** (§7): `VogonArchitect` auf die neue Grammatik umstellen, SHAPE umschreiben, Auswahl-Heuristik, Tests. | H |
| **J** | **Bundled-Artefakte + Doku** (§9): `waterfall.yaml` neu schreiben, Recipe umstellen, `vogon-engine.md` ausdünnen, `workflows.md` ergänzen, `qa/ai-test/VogonInlinePlanTest` auf die neue Form. | H |

Etappe A muss **vor** H liegen: ohne den Fast-Path wird der Vogon-Betrieb spürbar langsamer, und das
wäre eine Regression, die niemand akzeptieren würde.

## 11. Berührungspunkte im Code

| Datei | Etappe |
|---|---|
| `brain/magrathea/MagratheaTaskExecutor.java` | Fast-Path-Enqueue (A), Session-Auflösung (B), `enterCounter` (D), Progress-Emission (G) |
| `brain/magrathea/MagratheaTaskContext.java` | zwei Felder (B) |
| `brain/magrathea/MagratheaTypeExecutor.java` | `requires()` (B) |
| `brain/magrathea/MagratheaWorkflowService.java` | Start-Validierung (B), `parentThinkProcessId` (F) |
| `brain/magrathea/GateTaskExecutor.java` | Parent-Notification + zweiter Antwortweg (C) |
| `brain/magrathea/AgentTaskExecutor.java` | `score:`/`decide:` (E), `inheritContext:` (G) |
| `brain/magrathea/TerminalTaskExecutor.java` | Ergebnis an den Parent (F) |
| `api/magrathea/MagratheaErrorKind.java` | `CAPABILITY_MISSING` (B) |
| `api/magrathea/` | neu: `RunCapability` (B) |
| `brain/inherit/ParentContextSpawnHelper.java` | Konsument, unverändert (G) |
| `brain/runs/MagratheaRunSource.java` | Marker, Session-Link, Autorisierung (H) |
| `brain/vogon/VogonEngine.java` | Adapter, `planShaped()` (H) — **bleibt als Engine bestehen** |
| `brain/vogon/` übrige 8 Klassen, `api/vogon/` 15 Records | entfallen (H) |
| `brain/slartibartfast/architect/VogonArchitect.java` | umstellen (I) — **bleibt bestehen** |
| `api/slartibartfast/OutputSchemaType.java` | Rename `VOGON_STRATEGY` → `VOGON_PLAN` inkl. Default an 3 Stellen (I) |
| `manuals/slartibartfast{.md,/vogon-architect/SHAPE.md}` | I |
| `vance-defaults/_vance/strategies/waterfall.yaml` | neu unter `_vance/workflows/` (J) |
| `vance-defaults/_vance/recipes/waterfall-feature.yaml` | `strategy:` → `workflow:` (J) |
| `specification/public/vogon-engine.md` | ausdünnen (J) |
| `specification/public/workflows.md` | Task-Typen aufnehmen, Abschnitt „Prozess-gebundener Betrieb" (J) |
| `qa/ai-test/VogonInlinePlanTest.java` | J |

## 12. Was bewusst nicht passiert

- **Vogon wird nicht abgeschafft.** Weder als Engine, noch als Begriff, noch als Spec, noch als
  Slart-Preset (§3.4, §7, §9).
- **Vogon wird kein Agent.** Kein eigener Tool-Pool, keine eigene Chat-Historie, keine
  Memory-Kaskade für sich selbst (§4.6). Er wird weiterhin ausschließlich als Worker gestartet.
- **Keine Migration** — §5, eigener Abschnitt, weil es den Etappenschnitt bestimmt.
- **Keine parallelen Branches.** Fan-Out/Fan-In fehlt beiden Systemen heute und bleibt außen vor.
- **Kein visueller Editor.** Authoring bleibt YAML plus die read-only Flow-Ansicht.
- **Keine neue Run-Steuerung.** Die Sicht bleibt read-only wie in `planning/archive/runs-view.md` festgelegt;
  §8 ändert nur, welche Quelle den Lauf liefert.

## 13. Offene Entscheidungen

1. **Zähler-Reset.** Ein monotoner Zähler ist einfacher, zählt aber falsch, sobald dieselbe Schleife
   ein zweites Mal betreten wird — und das passiert, sobald ein `catch:` zurück in einen Abschnitt
   routet. Das ist ein stiller Fehler: der Plan bricht in der zweiten Runde nach einer Iteration ab,
   ohne dass es jemandem auffällt. Deshalb **mit** `resetCounter: [names]` bauen, nicht ohne. Offen
   ist nur, ob der Reset explizit am State steht oder implizit beim Verlassen des Abschnitts greift.
2. **Reicht `system == false` für `USER_SESSION`?** Ein Foot-Prozess ist ebenfalls `system=false`.
   Vermutlich genau richtig — Foot *ist* ein Mensch am anderen Ende. Vor Etappe C verifizieren.
3. **Bounds vs. Session-Quota.** Der Vogon-Betrieb läuft in einer User-Session mit deren Quota, der
   Plan bringt eigene `bounds` mit. Welche greift zuerst, und was bei Widerspruch?
4. **Darf Slartibartfast einen erzeugten Vogon-Plan gleich starten?** Der Architekt ist heute
   author-only. Mit dem Rückkanal wäre „bauen und gleich laufen lassen" möglich. Eigene
   Entscheidung, nicht Teil des Merges.
5. **Wie werden Vogon-Läufe in der Run-Sicht markiert** (§8): eigener `source`-Wert, Feld auf
   `RunSummaryDto`, oder reicht der Session-Link?
6. **Wann meldet der Dispatcher Fortschritt** (§4.6)? Pro State-Eintritt ist bei einem
   20-State-Plan Lärm, nur bei `agent_task` verschluckt lange `shell_task`s. Die Antwort gehört
   entschieden, bevor Etappe G gebaut wird — nachträglich an einer Emission zu drehen, die schon
   im Chat sichtbar ist, ist teurer als sie einmal richtig zu setzen.

**Entschieden:** Das Task-Inventar bleibt offen, die Rollentrennung ist Autoren-Führung statt
Validierung (§6). `OutputSchemaType.VOGON_STRATEGY` wird zu `VOGON_PLAN` (§7).

## 14. Risiken

- **Zuordnung des zweiten Antwortwegs.** Vogon hat pro Prozess genau ein `pendingCheckpoint`, die
  Zuordnung ist trivial. Hängen mehrere Vogon-Läufe unter demselben Arthur, ist ein durchgereichter
  `UserChatInput` mehrdeutig. Vor Etappe C entscheiden — vermutlich: nur der Lauf, dessen
  Parent-Prozess die Nachricht ausdrücklich adressiert, bekommt sie; alle anderen bleiben beim
  Inbox-Weg, der ohnehin immer offen ist.
- **Fast-Path und Idempotenz.** Der lokale Enqueue darf die `appendIfAbsent`-Garantie auf
  `TaskResultRecord` nicht umgehen, sonst wird ein Task bei einem Rennen zwischen lokalem Dispatch
  und Claimer doppelt ausgeführt.
- **Progress-Emission als Lärmquelle.** Siehe §13.6 — die Frage ist vor Etappe G zu beantworten,
  nicht danach.
- **Etappe H duldet keinen Zwischenzustand.** Der Adapter muss vollständig stehen, bevor die alten
  Klassen fallen: eine halb portierte Engine hätte zwei Zustandsmodelle nebeneinander, und welches
  davon gilt, wäre vom Zeitpunkt des Spawns abhängig. H, I und J gehören deshalb in eine
  zusammenhängende Arbeitsphase mit grünem `./wb build` an jedem Punkt — nicht, weil es schnell
  gehen soll, sondern weil ein Baum mit zwei halben Runnern nicht prüfbar ist.

---

## 15. Umsetzung — was anders kam als geplant

Gebaut in der Reihenfolge A–J, `./wb build` grün. Sieben Abweichungen vom Konzept, alle beim Bauen
entschieden:

**`PARENT_PROCESS` heißt `OWNER_PROCESS`.** Bei Vogon ist der Prozess nicht der *Parent* des Laufs,
er *ist* der Lauf nach außen. Neben `StartRecord.parentMagratheaProcessId` (ein anderer **Run**, der
via `workflow_task` wartet) wäre „parent" zweimal etwas anderes gewesen.

**Der Fast-Path claimt, statt zu umgehen.** `MagratheaLocalDispatch` nimmt denselben atomaren CAS wie
der Scanner und legt den Task auf die eigene Lane; verliert er das Rennen, führt der Gewinner aus.
Jeder Grund, nicht zu dispatchen — HELD, Back-off noch offen, Claim verloren, Ausnahme — lässt die
Zeile `PENDING`, und der Scanner ist das Netz. Kein Task hängt am schnellen Weg.

**Die Capability-Mechanik hat genau einen echten Nutzer:** `inheritContext:` am `agent_task`. Ein
Gate braucht keine — es geht immer in die Inbox, die Vertretung kommt additiv dazu. Damit ist das
Gerüst kein toter Stub, aber die Liste ist kürzer als gedacht.

**`ProcessEvent` trägt kein `fromUser`.** Die Herkunftsprüfung im Vogon-Adapter entfiel: Worker, die
ein Plan spawnt, sind parentlos (`AgentTaskExecutor` übergibt `null`), also gibt es keine zweite
Quelle solcher Events an einem Vogon-Prozess.

**Der zweite Antwortweg schreibt eine Inbox-Antwort.** Statt eines parallelen Abschlusspfades geht
der Chat-Text durch `InboxItemService.answer` — ein Audit-Trail, ein Exactly-once-Schutz, und der
`MagratheaInboxCompletionListener` bleibt der einzige Weg, auf dem ein Gate endet.

**Progress meldet alles außer `condition_task` und `terminal`** (§13.6 entschieden). Das Kriterium
ist „tut dieser Schritt Arbeit", nicht eine Typ-Liste, die mit jedem neuen Typ nachgezogen werden
müsste.

**`RunSource` bekam `visibleTo` statt einer neuen Signatur.** Eine additive Default-Methode, von der
Registry auf Listing *und* Lookup angewandt, damit eine Quelle nicht das eine absichern und das
andere vergessen kann. Bestehende Implementierungen (auch in Addons) bleiben gültig.

### Was dabei aufgefallen ist

- **`ThinkProcessRunSource` zeigte für Marvin noch nie Schritte.** Der Reader las `strategyState`,
  das nur Vogon schrieb. Mit Vogons Umzug ist die Lücke sichtbar geworden, nicht entstanden — sie
  steht jetzt als Kommentar in der Klasse und als eigener Test.
- **Die Slart-Tests der Recipe-Validierung ritten auf `VOGON_STRATEGY`**, weil das mal ein
  Recipe-Output war. Sie prüfen Recipe-Form und laufen jetzt gegen `MARVIN_RECIPE`; für den Plan-Pfad
  kamen zwei neue Tests dazu.
- **Zweimal hat ein paralleler Maven-Lauf Geister-Compile-Fehler erzeugt** (bekanntes Muster). Beide
  Male war der Code korrekt und der nächste Lauf grün — kein Fix erfunden.

### Was offen bleibt

- §13.2 (`system == false` als Kriterium) ist implementiert, aber nicht gegen einen echten
  Foot-Prozess verifiziert.
- §13.3 (Bounds vs. Session-Quota) unverändert offen.
- §13.4 (Slart startet einen erzeugten Plan direkt) unverändert offen.
- §14 Risiko „Zuordnung des zweiten Antwortwegs": implementiert ist die naheliegende Variante — der
  Lauf, dessen Prozess die Nachricht bekommt. Bei mehreren Läufen unter einem Arthur ist das nicht
  entschieden, nur nicht falsch.
- **`wb qa` ist nicht gelaufen** (braucht Aufforderung). Die neuen E2E-Tests `VogonPlanRunTest`
  (`it`) und die angepassten Slart-LLM-Tests sind test-kompiliert, aber nicht ausgeführt.

---

## 16. Etappe K — der Auftrag kommt als Nachricht

Status: **beschlossen, im Bau.**

### Das Problem

Ein Worker bekommt seinen Auftrag als Nachricht. `ProcessSpawnTool` macht aus
`task` zwei Dinge: den `goal` des Prozesses (gesetzt beim `create`) und die erste
`USER_CHAT_INPUT` in der Pending-Queue (gepusht **nach** `start()` —
`SpawnActionExecutor` Zeile 198 vs. 225). Ford liest sie im ersten Turn.

Vogon startet den Run schon in `start()` und **verwirft beides**. Das macht ihn zum
einzigen Worker, den man nicht ansprechen kann:

```
process_spawn(recipe="waterfall-feature", task="Implementiere die Suchfunktion")
→ Required parameter 'goal' missing
```

Der Auftrag steht im `task`, der Plan sieht ihn nie, und man muss ihn als
`params.goal` ein zweites Mal schreiben. Das ist kein Aufrufweg, den jemand
freiwillig nimmt.

### Zwei Fragen, die getrennt gehören

| | Eigenschaft | Herkunft |
|---|---|---|
| **Welchen** Plan fährt Vogon? | steht vor dem Lauf fest | Recipe oder `params` |
| **Worum** geht es? | pro Aufruf anders | die Nachricht |

Bisher ist nur die erste beantwortet.

### Die Eingangsstufe

Ein Plan deklariert `parameters:` mit Typ, `required` und `default`. Das **ist**
bereits ein Schema — daraus eine strukturierte Extraktion zu speisen braucht kein
zweites Authoring, und derselbe Mechanismus deckt beide Fälle ab: bei festem
`workflow:` bleibt das Schema die Plan-Parameter, ohne kommt die Plan-Wahl als
zusätzliches Feld hinein.

**Kaskade — der Modell-Call ist die letzte Stufe, nicht die erste:**

1. explizite `params` gewinnen immer;
2. fehlen danach `required`-Felder **und** es gibt einen Auftragstext, füllt ein
   `LightLlmService`-Call genau die Lücken;
3. fehlt danach noch etwas → Startfehler mit Namen der fehlenden Felder.

Der präzise Aufruf kostet damit nichts, und nur der bequeme kostet einen Call.

**Kein Modell, wo nichts zu holen ist.** Ist der Plan bekannt und sind alle
`required`-Felder gesetzt, startet `start()` den Run sofort wie bisher. Nur wenn
etwas fehlt, geht Vogon auf IDLE und erledigt Intake plus Start im ersten
`runTurn` — dort ist die Nachricht da, und dort blockiert ein Call von ein bis
drei Sekunden keine Lane, die jemand anders braucht.

**`LightLlmService`, kein Jeltz-Spawn.** Single-Shot mit Recipe als Config und
Jeltz-artigem Schema-Retry, ohne Prozess und ohne Lane-Lock — ein echter
Jeltz-Prozess wäre ein zweiter Lauf neben dem, der gleich starten soll. Recipe:
`vogon-intake`, `internal: true`.

**Bei der Plan-Wahl wird nicht geraten.** Ein halluzinierter Name endet mit „not
found" — laut und harmlos. Ein halluzinierter Name, den es zufällig gibt, startet
den falschen Plan. Deshalb kommt die Liste der auflösbaren Pläne in den Prompt und
das Feld ist ein Enum daraus, kein Freitext. Derselbe Ansatz wie `how_do_i`.

### Abschaltbar

`params.intake: none` im Recipe sagt: dieser Plan wird nicht aus Freitext
gefüttert. Dann entfällt die Kaskade ganz, fehlende Parameter sind sofort ein
Startfehler. Für ein Recipe, das immer strukturiert aufgerufen wird, ist das die
ehrlichere Aussage — und es macht sichtbar, dass ein Modell-Call *nicht*
stattfindet, statt dass er bloß zufällig nie nötig wird.

### Was im Journal steht

Derselbe Satz kann zweimal anders gelesen werden. Was der Lauf tatsächlich bekommen
hat, gehört deshalb in den `StartRecord`: die aufgelösten `params` stehen dort
ohnehin, dazu kommt, **welche Felder aus dem Text stammen** und welche explizit
übergeben wurden. Ohne das ist ein überraschender Lauf nicht erklärbar.

### Was das für Vogons Charakter bedeutet

Die bisherige Formulierung — „Vogon entscheidet nichts, ruft kein Modell" — wird
zu präzise-falsch. Richtig ist:

> Vogon entscheidet nicht über den **Ablauf**. Er hat eine Eingangsstufe, die einen
> Auftrag in die Parameter übersetzt, die der Plan deklariert hat, und fährt danach
> den Plan ab, ohne davon abzuweichen.

Das ist weiter eine echte Grenze zu Marvin und keine Rhetorik: Marvins Calls
bestimmen, *was als nächstes passiert*; dieser bestimmt nur, *womit gestartet
wird*, und ist danach nie wieder beteiligt. `allowedTools()` bleibt leer — die
Eingangsstufe ist kein Tool-Surface, sondern ein Aufruf vor dem Lauf.

### Entschieden

- **Kein Auftragstext und `required` fehlt** → Startfehler. Kein Nachfragen beim
  Menschen aus der Eingangsstufe heraus; wer fragen will, baut ein `gate_task` in
  den Plan.
- **Abschaltung** über `intake: none` gehört dazu.
