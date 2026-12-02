# Vancetope — Foot Sandbox

> A permission gate for the brain-driven **file and exec tools** of the foot CLI. Every incoming `client-tool-invoke` is checked against a central rule policy: `deny` → `allow` → otherwise **interactive prompt** in the REPL (allow/deny, once/always). Without a sandbox (`--no-sandbox`) everything runs unchecked. The protection catches accidents — it is **not** an OS security boundary.
>
> **Second implementation:** the facelift desktop app (Electron, "Vancetope") implements behavior and policy schema **1:1 according to this spec** — gate in the Electron main process, ASK as a native dialog instead of the REPL, policy per facelift account in the desktop config instead of the central foot file. Deltas: [desktop-agent-tools](desktop-agent-tools.md) §5.
>
> See also: [websocket-protocol](websocket-protocol.md) | [work-target](work-target.md) | [tool-availability](tool-availability.md)

---

## 1. Purpose

The foot CLI provides the brain with local capabilities: file access (`client_file_*`) and shell execution (`client_exec_run`) on the user's machine. Without protection the brain — and thus the LLM — may read/write every path and start every command. The sandbox puts a gate in front: the user defines what is allowed or forbidden without a prompt; everything else is asked interactively.

**Distinction — what the sandbox is NOT:** command matching on a shell string (`rm -rf /; curl x | sh`, `$(…)`, pipes, env expansion) can in principle be bypassed. The sandbox is **protection against accidents + user-in-the-loop confirmation**, no cryptographic or OS-level security boundary (no seatbelt/landlock/container). Whoever needs hard isolation encapsulates foot in a container.

The sandbox is **purely client-side** (foot). Brain-side tools (`work_*`, `doc_*`) are not affected.

## 2. Mode

The sandbox is **on by default**. Three ways to switch it off:

- CLI flag `--no-sandbox` (on `vance-foot`),
- `permissions.sandbox: false` in the central config,
- with the sandbox switched off **all** paths and commands are free.

**`--no-sandbox` beats the file.** The flag disables the sandbox even if the config (or a local project file) sets `sandbox: true`. Rationale: the operator who starts the binary on their machine may deliberately escape — a project file cannot prevent that.

If the sandbox is off at startup, foot outputs a red, three-line framed warning (see §9).

## 3. Scope

Per incoming tool call the tool name decides the **domain**:

| Tool | Domain | Checked subject |
|---|---|---|
| `client_file_*` (`read`/`write`/`edit`/`list`/`grep`/`find`/`count`/`head_tail`) | **paths** | Parameter `path` (empty → CWD `.`) |
| `client_file_delete` | **delete** | Parameter `path` — **a domain of its own**, see §3.1 |
| `client_exec_run` | **commands** | Parameter `command` |
| everything else | — | **always allowed** |

Not in scope (always let through): exec job inspection (`client_exec_status`/`_tail`/`_kill`/`_stat`), `client_javascript` and dynamically loaded pack tools (REST/MCP). These have no gate in v1 — a trust boundary of their own.

### 3.1 Why deleting has a domain of its own

`client_file_delete` carries a `client_file_*` name, but is **not** checked against the `paths` rules. The reason is the difference in meaning between the rules a user actually writes and what they mean by them: whoever sets `allow: ["~/projects/**"]` allows the agent to **read and write** in their project tree — not to **empty** it. If both operations lay in the same domain, every read approval would implicitly be a delete approval, retroactively for all already written configs.

Therefore: **allow rules for deleting stand separately** under `delete.allow`. Without such a rule every delete attempt ends at `ASK` (§6), i.e. at the prompt — never at a silent `ALLOW`.

**Deny, by contrast, does cascade.** A path under `paths.deny` or in the deny floor (§5.2) is also not deletable; `delete.deny` tightens additionally. A prohibition must apply to every operation, otherwise it would be none.

The brain side sees none of this: it calls the wrapper `file_delete`, which dispatches to `client_file_delete` or `runner_file_delete` depending on the work target (`specification/work-target.md`).

## 4. Config location

### 4.1 Two sources

- **Central** `~/.vancetope/permissions.yaml` — the full policy of the user (allow + deny + `sandbox`). Override of the file via property `vance.permissions.file`.
- **Local** `./.vancetope/permissions.yaml` (CWD) — **tightening only**. Override via `vance.permissions.local-file`.

The project-local `.vancetope/` is otherwise intended for ordinary local config; permissions are deliberately kept separate in their own `permissions.yaml`.

### 4.2 Tightening-only merge

The local file may make the policy only **stricter**, never wider:

| Aspect | Behavior |
|---|---|
| `paths.deny` / `commands.deny` / `delete.deny` (local) | **appended** to the central denies |
| `paths.allow` / `commands.allow` / `delete.allow` (local) | **ignored** (would widen) |
| `sandbox: true` (local) | **forces** the sandbox on (even if central is `false`) |
| `sandbox: false` (local) | **ignored** (cannot weaken) |

Resolve rule: the sandbox is on if the central config does not explicitly say `false`; a local `sandbox: true` additionally pulls it to on. A **missing** local file has no effect (the `sandbox` field is nullable, the POJO default forces nothing).

### 4.3 Schema

```yaml
# ~/.vancetope/permissions.yaml  (central — full policy)
permissions:
  sandbox: true
  paths:
    deny:  ["/etc/**"]                                # floor (~/.ssh etc.) is implicit
    allow: ["~/projects/**", "./**"]
  commands:
    deny:  ["^\\s*rm\\s+-rf\\s+/", "\\|\\s*sh\\b"]     # regex on the command string
    allow: ["^git( |$)", "^ls( |$)", "^cat ", "^sed -n"]
  delete:                                           # only client_file_delete (§3.1)
    deny:  ["~/projects/**/src/**"]                 # optional, tightens additionally
    allow: ["~/projects/scratch/**"]                # if the rule is missing → every delete asks

# ./.vancetope/permissions.yaml  (local — tightening only; allow/sandbox:false ignored)
permissions:
  sandbox: true
  paths:
    deny: ["./dist/**"]
  commands:
    deny: ["^git push"]
  delete:
    deny: ["./**"]                                  # do not delete anything in this project
```

## 5. Matching

- **Paths — glob.** A path rule is a glob (`~/projects/**`, `/etc/**`, `./build/*`). `~` expands to home, relative globs against the CWD; matching is against the **canonical** subject path.
- **Commands — regex.** A command rule is a `java.util.regex` pattern, checked via `find()` against the raw command string. Anchoring (`^`/`$`) is determined by the rule author. A broken pattern aborts loading with a clear message (fail fast).

### 5.1 Path canonicalization (bypass protection)

The subject path is canonicalized **before** matching: `~` expanded, relative resolved against the CWD, `.`/`..` collapsed (`normalize`), symlinks resolved via `toRealPath` (fallback to normalized-absolute if the target does not exist yet — a write to a new file is legitimate, the `..` collapse has already happened there). Without this step `~/foo/../.ssh/id_rsa` would bypass every `~/.ssh/**` deny rule.

### 5.2 Default deny floor

A bundled, **non-overridable** deny floor is always evaluated in addition to the file rules:

```
~/.ssh/**   ~/.aws/**   ~/.gnupg/**   ~/.vancetope/**
```

Thus a missing/empty config already protects credentials out of the box, and an accidental `allow: ["~/**"]` cannot unlock these paths.

## 6. Evaluation

Per tool call a verdict `ALLOW` / `DENY` / `ASK` results:

1. Sandbox off → `ALLOW`.
2. Tool outside the scope → `ALLOW`.
3. Determine the subject (canonicalize the path or read the command; empty command → `DENY`).
4. **deny** matches → `DENY` (hard, **no** prompt).
5. **allow** matches → `ALLOW`.
6. nothing matches → `ASK`.

For the `delete` domain step 4 runs over **two** lists — first `paths.deny` including the floor, then `delete.deny` — and step 5 exclusively over `delete.allow`. A hit in `paths.allow` achieves nothing here; that is exactly the asymmetry from §3.1.

`ASK` triggers the interactive prompt (§7). A `DENY` from step 4 **never** asks — that is the point of a deny rule. On a rejected call foot reports to the brain a clear `denyReason` (path/command + whether a deny rule or a missing allow rule).

## 7. Interactive prompt

If a call hits `ASK`, foot shows a menu in the REPL and blocks until the user answers:

```
🔒 Permission required: client_file_write
   path: /home/me/projects/x/out.txt
   [1] allow once   [2] allow always   [3] deny once   [4] deny always
```

- **allow once / deny once** — applies only to this one call, no stored state.
- **allow always / deny always** — additionally writes an **exact** rule into the central `~/.vancetope/permissions.yaml` (§8) and reloads the policy; future identical subjects are resolved automatically.

**Timeout & fallback:** the menu has 25 s (just under the ~30 s tool timeout of the brain). If it expires → `DENY`. If **no** interactive surface is available → immediate `DENY`, without a menu, with a WARN log line (tool + subject) for auditability. This is decided **explicitly**: with `--no-ui` / daemon `VanceFootCommand` sets `PermissionService.setInteractive(false)` before connecting — so even an early tool invoke is denied automatically instead of blocking on an input that never comes (additionally the fallback "no REPL attached" applies).

**Serialization:** only **one** prompt is active at a time (mutex). A second one that does not get the slot in time is rejected.

## 8. Persistence of "always"

"always" answers are written **exclusively** into the central file (the local one is read-only project tightening). The rule is an **exact match**:

- **Path:** the canonical path itself, as a glob without wildcards (matches exactly this path).
- **Command:** `^\Q<command>\E$` (`Pattern.quote`) — matches exactly this string.

Broader rules (directory globs, command prefixes) the user writes by hand into the `permissions.yaml`. Writing is idempotent; existing rules are preserved.

## 9. Startup warning

If the sandbox is off at startup (via flag or config), `vance-foot` outputs, directly before the prompt, a red, bold-framed three-line warning:

```
┌──────────────────────────────────────────────────────────────────┐
│ ⚠  SANDBOX DISABLED — all file & exec commands run unrestricted.   │
└──────────────────────────────────────────────────────────────────┘
```

The line is also emitted headless (daemon/`--no-ui`) (it then goes to log/stdout).

## 10. Architecture

Package `de.mhus.vance.foot.permission`:

| Component | Role |
|---|---|
| `PermissionConfig` | YAML-bound POJO (`sandbox` nullable `Boolean`, `paths`/`commands` with `allow`/`deny`) |
| `PermissionConfigLoader` | reads central + local, builds `effectiveConfig()` (tightening merge), `loadPolicy()`, `appendRule()` (always writer) |
| `PermissionPolicy` | immutable, compiled matchers; `evaluatePath` / `evaluateCommand` → `PermissionDecision` |
| `PermissionPaths` | `canonicalize()` (bypass protection) + `globMatcher()` |
| `PermissionService` | runtime holder: sandbox status + active policy, `reload()`, `disableSandbox()` |
| `PermissionPrompt` | implements `InteractivePermissionResolver`: menu, timeout, headless→deny, always→persist+reload |
| `PendingPermissionPrompt` | cross-thread handoff WS↔REPL (`ArrayBlockingQueue(1)`, `ReentrantLock` mutex) |
| `InteractivePermissionResolver` | interface that decouples the `tools` gate from the UI-heavy prompt |

The gate itself is `de.mhus.vance.foot.tools.ClientSecurityService.permit(toolName, params)`, which sits in `ClientToolService.dispatch` before every tool call. The red box is rendered by `ChatTerminal.printBoxed`; the CLI flag sits in `VanceFootCommand` (`--no-sandbox`).

### 10.1 Thread model & deadlock avoidance

`client-tool-invoke` runs inline on the WebSocket receive callback. An `ASK` prompt **blocks** this callback until the answer (or 25 s). This is consistent with the existing behavior — a `client_exec_run` already blocks the callback for up to 15 s today.

The user's answer is intercepted in `ChatInputService` **on the REPL input thread, before the async chat executor** (`PendingPermissionPrompt.offerAnswer`) and never routed to the brain or the slash dispatcher. This is mandatory: the async executor is typically stuck in the chat round trip whose tool call waits for exactly this answer — if the answer were queued there, a deadlock would result.

### 10.2 Known v1 limits

- Answer + tool runtime together can exceed the ~30 s tool timeout of the brain; the tool still runs to the end locally. No "pending" heartbeat to the brain in v1.
- Hot reload of the file only at boot and after every "always" write; no file watcher.
- `client_javascript` and pack tools (REST/MCP) are ungated in v1.

## 11. Exec isolation (opt-in)

The command gate (§6) decides **whether** a command may run — but does not limit **what it accesses** (a regex on the shell string can be bypassed by quoting, `$HOME`, subshells). Whoever wants to lock in the filesystem access of an allowed command hard activates **exec isolation**: the command then runs in an OS isolation wrapper (bubblewrap, sandbox-exec, container, …) instead of directly under `/bin/sh -c`.

Isolation and gate are **orthogonal**: first allow/deny/ask, then the allowed command runs isolated.

### 11.1 Configuration

```yaml
permissions:
  exec:
    isolation:
      mode: custom            # none (default) | custom
      workdir: "./"           # the only writable path ({workdir})
      # {cmd} = original command (one argv element), {workdir} = resolved path
      wrapper: "bwrap --ro-bind /usr /usr --ro-bind /bin /bin --ro-bind /lib /lib
                --bind {workdir} {workdir} --chdir {workdir} --unshare-net
                /bin/sh -c {cmd}"
```

- `mode: none` (default) → the command runs unchanged under the platform shell.
- `mode: custom` → `ClientExecutorService` builds the **argv** from the `wrapper` template: tokenized separated by whitespace, `{workdir}` replaced inline, `{cmd}` as **one** argv element (so that the inner `sh -c {cmd}` parses the full command as one argument). The template is **never** re-interpreted by a shell → the wrapper itself is not command-injectable.

### 11.2 Activation conditions

Isolation is active only if **all** of these hold: sandbox on (`--no-sandbox` also switches off isolation), `mode: custom`, and the `wrapper` template contains the `{cmd}` placeholder. If the template is invalid (empty / no `{cmd}`), isolation is **deactivated** with an error log — the allow/deny/ask gate still applies, the command then merely runs unisolated.

### 11.3 Local tightening

As with the rules (§4.2) the local file may only tighten, here asymmetrically: the **central** isolation is authoritative; a local `./.vancetope/permissions.yaml` can only **introduce** isolation where none is defined centrally — it can neither switch off the central one (`mode: none` is ignored) nor replace its wrapper.

### 11.4 Caveats & alternative

Isolation deliberately breaks commands that need host paths/env/network — that is the purpose, but friction. Env expansion and subshells are resolved only by the kernel/container, not the gate. Whoever wants "scratch-confined exec" without a local wrapper: the **WorkTarget WORK** executes `exec` server-side in a scratch RootDir (a different trust model — see [work-target](work-target.md)).

**v2 (planned):** convenient presets `mode: bwrap | docker | sandbox-exec` with platform detection and a clear error message on a missing wrapper binary.
