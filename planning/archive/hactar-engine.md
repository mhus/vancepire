# Hactar Engine — Slart's JS-Script Pendant

> Status: planning. Origin: `instructions/hactar-engine.md` plus
> the 2026-05-18 conversation around the school-essay-script-loop-kit.
> Where Slartibartfast generates a Vogon strategy YAML or a Marvin
> recipe YAML, Hactar generates a **JavaScript script** that
> the same execution path can run via `SkillScriptTool` /
> `execute_javascript` / the planned Script Cortex editor.
>
> See: `specification/public/slartibartfast-engine.md` (lifecycle pattern
> we mirror), `specification/public/script-engine.md` (the runtime our
> output targets), `planning/kit-scripts.md` (Phase-2 skill-script
> mount that we lean on at execute time).

## Goal

A Slart-style architect engine that:

1. Takes a free-text task description.
2. Decomposes it into 1-N small JavaScript files (a *script suite*,
   not necessarily one monolith).
3. Validates the result through a layered pipeline — parse, optional
   dry-run, optional LLM-review.
4. Persists the suite under a canonical `scripts/`-folder in the
   project's document layer.
5. Optionally executes the entry-point script via the existing
   `ScriptExecutor` (same engine the Phase-2 skill-script tool-mount
   uses), with `executeOnDone=true|false` mirroring Slart's
   semantics.

The engine is **reusable** outside skill-scripts. Same code path can
fuel the upcoming Script Cortex Web-UI's "Improve via AI" button,
the `scripted`-type server-tool wizard, and any other place where
the brain wants to author JS.

## Mapping to existing infrastructure

Pre-existing pieces we lean on:

| Piece | Role |
|---|---|
| `SlartibartfastEngine` | Architecture blueprint (per-phase state machine, recovery loops, parent-notification, summarizeForParent) |
| `OutputSchemaType` enum | Add a `JAVASCRIPT_SUITE` value alongside `VOGON_STRATEGY` / `MARVIN_RECIPE` if we keep architect-engines unified, OR Hactar becomes a standalone engine — see Open Questions §1 |
| `GraaljsScriptExecutor` | Runtime for parse + dry-run + final execute |
| `ScriptExecutor.run(ScriptRequest)` | Already runs JS in sandbox; we use it parse-only and full-eval |
| `ScriptHarness` (test helper) | Same harness our author-loop uses can be invoked by the engine itself for dry-runs against the LLM's own output — minus the Mockito part, plus a real ContextToolsApi |
| `ResolvedRecipe` cascade | `engine: hactar` recipes ship as bundled YAMLs the same way slart/marvin/vogon ones do |
| `process_run` tool | Execute phase uses this (or its in-process equivalent) — same path the school-essay-script-loop-kit uses today |
| `DocumentService.upsertText` | Persist the generated `.js` files under `scripts/<name>.js` paths |

What's new:

- **Engine class** `HactarEngine` in `vance-brain/hactar/`
- **Phases** under `vance-brain/hactar/phases/`
- **Recipe** `_brain/hactar.yaml` bundled with system prompts
- **Output-shape validator** — parses each generated `.js` via
  GraalJS-Source, returns syntax errors line/col
- Optional **dry-run** runner against a smoke-input
- Optional **LLM-review** phase
- **OutputSchemaType extension** (or standalone — see §1)

## Header convention

**Every script Hactar emits carries a first-block JSDoc header**
per the convention defined in `specification/public/script-engine.md` §3.5:

```js
/**
 * @description <one-line role of this file in the suite>
 * @version     1.0.0
 * @timeout     <duration derived from the task description>
 * @requiresTools <comma-list of tools the script actually calls>
 */
```

The DRAFTING prompt tells the LLM to produce the header on every
file. VALIDATING re-parses it and asserts:

- All names in `@requiresTools` appear in `vance.tools.call(...)`
  call sites inside the body (static-check pass).
- `@timeout` is reasonable for the script shape (pure-compute: ≤30 s;
  multi-call orchestrator: ≥ N × 60 s for N spawn-and-await calls).

This is the **only** place per-script runtime metadata lives —
no parallel YAML, no per-engine override surface. Cortex's editor
shows + edits the same block.

## Phase pipeline

Mirrors Slart's status machine; rephrased for JS output:

```
READY
  ↓
FRAMING            — restate the task in one sentence;
                     extract acceptance criteria from the user prompt
GATHERING          — fetch project manuals + relevant scripts/
                     in the workspace as evidence
DECOMPOSING        — propose script suite (file list + per-file goal)
DRAFTING           — for each file, generate the JS body
                     (per-file LLM call; the suite-plan from DECOMPOSING
                     is the global context)
VALIDATING         — for each file:
                       1. parse-only via GraaljsScriptExecutor
                          (always; cheap)
                       2. static checks (optional; on by default):
                          while(true) without break/return/throw,
                          for(;;) without exit, eval(...) refused,
                          require()/import calls flagged as
                          unsupported in v1 (would have been silent
                          ReferenceError at runtime, here pre-empted)
                       3. dry-run probe (optional; off by default):
                          run with statementLimit=10_000 + timeout=1s
                          against a fixture payload — trip = infinite-
                          loop suspicion → back to DRAFTING with the
                          trace as the recovery hint
                       4. LLM-review (optional; off by default):
                          a second LLM call reads each file with
                          a code-reviewer system prompt, returns
                          {acceptable: boolean, issues: [...]}.
                          If !acceptable → DRAFTING with the
                          issues as the hint
REVIEWING          — optional LLM review of the **whole suite**
                     for cross-file consistency
PERSISTING         — write each file to scripts/<name>.js via
                     doc_write_text (project document-layer);
                     also writes a manifest scripts/_hactar-<runId>/
                     suite.yaml with the file list + acceptance criteria
EXECUTING          — only if executeOnDone=true. Spawns
                     execute_javascript / process_run on the entry-point.
EXECUTION_VALIDATING — same as Slart: checks the run produced
                     the outputs the task description asked for.
DONE | FAILED | STOPPED
```

Each VALIDATING sub-step has a clear recovery-hint shape so the
DRAFTING re-run knows *what* to fix, mirroring Slart's
`pendingRecovery.hint`. Per-file feedback is structured as
`{file: "step-research.js", issue: "..." , line: 42}` so the LLM
doesn't have to grep a free-text error.

## Recipe / engine params

```yaml
name: hactar
engine: hactar
params:
  model: default:analyze
  # Validation pipeline gates — match the UI's "review options"
  validate:
    parse: true              # always; UI cannot turn off
    staticChecks: true       # default on; UI offers toggle
    dryRun: false            # default off; UI offers toggle
                             # because cost + author-time
    llmReview: false         # default off; explicit opt-in
                             # because second LLM call doubles latency
  # If true: PERSISTING runs straight into EXECUTING.
  # Default false — matches Slart's planOnly precedent.
  executeOnDone: false
  # If true: cross-file REVIEWING phase runs even when llmReview is off.
  # Default true when the suite has > 1 file.
  suiteReview: true
  # Hard cap on DRAFTING re-runs before the engine gives up.
  maxRecoveries: 10
```

User-facing knobs translate directly to UI checkboxes in the Script
Cortex (Phase 6) — same shape lands there without rewiring.

## Prompt context enrichment — manuals + skills

The DRAFTING LLM is one-shot, no user input, no tool loop — its only
inputs are the system prompt and the goal. Quality scales with how
much project-specific context the prompt carries. Two sources feed
that context, both rendered into the Pebble template:

**Tool inventory** (already shipped) — `engineParams.scriptAllowedTools`
list of names; each resolved via `ToolDispatcher.resolve(name, scope)`
and rendered as `- **name** — description. Required: ... Optional: ...`
The biggest hallucination preventer: the LLM can no longer make up
tool names that don't exist.

**Manuals + skill guidance** (next step):

- `engineParams.manualPaths` (recipe-configured) → for each folder,
  `documentService.listByPrefixCascade(tenant, project, folder)`
  enumerates the project + `_tenant` + bundled manuals. Listing only
  (name + folder + source), not full content — manuals can be huge
  and the LLM will quote what it needs from the names.

- **Active skills with tag `script-architect`** contribute additively
  (the actual `ResolvedSkill` field is `tags: List<String>`, not
  `labels` — match `ManualPaths.readFor` precedence: recipe paths
  first, then skills). Specifically:
  - `skill.manualPaths` → unioned into the manual inventory above.
  - `skill.promptExtension` → appended under a `## Skill guidance`
    block in the Pebble context (separate variable `skillGuidance`).
  - `skill.referenceDocs` (INLINE) → appended verbatim (same as
    `SkillPromptComposer` does for the running-LLM case).
  - `skill.tools` is **NOT** unioned into `scriptAllowedTools`. Tool
    surface stays explicit at the caller — a skill must not silently
    widen what the generated script can call.

- **Trigger-fire is N/A** here. DRAFTING has no user-input string to
  match a regex or keyword against; only recipe-bound (`fromRecipe=true`)
  or out-of-band-activated (`ProcessSkillHandler.ACTIVATE`) skills
  apply. Engine-driven push without trigger matching, like for any
  non-Arthur/Ford caller.

Tag filter chosen so a generic project-skill (essay-writer, etc.)
that landed on the process via Arthur doesn't bleed into Deep
Thought's prompt; the skill author opts in by tagging
`tags: [..., script-architect]`.

## Output convention — `scripts/` folder layout

```
scripts/
  <name>.js                              ← top-level entry script
  <name>/<helper>.js                     ← optional sub-folder per suite
  _hactar-<runId>/
    suite.yaml                           ← manifest: files, goal, AC, ts
    audit.json                           ← per-phase audit (same shape
                                           as Slart's audit.json today)
```

The hidden `_hactar-<runId>/` folder is the engine's bookkeeping;
the user/Cortex sees the bare scripts. Naming chosen so multiple Deep
Thought runs against the same project don't clobber each other.

**Path discipline:** generated scripts always land at the path Deep
Thought decided in DECOMPOSING. Persistence step does **not** ask
the LLM where to write — same lesson we learned from the
PathCriteriaLifter saga in Slart.

## Reuse outside skill-scripts (Script Cortex preparation)

Even before Cortex lands, design choices that keep Cortex cheap:

- **`scripts/` is project-scoped, document-backed**, not skill-bound.
  Cortex's CRUD editor just lists `scripts/` documents. Skill-bound
  scripts are a *use case* of `scripts/`, not its only consumer.
- **Validation is a separate service `JsValidationService`**, not a
  private method on the engine. Cortex's "Validate" button hits the
  same service via a REST endpoint (`POST /brain/<tenant>/admin/scripts/validate`).
- **Execution uses `ScriptExecutor.run` + `ScriptHarness`-shape input.**
  Cortex's "Run" button reuses the same plumbing; Cortex adds a WS
  stream for live log tee — orthogonal.
- **Hactar has a `parentScript` param** so Cortex's "Improve
  via AI" can pass the user's current script body as the starting
  point. DRAFTING reads this as a seed and edits instead of writing
  from scratch.

## What this is NOT (v1)

- **No `require()` / no `import`.** GraalJS `allowHostClassLookup=false`
  + `allowIO=NONE`. Hactar refuses requests for external libs
  with a clear recovery-hint ("vance host API does not support
  require; rewrite without external modules or stage the helper as
  a sibling script and inline its logic"). Bundled-libs as a system
  resource is a Phase-2 conversation.
- **No multi-file `import "./helper.js"` syntax.** Suite-internal
  helpers either inline or get spawned via `vance.tools.call(
  "execute_javascript", ...)` against the sibling script's source.
- **No browser globals.** Same sandbox guarantees as today's
  skill-script.
- **No promise/async.** GraalJS supports it but our host API is
  synchronous and our wallclock budget is per-run, not per-task.

## What needs building — Phase-0 cut

1. **`OutputSchemaType.JAVASCRIPT_SUITE`** + Slart's
   `ValidatingPhase` learns to dispatch to a script-specific
   validator. (Or: standalone engine — see §1 below. Both viable.)
2. **`HactarEngine`** + phase classes
   (`HactarFramingPhase`, `HactarDecomposingPhase`,
   `HactarDraftingPhase`, `HactarValidatingPhase`,
   `HactarReviewingPhase`, `HactarPersistingPhase`,
   `HactarExecutingPhase`).
3. **`JsValidationService`** — `validate(code) → {ok, errors[],
   warnings[]}`. Wraps GraalJS parse + static regex checks. No LLM
   call. Reusable by Cortex.
4. **Bundled prompts** under `vance-brain/src/main/resources/vance-defaults/prompts/`:
   `hactar-framing.md`, `-decomposing.md`, `-drafting.md`,
   `-review.md`. Each is a Pebble template like Slart's prompts so
   tier/model/recipe overrides work.
5. **Bundled recipe** `vance-defaults/recipes/hactar.yaml`.
6. **External cancel hook** — new `cancel(processId)` surface on
   `ScriptExecutor` that closes the Context with `cancelIfRunning=true`.
   Test: `script_canceled_via_close_throws_polyglot_exception` (see
   `instructions/hactar-engine.md` §40). Lays the groundwork
   for Cortex's "Stop" button and protects long-running Hactar
   runs from a stuck DRAFTING.
7. **AI-test** `HactarSimpleScriptE2ETest` — give Hactar
   a tiny task ("write a script that counts vowels in args.text"),
   verify the persisted file parses + runs + returns the expected
   count.

## Open questions to settle before Phase 0

### §1 — Standalone engine or Slart-subclass?

Two viable shapes:

**A. Extend Slart with JAVASCRIPT_SUITE.** Slart already has
FRAMING/CLASSIFYING/DECOMPOSING/PROPOSING/VALIDATING/PERSISTING.
JS-output is a third schema type. Reuses every recovery-loop knob
already there. **Downside:** Slart's CLASSIFYING is per-manual
LLM-classification — 27 turns for the school-essay run. For a
script-author run that's wasted; we don't need claim extraction
from manuals to write JS, we need just framing + decomposition.

**B. Standalone `HactarEngine`.** Cleaner phase set (no
CLASSIFYING noise). Duplicates the state-machine boilerplate.
**Downside:** parallel engine to maintain, parent-notification
machinery reimplemented.

Decision recommendation: **B (standalone)**. Slart's CLASSIFYING
phase is its biggest cost; for code-generation we want a much
leaner pipeline. The state-machine boilerplate is < 200 LOC of
duplication — affordable.

### §2 — Where do the test-fixtures for dry-run come from?

Dry-run validates against "a fixture payload". Where does that
come from?

Options:
- **User specifies in the task description** ("the script gets
  `args.text` as input, return a number"). Hactar constructs
  a `args = {text: "sample"}` binding.
- **LLM proposes a fixture during DECOMPOSING**, persists it as
  `scripts/_hactar-<runId>/fixture.json`.
- **Cortex passes one explicitly** when invoking Improve-via-AI.

Recommendation: option 2 with option 3 as override. First-class
fixture-author is part of the engine's job.

### §3 — Recovery budget for DRAFTING

Slart caps at 10 recoveries (configurable). Each Hactar
DRAFTING iteration is N LLM calls (one per file in the suite). At
5 files × 10 recoveries × 30 s = 25 min worst-case wallclock. Same
order as Slart's worst case, but per-file failure modes are
narrower (parse error vs. semantic spec mismatch) so we should
converge faster. Keep `maxRecoveries=10` as default; tune later.

### §4 — Audit format for the Script Cortex review-UI

Cortex's debug pane needs to show "why did Hactar write this
script the way it did?". `audit.json` should carry:
- The original task description
- Per-phase LLM call summaries (model, input/output token counts,
  duration)
- Validation results per file per phase
- Recovery decisions (which hint, what changed)

Reuse Slart's `audit.json` schema 1:1 — Cortex's review pane works
the same for both architect engines.

### §5 — When dry-run + LLM-review are off, what's the floor?

Parse-only is always on (catches syntax errors). Is that enough?
Argument for: catches the most common LLM failure (typos,
unclosed brackets). Recovery is cheap (re-prompt with the parser
error). Argument against: a parse-clean script can still have
`while(true)` that the user only finds in production.

Recommendation: **dryRun=false but staticChecks=true** by default.
Static checks (while(true)-without-break, etc.) are < 100 LOC of
regex, run in milliseconds, and catch the silly cases without the
cost of an actual execution. UI can turn either off when the user
*wants* the no-rules path.

## Test-first checklist for Phase 0

- [ ] `JsValidationService.validate("a function with a parse error")`
      returns `{ok: false, errors: [{line: ..., col: ..., message: ...}]}`.
- [ ] `JsValidationService.validate("while(true) console.log('a');")`
      returns a static-check warning naming the infinite-loop pattern.
- [ ] `ScriptExecutor.cancel(processId)` against a running
      `while(true){}` script terminates the run with a
      PolyglotException within a tight bound (<200 ms).
- [ ] `HactarEngine.start(...)` persists the LLM-generated
      script(s) under `scripts/<name>.js` and at least
      `scripts/_hactar-<runId>/suite.yaml`.
- [ ] `HactarSimpleScriptE2ETest` runs end-to-end and asserts
      the generated script counts vowels correctly when executed
      against `{text: "this is a test"}` (expected 4 vowels).
- [ ] No vance-brain regression (`mvn test` stays green).

## Spec/readme handoff

When Phase 0 lands:
- New `specification/public/hactar-engine.md` — verbindliche Spec
  (analog zu slartibartfast-engine.md). Documents the phase set,
  recipe params, output convention, what the engine refuses.
- `readme/skill-scripts.md` grows a section "How to ask Hactar
  to write the script for you" — pointers to the engine + a worked
  example.
- `planning/archive/script-cortex.md` (eigenes Folge-Doc) skizziert die
  Web-UI auf der Infrastruktur die Hactar hier liefert.
