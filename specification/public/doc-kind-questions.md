# Vancetope — Document Kind `questions`

> Spezifiziert das **`questions`**-Kind: mehrere Fragen an den User in einer Nachricht, jede getrennt beantwortet. Inline im Chat ist es ein Wizard (eine Seite pro Frage, Fortschrittsbalken, Übersicht vor dem Senden); die Antworten gehen strukturiert an die Engine zurück. Codec-Kind mit Java/TS-Zwilling und Validierung.
> Siehe auch: [inline-and-embedded-content](inline-and-embedded-content.md) | [doc-kind-checklist](doc-kind-checklist.md) | [prompts-and-manuals](prompts-and-manuals.md) | [web-ui](web-ui.md)

---

## 1. Zweck

Eine Engine braucht mehrere zusammenhängende Entscheidungen des Users, bevor sie weiterarbeiten kann. Ohne dieses Kind gibt es dafür nur eine Frage pro Runde (ASK_USER) oder eine Aufzählung im Fließtext, deren Antwort ein Modell zerlegen muss. `questions` liefert beides strukturiert: die Fragen als Fence, die Antworten als typisierte Liste.

Erster Nutzer ist die Wonko-Engine (Review-Loop); das Kind ist aber engine-neutral — jede Chat-Engine kann einen Fragebogen stellen.

Abgrenzungen:
- **ASK_USER** (Arthur/Eddie) erzeugt seit 2026-10-14 ebenfalls diesen Fence — eine Frage mit Optionen; es gibt nur noch ein Format und einen Renderer pro Oberfläche.
- **Wizards** (`wizards.md`): YAML-Formulare, die einen Prompt erzeugen, vom User gestartet. `questions` kommt von der Engine und antwortet ihr.
- **`checklist`**: abzuhakende Aufgaben, kein Rückkanal.

**Designprinzip — Ein Fragebogen, zwei Leser.** Die Antwort reist als lesbare Kurzform im Nachrichtentext (jede Engine versteht sie, der Verlauf bleibt lesbar) **und** als typisiertes Feld `questionAnswers` am Steer-Request (Engines, die strukturiert arbeiten, lesen nur das).

**Designprinzip — Teilantworten sind gültig.** Der User muss nie alles beantworten. Was beim Senden offen ist, gilt als „später".

## 2. Format

Body ist YAML (inline als ` ```questions `-Fence; gespeichert mit `$meta`-Kopf, auch JSON):

```yaml
id: q-7f3a                 # optional; fehlt sie, bildet der Client eine stabile aus dem Inhalt
intro: Drei Punkte zur Anforderung
questions:
  - key: eu-region
    text: In welcher Region wird gespeichert?
    kind: choice           # choice | text | confirm  (Default text)
    options: [eu-central-1, eu-west-1]
    context: "must be stored … within the European Union"
  - key: retention
    text: Aufbewahrung auf 10 Jahre korrigieren?
    kind: confirm
    proposal: 10 Jahre statt 5
    weight: blocker        # blocker | important (Default) | minor
```

| Feld | Pflicht | Bedeutung |
|---|---|---|
| `questions[].key` | ja | eindeutig im Set; die Antwort referenziert ihn |
| `questions[].text` | ja | die Frage |
| `questions[].kind` | nein | `choice` braucht ≥ 2 `options`; `confirm` trägt `proposal` |
| `questions[].options` | bei choice | Strings oder `{label, description}` |
| `questions[].proposal` | bei confirm | Annahme des Fragenden |
| `questions[].context` | nein | Zitat/Fundstelle zur Orientierung |
| `questions[].weight` | nein | Gewicht, Darstellung als Badge |
| `intro`, `id` | nein | Einleitungssatz, Set-Id |

**Validierung** (Codec, beide Seiten): mindestens eine Frage, `key` und `text` gesetzt, Keys eindeutig, `kind` aus der Liste, `choice` mit ≥ 2 Optionen. Ein ungültiger Body wird abgelehnt (`kind_validate` meldet `questions-parse`, die Web-UI zeigt den Fehler statt eines halben Wizards). Groß/Klein bei `kind`/`weight` ist egal, Optionen dürfen bloße Strings sein.

Die Standard-Ausgänge „passt so", „später", „weiß nicht" stehen **nicht** in den Optionen — der Wizard bietet sie immer an.

## 3. Antwort

Gesendet wird ein normaler `process-steer` mit

- `content`: eine Zeile pro Frage, `- <Frage> → <Antwort>` — bei **einer** Frage nur die Antwort, als hätte der User sie getippt (das kennt eine ASK_USER-Engine);
- `questionAnswers`: `QuestionSetAnswerDto { setId, answers[] }` mit `QuestionAnswerDto { key, outcome, value }`, `outcome` ∈ `ANSWERED | SETTLED | LATER | UNKNOWN`. Nicht beantwortete Fragen gehen als `LATER` mit.

Der Weg durch den Brain: `ProcessSteerRequest.questionAnswers` → `SteerMessage.UserChatInput.questionAnswers` → Pending-/Engine-Message (Mapper in beide Richtungen) → Engine.

## 4. Web-UI

- **Inline im Chat** (`QuestionsView`, Renderer-Registry `questions`): Wizard — Fortschrittsbalken „Frage n von N", Frage mit Badge/Zitat, Bestätigen-Button bei `confirm`, Options-Buttons bei `choice`, Freitextfeld immer, „passt so"/„später"/„weiß nicht", Zurück. Danach Übersicht mit allen Antworten (jede anklickbar zum Ändern), „Antworten senden" und „Zurück". **Eine Frage** (ASK_USER) ist kompakt: kein Fortschrittsbalken, keine Übersicht — Klick auf eine Option, Bestätigen, ein Ausgang oder ein Freitext schickt sofort ab. Fragetexte sind Markdown. Das normale Chat-Eingabefeld bleibt nutzbar — eine Freitext-Antwort dort ist ebenfalls gültig.
- **Aktiv, solange er offen ist:** ein neuerer Fragebogen löst ihn ab. Ein Fragebogen **mit `id`** bleibt beantwortbar, bis eine User-Nachricht als seine Antwort markiert ist (`meta.questionsAnswered = <id>`, gesetzt von der Engine, die die Antwort angenommen hat) — eine Rückfrage an die Engine lässt ihn offen. Ohne `id` schließt ihn jede spätere User-Nachricht. `ChatView` berechnet den Kontext, `MessageBubble` gibt ihn per `provide` an den Wizard (`questionsActionable` in `questionsAnswers.ts`); geschlossen zeigt er sich read-only.
- **Sendeweg:** der Wizard feuert ein bubbelndes DOM-Event `vance-question-answers`; `ChatView` reicht es als `question-answers` weiter, `ChatApp`/`ChatSidePanel` senden über `ChatComposer.setTextAndSend(text, { questionAnswers })`.
- **Editor / eingebettet:** read-only Liste der Fragen. Anlegen über „Neues Dokument" (YAML-only).

## 5. foot und andere Plain-Text-Clients

**foot** (`de.mhus.vance.foot.question`):

- **Parser:** dritter Zwilling (`QuestionsFence`) — foot darf nicht von vance-shared abhängen —, am selben Fixture-Korpus geprüft (`QuestionsFenceParityTest`), gleiche Fehlertexte.
- **Darstellung:** `ChatTerminal.chatMarkdown` ersetzt jeden gültigen Fence durch lesbares Markdown (`QuestionsText`): Einleitung, nummerierte Fragen, `[blocker]`, Beleg als Zitat, *Assumption*, Optionen als `[1] A   [2] B`. Ungültige Fences bleiben stehen.
- **Zeilen-Wizard** (`QuestionsWizard`, `PendingQuestions`): ein Fence in einer Assistant-Nachricht des Hauptprozesses öffnet ihn, das Eingabe-Präfix zeigt `1/3 › ` bzw. `answer › `. Eine Nummer wählt, Enter bestätigt die Annahme, jeder andere Text ist die Antwort; `:ok` `:later` `:unknown` `:back` `:pause`. Nach der letzten Frage eine Übersicht: Enter sendet, eine Nummer öffnet die Frage wieder. Eine Frage wird mit der ersten Antwort gesendet. `/`-Befehle gehen weiter an den Dispatcher; `:pause` verlässt den Wizard, `/answer` setzt fort.
- **Schließen:** dieselben Regeln wie im Web (§4) — gesendet, als beantwortet markierte User-Nachricht (`meta.questionsAnswered`) oder, ohne `id`, jede User-Nachricht; ein neuer Fence ersetzt den alten.
- Gesendet wird wie im Web: lesbarer Text + `questionAnswers` (Set-Id ohne `id` per selbem djb2-Hash wie `questionsAnswers.ts`).

Andere Plain-Text-Clients sehen den YAML-Codeblock (inline-and-embedded-content §6); Freitext-Antworten ordnen Engines selbst zu (Wonko: Interpret-Schritt).

## 6. Engines

- **Beschreibung für Modelle:** genau eine — das Manual `kind-questions` (Router-Eintrag in `embed-fences`). Engines lesen es per `manual_read('kind-questions')`; wo eine Engine es fest braucht, wird **dieses** Manual injiziert, keine zweite Beschreibung (Drift).
- **ASK_USER** (Arthur, Eddie) mit `options` → `AskUserQuestions.render`: ein Fence mit **einer** Frage (`choice` ab zwei Optionen, sonst `text` mit der Option), ohne `id` — die Antwort liest die Engine als Text, jede spätere User-Nachricht schließt den Fragebogen. Beim Weiterreichen (Eddie RELAY) reist der Fence als Text mit.
- **Wonko** erzeugt den Fence im Code über `QuestionsCodec.toFence` — gültig per Konstruktion, kein Modell schreibt ihn. Die User-Nachricht, die einen Fragebogen beantwortet hat, legt Wonko mit `meta.questionsAnswered` ab; eine Nachricht, die keine Antwort ist (Rückfrage), beantwortet es direkt und lässt den Fragebogen offen.

## 7. Implementierung

| Teil | Ort |
|---|---|
| DTOs | `vance-api` `de.mhus.vance.api.question` |
| Codec (Java) | `vance-shared` `document/kind/QuestionsCodec` — `parse`, `serialize`, `toFence`; registriert in `CodecKindHandlers` |
| Codec (TS) | `vance-face` `kindViews/questionsCodec.ts` |
| Parität | `test-fixtures/kind-codecs/questions/` inkl. `expectedError`-Fixtures |
| Wizard | `kindViews/QuestionsView.vue`, `kindViews/questionsAnswers.ts` |
| Manual | `_vance/manuals/kind-questions.md` |
