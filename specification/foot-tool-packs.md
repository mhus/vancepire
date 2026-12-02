# Foot Tool Packs — two levels, one selection, one trust gate

> How `vance-foot` loads MCP servers and REST APIs as client tools: definitions from the global **and** the project-local `.vancetope`, selection via `.vancetope/config.yaml`, consent required for packs that come from the working directory.

## 1. What a pack is

A **tool pack** is a JSON file that describes a tool family that foot offers to the brain as client tools. Two types:

| `type` | Meaning |
|--------|-----------|
| `mcp_server` | MCP server, either as a subprocess (`transport: stdio`) or via HTTP (`transport: http`) |
| `rest_api` | OpenAPI spec → one tool per operation |

The sub-tools appear as `<pack>__<subtool>` (`chrome__take_snapshot`). Labels from the pack file plus automatically `mcp`, `mcp:<pack>`, `side-effect` — so recipes address a capability instead of generated names (see [recipes.md](recipes.md) §6.2).

```json
{
  "name": "chrome",
  "type": "mcp_server",
  "labels": ["browser"],
  "parameters": {
    "transport": "stdio",
    "command": ["npx", "-y", "chrome-devtools-mcp@latest"]
  }
}
```

## 2. Two levels

Pack definitions are read from **two** directories — the same file format in both, a pack file can be copied between them without rewriting:

| Level | Location | Origin |
|-------|-----|----------|
| **global** | `$VANCE_HOME/foot-tools/` or `~/.vancetope/foot-tools/` | the user's own toolbox |
| **project** | `./.vancetope/foot-tools/` | comes with the working directory (so possibly from a cloned repo) |

**Merge rule:** union over the pack **name**, the project wins. A project can thereby

- contribute its own packs (name does not occur globally),
- redirect a global pack (same name, different `parameters`),
- disable a global pack locally (same name + `"enabled": false`),

without the other global packs being lost. If `./.vancetope/foot-tools/` is missing, foot behaves exactly as before.

Deliberately **different** from the rest of the `.vancetope` resolution: `access.yaml`, `project.eddie.yaml`, `config.yaml` and the session anchors follow "project **instead of** global" (`VancePaths.activeDir()`). For packs, addition is right — whoever adds their own MCP server in a project does not want to lose their global packs.

`--no-local` switches off the project level for the whole run; then only the global one counts.

The Spring property `vance.foot.tools.dir` replaces exactly the **global** level (test path), the project level remains unaffected.

## 3. Selection via `.vancetope/config.yaml`

`config.yaml` controls **which** packs are active in this project — it defines none. Definition and selection stay separate so that the file does not become a second pack format:

```yaml
toolPacks:
  enabled: true          # false = no packs at all in this project
  packs: [chrome]        # allow list; missing/empty = all found
  disabledPacks: [jira]  # deny list, applied after packs
```

Each field is individually optional: a missing block — or a missing field in the block — means "do not control", not "control to empty". Whoever sets only `enabled: false` does not delete an allow list with it. Names are compared **exactly**; a pack name is the namespace prefix of its sub-tools, prefix matching would be a footgun.

Order of the three filters before materializing: `enabled` of the pack file → `toolPacks:` selection → trust gate (§4).

## 4. Trust gate for project packs

A pack definition contains a **command line** that foot starts (`npx -y chrome-devtools-mcp@latest`), or an endpoint to which tool traffic goes. As long as packs come only from the home directory, the user wrote them themselves. A definition on the project level, by contrast, is content of the working directory: `git clone` + `vancetope` would execute whatever the repo author put there — and that **before** any sandbox gate, because the [foot sandbox](foot-sandbox.md) checks brain-driven `client_exec_run`/`client_file_*` calls, not the materializing of a pack.

Therefore every project pack asks once:

```
Project tool pack 'chrome' from /Users/me/src/repo/.vancetope/foot-tools/chrome.json
  wants to run: npx -y chrome-devtools-mcp@latest
Load it? [1] once  [2] always for this project  [3] no ›
```

- **Global packs never ask.**
- **"always"** lands in `<global .vancetope>/trusted-packs.yaml` — never in the project, otherwise the repo could authorize itself.
- An entry matches on **name + started command/endpoint**. If the repo later swaps the command, the consent no longer applies and it asks again.
- Without an interactive terminal (daemon, `--no-ui`, `--skill` one-shot, dumb terminal) there is nobody to ask: the pack is **not** loaded, with a WARN line. Silent loading would be exactly the wrong default in case of doubt. Whoever needs it there moves it to the global `foot-tools/`.
- Timeout (25 s) and an unclear answer count as a refusal.

```yaml
# ~/.vancetope/trusted-packs.yaml
trustedPacks:
  /Users/me/src/repo:
    - name: chrome
      reach: npx -y chrome-devtools-mcp@latest
```

## 5. Load time

The boot load runs asynchronously on a daemon thread, **triggered from `VanceFootCommand`** — not from a `@PostConstruct`. Everything it depends on is only settled in the command startup: `--no-local` (does the project level count?), the `toolPacks:` selection from `config.yaml`, and whether this run will have a terminal for the prompt. A bean-init hook would race with all three.

Two consequences:

- `--no-tools` skips loading entirely. Previously the MCP subprocesses were started anyway and only the registration was suppressed.
- The prompt can wait until the REPL is up (bounded), because the load thread starts before `ChatRepl.run()`.

`/tools reload` runs the same path synchronously: packs already consented to do not ask again.

## 6. What v1 does not do

- **No pack definitions in `config.yaml`.** Definitions stay files; the YAML only controls the selection.
- **No trust downgrade per sub-tool.** Consent applies to the pack, not to individual sub-tools (`disabledSubTools` in the pack file remains the lever).
- **No prompt via the REST debug interface.** `--rest-api` without a PTY counts as "not askable" → project packs are rejected.
- **No revoke command.** Withdrawing consent means: delete the line from `trusted-packs.yaml`.

## 7. The second pack host: the desktop app

The facelift desktop app (Vancetope) loads MCP servers with the **same
user contracts** (two levels, selection via `config.yaml`,
trust requirement for project packs), but a different file format and
a different location: **one** `~/.vancetope/mcp.json` (`mcpServers` map)
instead of single pack files, project level at the account workdir
(`<workdir>/.vancetope/mcp.json`), trust via a native dialog instead of the REPL,
`trusted-packs.yaml` per account instead of global. See
[desktop-agent-tools](desktop-agent-tools.md) §12. Foot continues to read its
classic directories unchanged; shared reading of the
mcp.json is on the roadmap.
