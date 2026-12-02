# Vancetope — Wonko Think Engine

> **Wonko** ist die **Review-Loop-Engine**: Sie prüft einen Gegenstand —
> ein oder mehrere Dokumente — auf Sinn, Widerspruch, Lücken und schwammige
> Stellen und **klärt ihn mit dem User in Runden**, bis nichts
> Klärungswürdiges mehr übrig ist oder der User genug hat. Optional misst
> sie den Gegenstand gegen **Referenz-Dokumente** (Vorschriften, bestehende
> Specs). Was ihr Mandat erlaubt, entscheidet sie selbst und legt es offen.
>
> Die Schleife ist Code; das Modell wird nur an schmalen, schema-gebundenen
> Rändern gerufen (LightLlm), jeder mit festem Ergebnis, Ausweg und
> Pflicht-Grund. Codename nach H2G2: Wonko the Sane, der die Welt für
> verrückt erklärt und nach dem Sinn fragt.
>
> Design-Plan, Entscheidungen und verworfene Wege:
> `../../planning/archive/wonko-engine.md`. Implementierung: `readme/wonko-engine.md`.
>
> Siehe auch: [think-engines](think-engines.md) | [doc-kind-questions](doc-kind-questions.md) | [light-llm-service](light-llm-service.md) | [benjy-engine](benjy-engine.md) | [frankie-engine](frankie-engine.md) | [skills](skills.md) | [recipes](recipes.md)

---

## 1. Rolle und Einordnung

| Engine | arbeitet auf … | Zustand | Ende |
|---|---|---|---|
| `frankie` | erledigte Arbeit | Tool-Loop im Modell | natural / terminate / safety-net |
| `benjy` | erledigte Arbeit, kleine Modelle | Task-Queue | Reflektions-Gate |
| `zaphod` | Synthese mehrerer Sichten | Köpfe + Konsens | eine Antwort |
| **`wonko`** | **Klarheit** | **Prüfliste + Register über Läufe** | **keine offene Frage mehr / User stoppt / Konvergenz** |

Wonko **schreibt nicht die Lösung**. Sein Ergebnis sind geklärte Befunde
und Entscheidungen. Einarbeiten übernimmt auf Wunsch ein Worker (§7).

**Warum eine Engine und kein Recipe:** Der Zustand ist ein **Register über
Runden und Läufe** (§4) — strukturell anders als Benjys Task-Queue, Marvins
Task-Tree oder Vogons Phasen-Strategie. Varianten (andere Linsen, eigene
Skills, anderes Mandat) sind Recipes über der einen Engine.

| | Wer | Was |
|---|---|---|
| **Außen** | Code | Prüfliste, Register, Mandats-Regeln, Fragen-Auswahl, Konvergenz, Budget, Zitat-Prüfung |
| **Innen** | LightLlm-Aufrufe | prüfen, zerlegen, Passagen wählen, vergleichen, Abdeckung, Antworten zuordnen, Nachrichten einordnen |

## 2. Gegenstand und Maßstab

- **`subject`** — was geprüft wird: ein oder mehrere Dokument-Pfade.
  Fehlt der Param, nimmt Wonko den Gegenstand aus dem Gespräch: das im
  Cortex gebundene Dokument oder ein Pfad/eine ID in der Nachricht. Ohne
  Gegenstand wartet ein Chat-Lauf auf die nächste Nachricht, statt zu
  blockieren.
- **`references`** — woran gemessen wird: ein Ordner (endet auf `/`) oder
  Dokument-Pfade. Referenzen werden **nicht** reviewt, nur herangezogen.
  Nur per Param/Recipe — aus Freitext ist Gegenstand und Maßstab nicht
  sicher zu unterscheiden.

Gelesen wird ausschließlich über die permission-geprüften Dokument-Tools
(`doc_read`, `doc_list_in_folder`); `process_spawn` startet den Worker (§7).

## 3. Die Prüfliste

Der Zustand eines Laufs ist eine **Warteschlange typisierter Prüfpunkte**
(`engineParams.wonkoState.queue`). Ende ist „kein Punkt und keine Frage
mehr offen", nicht „kein Tool-Call mehr".

| Typ | Wann | Ergebnis (Kern) | Ausweg |
|---|---|---|---|
| `CHECK` | ohne `references` — ganzer Gegenstand, ein Aufruf | Befunde + Kategorie-Änderungen | leere Liste + Grund |
| `DECOMPOSE` | mit `references` | prüfbare Aussagen mit Suchbegriffen (`maxClaims`) | `not_decomposable` |
| `LOCATE` | je Aussage | Top-Passagen aus der Kandidatenliste, Querverweise | `none` / `cannot_determine` |
| `COMPARE` | je Aussage × ihre Passagen | `contradicts` / `satisfies` / `not_applicable` + Zitat | `cannot_determine` |
| `COVERAGE` | je Referenz-Dokument (abschaltbar: `coverage: false`) | fehlende Pflichten mit Zitat | `complete` / `cannot_determine` |

```
start/Nachricht → Gegenstand
  ohne references:  CHECK
  mit  references:  DECOMPOSE → je Aussage LOCATE → COMPARE (parallel) → COVERAGE je Referenz
Arbeitsschleife: Punkte abarbeiten → Befunde in den Fragen-Pool
  Pool ≥ maxQuestionsPerRound → Fragebogen raus, unabhängige Punkte weiterarbeiten
  Queue leer → restlichen Pool fragen oder Bericht
  maxCalls erreicht → Checkpoint-Frage „weiter / stopp"
Antwort → Register; betroffene Aussagen → COMPARE-Recheck nur für diese
```

**Mechanik, die Code ist:**

- **LOCATE zweistufig.** Code sucht Absätze in den Referenzen
  (`WonkoPassageSearch`: Absatz mit Überschriften-Pfad; Phrase im Text vor
  Phrase im Pfad vor Wortstamm, `maxCandidates`); das Modell wählt nur aus
  dieser Liste und nennt Querverweise (`maxLocateDepth` Sprünge).
- **Parallele Vergleiche.** COMPARE-Aufrufe laufen gleichzeitig
  (`parallelism`, virtuelle Threads). Prompts werden auf dem Lane-Thread
  gebaut, nur der Modell-Aufruf läuft parallel, das Einarbeiten wieder
  sequentiell.
- **Zitat-Prüfung.** Ein Befund gegen eine Referenz zählt nur, wenn sein
  Zitat dort wirklich steht (`WonkoQuotes`: tolerant gegen
  Whitespace/Groß-Klein/Anführungszeichen/Ellipse, mindestens 12 Zeichen).
  Sonst wird er verworfen — mit Grund.
- **Budget.** `maxCalls` Modell-Aufrufe pro Lauf; danach eine
  Checkpoint-Frage. Das Modell entscheidet nie über die eigenen Grenzen.

### 3.1 Ausgabe-Vertrag

Für **jeden** Modell-Rand gilt:

1. **Festes Ergebnis-Schema** statt eines Tools zum Notieren — der Code
   liest es und trägt ein.
2. **Immer ein Ausweg** (`cannot_determine`, `none`, `not_applicable`,
   `unclear`). Das Modell muss nie etwas erfinden, um das Format zu
   erfüllen. `cannot_determine` im Vergleich wird **nie** still zum
   Befund: das Thema wird `UNCLEAR` und steht im Bericht, nicht als Frage.
3. **Jede Entscheidung mit Grund** — auch die des Codes (Mandat, Verwurf,
   Duplikat, Settled-Ast). Escape-Ausgänge, Verwerfungen und Fehler landen
   im Bericht unter „Decisions along the way".

Eine Antwort, deren Beleg in derselben Referenz steht, löst einen Recheck
einer `UNCLEAR`-Aussage aus; erreicht der Recheck ein Urteil, ist der Punkt
erledigt.

## 4. Das Register

Der Zustand **über Runden und Läufe hinweg**, damit ein späterer Lauf auf
denselben Gegenstand weiß, was geklärt ist.

- **Ablage im Memory**: `MemoryKind.REVIEW`, project-weit, ein Register pro
  Gegenstand (`metadata.subjectKey` aus den normalisierten Refs). Jede
  Speicherung schreibt einen neuen Eintrag und superseded den alten — die
  Kette ist die Historie. Zugriff nur über `WonkoRegisterService`
  (Datenhoheit); Projekt-delete/rename deckt der Memory-Handler ab.
- **Typisiert**: `WonkoRegister` mit Mandat, Mandats-Log und Themen.
- **Thema statt Frage.** Gemerkt wird das Anliegen unter einem
  hierarchischen Key (`retry-policy/backoff`) mit Anker (Fundstelle) und
  Art (`contradiction` · `gap` · `vague` · `implausible` · `intent`),
  Gewicht (`BLOCKER` · `IMPORTANT` · `MINOR`) und Beleg (Referenz + Zitat).
  Das Register steht im Prüf-Prompt, damit dasselbe Anliegen denselben Key
  bekommt.
- **Duplikat-Gate über den Beleg.** Der Key ist Modell-Wortwahl, der Beleg
  nicht: ein Befund mit derselben Referenz und überlappendem Zitat wie ein
  vorhandenes Thema oder ein Befund im Pool ist dasselbe Anliegen und wird
  verworfen (Grund „duplicate" im Bericht). Gefragt wird so nicht zweimal,
  nur weil ein Recheck die Sache anders benennt.

| Status | Bedeutung | Erneut gefragt? |
|---|---|---|
| `OPEN` | gefunden, noch nicht gefragt | ja |
| `ASKED` | im offenen Fragebogen | — |
| `ANSWERED` | beantwortet | nur bei **neuem** Widerspruch |
| `SETTLED` | „passt so" | **nein**, auch keine Unterthemen (schließt den Ast) |
| `DECIDED` | im Mandat selbst entschieden | nein — außer der User widerspricht |
| `LATER` | „später" | nicht mehr im selben Lauf, im nächsten wieder |
| `UNKNOWN` | „weiß ich nicht" | nein — im Bericht offen |
| `CONFLICT` | kam nach erneuter Antwort wieder als Widerspruch | nie ein drittes Mal — im Bericht als Konflikt |
| `UNCLEAR` | Modell konnte es nicht ermitteln | nein — im Bericht mit Grund |

Offene Themen früherer Läufe (`OPEN`/`ASKED`/`LATER`, nicht `MINOR`, nicht
unter einem `SETTLED`-Ast) kommen beim Start in den Fragen-Pool — ein
Modell-Aufruf, der sie diesmal nicht findet, schließt sie nicht.

## 5. Mandat — was Wonko selbst entscheiden darf

Pro **Kategorie** eine Stufe: `decide` (entscheidet selbst, begründet,
berichtet) · `confirm` (schlägt vor, fragt nach einem Ja) · `ask` (offene
Frage). Ohne Kategorie gilt `default` (Recipe-Default: `confirm`).

```yaml
mandate:
  default: confirm
  categories:
    naming:     { level: decide }
    data-model: { level: ask, locked: true }
    cosmetics:  { level: confirm, ceiling: decide }
  notes: "Prototype — performance does not matter"
```

- `locked` — Wonko ändert die Kategorie nie.
- `ceiling` — bis wohin Wonko selbst lockern darf.
- `notes` — Kontext für jeden Prüf-Prompt.

**Selbst entschieden heißt nie still entschieden:** Jede `decide`-
Entscheidung steht mit Grund im Register und im Bericht. Ein Widerspruch
des Users öffnet das Thema wieder.

### 5.1 Wonko pflegt seine Kategorien — unter Code-Regeln

Der Prüf-Aufruf darf Kategorie-Änderungen vorschlagen
(`categoryChanges`: anlegen, beschreiben, umbenennen, aufteilen,
zusammenlegen, Stufe, Thema umhängen) — jede mit Grund. Ob sie gelten,
entscheidet `WonkoMandateRules`:

| Änderung | Ergebnis |
|---|---|
| anlegen, beschreiben, umbenennen, aufteilen, zusammenlegen | angewendet |
| Stufe **verschärfen** | angewendet |
| Stufe **lockern** bis `ceiling` | angewendet |
| lockern über `ceiling` hinaus | **Vorschlag** — Bestätigungsfrage an den User |
| `locked`-Kategorie ändern | abgelehnt |
| Thema in eine lockerere Kategorie umhängen | zählt als Lockern — dieselbe Regel |
| Aufteilen | Kind erbt Stufe, `ceiling` und `locked` |
| Zusammenlegen verschiedener Stufen | die **strengere** gilt |

Die Umhänge- und Erb-Regeln schließen den Umweg der Selbstermächtigung
(„`decide`-Kategorie anlegen, `ask`-Thema hineinschieben"). Jede Änderung
landet im Mandats-Log und im Bericht. Mandats-Änderungen, die der **User**
im Chat ausspricht, gelten ohne diese Regeln.

## 6. Fragen: der Fragebogen

Wonko stellt **mehrere Fragen auf einmal**, jede mit getrennter,
strukturierter Antwort — über das Kind [`questions`](doc-kind-questions.md):

- **Hin:** der Code erzeugt aus dem Zustand einen ` ```questions `-Fence
  (`QuestionsCodec.toFence`) — kein Modell schreibt die Syntax. Das Web
  zeigt ihn als Wizard, read-only sobald eine spätere User-Nachricht folgt.
- **Zurück:** typisiert über `ProcessSteerRequest.questionAnswers`
  (`QuestionSetAnswerDto`); `content` trägt nur die lesbare Kurzform. Die
  beantwortende Nachricht trägt `meta.questionsAnswered = <set-id>`.
- **Standardausgänge** jeder Frage: „passt so" (`SETTLED`), „später"
  (`LATER`), „weiß ich nicht" (`UNKNOWN`) — feste Buttons, kein Text zum
  Interpretieren.
- **Auswahl** (`WonkoQuestionPlanner`): `MINOR` wird nicht gefragt;
  Blocker vor Wichtigem; höchstens `maxQuestionsPerRound` (Default 3 —
  bewusst streng: das größte Risiko ist ein Wonko, der nervt); unter einem
  `SETTLED`-Ast nichts mehr.
- **Freitext statt Fragebogen** → `wonko-interpret` ordnet die Antwort den
  Fragen zu (Ausweg `unclear` → Frage bleibt offen); „stop" beendet die
  Runde.

## 7. Freie Nachrichten: Eingang, Arbeitsschleife, Worker

Ein Turn hat zwei Teile: den **Eingang** (nimmt jede Nachricht auf, ordnet
zu, verändert den Zustand) und die **Arbeitsschleife** (arbeitet die
Prüfliste ab). Jede Nachricht außerhalb einer Fragebogen-Antwort geht durch
den Router `wonko-route` (LightLlm, mit den letzten Chat-Turns, dem
aktuellen Text des Gegenstands und dem Bericht):

| Intent | Wirkung |
|---|---|
| `recheck` | Gegenstand geändert / „nochmal prüfen" → neuer Lauf, Register bleibt |
| `statement` | neue Information → Recheck mit dieser Information im Blick |
| `question` | Frage zum Review → Antwort aus dem Stand, kein Prüflauf |
| `work` | Aufgabe mit Werkzeugen (einarbeiten, schreiben) → Worker |
| `worker` | Antwort an den wartenden Worker oder Fortsetzung seiner Aufgabe → unverändert in seine Inbox (nur angeboten, solange ein Worker wartet) |
| `unclear` | Rückfrage an den User |

Schlägt der Router fehl, geht die Nachricht an einen wartenden Worker
(seine Antwort war das Letzte, was gesagt wurde), sonst gilt sie als
`statement`. Braucht eine
Antwort Know-how, das er nicht hat, nennt er ein `lookup` — die
Discovery-Suche ([how-do-i](how-do-i.md)) liefert das Manual, der Router
antwortet damit ein zweites Mal.

**Worker.** Wonkos eigene Aufrufe sind Einzelaufrufe ohne Tool-Schleife.
`work` geht deshalb an einen Worker (`workRecipe`, Default `frankie`) mit
dem Review-Ergebnis und der Regel, Offenes nicht zu erfinden. Der Worker
bleibt erhalten; weitere Aufgaben gehen in seine Inbox. Seine Antwort kommt
in den Chat; hat sich der Gegenstand geändert (Fingerprint), prüft Wonko
einmal nach.

*Rückfragen des Workers.* Ein Tool-Loop fragt, wie er antwortet: Er beendet
seinen Turn mit einer Antwort (`REPLY`) und bleibt `IDLE` — ein
Lifecycle-Event folgt nicht (`BLOCKED` meldet `ParentNotificationListener`
bewusst nicht an den Parent). Deshalb ist die Antwort selbst das Signal:
Danach **wartet** der Worker, und der Router bekommt seine letzte Antwort
und den Intent `worker` dazu. „A" auf „A oder B?" geht so unverändert an den
Worker — nicht als neue Aufgabe (`work` würde das Review-Ergebnis erneut
mitschicken) und nicht als `statement` (das würde den Review neu starten).
Ob die Antwort eine Frage oder ein Ergebnis war, entscheidet der Router an
der nächsten User-Nachricht; eine Nachricht für den Review bleibt bei Wonko.

*Änderung bei offenem Fragebogen.* Ändert der Worker den Gegenstand,
während ein Fragebogen offen ist, wartet der Recheck, bis der Fragebogen
beantwortet ist — Wonko sagt das im Chat. Ein sofortiger neuer Lauf würde
den Fragebogen still verwerfen, und die Antworten darauf liefen ins Leere.
Erst die Antworten (Register), dann der neue Lauf; endet der Review vorher
(„stop"), entfällt der wartende Recheck mit ihm.

**Nacharbeit.** „Prüf X und arbeite das ein": den Nachsatz merkt sich
Wonko und bietet ihn am Lauf-Ende als Bestätigungsfrage an (offene Blocker
im Zitat). **Bestätigt** — `ANSWERED` ohne Wert (Bestätigen-Button) oder mit
dem Vorschlag selbst (so schreibt `wonko-interpret` eine Zustimmung) — geht
er wie eine neue Nachricht in den Eingang. **Freitext** statt Bestätigung ist
keine Zustimmung („nein, jetzt nicht"): Das Angebot ist geschlossen, der
Text geht als freie Nachricht an den Router, mit dem geschlossenen Angebot
im Blick; nur wenn der Router darin eine Zustimmung liest, wird daraus
`work`. Jeder andere Ausgang verwirft den Nachsatz.

## 8. Skills

Param `skills` (Default `["@wonko"]`): Namen, `@label` gegen die `tags:`
der Skills, `!`-Ausschlüsse — dieselbe Grammatik wie `relevantSkills`
([skills](skills.md)). Dazu kommen die am Prozess aktivierten Skills
(`/skill`, START-Guard). Komponierbare Skills gehen in **jeden**
Modell-Aufruf; nicht nutzbare stehen einmal pro Lauf mit Grund im Bericht.
So wird aus Wonko per Recipe ein Compliance- oder Spec-Review, ohne Code.

## 9. Lifecycle und Ende

- **Start:** Register laden oder anlegen, Mandat aus Param/Recipe +
  Register auflösen, offene Themen übernehmen, erste Prüfpunkte einreihen.
- **Fortschritt:** pro Punkt-Typ eine TODO-Zeile „erledigt/gesamt" plus
  offene Fragen über die vorhandene TODO-Darstellung; beim Abschluss wird
  der Endstand gesendet, dann die Liste geleert.
- **Status:** `RUNNING` während der Arbeit, `BLOCKED` solange ein
  Fragebogen offen ist.
- **Konvergenz** (`WonkoConvergence`) — der Lauf endet vor einer weiteren
  Fragerunde, wenn
  - `maxRounds` erreicht ist (`max-rounds`, mit Rest-Liste);
  - zwei Runden überwiegend „später" beantwortet wurden (`fatigue`);
  - drei Runden die offenen Themen nicht zurückgehen (`no-progress`).
- **Ende:** Queue und Fragen-Pool leer, User stoppt, Konvergenz oder
  Budget-Stopp → **Bericht** (`WonkoReportRenderer`) mit Belegen und
  Gründen, Register speichern. Als **Worker** (mit Parent) schließt der
  Prozess mit `DONE`; im **Chat** bleibt er `IDLE` — eine neue Nachricht
  startet die Schleife wieder.

## 10. Recipes und Parameter

| Recipe | Art |
|---|---|
| `wonko` | Engine-Default, user-facing |
| `wonko-check`, `wonko-decompose`, `wonko-locate`, `wonko-compare`, `wonko-coverage`, `wonko-interpret`, `wonko-route` | interne LightLlm-Profile — je ein Modell-Rand |

| Param | Bedeutung | Default |
|---|---|---|
| `subject` | Dokument-Pfade | aus dem Gespräch |
| `references` | Ordner (`…/`) oder Dokument-Pfade | — |
| `mandate` | §5 | `{default: confirm}` |
| `skills` | §8 | `["@wonko"]` |
| `workRecipe` | Worker für `work` | `frankie` |
| `maxQuestionsPerRound` | Fragen pro Fragebogen | 3 |
| `maxRounds` | Fragerunden pro Lauf | 6 |
| `maxCalls` | Modell-Aufrufe bis zum Checkpoint | 300 |
| `parallelism` | gleichzeitige Vergleiche | 4 |
| `maxClaims` / `maxPassagesPerClaim` / `maxCandidates` / `maxLocateDepth` | Zuschnitt der Referenz-Prüfung | 25 / 4 / 12 / 1 |
| `coverage` | COVERAGE-Punkte erzeugen | `true` |
| `*Recipe` | die internen Profile austauschen | siehe oben |

## 11. Was Wonko NICHT ist / v1-Grenzen

- **Kein Fixer.** Wonko ändert den Gegenstand nicht selbst — das tut nur
  der Worker auf ausdrücklichen Auftrag.
- **Kein One-Shot-Review.** Der Skill `code-review` liefert einen Bericht;
  Wonko führt einen **Dialog über Absichten** mit Mandat und Gedächtnis.
- **Nur Dokumente.** Gegenstände `code` und `design` sind geplant, nicht
  gebaut.
- **Noch nicht gebaut:** Fragebogen-Darstellung in foot (dort Fence als
  Text, Antwort per Freitext), Inbox-Typ `QUESTIONNAIRE` und
  Kanal-Dispatcher (Fragen an Parent/Inbox), Themen-Gate für Befunde
  **ohne** Beleg (ohne `references` greift nur der Register-Prompt, kein
  Abgleich per Ähnlichkeit), Mandat als Freitext, Engine-Command
  `/mandate`, Register-Export als Markdown.

## 12. Tests

- Unit: `vance-brain/src/test/java/de/mhus/vance/brain/wonko/*Test`,
  dazu die Codec-/Mapper-Tests des Fragebogens (`QuestionsCodecTest`,
  `QuestionsCodecParityTest`, `SteerMessageCodecQuestionAnswersTest`,
  `PendingMessageMapperTest`; Web: `questionsCodec.parity.test.ts`).
- E2E (`@Tag("llm")`, `scripts/qa.sh …`):
  `WonkoComplianceLlmTest` — Anforderung gegen 14 künstliche Regeln
  (relevante, irrelevante, eine nur per Querverweis erreichbar);
  `WonkoReviewLlmTest` — Spec mit eingebautem Widerspruch, typisierte
  Antworten, Freitext-Stopp, zweiter Lauf auf denselben Gegenstand.
  Geprüft wird, was der Code garantiert (Settled-Themen kommen nie wieder,
  Register-Kette, Bericht, verifizierte Zitate).
- Unit-Schwerpunkte: Mandats-Regeln, Konvergenz, Fragen-Auswahl,
  Duplikat-Gate, Passagen-Suche und Zitat-Prüfung.

## 13. Bezug

- Framework: [think-engines](think-engines.md), [recipes](recipes.md),
  [light-llm-service](light-llm-service.md)
- Fragebogen: [doc-kind-questions](doc-kind-questions.md)
- Muster-Verwandte: [benjy-engine](benjy-engine.md) (Queue als Zustand),
  [wowbagger-engine](wowbagger-engine.md) (parallele Einzelaufrufe),
  [frankie-engine](frankie-engine.md) (Worker)
