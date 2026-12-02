# Vancetope — Document Kind `questions`

> Specifies the **`questions`** kind: several questions to the user in one message, each answered separately. Inline in the chat it is a wizard (one page per question, progress bar, overview before sending); the answers go back to the engine in a structured way. A codec kind with a Java/TS twin and validation.
> See also: [inline-and-embedded-content](inline-and-embedded-content.md) | [doc-kind-checklist](doc-kind-checklist.md) | [prompts-and-manuals](prompts-and-manuals.md) | [web-ui](web-ui.md)

---

## 1. Purpose

An engine needs several related decisions from the user before it can continue working. Without this kind there is only one question per round (ASK_USER) or an enumeration in running text whose answer a model has to decompose. `questions` delivers both in a structured way: the questions as a fence, the answers as a typed list.

The first user is the Wonko engine (review loop); the kind is however engine-neutral — every chat engine can pose a questionnaire.

Distinctions:
- **ASK_USER** (Arthur/Eddie) has also generated this fence since 2026-10-14 — one question with options; there is now only one format and one renderer per surface.
- **Wizards** (`wizards.md`): YAML forms that generate a prompt, started by the user. `questions` comes from the engine and answers it.
- **`checklist`**: tasks to tick off, no return channel.

**Design principle — one questionnaire, two readers.** The answer travels as a readable short form in the message text (every engine understands it, the history stays readable) **and** as a typed field `questionAnswers` on the steer request (engines that work in a structured way read only that).

**Design principle — partial answers are valid.** The user never has to answer everything. Whatever is open on sending counts as "later".

## 2. Format

The body is YAML (inline as a ` ```questions ` fence; stored with a `$meta` header, also JSON):

```yaml
id: q-7f3a                 # optional; if missing, the client forms a stable one from the content
intro: Three points on the requirement
questions:
  - key: eu-region
    text: In which region is it stored?
    kind: choice           # choice | text | confirm  (default text)
    options: [eu-central-1, eu-west-1]
    context: "must be stored … within the European Union"
  - key: retention
    text: Correct retention to 10 years?
    kind: confirm
    proposal: 10 years instead of 5
    weight: blocker        # blocker | important (default) | minor
```

| Field | Required | Meaning |
|---|---|---|
| `questions[].key` | yes | unique in the set; the answer references it |
| `questions[].text` | yes | the question |
| `questions[].kind` | no | `choice` needs ≥ 2 `options`; `confirm` carries `proposal` |
| `questions[].options` | for choice | strings or `{label, description}` |
| `questions[].proposal` | for confirm | assumption of the asker |
| `questions[].context` | no | quote/reference for orientation |
| `questions[].weight` | no | weight, displayed as a badge |
| `intro`, `id` | no | introductory sentence, set id |

**Validation** (codec, both sides): at least one question, `key` and `text` set, keys unique, `kind` from the list, `choice` with ≥ 2 options. An invalid body is rejected (`kind_validate` reports `questions-parse`, the web UI shows the error instead of half a wizard). Case does not matter for `kind`/`weight`, options may be bare strings.

The standard exits "fine as is", "later", "don't know" are **not** in the options — the wizard always offers them.

## 3. Answer

A normal `process-steer` is sent with

- `content`: one line per question, `- <question> → <answer>` — for **one** question only the answer, as if the user had typed it (which an ASK_USER engine knows);
- `questionAnswers`: `QuestionSetAnswerDto { setId, answers[] }` with `QuestionAnswerDto { key, outcome, value }`, `outcome` ∈ `ANSWERED | SETTLED | LATER | UNKNOWN`. Unanswered questions go along as `LATER`.

The route through the brain: `ProcessSteerRequest.questionAnswers` → `SteerMessage.UserChatInput.questionAnswers` → pending/engine message (mapper in both directions) → engine.

## 4. Web UI

- **Inline in the chat** (`QuestionsView`, renderer registry `questions`): wizard — progress bar "question n of N", question with badge/quote, confirm button for `confirm`, option buttons for `choice`, free-text field always, "fine as is"/"later"/"don't know", back. Afterwards an overview with all answers (each clickable to change), "send answers" and "back". **One question** (ASK_USER) is compact: no progress bar, no overview — a click on an option, confirm, an exit or a free text sends immediately. Question texts are markdown. The normal chat input field stays usable — a free-text answer there is also valid.
- **Active as long as it is open:** a newer questionnaire supersedes it. A questionnaire **with `id`** stays answerable until a user message is marked as its answer (`meta.questionsAnswered = <id>`, set by the engine that accepted the answer) — a follow-up question to the engine leaves it open. Without `id`, every later user message closes it. `ChatView` computes the context, `MessageBubble` hands it to the wizard via `provide` (`questionsActionable` in `questionsAnswers.ts`); when closed it shows itself read-only.
- **Send path:** the wizard fires a bubbling DOM event `vance-question-answers`; `ChatView` passes it on as `question-answers`, `ChatApp`/`ChatSidePanel` send via `ChatComposer.setTextAndSend(text, { questionAnswers })`.
- **Editor / embedded:** read-only list of the questions. Creation via "New document" (YAML only).

## 5. foot and other plain-text clients

**foot** (`de.mhus.vance.foot.question`):

- **Parser:** third twin (`QuestionsFence`) — foot must not depend on vance-shared —, checked against the same fixture corpus (`QuestionsFenceParityTest`), same error texts.
- **Display:** `ChatTerminal.chatMarkdown` replaces every valid fence with readable markdown (`QuestionsText`): introduction, numbered questions, `[blocker]`, evidence as a quote, *Assumption*, options as `[1] A   [2] B`. Invalid fences stay in place.
- **Line wizard** (`QuestionsWizard`, `PendingQuestions`): a fence in an assistant message of the main process opens it, the input prefix shows `1/3 › ` or `answer › `. A number selects, Enter confirms the assumption, any other text is the answer; `:ok` `:later` `:unknown` `:back` `:pause`. After the last question an overview: Enter sends, a number reopens the question. A question is sent with the first answer. `/` commands continue to go to the dispatcher; `:pause` leaves the wizard, `/answer` resumes.
- **Closing:** the same rules as on the web (§4) — sent, a user message marked as answered (`meta.questionsAnswered`) or, without `id`, any user message; a new fence replaces the old one.
- Sending as on the web: readable text + `questionAnswers` (set id without `id` via the same djb2 hash as `questionsAnswers.ts`).

Other plain-text clients see the YAML code block (inline-and-embedded-content §6); free-text answers are assigned by engines themselves (Wonko: interpret step).

## 6. Engines

- **Description for models:** exactly one — the manual `kind-questions` (router entry in `embed-fences`). Engines read it via `manual_read('kind-questions')`; where an engine needs it permanently, **this** manual is injected, no second description (drift).
- **ASK_USER** (Arthur, Eddie) with `options` → `AskUserQuestions.render`: a fence with **one** question (`choice` from two options, otherwise `text` with the option), without `id` — the engine reads the answer as text, every later user message closes the questionnaire. When passed on (Eddie RELAY) the fence travels along as text.
- **Wonko** generates the fence in code via `QuestionsCodec.toFence` — valid by construction, no model writes it. The user message that has answered a questionnaire is stored by Wonko with `meta.questionsAnswered`; a message that is not an answer (follow-up question) is answered directly and leaves the questionnaire open.

## 7. Implementation

| Part | Location |
|---|---|
| DTOs | `vance-api` `de.mhus.vance.api.question` |
| Codec (Java) | `vance-shared` `document/kind/QuestionsCodec` — `parse`, `serialize`, `toFence`; registered in `CodecKindHandlers` |
| Codec (TS) | `vance-face` `kindViews/questionsCodec.ts` |
| Parity | `test-fixtures/kind-codecs/questions/` including `expectedError` fixtures |
| Wizard | `kindViews/QuestionsView.vue`, `kindViews/questionsAnswers.ts` |
| Manual | `_vance/manuals/kind-questions.md` |
