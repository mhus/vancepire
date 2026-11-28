# Vancetope — Vogon Think Engine

> **Vogon** ist die Engine für einen **Plan, der jemandem gehört**. Er fährt eine geschriebene State-Machine ab — dieselbe, die auch Workflows benutzen — aber gebunden an die Session, aus der er gestartet wurde: er kann dort fragen und antwortet dorthin zurück.
>
> Siehe auch: [workflows](workflows.md) | [think-engines](think-engines.md) | [arthur-engine](arthur-engine.md) | [marvin-engine](marvin-engine.md) | [recipes](recipes.md)
>
> Seit 2026-10 hat Vogon eine **zweite Identität**: im Session-Mode (§6) fährt nicht
> nur der Worker den Plan — ein Ford-adaptierter Chat-Agent operiert denselben Runner.
> Design: readme/vogon-agent-identity.md,
> Implementierung: `readme/vogon-agent-identity.md`.

---

## 1. Rolle und Einordnung

Vogon ist eine ThinkEngine neben Arthur, Ford und Marvin. Was er ausführt, ist **Daten** — ein Plan-Dokument, dieselbe Grammatik wie ein Workflow (siehe [workflows.md](workflows.md) §2).

| Engine | Charakter | Beispiel |
|---|---|---|
| `arthur` | Reaktiver Session-Chat-Orchestrator | „Talk and delegate" |
| `ford` | Generalist-Worker (eine Aufgabe, eine Antwort) | Datei lesen, Analyse liefern |
| `marvin` | Denkt selbst: plant einen Task-Tree per Modell-Call und erweitert ihn unterwegs | Komplexe Analyse ohne vorab bekannte Struktur |
| `vogon` | Fährt einen **vorab geschriebenen** Plan ab und entscheidet nichts selbst | Waterfall mit Approval-Gates, Schreiben-Bewerten-Überarbeiten-Schleife |

**Wann Vogon statt Ford oder Marvin?**

- Eine Frage, eine Aktion → Ford-Recipe.
- Struktur ist erst zur Laufzeit bekannt → Marvin.
- Ablauf steht vorher fest, mit Gates und Iterationen → Vogon.

### 1.1 Vogon und Magrathea

Mechanisch ist ein Vogon-Lauf ein Magrathea-Run: dasselbe Journal, dieselben Task-Typen, dieselben Fristen, derselbe Watchdog. Der Unterschied ist die **Aufgabe**, und die zeigt sich daran, wem der Lauf gehört:

| | Magrathea-Workflow | Vogon-Plan |
|---|---|---|
| Gehört | einem Projekt — niemandem im Besonderen | einer Session mit einem Menschen |
| Ausgelöst von | Scheduler, Event, Hook, Tool, REST | einem Prozess (typisch Arthur), der auf das Ergebnis wartet |
| Fragt | über die Inbox, und wartet auf irgendwen | über die Inbox **plus** im Gespräch, das ihn gestartet hat |
| Ergebnis | liegt im Journal | geht als `REPLY` an den Parent zurück |
| Fortschritt | still | erscheint im Chat |
| Getragen von | dem Plan; ein Task gelingt oder nicht | der Modellarbeit; ob ein Schritt gelang, ist selbst ein Urteil |

Die letzte Zeile erklärt, warum Vogon-Pläne anders aussehen: Wo Erfolg ein Exit-Code ist, braucht man Retry und Fehlerklassen. Wo Erfolg eine **Qualität** ist, braucht man Bewertung und Iteration — `score:`, `decide:`, `enterCounter:`.

**Das Task-Inventar ist trotzdem offen.** Ein Vogon-Plan darf ein Skript laufen lassen, ein Workflow darf eine Antwort bewerten. Die Trennung ist Führung für den Autor (siehe die zwei Slartibartfast-Presets, §4), keine Validierung.

### 1.2 Vogon denkt nicht selbst

Wichtig für die Abgrenzung zu Marvin: Vogons `allowedTools()` ist **leer** und bleibt es. Er ruft kein Modell, er trifft keine Entscheidung — er hält Modellarbeit in Form. Jedes Urteil in einem Lauf fällt ein Worker, den der Plan gespawnt hat, mit dessen eigenen Tools.

Genau deshalb ist die Mechanik mit Magrathea teilbar. Bei Marvin wäre sie es nicht.

Diese Aussage gilt für den **Lauf** — in beiden Modi. Die Session-Identität (§6) ist
ein Ford-Agent *über* dem Runner: sie startet und stoppt Runs, liest das Journal,
erzählt was der Run tut — aber sie führt keinen State selbst aus, fällt kein Urteil, das
der Plan treffen will, und schreibt nie am Plan.

### 1.3 Warum keine Recipe

Recipes konfigurieren, was eine Engine tut. Sie können nicht bestimmen, **was beim Spawn gebunden wird** — Session und Owner-Prozess — und daraus folgt jede Fähigkeit oben. Deshalb eine eigene Engine und kein Recipe-Flag auf Magrathea.

---

## 2. Spawn

Vogon wird default als **Worker** gestartet. Ein Recipe benennt den Plan:

Mit `sessionMode: true` (§6) nimmt der Spawn eine der **beiden Formen** an: mit
benanntem Plan die Worker-Form (Auto-Kick, mid-run steerbar, Process endet mit
dem Run), ohne Plan die Chat-Form (die Identität ist der Zweck des Prozesses;
der Plan kommt per `vogon_start`-Tool, der Process überlebt Run-Terminals).

```yaml
- name: waterfall-feature
  description: Sequentieller Plan mit Approval-Gates und bewertetem Review.
  engine: vogon
  params:
    workflow: waterfall          # Plan-Name, über die Workflow-Cascade
    planningRecipe: analyze      # alles Weitere sind Plan-Parameter
```

| Parameter | Bedeutung |
|---|---|
| `workflow` | Plan-Name, aufgelöst über die Cascade (`workflows.md` §6) |
| `workflowPath` | Plan-Dokument an einem konkreten Pfad im Projekt |
| *alles andere* | wird als Caller-Params an den Plan durchgereicht |

`workflow` und `workflowPath` sind alternativ. Fehlt beides und lässt sich auch aus dem Auftragstext nichts lesen (§2.1), scheitert der Spawn sofort und der Prozess wird geschlossen — kein Prozess, der ewig idle steht.

### 2.1 Intake — vom Auftragstext zu den Plan-Parametern

Ein Worker bekommt seinen Auftrag als Satz, ein Plan will benannte Werte. Dazwischen steht der Intake: **explizite Params gewinnen immer**, ein Modell-Call passiert nur, wenn danach noch Pflichtfelder fehlen und es einen Text gibt, aus dem sie zu lesen wären. Wer präzise spawnt, zahlt nichts.

Muss der **Plan selbst** aus dem Text kommen, sind es **zwei** Stufen: erst die Wahl des Plans (als Enum über die Pläne, die tatsächlich auflösen — ein halluzinierter Name, den es zufällig gibt, würde den falschen Plan starten), dann dessen Parameter. Eine Stufe kann beides nicht: welche Felder es gibt, ist eine Eigenschaft des Plans, den die erste Stufe erst wählt. Bringt der gewählte Plan nichts mit, was der Aufrufer nicht schon gesetzt hat, entfällt die zweite Stufe.

`params.intake: none` schaltet den ganzen Schritt ab — dieser Plan wird nie aus Prosa gefüttert, und ein fehlender Parameter ist ein Startfehler statt einer Frage an ein Modell. Ein Dokumentpfad im Text wird ohne Modell übernommen; er steht bereits wörtlich da.

Nach dem Start steht die Run-Id unter `engineParams.workflowRunId`; das ist die einzige Verbindung zwischen Prozess und Lauf. Der Plan selbst wird **nicht** kopiert: er ist beim `start()` als Snapshot im Journal eingefroren (`workflows.md` §7).

Aus Arthurs Sicht sind Vogon-Pläne **Recipes wie jedes andere** — `recipe_list` zeigt sie, die Description entscheidet. Es gibt kein `strategy_list`-Tool.

---

## 3. Was Vogon kann, was ein reiner Workflow nicht kann

Drei Dinge, alle an die Bindung geknüpft:

### 3.1 Vertretung nach außen

Bleibt der Lauf an einem `gate_task` stehen, bekommt der Owner-Prozess ein `ProcessEvent(BLOCKED)`. Der Parent — typisch Arthur — kann den User im Chat darauf hinweisen. **Der Lauf tut das nicht selbst**: Vogon ist kein Agent, er sitzt nicht im Gespräch, er hängt darunter.

Das Inbox-Item entsteht dabei immer, in beiden Betriebsarten. Es ist der Wartepunkt; die Vertretung kommt dazu.

### 3.2 Zweiter Antwortweg

Neben der strukturierten Inbox-Antwort wird ein vom Parent durchgereichter Chat-Text als Antwort akzeptiert:

| Gate-Typ | Auswertung |
|---|---|
| `APPROVAL` | Wortliste (`ja`/`ok`/`weiter` → approved, `nein`/`stop` → rejected), nur auf die ganze Äußerung |
| `DECISION` | Match gegen die deklarierten `options` |
| `FEEDBACK` | Volltext |

Passt nichts, **bleibt das Gate offen** und die Frage kann wiederholt werden. „Ja, aber prüf vorher X" ist kein Ja — das wäre eine Zustimmung, die niemand gegeben hat.

Technisch schreibt der Chat-Weg **dieselbe Inbox-Antwort**, die das Formular geschrieben hätte: ein Abschlusspfad, ein Audit-Trail, ein Exactly-once-Schutz.

**Nur ein Mensch antwortet auf diesem Weg.** Ein `UserChatInput` ist dafür kein Beweis: ein Orchestrator, der über `process_message` steuert, schickt denselben Typ mit `fromUser = "process:<id>"`, ein Trigger-Spawn seinen Source-Tag. Vogon lässt deshalb nur Absender durch, die wie ein `UserDocument.name` aussehen — kein `process:`, kein `_`-Service-Account, kein `@system` — und **ersetzt einen fehlenden Absender nicht** durch den Session-Owner. Diese Ersetzung war die Lücke: das „ok" eines Agenten landete als Zustimmung des Menschen im Inbox-Item. Ob der genannte Mensch *dieses* Item beantworten darf, entscheidet danach die Autorisierung im Gate-Service.

### 3.3 Rückkanal

Am Terminal geht das Ergebnis über `summarizeForParent` an den Parent — Text plus typisiertes Payload aus dem `result:`-Block. Vogon liest es aus dem Journal, statt eine eigene Kopie zu halten: der Lauf ist die Autorität über sein Ergebnis.

### 3.4 Kontext für Worker

`inheritContext:` an einem `agent_task` stellt dem Worker-Prompt einen `## Parent context`-Block voran (`none` / `summary` / `all` / `last:<n>` / `strength:<min>`), gerendert aus dem Gespräch des Owner-Prozesses. Gibt es nichts zu vererben, steht dort ein Verweis auf `process_history_text` — Pull statt Push.

Das verlangt einen Owner-Prozess und wird **beim Start** geprüft: ein Plan mit `inheritContext:`, headless gestartet, wird abgelehnt statt still ohne Kontext zu laufen.

---

## 4. Plan schreiben

Grammatik, Task-Typen, Transitions, Bounds, Fristen: [workflows.md](workflows.md). Was für einen Vogon-Plan typisch ist:

```yaml
writer:
  type: agent_task
  recipe: ford
  enterCounter: rounds
  params: { prompt: "Schreib das Kapitel. Feedback: ${state.review}" }
  storeAs: draft
  on: { success: review }

review:
  type: agent_task
  recipe: ford
  params: { prompt: "Bewerte den Entwurf. Antworte als JSON mit score 0.0–1.0." }
  score:
    bands:
      - { atLeast: 0.7, outcome: approved }
      - { default: true, outcome: revise }
  storeAs: review
  on: { approved: publish, revise: check_rounds }

check_rounds:
  type: condition_task
  transitions:
    - if: "#state['rounds'] >= 4"
      to: ask_human
    - else: writer
```

Der `resetCounters: [rounds]` gehört an den State, der den Abschnitt **beginnt** — sonst erbt ein zweiter Durchlauf den Zählerstand des ersten und gibt nach einer Runde auf.

**Slartibartfast** schreibt solche Pläne mit dem Preset `slartibartfast` (Manual: `_vance/manuals/slartibartfast/vogon-architect/SHAPE.md`). Das Schwester-Preset `magrathea-architect` schreibt dieselbe Grammatik für headless laufende Automationen — der Unterschied ist der Rat, nicht das Format.

---

## 5. Lifecycle

```
start   → bindet Session + Owner-Prozess, startet den Run, merkt sich die Run-Id, → IDLE
runTurn → UserChatInput  : Versuch, ein wartendes Gate zu beantworten (§3.2)
          ProcessEvent   : BLOCKED → Prozess BLOCKED; DONE/FAILED → Prozess schließen
suspend → Run pausieren      (pauseRun)      + Prozess auf SUSPENDED
resume  → Run fortsetzen     (resumeRun)     + Prozess auf IDLE
stop    → Run stoppen        (stopRun)       + Prozess schließen (STOPPED)
```

Die zweite Spalte ist nicht Buchführung: `ThinkEngineService` delegiert nur, die Engine ist also die einzige Stelle, die den Status schreibt. Ein Prozess, der bloß seinen Run pausiert, bleibt in einer SUSPENDED-Session schedulebar; einer, der bloß seinen Run stoppt, hinterlässt beim Aufrufer einen Delegations-Pointer auf etwas, das nie fertig wird. `stop` schließt deshalb auch dann, wenn noch **kein** Run gestartet war (Intake-Fenster, siehe §2.1).

Umgekehrt gilt dasselbe von unten: endet der Run ohne Task-Completion — Stop, Watchdog-Fail, Bounds erschöpft, kein passender Übergang —, meldet der Runner das dem Owner-Prozess über denselben `ProcessEvent`-Weg wie ein reguläres Terminal. Sonst wartet der Vogon auf ein Ereignis, das nie kommt.

Alles Weitere — State-Übergänge, Retries, Zähler, Urteile, Bounds, Watchdog — gehört dem Runner und ist hier bewusst nicht dupliziert.

`planShaped()` ist **false**: der Lauf mit Schritten ist der Run darunter, und die Run-Sicht zeigt ihn dort (mit einem Session-Link zurück). Beides zu listen hieße, denselben Plan zweimal zu zeigen.

---

## 6. Session-Mode: die Chat-Identität (2026-10)

Mit `engineParams.sessionMode: true` wird Vogon reaktiv: **der Runner bleibt die
Mechanik, ein Ford-adaptierter Chat-Agent wird die Identität** (Hactar/Wowbagger-
Muster; Design und Entscheidungen F1–F5:
`readme/vogon-agent-identity.md`).

**Spawn-Formen (F4).** Mit `workflow`/`workflowPath` gespawnt: Worker-Form —
Auto-Kick wie im Headless-Pfad, mid-run steerbar ("wie läuft's?" vom Parent dreht die
Identität), Terminal schließt den Process wie immer. Ohne Plan gespawnt: Chat-Form —
die Engine wartet (Ford-Semantik, kein Gruß-Turn), der Plan kommt per `vogon_start`,
**re-arm statt close**: DONE/FAILED betreffen den Run, die Identität überlebt und
erzählt das Resultat. Die Form ist als `engineParams.chatIdentity` persistiert.

**Gate-Antworten bleiben mechanisch (F1).** Der `tryAnswer`-Wortlisten-Pfad läuft
**vor** dem Agenten-Turn: eine konsumierte Antwort ("ja", "ok", "nein") kostet null
LLM-Calls und landet im einen Audit-Trail wie im Headless-Modus. Die Identität hat
**kein** Gate-Antwort-Tool — die Antworthoheit bleibt beim Menschen plus
Inbox-Formular; der Agent erklärt und erinnert (offenes Gate im Status-Block).

**Run-Events als Wakeups (F3).** BLOCKED parkt den Process wie immer auf
`BLOCKED` (§3.1) und weckt die Chat-Identität; Terminal-Events re-armen (IDLE) und
wecken. Die Session-Loop schreibt zusätzlich eine neutrale `[run]`-History-Notiz —
das Terminal überlebt einen LLM-Fehler und ist via `process_history_text` forensisch.

**Status aus dem Journal.** Der Status-Block im Prompt wird pro Turn aus der
Magrathea-Projection gerendert (Status, Plan, aktueller State, Laufzeit, offenes
Gate, letztes Result) — "wie läuft's?" ohne Tool-Call. `vogon_status` liest auf
Nachfrage die volle Projection (Variablen, Result-Payload).

**Start und Intake (F2, Weg A).** `vogon_start` (workflow/workflowPath alternativ,
plus Plan-Params und `task`-Text) delegiert an denselben Start-Pfad wie ein Spawn,
inklusive `VogonIntake` — Intake-Fehler kommen als Tool-Result in den Turn, die
Chat-Form überlebt den Fehlstart. Ein Start setzt voraus, dass der vorige Run
gestoppt oder terminal ist (`vogon_stop`). Plan-Änderungen gehen durch einen
Slart-Spawn (`vogon-architect`) — die Identität editiert nie ein Plan-Dokument.

**Suspend (Chat-Form).** Parkt nur die Gesprächs-Lane; der Run läuft weiter —
ein Magrathea-Run ist Server-Arbeit im Runner, keine Chunk-Fabrik wie Wowbaggers
Pool. Resume fasst den Run nicht an. `stop` (Session-/Process-Close) stoppt den Run
hart und schließt — auch in der Chat-Form.

**Oberflächen.** Tools `vogon_start`/`vogon_stop`/`vogon_status`, role-gated auf
`vogon` (anderen Engines unsichtbar); Recipe `vogon-chat` (listed, Prompt
`_vance/prompts/vogon-prompt.md`); Diagnose `//vogon [state|info]` — read-only,
`runsOnLane=false`, funktioniert auch headless.

---

## 7. Offene Punkte

- **Bounds vs. Session-Quota.** Der Lauf zählt gegen die Quota seiner Session, der Plan bringt eigene `bounds` mit. Welche zuerst greift, ist nicht entschieden.
- **Zuordnung des zweiten Antwortwegs.** Hängen mehrere Vogon-Läufe unter demselben Arthur, ist ein durchgereichter Chat-Text mehrdeutig. Heute bekommt ihn der Lauf, dessen Prozess die Nachricht erhält; der Inbox-Weg bleibt für alle offen.
- **Marvin könnte dieselbe Start-Validierung brauchen.** Er prüft `ctx.userId()` erst zur Laufzeit und lässt einen Knoten mitten im Lauf scheitern — die Capability-Prüfung beim Start ist die bessere Antwort.

Historie und Begründung des Umbaus: `planning/archive/vogon-magrathea-merge.md`.
