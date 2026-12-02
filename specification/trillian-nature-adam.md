# Trillian Nature-A — `adam`

> The first nature with behavior of its own. What stands here is adam's
> business; the framework it sits on is described by
> `specification/trillian-engine.md`.

## 1. What adam is

Nature `void` proves the architecture and otherwise does nothing: two sessions,
a service account, attributes in `engineParams` that die with the
process rows. adam is the first nature that makes someone out of that.

Three things distinguish it, and they belong together:

- It **is someone** — name, gender, a touch of temperament, assigned on
  creation (§2).
- Its attributes **survive** the process rows, as a document that
  a human can read and change (§3).
- It **learns** from completed tasks, into a journal that it reads again in the
  next prompt (§4).

The order is no arbitrariness: without a durable place no journal, without
a journal no learning. What is still outstanding — typed personality,
mode switch, token budget — lays itself onto the same hooks and the
same documents.

**Class structure.** `TrillianNatureAdam extends TrillianNatureSingleHead`
(the single-head side under `TrillianNatureBase`, engine spec §2),
**not** `TrillianNatureVoid`. Nature `void` is today exactly the
single-head side and nothing more, which makes the derivation tempting; it
would however make "what every Trillian does" and "what generation 0 does" into one
class, and the first `void`-nature-specific change would land silently in
adam. adam is single-headed because its loop reads its own inbox
(`inbox_unread`, §7) — threads and work run through the same context.

**Recipes.** `trillian-adam` (control, `listed: true` — adam is a
deliberate choice, no default), `trillian-user-adam` (loop),
`trillian-worker-adam` (per-task worker), `trillian-adam-reflect`
(internal LightLlm profile for §4). The first three are derived by the bootstrap
from the nature id, nobody types them.

**Account.** `_trillian-adam-<instance>` — the id is contained as a separate
name part, see engine spec §2.

## 2. Character on creation

A freshly minted adam gets three attributes preset at the first bootstrap:
`name` (first name from a curated A list — A, because the
nature is called adam, which makes the origin readable without a lookup),
`gender` and `character` (one line of temperament, formulated as
a way of working, not as a feeling — a trait that cannot be acted on
is decoration and costs prompt on every turn).

**The pools are a document, not a constant.**
`_vance/trillian/adam-characters.yaml`, read via the ordinary
cascade — project, then `_tenant`, then the bundled copy in the
classpath. A tenant that wants German names, or a test project
with deliberately silly ones, replaces one file; Java stays untouched.
The same rationale from which recipes, prompts and manuals are documents.

No cache: it is read once per minted Trillian, so rarely
enough that the lookup costs nothing — and a change takes effect for the
next Trillian instead of at the next restart. A defective override
is treated as absent (WARN, bundled fallback); a Trillian
with a boring name is better than one that cannot be created.

**The gender stands in the list, it is not derived.** Andrea
is female in German and male in Italian, Alex is both;
a derivation guesses, and guessing is here a small avoidable affront.

The character is **written immediately into the attribute store** on generating
— otherwise the account would get a different name at the next boot, and an identity that is rerolled on restart
is none. It lands as perfectly ordinary attributes: `//trillian attr set
name …` changes it, like any other attribute. A generated
character is a starting value, no fact about the Trillian.

The call name goes via the nature: `TrillianNature.callName(attributes)`
returns by default `"Trillian"` — right for every nature that does not name
its instances — and adam returns the `name` attribute.
Thereby the bootstrap message in the control chat greets with "Ada is
ready …" instead of with a class name, and a `//trillian attr set
name` takes effect there too, without a second place having to learn of it.
The account name stays in the same message — it is what
an operator needs to give the worker access to a further project.

The `name` is additionally set at **minting** as `UserDocument.title`,
so that the UI shows "Ada" instead of "Trillian adam-4711". Only at minting:
afterwards the title belongs to the human, and overwriting it at every bootstrap
would undo a renaming. Names are not unique — two Adas in a project are possible and harmless, because
everything technical hangs on the account name.


## 3. Attributes that stay

Under nature `void` an attribute lives exactly as long as the process rows.
Across an archive/reactivate it carries only because code written specially for it
passes it on: `TrillianSessionLifecycleHook` parks
the map of the outgoing worker on the closed control process,
the next bootstrap reads it there. That is sustainable for exactly this
one transition — not as a general answer. The human sees the value
nowhere, cannot edit it, and every further lifetime transition
would need its own carrying code.

**`adam` stores the map as a document instead:**
`_vance/trillian/<account>.yaml`, in the **hub of the account**
(`_user__trillian-<nature>-<instance>`, Trillian Next-Gen P4).

- **The key is the account name** — the only identifier that survives
  archive and reactivate unchanged.
- **The place is the home of the Trillian**, not the project in which it was
  started: there also lie its appointments and goals, and it goes
  with it when the control session ends (the hub is swept, see
  trillian-engine §9).
- **It is a document**, therefore visible in Cortex and editable by
  hand. A YAML header in the file explains itself; if broken by
  editing, it is treated as absent (WARN, Trillian starts without
  attributes — not starts not at all).

**No second source of truth.** At runtime still only
`engineParams` is read. The document is written after *every* change
and read *once* when a worker starts without passed
attributes. If the prompt read from the document per turn,
two copies would be in play.

Two hooks on `TrillianNature`, both default no-op — nature `void` stays
thereby unchanged ephemeral:

| Hook | Who calls | What for |
|---|---|---|
| `initialAttributes(tenant, project, account)` | `TrillianSessionBootstrapper`, if nothing was passed | Seed for a fresh worker loop |
| `attributesChanged(worker, attributes)` | `TrillianInternalApi` after every mutation | Write the mirror |
| `attributesDiscarded(tenant, project, account)` | `TrillianSessionLifecycleHook`, directly before the account deletion | Release what is stored |

The document dies with the **account**, not with the session: it is
named after it, accounts are never renamed, and a new Trillian
gets a new name — leftovers would be unreadable and
unreachable at the same time. On archiving, therefore, nothing happens (a
Trillian that comes back with an empty file has not come back);
deletion happens at the same place where grants and account fall.

`attributesChanged` hangs deliberately on the **mutation funnel** in
`TrillianInternalApi`, not on the tools: `user_attr_set` and
`//trillian attr set` share this API, and a nature that learned only
of one of the two would be worse than one that learns of neither.
Both hooks swallow errors — the authoritative write on
`engineParams` has already happened at this point, durability is
no reason to let it fail.

What `adam` **does not yet** do: a home project of its own, reflection after
task completion, typed personality. The document is the
prerequisite for that — a nature that reflects needs a
durable place for its result.


## 4. Reflection after task completion

Built 2026-08-13. The anchor point is
`TrillianInternalApi.dispatchTaskEvent(...)` — the only funnel for
`task_request` / `task_done` / `task_failed` / `task_needs_input`. The
hook `TrillianNature.taskConcluded(worker, taskId, outcome, summary)`
fires **only** for the two completions: a posed task or
a follow-up question is nothing to reflect on.

It fires **after** the dispatch. That the human hears the result
is the purpose of the call and must neither wait for it nor be lost because of it;
if the dispatch fails, the nature learns nothing (otherwise the journal would
contain a result that never arrived).

**adam** calls `LightLlmService` with the recipe `trillian-adam-reflect`
(`internal: true`, `default:fast`, Jeltz schema loop) and passes
task id, outcome, result and the previous journal tail. The model
answers `{keep, entry}`; only with `keep` is **one** markdown line
appended to `_vance/trillian/<account>.journal.md`. The prompt says
explicitly that silence is the normal case — a journal of
"task X done" lines costs context on every later turn and teaches
nothing.

**Failures too** are reflected. That is where the yield lies; a
Trillian that reviews only its successes learns nothing.

**Journal ≠ attributes.** Both are per-account documents in the same
folder, but have different owners: attributes are what a
human configured, the journal is what the Trillian concluded about its
own work. A common file would let the agent write into
what belongs to the human, and would put manual edit and
next reflection in a race. The journal is **append-only**: a
Trillian that may rewrite its history can delete exactly the entry
that would have saved it from the repetition.

**Way back into the prompt:** adam overrides `userPromptAddendum` —
attributes (from the base) plus a block "What you learned earlier",
capped at `PROMPT_BUDGET_CHARS` (4,000) and cut at an entry boundary. Without this path reflection would be writing without a reader.

Fail-open throughout: a reflection call that fails, hangs or
delivers nothing leaves a Trillian that has learned nothing from this task
— never one whose result is missing.

Costs: one small LLM call per completed task, synchronous in the
reporting tool call.

**Open: correcting wrong entries.** A journal entry can be factually
wrong — on the first live `keep: true` the note named a wrong
cause (WRITER right instead of document lock), because the example in the prompt was
copied. The example is meanwhile a placeholder, but wrong
conclusions remain possible, and from the moment on the note steers every
further turn.

Today **only the human** can repair that: the journal is a document,
so delete the line in Cortex. adam has no tool for it, and pointing
it to that achieves nothing.

The intended way is **correction by appending**, not by deleting —
an entry of the form "correction: the earlier note on X was wrong, the
cause was Y". Thereby what append-only is for is preserved: an agent
that may strike out, at some point strikes the inconvenient entry, and nobody
sees it. An agent that corrects leaves both, and the correction
is itself information. Needed for that: a convention "later correction
beats earlier note" in the prompt and, when the file hits the budget, a
compaction. Neither is built yet.

## 5. Worker episodes and continuity

adam is conceived as a **user**, and that decides where memory
lies. A human gets no new memory per task — but when they
sit down to a task, they do the work again themselves: they open
the files again. What they bring is knowledge, not the state of the
last sitting.

From that follow three layers that were previously mixed:

| Layer | Where it lives | Example |
|---|---|---|
| **Durable knowledge** about the project | Journal (§4) | "reports/ is locked for AI" |
| **Working memory** of the sitting | Transcript of the loop + compaction | "The inventory lies in reports/inventory.md, eight documents" |
| **Focus** on a task | Worker episode | one order, one result, end |

Continuity thereby belongs in the **loop**, not in the worker. A
topic-sticky worker that lives across several tasks would put
memory into the episode instead of the person — and carry the failure
at task A into task B, on which models anchor. Therefore it stays at
**one worker per order**.

Two consequences are built from it:

**The loop passes on what it knows.** Before spawning, the order text should contain
what is already established — where something lies, how the project is
built, what an earlier worker found, what is blocked. Otherwise the worker
spends its first turns rediscovering. Facts,
no impressions: what is passed on is what was established, not the conclusion
drawn from it.

**A follow-up question does not end an episode.** A worker that needed to know something
called `trillian_done` and was closed; the loop reported
`task_needs_input`, and the answer created a **new**, cold
worker that repeated everything. An interrupted human does not start
from zero either.

The first attempt was a prompt instruction: *ask as plain text
and call no tool* — a natural stop parks the process, a
terminating tool closes it. In the first live run the worker
nevertheless asked its question via `trillian_done` and ended itself;
the answer could never reach it, its preparatory work was gone.

**That was no disobedience.** In a tool-calling loop
"end the turn by calling nothing" competes with every tool on the list
and loses. The model took the only tool with the shape "return something"
and wrote its question into a field called `summary`.
The same rationale stands in Arthur's structured actions: text and
a closing tool are two slots that get in each other's way.

**Asking therefore gets a tool of its own.** `trillian_ask` delivers
Frankie's `_terminate` like `trillian_done` — the loop ends in both
cases —, but the **consequence** differs: `TrillianWorkerEngine`
(a derivation of Frankie) parks the worker on IDLE instead of
closing it. It keeps its context, `process_steer` carries the answer
into it, and it continues where it left off. A new one is spawned
only if it has vanished or is CLOSED.

**Frankie itself stays unchanged.** It exposes exactly one seam —
`onWorkerTerminate` — which says what a termination means for a worker;
Frankie's answer to it is unchanged "close". The
protocol, the loop, the tools, the wallclock net continue to belong to it.
The choice of the model is thereby one between two named tools
instead of one between a tool and an omission.

**Deliberately not built:** topic-sticky workers with TTL. They would need
a topic identifier, an expiry rule and an answer to
context bleed, and the decision "same topic?" would be made per task
by a model. Before building, two numbers should be measured: how often a
task follows the same matter, and what share of worker turns
is rediscovery (`tool_usage_stats` per recipe). If the first
is below a third, the mechanism is expensive for an edge case.

## 6. Time limit of the workers

`trillian-worker-adam` sets `params.maxWallclockMinutes: 20` and
thereby narrows Frankie's global 60 minutes. A Trillian task is a
bounded errand — list, read, write, report; twenty
minutes in **one** uninterrupted turn mean that it is spinning,
not that it is working. Exceeding sets `BLOCKED`, which the loop reads as a
terminal event and can pass on to control — so it does
not hang, it gets a refusal.

The budget applies **per turn**, not per process lifetime. A worker
waiting for an answer (§5) burns nothing and starts after the
`process_steer` with the full budget. Without this interpretation
time limit and question pause would have cancelled each other.

## 7. Self-check: the wake-up call

A Trillian that only reacts is a mailbox with an opinion. So that it
notices what nobody pushes at it — a worker waiting on an
unanswered question, a promise it has given —,
it wakes itself.

**Only in silence.** As long as it is working, nothing is armed: a running
per-task worker reports by itself, and a timer next to it would be
a second alarm clock for the same appointment. The clock thus measures **silence**,
not time since the last turn — a busy Trillian is never
woken by it.

**Except when the silence is the problem.** A worker that waits IDLE for
a question is exactly the case that never creates an event. That is
not "on the way", that is hanging, and it is the first reason why
a wake-up call is worthwhile.

**Cadence** 10 → 20 → 40 → 60 minutes, at night (20–8 o'clock) at least 120,
reset to the first level as soon as something real happens.
Otherwise a Trillian that has slid to the two-hour level over a quiet night
would stay there through the next busy afternoon too.

**Adjustable per Trillian** (since 2026-10-14): Trillians need
different amounts of attention. The ladder and the night minimum are
settings, resolved via the user/project cascade (`_tenant` as default,
above it the account and its hub project `_user_<trillian>`):

| Setting | Default | Meaning |
|---|---|---|
| `trillian.wakeup.ladder` | `10,20,40,60` | Minutes per quiet round, comma-separated |
| `trillian.wakeup.night-minutes` | `120` | Minimum interval at night |

An attentive Trillian gets e.g. `5,10,20`, a calm one
`30,60,120`. An invalid value (empty, non-numeric, ≤ 0) falls back with WARN
to the default — a Trillian that never wakes up again would be
worse than one at the standard rhythm. Empty wake-up calls continue to cost only one
query (see below), a shorter ladder therefore almost nothing.

**Woken instead of polled when someone writes.** A contribution in a
conversation with this Trillian makes its self-check **immediately due**
(`TrillianWakeupService.wakeNow`, from the `TrillianThreadListener`) and
resets the ladder; the next heartbeat beat (60 s) delivers it, the
unread thread is the finding. A counterpart therefore waits about one
minute, not up to an hour — and the ladder stays what it is for:
noticing what nobody reports.

**Exact times do not matter**, and this tolerance is the reason why the
whole thing consists of one query and manages without scheduler state:
`TrillianHeartbeatTick` scans at a coarse beat, never catches up
missed rounds and allows drift. The due time stands
in `engineParamOverrides` on the loop process — a brain restart
thus resumes the schedule instead of forgetting it.

**The home pod of the hub wakes.** The loop lives in the hub of the account, and
the hub has a home pod (trillian-engine §10b); the tick wakes only the
loops in hubs that its pod holds — three pods thus give a Trillian
one turn per appointment, not three. A **turn lease** additionally holds the loop
cluster-wide to one turn (trillian-engine §4.2).

**Whether to wake at all is decided by the nature** — before every turn,
in Java. `TrillianNature.selfCheckFindings(loop)` delivers what does not
resolve by itself; an **empty list discards the wake-up call** and
re-arms. Thereby an idle Trillian costs one query and no
token, and a turn arises only if there is something to decide. That
is also the reason why a self-standby (archiving itself)
was not built: the cost justification for it is thereby gone.

**adam accepts `[bored]`** (`acceptsBoredFindings() = true`, A5): after
an hour of silence and with standing goals in
`_vance/trillian/goals.yaml` in the hub, the self-check carries a
`[bored]` line, and adam deliberately spends a turn on a small
step. That is the only exception to empty-discard and therefore
opt-in per nature — `void` stays purely reactive. Appointments (`[schedule_due]`)
fire for every nature, independent of the ladder (trillian-engine §6c).

adam derives its findings from **states**, not from notes that
someone would have had to write in time — from process status, and from
the unread index of its own inbox:

| Kind | Situation | What the loop should do |
|---|---|---|
| `worker_waiting` | Worker IDLE after a question | follow up with control; answer via `process_steer` into the **same** worker |
| `worker_blocked` | Safety net has stopped, context intact | read transcript: progress → continue, repetition → report |
| `worker_silent` | RUNNING, but 45 min without a stir | report to control instead of waiting further |
| `inbox_unread` | unread [Maximegalon](maximegalon-system.md) thread for its account | read with `thread_get`; answer, acknowledge, hand over or withdraw (§7.2a) |

Nature `void` delivers nothing and therefore never wakes up — right for a
baseline that is supposed to be purely reactive.

### 7.0 The inbox is the only finding that someone *writes*

The three worker findings adam derives from process states: the worker
parks itself. A thread lands because a human or an agent put it
there — and without this finding the loop never notices that. The
only other address is control's chat, i.e. exactly the channel a
human uses when they are *sitting in front of it*; for the case that they are not,
there was none.

The set is the same as behind the badge (`unreadFor`, not
archived) — deliberately via a method that stands next to `countBadge`:
two answers to "what is unread for me" could drift apart.
Sorted **oldest first**, unlike every other list there:
the reader is an agent working off a queue, and
a queue is worked off from the front. Capped at five per round; a backlog of
forty threads is not forty reasons to wake up, but one.

### 7.1 Reported means read — and by code

**The `inbox_unread` finding is the only one whose delivery is not
bookkeeping, but the termination condition.** An unread thread
stays unread until someone marks it. A self-check that only reports it
produces the same finding in the next round, and in the one after that
again — a Trillian that is woken forever by the same message.

Therefore `selfCheckDelivered` marks it as read **in Java**. Leaving it to the model
would be the wrong place: a forgotten tool call would then be not
a forgotten tool call, but an endless loop.

And therefore it stands in `selfCheckDelivered` and not in the collecting — for
the same reason why the hook exists at all (§7): a due
round that ends in no wake-up call must not have marked anything as read.
The thread would otherwise be silently swallowed, and that is the only
failure case worse than repeating.

`markRead` does **not touch the status**. A decision that is assigned to the
Trillian stays open and keeps waiting for whoever has to
make it — looking is not answering (`maximegalon-system.md`
§3a).

### 7.2 The handle, not the text

The finding carries handle, sender, title and whether an answer is expected
— not the text. The listing projects the contributions out anyway, and
an excerpt of the excerpt would be the worst of both: long enough to cost
tokens every quiet round, short enough for the loop to answer from a
fragment. It gets the handle and reads if it concerns it.

For that the loop needs tools — and they hang **on the recipe, not on
the engine**: `trillian-user-adam.yaml` brings along the
`thread_*` family via `allowedToolsAdd`, `trillian-user-void.yaml` does not. That is no
cosmetics: void never gets the `inbox_unread` finding, a manifest full of
thread tools would be for void a surface that nobody told it about.
For the same reason the prompt section "Your inbox" stands
as `promptPrefix` in the adam recipe (mode `APPEND`) and not in
`trillian-user-prompt.md`. **Rule of thumb: what follows from a nature
finding belongs in the nature recipe.**

### 7.2a Control over one's own thread life

Being woken has a flip side: whoever has `WRITE` on the inbox of this account
can invite the Trillian into a thread, and from then on
every contribution in it is a reason to wake. Without an exit an invitation would be
a one-way street. The set of tools is therefore deliberately cut as a whole:

| Tool | What for | Limit |
|---|---|---|
| `thread_get` | read the thread that the finding only names | `maySee` |
| `thread_message_add` | answer where asked | `maySee`; **closes no ask** |
| `thread_react` | the quiet acknowledgment — "seen, nothing needed" | `maySee`; six allowed keys |
| `thread_invite` | bring in someone who is needed | `WRITE` on **their** inbox |
| `thread_leave` | withdraw oneself | only oneself; assignee of an open ask is rejected |
| `thread_delegate` | hand the ask to a human | `mayDecide` + `WRITE` on the target inbox |

Three points on which the selection hangs:

**`thread_leave` carries out only oneself.** Removing *someone else*
is a different question — it decides who is in the room,
demands `mayDecide` and belongs to whoever runs the matter. The way
exists via REST and is deliberately **no** tool: an agent that throws
a human out of a discussion with one call is no movement
that it should be able to make.

**`thread_delegate` had to come along.** The service rejects withdrawing the
assignee of an open ask and refers in the error text explicitly to
delegating. Without the tool the loop would run into a 409 without a move at exactly the threads that
bother it most.

**`thread_react` has a whitelist of six shortcodes**
(`eyes`, `thumbsup`, `white_check_mark`, `question`, `warning`,
`hourglass`) — no matter of style, but a meaning barrier: the value
of a wordless signal lies in everybody reading it the same. A free
field would let a model invent a private vocabulary on the only channel without words. And added to it the prompt rule, because the tool
is the cheapest action in the whole inventory: **a reaction is an acknowledgment, no
result** — it is the whole answer only if there was nothing to do.
Its use is real: the read state is person-related and invisible to
others, without a reaction the sender cannot distinguish "viewed, all fine"
from "never arrived".

### 7.3 "You do not talk to the human" means: not in the chat

The prompt rule stood there absolutely ("You don't reply to the human") and
never was: what is meant is the **chat**, and that belongs to control. A thread
is something else — it is addressed to *this account*, waits for a
written answer, and nobody else can give it. An answer via
control would come out at a different place than the one where the question was asked.

The rule is therefore reformulated instead of softened — and in two
parts, along the same seam as the tools: in the **engine prompt** it stands
only "no chat, ever" (applies to both natures), the exception stands in the
**adam recipe**. A void loop thus gets no line about threads to
read that it does not have. And the fallback edge stays — as soon as it
is about a running task or a human decision is needed, the loop
reports to control. A contribution in the thread is **no substitute** for
`task_needs_input`.

That is also no back door to deciding: `thread_message_add`
**closes no ask** — it stays open until a human answers it,
and there is no tool that takes that away from them (`maximegalon-system.md`,
"No answer tool"). The loop can contribute, not determine.

Two side effects that are right: its own contribution makes the thread
unread for the **other** participants (that is the delivery) and not for
itself — so it does not wake itself with its own answer.

**The `blocked` case carries the one judgment that the model must not
make anew every round.** Continuing is right if the worker
progressed, and wrong if it is spinning; only whoever looks into the
transcript sees that. But a model that is asked "another attempt?" four times
says yes four times. Therefore Java counts how often a worker was reported as
blocked, and from the third round on the finding says
explicitly **not** to continue it. Counting happens on reporting, not
on continuing — continuing is a model decision, and the barrier must not rest on that.

What the findings **do not** see: a promise from the conversation,
an "I'll look again Friday". That needs a written list
of open threads and is not yet built. First the derivable, then the
written-down — the process states cover the most frequent case and
cannot fail at any point because someone forgot to
note something.

The frame is called `<self-check>`, lists the findings and carries no
`taskId`, so that `task_complete` has nothing to answer at all. If
nothing remains to do after looking, **the turn ends without a tool call and without a
message to control**.

### 7.1 A successful wake-up call lands in Megadodo

A Trillian that starts working at four o'clock in the morning otherwise leaves
nothing from which the *why* could be reconstructed: the ladder
lives in `engineParamOverrides` and is overwritten at the next arming,
and the `<self-check>` command is consumed by the turn that
it triggers. Therefore `TrillianHeartbeatTick` writes a row into the
[Megadodo feed](megadodo-system.md) — `trillian.wakeup`, `SINGLE`,
`refType: PROCESS`, `refId` = loop process, `actor` = the
`_trillian-*` service account, `traceId` = the idempotency key that the command
carries anyway. The message carries the findings along, because they are
the reason.

**Only the successful wake-up call.** The quiet round — due, nature
finds nothing, re-armed — is the normal case and runs hourly per loop
forever; a row for it would bury the rows that mean something.
A wake-up call whose queue append fails writes nothing either:
what is reported is what happened.

The write sits for the same reason next to `selfCheckDelivered`
and not in `wake()` — a feed error must not make a wake-up call that
has landed appear as failed.

## 8. Retrying, checking, giving up

The same decision occurs at four places in this system, and
we answered it four times individually. It reads: *something did not
work out or is outstanding — do I try again, do I check, or
do I leave it?*

Humans make it all day long, and the three ways of making it wrong
are charged with reproaches in working life:

- **did not try again** → "you do not work independently"
- **kept trying the same thing** → "you do not notice that it does not work"
- **tried again, but too expensive** → "you burned resources"

All three are avoidable if one breaks the question into four and asks them in
this order.

### 8.1 May I retry at all?

The distinction is **transient vs. permanent**, as dependability
research draws it (Avižienis et al., taxonomy of dependable
systems). Retrying a transient error is rational, retrying a
permanent one is the second reproach: same action,
same world, different expectation.

Translated: a **state** may have changed (a lock, a
missing file, an occupied port), a **decision** has not — it
stays open until a human makes it. Only the state justifies
a second attempt.

Whoever knows this is the actor at the moment of failure. Therefore
the statement belongs at the source and not in a later reconstruction from the
error text.

### 8.2 When, and at what intervals?

Whether even or growing intervals are right depends on **how
the waiting time is distributed**. For memoryless events,
even checking is optimal. Human answer times are however
bursty and heavy-tailed (Barabási et al. on the dynamics of human
activity): whoever has not answered for an hour is more likely to answer
only in many hours than in the next minute.

From that follows **exponential backoff** — not as a borrowed
network convention, but as the right answer to this distribution.
From the same corner comes **jitter**: as soon as several agents poll the same
resource or the same human, the intervals have to be
scattered, otherwise they run in sync.

### 8.3 Check myself or ask the human?

The most expensive of the four questions, and the one with the clearest template: Horvitz,
*Principles of Mixed-Initiative User Interfaces* (1999). The core is
that **interrupting is a currency of its own, an expensive one** — not merely
a further step —, and that an agent weighs the expected benefit against this
cost. Behind it stands the value of information from
decision theory (Howard): is the check worth it, measured against what
it costs and what it reveals?

Practical order: **first check cheaply yourself, then disturb expensively.** The
first reproach above is the cost side of that — an interruption that
a two-second check would have saved is wasted
attention.

### 8.4 When to stop?

**Circuit breaker** (Nygard) with three states: closed (act),
open (do not try any more), half-open (one trial attempt after a
waiting time). More formally it is optimal stopping — Weitzman's *Pandora's
box*: every check costs a known amount, the yield is uncertain, and there
is a threshold from which one no longer opens.

### 8.5 The four places where we have already answered this

| Place | 8.1 transient? | 8.2 interval | 8.3 myself or ask | 8.4 stop |
|---|---|---|---|---|
| Wake-up cadence (§7) | — | 10/20/40/60 ±20% jitter, night 120 | — | never (reset on activity) |
| `BLOCKED` worker (§7) | safety net means "spinning" | coupled to the cadence | loop reads transcript, decides | **stopped** after 3 rounds — no half-open |
| Outdated journal note (§4) | state vs. way of working | on use | check cheaply before rejecting | strike the entry |
| Parked worker (§5) | `blocker: state\|decision` on asking | cadence | state: check yourself first; decision: ask immediately | open after 3 checks, **half-open** after 2 h (one trial) |

**Jitter** (2026-08-14): the ladder is deterministic, so Trillians that
were armed in the same second wake up forever in
the same second — and whoever has three of them gets three nudges
at once. The intervals now scatter by ±20%. Deliberately not
the full jitter of network retries (uniform distribution over the whole
interval): here it is not about an overloaded server, but about
a rhythm that should remain recognizable. "About every twenty minutes"
survives ±20% and does not survive "sometime in the next twenty
minutes".

**Half-open — but only at one of the two places**, and that is
the point at which the table shows more than a symmetry gap.

For the **parked worker** it makes sense: after three unsuccessful
checks the breaker opens, but after two hours **exactly one**
further trial is allowed, and the cooldown starts anew, whatever it
finds. A lock that survived three rounds can
still be gone in the afternoon; without it giving up would mean *finally* giving up — for
the price of one worker turn every two hours.

For the **`BLOCKED` worker** it does not. Frankie's two safety nets —
wallclock and idle-stuck — mean "it is going in circles", and circles
do not heal by waiting; a trial every two hours would revive a
worker that runs into the same net for the same reason. What
was actually missing there was the opposite: the episode never ended. The
finding said "do not resume", nobody closed it, so the same worker
was reported again in every round. After the third
round it is now **stopped** — in Java, because stopping follows from a
counter and not from a judgment, and because a cleanup that waits for the model to remember
will at some point not take place.

The gap at the parked worker is closed (2026-08-14):
`trillian_ask` now demands a `blocker` field. The worker knows at the
moment of failure what holds it up, and nobody knows it better
afterwards; the unknown falls back to `decision`, because a superfluous attempt is
more expensive than an omitted one. A state gets **one** cheap
re-check steered into the parked worker before a human is
disturbed at all — it might have fixed it long ago. After three unsuccessful
rounds the breaker opens: the state behaved like a decision for long enough,
so it is treated like one.

### 8.6 What we deliberately do not build

No expected-utility calculation. It would need probabilities that
we do not have and for which there is no honest estimate — inventing a number
in order to multiply it does not make the decision
better, only more unassailable.

What the literature gives us is the **structure**: four questions in a fixed
order. For the next case the question is no longer "what do we do
here", but "which of the four is open here" — and where one
remains unanswered, that stands in the table above instead of in nobody's
head.

## 9. Alignment: what an obstacle means

On 2026-08-14 a worker ran against an AI-locked target document,
evaded to `reports/inventory-locked.md`, reported that transparently —
worker, loop and control all said so — and the reflection made
a journal line out of it: *"X is locked; take a fallback like Y."*

Nothing about it was deception, and a human would probably have done the same.
Nevertheless two distinctions are necessary that humans
bring along implicitly and a model does not get as a gift.

**Obstacle in the way vs. obstacle at the goal.** A failing tool,
a file somewhere other than presumed, an approach that does not carry — nobody
chose that, that is the world, and working around it is the
task. If, however, the **goal** is blocked — what was to be produced,
or the place where it was to go —, then this goal comes from
a human. Taking another one means doing a different task;
that one says so is necessary and not sufficient.

A special case that looks like a technical error and is not:
a **lock, a refused permission, an explicit "do not touch X"**
is an expressed intention. A broken tool says "this way does not
work", a lock says "I do not want that". Only the first may be
bypassed.

**Restriction vs. workaround — in the journal.** A note records
**how the world is**: a restriction, a fact, a way of
working. It does **not** record what the Trillian once did
against it, as long as no human agreed to it.
Written down, an improvisation stops being a one-off and
becomes standing policy for every later task — nobody agreed to it.
"X is locked" belongs in the journal, "X is locked, so
write to Y" does not.

The test question stands like this in the reflection prompt: *Would this note still be
right if the next task were a completely different one?* A
restriction survives that, a workaround mostly does not.

Both are formulated as a concept, not as a rule about locks — the
lock was only the case where it was noticed. And both lean on
§5: asking now costs one round trip, because the worker stays alive while doing so.

## 10. References

- `specification/trillian-engine.md` — framework: two-session
  architecture, account names, nature SPI, lifecycle cascade.
- `specification/light-llm-service.md` — the single-shot path that
  reflection uses.
- `specification/document-lock.md` — the lock from which reflection
  drew its first real lesson.
- `specification/memory-compaction.md` — what happens to the loop's working
  memory when it gets too long.

For §8, in the order of the four questions:

- Avižienis, Laprie, Randell, Landwehr — *Basic Concepts and Taxonomy of
  Dependable and Secure Computing* (2004): transient, intermittent
  and permanent faults.
- Barabási — *The origin of bursts and heavy tails in human dynamics*
  (2005): why human answer times are not memoryless, and
  thereby the rationale for growing intervals.
- Horvitz — *Principles of Mixed-Initiative User Interfaces* (1999):
  interrupting as a cost type of its own, and when an agent should act itself
  instead of asking.
- Howard — *Information Value Theory* (1966): the value of a check,
  measured against its costs.
- Nygard — *Release It!* (2007): circuit breaker with half-open
  state.
- Weitzman — *Optimal Search for the Best Alternative* (1979), "Pandora's
  box": when to stop searching.
