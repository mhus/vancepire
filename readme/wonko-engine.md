# Wonko (Review-Loop-Engine) — Implementierung

> Gebaut 2026-10-14 als erster lauffähiger Ausschnitt. Plan und
> Entscheidungen: `../planning/archive/wonko-engine.md` — diese Datei beschreibt,
> *wie* es gebaut ist und was vom Plan schon drin ist.

Wonko prüft einen Gegenstand auf Sinn, Widerspruch, Lücken und schwammige
Stellen und klärt ihn mit dem User in Runden. Die Schleife ist Code, das
Modell wird nur an zwei schema-gebundenen Rändern gerufen (LightLlm):
**prüfen** (`wonko-check`) und **freie Antworten zuordnen**
(`wonko-interpret`).

## Ablauf: die Prüfliste (seit 2026-10-14, Plan §4a)

Der Zustand ist eine Warteschlange typisierter Prüfpunkte
(`engineParams.wonkoState.queue`). Ende ist „kein Punkt und keine Frage mehr
offen", nicht „kein Tool-Call mehr".

```
start/Nachricht → Gegenstand (Param subject | Cortex-Bindung | Pfad/ID im Text)
  ohne references:  CHECK  (ganzer Gegenstand, ein Aufruf)
  mit  references:  DECOMPOSE → je Aussage LOCATE → COMPARE (parallel) → COVERAGE je Referenz-Dokument
work-Schleife: Punkt(e) abarbeiten → Befunde in den Fragen-Pool
  Pool ≥ maxQuestionsPerRound → QuestionSet raus (```questions-Fence), weiterarbeiten
  Queue leer → Pool fragen oder Bericht; Budget (maxCalls) aus → Checkpoint-Frage „Continue/Stop"
Antwort → Register; beantwortete Themen → COMPARE-Recheck nur der betroffenen Aussage
```

- **LOCATE ist zweistufig:** Code sucht Absätze in den Referenzen
  (`WonkoPassageSearch`: Absatz mit Überschriften-Pfad, Phrase im Text >
  Phrase im Pfad > Wortstamm), das Modell wählt nur aus der Kandidatenliste
  aus und nennt Querverweise (`followUps`, `maxLocateDepth`).
- **COMPARE** bündelt eine Aussage × ihre Passagen pro Aufruf; mehrere
  Compares laufen parallel (`parallelism`, virtuelle Threads). Prompts werden
  auf dem Lane-Thread gebaut, nur der Modell-Aufruf läuft parallel, das
  Einarbeiten wieder sequentiell.
- **verify ist Code** (`WonkoQuotes`): Zitat eines Befunds muss in der
  Referenz stehen (tolerant gegen Whitespace/Groß-Klein/Anführungszeichen/
  Ellipse, mind. 12 Zeichen) — sonst verworfen, mit Grund im Protokoll.
- **Ausgabe-Vertrag (§4a.8):** jedes Schema hat einen Ausweg
  (`cannot_determine`/`none`/`not_applicable`/`unclear`) und Pflicht-`reason`.
  `cannot_determine` im Compare → Thema `UNCLEAR` (Bericht, nicht gefragt).
  Escape-Ausgänge, Verwerfungen, Fehler → `state.decisions` (Bericht
  „Decisions along the way").
- **Fortschritt:** pro Punkt-Typ eine TODO-Zeile „done/total" + offene Fragen;
  beim Abschluss wird der Endstand gesendet, bevor die Liste geleert wird.
- **Offene Themen aus früheren Läufen** (OPEN/ASKED/LATER, nicht minor, nicht
  unter einem settled Zweig) kommen beim Start in den Fragen-Pool
  (`WonkoQuestionPlanner.carryOver`) — ein Modell-Aufruf, der sie diesmal
  nicht findet, schließt sie nicht.
- **UNCLEAR wird abgeräumt:** eine Antwort, deren Beleg in derselben Referenz
  steht, löst einen Recheck der unklaren Aussage aus; erreicht der Recheck
  ein Urteil für diese Referenz, verschwindet der Punkt („resolved").

## Fragenpaket — gemeinsamer Vertrag

- DTOs in `vance-api` `de.mhus.vance.api.question`: `QuestionSetDto`,
  `QuestionDto`, `QuestionAnswerDto`, `QuestionSetAnswerDto` + Enums.
- Hin: `questions`-Fence im Message-Inhalt (`QuestionsCodec.toFence`), Kind
  `questions` (Spec `doc-kind-questions.md`, Manual `kind-questions`); im Web
  ein Wizard (`QuestionsView.vue`), read-only sobald eine spätere
  User-Nachricht folgt.
- Zurück: `ProcessSteerRequest.questionAnswers` →
  `SteerMessage.UserChatInput.questionAnswers` → `PendingMessageDocument` /
  `EngineMessageDocument` (über `PendingMessageMapper`, beide Richtungen) →
  Engine liest das typisierte Feld. `content` bleibt die lesbare Kurzform.
- Freitext statt typisierter Antwort → `wonko-interpret` ordnet zu; „stop"
  beendet die Runde, Mandats-Änderungen des Users gelten ohne Regeln. Ordnet
  Interpret nichts zu, bleibt der Fragebogen offen und die Nachricht geht an
  den Router (unten) — eine Rückfrage wird beantwortet.
- Die User-Nachricht, die einen Fragebogen beantwortet hat, trägt
  `meta.questionsAnswered = <set-id>`; daran erkennt die Web-UI, dass er
  geschlossen ist.

## Freie Nachrichten: Router (`wonko-route`)

Jede Nachricht außerhalb der Antworten auf einen Fragebogen geht durch einen
LightLlm-Judge mit Ausweg und Pflicht-Grund:

| Intent | Wirkung |
|---|---|
| `recheck` | Gegenstand geändert / „nochmal prüfen" → `WonkoState.resetRun()` + neuer Lauf (Register bleibt) |
| `statement` | neue Information → Recheck der Aussagen mit der Information im Blick |
| `question` | Frage/Bemerkung → Antwort aus dem Stand des Reviews, kein Prüflauf |
| `unclear` | Rückfrage an den User |

Schlägt der Aufruf fehl, gilt die Nachricht als `statement` (früheres
Verhalten).

Der Router sieht den aktuellen Text des Gegenstands (max. 30 000 Zeichen),
den Bericht und offene Fragen. Braucht eine Antwort Know-how, das er nicht
hat (z. B. wie man ein Dokument im Chat verlinkt), nennt er ein `lookup`:
`DiscoveryService.discover` (dieselbe Suche wie `how_do_i`) liefert das
Manual, der Router antwortet damit ein zweites Mal — Wonkos `how_do_i` ohne
Tool-Loop.

## Eingang und Arbeitsschleife, Nacharbeit, Worker

Wonko hat zwei Teile in einem Turn (`runTurn`): den **Eingang** (`ingest` —
nimmt jede Nachricht auf, ordnet zu, verändert den Zustand) und die
**Arbeitsschleife** (`work` — arbeitet die Prüfliste ab). Der Eingang ruft die
Analyse nicht auf; er legt Arbeit in den Zustand, `runTurn` startet `work`.

Router-Ausgänge (`wonko-route`): `recheck`, `statement`, `question`, `work`,
`unclear`. Der Router bekommt die letzten Chat-Turns (ein „ja" gehört zur
eigenen Rückfrage) und weiß, was Wonko kann — er verspricht keine Handlung,
ohne `work` zu wählen.

- **`work`** — eine Aufgabe mit Werkzeugen (einarbeiten, schreiben,
  nachsehen) geht an einen Worker (`workRecipe`, Default `frankie` — die
  Tool-Schleife mit Skills, Manuals, `how_do_i`), zusammen mit dem
  Review-Ergebnis und der Regel, Offenes nicht zu erfinden
  (`WonkoPrompts.workTask`). Der Worker bleibt erhalten: weitere `work` gehen
  per Message-Router in seine Inbox (wie Arthurs Auto-Forward).
- **Antwort des Workers** — ein `Reply` kommt in den Chat und schließt den
  Arbeitsschritt (Frankie wartet danach IDLE, er endet nicht). Hat sich der
  Gegenstand geändert (Fingerprint), startet einmal ein frischer Lauf
  („The subject changed — checking it again."). `BLOCKED` → seine Frage in
  den Chat, die nächste User-Nachricht geht an ihn.
- **Nacharbeit** — „prüf X und arbeite das ein": der Router zieht den
  Nachsatz als `followUp`, Wonko merkt ihn sich. Am Ende eines Laufs (Chat,
  nicht als Worker, nicht bei „stop") bietet er ihn als Bestätigungsfrage
  an, offene Blocker im Zitat. Bestätigt, geht der Text wie eine neue
  Nachricht in den Eingang (meist → `work`); jede andere Antwort verwirft ihn.
- Gemeinsames Envelope der Kind-Antwort: `thinkengine.ChildReply`
  (Listener schreibt, Arthur/Eddie/Wonko lesen).

## Skills

Param `skills` im Recipe (Default `["@wonko"]`): Namen, `@label` gegen die
`tags:` der Skills, `!`-Ausschlüsse — die Grammatik von `relevantSkills`.
Dazu kommen die am Prozess aktivierten Skills (`/skill`, START-Guard).
`WonkoSkills` filtert nach `allowedSkills` und Komponierbarkeit
(`SingleShotSkillComposer`), die Namen gehen per `LightLlmRequest.skills` in
**jeden** Modellaufruf (Prüfen, Zerlegen, Finden, Vergleichen, Abdeckung,
Interpret, Router). Nicht nutzbare Skills stehen einmal pro Lauf mit Grund
unter „Decisions along the way".

## Stand gegenüber dem Plan

Drin: Prüfliste mit Referenzen, Fragen-Pool, Budget-Checkpoint, Register im
Memory über Läufe, Mandat inkl. Kategorie-Regeln, Fragenpaket als
`questions`-Fence mit Web-Wizard + typisierter Rückkanal, Freitext-Interpretation, Konvergenz, Gegenstand aus
dem Chat, Fortschritt, Bericht mit Belegen und Gründen.

Noch nicht drin:

- **Foot-Darstellung** des Fragenpakets (bisher Fence als Text).
- **Inbox-Typ `QUESTIONNAIRE`** und Kanal-Dispatcher.
- **References aus dem Chat** — nur per Param/Recipe (aus Freitext ist
  Gegenstand vs. Maßstab nicht unterscheidbar).
- **Themen-Gate** (§5.3) nur teilweise: Befunde mit Beleg prüft
  `WonkoItemHandlers.duplicateOf` (gleiche Referenz + überlappendes Zitat →
  Duplikat, Test `WonkoDuplicateGateTest`); für Befunde ohne Beleg (Lauf
  ohne `references`) gibt es keinen Ähnlichkeits-Abgleich. Bündelung
  mehrerer Aussagen × derselben Passage in einem Aufruf.
- Mandat als Freitext → Kategorien, `/mandate`, Export, Anker-Neuzuordnung,
  Subjects `code`/`design`, `doc_read` kappt bei 50 000 Zeichen.

## Test

- Unit: `vance-brain/src/test/java/de/mhus/vance/brain/wonko/*Test`,
  `SteerMessageCodecQuestionAnswersTest`, `PendingMessageMapperTest`,
  `QuestionsCodecTest`/`QuestionsCodecParityTest` (vance-shared) und
  `questionsCodec.parity.test.ts`/`questionsAnswers.test.ts` (Web).
- E2E Prüfliste: `qa/ai-test/.../WonkoComplianceLlmTest` (`@Tag("llm")`) —
  Anforderung gegen 14 künstliche Regeln (relevante, irrelevante, eine nur
  per Querverweis erreichbar); alle vier eingebauten Verstöße gefunden, Zitate
  geprüft, keine irrelevante Regel, 18 Modell-Aufrufe. Schreibt den
  Endzustand nach `qa/ai-test/target/wonko-compliance-run.json`.
- E2E mit Modell: `qa/ai-test/.../WonkoReviewLlmTest` (`@Tag("llm")`,
  `scripts/qa.sh WonkoReviewLlmTest`) — Spec mit eingebautem Widerspruch,
  typisierte Antworten, Freitext-Stopp, zweiter Lauf auf denselben
  Gegenstand; geprüft wird, was der Code garantiert (Settled-Themen kommen
  nie wieder, Register-Kette, Bericht).
