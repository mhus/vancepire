# Wonko — die Engine, die nach dem Sinn fragt

> Planungsdokument (2026-10-14). Konzept und entschiedene Vorgaben.
> **Erster lauffähiger Ausschnitt umgesetzt** (2026-10-14): Loop, Register im
> Memory, Mandat inkl. Kategorie-Regeln, Fragenpaket über Chat-Meta +
> typisierter Rückkanal, Freitext-Interpretation, Konvergenz, TODO-Fortschritt,
> Bericht — Umsetzung und offene Teile: `../../readme/wonko-engine.md`.
> **Prüfliste (§4a, Phase 2a) umgesetzt** (2026-10-14) inkl. Ausgabe-Vertrag
> §4a.8; E2E gegen einen künstlichen Regel-Satz grün. Der Ablauf einer Runde (§4) ist eine Richtung, kein
> fester Phasenplan — entscheidend ist, dass der Loop **immer wieder** läuft,
> Antworten einarbeitet und sich merkt, was geklärt ist.
>
> Anknüpfung:
> [`user-interaction.md`](../../specification/public/user-interaction.md)
> (Item-Types §4, AnswerPayload §6, Antwort-Routing §10.2),
> [`maximegalon-system.md`](../../specification/public/maximegalon-system.md)
> (Thread-Modell, kein Antwort-Tool §8),
> [`arthur-engine.md`](../../specification/public/arthur-engine.md) (ASK_USER),
> [`benjy-engine.md`](../../specification/public/benjy-engine.md)
> (`openQuestions` → `parkOnQuestion` → `reset`, `ask_parent`),
> [`slartibartfast-engine.md`](../../specification/public/slartibartfast-engine.md)
> (CONFIRMING: N Annahmen in einem APPROVAL — alles-oder-nichts),
> [`frankie-engine.md`](../../specification/public/frankie-engine.md)
> (Abgrenzung §1.2), [`work-target.md`](../../specification/public/work-target.md)
> (Code-Zugriff), `app-designer.md`
> (Design-Gegenstand), [`think-engines.md`](../../specification/public/think-engines.md),
> [`recipes.md`](../../specification/public/recipes.md).

---

## 1. Ziel

Wonko prüft einen **Gegenstand** — Dokumente, Specs, Pläne, Source Code,
Designs — auf Sinn, Widerspruch und Lücken und **klärt ihn mit dem User**,
bis nichts Klärungswürdiges mehr übrig ist oder der User genug hat. Was er
selbst entscheiden darf, entscheidet er selbst und legt es offen (Mandat,
§6).

Wonko schreibt nicht die Lösung. Sein Ergebnis sind **geklärte Befunde und
Entscheidungen**. Fixen/Umsetzen kann danach ein anderer Process — z.B.
Frankie mit genau dieser Liste als Auftrag.

### 1.1 Warum eine Engine und kein Recipe

Die Regel „neue Fähigkeit = Recipe" gilt; Wonko ist trotzdem eine Engine,
weil seine **Schleife strukturell anders** ist: Zustand ist ein
**Register über Runden und Läufe** (§5), nicht eine Task-Queue (Benjy), ein
Task-Tree (Marvin) oder eine Phasen-Strategie (Vogon). Die Varianten — Doc,
Code, Design — sind Recipes über der einen Engine (§7).

### 1.2 Flexibel, aber nicht Frankie

Frankie arbeitet in einem Loop ab, bis die Arbeit getan ist. Wonko arbeitet
auf **Klarheit** hin und hält an, wo jemand entscheiden muss. Daraus folgt
die Aufteilung:

| | Wer | Was |
|---|---|---|
| **Außen** | Code | Runden, Register, Mandat-Grenzen, Abhängigkeitsordnung, Konvergenz, Kanal |
| **Innen** | LLM mit Tools, agentisch | lesen, suchen, vergleichen, selbst klären, Befunde formulieren, Kategorien pflegen (§6.4) |

*Wie* Wonko klärt, ist frei; *wann* er fragt und was er selbst entscheiden
darf, ist Regel.

---

## 2. Was es schon gibt (Stand 2026-10-14)

| Mechanismus | Mehrere Fragen? | Antwort zurück als |
|---|---|---|
| ASK_USER (Arthur/Eddie, `QuestionCanvas.vue`) | nein — eine Frage, Options-Liste | Klartext-Chat-Message |
| Inbox APPROVAL / DECISION / FEEDBACK | nein — ein Item = eine Frage | strukturiertes `AnswerPayload` → `SteerMessage.InboxAnswer`, Process parkt |
| STRUCTURE_EDIT (JSON-Schema-Formular) | ja, aber nur Spec (v2) | — |
| Slartibartfast `ConfirmingPhase` | N Annahmen in einem APPROVAL | alles-oder-nichts |
| Benjy `parkOnQuestion` | N Fragen als Bullet-Liste | Freitext, LLM zerlegt |
| `vance-form`, Wizards, Setting-Forms | viele Felder | in Daten-Doc / Prompt / Settings, **nicht** an eine Engine |
| Skill `code-review` | — | One-Shot-Bericht, kein Dialog |

Es gibt **keine** Möglichkeit, mehrere Fragen mit **getrennten,
strukturierten** Antworten auf einmal zu stellen. Das baut dieses Vorhaben
(§8).

Merken: `UserMemoryService` (`user/persona.md`, `user/facts.md`, Action
`LEARN`) ist cross-session und user-weit; `ScratchpadService` ist
process-scoped. Vergangene Inbox-Antworten liest heute keine Engine zurück.

---

## 3. Gegenstand

Die Engine kennt den Gegenstand nur über eine kleine SPI — damit dieselbe
Schleife Docs, Code und Designs prüft:

```
WonkoSubject
  describe()          → Titel, Art, Umfang
  sections()          → prüfbare Abschnitte (Doc-Abschnitt, Datei/Hunk, Design-Seite)
  read(section)       → Inhalt (Text; bei Design auch Bild-Referenz für Vision)
  changedSince(mark)  → geänderte Abschnitte (documents.changed, git, Datei-mtime)
```

| Art | Gegenstand | Zugriff |
|---|---|---|
| `documents` | ein oder mehrere Projekt-Dokumente | Document-Service |
| `code` | Pfadmenge, Modul oder Diff (`base..head`, Working-Tree) | WORK-Target (`file_*`, `exec_*` für `git`) |
| `design` | Design-Ordner (App Designer), Canvas, UI-Spec | Document-Service + Vision-Modell für Rendering/Screenshots |

Neue Arten (z.B. Kit, Recipe-Set) sind neue SPI-Implementierungen, keine
Engine-Änderung.

---

## 4. Der Loop

### 4.1 Eine Runde (v1 — umgesetzt; Zielbild ist die Prüfliste §4a)

0. **Neu einlesen** (§5.4) — hat sich der Gegenstand seit der letzten
   Runde geändert, Anker der betroffenen Themen neu zuordnen.
1. **Prüfen** — die Linsen des Recipes (§4.2) über den Gegenstand. Das
   Register (§5) steht **im Prompt**: „diese Themen sind geklärt — melde
   dazu nur echte neue Widersprüche". Ergebnis: Befunde, jedem ein Thema
   und eine Kategorie (§6) zugeordnet.
2. **Selbst klären** — agentisch, mit Tools: steht die Antwort im Projekt
   (verlinkte Docs, `agent.md`, Memory, bei Code: Aufrufer, Tests,
   `git log`, Spec)? Dann Befund `resolved` mit Quelle. Kann Wonko eine
   plausible Annahme treffen, wird aus der Frage eine **Bestätigung**
   („Ich gehe von X aus — stimmt das?").
3. **Mandat anwenden** (§6) — je Befund: selbst entscheiden
   (`decided`, protokolliert), bestätigen lassen, oder offen fragen.
4. **Auswählen** — Rangfolge nach Gewicht (§4.3), Abhängigkeiten (§4.4),
   bis `maxQuestionsPerRound`.
5. **Fragen** — ein `QuestionSet` (§8) über den Kanal (§8.5), Process parkt.
6. **Einarbeiten** — die Antwort wird **interpretiert, nicht nur
   abgelegt**: sie kann mehrere Themen auf einmal schließen („machen wir
   alles synchron" erledigt Retry, Timeout und Queue), eine frühere Antwort
   ersetzen oder eine neue Frage aufwerfen. Register aktualisieren, bei
   `apply: document` den Gegenstand ändern.
7. **Konvergenz prüfen** (§4.5) → nächste Runde oder Ende.

Nach einer Antwort wird **der ganze Gegenstand** neu geprüft (v1) — eine
Antwort kann etwas weit Entferntes berühren. Das Register im Prompt
verhindert, dass dabei Erledigtes erneut hochkommt. Delta-Prüfung ist v2
(§10).

**Ende eines Laufs:** Ergebnisbericht mit vier Blöcken — *geklärt*,
*habe ich entschieden* (mit Begründung, §6.3), *offen* (`later`,
`unknown`, ungelöste Konflikte), *selbst nachgelesen* (mit Quelle).
Register speichern.

### 4.2 Linsen

Die Prüfungen sind getrennte Aufgaben; das Recipe bestimmt Satz und
Zuschnitt. Ein großes Modell darf mehrere Linsen in einem Call fahren, ein
kleines bekommt eine pro Call — die Schleife bleibt dieselbe.

| Linse | Prüft |
|---|---|
| Plausibilität | ist die einzelne Aussage sinnvoll? |
| Widerspruch | widersprechen sich Aussagen (innerhalb des Gegenstands und gegen Referenzen)? |
| Lücke | was fehlt? — gegen eine recipe-spezifische Checkliste |
| Schwammig | vage Formulierungen („schnell", „bei Bedarf", „etc.") |
| Absicht (Code) | ist das so gewollt? — geschluckte Fehler, Race, auffällige Abkürzung |
| Zustände (Design) | leer / Fehler / Laden / mobil / lange Texte bedacht? |

### 4.3 Gewicht

Drei Stufen statt Zahlen-Scores (LLM-Zahlen rauschen):

| Stufe | Bedeutung | Behandlung |
|---|---|---|
| `blocker` | Widerspruch, fehlende Kernangabe, wahrscheinlicher Fehler | wird gefragt, mindestens bestätigt — auch gegen das Mandat (§6.2) |
| `important` | relevante Lücke oder Unklarheit | nach Mandat |
| `minor` | Formulierung, Kosmetik | nur im Ergebnis, nicht gefragt (außer Recipe sagt anders) |

Innerhalb einer Stufe zählt **Wirkung**: eine Frage, deren Antwort fünf
andere Befunde auflöst, kommt vor fünf Einzelfragen.

### 4.4 Von grob nach fein

- **Wurzel zuerst.** Hängt Frage B von der Antwort auf A ab („wie viele
  Retries?" vs. „gibt es Retries?"), wird B in derselben Runde **nicht**
  gestellt. Oft erledigt sich B durch A.
- **Breite vor Tiefe.** Runde 1 fragt die Grundsatzthemen über den ganzen
  Gegenstand; tiefer geht es nur dort, wo der User substanziell geantwortet
  hat.
- **„passt so" kappt den Ast.** Ein `settled`-Thema schließt alle
  Unterthemen. Themen-Keys sind deshalb hierarchisch
  (`retry-policy/backoff`).

### 4.5 Konvergenz und Ende

Der Loop endet, wenn

- keine Frage über `minor` übrig ist;
- der User abbricht (Engine-Command `/done`, oder „reicht" als Antwort);
- er **nicht konvergiert**: zwei Runden ohne Rückgang offener Themen, oder
  ein `answered`-Thema kommt erneut als Befund hoch (Kreis) → nicht noch
  einmal fragen, im Ergebnis als ungelösten Konflikt melden;
- der User **ermüdet**: zwei Runden überwiegend `later` → Pause mit
  Zwischenstand statt weiterfragen;
- `maxRounds` erreicht ist — mit Rest-Liste, nicht stumm.

### 4.6 Einarbeiten in den Gegenstand

Param `apply`:

- `register` (Default) — Antworten landen nur im Register; der Gegenstand
  bleibt unberührt.
- `document` — Wonko schreibt Klärungen in den Gegenstand (normaler
  `doc_*`-Weg, Lock/ETag wie jeder andere Schreiber). Nur für Art
  `documents`; Code und Design ändert Wonko nicht.

### 4.7 Fortschritt als TODO-Liste

Sobald die Arbeitsliste einer Runde feststeht, zeigt Wonko sie dem User
über die vorhandene **TODO-Darstellung** (`TodoItem` mit
`PENDING`/`IN_PROGRESS`/`COMPLETED`, `ThinkProcessService.setTodos` +
`PlanModeEventEmitter.emitTodosUpdated` → `todos-updated`; gerendert in
`ChatView.vue` und foot `TodosUpdatedHandler`). Vorbild ist Zaphod, der
seine Liste ebenfalls **aus Code** pflegt — kein LLM-Tool, weil der äußere
Loop Code ist (§1.2).

Was in der Liste steht, folgt der Runde:

| Phase der Runde | TODO-Einträge |
|---|---|
| Neu einlesen (§5.4) | „Register abgleichen" — ein Eintrag |
| Prüfen | ein Eintrag pro Abschnitt/Datei/Design-Seite (`activeForm`: „Prüfe Abschnitt Fehlerbehandlung") |
| Selbst klären | ein Eintrag pro Befund, der nachgelesen wird („Lese Order.java zu *amount*") |
| Fragen | „3 Fragen an dich" — bleibt `IN_PROGRESS`, solange das Set offen ist |
| Einarbeiten | „Antworten einarbeiten" |

Die Liste wird **pro Runde** neu gesetzt, nicht über den Lauf
akkumuliert — sonst wächst sie über sechs Runden auf Dutzende Einträge.
Rundennummer und Stand (offen/geklärt/entschieden) stehen im ersten
Eintrag. Bei Laufende wird die Liste geleert (Zaphods
`clearTurnTodos`-Muster).

---

## 4a. Die Prüfliste — der Loop für große Gegenstände

> Entschieden 2026-10-14. Ersetzt den Rundenablauf von §4.1 als innere
> Mechanik; v1 (umgesetzt) ist der Sonderfall „ein Punkt `check` über den
> ganzen Gegenstand". Auslöser: echtes Szenario — eine neue Anforderung
> gegen ~120 Vorschriften-Dateien einer Bank prüfen.

### 4a.1 Warum

Ein Prüf-Aufruf mit allem im Prompt skaliert nicht (Kontextfenster, und
das Modell soll den Maßstab nicht selbst reviewen). Ein freier Agent
„bis kein Tool-Call mehr kommt" ist nicht steuerbar. Dazwischen: **eine
Warteschlange kleiner, typisierter Prüfpunkte ist der Zustand** (Muster
Benjy — das Muster, nicht der Code). Ende ist **„kein offener Punkt
mehr"**, nicht „kein Tool-Call mehr".

### 4a.2 Gegenstand und Maßstab

- `subject` — was geprüft wird (die neue Anforderung).
- `references` — woran gemessen wird (Vorschriften, bestehende Specs):
  Ordner, Pfadliste oder RAG-Index. Referenzen werden **nicht** reviewt,
  nur herangezogen.

### 4a.3 Punkt-Typen

| Typ | Handler | Erzeugt |
|---|---|---|
| `decompose` | Gegenstand in prüfbare Aussagen zerlegen (ein Aufruf pro Abschnitt) | je Aussage `locate`; ohne `references` direkt die Linsen aus §4.2 |
| `locate` | einschlägige Referenz-Passagen zu einer Aussage finden — kleiner Such-Agent (`doc_grep`, `doc_find`, `rag_query`, `doc_read_lines`), Budget ~8 Aufrufe, wählt **hart** (Top 3–5) | je Passage `compare` |
| `compare` | Aussage gegen Passage: widerspricht / erfüllt / nicht einschlägig | Befund oder nichts |
| `coverage` | pro Thema der Anforderung: welche Pflichten der einschlägigen Vorschriften fehlen? | Befunde „fehlt" |
| `verify` | steht das Zitat des Befunds wirklich so in der Referenz? **Code**, kein Modell | Befund bestätigt oder verworfen |
| `ask` | Befund, den der User klären muss | Eintrag im Fragen-Pool (§4a.5) |
| `recheck` | nach einer Antwort die betroffenen Aussagen neu prüfen | `compare` nur für diese |

Jeder Befund trägt seinen **Beleg** (Referenz-Datei + Passage). Ohne
bestandenes `verify` wird er weder gefragt noch berichtet.

### 4a.4 Bündeln: logische vs. physische Einheit

Ein Prüfpunkt bleibt die logische Einheit (Status, Dedup, Register). Der
Aufruf ist die physische — **Chunks wie bei Wowbagger**: schnelles
tool-loses Modell, Thread-Pool, Modell-Gate pro Lauf. Gebündelt wird
nach gemeinsamem Kontext:

- eine Aussage × mehrere Passagen, oder
- mehrere Aussagen × dieselbe Passage.

Der gemeinsame Teil steht einmal im Prompt; die Antwort ist eine Zeile
pro Punkt-Key. Fehlende Zeilen gehen zurück in die Queue, nicht der ganze
Chunk. 3600 Vergleiche à 20 pro Chunk sind 180 Aufrufe — tragbar.
`locate` wählt trotzdem hart aus: nicht wegen der Kosten, sondern weil ein
Vergleich gegen eine unpassende Vorschrift Schein-Befunde erzeugt, und die
landen als Fragen beim User.

### 4a.5 Fragen-Pool statt Runden

Befunde, die der User klären muss, sammeln sich im Pool. Gefragt wird
(ein `QuestionSet`, §8), wenn

- der Pool `maxQuestionsPerRound` erreicht, oder
- in der Queue nur noch Punkte stehen, die von offenen Fragen abhängen.

Die „Runde" ergibt sich daraus. Während ein Set offen ist, arbeitet die
Queue unabhängige Punkte weiter (früher v2 §3.10 — hier fällt es mit ab).
Eine Antwort erzeugt `recheck`-Punkte **nur** für die betroffenen Aussagen
— die Delta-Prüfung entsteht von selbst.

### 4a.6 Liste pflegen

- **erweitern** — jeder Handler darf Punkte anhängen (dedupliziert: gleiches
  Paar Aussage × Passage nie zweimal);
- **streichen** — „passt so" auf ein Thema entfernt alle offenen Punkte
  darunter;
- **leeren / neu aufmachen** — Gegenstand gewechselt oder User wechselt das
  Thema: Queue leeren, neues `decompose`. Das Register bleibt.
- **sortieren** — Blocker-verdächtige Aussagen und Kernthemen zuerst, damit
  ein Abbruch das Wichtigste schon erledigt hat.

### 4a.7 Budget und Ende

- Ende: Queue leer **und** Fragen-Pool leer → Bericht.
- Budget pro Lauf (Aufrufe, Tokens). Erschöpft → Checkpoint-Frage wie
  Benjy: „noch N Vergleiche offen — weiter?" (die Antwort gibt Budget
  frei; das Modell entscheidet nie über die eigenen Grenzen).
- Fortschritt: die Queue ist die TODO-Anzeige (§4.7), gruppiert nach Typ
  („Vergleiche 140/600").

### 4a.8 Festes Ausgabeformat, Ausweg, Grund

Entschieden 2026-10-14. Drei Regeln für **jeden** Punkt-Handler:

1. **Definierter Output statt Tool-Aufruf zum Notieren.** Jeder Typ hat ein
   Schema, das genau das Ergebnis beschreibt; der Code liest es und trägt
   ein. Das Modell ruft kein Tool, um ein Ergebnis zu vermerken. Tools gibt
   es nur, wo wirklich gesucht wird (`locate`) — auch dort endet der Lauf
   mit dem festen Ergebnis-Schema.
2. **Immer ein Ausweg.** Jedes Schema hat einen Ausgang „kann nicht
   ermittelt werden" (`cannot_determine`, bzw. `none` / `not_applicable`).
   Das Modell muss nie etwas erfinden, um das Format zu erfüllen — das
   ist der wichtigste Schutz gegen Halluzination. Ein `cannot_determine`
   wird **nie** still zum Befund: er wird zur offenen Frage (`ask`) oder
   steht im Bericht unter „unklar" — mit Grund.
3. **Jede Entscheidung mit Grund.** `reason` ist Pflichtfeld in jedem
   Ergebnis, bei Listen pro Eintrag. Das gilt auch für Entscheidungen des
   **Codes**: Mandat entscheidet selbst, Befund verworfen (`verify`
   negativ, Settled-Ast, Duplikat), Punkt gestrichen — der Code schreibt
   seinen Grund ins Register. Der Bericht kann zu jedem Punkt sagen,
   warum er so steht.

| Typ | Ergebnis (Kern) | Ausweg |
|---|---|---|
| `decompose` | `claims[]: {text, anchor, reason}` | `outcome: not_decomposable` + `reason` |
| `locate` | `passages[]: {ref, quote, reason}` (Top 3–5) | `outcome: none \| cannot_determine` + `reason` |
| `compare` | je Punkt-Key `verdict: contradicts \| satisfies \| not_applicable`, `quote`, `reason` | `verdict: cannot_determine` + `reason` |
| `coverage` | `missing[]: {obligation, ref, quote, reason}` | `outcome: complete \| cannot_determine` + `reason` |
| `verify` | Code: Zitat gefunden ja/nein | — (Code hat keinen Zweifel, nur ein Ergebnis) |
| `interpret` (Antwort zuordnen) | je Frage `outcome`, `value`, `reason` | `outcome: unclear` + `reason` → Frage bleibt offen |
| `check` (v1, ohne Referenzen) | `findings[]` mit `reason` | leere Liste + `reason` „nichts Klärungswürdiges" |

Für v1 heißt das nachziehen: `reason` als Pflichtfeld in `wonko-check`
(Befunde, Kategorie-Änderungen) und `wonko-interpret` (pro Antwort,
Ausgang `unclear`), und die Planner-/Mandats-Gründe des Codes durchgängig
im Register.

### 4a.9 Verhältnis zu Wowbagger und Benjy

Übernommen werden Muster, nicht Code: Queue-als-Zustand (Benjy), Chunk +
Worker-Pool + Modell-Gate (Wowbagger). Wonkos Punkte sind Prüfungen, nicht
Arbeitsaufträge an Worker — gemeinsamer Code würde beide verbiegen.
Delegation der `compare`-Phase an einen Wowbagger-Lauf ist eine spätere
Option, wenn die Vergleichsmengen das rechtfertigen.

## 5. Das Register

Der Zustand über Runden und **über Läufe hinweg**, damit ein späterer
Wonko-Lauf auf denselben Gegenstand ihn wiederfindet.

### 5.1 Ablage: Memory, Muster `PLAN`

Entschieden (2026-10-14): das Register liegt im **Memory**
(`MemoryDocument`, Collection `memories`), nicht als Projekt-Dokument.

- **Neuer `MemoryKind.REVIEW`** (anfügen, nicht umbenennen — Enum-Werte
  liegen in der DB). Scope: **project-weit** (`projectId` gesetzt,
  `sessionId`/`thinkProcessId` null) — sonst fände ein späterer Lauf aus
  einer anderen Session es nicht.
- **Ein Register pro Gegenstand**: `metadata.subjectKey` = Art +
  normalisierte Refs (`documents:specs/payment-flow.md`,
  `code:vance-brain/src/…/payment`, `design:designs/checkout`).
- **Versionierung wie `PLAN`**: der jüngste nicht-superseded Eintrag pro
  `subjectKey` ist das aktuelle Register; jede Runde schreibt einen neuen
  Eintrag und superseded den alten. Die Supersede-Kette ist die
  Rundenhistorie — ohne eigenes Versionsmodell.
- **Typisiert**: `content` ist die Serialisierung einer typisierten Klasse
  `WonkoRegister` (Mapper im Register-Service), keine freie Map.
- **Lebenszyklus** kommt geschenkt: `MemoryProjectDataHandler` deckt
  Projekt-delete/rename ab.
- **Zugriff** nur über einen `WonkoRegisterService` über dem
  `MemoryService` (Datenhoheit).

Warum nicht als Projekt-Dokument: bei Code und Design gibt es kein
„neben dem Gegenstand"; ein Ordner `_vance/wonko/` wäre Verwaltungsablage,
die der User nicht pflegen will; und das Register ist Engine-Zustand, kein
Arbeitsergebnis.

**Sichtbarkeit**: Memories haben keine eigene Oberfläche. Der User sieht
das Register über die Ausgabe auf Aufforderung (§6.7, `/mandate`, im Chat
„was hast du dir zu X gemerkt?") und ändert es über Antworten im Chat —
nicht durch Editieren einer Datei. Ein Export als Markdown-Dokument auf
Aufforderung ist möglich (§5.5).

### 5.2 Inhalt

```yaml
subject: { kind: documents, refs: [specs/payment-flow.md] }
rounds: 3
mandate:                       # §6 — aktueller Stand inkl. Wonkos Änderungen
  default: confirm
  categories:
    naming:         { level: decide,  description: "Bezeichner, Feldnamen" }
    data-model:     { level: ask,     locked: true }
    money-handling: { level: ask,     description: "Beträge, Rundung, Währung", origin: wonko }
mandateLog:
  - round: 2
    change: "category money-handling defined (split from data-model)"
    reason: "Rundungsfragen tauchen getrennt vom Schema auf"
topics:
  - key: retry-policy
    title: Retry-Verhalten bei Timeout
    anchor: { at: "payment-flow.md#Fehlerbehandlung", concern: gap }   # §5.3
    category: error-handling
    status: settled            # open | answered | settled | decided | later | unknown | resolved | orphaned
    answer: "3 Versuche, exponentiell"
    askedRound: 1
  - key: field-names/amount
    category: naming
    status: decided
    decision: "amountMinor statt amt"
    reason: "Konvention im Modul, siehe Order.java"
```

**Thema statt Frage.** Gemerkt wird das Thema, nicht der Wortlaut —
sonst fragt Wonko dieselbe Sache in Runde 4 mit anderen Worten. Wie ein
Befund seinem Thema zugeordnet wird, ist der heikelste Punkt der Engine
(§5.3).

| Status | Bedeutung | Wird erneut gefragt? |
|---|---|---|
| `open` | Befund, noch nicht gefragt | ja |
| `answered` | beantwortet | nur bei **neuem** Widerspruch |
| `settled` | „passt so" — keine Tiefe gewünscht | **nein**, auch keine Unterthemen |
| `decided` | Wonko hat im Mandat entschieden (§6.3) | nein — außer der User widerspricht |
| `later` | User will jetzt nicht | ja, niedrigere Priorität |
| `unknown` | User weiß es nicht | nicht im selben Lauf; im Ergebnis offen |
| `resolved` | selbst nachgelesen, mit Quelle | nein |
| `orphaned` | Anker nicht mehr auffindbar (§5.4) | nein — im Bericht |

### 5.3 Themen-Identität

Das Problem: das LLM benennt Themen. In der nächsten Runde — oder im
nächsten Lauf auf einen veränderten Gegenstand — bekommt derselbe Befund
einen anderen Key. Die zwei Fehlerrichtungen sind **nicht gleich schlimm**:

| Fehler | Folge | Sichtbar? |
|---|---|---|
| **falsch getrennt** — gleiches Anliegen, neuer Key | Wonko fragt erneut, obwohl „passt so" gesagt war | ja, sofort — und kostet Vertrauen |
| **falsch zusammengelegt** — neues Anliegen unter altem Key | eine berechtigte Frage wird unterdrückt | nein, still |

Deshalb vier Schichten, billig zuerst:

1. **Vermeiden — Register im Prüf-Prompt** (§4.1). Das LLM sieht die
   vorhandenen Themen und vergibt bei gleichem Anliegen den vorhandenen Key.
   Innerhalb eines Laufs reicht das meist.
2. **Verankern — Key aus Ort + Anliegen.** Ein Thema trägt neben dem
   sprechenden Key einen **Anker**: Fundstelle (Doc-Abschnitt/Heading,
   Datei + Symbol, Design-Seite) und Art des Anliegens (Widerspruch, Lücke,
   Absicht …). Die Key-Hierarchie (§4.4) hängt am Anker
   (`payment-flow#retries/gap`). Anker überleben moderate Änderungen am
   Gegenstand besser als freie Namen.
3. **Prüfen — Wiederholungs-Gate vor dem Fragen.** Jede Kandidaten-Frage
   wird gegen die geklärten Themen (`answered`, `settled`, `decided`) mit
   **ähnlichem Anker** geprüft: zuerst Embedding-Ähnlichkeit
   (`EmbeddingModelService` ist vorhanden) als Vorfilter, dann ein
   LightLlm-Urteil „gleiches Anliegen?" nur für die Treffer.
4. **Im Zweifel bestätigen statt wiederholen.** Ist das Gate unsicher, wird
   die Frage weder gestellt noch verschluckt, sondern zur
   **Bezugs-Bestätigung**: „Zu *Retries* hattest du ‚passt so' gesagt —
   gilt das auch für *Retry bei 429*?" Eine Antwort, ein Klick, und die
   Zuordnung ist für die Zukunft geklärt (neues Unterthema oder Alias).

Gegen die stille Fehlerrichtung: was das Gate einem alten Thema zuordnet,
steht im Ergebnisbericht unter *als erledigt angenommen* (mit Bezug) — der
User kann es sehen und wieder öffnen.

Ob die vier Schichten reichen, zeigt erst der Evaluations-Satz (Phase 4):
derselbe Gegenstand, leicht verändert, zweiter Lauf — gezählt werden
Wiederholungen und Unterdrückungen.

### 5.4 Neu einlesen

Anker (§5.3) veralten, sobald sich der Gegenstand ändert — und das passiert
oft: der User editiert zwischen zwei Läufen, Wonko selbst schreibt bei
`apply: document`, bei Code kommen Commits dazu. Neu einlesen ist deshalb
**kein Sonderfall**, sondern ein regulärer Schritt:

- **Wann:** zu Beginn **jedes** Laufs; während des Laufs, sobald
  `WonkoSubject.changedSince(mark)` etwas meldet — geprüft vor jeder Runde
  (`documents.changed`, neue Commits, Datei-mtime).
- **Was:** nur Themen, deren Anker in einem **geänderten** Abschnitt liegt
  oder nicht mehr auflösbar ist. Unveränderte Abschnitte kosten nichts.
- **Wie:** ein LLM-Schritt pro betroffenem Thema: Anker im aktuellen
  Gegenstand wiederfinden. Drei Ausgänge:
  - **gefunden, Inhalt gleich** → Anker aktualisieren, Status bleibt;
  - **gefunden, Inhalt geändert** → Status bleibt, aber das Thema läuft
    in dieser Runde durch die Prüfung (eine Änderung kann einen
    `settled`-Punkt in einen Widerspruch verwandeln — dann gilt §5.3
    Schicht 4: Bezugs-Bestätigung statt stiller Übernahme);
  - **nicht gefunden** → Status `orphaned`: nicht gefragt, im Bericht
    unter *nicht mehr auffindbar*. Ein `orphaned`-Thema, das zwei Läufe
    lang nicht wieder auftaucht, wird archiviert (bleibt in der
    Supersede-Kette, fällt aus dem aktuellen Register).

Der Status `orphaned` ergänzt die Tabelle in §5.2.

### 5.5 Export als Markdown

Auf Aufforderung („exportier das Register", „schreib mir die Klärungen
raus") schreibt Wonko das Register als **Markdown-Dokument** ins Projekt —
lesbar, teilbar, im Workbook/Cortex direkt nutzbar. YAML bleibt die Form
für Mandat-Ausgabe (§6.7), weil die maschinell weiterverwendet wird; der
Export ist für Menschen.

Der Export ist **einseitig**: Änderungen am exportierten Dokument fließen
nicht ins Register zurück (das ändert der User über den Chat, §5.1).

```markdown
# Review: specs/payment-flow.md
Stand: Runde 3 · 2026-10-14 · 4 geklärt · 2 entschieden · 1 offen

## Geklärt
- **Retry-Verhalten bei Timeout** — 3 Versuche, exponentiell.
  *Fehlerbehandlung* · Runde 1
- **Rundung** — passt so.

## Habe ich entschieden
- **Feldname `amount`** → `amountMinor`. Grund: Konvention im Modul
  (`Order.java`).

## Offen
- **Rundung bei Fremdwährung** — später.

## Als erledigt angenommen
- **Retry bei 429** — zugeordnet zu *Retry-Verhalten* (passt so).

## Selbst nachgelesen
- **Timeout-Wert** — 30 s, aus `config/payment.yaml`.

## Nicht mehr auffindbar
- …

## Mandat
| Kategorie | Stufe | Grenze |
|---|---|---|
| naming | decide | |
| data-model | ask | gesperrt |
```

Dieselbe Gliederung hat der Ergebnisbericht am Laufende (§4.1) — Export
und Bericht sind ein Renderer.

**User-weit merken** (`user/facts.md` via `LEARN`) nur, wenn der User
**grundsätzlich** spricht („Details zu Logging will ich nie"). Ein „passt
so" ist fast immer an den Gegenstand gebunden und gehört ins Register.

---

## 6. Mandat — was Wonko selbst entscheiden darf

### 6.1 Form

Pro **Kategorie** eine von drei Stufen:

| Stufe | Wonko … | Im Register |
|---|---|---|
| `decide` | entscheidet selbst, begründet | `decided` |
| `confirm` | schlägt vor, fragt nach einem Ja | `answered` nach Bestätigung |
| `ask` | stellt eine offene Frage | `answered` |

```yaml
mandate:
  default: confirm                         # für alles ohne eigene Kategorie
  categories:
    naming:       { level: decide }
    wording:      { level: decide }
    defaults:     { level: confirm }
    api:          { level: ask }
    data-model:   { level: ask, locked: true }
    security:     { level: ask, locked: true }
    cosmetics:    { level: confirm, ceiling: decide }
  notes: "Prototyp — Performance ist egal"
```

- Das **Start-Vokabular** an Kategorien kommt aus dem Recipe (Code:
  `api`, `naming`, `error-handling`, `concurrency`, …; Design: `layout`,
  `color`, `copy`, `states`, …). Wonko darf es erweitern (§6.4).
- `locked` — Stufe darf von Wonko nicht verändert werden.
- `ceiling` — bis zu welcher Stufe Wonko **selbst lockern** darf (§6.4).
  Ohne `ceiling` gilt: Lockern nur mit Bestätigung.
- `notes` — Freitext-Kontext, geht in jeden Prüf-Prompt.

### 6.2 Harte Untergrenze

Unabhängig vom Mandat wird **mindestens bestätigt**:

- jeder `blocker` (§4.3);
- alles, was einer **ausdrücklichen Aussage des Users** widerspricht
  (im Gegenstand, in einer früheren Antwort, in `user/facts.md`).

### 6.3 Selbst entschieden heißt nie still entschieden

Jede `decide`-Entscheidung landet mit Begründung im Register und im
Ergebnisbericht unter *habe ich entschieden*. Ein Widerspruch des Users
(im Chat oder als Antwort im nächsten Set) öffnet das Thema wieder als
`open` mit Stufe `ask`. Dieses Sicherheitsnetz macht großzügige Mandate
vertretbar.

### 6.4 Wonko pflegt die Kategorien selbst

Der Gegenstand zeigt oft erst beim Prüfen, welche Kategorien sinnvoll sind
(ein Code-Review im Zahlungsmodul entdeckt `money-handling`). Wonko darf die
Kategorien deshalb **im Innenverhältnis per Tool** ändern. Die Tools sind
nur für Wonko-Processes freigeschaltet (Recipe `allowedTools`):

| Tool | Wirkung |
|---|---|
| `wonko_mandate_get` | aktuelles Mandat + Log (auch Grundlage für die Ausgabe, §6.7) |
| `wonko_category_define` | neue Kategorie mit Beschreibung; Stufe = `default` bzw. die der Eltern-Kategorie bei einem Split |
| `wonko_category_edit` | umbenennen, Beschreibung ändern, aufteilen (`split`), zusammenlegen (`merge`) |
| `wonko_category_level` | Stufe einer Kategorie ändern |
| `wonko_topic_classify` | Thema einer Kategorie zuordnen / umhängen |

Jeder Aufruf trägt eine Pflicht-`reason`; alle Änderungen landen in
`mandateLog` und im Ergebnisbericht.

**Regeln (Code, nicht Prompt):**

| Änderung | erlaubt? |
|---|---|
| Kategorie anlegen, umbenennen, Beschreibung, split, merge | frei |
| Stufe **verschärfen** (`decide` → `confirm` → `ask`) | frei |
| Stufe **lockern** bis `ceiling` | frei |
| Stufe **lockern** über `ceiling` hinaus | nicht direkt — das Tool erzeugt einen **Vorschlag**, der als Bestätigungsfrage ins nächste `QuestionSet` geht („Soll ich Benennungen künftig selbst entscheiden?") |
| `locked`-Kategorie ändern | nie |
| Thema in eine **lockerere** Kategorie umhängen | gilt als Lockern — dieselbe Regel |
| `merge` zweier Kategorien mit verschiedenen Stufen | Ergebnis bekommt die **strengere** |

Die Umhänge-Regel schließt den naheliegenden Umweg: ein `ask`-Thema in eine
selbst angelegte `decide`-Kategorie zu verschieben, wäre sonst
Selbstermächtigung.

Wonko darf Lockern auch **anregen**, wenn der User es nahelegt: nach
mehreren „passt so" in derselben Kategorie schlägt er das Lockern vor —
über denselben Bestätigungsweg.

### 6.5 Mandat im Chat

Der User sagt es in eigenen Worten („Benennungen entscheidest du selbst,
beim Datenmodell frag mich, Security sowieso"). Wonko übersetzt das beim
Start in ein Mandat und zeigt es als **erste Bestätigungsfrage** in Runde 1
zurück. Ändern geht jederzeit — als Freitext im Chat oder als Antwort im
Set; Wonko übersetzt und trägt es ein (User-Änderungen dürfen alles, auch
`locked` setzen oder lösen).

### 6.6 Mandat als Worker

Beim Spawn mitgegeben (§7.2): `mandate` strukturiert **oder** als
Freitext (wird beim Start übersetzt). Fehlt es, gilt der vorsichtige
Default `{default: confirm}`. Der Aufrufer kann mit `locked` und `ceiling`
Grenzen setzen, die Wonko nicht überschreiten kann.

Antwortet der Parent (`answerer: parent` / `parent-then-user`), darf er
Lockerungs-Vorschläge **bestätigen** — er ist für diesen Lauf der
Antwortgeber, und `locked`/`ceiling` hat er selbst gesetzt. Kann er es nicht
entscheiden, reicht er die Frage wie jede andere an den User weiter.

### 6.7 Mandat ausgeben und weitergeben

Auf Aufforderung gibt Wonko das aktuelle Mandat aus — Kategorien, Stufen,
Grenzen, selbst angelegte Kategorien (`origin: wonko`), Änderungsprotokoll
und die bisher selbst getroffenen Entscheidungen:

- im Chat in eigenen Worten („gib die aktuellen Entscheidungen und
  Kategorien aus");
- als Engine-Command `/mandate` (Control-Plane, ohne LLM-Turn).

Die Ausgabe ist ein YAML-Block, der direkt als `mandate`-Param eines neuen
Laufs oder in einem Recipe verwendbar ist.

Von Wonko angelegte Kategorien bleiben im Register des Gegenstands. In ein
Recipe oder an einen anderen Ort fließen sie **nur auf ausdrückliche
Aufforderung** zurück — nie automatisch.

---

## 7. Recipes und Aufruf

### 7.1 Recipes

| Recipe | Art | Linsen / Checkliste | Selbst klären über |
|---|---|---|---|
| `wonko` | beliebig | Plausibilität, Widerspruch, Lücke, Schwammig | Projekt-Dokumente |
| `wonko-spec` | `documents` | + Begriffe definiert, Grenzen, Fehlerfälle, Widerspruch zu verlinkten Specs | verlinkte Specs, `agent.md` |
| `wonko-plan` | `documents` | Abhängigkeiten, Reihenfolge, Ressourcen, Risiken | Projekt-Dokumente |
| `wonko-code` | `code` | Korrektheit, Absicht, Randfälle, Konsistenz mit Spec und Konventionen | Aufrufer, Tests, `git log`, Specs |
| `wonko-design` | `design` | Konsistenz, Zustände, Mobil, Barrierefreiheit, Copy | Style-Guide, bestehende Seiten, Vision |

`wonko-code` ersetzt den Skill `code-review` nicht: der ist ein One-Shot-
Bericht, Wonko ist ein **Dialog über Absichten** („Der Fehler wird hier
geschluckt — Absicht?") mit Mandat und Gedächtnis.

### 7.2 Parameter

| Param | Bedeutung | Default |
|---|---|---|
| `subject` | Gegenstand (§3): Art + Refs | im Chat aus dem Gespräch / gebundenem Dokument |
| `goal` | worauf geprüft wird, in einem Satz | aus dem Recipe |
| `mandate` | §6 — strukturiert oder Freitext | `{default: confirm}` |
| `answerer` | `user` · `parent` · `parent-then-user` | Chat: `user`; Worker: `parent-then-user` |
| `apply` | `register` · `document` | `register` |
| `maxRounds` | | 6 |
| `maxQuestionsPerRound` | | 3 |

`answerer: parent-then-user`: Fragen gehen zuerst an den aufrufenden
Process (z.B. Arthur), der beantwortet, was er aus seinem Kontext weiß; der
Rest geht an den User (Inbox). Analog Benjys `ask_parent`.

Defaults sind bewusst **streng** (3 Fragen, `confirm`): das größte Risiko
ist ein Wonko, der nervt, nicht einer, der etwas übersieht.

---

## 8. Mehrere Fragen auf einmal — `QuestionSet`

### 8.1 Ein DTO für beide Kanäle

Neu in `vance-api` (`@GenerateTypeScript`), genutzt von Chat **und** Inbox:

```
QuestionSetDto
  id          String
  round       int
  intro       @Nullable String   // ein Satz Kontext
  questions   List<QuestionDto>

QuestionDto
  key         String             // = Topic-Key aus dem Register
  text        String
  kind        CHOICE | TEXT | CONFIRM
  options     List<{label, description}>   // bei CHOICE
  proposal    @Nullable String   // bei CONFIRM: Wonkos Annahme
  context     @Nullable String   // Fundstelle / Zitat
  weight      BLOCKER | IMPORTANT | MINOR

QuestionAnswerDto
  key         String
  outcome     ANSWERED | SETTLED | LATER | UNKNOWN
  value       @Nullable String   // gewählte Option oder Freitext
```

Jede Frage hat **immer** die Standardausgänge `SETTLED` („passt so"),
`LATER` („später"), `UNKNOWN` („weiß ich nicht") — als feste Buttons, nicht
als Text, den Wonko interpretieren müsste.

### 8.2 Inbox: neuer Typ `QUESTIONNAIRE`

Entschieden (2026-10-14): **eigener Typ**, nicht STRUCTURE_EDIT. Ein
Fragebogen hat eigene Semantik (Teilantworten, Standardausgänge,
Topic-Keys), die in einem generischen JSON-Schema-Editor nur Konvention
wäre.

- `MaximegalonType.QUESTIONNAIRE` (Ask, `requiresAction: true`).
- Payload: `QuestionSetDto`.
- Antwort: `AnswerPayload.value = {"answers": [QuestionAnswerDto…]}`.
- Routing zurück unverändert über `InboxAnsweredListener` →
  `SteerMessage.InboxAnswer`.
- Inbox-UI (`InboxApp.vue`): Renderer für den Typ, eine Karte pro Frage.
- Auto-Default (Criticality): unbeantwortete Fragen → `LATER`.

### 8.3 Chat: `questions`-Fence (Kind), typisierter Rückkanal

Entschieden (2026-10-14, revidiert am selben Tag — erst war Message-Meta
geplant): das Set reist als **`questions`-Fence** im Inhalt der
Chat-Message, die Antwort als **typisiertes Feld am Steer-Request**.
`questions` ist ein normales Kind (Spec `doc-kind-questions.md`): Codec in
Java und TS mit Paritäts-Fixtures, Kind-Handler/Validator, Manual
`kind-questions` als **einzige** Beschreibung fürs Modell — andere Engines
lesen das Manual, es gibt keine zweite Beschreibung, die driften könnte.

**Hin:** Wonko erzeugt den Fence aus dem typisierten Zustand
(`QuestionsCodec.toFence`) — kein LLM schreibt die Syntax. Das Web rendert
ihn als Wizard: eine Seite pro Frage, Fortschrittsbalken, Übersicht am
Ende, Freitext immer möglich, Ausgänge „passt so / später / weiß ich
nicht".

**Zurück:** `ProcessSteerRequest.questionAnswers`
(`QuestionSetAnswerDto { setId, answers[] }`) — neben `attachments`,
`voiceMode`, `activeApp` derselbe Muster-Typ „per-turn Extra". `content`
trägt die lesbare Kurzform („Frage → Antwort"), damit der Verlauf ohne
Spezial-Rendering lesbar bleibt. Die Engine liest das typisierte Feld, nie
den Text.

**Beantwortet:** kein Zustand an der Message — ein Fence mit einer
späteren User-Nachricht ist abgeschlossen und wird read-only gezeigt.

**Warum doch Fence:** jede Engine kann per Prompt (über das Manual) einen
Fragebogen stellen; derselbe Inhalt ist als Dokument speicherbar; ein
eigener Meta-Kanal mit Relay-Logik entfällt. Der Nachteil „LLM schreibt
Syntax" trifft Wonko nicht (Code erzeugt), andere Engines fängt der
Validator ab.

Offen: Foot rendert den Fence als Text (lesbar, Antwort per Freitext →
`wonko-interpret`).

Freie Nachrichten ohne Antwort-Charakter (Frage an Wonko, „Dokument
geändert", neue Information) trennt seit 2026-10-14 ein Router-Judge
(`wonko-route`: recheck / statement / question / work / unclear) — eine
Frage startet keinen Prüflauf, ein offener Fragebogen bleibt offen.

**Eingang, Arbeitsschleife, Nacharbeit (2026-10-15).** Der Eingang nimmt auf,
die Arbeitsschleife analysiert. Was Werkzeuge braucht (`work`: einarbeiten,
schreiben), macht nicht Wonko selbst — seine Modellaufrufe sind Einzelaufrufe
—, sondern ein Worker (`workRecipe`, Default `frankie`) mit Skills, Manuals,
`how_do_i` und dem Review-Ergebnis. Eine Nacharbeit im Auftrag („prüf X und
arbeite das ein") ist eine zurückgestellte Nachricht: am Lauf-Ende als
Bestätigungsfrage angeboten, bestätigt geht sie oben wieder in den Eingang
wie eine neue Eingabe — kein eigener Task-Typ, kein eigenes Recipe. Ändert
der Worker den Gegenstand, prüft Wonko einmal nach. Verworfen: eine eigene
Tool-Schleife im Eingang (doppelt zu Ford/Frankie) und gezielte
Ersetzungen per APPLY-Punkt (der Worker plus Nachprüfung ist einfacher und
allgemeiner).

Freitext im Chat, während ein Set offen ist, gilt als Kommentar zum Set:
Wonko ordnet ihn den Fragen zu, Unzuordenbares bleibt `open`. „Reicht"
beendet den Loop; Mandat-Änderungen (§6.5) werden erkannt und eingetragen.

### 8.4 Teilantworten

Ein Set gilt als beantwortet, sobald der User **abschickt** — auch wenn
nicht jede Frage eine Antwort hat. Unbeantwortete Fragen werden `LATER`;
der Loop holt sie in der nächsten Runde.

### 8.5 Kanalwahl

Wonko kennt den Kanal nicht — er erzeugt ein `QuestionSet`, ein kleiner
Dispatcher entscheidet nach `answerer` und Lage:

- `parent` → `ProcessEvent` an den Parent (BLOCKED mit Set als Payload).
- `user` und Client verbunden, kein Parent → Chat (ASK_USER mit
  `questions[]`).
- `user` sonst → Inbox (`QUESTIONNAIRE`).

Beide Kanäle haben dasselbe DTO und Antwortformat; das Einarbeiten ist
identisch. Der Dispatcher ist nicht Wonko-spezifisch — Benjy
(`openQuestions`) und Slartibartfast (CONFIRMING) können ihn mitnutzen.

---

## 9. Engine-Skizze

```
WonkoEngine  (Lane-Lock, parkt BLOCKED während ein Set offen ist)
  state: subject, registerRef, round, pendingSetId, roundStats
  start():
    register = load(registerRef)
    mandate  = resolveMandate(params, register)   // Freitext → struktur; Runde-1-Bestätigung
  turn():
    if pending answer:
      delta = interpret(answer, register)          // §4.1 Schritt 6
      register.apply(delta); maybeApplyToDocument(delta)
    findings  = check(subject, register, mandate)  // Schritt 1–2, agentisch mit Tools
    routed    = applyMandate(findings, mandate)     // Schritt 3, Code; §6.2-Untergrenze
    questions = select(routed, register)            // Schritt 4, Code: Gewicht + Abhängigkeit
    if converged(roundStats) or questions.empty → finish(report)
    else dispatch(QuestionSet) → park
```

`check` (Linsen + Selbst-Klären + Kategorie-Tools) und `interpret` sind
LLM-Arbeit. Mandat-Regeln (§6.4), Untergrenze (§6.2), Abhängigkeitsordnung,
Konvergenz und das Register sind **Code** — die Cleverness des Loops liegt
in der Steuerung, nicht in einem großen Prompt. Register-Writes über den
zuständigen Dokument-Service (Datenhoheit).

---

## 10. Phasen

| Phase | Inhalt |
|---|---|
| 0 | `QuestionSetDto` & Co. in `vance-api`, `MaximegalonType.QUESTIONNAIRE`, Inbox-Renderer, Antwort-Routing. Testbar ohne Wonko über `inbox_post`. |
| 1 | Kind `questions` (Fence + Wizard + Manual), `ProcessSteerRequest.questionAnswers`, read-only nach Antwort. Offen: Foot-Picker, Kanal-Dispatcher. |
| 2 | `WonkoEngine` v1: `WonkoSubject` für `documents`, Register (`MemoryKind.REVIEW`, `WonkoRegisterService`), Themen-Gate (§5.3), volle Prüfung pro Runde, Mandat + Kategorie-Tools, Konvergenz, Ergebnisbericht. Recipes `wonko`, `wonko-spec`. |
| 2a | **Prüfliste** (§4a): Queue-Zustand, Punkt-Typen `decompose`/`locate`/`compare`/`verify`/`ask`/`recheck` (+ `coverage`), `references`-Param, Chunk-Bündelung mit Worker-Pool, Fragen-Pool, Budget-Checkpoint; festes Ergebnis-Schema mit Ausweg und Pflicht-`reason` pro Typ (§4a.8). E2E mit künstlichem Vorschriften-Satz (15–20 Dateien, eingebaute Verstöße, eine Vorschrift nur über Querverweis auffindbar). |
| 3 | `WonkoSubject` für `code` und `design`; Recipes `wonko-code`, `wonko-design`; `answerer: parent-then-user`. |
| 4 | Evaluations-Satz in `../../qa/benchmark` bzw. `qa/model-lab`: Gegenstände mit eingebauten Widersprüchen/Lücken; misst Trefferquote und Fragen pro Treffer. |
| v2 | nur bei gemessenem Bedarf (Phase 4): Fragen-Budget, das sich dem Antwortverhalten anpasst; Benjy/Slartibartfast auf `QuestionSet` umstellen; `compare`-Phase an Wowbagger delegieren. (Aussagen-Ebene, Delta-Prüfung und Weiterprüfen während offener Fragen kommen mit der Prüfliste in 2a.) |

---

## 11. Offen

Derzeit keine. Die TODO-Liste eines Workers erreicht den Chat über die
vorhandene Mechanik — kein Spiegeln durch den Parent nötig.
