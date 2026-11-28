---
triggers: JavaScript vs Python, choose language, which language, JS oder Python, script language, compute, loop over, batch operation, "write a script", "schreib ein Script"
summary: How to pick between execute_javascript and Python on the runner for a scripting task — default JS, Python only when its libraries earn it.
---
# Scripting — JavaScript or Python?

Default to JavaScript. Switch to Python only when you genuinely
need a library Python has and JS doesn't.

> Python runs on the project's runner (`manual_read('python')`). Without a
> runner only `execute_javascript` is available.

## When to consult

User says *"write a script and run it"*, *"loop over X and do Y"*,
*"compute Z from this data"*, or a worker request explicitly
involves running code. The choice between JS and Python is rarely
critical, but landing in the wrong one costs setup time
(Python venv: 5–30 s the first time).

## The runners

### `execute_javascript` — first reach for one-shot JS

In-process GraalVM JS, zero setup, sub-second startup. The script
receives a host object `vance` with three bindings:

- `vance.tools.call("<tool>", { …params… })` — invokes **any** tool
  you can call yourself, including API tools
  (`gmail_rest__gmail_users_messages_batchModify`,
  `jira_rest__searchAndReconsileIssuesUsingJqlPost`,
  `doc_write`, etc.). Return value is the tool result as a
  JS object. So a script reaches anything network / API /
  filesystem your tool surface reaches — the script itself has no
  direct socket.
- `vance.context` — read-only scope (tenant, project, session).
- `vance.log("…")` — trace log.

This is your **first reach when the user says "write a script and
run it"** — whether the body is "compute X" or "mark 100 mails as
read". Value of the last expression is returned.

### `script_run_doc` — persisted JS

Run a script that already lives as a Document. Same `vance.tools` surface. Use
this when the script should be **re-runnable later** (hooks, scheduler,
multiple invocations) — then `doc_write(kind="text", …)` first, then
`script_run_doc`. For **one-shot inline**, stay with `execute_javascript` — no
doc detour.

### Python on the runner

Python is a RootDir of type `python` on the runner: `runner_root_create`
builds the venv, `file_write` puts the script there, `exec_run` runs it with
`.venv/bin/python`. Full recipe: `manual_read('python')`. There is **no
`vance.tools` surface** — Python runs as an external process and cannot call
other Vancepire tools from inside.

Cost: creating the venv takes 5–30 s the first time; later runs reuse it.

## Decision rule

If you'd reach for `import pandas`, `import requests`,
`import bs4`, `import numpy` → **Python**.

If it's `arr.filter(x => …)`, JSON manipulation, or you want to
call other tools from the script → **JavaScript**.

When in doubt: **JavaScript**. Switching to Python later is
cheaper than paying 30 s of venv install upfront for what turned
out to be a three-line transform.

## Anti-patterns

- Spawning a worker to run a one-shot script. Workers re-spawn
  `process_spawn` and stall the chain — use `execute_javascript`
  inline instead.
- Recreating the venv on every Python call. List the RootDirs first
  (`runner_root_list`) and reuse the python one; re-installing the same
  packages isn't needed.
- Reaching for Python because "it's more powerful" when the task
  is `arr.map(x => x.foo)` — JS is the cheap default.
- Using `script_run_doc` for a one-shot. Persist only when the
  script has a future life.
