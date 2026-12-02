# Vancetope — Wonko Think Engine

> **Wonko** is the **review-loop engine**: it examines a subject —
> one or more documents — for sense, contradiction, gaps and vague
> passages and **clarifies it with the user in rounds**, until nothing
> worth clarifying is left or the user has had enough. Optionally it
> measures the subject against **reference documents** (regulations, existing
> specs). What its mandate allows it decides itself and discloses.
>
> The loop is code; the model is called only at narrow, schema-bound
> edges (LightLlm), each with a fixed result, an escape and a
> mandatory reason. Codename after H2G2: Wonko the Sane, who declares the world
> mad and asks for the sense of it.
>
> Design plan, decisions and rejected paths:
> `../../planning/archive/wonko-engine.md`. Implementation: `readme/wonko-engine.md`.
>
> See also: [think-engines](think-engines.md) | [doc-kind-questions](doc-kind-questions.md) | [light-llm-service](light-llm-service.md) | [benjy-engine](benjy-engine.md) | [frankie-engine](frankie-engine.md) | [skills](skills.md) | [recipes](recipes.md)

---

## 1. Role and classification

| Engine | works on … | State | End |
|---|---|---|---|
| `frankie` | finished work | tool loop in the model | natural / terminate / safety net |
| `benjy` | finished work, small models | task queue | reflection gate |
| `zaphod` | synthesis of several views | heads + consensus | one answer |
| **`wonko`** | **clarity** | **checklist + register across runs** | **no open question left / user stops / convergence** |

Wonko **does not write the solution**. Its result is clarified findings
and decisions. Working them in is taken over by a worker on request (§7).

**Why an engine and not a recipe:** The state is a **register across
rounds and runs** (§4) — structurally different from Benjy's task queue, Marvin's
task tree or Vogon's phase strategy. Variants (other lenses, own
skills, a different mandate) are recipes over the one engine.

| | Who | What |
|---|---|---|
| **Outside** | Code | Checklist, register, mandate rules, question selection, convergence, budget, quote check |
| **Inside** | LightLlm calls | check, decompose, choose passages, compare, coverage, assign answers, classify messages |

## 2. Subject and yardstick

- **`subject`** — what is reviewed: one or more document paths.
  If the param is missing, Wonko takes the subject from the conversation: the document
  bound in Cortex or a path/ID in the message. Without a
  subject a chat run waits for the next message instead of
  blocking.
- **`references`** — what it is measured against: a folder (ends in `/`) or
  document paths. References are **not** reviewed, only consulted.
  Only via param/recipe — from free text, subject and yardstick cannot
  be told apart reliably.

Reading happens exclusively through the permission-checked document tools
(`doc_read`, `doc_list_in_folder`); `process_spawn` starts the worker (§7).

## 3. The checklist

The state of a run is a **queue of typed check items**
(`engineParams.wonkoState.queue`). The end is "no item and no question
open any more", not "no tool call any more".

| Type | When | Result (core) | Escape |
|---|---|---|---|
| `CHECK` | without `references` — the whole subject, one call | findings + category changes | empty list + reason |
| `DECOMPOSE` | with `references` | checkable claims with search terms (`maxClaims`) | `not_decomposable` |
| `LOCATE` | per claim | top passages from the candidate list, cross-references | `none` / `cannot_determine` |
| `COMPARE` | per claim × its passages | `contradicts` / `satisfies` / `not_applicable` + quote | `cannot_determine` |
| `COVERAGE` | per reference document (can be switched off: `coverage: false`) | missing obligations with quote | `complete` / `cannot_determine` |

```
start/message → subject
  without references:  CHECK
  with    references:  DECOMPOSE → per claim LOCATE → COMPARE (parallel) → COVERAGE per reference
Work loop: work off items → findings into the question pool
  pool ≥ maxQuestionsPerRound → questionnaire out, keep working on independent items
  queue empty → ask the remaining pool or report
  maxCalls reached → checkpoint question "continue / stop"
Answer → register; affected claims → COMPARE recheck only for those
```

**Mechanics that are code:**

- **LOCATE in two stages.** Code searches paragraphs in the references
  (`WonkoPassageSearch`: paragraph with heading path; phrase in text before
  phrase in path before word stem, `maxCandidates`); the model only chooses from
  this list and names cross-references (`maxLocateDepth` jumps).
- **Parallel comparisons.** COMPARE calls run simultaneously
  (`parallelism`, virtual threads). Prompts are built on the lane thread,
  only the model call runs in parallel, the incorporation is sequential again.
- **Quote check.** A finding against a reference counts only if its
  quote really stands there (`WonkoQuotes`: tolerant against
  whitespace/case/quotation marks/ellipsis, at least 12 characters).
  Otherwise it is discarded — with a reason.
- **Budget.** `maxCalls` model calls per run; after that a
  checkpoint question. The model never decides on its own limits.

### 3.1 Output contract

For **every** model edge the following holds:

1. **A fixed result schema** instead of a tool for noting — the code
   reads it and enters it.
2. **Always an escape** (`cannot_determine`, `none`, `not_applicable`,
   `unclear`). The model never has to invent something to
   satisfy the format. `cannot_determine` in a comparison **never** silently becomes a
   finding: the topic becomes `UNCLEAR` and appears in the report, not as a question.
3. **Every decision with a reason** — also those of the code (mandate, discard,
   duplicate, settled branch). Escape exits, discards and errors end up
   in the report under "Decisions along the way".

An answer whose evidence stands in the same reference triggers a recheck
of an `UNCLEAR` claim; if the recheck reaches a verdict, the item is
done.

## 4. The register

The state **across rounds and runs**, so that a later run on
the same subject knows what is settled.

- **Storage in memory**: `MemoryKind.REVIEW`, project-wide, one register per
  subject (`metadata.subjectKey` from the normalized refs). Every
  save writes a new entry and supersedes the old one — the
  chain is the history. Access only via `WonkoRegisterService`
  (data sovereignty); project delete/rename is covered by the memory handler.
- **Typed**: `WonkoRegister` with mandate, mandate log and topics.
- **Topic instead of question.** What is remembered is the concern under a
  hierarchical key (`retry-policy/backoff`) with anchor (location) and
  kind (`contradiction` · `gap` · `vague` · `implausible` · `intent`),
  weight (`BLOCKER` · `IMPORTANT` · `MINOR`) and evidence (reference + quote).
  The register stands in the check prompt so that the same concern gets
  the same key.
- **Duplicate gate via the evidence.** The key is the model's choice of words, the evidence
  is not: a finding with the same reference and overlapping quote as an
  existing topic or a finding in the pool is the same concern and is
  discarded (reason "duplicate" in the report). So the same thing is not asked twice
  just because a recheck names it differently.

| Status | Meaning | Asked again? |
|---|---|---|
| `OPEN` | found, not yet asked | yes |
| `ASKED` | in the open questionnaire | — |
| `ANSWERED` | answered | only on a **new** contradiction |
| `SETTLED` | "fine as is" | **no**, also no subtopics (closes the branch) |
| `DECIDED` | decided in the mandate itself | no — unless the user objects |
| `LATER` | "later" | not again in the same run, again in the next |
| `UNKNOWN` | "I don't know" | no — open in the report |
| `CONFLICT` | came back as a contradiction after a renewed answer | never a third time — in the report as a conflict |
| `UNCLEAR` | model could not determine it | no — in the report with reason |

Open topics of earlier runs (`OPEN`/`ASKED`/`LATER`, not `MINOR`, not
under a `SETTLED` branch) enter the question pool at start — a
model call that does not find them this time does not close them.

## 5. Mandate — what Wonko may decide itself

One **level** per category: `decide` (decides itself, justifies,
reports) · `confirm` (proposes, asks for a yes) · `ask` (open
question). Without a category `default` applies (recipe default: `confirm`).

```yaml
mandate:
  default: confirm
  categories:
    naming:     { level: decide }
    data-model: { level: ask, locked: true }
    cosmetics:  { level: confirm, ceiling: decide }
  notes: "Prototype — performance does not matter"
```

- `locked` — Wonko never changes the category.
- `ceiling` — how far Wonko may loosen itself.
- `notes` — context for every check prompt.

**Decided itself never means silently decided:** Every `decide`
decision stands with its reason in the register and in the report. An objection
by the user reopens the topic.

### 5.1 Wonko maintains its categories — under code rules

The check call may propose category changes
(`categoryChanges`: create, describe, rename, split,
merge, level, move topic) — each with a reason. Whether they apply
is decided by `WonkoMandateRules`:

| Change | Result |
|---|---|
| create, describe, rename, split, merge | applied |
| **tighten** level | applied |
| **loosen** level up to `ceiling` | applied |
| loosen beyond `ceiling` | **proposal** — confirmation question to the user |
| change a `locked` category | rejected |
| move a topic into a looser category | counts as loosening — the same rule |
| split | child inherits level, `ceiling` and `locked` |
| merge different levels | the **stricter** one applies |

The move and inheritance rules close the detour of self-empowerment
("create a `decide` category, push an `ask` topic into it"). Every change
ends up in the mandate log and in the report. Mandate changes that the **user**
states in chat apply without these rules.

## 6. Questions: the questionnaire

Wonko asks **several questions at once**, each with a separate,
structured answer — via the kind [`questions`](doc-kind-questions.md):

- **There:** the code generates a ` ```questions ` fence from the state
  (`QuestionsCodec.toFence`) — no model writes the syntax. The web
  shows it as a wizard, read-only as soon as a later user message follows.
- **Back:** typed via `ProcessSteerRequest.questionAnswers`
  (`QuestionSetAnswerDto`); `content` carries only the readable short form. The
  answering message carries `meta.questionsAnswered = <set-id>`.
- **Standard exits** of every question: "fine as is" (`SETTLED`), "later"
  (`LATER`), "I don't know" (`UNKNOWN`) — fixed buttons, no text to
  interpret.
- **Selection** (`WonkoQuestionPlanner`): `MINOR` is not asked;
  blockers before important; at most `maxQuestionsPerRound` (default 3 —
  deliberately strict: the biggest risk is a Wonko that nags); under a
  `SETTLED` branch nothing more.
- **Free text instead of questionnaire** → `wonko-interpret` assigns the answer to the
  questions (escape `unclear` → question stays open); "stop" ends the
  round.

## 7. Free messages: entry, work loop, worker

A turn has two parts: the **entry** (takes in every message, assigns,
changes the state) and the **work loop** (works off the
checklist). Every message outside a questionnaire answer goes through
the router `wonko-route` (LightLlm, with the last chat turns, the
current text of the subject and the report):

| Intent | Effect |
|---|---|
| `recheck` | subject changed / "check again" → new run, register stays |
| `statement` | new information → recheck with this information in view |
| `question` | question about the review → answer from the state, no check run |
| `work` | task with tools (incorporate, write) → worker |
| `worker` | answer to the waiting worker or continuation of its task → unchanged into its inbox (offered only while a worker is waiting) |
| `unclear` | follow-up question to the user |

If the router fails, the message goes to a waiting worker
(its answer was the last thing said), otherwise it counts as
`statement`. If an
answer needs know-how it does not have, it names a `lookup` — the
discovery search ([how-do-i](how-do-i.md)) delivers the manual, the router
answers with it a second time.

**Worker.** Wonko's own calls are single calls without a tool loop.
`work` therefore goes to a worker (`workRecipe`, default `frankie`) with
the review result and the rule not to invent what is open. The worker
is kept; further tasks go into its inbox. Its answer comes
into the chat; if the subject has changed (fingerprint), Wonko checks
once more.

*Follow-up questions of the worker.* A tool loop asks the way it answers: it ends
its turn with an answer (`REPLY`) and stays `IDLE` — a
lifecycle event does not follow (`ParentNotificationListener` deliberately does not
report `BLOCKED` to the parent). Therefore the answer itself is the signal:
After that the worker **waits**, and the router gets its last answer
and the intent `worker` in addition. "A" to "A or B?" goes unchanged to the
worker — not as a new task (`work` would send the review result along
again) and not as `statement` (that would restart the review).
Whether the answer was a question or a result is decided by the router at
the next user message; a message for the review stays with Wonko.

*Change with an open questionnaire.* If the worker changes the subject
while a questionnaire is open, the recheck waits until the questionnaire
is answered — Wonko says so in the chat. An immediate new run would
silently discard the questionnaire, and the answers to it would go nowhere.
First the answers (register), then the new run; if the review ends earlier
("stop"), the waiting recheck lapses with it.

**Follow-up work.** "Check X and work that in": Wonko remembers the
trailing clause and offers it at the end of the run as a confirmation question (open blockers
in the quote). **Confirmed** — `ANSWERED` without a value (confirm button) or with
the proposal itself (that is how `wonko-interpret` writes an agreement) — it
goes into the entry like a new message. **Free text** instead of confirmation is
not agreement ("no, not now"): the offer is closed, the
text goes to the router as a free message, with the closed offer
in view; only if the router reads an agreement in it does it become
`work`. Every other outcome discards the trailing clause.

## 8. Skills

Param `skills` (default `["@wonko"]`): names, `@label` against the `tags:`
of the skills, `!` exclusions — the same grammar as `relevantSkills`
([skills](skills.md)). In addition come the skills activated on the process
(`/skill`, START guard). Composable skills go into **every**
model call; unusable ones appear once per run with a reason in the report.
That turns Wonko via recipe into a compliance or spec review, without code.

## 9. Lifecycle and end

- **Start:** load or create the register, resolve the mandate from param/recipe +
  register, take over open topics, queue the first check items.
- **Progress:** per item type a TODO line "done/total" plus
  open questions via the existing TODO display; on completion
  the final state is sent, then the list is cleared.
- **Status:** `RUNNING` during work, `BLOCKED` as long as a
  questionnaire is open.
- **Convergence** (`WonkoConvergence`) — the run ends before another
  question round if
  - `maxRounds` is reached (`max-rounds`, with remaining list);
  - two rounds were mostly answered "later" (`fatigue`);
  - three rounds the open topics do not go down (`no-progress`).
- **End:** queue and question pool empty, user stops, convergence or
  budget stop → **report** (`WonkoReportRenderer`) with evidence and
  reasons, save the register. As a **worker** (with parent) the
  process closes with `DONE`; in **chat** it stays `IDLE` — a new message
  starts the loop again.

## 10. Recipes and parameters

| Recipe | Kind |
|---|---|
| `wonko` | engine default, user-facing |
| `wonko-check`, `wonko-decompose`, `wonko-locate`, `wonko-compare`, `wonko-coverage`, `wonko-interpret`, `wonko-route` | internal LightLlm profiles — one model edge each |

| Param | Meaning | Default |
|---|---|---|
| `subject` | document paths | from the conversation |
| `references` | folder (`…/`) or document paths | — |
| `mandate` | §5 | `{default: confirm}` |
| `skills` | §8 | `["@wonko"]` |
| `workRecipe` | worker for `work` | `frankie` |
| `maxQuestionsPerRound` | questions per questionnaire | 3 |
| `maxRounds` | question rounds per run | 6 |
| `maxCalls` | model calls until the checkpoint | 300 |
| `parallelism` | simultaneous comparisons | 4 |
| `maxClaims` / `maxPassagesPerClaim` / `maxCandidates` / `maxLocateDepth` | cut of the reference check | 25 / 4 / 12 / 1 |
| `coverage` | generate COVERAGE items | `true` |
| `*Recipe` | exchange the internal profiles | see above |

## 11. What Wonko is NOT / v1 limits

- **Not a fixer.** Wonko does not change the subject itself — only
  the worker does so on explicit order.
- **Not a one-shot review.** The skill `code-review` delivers a report;
  Wonko conducts a **dialog about intentions** with mandate and memory.
- **Documents only.** The subjects `code` and `design` are planned, not
  built.
- **Not yet built:** questionnaire display in foot (there the fence as
  text, answer by free text), inbox type `QUESTIONNAIRE` and
  channel dispatcher (questions to parent/inbox), topic gate for findings
  **without** evidence (without `references` only the register prompt applies, no
  matching by similarity), mandate as free text, engine command
  `/mandate`, register export as Markdown.

## 12. Tests

- Unit: `vance-brain/src/test/java/de/mhus/vance/brain/wonko/*Test`,
  plus the codec/mapper tests of the questionnaire (`QuestionsCodecTest`,
  `QuestionsCodecParityTest`, `SteerMessageCodecQuestionAnswersTest`,
  `PendingMessageMapperTest`; web: `questionsCodec.parity.test.ts`).
- E2E (`@Tag("llm")`, `scripts/qa.sh …`):
  `WonkoComplianceLlmTest` — a requirement against 14 artificial rules
  (relevant, irrelevant, one reachable only via cross-reference);
  `WonkoReviewLlmTest` — a spec with a built-in contradiction, typed
  answers, free-text stop, a second run on the same subject.
  What is checked is what the code guarantees (settled topics never come back,
  register chain, report, verified quotes).
- Unit focus: mandate rules, convergence, question selection,
  duplicate gate, passage search and quote check.

## 13. Relation

- Framework: [think-engines](think-engines.md), [recipes](recipes.md),
  [light-llm-service](light-llm-service.md)
- Questionnaire: [doc-kind-questions](doc-kind-questions.md)
- Pattern relatives: [benjy-engine](benjy-engine.md) (queue as state),
  [wowbagger-engine](wowbagger-engine.md) (parallel single calls),
  [frankie-engine](frankie-engine.md) (worker)
