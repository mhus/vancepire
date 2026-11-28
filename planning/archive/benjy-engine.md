# Benjy Engine — Iterativer Orchestrierungs-Worker für kleine Modelle

> Status: **UMGESETZT** — v1 produktiv (Engine, Recipes, E2E mit
> LLM-Judge grün). Produkt-Wahrheit ist jetzt
> `specification/public/benjy-engine.md`; Implementierungsdoku:
> `readme/benjy-engine.md`; Delegations-Manual für Orchestratoren:
> `_vance/manuals/benjy-delegation.md`. Diese Datei bleibt Design-Plan
> und Design-Historie (warum, verworfene Wege, v2-Punkte).
>
> Codename nach Repo-Konvention: **Benjy** — im H2G2-Universum sind
> Frankie und Benjy die beiden Labormäuse. Passend: zwei Coding-
> Worker, ein Geschwisterpaar. Benjy ist **die iterative, klein-
> modell-optimierte Orchestrierungs-Engine neben Frankie** (dem
> fokussierten, modell-agnostischen Executor).

---

## 0. Auslöser und Quellen

- Benjy soll Coding- bzw. **iterative Aufgaben** umsetzen, speziell
  für **kleine / lokale Modelle** (Use Case aus
  `instructions/general/engines.md`: „Coding: offen ist Benjy für
  einen neuen Algo (neben Frankie)").
- Analyse-Grundlage: Position Paper **Belcak et al. (NVIDIA Research
  2025), „Small Language Models are the Future of Agentic AI"**
  ([arxiv 2506.02153](https://arxiv.org/abs/2506.02153)), gelesen in
  einer AI-generierten Deep-Dive-Erklärung (Medium, Adnan Masood).
  Kernübernahmen aus dem Papier (siehe §2): Loop-Agency wandert vom
  Modell in die Engine, schmale schema-gebundene Modell-Calls,
  Dekomposition als Architektur, billige Calls oft wiederholen,
  Eskalation an größere Modelle.
- Bewusst **nicht** übernommen: der ML-Pfad des Papiers (Logging →
  Clustering → LoRA-Finetuning → Distillation). Vance finetunt
  nichts — „Spezialisierung" entsteht über fokussierte Prompts,
  Tool-Budget und Output-Schemas, nicht über Gewichte.

## 1. Kernidee in einem Satz

> **Frankie trägt die Loop-Kontrolle im Modell. Benjy trägt sie in
> der Engine:** Mechanik (Zustand, Verifikation, Retries,
> Eskalation) ist deterministischer Code; das Modell wird nur an
> schmalen, schema-gebundenen Rändern gerufen — Entscheiden, Tun,
> Bewerten.

Das Paper nennt das **LM Agency vs. Code Agency** (Figure 1): Frankie
ist die linke Seite (Modell orchestriert, Code ist Wrapper), Benjy
eine bewachte Mittelvariante der rechten Seite — Übergänge zwischen
Zuständen sind LLM-Calls, aber die Engine liefert den
Entscheidungsraum und validiert jede Antwort.

## 2. Mit dem User abgestimmte Entscheidungen

1. **Kein separates Training, separate Prompts.** Spezialisierung
   per Recipe/Prompt/Schema/Tool-Budget. Konsequenz: Fine-Tuning
   erzeugt Formatdisziplin strukturell, Prompts nur probabilistisch —
   deshalb gehört zu jedem fokussierten Prompt ein Validator
   (Schema-Retry mit Fehler-Hint, danach Eskalation).
2. **Der Controller ist selbst ein LLM-Call** — er bewertet den
   Zustand und entscheidet „was als nächstes sinnvoll ist". Aber:
   Die Engine liefert den **gebundenen Entscheidungsraum** (Menü aus
   Plan-Zustand + Fakten), der Controller antwortet **im Schema**
   und wählt/füllt aus — freies Planen ist Marvin-Territorium.
3. **Große Denkprozesse in kleine aufbrechen.** Orchestrierung
   durch die Mechanik, das Doing durch Agenten. Jeder Doing-Call
   startet mit jungfräulichem, winzigem Kontext — das, was kleine
   Modelle am härtesten trifft (lange kohärente Historien),
   existiert schlicht nicht. Zustand lebt im
   `ThinkProcessDocument`, Konversation pro Mikro-Task ist
   Wegwerfware.
4. **Viel LightLlm.** Weg-Entscheidungen und Qualitäts-Urteile
   laufen als LightLm-Single-Shots **mit Jeltz-Pattern via
   `callForJson`** — nicht als gespawnte Jeltz-Prozesse (Spawn-
   Lifecycle/Lane/Audit wäre genau der Overhead, den LightLm
   abschaffen sollte; `light-llm-service.md` §1).
5. **Ford als Doer** („der kleine Frankie"): Mikro-Task = ein
   fokussierter Ford-Turn. Muss ein Mikro-Task mehrere Runden
   brauchen (Edit → Test fail → Fix), iteriert **Benjy** —
   Retry = **frischer Ford-Spawn** mit Fehlerkontext im Prompt,
   kein Re-Steer an denselben Worker: dessen History würde pro
   Versuch wachsen — genau die Schleppflast, die kleine Modelle
   nicht tragen (#3-Jungfräulichkeit bleibt gewahrt; der Spannungs-
   Bogen zwischen #3 und #5 damit aufgelöst) — und kein sich selbst
   durchwurstender Worker.
6. **Evaluation zweistufig.** Mechanische Verifikation zuerst
   (Build/Test/Lint/Schema — Fakten, kein LLM), LLM-Eval nur für
   das Nicht-Mechanisierbare. Und der Papier-Trick: *Doing* mit dem
   kleinen Modell (viele Calls, muss billig sein), *Eval* darf das
   größere Modell sein (wenige Calls, ein falsches Urteil verbrennt
   alle Ersparnisse). Beides reines Recipe-Config (Modell-Alias).
7. **Gewebe aus Mechanik und LLM-Calls** — kein Monolith-Chat, kein
   Upfront-Plan. Benjy re-entscheidet **jeden Zyklus** aus dem
   Ist-Zustand. Damit ist Benjy der „iterative Aufgaben"-Fit:
   kein Marvin-Baum, keine Vogon-YAML, sondern ein Ticker.
8. **v1 Worker-Mode, Session-Primary als benannter v2-Punkt**
   (2026-09-10). Alle Designelemente sind worker-geformt
   (`ask_parent`, `DONE`+ParentReport, Kriterien als
   Delegationskontrakt); der Parent ist die User-Repräsentation.
   Der Modus-Unterschied ist nach Frankie-Präzedenz klein und lokal
   — Modus-Tabelle und v2-Trigger in §12.1, damit v1 nichts
   verbaut. `isWorker = parentProcessId != null` ist die einzige
   Weiche.
9. **Todos-Struktur als client-facing Wirbelsäule, hart von
   Benjy verwaltet** (2026-09-10). Benjy nutzt `TodoItem`/
   `ThinkProcessDocument.todos` (vance-api, `TODOS_UPDATED` bis
   in foot/Web, `WorkerLinkSnapshot.workerTodos` spiegelt an den
   Parent) — aber das LLM bekommt **keine** `todo_*`-Tools.
   Mutationen ausschließlich als abgeleitete Effekte validierter
   Route/Eval-Ergebnisse durch die Engine-Mechanik. Details §9.
10. **Benjy als persistierte State Machine, Wissen in der
    Chat-Memory** (2026-09-10). **Maschinendaten** (SM-Knoten,
    Item-Status, Zähler, Kriterien, in-flight-Worker-Ref) in
    `benjyState` (kompaktierungsfrei), **Wissen** (Route-
    Entscheidungen, Fakten, Verdicts) in der eigenen Prozess-
    Chat-History wie bei allen Engines. Stop/Restart jederzeit
    über den Lifecycle-Kontrakt. Details §9a, §12.3.
11. **Die Task-Queue ist der Zustand** (2026-09-10, verfeinert
    #10). Benjys Zustand ist eine **persistierte Queue von
    Tasks**; jeder LLM-Call, jeder Worker-Spawn, jeder Check ist
    ein einzelner Task. Loop: pop → execute → Result-Handler
    enqueued Nachfolger. Die globale State-Machine aus #10
    dissolviert in per-Task-Nachfolger (jede Task trägt ihre
    eigene Übergangslogik). **Route-Calls feuern nur an
    Verzweigungen** (Task failed, `needs_change`, Cap, neue
    Message, alle Items fertig) — die Happy-Path-Nachfolger sind
    Mechanik (`do → check → evaluate → close` als Template pro
    Item). Verfeinert #7 („re-entscheidet jeden Zyklus"): bleibt
    inkrementell ohne Upfront-Plan, aber die Mechanik
    orchestriert das Offensichtliche, das LLM entscheidet nur,
    wo Mechanik endet — und die Route-Call-Kosten sinken
    drastisch. Details §4a.
12. **Queue ≠ todos, Queue ≠ Inbox** (2026-09-10). Queue =
    operationale Ebene in `benjyState` (jeder Call ein Task);
    todos = fachliche Client-Projektion (Items); **ein Item
    expandiert zu einer Task-Kette**. Inbox = Framework-
    SteerMessage-Ebene; neue Messages werden am Zyklus-Rand
    gedrained und in Queue-Operationen übersetzt — zwei Ebenen,
    ein Übersetzungspunkt, nicht dieselbe Collection.
13. **Chat-Memory als Journal der Aufgaben** (2026-09-10).
    Benjys Chat-Memory ist ein **append-only Journal**: jede
    ausgeführte Task hängt einen kurzen Eintrag an (Typ, Item-
    Ref, Resultat, Fakt); das Journal **endet immer mit dem
    offenen Rest** (Worklist-Block als letzter Eintrag, aus der
    Queue gerendert; ältere Worklist-Blöcke sind selbst
    Historie). **Engine schreibt das Journal ausschließlich
    selbst** — das LLM schreibt nie Einträge (Format stabil,
    keine Parse-Fragilität). **Ausführungs-Autorität bleibt
    die strukturierte Queue in `benjyState`; das Journal wird
    nie zur Ausführung zurückgeparst** (defensiver Crash-
    Rebuild aus dem Journal-Ende wäre möglich). Compaction ist
    unkritisch: offene Arbeit liegt am **Schwanz** (neueste
    Daten), Sliding-Window schneidet am **Kopf** (Historie →
    Summaries — gewollt). Details §4b.
14. **Queue ≠ ThinkProcessStatus** (2026-09-10). Die Task-Queue
    ist **Content-Ebene unterhalb** der Framework-Statusebene:
    `ThinkProcessStatus` (RUNNING/IDLE/BLOCKED/…) bleibt grob
    und framework-konform; die Queue sagt nichts über den
    Lifecycle aus und umgekehrt (RUNNING mit leerer Queue beim
    Warten auf einen Worker; IDLE mit voller Queue nach Pause).
    Keine Spiegelung von Queue-Zuständen in Statuswerte, kein
    eigenes Engine-Status-Enum.
15. **Implementierungs-Grenze: andere Think Engines bleiben
    unberührt** (2026-09-10). Alles, was nicht rein additiv
    ist, muss vorab begründet und freigegeben werden. Details
    §11a. Diese Grenze steht in Kontinuität zu früheren
    Entscheidungen (Auto-Clear geerbt statt Service geändert
    #9; kein eigenes Status-Enum #14; keine `TodoItem`-
    Erweiterung #9).
16. **Doing-Granularität: Budget + Reasoning-Level als Task-
    Attribute** (2026-09-10). `worker:do`-Payload trägt
    `maxToolCalls` (`>0` = Cap, **`0` = keine Tool-Calls**
    (pure Generierung), **`<0` = unlimited**; Default aus dem
    Recipe, Route-Call kann pro Task überschreiben) und ein
    **Reasoning-Level** — `ThinkingLevel` (OFF/MINIMAL/LOW/
    MEDIUM/HIGH) existiert bereits (`AiChatOptions`, Recipe-
    Param `params.thinking`, Capability-Downgrade auf OFF für
    nicht-thinking-fähige Modelle — kleine lokale Modelle
    fallen automatisch auf OFF, keine Sonderfälle). Engine-
    Defaults pro Task-Typ: route → OFF/LOW (hohe Frequenz,
    einfache Wahl), interpret → HIGH, evaluate → MEDIUM/HIGH,
    worker:do → Recipe-Default; Route-Call kann überschreiben
    (heikles Item → HIGH). **Bekannte Lücke:** `LightLlm`
    liest `params.thinking` heute nicht → additive Ergänzung
    nötig (§11a: geteilte Fläche, review-pflichtig). Item-
    Granularität: eine geschlossene, testbare Einheit. Split-
    Erkennung: Budget-Überschreitung/Unvollständigkeit →
    Verzweigung → Route-Call entscheidet Split vs. Item-
    Vergrößerung. Details §12.4.
17. **Trivial-Gate aufgelöst; Auswahl ist Spawner-Sache**
    (2026-09-10). Triviale Aufgaben brauchen **keinen
    Sonderweg**: im Queue-Modell sind sie einfach „ein Item,
    eine Kette" (`do → check → close`) — „das ist trivial"
    ist eine normale Route-Entscheidung, kein `direct: true`,
    kein Gate-Mechanismus. Ob Arthur `benjy-coding` oder
    Frankies `coding` spawnt, entscheidet die Modell-
    Landschaft des Tenants / der User / die Recipe-
    Beschreibung — **nicht** ein Laufzeit-Gate. Eskalation
    bei Benjy ist **fehlerbasiert** (Schema-Erschöpfung,
    Versuchs-Cap, stuck) — ein Machbarkeits-Notnagel, keine
    Performance-Optimierung: Eskalation feuert, wenn das
    kleine Modell *versagt*, nicht wenn die Aufgabe *klein*
    ist. Motiv-Hintergrund: Primärziel Machbarkeit auf
    kleinen lokalen Modellen — Geschwindigkeit ist nie
    Auswahlkriterium gegen Frankie (siehe §0).
18. **Aufgabentyp-Klassifikation + finale Reflektion als Buch-
    halten des Workflows** (2026-09-10). Der Interpret-Call
    liefert ein `taskType`-Feld (kein eigener Call), das die
    **Chain-Vorlage** wählt und steuert, welche Verifikations-
    stufen gelten (info: `do → close`, coding: `do → check →
    evaluate → close`, planning/analysis: `do → evaluate`).
    `taskType` ist revisierbar wie Items. Am Ende steht ein
    **`llm:reflect`-Gate-Task** vor jedem DONE: Input = Goal +
    Kriterien + Journal-Digest, Output schema-gebunden
    (`achieved: yes|partially|no, gaps[]`); `no` → Gaps als
    Verzweigung an Route (Items ergänzen), Reflektion hat
    Vorfahrt vor dem done-Entscheid des Route-Calls, die
    Nein-Schleife frißt das globale Runden-Budget (§8).
    Details §4c.
19. **Feature-Modell: Mechanik fest, Semantik als Feature,
    Komposition im Recipe** (2026-09-10). Hart eincodiert
    bleibt die **Mechanik** (Queue-Loop, Drain, Dispatch,
    Persistenz/Resume, Message→Queue-Übersetzung, Safety-
    Nets — bewusst nicht abschaltbar, Journal, Todos-
    Projektion). Die **semantischen Stufen werden Features**
    (`interpret`, `route`, `check`, `evaluate`, `reflect`,
    `escalation`) — Recipe schaltet und parametriert sie;
    Benjy wird das **Multi-Tool** über Recipes. Grenzen:
    Features definieren keine neuen Kontrollfluss-Formen
    (Vogon-Grenztest §3b gilt unverändert); v1-Feature-
    Katalog engine-intern über Registry-Bauform, kein
    Drittanbieter-SPI; Validierung fail-fast beim Spawn;
    Recipe-Snapshot wie überall. Details §4d.
20. **Drei-Phasen-Makro-Workflow: Einordnung (1+1.b Plan) →
    Abarbeiten (2) → Prüfen (3)** (2026-09-10). Die Phasen
    sind **keine Zustände, sondern Emitter-Konvention**:
    Interpret/Plan = Präfix-Tasks, Ketten = Mittelteil,
    Prüfsuffix (verify → reflect → report → done) wird bei
    leerer Queue emittiert — kein neuer Kontrollfluss (#11,
    #14 unverändert). **Neu:** `plan`-Feature (1.b) mit
    **Step-Templates pro taskType im Recipe** (abgeleitete
    Items wie unit-tests, spec-update — bewusst NICHT
    „Skills" genannt, das ist in Vance besetzt); Plan ist
    **template-anchored** (mappt Goal+Vorlage+Checkliste auf
    Items, erfindet keine freie Dekomposition — die
    Minimal-Regel aus §12a bleibt für explorative Tasks,
    der Plan ist ihre Präzisierung für vorlagengestützte
    Aufgaben). **Kriterien-Quellen:** `criteriaSources` im
    Interpret-Feature — Dokumente im Brain werden injiziert,
    jeder Eintrag wird strukturiertes Kriterium mit
    `sourceRef` (Rückverfolgbarkeit). **Phase 3 erweitert:**
    Reflektion prüft gegen ALLE Kriterien → Compliance-
    Matrix `{criterion, sourceRef, status, evidence}`;
    `report`-Feature emittiert einen Doing-Task, der die
    Matrix als Doc ins Brain schreibt (Benjy fasst Mongo nie
    selbst an). Prüftiefe wird in Phase 1 festgelegt
    (Features + taskType-Matrix + Plan). Details §4e.

21. **Testbarkeit als Engine-Agency-Vorteil** (2026-09-10). Weil
    die Loop-Kontrolle in der Engine liegt, ist Benjy
    deterministisch unit-testbar: LightLm-Calls sind mockbare
    Single-Shots (`callForJson`-Fake mit skriptierten Antworten),
    Queue-Handler sind reine Funktionen Task×Result→Nachfolger —
    ganze Läufe inkl. Retry-, Cap-, Eskalations- und Reflektions-
    Pfaden sind ohne echtes LLM testbar. Größter versteckter
    Vorteil des Designs gegenüber LM-Agency (Frankie braucht für
    dieselbe Pfadabdeckung echte Modell-Turns); E2E-QA (`wb qa`)
    nur als Smoke-Lane, nicht als Pfadabdeckung.

22. **Chat-Memory: Dialog und Journal in einem Medium**
    (2026-09-10, verfeinert #13). Die Prozess-Chat-History ist
    mehr als das engine-geschriebene Journal — sie ist auch das
    **Kommunikationsmedium** mit Benjy. Drei Eintragsarten in
    einem chronologischen Thread: **User-Turns** (Framework-
    geschrieben: Spawn-Goal als erste Nachricht, Steer-Message,
    Antwort auf eine ask_parent-Frage — Roh-Wortlaut, nie
    paraphrasiert), **Assistant-Turns** (Engine-geschrieben:
    ask_parent-Frage, BLOCKED-Diagnose, Abschlusssynthese) und
    **Journal-Einträge** (§4b). Das LLM schreibt nie selbst.
    Der Route-Digest nimmt offene Dialog-Turns wortgetreu auf —
    „Dinge in Folge" braucht den Wortlaut der Anweisung, nicht
    nur ihre Journal-Summary. Details §4b.

23. **Item-Charge-Cap strukturell statt promptbasiert** (Revision der
    Minimal-Regel aus §12a, post-Implementierung 2026-09). Die
    Minimal-Regel „Interpret liefert die ersten 1–3 Items" war nur
    promptbasiert — `initialItems` ist ein unbeschränktes Array, ein
    Modell konnte einen vollen Upfront-Plan zurückgeben und bekam alle
    Ketten enqueued. Struktur statt Prompt (#1): `maxInitialItems`
    (Recipe-Param, Default 5) kappet interpret-, split- und
    revise-Items (Truncate + Journaleintrag, nie still; < 1 = kein
    Cap). Default bewusst weiter als 1–3: reflect ist das
    Fortsetzungs-Organ, und ein premature-DONE ist der teurere Fehler
    als ein paar Extra-Controller-Cycles. Evidente Struktur im
    Task-Text („Vorlesen, nicht Erfinden") bleibt erlaubt — wer sie
    kennt, hebt den Wert.

## 3. Einordnung im Engine-Portfolio

| | Arthur | Frankie | Marvin / Vogon | **Benjy** |
|---|---|---|---|---|
| Rolle | Hub / Session-Chat | Fokussierter Worker | Deep-Think-Tree / deterministische Phasen | **Iterativer Orchestrierungs-Worker** |
| Agency | LLM (konversationell) | **LLM-Agency** (Modell steuert Loop: Tools, Todos, Stop) | Upfront-Plan (großes Modell) / YAML (Mensch) | **Engine-Agency, Übergänge LLM-validiert** |
| Planung | — | LLM plant selbst (`todo_create`, soft) | Baum vorab (PLAN-Node, struktur. JSON) | **Mikro-Entscheidung pro Zyklus aus gebundener Auswahl** |
| Kontext | ganze Session | aktive History | Plan-Tree + Worker-Kontexte | **State-Digest pro Call, Konversation wegwerfbar** |
| Doing | delegiert | selbst | Ford-Worker-Knoten | **Ford-Mikro-Spawns (fokussierte Recipes)** |
| Modell-Annahme | groß (Hub trägt den Faden) | groß (Loop-Disziplin im Modell) | groß (PLAN-Call) | **klein/lokal — Disziplin in der Engine** |

**Abgrenzungssätze** (die Reviewer fragen wird):

- *Warum nicht ein `benjy`-Recipe auf Frankie?* Weil Frankie
  LM-Agency hat: ein kleines Modell *entscheidet* weiterhin selbst,
  wo es überfordert ist. Benjy ist strukturell ein anderer
  Algorithmus (Loop-Kontrolle in der Engine), kein
  Konfigurationsbündel. Engine vs. Recipe gilt hier richtig
  herum: der Unterschied ist strukturell, nicht parametrisch.
- *Warum nicht Marvin mit kleinem Modell?* Marvin braucht einen
  großen strukturierten PLAN-Call vorab — genau das, was kleine
  Modelle nicht zuverlässig können. Benjy plant nicht vorab, er
  entscheidet inkrementell.
- *Warum nicht Vogon?* Vogon führt einen **vorab geschriebenen,
  eingefrorenen** Plan aus und **denkt nicht selbst** (`vogon-engine.md`
  §1.2: `allowedTools` leer, jedes Urteil ein gespawnter Worker).
  Benjy ist genau umgekehrt gebaut — Details §3b.

### 3a. Abgrenzung zu Arthur (verfeinert 2026-09-10)

Arthur ist der **nächste Verwandte** — die Überlappung ist real:
strukturierte Action-Loop, Ford-Worker-Delegation, und mit dem
**Action-Loop-Judge** (LightLm-Recipe `action-loop-judge`,
`arthur-engine.md` §3.4) sogar schon ein LightLm-Meta-Call in der
Loop. Der Unterschied ist nicht „Benjy judge mehr am Anfang",
sondern **wo der Loop wohnt und was der LightLm-Call darin ist**:

> **Arthur ist eine LLM-Agentschleife mit Beobachter am Rand.
Benjy ist eine Mechanik-Schleife mit LLM an den Übergängen.**

| | Arthur | Benjy |
|---|---|---|
| **Loop-Gehirn** | **Ein** großes Modell pro Turn, entscheidet in-context (spawn/steer/respond); Faden = Session-History | **Viele** kleine zustandslose Calls an den Knoten; dazwischen Mechanik; Faden = State-Digest im Process-Doc |
| **Rolle von LightLm** | **Bremse am Rand:** Judge feuert nur bei erschöpftem Iterations-Budget, urteilt „gesund oder festgefahren?" | **Lenkung:** Route-Call feuert jeden Zyklus (ist der Übergang), Eval-Call pro Item — zwischen den Calls läuft kein LLM |
| **Judging am Anfang** | keins — reaktiver Hub ohne Ziel-Objekt; „gut gelöst" entscheidet situationsbezogen das Hub-Modell | **Pflicht-Call Nr. 0:** Goal + Acceptance-Kriterien festgeschrieben; alles Folgende wird an gespeicherten Kriterien gemessen. Das Vorab-Richten ist der Preis der Terminierbarkeit (DONE-Kriterium), kein Geschmacksurteil |
| **Qualitäts-Urteil über Worker** | keins — `ProcessEvent`s werden relayed/summarized; ob Arbeit gut war, ist Sache des Workers | Zweistufen-Gate pro Item: mechanische Checks (Fakten) + Eval-Call gegen Kriterien, bevor der nächste Schritt läuft |
| **Terminierung** | nie `done` (Hub) | `DONE` wenn Route/Kriterien-Mechanik erfüllt |
| **Kontext-Anspruch** | wächst mit Session — braucht Modell, das den Faden trägt | winzig pro Call — niemand trägt einen Faden, klein reicht |

**Merksatz:** *Arthurs Judge ist eine Bremse auf einer LLM-Loop.
Benjys Route-Call ist die Loop.* Bei Arthur sitzt die Intelligenz
im Turn, der LightLm-Call greift, wenn sie zu lange braucht. Bei
Benjy sitzt die Intelligenz zwischen den Turns in der Mechanik;
die LightLm-Calls sind die Türen zwischen den Zuständen.

**Drei Rückfragen, gleich beantwortet:**

- *Arthur hat doch Plan-Mode (EXPLORING/PLANNING/EXECUTING, Todos,
  Worker pro Todo)?* — Ja, aber: Plan-Mode-Übergänge trifft das
  große Hub-Modell im Konversationskontext; der Plan ist
  LLM-autorenschaftlich; keine gespeicherten Acceptance-Kriterien,
  keine Versuchszähler, kein mechanisches Verify-Gate pro Todo;
  approval-zentriert und interaktiv. Benjy ist headless: Kriterien
  als Daten, Gates als Mechanik, DONE als Messwert.
- *Benjy = „Arthur ohne Chat"?* — Nein. Selbst ein Arthur ohne
  User bliebe eine in-context-Schleife: ein Modell, das den ganzen
  Faden hält. Benjy hat genau das nicht — Loop-Disziplin *und*
  Orchestrierungs-Intelligenz liegen in der Engine. Ein
  Arthur-Worker-Recipe (§7a erlaubt das) wäre eine
  Konversations-Loop auf kleinem Modell — genau das, was kleine
  Modelle nicht tragen können.
- *Ist Benjy eine Verallgemeinerung des Action-Loop-Judges?* —
  Teilweise, und das ist gut: Der Judge ist der Produktions-
  Präzedenzfall für „LightLm als Meta-Call in einer Engine-Loop"
  (`planning/archive/action-loop-judge.md`). Benjy verallgemeinert
  das Muster von einem Punkt mit einer Frage (Bremse am Rand) zu
  einem Architekturprinzip (jeder Übergang ein schema-gebundener
  Micro-Call). Arthur hat das Muster als Ausnahme, Benjy macht es
  zur Regel.

**Relationale Konsequenz:** Keine Konkurrenz, sondern aufeinander
aufbauend. Arthur (Level 1, Hub) delegiert Benjy als Level-2-
Worker wie Marvin/Frankie: User gibt Arthur eine iterative Aufgabe
→ Arthur spawnt Benjy (`benjy-coding`) → Benjy interpretiert,
zerlegt, arbeitet Items mit Ford-Mikro-Spawns ab, evaluiert →
`DONE` mit ParentReport → Arthur relayed. Arthurs Delegations-
Entscheidung bleibt beim großen Modell — die eine Fähigkeit, die
dort gebraucht wird. Alles darunter ist Benjy-Land.

### 3b. Abgrenzung zu Vogon / „Benjy als statischer Workflow?"
(verfeinert 2026-09-10)

Frage: Lässt sich Benjy als Vogon-Plan abbilden — ein statisch
programmierter Workflow mit `decide:`-Routen, Score-Bands und
`enterCounter`-Schleifen? Oberflächlich ja — ein route-agent_task
mit Enum-Ausgang, do, eval mit score-Bands, zurück zu route, sieht
wie Benjy aus. Drei Bruchstellen:

1. **Vogon denkt nicht selbst — Benjy denkt an den Übergängen.**
   Vogon-Struktur-Regel (`vogon-engine.md` §1.2): `allowedTools()`
   leer, jedes Urteil fällt ein gespawnter Worker. Benjy ist das
   Gegenteil als Prinzip: Route/Eval/Interpret sind **LightLm-
   Calls der Engine direkt** — kein Prozess, keine Lane, kein
   Journal. Kostendifferenz pro Zyklus: Vogon-Emulation ≈ 3
   Spawns (Route-, Doing-, Eval-Worker), Benjy = 2 LightLm-Calls
   + 1 Spawn. Bei 30 Zyklen: ~90 vs. ~31 — der Kern des
   Klein-Modell-Kostenvorteils („Gewebe statt Prozession").
2. **Der Plan ist eingefroren — Benjys Items sind Laufzeit-
   Daten.** Vogon führt ein vorab geschriebenes Dokument aus
   (Snapshot im Journal beim Start); die Topologie ist fix.
   Benjys Item-Liste entsteht aus dem Interpret-Call, wächst per
   `decompose` mitten im Lauf, Kriterien werden revidiert.
   **Grenztest Plan vs. Engine:** Muss die Struktur über zur
   Laufzeit erzeugte, beliebige Daten iterieren, ist sie keine
   State-Machine mehr — ein „generischer Meta-Plan" müsste
   Item-Derivation, per-Item-Zähler, Kriterien-Matching,
   Eskalationsketten als Plan-DSL-Operatoren nachbauen und wäre
   ein Interpreter in YAML: eine Engine, nur schlefter (keine
   UI-Projektion, keine Engine-Safety-Nets, Spawn-Overhead pro
   Urteil).
3. **Autoren-Ökonomie.** Vogon-Plan = gepflegtes Artefakt pro
   Task-Form („ein Plan, der jemandem gehört"), Gates an Stellen,
   die der Autor kennen muss. Benjy = eine Engine für jede
   iterative Aufgabe; „Plan" ist generierte Daten. Slartibartfast-
   erzeugte Vogon-Pläne sind der dritte Weg im Raum (LLM-autorierte
   *statische* Struktur) — Benjy hat keine Struktur-Artefakte,
   Struktur ist Zustand.

Entscheidungsregel (erweitert um Benjy-Zeile, Vogon-Spec §1):

| Situation | Engine |
|---|---|
| Ablauf steht vorher fest, Gates an definierten Stellen | Vogon |
| Struktur unbekannt, Aufgabe iterativ, Dekomposition ergibt sich zur Laufzeit | **Benjy** |
| Struktur unbekannt, teurer Upfront-Tree + Deep-Think nötig | Marvin |

**Kombination statt Entweder-oder — zwei Auflösungsstufen:**

```yaml
# Vogon-Plan (statisch, makro):
phase 1: analyze:  agent_task(ford)
phase 2: implement: agent_task(recipe: benjy-coding)  # Mikro-Iteration delegiert
phase 3: review:   agent_task + score-Bands
gate:     approval an den User
```

Makro-Ablauf statisch autorisiert (Gates, Phasen, Fristen),
Mikro-Iteration innerhalb einer Phase ist Benjy-Land. Benjy ist
in beiden Richtungen ein Worker: spawbar von Arthur und von
Vogon-Plänen (`agent_task` mit Recipe `benjy-coding`).

## 4. Der Zyklus („das Gewebe")

```
┌─ MECHANIK: State-Digest rendern
│    (Plan-Items mit Status, Fakten aus Checks, Versuchszähler,
│     offene Acceptance-Kriterien)
│
├─ LLM #1 "route" (LightLm, Schema):
│    "Was ist der sinnvolle nächste Schritt?"
│    → { action: decompose | spawn_doer | verify | revise |
│                       escalate | ask_parent | done,
│        itemRef, taskSpec?, reason }
│    Validation: Schema-Retry (Jeltz-Pattern), danach Eskalation
│
├─ MECHANIK: taskSpec validieren → Ford-Worker spawnen
│    (fokussiertes benjy-do-*-Recipe, sync Steer auf Benjys Lane),
│    Mikro-Kontext frisch — keine History-Schleppe
│
├─ MECHANIK: deterministische Checks über das Ergebnis
│    (build/test/lint/schema via exec_* / Engine-Code)
│    ├─ fail → Versuchszähler +1 → zurück zu LLM #1 mit Fehlerkontext
│    └─ pass ↓
│
├─ LLM #2 "evaluate" (LightLm, Schema, ggf. größeres Modell):
│    "Sind die Acceptance-Kriterien erfüllt?"
│    → { verdict: pass | fail | needs_change, reasons, missing[] }
│    fail → Worker mit dem Urteil als neuer Steer (Dasselbe-Item-
│           Retry bis Cap), Cap → escalate | BLOCKED
│    pass → Item abschließen (Mechanik) → zurück zu LLM #1
│
└─ LLM #1 sagt done → Abschlusssynthese → DONE/IDLE bzw.
   ParentReport (wie üblich über summarizeForParent / ProcessEvent)
```

**Nullter Call (Task-Start):** ein LightLm-Call interpretiert das
Goal („was meint der Auftraggeber") und extrahiert schema-validiert:
`interpretedGoal`, `acceptanceCriteria[]`, `openQuestions[]`,
`initialItems[]` (erste Plan-Items). **Minimal-Regel (Ziel-Check
2026-09-10, präzisiert durch das `plan`-Feature §4e):**
Interpret liefert bewusst minimal — Goal-Deutung
+ Kriterien + die **ersten 1–3 Items**, nie einen freien
Upfront-Plan (das wäre Marvins Problem, versehentlich und mit
kleinem Modell); Dekomposition ist inkrementell, Route ergänzt
Items an Verzweigungen, sobald Fakten aus Checks vorliegen.
Template-anchored Pläne (Step-Templates + Checklisten, #20)
sind die erlaubte Ausprägung für vorlagengestützte Aufgaben.
Danach ist „gut gelöst" zu jedem Zeitpunkt eine prüfbare Liste
im Process-Doc, kein Bauchgefühl im Loop. Ambiguität geht als
`ask_parent`-Event raus — Benjy ist kein Hub, User-IO gehört
nicht in die Engine (think-engines §7a).

**Schwache Kriterien sind ein `ask_parent`-Fall** (2026-09-10):
Bleibt der Interpret-Call nach Schema-Retry-Erschöpfung bei
vagen oder leeren Kriterien stehen, parkt Benjy statt mit
schwachen Kriterien weiterzuarbeiten — die Reflektion (§4c)
misst sonst am Ende an denselben schwachen Kriterien. Die
Kriterienqualität ist der Single Point of Failure der
„prüfbare Liste"-Prämisse; auf rein lokalen Setups (alle Calls
klein, §12a) greift dieser Guard besonders.

### 4a. Benjy als Task-Queue-Maschine (verfeinert 2026-09-10)

Der Zustand ist eine **persistierte Queue von Tasks** — jeder
LLM-Call, jeder Worker-Spawn, jeder mechanische Check ist ein
einzelner Task mit Typ und Payload. Die globale State-Machine
(Boot/Interpreting/Routing/Executing/…) dissolviert in **per-Task-
Nachfolger**: jede Task trägt ihre eigene Übergangslogik, der
Result-Handler enqueued die Folge-Tasks.

```
while (queue nicht leer && !halted):
    task = pop()                        # FIFO, v1 ein Task in-flight
    result = execute(task)              # Dispatch nach Typ:
                                        #   llm:interpret | llm:route | llm:evaluate
                                        #   worker:do | mech:check
    successors = handler(task, result)  # enqueued Nachfolger
```

**Wo die Intelligenz sitzt:**

- **Happy-Path-Nachfolger sind Mechanik** (Template pro Item):
  `worker:do` → Erfolg → `mech:check` → `llm:evaluate` →
  `close` (Item-Status = Summe seiner Kette). Eval-`fail` →
  Retry-`do` mit Fehlerkontext bis zum Versuchs-Cap.
- **Route-Call (llm:route) feuert nur an Verzweigungen** —
  überall dort, wo die Mechanik den Nachfolger nicht bestimmen
  kann: Task failed, `needs_change`, Cap erreicht, neue
  Inbound-Message, alle Items fertig, Ambiguität. Der Route-Task
  emittiert neue Tasks (statt einer abstrakten Aktion).
- **Interpret-Call (llm:interpret)** beim Start: Goal →
  Kriterien + Items + erste Task-Ketten.

**Stop/Restart:** Queue ist persistiert → Resume = weiterpoppen.
Crash-Sicherheit pro Task statt pro Zyklus; die in-flight-Task
ist markiert und wird nach Restart neu ausgeführt (LLM-Calls
idempotent billig; ein gecrashter Doing-Spawn ist über die
persistierte Worker-Ref erkennbar — Antwort einsammeln oder
sauber beenden statt blind doppelt spawnen, siehe #5). Erfüllt
ohnehin den Lifecycle-Kontrakt (think-engines §3).

**Persistenz-Ordnung (Crash-Konsistenz, 2026-09-10):** Jede
Queue-Transition wird **zuerst atomar** in `benjyState`
persistiert (ein Mongo-Doc), erst danach laufen die abgeleiteten
Seiteneffekte (Todos-Projektion, Journal-Anhang, Worker-Spawn).
Ein Crash dazwischen konvergiert beim Resume aus der
persistierten Queue: Queue und Items sind Autorität in
`benjyState`, Todos und Journal sind Projektionen — sie
regenerieren über das nachgeholte Result-Handling. Damit ist
die Konsistenzfläche aus vier Repräsentationen (§4b)
beherrschbar: eine Quelle, drei Abgeleitete mit fester
Schreibreihenfolge.

**Immer ansprechbar — Messages werden zu Queue-Operationen**
(am Zyklus-Rand gedrained, zwei Ebenen, ein Übersetzungspunkt;
Queue ≠ Inbox):

| Inbound | Queue-Operation |
|---|---|
| Stop-Button / `ProcessStopTool` / `/verb` (mechanisch, geerbt) | halt-Flag / Status-Flip am Loop-Kopf → graceful Exit |
| „full stop" (semantisch) | Route-Task mit `stop` → nichts mehr poppen |
| „alles löschen" | `reset`: Queue leeren, Items räumen (`removeTodos`), optional Neu-Interpretation — **Audit überlebt**: Chat-History-Spur und LlmTraces bleiben |
| Korrektur / neue Richtung | Route-Task mit der Nachricht einreihen (preemptive, falls idle: sofort) → kann `revise` (Items/Kriterien ändern) |
| „continue" | resume → drain → pop |

Jede erreichende Nachricht ist ein potenzieller Zustands-
übergang — validiert über das Route-Schema, nie als freie
Textoperation auf dem Zustand.

Jede Inbound-Message wird zusätzlich als **User-Turn in die
Chat-Memory** gehängt (Roh-Wortlaut, #22): die Queue-Operation ist
die Wirkung, der Turn die Erinnerung — so tragen Folge-
Anweisungen ihren Kontext mit, auch über Kompaktion alter
Historie hinweg.

**Verhältnis zu todos (§9):** Queue = operationale Ebene in
`benjyState` (Client sähe nur Rauschen); todos = fachliche
Projektion (Items). **Ein Item expandiert zu einer Task-Kette**
(`do → check → evaluate → close`).

### 4b. Das Journal — Chat-Memory als Aufgaben-Historie (2026-09-10)

Benjys Chat-Memory (die Wissens-Schicht aus §9a) bekommt eine
konkrete Form: ein **append-only Journal**.

```
[Eintrag] interpret: Goal gelesen, 4 Kriterien, 3 Items
[Eintrag] do #1 (login-validation): Worker-Reply, 2 Dateien geändert
[Eintrag] check #1: mvn test → GRÜN (12 Tests)
[Eintrag] eval #1: pass
[Eintrag] ── offen: do #2 (token-storage) · do #3 (migration) · eval #2 …   ← das Ende
```

- **Jede ausgeführte Task hängt einen kurzen Journaleintrag
  an** (Typ, Item-Ref, Resultat, Fakt) — die Historie.
- **Das Journal endet immer mit dem offenen Rest**: ein
  Worklist-Block als letzter Eintrag, aus der Queue gerendert.
  Ältere Worklist-Blöcke sind selbst Historie — das Journal
  zeigt damit auch, *wie sich die Queue entwickelt hat*
  (Laborbuch-Prinzip).
- **Drei Leser, ein Medium:** Route-Call (Digest = jüngstes
  Journal + offenes Ende + offene Dialog-Turns wortgetreu — der
  natürliche Zustandsblick), User (foregrounded: Dialog +
  Historie + offene Arbeit), Parent.
- **Engine-geschrieben, nie LLM-geschrieben**: Journaleinträge
  und Worklist-Block hängt ausschließlich die Engine an
  (Result-Handler / Queue-Änderungen) — Format stabil, keine
  Parse-Fragilität.
- **Journal ≠ Ausführung:** Ausführungs-Autorität bleibt die
  strukturierte Queue in `benjyState`; das Journal wird nie
  zur Ausführung zurückgeparst (defensiver Crash-Rebuild aus
  dem Journal-Ende wäre möglich, ist aber nicht der
  Primärpfad).
- **Compaction-unkritisch:** offene Arbeit liegt am **Schwanz**
  (neueste Daten), Sliding-Window-Kompaktion schneidet am
  **Kopf** (Historie → Summaries, gewollt — §9a bleibt intakt).
- **Form-Verwandtschaft:** Magrathea-Journal (Vogon-Runs
  journallen Task-Historie + offene Reste im Runner-Store) —
  Benjy führt dieselbe Journal-Form in der eigenen Chat-Memory.

**Dialog-Turns — das Medium ist mehr als das Journal** (2026-09-10,
#22): Die Chat-Memory trägt neben den Journal-Einträgen die
Kommunikation mit Benjy. Ohne sie wäre der Prozess-View reine
Buchhaltung und Folge-Anweisungen verlören ihren Wortlaut:

- **User-Turns** (Framework hängt an, nie das LLM): das Spawn-Goal
  als erste Nachricht, jede Steer-Message (Korrektur, neue Richtung,
  Antwort auf eine ask_parent-Frage) im Roh-Wortlaut — das Journal
  fasst zusammen, der Dialog darf es nicht.
- **Assistant-Turns** (Engine hängt an): die ask_parent-Frage
  (parallel zum ProcessEvent an den Parent, §12.1), BLOCKED-
  Diagnosen, die Abschlusssynthese.
- Chronologisch interleaviert mit den Journal-Einträgen — ein
  Thread, drei Eintragsarten, ein Medium. Der Worklist-Block
  bleibt letzter Eintrag bei jeder Queue-Änderung; ein zwischen-
  zeitlich angekommener Dialog-Turn sitzt darüber, bis der Drain
  den Worklist-Block erneut anhängt.

**Kompaktions-Regel dazu:** geschlossene Dialog-Turns sind Wissen
(kompaktierbar, §9a); offene Turns liegen am Schwanz und überleben
das Sliding-Window. Der Route-Digest nimmt offene Anweisungen und
Fragen **wortgetreu** auf, nie nur als Journal-Zusammenfassung.

**Prozess-Lokalität (v1):** Nach DONE bleibt die Chat-Memory als
Audit-Spur erhalten; Folge-Aufträge sind ein neuer Spawn, den
Faden trägt der Parent (Arthur-Session). Session-Primary (v2)
hält Session und Chat-Memory offen (§12.1-Modus-Tabelle).

Damit ist die Nachrichtentyp-Konvention aus §10 inhaltlich
entschieden: **die Konvention ist Journal-Format plus Dialog-Turns**
(Eintragstypen + Worklist-Block + User-/Assistant-Turns, #22).

**Flexible Komponenten:** Wissen in Standard-Chat-Memory (§9a) +
Zustand als Standard-Queue im Doc → alle Komponenten (Interpret-,
Route-, Eval-Call, Worker-Spawn, Checks) hängen an denselben zwei
Medien und am selben Loop, austauschbar per Recipe — kein
proprietäres State-Format dazwischen. **Nebeneffekt:** Eine Queue
mit ready-Tasks macht parallele Items (§12.6) zur v2-Historie
statt eines Neubaus — allerdings kein bloßes „zwei poppen statt
einer": Parallele Items brauchen interleaved Route-Calls und
per-Item-Zähler-Sicherheit (als Tendenz benannt, kein
Freibrief).

### 4c. Aufgabentyp-Klassifikation und finale Reflektion (2026-09-10)

**Buchhalten des Workflows:** Der Interpret-Call fragt am
Anfang „was meint der Auftraggeber?" — die Reflektion fragt
am Ende „haben wir erreicht, was der Auftraggeber meinte?"

**Klassifikation (Anfang):** `taskType` ist ein Feld im
Interpret-Schema (kein eigener Call) und wählt die **Chain-
Vorlage** — es steuert, welche Verifikationsstufen überhaupt
gelten (sonst erzeugt die Kette Phantom-Schritte für Aufgaben,
bei denen nichts mechanisierbar ist):

| taskType (v1-Kandidaten, **finale Liste offen**, §12) | Ketten-Template | Checks | Per-Item-Eval |
|---|---|---|---|
| `info` (reine Auskunft) | 1 Item: `do → close` → Synthese | nein | nein |
| `coding` | `do → check → evaluate → close` pro Item | ja (build/test) | ja |
| `planning` (Liefergut ist ein Plan) | Items = Plan-Abschnitte, `do → evaluate` | nein | ja (Qualität) |
| `analysis` (Liefergut = Befunde) | Items = Aspekte, `do → evaluate` | ggf. | ja |

`taskType` ist **revisierbar wie Items**: Stellt sich an
einer Verzweigung heraus, dass die „Auskunft" doch Coden
braucht, korrigiert der Route-Call den Typ und die Mechanik
klappt auf die andere Vorlage um.

**Finale Reflektion (Ende):** „Alle Items geschlossen" ist
*mechanisch* wahr, aber nicht *semantisch* — es sagt nichts
darüber, ob die Items das Goal deckten (Kriterien unvoll-
ständig, Split-Lücke, Nebenwirkung übersehen; dasselbe
Muster wie der Ziel-Check dieses Plans, §12a). Deshalb:

- **`llm:reflect` als terminaler Gate-Task** (eigenes internes
  Recipe `benjy-reflect`; Modell-Politik wie Eval: wenige
  Calls, darf größeres Modell). Input: `interpretedGoal` +
  Kriterien + Journal-Digest. Output schema-gebunden:
  `{achieved: yes|partially|no, gaps[], recommendation}`.
- `yes` → DONE + Abschlusssynthese. `no`/`partially` →
  **kein DONE** — Gaps gehen als Verzweigung an den Route-
  Call, der Items ergänzt. Reflektion hat **Vorfahrt** vor
  dem done-Entscheid des Route-Calls: Route darf `done`
  sagen, geprüft wird es immer.
- Reflektions-Nein-Schleifen zählen aufs **globale Runden-
  Budget** (§8) — kein neuer Cap-Mechanismus.
- Ergebnis in das Journal (§4b), wie jeder Task.

**Zwei Abgrenzungen:** Reflektion ≠ per-Item-Eval (Item-Ebene
prüft Kriterien, Reflektion prüft Goal-Ebene — komplementär).
Reflektion ≠ Shooty (Shooty bleibt das rezeptierte JS-Guard-
System am Stop-Punkt, orthogonal; die Reflektion ist Benjy-
intrinsisch und LLM-basiert — beide feuern, keines ersetzt
das andere).

### 4d. Feature-Modell: Recipe-konfigurierbare Pipeline (2026-09-10)

**Dreischicht:** Mechanik fest, Semantik als Feature, Komposition
im Recipe.

| Schicht | Inhalt | Konfigurierbar? |
|---|---|---|
| **Mechanik** (Engine-Floor) | Queue-Loop, Drain, Dispatch-nach-Typ, Persistenz/Resume, Message→Queue-Übersetzung, Safety-Nets (Wallclock, Stuck, Runden-Budget — **bewusst nicht abschaltbar**), Journal, Todos-Projektion | nein |
| **Features** (semantische Stufen) | `interpret`, `plan`, `route`, `check`, `evaluate`, `reflect`, `report`, `escalation` — je eine Einheit aus Task-Typen + Result-Handlern + Ketten-Template-Beitrag (Katalog erweitert 2026-09-10, #20/§4e) | **an/aus + Parameter im Recipe** |
| **Komposition** (Recipe) | aktive Features + `taskTypes` (aktive Chain-Templates) + Doing-Recipes | Recipe-Autor |

```yaml
benjy-coding:
  engine: benjy
  params:
    features:
      interpret:  { recipe: benjy-interpret }
      route:      { recipe: benjy-route }
      check:      { command: "mvn -pl {{module}} test" }   # mech. Verifikation, pro Recipe
      evaluate:   { recipe: benjy-evaluate }
      reflect:    { recipe: benjy-reflect }                # Feature — kann weg
      escalation: { fallbackRecipe: coding }              # Delegation an Frankie
    taskTypes: [info, coding]                              # aktive Chain-Templates
```

**Warum das mit der Queue Hand in Hand geht:** Ein Feature
beisteuert nur Task-Typen + Handler + Template-Beitrag,
**keinen Kontrollfluss** — der Loop bleibt `pop → dispatch →
handler`. `reflect` an/aus ändert nur, welche Task-Typen der
Emit erzeugt. Ohne Queue bräuchte jedes Feature eigene
if-Pfade; mit ihr ist es Daten.

**Die Reflektion ist damit ein Feature, kein Terminalschritt**
(#18 präzisiert): an = finales Gate vor DONE (Default für
Qualitäts-Recipes), aus = DONE bei leerer Queue (billige
Pipelines legitim).

**Billig-Modus als Nebeneffekt:** `route` abschaltbar →
interpret erzeugt rein getemplatte Ketten, Verzweigungen
laufen auf mechanische Fallback-Politik (Retry bis Cap →
BLOCKED/escalate). Benjy wird damit auch „Vogon-light für
dynamische Item-Listen" — ohne dass jemand Vogon-YAML
schreibt. Der Voll-Modus (alle Features) bleibt das ent-
worfene Gesamtbild; das Multi-Tool ist Parametrisierung,
kein neues Design.

**Drei Grenzen:**

1. Features schalten **Stufen und ihre Parameter** — sie
   definieren keine neuen Kontrollfluss-Formen. Wer eigene
   Graphen will, ist bei Vogon (Grenztest §3b unverändert).
2. Der **v1-Feature-Katalog ist engine-intern** über eine
   Registry-Bauform (`Map<Name, FeatureHandler>`, analog
   `ThinkEngineRegistry`) — ein späteres SPI für Addons
   wäre mechanisch, wird v1 nicht gebaut (kein bekannter
   Konsument; Engine-Registry ist selbst kein v1-Plugin-
   System). Rein Benjy-intern → additiv im Sinne von §11a.
3. **Validierung fail-fast beim Spawn:** Feature existiert,
   Chain-Templates referenzieren nur aktive Features,
   `taskTypes` nicht leer — klare Meldung. Recipe-Snapshot-
   Semantik wie überall (Config wird beim Spawn kopiert).

**Verhältnis zu #18:** `taskType` wählt das Chain-Template
**aus den aktiven Features** — die §4c-Tabelle wird zur
taskType-×-Feature-Matrix im Recipe statt hardcoded.

### 4e. Drei-Phasen-Makro-Workflow, Step-Templates, Kriterien-Quellen (2026-09-10)

**Die Phasen sind keine Zustände, sondern Emitter-Konvention**
(keine globale Maschine, #11/#14 unverändert): Interpret/Plan
sind Präfix-Tasks, die Ketten sind der Mittelteil, und wenn die
Queue leer läuft, emittiert die Mechanik den Suffix (verify →
reflect → report → done).

| Phase | Bauteil | Bedingung |
|---|---|---|
| **1 — Einordnung** | `interpret`-Call: taskType, Goal, Kriterien (aus Call **und Quellen**), openQuestions | immer |
| **1.b — Plan** | `plan`-Call: mappt Goal + Step-Templates + Quellen-Kriterien auf Item-Liste | Feature `plan` (z.B. aus für `info`) |
| **2 — Abarbeiten** | Queue + Ketten (`do → check → evaluate → close`) | immer |
| **3 — Prüfen** | Per-Item-Eval + Reflektion gegen ALLE Kriterien (Compliance-Matrix) + `report`-Task | Prüftiefe aus Phase 1 (Features + taskType-Matrix + Plan) |

**Step-Templates (1.b):** pro taskType im Recipe — abgeleitete
Items sind echte Items mit eigenen Ketten. Bewusst **nicht
„Skills" genannt** (in Vance besetzt: runtime-Prompt/Tool-
Bundles); Vance-Skills können später die **Doer** ergänzen,
die Planstruktur ist Step-Template:

```yaml
features:
  plan:
    stepTemplates:
      coding:            # gilt für Items vom Typ coding
        - implement       # das Item selbst
        - unit-tests      # abgeleitetes Item (mech. Check: Tests grün)
        - spec-update     # abgeleitetes Item (Doc im Brain via Doc-Tools)
```

**Verhältnis zur Minimal-Regel (§4, §12a):** Der Plan darf
vollständiger sein als die Interpret-Minimal-Items, weil er
**template-anchored** ist — er *mappt* Ziel + Vorlage +
Checkliste auf Items, er *erfindet* keine Dekomposition des
Unbekannten. Freie explorative Dekomposition bleibt Route-
Sache an Verzweigungen. Damit ist die Anti-Marvin-Regel
präzisiert, nicht gebrochen.

**Kriterien-Quellen:** `criteriaSources` als Interpret-Feature-
Param. Brain-Dokumente mit Anforderungslisten (Banken-/
Compliance-Szenario) werden injiziert; **jeder Eintrag wird ein
strukturiertes Kriterium mit `sourceRef`** — Anforderungs-
dokumente sind erste Klasse, kein „Agent liest irgendwann
mal drüber". Der Plan entscheidet pro Kriterium: braucht es ein
Item (Schritt) oder wird es nur am Ende geprüft
(Qualitätseigenschaft):

```yaml
features:
  interpret:
    criteriaSources:
      - { type: doc, ref: "requirements/abnahme-checkliste.yaml" }
      - { type: doc, ref: "_vance/requirements/compliance.yaml" }
```

**Phase 3 — Abnahme + Report:** Reflektion prüft gegen ALLE
Kriterien (interpretierte + aus Quellen) und liefert die
**Compliance-Matrix** `{criterion, sourceRef, status, evidence}`.
Das `report`-Feature emittiert einen Doing-Task (Worker mit
Doc-Tools + Report-Recipe), der Matrix + Synthese als
Dokument ins Brain schreibt — **Benjy fasst Mongo nie selbst
an**, Report-Schreiben ist Doing wie jedes andere.
END-zu-END (Bank-Szenario):

```
Recipe benjy-bank-coding: interpret (2 Quellen-Docs) + plan
  (stepTemplates) + check + evaluate + reflect + report + escalation
Phase 1   interpret: taskType=coding, Goal + 34 Kriterien
          (12 interpretiert, 22 aus Checkliste mit sourceRef)
Phase 1.b plan: 9 Items (implement/tests/spec nach Vorlage),
          14 Checklisten-Kriterien → Items zugeordnet, Rest end-geprüft
Phase 2   Ketten: do → check (mvn test) → evaluate → close, serial
Phase 3   reflect: Compliance-Matrix 34/34 bzw. 31/34 + gaps
          → report-Task: Doing-Worker schreibt
            "reports/abnahme-2026-09-10.md" ins Brain
          → DONE, Matrix im ParentReport an Arthur
```

Damit sind die Projekt-Varianten erste Klasse: „nicht nur
Projekt-Files, sondern auch Brain-Dokumente aktualisieren"
(= `spec-update`-Items über Doc-Tools) und „Anforderungen als
Brain-Dokument, am Ende Report als Doc" (= criteriaSources +
report).

## 5. Bausteine aus vorhandener Infrastruktur

Das Ermutigende: Benjy ist weitgehend **Kombination existierender
Primitive**, kein Neubau der Worker-Loop.

| Benjy-Bedarf | Vorhandenes Bauteil |
|---|---|
| Schema-gebundene Single-Shot-Calls | `LightLlmService.callForJson` — Jeltz-Retry-Loop als Service-Call, inkl. Korrektur-Message-Append und `maxAttempts` |
| Eskalation auf größere Modelle | LightLm `fallbackModels` über Resilient-Layer (Ketten-Semantik); `callForJsonWithModel` meldet, wer geantwortet hat |
| Konfiguration der Entscheidungs-Arten | Recipe als Config-Profil (`internal: true`), Modell-Alias, Pebble-Template, Retry-Budget — pro Entscheidungstyp ein Profil |
| Doing-Worker | Ford (Engine: „eine Frage → eine Antwort", Worker-Mode → `idle`, Parent steuert erneut; Default-Worker-Marvin/Vogon-Muster) |
| Mikro-Spawn | `process_spawn` + sync `process_steer` (`asyncSteer=false` gibt Reply als `newMessages` zurück) |
| Deterministische Verifikation | `exec_*`/`file_*` via WorkTarget, Build/Test-Output als Ground Truth |
| Zustand im Process-Doc | `ThinkProcessDocument` (todos-Struktur existiert für Frankie — Wiederverwendung offener Punkt, §9) |
| Safety-Nets | Frankie-Pattern: Wallclock pro Arbeitsphase, Idle-Stuck-Detection (adaptiert auf Zyklus-Wiederholungen) |
| Stop-Guards | Shooty STOP/TERMINATE-Punkte wie bei Frankie |
| Model-Quirks / Parser-Robustheit | `model-quirks.yaml` + MessageParser-SPI |
| Tool-Budget pro Mikro-Task | Tool-Surface-Budget (`maxTools`, Familien-Demotion) — aggressiv konfiguriert, Doing-Recipes mit engem `allowedToolsAdd` |

## 6. Recipe-Landschaft

Drei Familien:

1. **Interne LightLm-Profile** (`internal: true`, kein Spawn, kein
   Tool-Use):
   - `benjy-interpret` — Goal → taskType + Kriterien + erste
     Items (nur einmal, darf das größere Modell sein)
   - `benjy-route` — State-Digest → nächster Schritt (der
     hochfrequente Call, kleinstes Modell)
   - `benjy-evaluate` — Ergebnis vs. Kriterien (wenige Calls,
     darf größeres Modell sein)
   - `benjy-reflect` — finales Gate: Goal + Kriterien + Journal
     vs. `achieved` (DONE-Gate, §4c; wenige Calls, darf
     größeres Modell)
2. **Doing-Recipes** (Engine `ford`, enges Tool-Set, 1 Task pro
   Steer): `benjy-do-coding` (file_*/exec_*), `benjy-do-analyze`,
   `benjy-do-doc`, … — nach Bedarf; jedes ist „ein separates
   Prompt"-Modell aus Entscheidung #1.
3. **Benjy-Haupt-Recipe(s)**: `benjy-coding` (Engine `benjy`,
   workTarget, Params: Caps, Eval-Modell-Overrides, `maxWallclockMinutes`
   wie Frankie). `benjy` als Default-Recipe analog Frankie.
   Jedes Haupt-Recipe trägt den **`features:`-Block aus §4d**
   (aktive Stufen + `taskTypes`) — daraus entsteht das
   Multi-Tool: `benjy-coding`, `benjy-research`, `benjy-cleanup`
   … sind dieselbe Engine mit verschiedenen Feature-Sets.

## 7. Modell-Strategie (heterogen, per Alias konfigurierbar)

| Call-Art | Frequenz | Modell |
|---|---|---|
| `benjy-route` | hoch (1× pro Zyklus) | klein/lokal |
| Doing (Ford-Turn) | hoch | klein/lokal (Fallback-Kette dahinter) |
| `benjy-evaluate` | niedrig (1× pro Item-Abschluss) | mittel/groß zulässig |
| `benjy-interpret` | 1× pro Task | mittel/groß zulässig |
| Eskalation (Item wiederholt fail) | selten | groß / oder Item an Frankie-Worker delegieren |

Alles Alias-basiert über die Settings-/Recipe-Kaskade; Tenant
konfiguriert um, Benjy-Code bleibt unverändert.

## 8. Stop-Pfade und Safety-Nets

| Pfad | Quelle | Aktion |
|---|---|---|
| Controller-Done | `benjy-route` → `action: done` | **`llm:reflect`-Gate (§4c)**: `achieved=yes` → Abschlusssynthese, Worker: `DONE` via CloseReason / Session-Primary: `IDLE`; `no` → Gaps als Verzweigung an Route (zählt aufs Runden-Budget) |
| Alle Kriterien pass | Mechanik erkennt leere offene Kriterien | wie Controller-Done (inkl. Reflektions-Gate) |
| External Interrupt | Status `SUSPENDED`/`STOPPED` wie Frankie §4.3 | graceful Exit zwischen Zyklen |
| Wallclock | pro Arbeitsphase (Frankie-Semantik: pro laufender Arbeit, nicht seit `createdAt`) | `BLOCKED` + Diagnose |
| Zyklus-Stuck | identische Route-Entscheidung N× hintereinander auf unverändertem Zustand (Idle-Stuck-Analogon) | `BLOCKED` + Diagnose-Hint |
| Versuchs-Cap pro Item | Same-Item-Retry > Cap | `escalate` → größeres Modell / Frankie-Delegation; erschöpft → `BLOCKED` |
| Runden-Budget global | Gesamtzyklen > Recipe-Param | `BLOCKED` mit Bericht (kleine Controller lieben „ein Test wäre noch gut" — das knickt ein Zahlenwert, kein Prompt) |
| Token-/Kosten-Budget | verbrauchte Tokens pro Task > Recipe-Param (`maxTokensPerTask`, Summe über LightLm- und Doing-Calls) | `BLOCKED` + Diagnose — LightLm-Calls laufen an Lane-Locks vorbei; „kleines Modell × Jeltz-Retry × viele Zyklen" brennt sonst still Tenant-Quota |

Wichtig gegen Klein-Modell-Zirkularität: Caps sind **Mechanik**,
Prompt-Ermahnungen („sei nicht endlos") sind keine Kontrollstruktur —
das Runden-Budget knickt Zirkularität ein, das Token-Budget zusätzlich
die Kosten.

## 9. State-Format (entschieden 2026-09-10)

**Todos als client-facing Wirbelsäule, `engineParams.benjyState`
als Autorität dahinter — hart von der Engine verwaltet.**

`TodoItem` liegt in vance-api (`@GenerateTypeScript`), rendert
per `TODOS_UPDATED` bis in foot/Web-UI und spiegelt über
`WorkerLinkSnapshot.workerTodos` an den Parent — Benjy bekommt
die komplette Client-Sicht gratis. Felder: `id`, `status`
(PENDING/IN_PROGRESS/COMPLETED), `content`, `activeForm`.

Vier Verwaltungsregeln („hart"):

1. **Keine `todo_*`-Tools im LLM-Pool.** Der harte Bruch zu
   Frankie (dort ruft das Modell `todo_create/update/remove`).
   Mutiert ausschließlich die Engine-Mechanik, als abgeleiteter
   Effekt validierter Route/Eval-Ergebnisse: `decompose` →
   `addTodos` (Server-IDs, sequenziell max+1, nie wiederverwendet
   — Frankie-Konvention §9.1); `spawn_doer(itemRef)` →
   `IN_PROGRESS` + `activeForm`; Check+Eval pass → `COMPLETED`;
   `done` → Rest-Items schließen + Report-Synthese.
2. **TodoItem ist die Projektion, `benjyState` die Autorität.**
   Benjy-Arbeitsdaten (`acceptance[]`, `attempts`, `facts[]`,
   Eval-Verdicts, Doing-Worker-Referenzen) liegen **nicht** in
   `TodoItem` (vance-api = öffentlicher TS-Contract für alle
   Engines, bläht jede Frame auf), sondern in einem Benjy-eigenen
   State, **mit denselben Item-IDs gekeyed**. Jede Mutation, die
   client-relevante Felder berührt, projiziert die Engine via
   `ThinkProcessService.addTodos/updateTodos/removeTodos`
   (Optimistic-Locking-Retry wie Frankie). Nie umgekehrt, nie
   durch das Modell.
3. **State-Digest für den Route-Call rendert aus der Autorität**, nicht aus der Projektion — abgeschlossene Items können im Digest wegfallen (Frankies „Plan schrumpft im Prompt") unabhängig von der Client-Sicht.
4. **`TodoItem`/`TodoStatus` bleiben unangetastet.** Fails/
   Eskalation/Versuchszähler werden nicht per Enum-Erweiterung
   client-sichtbar gemacht (API+Client-Fläche für einen
   Engine-Sonderfall); sie sind benjyState-intern und über
   Prozess-Spur/Events sichtbar.

**Geerbtes Verhalten, bewusst übernommen:** Frankies Auto-Clear
(alle Items `COMPLETED` → Liste leert sich, `TODOS_UPDATED` mit
leerer Liste) steckt in der Service-Methode `updateTodos`, die
Benjy miterbt — behalten: ein Verhalten, ein Service, kein
Sonderfall. Der Endzustand steht im DONE-Report und der
Audit-Spur. (Einziger möglicher Ausbruchspunkt, falls der
Endstand in der UI sichtbar bleiben soll.)

Dreischicht-Regel: **Client sieht todos (Projektion) → Engine
hält benjyState (Autorität) → Route/Eval-Calls lesen Digest aus
Autorität.**

### 9a. Wissen vs. Maschinendaten (verfeinert 2026-09-10)

„State + Messages in die Chat-Memory" wird gesplittet, weil
Chat-Memory **kompaktierbar** ist (Sliding-Window, Range-
Recompaction) — und zwei Dinge sehr unterschiedlichen
Schutzbedarf haben:

| | wohin | warum |
|---|---|---|
| **Maschinendaten**: SM-Knoten, Item-Status, Versuchszähler, Acceptance-Kriterien, in-flight-Worker-Ref | `benjyState` (strukturiert) | Compaction darf sie **nie** anfassen — ein kompaktierter Zähler ist ein gelöschter Zähler; nach Resume muss die Machine exakt weiterlaufen |
| **Wissen**: Route-Entscheidungen mit `reason`, Check-Fakten, Eval-Verdicts, Worker-Kurzzusammenfassungen, **Dialog-Turns** (Goal-Wortlaut, Steers, ask_parent-Frage/-Antwort, Reports — #22) | **eigene Prozess-Chat-History** (wie bei allen Engines) | Kompaktierbar **gewollt**: alte Fakten dürfen zu Summaries fallen — der Digest rendert ohnehin bounded |

Klarstellung: „Konversation ist wegwerfbar" (§4) bezog sich auf
die **Doing-Worker**-Historien — deren Ergebnisse kommen als
Steer/Event zurück und landen als kurze Benjy-Nachrichten in der
eigenen History. Die Worker-Details bleiben Wegwerfware, das
destillierte Wissen nicht. Der Digest rendert weiterhin bounded
(state + relevante History-Auszüge), **nie** die rohe volle
History — die Klein-Modell-Kontexthygiene bleibt gewahrt.

## 10. Audit (gelöst 2026-09-10, siehe §9a)

LightLm persistiert nichts — „Audit ist Caller-Verantwortung".
Benjy schreibt pro Zyklus eine **kurze Prozess-Spur als eigene
Chat-Messages** (Wissens-Schicht aus §9a): Route-Entscheidung
(inkl. `reason`), Doing-Steer + Worker-Reply-Referenz, Check-
Fakten, Eval-Verdict; Dialog-Turns (Goal-Wortlaut, Steers,
ask_parent-Frage/-Antwort, #22) laufen im selben Medium mit. Die
Chat-History **ist** damit die Entscheidungs- und Kommunikations-
Spur (lesbarer als eine Frankie-History: kurze
Entscheidungen, keine Token-Ströme), die LlmTraces decken die
Calls selbst ab — ein eigenes Audit-Subsystem entfällt. `reset`
(§4a) löscht Zustand, nie Geschichte. Die konkrete Form ist das
**Journal** (§4b): append-only Einträge pro Task + Worklist-
Block am Ende — damit ist auch die Nachrichtentyp-Konvention
inhaltlich entschieden (Eintragstypen + Worklist-Block); exakte
Feldformen bei Implementierung festlegen.

## 11. Was Benjy bewusst NICHT ist

- **Kein Hub** — kein User-Chat, Ambiguität geht als `ask_parent`
  raus (Hierarchie-Rolle bleibt Recipe-Sache, think-engines §7a).
- **Kein Upfront-Plan-Tree** — Marvin.
- **Keine Phasen-YAML** — Vogon.
- **Keine LM-Agency-Loop** — Frankie (der bleibt für große Modelle
  der bessere Coding-Worker: ein Turn bei Frankie ist billiger als
  drei LightLm-Calls, wenn das Modell die Loop-Disziplin tragen kann).
- **Kein Tool-Use in Route/Eval-Calls** — LightLm ist Single-Shot;
  Tools hat nur der Doing-Worker.

## 11a. Implementierungs-Grenze: andere Think Engines unberührt (2026-09-10)

**Regel:** Die Benjy-Implementierung lässt andere Think Engines
unberührt. Ist eine Änderung daran nötig, muss sie **vorab
begründet und freigegeben** werden.

**Erlaubt ohne Freigabe** (rein additiv):

- Neue `BenjyEngine`-Klasse + Benjy-eigene Klassen (Queue-
  Handling, Result-Handler, Journal-Renderer, Digest-Renderer)
- Neue Recipes: `benjy`/`benjy-coding`, `benjy-do-*` (Ford-
  Recipes), interne LightLm-Profile (`benjy-interpret/route/
  evaluate`), Manuals
- **Additive Nutzung** geteilter Bauteile über existierende
  Methoden: `ThinkProcessService.addTodos/updateTodos/`  `removeTodos`,
  `LightLlmService.callForJson(WithModel)`, `process_spawn`/
  `process_steer`, Tool-Budget per Config, `WorkerLinkSnapshot`
  lesen, `engineParams`-Feld für `benjyState`

**Freigabe-pflichtig** (jede nicht-additive Zeile):

- `ThinkEngine`-Interface, Lifecycle-Kontrakt,
  `ThinkEngineContext`, `ThinkProcessStatus`-Semantik —
  Framework-Fläche aller Engines
- **Verhaltensänderungen** geteilter Services (Klassiker:
  `updateTodos`-Auto-Clear umbiegen oder ein Flag ergänzen —
  deshalb #9 „erben statt ändern")
- `TodoItem`/vance-api-Erweiterungen (TS-Contract, alle Clients,
  alle Engines)
- `LightLlmService`-Verhaltensänderungen (Discovery, Follow-Up
  und Co. hängen dran)
- Neue persistierte Strukturen oder Service-Methoden in
  **vance-shared** (erweitert keine Engine, aber gemeinsame
  Fläche → Review aller Betroffenen)

**Review-Form:** Der PR-Diff zeigt es — Engine-Pakete der
anderen (`frankie/`, `arthur/`, `ford/`, `marvin/`, `vogon/`,
`trillian/`, …) und Framework-Interfaces müssen unberührt
bleiben; ist eine Stelle betroffen: erst Begründung + Freigabe,
dann Code. Nebengewinn: Benjy ist unabhängig merge- und
revertierbar, die Test-Suiten der anderen Engines sind die
gratis Regressionssicherung.

## 12. Offene Punkte (für die Verfeinerung)

1. **Worker vs. Session-Primary — entschieden 2026-09-10:**
   v1 Worker-only; Session-Primary als benannter v2-Punkt.
   Details §2 (Entscheidung #8). Modus-Tabelle (was sich in v2
   ändert, damit v1 nichts verbaut):

   | Aspekt | Worker (v1) | Session-Primary (v2) |
   |---|---|---|
   | `done` | `closeProcess(DONE)` + ParentReport (`summarizeForParent`) | Status `IDLE`, Session bleibt offen für Folge-Task (Frankie §4.2-Muster) |
   | `ask_parent` | Route-Action → `BLOCKED` + `ProcessEvent` an Parent; Frage zusätzlich als Assistant-Turn in der eigenen Chat-Memory (#22), Antwort als Steer/User-Turn zurück (Trillian-`trillian_ask`-Muster: parken statt schließen) | `BLOCKED` + Frage als sichtbare Assistant-Message im Session-Chat; Auto-Wakeup auf User-Antwort (Status-Maschine think-engines §5) |
   | Goal-Quelle | Spawn-Goal vom Parent | UserChatInput |
   | Mid-run-Steer | via Parent (`process_steer`) | direkt in die Pending-Queue; Drain am nächsten Zyklus-Rand → Route-Call sieht die Korrektur im Digest (Kriterien-Revision zur Laufzeit) |

   `BLOCKED` ist in beiden Modi der Warte-Status mit Auto-Wakeup;
   der Unterschied liegt nur im Ausgangskanal (ProcessEvent an
   Parent vs. sichtbare Chat-Nachricht). v1 kodiert „Parent
   existiert" **nicht** hart, außer im `ask_parent`-Branch.
   **v2-Trigger (namentlich):** Fuß/Web-Coding-Session auf einem
   lokal-klein-Modell-Setup ohne Big-Model-Hub — wenn dieser
   Betrieb real wird, nicht „irgendwann vielleicht".
   Spawner in v1: Arthur (`process_spawn`, `listed: true`) und
   Vogon-Pläne (`agent_task` mit Recipe `benjy-coding`).

   **Zusätzlich benannt (v2-Kandidat):** `ask_parent` parkt in v1
   die gesamte Queue (BLOCKED). Das Queue-Modell erlaubt
   alternativ, ein einzelnes Item zu parken und andere weiter
   abzuarbeiten (Route-Entscheidung pro Item). Bewusst nicht
   v1 — Serialität ist gesetzt; benannt statt vergessen.
2. **State-Format** §9: entschieden 2026-09-10 — todos als
   Projektion (hart engine-verwaltet, keine `todo_*`-Tools),
   `benjyState` als Autorität mit denselben IDs. Offen bleibt nur
   das exakte Feldinventar von `benjyState` (bei Implementierung
   festlegen).
3. **Audit-Form — gelöst 2026-09-10:** Die eigene Chat-History
   **ist** die Entscheidungs-Spur, konkret als **Journal**
   (§4b: append-only Task-Einträge + Worklist-Block am Ende,
   engine-geschrieben), die LlmTraces decken die Calls ab; ein
   eigenes Audit-Subsystem entfällt. `reset` löscht Zustand,
   nie Geschichte (§4a). Exakte Feldformen von Journal-Format und
   Dialog-Turns (#22) bei Implementierung festlegen.
4. **Doing-Granularität — entschieden 2026-09-10 (#16):**
   `worker:do`-Payload trägt zwei Attribute:
   - **`maxToolCalls`**: `>0` = Cap, **`0` = keine Tool-Calls**
     (pure Generierung — Doer antwortet nur), **`<0` =
     unlimited** (Ausnahmen). Default aus dem Recipe (z.B.
     `benjy-do-coding` → 15), Route-Call kann pro Task
     überschreiben. Iteration gehört Benjy, nicht dem Doer.
   - **Reasoning-Level**: `ThinkingLevel` (OFF/MINIMAL/LOW/
     MEDIUM/HIGH) — existiert bereits (`AiChatOptions`/
     `params.thinking`) mit Capability-Downgrade auf OFF bei
     nicht-thinking-fähigen Modellen. Engine-Defaults pro
     Task-Typ (route → OFF/LOW, interpret → HIGH, evaluate →
     MEDIUM/HIGH, worker:do → Recipe-Default), Route-Call kann
     überschreiben (heikles Item → HIGH).
   - **Granularitätsregel:** ein Item = eine geschlossene,
     testbare Einheit — nicht atomarer (Tool-Call-Ebene =
     Queue-Rauschen), nicht gröber („Refactor den Server" =
     Marvin-Territorium).
   - **Split-Erkennung:** Doing-Task überschreitet Budget /
     Worker meldet Unvollständigkeit → Verzweigung → Route-
     Call entscheidet Split in neue Items vs. Vergrößerung.
   - **Bekannte Lücke:** `LightLlm` liest `params.thinking`
     heute nicht → additive Ergänzung `params.thinking` →
     `thinkingLevel` (analog `applySamplingParams`, Default
     unverändert). Im Sinne von §11a additiv, aber geteilte
     Fläche → review-pflichtig. Für `worker:do` prüfen, ob
     per-Task Thinking über Caller-Merge in die Spawn-Params
     fließt (Implementationsdetail).
5. **Trivial-Gate — aufgelöst 2026-09-10 (#17):** Kein
   Sonderweg: trivial = „ein Item, eine Kette" (normale
   Route-Entscheidung, kein `direct: true`, kein Gate). Die
   Frankie-vs-Benjy-Auswahl ist Spawner-Sache (Modell-
   Landschaft / User / Recipe-Beschreibung), nie Benjy-
   Laufzeit; Eskalation ist fehlerbasiert (Machbarkeits-
   Notnagel), nicht aufgaben-größenbasiert. Motiv-Korrektur:
   Machbarkeit auf kleinen lokalen Modellen ist das
   Primärziel — Geschwindigkeit kein Auswahlkriterium (§0).
6. **Sync/Async:** Alle Doing-Steers sync auf Benjys Lane? Die
   Task-Queue macht Parallelität zur v2-Historie (zwei ready-Tasks
   poppen statt einer) — v1 bewusst seriell.
7. **Controller-Kosten:** LightLm-Calls + Spawn-Overhead —
   messbar machen (Metrics wie `vance.benjy.cycles`,
   `vance.benjy.llm.calls`). Gegenmittel sind #11 (Route feuert
   nur an Verzweigungen, Happy-Path ist Mechanik) und der
   Billig-Modus (§4d, `route` abschaltbar); das Trivial-Gate ist
   mit #17 entfallen.
8. **Compaction-Verhältnis:** Benjys Kontext ist pro Call winzig —
   braucht er Memory-Compaction überhaupt? (Vermutlich nur für die
   Doing-Worker, die eigene kurze Histories haben.)
9. **Lunkwill-Andockpunkt:** instructions/general/engines.md nennt
   Lunkwill als Ticket-Abnehmer, der Frankie steuert — Benjy als
   möglicher Ausführungs-Worker für iterative Ticket-Strecken?
   Später klären.
10. **Wie-do-i-Anbindung:** Manuals für Benjy-Verhalten (wann
    dekomponieren, wann eskalieren) nach Prompt-Disziplin
    (prompts-and-manuals) — Capability-Detail >5 Zeilen
    gehört ins Manual.
11. **Finale `taskType`-Liste:** v1-Kandidaten `info` /
    `coding` / `planning` / `analysis` (§4c) sind benannt, aber
    **nicht final** (User-Anforderung 2026-09-10: „hier
    müssen wir eine finale Liste noch finden"). Vor
    Implementierung festlegen — jede Erweiterung braucht eine
    Chain-Vorlage + Regel, welche Verifikationsstufen gelten.
12. **Step-Template-Bibliothek:** Form und Ablageort der
    Schritt-Vorlagen aus §4e (Recipe-inline vs. geteilte
    `_vance`-Dokumente, Vererbung/kaskade) + der finale
    Kriterien-Quellen-Typen (v1: `doc`) — bei Implementierung
    festlegen. Abgrenzung zum Vance-Skill-System dokumentieren
    (§4e benennt sie bereits).

## 12a. Ziel-Check (2026-09-10)

**Ziel erreicht auf Plan-Ebene:** Die Kette vom Ziel (Coding-Engine
neben Frankie, Machbarkeit auf kleinen lokalen Modellen) zu den
Entscheidungen ist lückenlos: Engine-Agency vs. Frankie-LM-Agency
(§3), jeder Call gebunden + schema-validiert, ThinkingLevel-
Capability-Downgrade, Route nur an Verzweigungen, Ford-Doer mit
Budget, Queue/Journal ohne eigene Mechanik für Stopp/Ansprech-
barkeit. Die Engine ist bewusst aufgabenform-agnostisch, Coding
lebt in den Recipes (korrektes Vance-Idiom); die mechanische
Verifikation ist der Kern dessen, was Klein-Modell-Coding
machbar macht. **Pure-Lokal-Betrieb funktioniert ohne großes
Modell:** Interpret/Eval dürfen größere Modelle, benötigen sie
nicht — auf rein lokalem Setup laufen alle Calls klein, das
Design degradiert sauber (Menüwahl statt Planung, Retry statt
Eskalation).

**Zwei Befunde aus dem Check:**

1. **Drift-Gefahr geschlossen:** Der Interpret-Call darf **kein
   Upfront-Plan** erzeugen — sonst wäre Marvins Problem (großer
   strukturierter PLAN-Call vorab) durch die Hintertür wieder
   da, nur versehentlich und mit kleinem Modell. Regel: Interpret
   liefert bewusst **minimal** (Goal-Deutung + Kriterien + die
   **ersten 1–3 Items**); Dekomposition ist inkrementell —
   Route ergänzt Items an Verzweigungen, sobald Fakten aus
   Checks vorliegen. Konsistent mit #7/#11, jetzt explizit.
2. **Papier-Maßnahme bewusst ungenutzt — v2-Kandidat:**
   Test-Time-Compute (Best-of-N/Voting, „dieselbe Frage N-mal
   billig stellen, mehrheitlich entscheiden") bleibt v1
   draußen (Serialität; die Risikostelle „falscher Patch"
   fängt heute die mechanische Verifikation ab, besser als
   Voting). Passt später zur Queue (N `worker:do`-Tasks +
   Vote-Task). Benannt statt vergessen.

**Scope-Sanity:** Neu-Bauteile überschaubar (Queue+Handler,
Journal-Renderer, Digest-Renderer, `benjyState`) auf
vorhandenen Primitive; Niveau Frankie-vergleichbar. v1-Straffung
bei Implementierung möglich (Check im Do-Handler statt eigenem
Task-Typ; Eval nur bei nicht-mechanisierbaren Kriterien).

**Nächster Schritt:** Implementierungs-Phasierung oder
Übergang in `specification/public/benjy-engine.md` — die
restlichen offenen Punkte (§12.6–§12.10) sind Tendenzen mit
Resolve-Fahrplan, keine Design-Risiken mehr.

## 13. Verwandte Dokumente

- `specification/public/arthur-engine.md` — nächster Verwandter:
  strukturierte Action-Loop, Ford-Delegation, Action-Loop-Judge
  (LightLm-Meta-Call als Präzedenzfall); Abgrenzung §3a
- `planning/archive/action-loop-judge.md` — Judge-Design-Historie
  (Bremse am Rand — Benjy verallgemeinert das Muster)
- `specification/public/frankie-engine.md` — Geschwister-Engine,
  Stop-Pfad-Katalog, Safety-Net-Semantik
- `specification/public/light-llm-service.md` — Controller/Eval-
  Calls, `callForJson`, Fallback-Kette
- `specification/public/ford-engine.md` — Doing-Worker
- `specification/public/think-engines.md` — Registry, Lifecycle,
  Hierarchie-Rollen (§7a), Service-Engine-Topologie (§7b)
- `specification/public/jeltz-engine.md` — Ursprung des Schema-
  Retry-Patterns (Benjy nutzt das Pattern via LightLm, nicht die
  Engine)
- `specification/public/trillian-engine.md` — `trillian_ask`
  (parken statt schließen) als ask_parent-Präzedenz im Worker-Mode
- `specification/public/vogon-engine.md` — Abgrenzung §3b („Vogon
  denkt nicht selbst" vs. Benjys LightLm-Übergänge; Plan-Snapshot
  vs. Laufzeit-Items; Kombination als agent_task-Recipe)
- `specification/public/server-tools.md` §14 — Tool-Surface-Budget
- `specification/public/shooty.md` — Stop-Guards
- `instructions/general/engines.md` — Engine-Portfolio, Benjy-TODO
- Analyse-Grundlage: arXiv 2506.02153 (Belcak et al., NVIDIA
  Research 2025)
