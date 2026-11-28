# Workflow

A **workflow** is an automation you write down once and start many
times: a state machine of typed tasks that survives session
boundaries — some workflows run for weeks, waiting on a person or a
timer. It is the layer *above* the agents: a workflow spawns them,
routes on what they return, and keeps going after they finish.

The document you have open *is* the plan. There is no separate
definition somewhere else.

## Kind and location are separate things

- `kind: vance-workflow` in the `$meta` header says **what this
  document is**. It holds anywhere in the project — a draft, a copy,
  a variant you are trying out. All of them validate the same way.
- Only a document under `_vance/workflows/<name>.yaml` is
  **findable by name**. That path is where the loader looks; the file
  name without `.yaml` is the workflow's name. Everything that starts a
  workflow by name — schedulers, hooks, agents, sub-workflows — finds it
  only there.

You can still run it by hand anywhere: the **Start** button in this view
executes the open document directly, without going through the name.
Move it under `_vance/workflows/` when something *other than you* should
be able to start it.

## The two tabs

- **View** — the state machine as a diagram. Read-only, and derived:
  there is no saved layout, every render lays the graph out fresh.
- **Edit** — the raw YAML. This is where you change things.

### Reading the diagram

Each box is one state. Its colour band on the left tells you the task
type; a green or red band marks a terminal state's outcome. The
outlined box is the start state, and `↻` marks a state with a
`retry:` block. Under the name you see the one thing that identifies
what the state does — the recipe, the tool, the command, the delay.

Arrows are distinguished by where they come from:

- **solid** — an `on:` outcome. The normal path.
- **dashed, warm** — a `catch:` error kind. The failure lane.
- **coloured** — a `condition_task` branch; dashed for its `else:`.

An arrow pointing at a state that does not exist is drawn in red to a
dashed ghost box, and listed in the banner above the diagram. The
banner shows the problems the picture can see — a dangling
transition, an unknown task type, a `start:` naming nothing. The
authoritative check runs on the server and also appears in the
document's validation findings.

Use the button in the top right to switch between a top-down and a
left-right layout; wide graphs read better sideways.

## The smallest workflow that runs

```yaml
$meta:
  kind: vance-workflow

start: work

states:
  work:
    type: agent_task
    recipe: ford
    params:
      prompt: "What the agent should do."
    storeAs: work_result
    on:
      success: done
    catch:
      agent_error: failed

  done:
    type: terminal
    outcome: success

  failed:
    type: terminal
    outcome: failure
```

`start:` and `states:` are the only required fields. Every target of
an `on:`, `catch:` or `transitions:` entry must name a declared
state — the parser rejects the file otherwise.

**Picking the recipe.** `ford` is the generalist: it takes the prompt and
answers in prose. `jeltz` returns a schema-validated JSON object and then
*requires* a `schema:` next to the prompt, whose top level must declare
`type: object` — use it when a later `condition_task` has to branch on a
specific field rather than on free text.

`params.prompt` reaches the agent either way: the task delivers it as the
first message, so conversational engines (`ford`, `vogon`, `marvin`) start
working on it immediately.

**When is the step done?** When the agent finishes its turn — agents do
not end themselves, so the task decides. Finishing quietly is `success`;
finishing with a question back is **`needs_input`**, which you route like
any other outcome, usually to a `gate_task` so a person can answer. An
agent inside a step cannot spawn workers of its own: fan-out belongs in
the workflow, where it shows up in the diagram and counts against
`bounds`.

## Task types

| `type:` | What it does |
|---|---|
| `agent_task` | Spawns an agent by recipe and waits for it |
| `tool_task` | Calls one tool directly |
| `shell_task` | Runs a shell command on the project's runner |
| `script_task` | Runs a JS script from a document |
| `gate_task` | Asks a person, via an inbox item, and waits |
| `timer_task` | Waits for a duration (`7d`, `4h`, `30m`) |
| `condition_task` | Branches on an expression, no side effects |
| `workflow_task` | Runs another workflow and waits for it — with `items:` once per list element |
| `for_each_task` | Loops over a list inside this workflow: `each` leads into the body, `done` leaves |
| `end` | Ends one pass through a loop body; the loop goes on with the next element |
| `terminal` | Ends the run with `success` or `failure` |

## Passing data along

A state writes its output into a variable with `storeAs: <key>`. A
later state reads it as `${state.<key>}` — in a prompt, a tool
parameter, a gate title, anywhere a string appears. Caller arguments
declared under `parameters:` read as `${params.<key>}`. A missing key
becomes an empty string rather than an error.

## For each element, in this workflow

A `for_each_task` loops over a list without leaving the document:

```yaml
handle_all:
  type: for_each_task
  items: "${state.messages}"
  as: message                  # default: item
  collect: "${state.reply}"    # optional: one value per element
  storeAs: replies
  on:
    each: handle               # first state of the body
    done: report               # after the last element
handle:
  type: agent_task
  recipe: ford
  params: { prompt: "Answer: ${state.message.text}" }
  storeAs: reply
  on:
    success: next              # the end of the body
next:
  type: end                    # back to the loop: next element
```

The body is every state reachable from `each` until the loop would be
reached again. An `end` state closes it — it has no `on:` of its own,
and a body may have several (one for the normal way, one for errors).
It ends the innermost loop it sits in.
Each pass sets the element (`${state.message}`), `${state.index}` and
`${state.count}`. There is no per-element error option: catch errors in
the body with `catch:` — an arrow to an `end` skips to the next
element, an arrow elsewhere leaves the loop. An empty list goes to
`done` at once; the list may hold at most `maxItems:` elements (default
100, at most 1000). Every pass counts against `bounds.maxTaskSpawns`.

## For each element, in another workflow

Give a `workflow_task` an `items:` list and it runs the other workflow
once per element, one after the other. The element arrives as the
parameter named by `as:` (default `item`), together with `index` and
`count`. `storeAs:` collects the results as a list in the same order.
`onItemError: continue` keeps going past a failed element (it appears in
the list as `failed: true`); the default stops at the first one.
`maxItems:` caps the list (default 100, at most 1000). In the run view
each element is a run of its own, and debugging steps into them.

## Starting one

**Start** in this view runs the document you have open, wherever it
lives. The other routes go by name and therefore only see documents
under `_vance/workflows/`: the *Workflows* tab under Insights, a
scheduler entry, the REST endpoint, or an agent with the
`workflow_start` tool.

Each start freezes the whole YAML into the run. Editing this document
never affects a run already in flight — fix a bug, and the next start
picks it up while the old runs finish on the definition they began
with.
