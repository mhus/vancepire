# Agent Toolbox — baked vs. self-installed

> **State in Vancepire:** The repository builds no brain image and no deployment. Commands run on the runner
> (`server/vancepire-runner/Dockerfile`); what is written here about the "brain container" and pods describes Vancetope.

> The toolchain of the brain container has two layers: a small, deterministic base set **in the image** (`gh`, installer set, JDK 25 via GraalVM base) and everything else as **runtime self-supply by the agent** — user space, without root, to `/app/data/tools`, put on `PATH` at boot via `env.sh`. The `VANCE_EXEC_ENV` marker tells the agent which execution context applies (container vs. workstation); this document is the design reference, the LLM-facing pattern (commands, rules) is in the manual `self-installed-tools` (`_vance/manuals/`).

## 1. Two layers of the toolchain

| Layer | Content | Who decides |
|----------|--------|-----------------|
| **Image** | `gh`, installer set (`curl`, `git`, `unzip`, `tar`, `zip`), JDK 25 (GraalVM, including `javac`), Node 20 + npm, Python 3.12 + pip | Operator, via Dockerfile change + redeploy |
| **Runtime** | JVM toolchains (Maven, Gradle, further Java versions), static single binaries | the agent, on demand, in the running pod |

The boundary is deliberately drawn like this:

- **`gh` is baked**, because it has to be there from the first round — it is the standard interface to GitHub (issues, PRs, releases, clone credentials via `gh auth setup-git`) and thus often exactly the tool needed *before* the first self-installation.
- **JDK/Maven are not baked.** The GraalVM base is already the **current LTS** (JDK 25) as a full JDK — `javac` included; "install the current LTS JDK" is covered by the base. Maven & co. are tall, moving masses on the wire (cf. the layer discipline in the Dockerfile: "One RUN per concern, ordered most-stable-first"), but have low installation costs in user space — they belong in the runtime layer.
- **The installer set is baked** (`curl`, `git`, `unzip`, `tar`, `zip`), so that self-supply never fails for lack of tools. The agent installs the *tools*, not the *installers*.

**Two image variants** (one Dockerfile, `ARG VARIANT`, stages `base` → `tools-solo` | `tools-cloud` → app):

| Image | Content | RootDirs |
|---|---|---|
| `vancetope-brain` (`solo`) | everything above, plus ffmpeg, faster-whisper, yt-dlp | `local` |
| `vancetope-brain-cloud` (`cloud`) | JDK, Node 20 + npm (script libraries), Python 3.12 + `pymongo` (only for addon staging in the entrypoint), `curl`, `unzip`, bubblewrap — **no** `gh`/`git`/`zip`, no ffmpeg/whisper/yt-dlp (`tar` comes with the base image) | `off` (image default) |

In the cloud brain there are no exec jobs, hence no self-supply by the agent either; this document describes the solo image. The heavy programs move into the runner there (`planning/multi-tenant-isolation.md` E9, O12). What the image actually carries is derived by the brain itself at startup (`PodCapabilities`, one probe run per program) — not from configuration.

## 2. Execution contexts and the marker

`exec_run` runs in fundamentally different places depending on the constellation — a manual that describes only one of them would be **wrong** on the others, not merely useless:

| Context | Where `exec_run` runs | Marker |
|---|---|---|
| **A. Deployed brain, RUNNER target** | in the container | `VANCE_EXEC_ENV=container` |
| **B. Local dev brain (IDE, MacBook)** | on the developer's workstation | unset |
| **C. Deployed brain, CLIENT target** | on the user's machine via foot (`client_exec_run`) | unset |

**The marker:** `ENV VANCE_EXEC_ENV=container` in the brain Dockerfile. It is a deliberate first-class signal instead of a path heuristic: set = commands run in the image, unset = workstation. **One value suffices** for docker-compose as well as k8s, because the manual formulates persistence against the **pod lifetime**, not against concrete volume mounts — if the deployment later gives persistent storage under `/app/data`, the formulation stays correct unchanged, only the repetition frequency of the installations drops.

**Sealed-exec contract:** the marker is in the INHERITABLE base of the `ExecEnvPolicy` (sealed by default, issue #62) — `exec_run` children thus always see it, otherwise the container would be indistinguishable from a workstation for the manual. The toolchain variables of the `env.sh` hook (`SDKMAN_DIR`, `SDKMAN_CANDIDATES_DIR`, `JAVA_HOME`, `MAVEN_OPTS`, `GRADLE_USER_HOME`, `PIP_CACHE_DIR`, possibly `GH_TOKEN`) are deliberately **not** a base default, but lie as `VANCE_EXEC_ENV_ALLOW` (=`vance.exec.env.allow`) in the brain Dockerfile next to the marker — everything else, above all the credentials of the deployment env, is withheld from the subprocesses.

Contexts B and C share the workstation branch of the manual (brew/apt, ask first, no `/app/data`). The difference: in C the foot sandbox already stands as a **mechanism gate** (deny→allow→ask, default deny — see foot-sandbox.md) in front of every installation; in B there is no gate, there the prompt discipline ("ask first") alone carries the same load.

## 3. The tool location and its lifetime

The container mounts `/app/data` and `/app/logs`; in the k8s deployment (the test server) both are **`emptyDir`**. From that follows the contract:

- `/app/data/tools` is the agent-writable tool location **for the lifetime of the pod**: it survives container restarts in the same pod, **every rollout wipes it**. Self-installations are thus **cache, not possession** — repeatable via a pinned command sequence that the manual itself provides. The manual (in `vance-defaults`, in every tenant) *is* the persistence layer for the install knowledge.
- **`HOME` (`/app`) is more strictly forbidden than the tools directory:** pod FS dies even on container restart and additionally counts against the node ephemeral quota — a full node disk is a k8s **eviction** path. Caches should therefore be actively steered to `/app/data` (`MAVEN_OPTS=-Dmaven.repo.local=…`, `PIP_CACHE_DIR=…`), not to `~/.m2` and the like.
- **RootDirs are not a tool location** — not because of ephemerality, but because they are project-scoped and disappear with the project: a 300 MB JDK in the RootDir eats project space and goes with the project. (On the runner, RootDirs lie under `/app/data/workspaces`, in the same volume as `/app/data/tools` — checkouts/venvs/node_modules and tools share one declared budget.)
- **Per pod, not per tenant:** `/app/data` is per pod. A second pod installs its own copy on first need; accounted-for duplication, synchronization as an alternative would be more expensive.
- **Access only via `exec_run`:** the `runner_file_*` tools are confined to the RootDir and deliberately do not reach `/app/data`. The exec isolation feature (work-target.md §8, bubblewrap) switches off the install paths along with it when activated.

## 4. The `env.sh` mechanics

`/app/data/tools/env.sh` is an agent-written file with `export` lines (`PATH`, `JAVA_HOME`, `MAVEN_OPTS`, possibly `GH_TOKEN`). The entrypoint (phase 2b) sources it **before** the JVM start:

- The exports land in the process environment of the JVM and thus in every `runner_exec_run` child process — an installed tool is on `PATH` pod-wide after the **next container restart**, without per-call PATH handiwork.
- **Syntax guard:** the entrypoint checks the file with `sh -n` before sourcing it. A broken `env.sh` must not cost the brain boot — it is skipped with a warning; the consequence is that all self-installations vanish from PATH until someone repairs the file. The manual discipline "append-only, one line per tool" is exactly the antidote.
- Until the restart the agent sets `PATH` in the call itself (`exec_run` allows full shell syntax, but deliberately has no env parameter).
- A new pod starts with an empty tools directory: no `env.sh` inlining promises something there that is no longer there.

## 5. Duties of the agent

The rules are recorded LLM-facing in the manual `self-installed-tools`; the design rationale here:

| Rule | Why |
|-------|-------|
| Pin versions, never `latest` | Reproducibility; otherwise every model silently downloads something different |
| No parallel installations | sdkman is not concurrency-safe |
| Clean up old versions, steer caches | The volume is a budget, shared with the RootDirs and exec logs; node eviction is a hard kill path |
| `gh` token per call, do not persist | `env.sh` lies in plain text on the volume; persistent tokens only at the explicit wish of the user |
| Touch only `/app/data/tools` | "Cleanup" beyond one's own directory hits project data |
| On the workstation: ask first | No gate in front of an installation on a human's machine (context B); in C the foot sandbox applies |

## 7. Limits & rejected alternatives

- **No Homebrew (in the container):** the default prefix needs root, a custom prefix is unsupported, it would need a build toolchain that the slim image does not have, ~1 GB of mass. sdkman + static binaries cover the same need with two curl calls. On the workstation brew is of course the means of choice — the marker decides.
- **No sdkman template in the image:** everything under `/app/data` is covered by the volume mount — a baked copy would be invisible. The bootstrap installer (`get.sdkman.io`) is the one deliberately accepted runtime download; after that sdkman installs itself.
- **No PVC instead of emptyDir (as of today):** would have brought node pinning, storage class discussion and ReadWriteOnce edges, and given a brain-side persistence promise that no longer exists. The upgrade path stays open: the contract "tools under `/app/data/tools`, formulation against the pod lifetime" survives a later PVC swap unchanged.
- **No second marker value for k8s:** the agent behavior does not differ, only the expectation — and that is already formulated defensively.
- **Supply-chain residual risk:** runtime self-supply means that the LLM downloads binaries from the net and executes them. Mitigation: pinned releases as a manual duty, unprivileged user without root, container boundary, opt-in bubblewrap isolation. A deterministic overall image would be available only at the loss of self-supply.
- **Image changes remain the exception:** every baked addition costs a redeploy of all pods. The threshold for baking in is: "needed from the first round" (gh) or "otherwise no self-supply works at all" (installer set).

## 8. References

- Manual: `vance-brain/src/main/resources/vance-defaults/_vance/manuals/self-installed-tools.md`
- Implementation of the runner image: `server/vancepire-runner/Dockerfile`
- Execution locations: work-target.md (CLIENT/RUNNER/DAEMON, §8 isolation) · foot gate: foot-sandbox.md · runner: `readme/runner.md`
