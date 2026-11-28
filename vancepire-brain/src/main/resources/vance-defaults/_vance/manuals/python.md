---
triggers: Python, pip, venv, python script, pandas, numpy, matplotlib, scientific computing, Datenanalyse, requirements.txt, runner_root_create python
summary: Python on the project's runner — a RootDir of type python (a venv), file_write the script, exec_run it with .venv/bin/python; use when a JS-only solution is awkward.
requires-capabilities: runner
---
# Python on the runner

Python runs on the project's **runner** (`manual_read('runner')`), in a
RootDir of type `python` — a folder with a local `venv`. There are no
dedicated Python tools: you create the RootDir, then use the generic
`file_*` and `exec_*` tools inside it.

## Set up

```text
runner_root_list                                   # is there a python RootDir already?
runner_root_create type="python" label="analysis" packages=["pandas", "numpy"]
work_target_set kind="RUNNER" targetName="<dirName from the result>"
```

- Reuse an existing `python` RootDir when `runner_root_list` shows one;
  do not create a second for the same goal.
- `packages` are pip specs installed once, at creation. `repoUrl`
  clones a repository into the RootDir first; if it carries a
  `requirements.txt` the runner installs it too.
- `work_target_set` makes `file_*` / `exec_*` operate in that RootDir.
  Without it they use your process's own scratch RootDir, which is not
  a venv.

## Running scripts

```text
file_write path="analyze.py" content="import pandas as pd; print(pd.__version__)"
exec_run command=".venv/bin/python analyze.py --quick"
```

The venv's interpreter is `.venv/bin/python` (POSIX; the runner is
Linux), the working directory is the RootDir. A job that outlives the
first wait comes back `status=RUNNING` with an `id` — poll it:

```text
exec_run command=".venv/bin/python train.py --epochs=50" waitMs=2000
# returned status=RUNNING, id="job123"; in a later turn:
exec_status id="job123"
exec_tail   id="job123" n=80
exec_kill   id="job123"
```

## More packages

```text
exec_run command=".venv/bin/python -m pip install flask requests>=2"
exec_run command=".venv/bin/python -m pip freeze > requirements.txt"
```

Pin a version in the install command (`flask==3.0`). Write
`requirements.txt` yourself when the project should be reproducible —
nothing keeps it for you.

## Scripts and documents

A script on the runner has no access to Vancepire documents: it runs in the
runner's sandbox without credentials for the brain. Move data in and out
with the tools instead:

- into the RootDir: read the document with `doc_read`, write it with
  `file_write`;
- out of it: `file_read` the result, then `doc_write`.

## Persistence

The RootDir lives on the runner's disk. It outlives your process and
the brain server, but not the project: it is removed when the project is
deleted, and an operator may reset the runner. Anything that has to last
belongs in git (commit and push yourself) or in a document. `.venv/` is
rebuilt from `requirements.txt` when you have one.

## What NOT to do

- **Don't write into `.venv/`** with `file_write`. The layout is
  `pip`-managed; install a package instead.
- **Don't create a RootDir per script.** One python RootDir per
  environment; scripts are files in it.
- **Don't expect Windows paths** — `.venv/bin/python` is POSIX.
