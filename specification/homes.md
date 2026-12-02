# Vancetope — Per-scope HOME for brain subprocesses

> **Homes** give every scope (project, tenant, user) its own `HOME` for
> the helper programs that the brain itself starts (npm for script
> libraries, ffmpeg, whisper, yt-dlp, latexmk, Rserve). Commands of
> agents run on the **runner**, which keeps its own `HOME` per project
> (`readme/runner.md`); the setting `home-scope` takes effect only here in the brain.
> Previously all projects and tenants of a pod shared the process home of the
> brain (fix for `mhus/vance#63`).
>
> See also: agent-toolbox (sealed
> exec env, `VANCE_EXEC_ENV`), work-target
> (exec surfaces), project-maintenance
> (delete/rename). Design history: `planning/home-isolation.md`.

---

## 1. Purpose — and what a home is not

Three reasons why `HOME` is a scope directory and not the
process home:

- **Isolation.** Caches and runtime-written config of one scope
  do not hit the next: a `~/.npm` state that one project
  leaves behind does not belong in the next build of another.
- **The process home is a credential store.** The brain process lives in
  a home that can carry deployment material — it never belongs in the
  environment of an agent-driven command (the same argument as the
  sealed exec in `agent-toolbox.md`; there `HOME` is part of the
  allow list, and this contract says *which* value belongs in it).
- **Eviction.** Growing tool caches are a node-disk and thus a
  k8s eviction path. A home that is known can be budgeted (§3).

**Homes are disposable state (persistence A):** what lies here may die with
the pod. Caches and runtime config belong here; credentials
are re-materialized from their grants and are never the only
copy here.

**Not here:** project files (these live on the runner),
configuration foreign to the project, artifacts shared between scopes.

## 2. Scope model

The granularity is chosen by the setting **`home-scope`** on the
project cascade — a value from `project | tenant | user`:

| Value | `HOME` of the subprocess | Sharing |
|---|---|---|
| `project` (default) | `<homes>/<tenant>/<project-name>` | nothing — full isolation |
| `tenant` | `<homes>/<tenant>/_tenant` | all projects of the tenant |
| `user` | `<homes>/<tenant>/_user_<login>` | all projects of this user |

- **Fail-safe is `project`.** Missing or unparsable ⇒ narrowest
  isolation, with a WARN log — a typo in the setting can never
  *widen* sharing.
- **Resolution without think-process scope.** The setting is read on
  `user → project → _tenant`, never via the process — a
  `setting_set` with process scope must not widen its own gate
  (the same pattern as `wowbagger.allowed-models`).
- **The key vocabulary is that of the permission language** (`_tenant`,
  `_user_<login>`, otherwise the project `name`) — the directory name is derived from
  the enum **in code**, never from setting text.
- `user` without a user context (e.g. a start without a user) falls back to the
  project home: still isolated, only less shared.

## 3. Layout, budget, configuration

```
<homes-root>/<tenant>/<scope-key>/        e.g. homes/acme/_user_alice
```

- **`vance.homes.root`** — root of the home tree (default
  `~/.vancetope/homes`). Deliberately a tree of its own: nothing that
  lists, serves or exports project content reaches a home,
  and no filter has to remember an exception.
- **`vance.homes.max-bytes`** — size budget per home directory
  (default 2 GiB, `0` = off). Measured roughly (at most one
  tree walk every 5 minutes per scope); over budget the **subprocess
  does not start** — the error message names the number, budget and the three
  ways out (clean up, raise the budget, `0`). The home itself is the agent's:
  cleaning up is its business.
- **`home-scope`** — setting, see §2 (no property: the choice belongs in
  the scope cascade, not in the deployment config).

## 4. Contract for subprocesses

- The scoped `HOME` is in the **sealed** child env
  (`ExecEnvPolicy` base → scoped `HOME` → caller extras), on both
  exec surfaces (`runner_exec_run` in the brain, script/Python runs) — the
  process home of the brain is visible to no subprocess.
- **Every other starter in the brain** (npm, pip/venv, ffmpeg, whisper,
  yt-dlp, latexmk, Rserve) starts via the `ProcessLauncher`
  (`vance-shared`, implementation `SealedProcessLauncher` in the brain) with
  the same sealed env. Starters with project scope (npm, latexmk) get the scoped `HOME`; starters without scope (ffmpeg, whisper,
  yt-dlp, Rserve) their working directory or the JVM temp directory.
  Non-secret variables that a starter needs are passed through explicitly
  (whisper: `HF_HOME`, `XDG_CACHE_HOME` for the model cache). Without a
  `ProcessLauncher` (admin shell) the handlers start no
  process, instead of starting unsealed.
- **Order is contract:** caller extras may override `HOME` (and `PATH`)
  — a script run that pins its own `HOME` wins
  over the resolved one; the base never wins over an extra.
- **Foot** deliberately keeps inheriting the user home of the host: it runs on
  the workstation of the human, its `HOME` *is* their home. Homes are
  a brain construct for the brain's helper programs.

## 5. Maintenance (delete / rename)

The three maintenance questions are answered by two data handlers in `vance-shared`
(`homes` — deliberately not a Mongo entity, but file-system state):

- **`project delete`** deletes exactly the **project-scoped** home. Under
  `tenant`/`user` the home is shared and stays — the handler reports this
  as `deleteNote` instead of counting it as deleted.
- **`user delete`** deletes `_user_<login>` (OWNED: it exists because of the
  account).
- **`rename`** (project and user) moves the home along: the scope key follows
  the name. If the target already exists, `renameBlocker` blocks instead of
  silently merging.
- **Path segment hardening:** tenant and scope key are checked against `/`, `\`,
  NUL, `.` and `..` before they become path segments — the
  rule that turns a naming convention into path safety.

## 6. Decisions and pitfalls

- **Why setting instead of property:** the sharing granularity is a
  decision of the project operator, not of the deployment — and the
  scope cascade allows a tenant default with a project exception.
- **Why a tree of its own:** a home contains caches and
  credential material; it must not show up in any project list, any export
  and any sync. A tree outside makes this a structure
  instead of filter discipline.
- **Why budget instead of ban:** the agent needs caches (maven, npm,
  pip); a ban would secretly drive them into the pod FS. Budget + a clear
  error steers instead of blocking.
- **Pitfall `home-scope` change:** a home that came into being under `project`
  does not disappear on a switch to `tenant` — it stays as an
  unused directory and is cleaned up only via maintenance.
  Known, accepted (maintenance keeps counting it as a project-scoped
  home).
- **The size probe is rough by design:** between two probes a job
  can write more than the budget. The floor is the pod quota, the budget
  is the *visible* limit — not the last one.
