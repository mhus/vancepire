# Desktop Agent Tools

> **Status: implemented (stages 1+2, 2026-10-09).** `client_file_*` and
> `client_exec_*` in the facelift desktop app (Electron, "Vancetope") — the
> agent works on the user machine as on the foot CLI, with a permission gate.
> Planning history and rejected alternatives:
> `planning/archive/desktop-agent-tools.md`. Feature description (files, tests,
> operation): `readme/desktop-agent-tools.md`.

## 1. Purpose and delineation

The desktop app loads the same deployed web UI as the browser, but as a
native program has access to the machine. The web UI detects the
Electron bridge and registers the file/exec families under its session —
the **execution including the permission gate runs in the Electron main process**.

- **No OS security boundary** — the same delineation as
  [foot-sandbox](foot-sandbox.md) §1: the gate catches slips and enforces
  user-in-the-loop confirmation; it is not a seatbelt.
- **Not a mobile feature** — iPad/iPhone/Android do not get the bridge,
  `window.vanceDesktopTools` does not exist there.
- **No second sandbox model** — behavior and policy schema are 1:1
  foot-sandbox; new are the **place** (Electron main), the **storage** (per account,
  §5) and the **transport** (bridge/IPC).

## 2. Architecture

```
vance-face (deployed web UI, per-account WebView)
  DesktopAgentToolService
    • registers client_file_* / client_exec_* specs only if
      'vanceDesktopTools' in window (capability gate)
      AND locally approved (approval gate, §6)
    • handler = thin forwarder to the bridge
        │ contextBridge (preload-tools.ts, per-account WebView, sandboxed)
        ▼  window.vanceDesktopTools.invoke(op, params)
  ┌────────────────────────────────────────────────────────────┐
  │ Electron main process          — trusted boundary           │
  │  • DesktopToolsService: ops (fs/child_process), job model  │
  │  • PermissionPolicy + PermissionGate: ALLOW/DENY/ASK,      │
  │    per-account permissions.yaml                            │
  │  • ASK → native dialog (25 s timeout → DENY)               │
  │  • Workdir per account (CWD for relative paths)            │
  └────────────────────────────────────────────────────────────┘
```

| Layer | Place | Responsibility |
|---|---|---|
| Tool specification + LLM visibility | `vance-face` (`platform/desktopAgentTools.ts`) | `ToolSpec`s with **parity to foot**; registration via the existing `client-tool-register` |
| Bridge | `facelift-desktop` `preload-tools.ts` | Thin, immutable contract: `invoke(op, params)` → IPC. No policy logic in the renderer |
| Execution | `facelift-desktop` `src/tools/` | Op implementation, exec job model |
| Gate | `facelift-desktop` `src/tools/` | Verdict + ask dialog + policy persistence — **exclusively here** |

**The renderer never decides.** The account WebView loads remote content;
everything running there counts as potentially compromisable. The renderer can
only *request* (`invoke`), the verdict falls to the main. The ask dialog is a
native `dialog.showMessageBox` — no HTML overlay. The policy is not even
readable in the renderer.

## 3. Connection profile `desktop`

The desktop app is a third client type: web UI surface, local
capabilities. Canonical constant `Profiles.DESKTOP = "desktop"` in
`vance-api` (`de.mhus.vance.api.ws.Profiles`). The wire default stays `web`.

- The web UI sets `?profile=desktop` **only if the bridge exists** —
  a browser tab stays `web`, even with a forged UA
  (`isFaceliftDesktop()` is UI cosmetics, not a capability;
  [vance-facelift](vance-facelift.md) §5).
- **Session binding applies unchanged** ([client-protocol-extensibility
  §2.1a](client-protocol-extensibility.md)): desktop sessions carry
  `profile=desktop` firmly; cross-profile resume → `409 Profile Mismatch`.
  Intended — recipes resolve tool sets and prompt appendices per profile.
- Recipes that want to arm local tools carry a
  `profiles.desktop` block ([recipes](recipes.md) §6a); `profiles.default`
  continues to apply as the catch-all.

## 4. Bridge contract

The preload (`facelift-desktop/src/preload-tools.ts`) is injected **per
account WebView** and exposes via `contextBridge`:

```ts
interface VanceDesktopTools {
  version: string;
  getContext(): { os: string; arch: string; shell: string;
                  cwd: string; sandboxEnabled: boolean; timezone: string };
  invoke(op: string, params: Record<string, unknown>): Promise<
    | { ok: true; result: Record<string, unknown> }
    | { ok: false; error: string; denyReason?: string }>;
  /** Read-only view of the per-account approval (§6) — read at bind. */
  toolsEnabled: { get(): Promise<boolean> };
}
```

- Registration rides on `client-tool-register` with `source: "desktop"` — the account WebView registers its agent tools and the web UI its UI-state tools (`source: "chat"`) over the same socket; on the server a registration replaces only the declared `source` groups ([websocket-protocol](websocket-protocol.md) §Client-Tool-Register).
- **Tool packs:** the bridge extends the namespace by `pack_invoke`
  with `{pack, tool, args}` (closed op grammar — pack names
  never become part of the op syntax) and `packs.list()` → `{tools, errors}` — the
  materialized pack tools **plus the failed packs with an error**
  (a failed server must be visible, not silently absent;
  §12).
- **IPC** `desktop-tools:invoke` (channel `desktop-tools:tools-enabled:get`
  for the approval); handlers in the main resolve the account WebView via its
  `webContents.id` — the WebView instance is the isolation boundary (§8).
- `op` is a closed namespace; unknown ops → error, no
  fallthrough. The contract is thin: new tool parameters flow through as
  `params` without the bridge code changing.
- **Sandboxed preloads are self-contained:** they may only
  require `electron`; IPC channel literals stand inline in the preload, not in a
  shared module (crash risk, see readme).

### 4.1 Ops and foot parity

| Op | Tool name (wire) |
|---|---|
| `file.read` / `file.write` / `file.edit` / `file.list` / `file.grep` / `file.find` / `file.count` / `file.head_tail` | `client_file_*` |
| `file.delete` | `client_file_delete` (own gate domain, foot-sandbox §3.1) |
| `exec.run` / `exec.status` / `exec.tail` / `exec.kill` / `exec.stat` | `client_exec_*` (job model) |

**Parity is the contract:** name, `paramsSchema`, response form and
error picture (incl. `denyReason`) correspond to the foot CLI; deviations are
a spec bug. `ToolSpec.allowedProfiles` is `["desktop"]`. The brain
dispatches via the generic `file_*`/`exec_*` wrappers
([work-target](work-target.md)) to the `client_*` names — whether behind it there is a
foot or the desktop app does not matter to the dispatcher.

### 4.2 Exec job model

On the brain side `client-tool-invoke` blocks at most 30 s. Therefore the
same form applies as in the foot: `exec.run` starts the process and returns
immediately with a `jobId`; `status`/`tail`/`kill`/`stat` address
the job. Jobs live per account in the main process; app end kills running
jobs (`will-quit` → `killAll` — no shell orphans).

## 5. Sandbox & permissions

**Behavior spec: [foot-sandbox](foot-sandbox.md), in full.** Matching
(glob for paths, regex for commands), path canonicalization with symlink and
`..` resolution, default-deny floor (`~/.ssh|aws|gnupg|vancetope`), delete
as its own domain, exact "always" rules — identical. Deltas:

| Aspect | Foot CLI | Desktop app |
|---|---|---|
| Policy file | `~/.vancetope/permissions.yaml` (one per machine) | **per account**: `<userData>/tools/<accountId>/permissions.yaml` — schema identical, storage not shared |
| CWD for relative paths/globs | `--workdir` | workdir of the account (§9) |
| `ASK` surface | REPL menu, 25 s | native Electron dialog, 25 s, timeout → `DENY`; not displayable → immediately `DENY`; one prompt at a time (mutex) |
| "always" | writes rule + reload | identical — into the per-account file of the asking account |
| Rule management | file by hand | **in the account management** (shell): rule list with revocation per rule, add a rule (glob/regex), reset to the empty policy (§5.1) |
| Switching off | `--no-sandbox` | UI switch in the account management (§5.1), two-click confirmation + warning banner; `sandbox: false` still possible directly in the config file |

### 5.1 Rule management in the shell (implemented)

The account management (edit-account view, desktop-gated) shows the policy
of the account in a structured way (paths/commands/delete × allow/deny), allows
**revoking individual rules** (incl. "allow always") via `desktop-shell:policy:*`
and **resetting** to the empty policy (everything asks again). The
default-deny floor is visible read-only, not removable. Channels are
shell-only — the account WebView never reaches the policy management.

**Master switch:** "Disable sandbox" per account in the same section —
the first click arms (auto-disarm after 5 s), the second confirms; off =
the gate lets everything through without asking, **including the deny floor**
(foot-sandbox §2). While it is switched off a red warning banner stays
visible; the client context reports `sandboxEnabled: false` so that the
environment block of the agent stays honest.

**Confinement** (`confineToWorkdir`, default off): paths outside the
account workdir are set to **DENY** instead of ASK — the workdir becomes the
visible boundary of the agent. Explicit rules also win outside
(deny stays deny, an explicit allow applies), commands are not
confinement-capable (their rules are separate anyway), the delete domain
follows the confinement. The check is a canonical prefix comparison
(realpath form of the workdir) in the policy evaluation; a switch in the
account management (`desktop-shell:confine:*`).

**Why per account instead of the central foot file:** one facelift account
can have a different trust level than the next (foreign tenant vs.
one's own), and relative globs (`./**`) resolve against the per-account workdir
— in a shared file the same rules would mean something different per account. The foot file stays untouched.

The ask dialog names tool, subject (path/command) and account — the
user sees *whose* session asks (v1 shows the account ID as a label).

## 6. Approval + shell button

The function is **off by default** (fail-safe), approved per account.
Two gates, both must be green, otherwise the families are not
registered:

1. **Capability gate** — `'vanceDesktopTools' in window`.
2. **Approval gate** — local in the desktop app, per account.

**Storage: client, not brain setting.** The capability exists
exclusively on this machine — the server could not enforce a setting,
it would see only what the client registers. The approval is
the same category as sandbox policy and workdir: a **property of the
client per account** (a facelift account = a brain login, so the same
granularity as a per-user setting, only decided locally and locally
enforceable; it does not travel to other machines). Storage:
`<userData>/tools/tools-config.json`, keyed by `accountId`, fields
`toolsEnabled` (default `false`) and `workdir`.

The approval is read at **session bind/WS open** (the moment at which
`client-tool-register` goes) — a toggle takes effect from the next binding. The
approval only releases the registration; what the agent may do in the individual case
is still decided solely by the gate (§5).

### 6.1 Button in the shell renderer (dual-function)

The switch sits in the **shell topbar** (facelift-bridge, next to home),
not in the hosted web UI. Rationale: **ownership follows enforcement**
— the approval switches a main-process capability, its switch belongs in
the client UI; constant visibility on every route; mobile never renders it
(`isDesktop()`-gated).

- **Background color = state:** blue = on, gray = off. A click toggles the
  approval of the **active account** — write path **only** via the
  shell preload API (`faceliftDesktop.toolsEnabledGet/Set({accountId})` on
  the `desktop-shell:*` channels). The account WebView bridge is
  **read-only** (`toolsEnabled.get()`): remote content can
  honor the approval, never flip it.
- **Icon color = activity:** the main counts in-flight invokes per account
  and pushes 0↔n transitions as a `desktop-shell:activity` event
  (`{accountId, active}`) to the shell. Idle: white (on) or gray (off);
  active: **red + pulsing**, tooltip "Agent is working on your machine…".
- **No kill switch in v1** — a running turn ends normally; stopping via
  the existing stop/force-stop surface (session-lifecycle).

**Web UI consequence:** the web UI (`vance-face`) has **no** switch and
no activity display. The `DesktopAgentToolService` stays — it asks for the
approval via the bridge and decides the registration at bind.

## 7. Client context via query parameter

Browser WS cannot send custom headers; the desktop app delivers the
`ClientContext` (os/arch/shell/cwd/sandboxEnabled/timezone, values from
`getContext()`) as **query parameter `clientContext`** on the WS URL:
`?profile=desktop&clientContext=<urlencoded JSON>`. The server parses it
generically like the foot header (`handshake-final`; missing/broken → ignored,
never breaks). Spoofable and harmless: the context carries no authority — whoever
forges `windows` only sabotages themselves. The header stays in parallel
(foot changes nothing); details
[websocket-protocol](websocket-protocol.md) §Handshake.

## 8. Isolation (multi-account)

1. **Bridge instance per account WebView** — the main knows the origin
   of every `invoke`; account A can never trigger on behalf of B.
2. **Client config per account** — policy incl. `sandbox` flag and approval
   per account; one account can switch the tools off without touching
   others.
3. **Workdir per account** as CWD — relative paths/globs of one account
   never resolve in the tree of another.
4. **The ask dialog names the account** — the approval belongs to the asking
   account, not "the app".

No process-level isolation in v1: all ops run in the main process under
the user identity, identical to the foot. The boundary is the policy.

**Storage semantics of the face in the app:** the account WebView is the
"tab" — it dies with the app, the persistent partition (localStorage)
survives. What lies in `sessionStorage` in the browser (per tab) loses
every app restart in the app, while localStorage lives on — the
reverse asymmetry to the browser tab, which lives for days or is restored together with
sessionStorage. The face therefore chooses the carrier
by bridge presence (`getDesktopTools()`): the
project memory (`lastProject`) lies in localStorage in the app
(one WebView per account = exactly one "tab"; restart loss would be the
only thing the app forgets). Deliberately NOT moved: age keys
(`ageKeyStore` — die with the WebView, that is the
security design) and purely cosmetic states (panel tab,
view/edit reset on restart is safe by default).

## 9. Workdir

One workdir per account, persisted in the desktop config, default `~`
(deliberately broad — the gate catches). Relative path parameters and relative
policy globs resolve against it. **No per-project workdir in v1** — one
account, one workdir, as foot has one JVM, one workdir.

**Configuration in the account management** (shell, edit-account view):
display of the current workdir + native directory dialog ("Choose…",
`workdirPick`/`workdirSet` via the shell preload bridge on
`desktop-shell:workdir:*`) + confinement switch (§5.1). The main validates (non-empty absolute path);
changes take effect with the **next invoke** (the config is read per
operation), the `clientContext.cwd` with the **next bind**. The
account WebView never reaches the configuration — the same trust boundary as
for the approval (§6).

## 10. Threat model (short version)

| Risk | Countermeasure |
|---|---|
| Compromised face deployment (main threat) | Default-off approval, capability gate, main gate, default-deny floor, ASK with account context |
| XSS in the renderer | The renderer only requests, never decides (§2); dialog native |
| Clipboard reading by remote content (`clipboard-read` is granted to the WebView without a prompt — SheetView paste needs it; copy buttons need `clipboard-sanitized-write`) | deliberate trade-off: a compromised face deployment could read the clipboard; an OS prompt does not exist in Electron for that. Delineation: the grant applies to exactly the two clipboard permissions, everything else stays deny-by-default |
| UA/profile/context spoofing | Without a bridge no tool, without a gate no exec; a false context sabotages the spoofer |
| Too broad a policy (`allow: ["~/**"]`) | User decision as with foot; default-deny floor |
| Version skew face ↔ app | Contract = op names + params; parity obligation (§4.1) |
| App end in the middle of an exec job | `will-quit` kills jobs (§4.2) |

## 11. Deliberate v1 gaps

- **No `EXEC_FINISHED` push** — there is no client→brain push channel for
  job ends; the agent polls `exec.status` (ending a running turn
  is thereby possible, just not event-driven).
- **The ask dialog shows the account ID** as a label, not the display name.

## 12. Tool packs (MCP pass-through)

> Implemented: stage 1 (stdio), 2026-10-09. Planning history:
> `planning/archive/desktop-tool-packs.md` — there also the expansion stages
> (HTTP transport, REST packs, management UI, foot migration to the
> shared file).

The desktop app is a **second pack host** next to the foot: it starts
MCP servers locally and passes their tools through as client tools — the same
machine role as the foot (foot-tool-packs.md), the same
user contracts, a different format (one `mcp.json` instead of single pack files)
and a different runtime (TypeScript client `@modelcontextprotocol/sdk`).

**Configuration — one file, all clients (tiered):**

| Level | File | Trust |
|---|---|---|
| global | `~/.vancetope/mcp.json` | the user's own file — never asks |
| project | `<workdir>/.vancetope/mcp.json` | comes with the workdir (repo!) — **trust dialog**: once / always for this workdir / no; 25 s timeout = refusal; "always" matches name+command and lands in `<userData>/tools/<accountId>/trusted-packs.yaml` (never in the workdir) |

Format: `mcpServers` map; key = pack name; fields `command` (stdio),
`labels`, `enabled`, `disabledSubTools`. Merge: union over the name,
project wins. Selection (which packs are active) separately in
`<workdir>/.vancetope/config.yaml` (`toolPacks:` block, like foot-tool-packs
§3: `enabled`/`packs`/`disabledPacks`, exact names, every field optional).

**Tool surface:** `<pack>__<subtool>` (budget family = pack name),
labels = pack labels + automatically `mcp`, `mcp:<pack>`, `side-effect` —
existing `@label` recipes apply unchanged. Registration with the
agent tools in one `client-tool-register` (`source: "desktop"`,
`allowedProfiles: ["desktop"]`, `deferred: true`).

**Invocation:** `pack_invoke {pack, tool, args}` — **v1 ungated** (foot
parity: loading the pack is the consent; the trust gate covers
materializing). The brain invocation timeout (30 s) applies unchanged.

**Lifecycle:** materialization per account (server start, `initialize` +
`tools/list`) lazily on first access; **"Reload tool packs"** in the
account management discards the cache and reconnects (mcp.json edits
without an app restart). App end kills the server processes (`killAll`, like
exec jobs).

**Failures are visible:** `packs.list()` returns `{tools, errors}`;
the tool inventory (insights) and the reload status show per pack the
error cause (e.g. `spawn npx ENOENT`).

**Pack home per project (2026-10-12):** pack processes run with a
HOME that matches the **project currently selected in the face** — the
face reports `tenant + project` at every effective selection change
(`rememberProject` hook, bridge member `packs.setProject`, optional for
old builds); the main resolves:
`packHomeByProject["tenant/project"] ?? packHome ?? real home` and
respawns the servers **only on a real home change** (a project switch without
an entry of its own is free). Spawn: `HOME` + `cwd` on the project home,
but `npm_config_cache`/`XDG_CACHE_HOME` pinned to the real user cache dirs
— otherwise `npx` downloads anew per project. Config client-owned
in `tools-config.json` (`packHome`, `packHomeByProject`), UI in
EditAccount; the toggle tooltip in the shell shows project + effective home.
An orphaned/broken home dir is created recursively before the spawn
(deleted dirs would otherwise produce a misleading
`spawn <cmd> ENOENT`). The home is client-private, not secret: the
agent sees it via `client_file_list` results anyway; it is
not actively hidden and not additionally reported in `clientContext`.

**Pack credentials per account (2026-10-12):** packs authenticate
via env variables; the `mcp.json` **declares** only references
(`"env": {"JIRA_TOKEN": "${secret:envtest.token}"}` — literals allowed for
harmless config, plaintext tokens never: the file may be shared
or lie in the repo). The **values** are managed by the end user by click in
the app (EditAccount → "Pack credentials": one row per reference with
origin pack and `set`/`missing` chip, input in the shell modal — the
value goes only renderer→main, never comes back). Storage per account in
`<userData>/tools/<accountId>/*.pack-secrets.yaml`, values
**`safeStorage`-encrypted** (macOS Keychain; unreadable
without keychain); only the main process reads. Resolution at spawn time; a
missing secret is a **visible pack error with name** ("waiting
for credential 'x' — set it in the app"), not a silent 401 on the call.
Setting/deleting triggers a respawn (like pack home). The syntax family deliberately
like the foot (`${env:NAME}`) — `${secret:…}` = client account store;
`{{secret:…}}` (brain syntax) stays taboo: PASSWORD settings never go
to clients (settings-system.md).

**PATH contract (macOS):** an app launched from the Finder inherits a
minimal PATH — the main fetches the login-shell PATH at start (`zsh -l`,
mind the quoting: the outer `/bin/sh` expands `$PATH` unquoted
itself), with a fallback to common dev paths. Otherwise `npx`/Homebrew
binaries would be invisible to MCP spawns and `exec_run`.
