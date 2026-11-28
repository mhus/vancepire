---
triggers: work target, work_target, where do files go, client vs runner, switch backend, foot vs runner, daemon, dispatch
summary: How file_*/exec_* dispatch via the per-process WorkTarget — when to leave it alone and when to switch.
---

# WorkTarget — where your file_* and exec_* calls land

The generic `file_*` / `exec_*` tools don't know any filesystem
paths or hosts directly. They dispatch to one of three backends
based on the active **WorkTarget** of your process:

| `kind`  | Backend                            | When |
|---------|------------------------------------|------|
| CLIENT  | the user's local host via the session-bound Foot CLI | a `vancepire` client is connected and the user wants you to touch their files |
| DAEMON  | a named `profile=daemon` Foot in the project | a long-lived worker host (build box, CI runner) the project registered under a name |
| RUNNER  | the project's runner — a separate, isolated process with its own RootDirs | ephemeral scratch — build outputs, generated artefacts, isolated experiments; `manual_read('runner')` says what it offers |

## You almost never need to switch

The recipe / profile set the target at spawn time. For `coding`:

- Default-profile (web / API) → RUNNER with a process-temp RootDir.
- `foot` profile → CLIENT (the user's `vancepire --workdir` directory).

Once set, the target stays for the whole session. **Just call
`file_read`, `file_edit`, `exec_run`** — the dispatcher picks the
right side. You do not need to inspect or switch the target on
every turn.

## When you DO need to switch

Rare. Real cases:

- The user is on Foot (you're editing their code) but you need a
  throwaway sandbox for a destructive experiment that shouldn't
  touch their files. Switch to RUNNER temporarily, run the experiment,
  switch back to CLIENT.
- You spawned a sub-step that built artefacts into a RootDir on the runner,
  and now you want to read them back without disturbing
  the user's local tree.

For those cases the single `targetName` param is kind-dependent —
the RootDir name for RUNNER, the daemon name for DAEMON, ignored for
CLIENT:

```
work_target_set(kind="RUNNER", targetName="experiment-42")
```

or back:

```
work_target_set(kind="CLIENT")
```

To run against a named project daemon:

```
work_target_set(kind="DAEMON", targetName="build-box")
```

`work_target_set` is not in your primary manifest — call
`tool_list` or `tool_description` first if you need its exact schema.
`work_target_get` lists which daemons are currently online in the
project (plus whether a runner serves the project and Foot connectivity).

## When a call fails because the target is wrong

The dispatcher tells you:

- `WorkTarget is CLIENT but no Foot client is bound to this
  session …` — the user disconnected Foot mid-task. Either ask
  them to reconnect, or `work_target_set(kind="RUNNER")` to keep
  working on the runner.
- `daemon '<name>' is offline …` — the target DAEMON isn't
  connected. Check `work_target_get` for the live daemon names,
  switch to one that's online, or fall back to RUNNER.

## What "CWD" means per target

- **CLIENT**: Foot's `--workdir` is the cwd. Paths you pass to
  `file_*` are resolved against it. Don't pass absolute paths
  outside that directory — Foot rejects them.
- **RUNNER**: the active RootDir is the cwd. Default = process-temp
  (lazy-created on first call, scrubbed at process close).
- **DAEMON**: the daemon Foot's own `--workdir` is the cwd — same
  rules as CLIENT, just a different (named, long-lived) host.

## What you should NOT do

- Don't call `client_file_*` / `runner_file_*` / `client_exec_*` /
  `runner_exec_*` directly. They exist for the dispatcher; calling
  them bypasses the target abstraction and breaks portability
  across profiles. Use `file_*` / `exec_*`.
- Don't ping `work_target_get` every turn just to be safe — the
  target is stable, the manifest signals which side via the
  recipe's promptPrefix, and a needless tool call wastes a
  round-trip.
