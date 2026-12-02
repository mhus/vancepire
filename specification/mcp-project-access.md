# Vancetope — MCP Project Access

> The **second MCP door**: a project-sharp, config-regulated surface for
> external agents under `POST /brain/{tenant}/mcp/{project}` — the deliberately
> narrow counterpart to the [global MCP server](mcp-server.md), which exposes the full
> tool inventory. Two doors, two trust models, separate
> endpoints; neither replaces the other.
>
> **Status:** phase 1 implemented (2026-10-08). Implementation docs:
> [`readme/mcp-project-access.md`](../readme/mcp-project-access.md),
> setup how-to: [`readme/mcp-project-access-setup.md`](../readme/mcp-project-access-setup.md).
> Planning and rejected alternatives (sessions over MCP, phase-2 flags):
> `planning/archive/mcp-project-access.md`.
>
> See also: [`integration-tokens.md`](integration-tokens.md) (scope profiles,
> project pin) · [`permission-system.md`](permission-system.md) (R4, grants) ·
> [`mcp-server.md`](mcp-server.md) (protocol shell, global door)

---

## 1. Purpose and trust model

A project admin wants to give an external agent (e.g. a coding agent like
Claude Code) targeted access to **specific capabilities** of their project —
read and write documents, inspect and debug workflow runs —
without opening the full tool surface or even tenant-wide reach to it.

| | Global `POST /mcp` | Project `POST /mcp/{project}` |
|---|---|---|
| Trust model | Grants of the service account | Config in the project (admin) **and** grants — intersection, never union |
| Tool inventory | full `ServerToolService` cascade | fixed allow lists per capability (`doc`, `workflow`, `file`, `exec`, §4) |
| Target group | internal/own agent, full surface | external agent, targeted accesses |
| Path scoping | none (catalog project only selectable) | prefix filter, `_vance/` never writable |
| Config | `application.yaml` allowlist (v2, unbuilt) | `_vance/config/mcp-access.yaml` |

**The config is a cap, never a grant:** every call additionally runs
through the normal enforcement chain. A wrong (too broad)
config can only prevent *less*, never permit more. `mode: rw` +
READER account = write attempt fails at the document write path.

## 2. Endpoint & transport

```
POST /brain/{tenant}/mcp/{project}   — JSON-RPC 2.0 / Streamable HTTP
GET  /brain/{tenant}/mcp/{project}   — 405 (no SSE push, spec-conformant)
```

- `{project}` is the **business name** (no Mongo ID) — consistent with the
  `projectId` semantics everywhere. An unknown project fails at the endpoint gate.
- Transport as global: one JSON-RPC frame per POST, synchronous JSON response,
  stateless, no `Mcp-Session-Id`. The protocol logic shares its shell
  with the global door (`McpProtocol`); methods: `initialize`, `ping`,
  `tools/list`, `tools/call` (§3 [mcp-server.md](mcp-server.md)).
- **Endpoint gate:** `READ` on `Resource.Project(tenant, project)` — for
  integration tokens it checks the project pin at the same time.

## 3. Config: `_vance/config/mcp-access.yaml`

Read via the **document cascade** (project → `_tenant`): an operator
can pre-regulate all projects of a tenant from the system project, an
individual project overrides locally. Lies under `_vance/` → write access
needs ADMIN (rule R4) — an ordinary WRITER cannot touch the rules that
restrict them themselves.

```yaml
default: deny                        # mandatory value; documents the intent
access:
  - name: claude-code
    token: "<integration-token-id>"  # optional; only this integration token
    mode: rw                         # ro | rw
    capabilities: [doc]              # mandatory for every right — see below
    paths: ["spec/", "readme/"]      # prefixes for `doc` (without leading '/'); empty = whole project
  - name: claude-code-user
    users: [wile]                    # optional; only these accounts (empty = anyone)
    mode: rw
    capabilities: [doc, workflow]    # no paths: workflow knows no document paths
```

- **`capabilities` is mandatory for every right.** There is **no** default and no
  legacy reading: an entry without `capabilities` (missing, `[]`) **still hits** its callers
  — so it does not skip them in favor of a later, wider entry
  (first-match-wins) —, **but releases no tool**. `tools/list` is then empty, a call
  returns `isError:true` with a hint about the missing list, and at the OAuth consent
  no grant arises (oauth-server.md §6). Configurations from the time
  before `capabilities` have to be supplemented once.
- **Known capabilities:** `doc` (documents, §4.1), `workflow` (workflow runs, §4.2),
  `file` (files in workspace directories, §4.3) and `exec` (commands there, §4.4).
  An unknown name (typo) is a **load error** — the file counts as broken
  (deny); an entry must never look as if it released something it does not release.
  Likewise a value that is not a list of non-empty strings.
- **`mode` applies to every capability:** `ro` sees its reading tools, `rw` additionally the
  writing/controlling ones.
- **`dirs` applies only to `file` and `exec`** and is **mandatory** for them: the names of the
  workspace root dirs of the project that the entry may use (one segment: letters,
  digits, `.`, `_`, `-`). There is no "all directories". `file`/`exec` without `dirs` is a
  load error, `dirs` without `file`/`exec` too — a list that reads nothing would look like a
  restriction that it is not.
- **`exec` is the narrowest release:** only with `mode: rw` (a command has no reading form) and
  only for a **named** caller — the entry needs `token:` or a non-empty
  `users:` list. An entry that released `exec` for "anyone" (even `oauth: true` alone is
  "every OAuth user") is a load error.
- **`paths` applies only to `doc`.** `workflow` together with `paths` in the same entry is a
  load error: a workflow run has no document path, a prefix would make an entry look narrower than it is
  (the runs of the whole project including variables would be visible).
  Whoever needs both writes two entries — the path-bound `doc` entry and a
  project-wide `workflow` entry, each with its own filter.

- **First-match-wins** in document order; no hit = deny.
- **Who** hits an entry is stated by three filters that **all** have to match:
  `token`, `oauth`, `users`. An entry without a filter applies to every
  authenticated caller — humans, integration tokens and OAuth grants.
  Admins put specific entries at the beginning.
- `token` references the integration token **ID** (`jti` registry row,
  never the secret value). `users` also acts on integration tokens.
- A **written but invalid** filter is likewise a load error:
  a non-empty `users` list without a valid entry (`[~]`, `[42]`,
  `[""]`), an empty `users` string, a `token` that is not a non-empty
  string. Otherwise the entry would silently open for everyone. Only a
  missing key or explicitly `users: []` means "anyone".
- **Fail-closed everywhere:** missing file, broken file, a caller that no entry hits → deny. The MCP client sees a normal protocol response (empty
  catalog or `isError:true` text), never a 5xx.
- **Cache & revocation:** memoization per `(tenant, project)`, invalidated
  via `RoutedDocumentChangedEvent`; a `_tenant` change clears the whole
  tenant. Since the router sends project changes only to writers and
  lease holders, but the surface is stateless on every pod,
  a **TTL of 30 s** additionally bounds the revocation latency.

## 4. Tool surface: capabilities

**Fixed allow lists per capability**, not extendable via the config — the surface
is a small number of named families, not a tool catalog loophole. Which ones an
entry sees is stated by its `capabilities:` (§3); the lists stand **explicitly** in the code
(`McpProjectToolCatalog`), not as a label query: the tools do carry family labels
(`document`, `workflow`), but a label is a convenience for recipes — at
a door to external agents a new, labeled tool would otherwise migrate outward by itself
without anyone having decided it. A test (`McpProjectSurfaceLabelsTest`,
dev bundle) keeps both in step: every listed tool exists and carries the
label of its family; for `workflow`, which is offered **entirely**, additionally every
tool with the family label must either stand on the door or be exempted with a reason —
a new `workflow_*` tool thus forces a decision. For `document` the
reverse direction deliberately does not apply (`doc_purge`, `doc_lock_*` etc. deliberately stay out; `doc_restore` is the one exception in the trash area, §4.1).

### 4.1 `doc` — documents

| Mode | Tools |
|---|---|
| `ro` | `doc_read`, `doc_read_lines`, `doc_outline`, `doc_info`, `doc_list_in_folder`, `doc_list_folders`, `doc_grep_path` |
| `rw` | ro + `doc_write`, `doc_append`, `doc_insert_after_heading`, `doc_edit`, `doc_replace_lines`, `doc_move`, `doc_copy`, `doc_delete`, `doc_restore` |

**Reading and writing token-sparingly.** The tools are cut so that an
agent never has to fetch a whole document or rewrite one to
hit a spot — the same tools apply to agents in the brain (cut:
`planning/archive/mcp-doc-tools-token-diet.md`):

- `doc_read` returns at most `maxChars` characters (default 12,000, upper limit
  50,000), cut at a line boundary; on `truncated: true`, `nextStartLine` names
  the line from which `doc_read_lines` reads on. Every result
  carries `totalLines` so that the size is known before reading on.
- `doc_outline` returns the headings with level and line number (fences and
  front matter excluded) — first outline, then `doc_read_lines` on the
  section.
- `doc_info` returns metadata (size, kind, tags, summary) without a body.
- `doc_list_in_folder` returns per document a compact row (path, title,
  MIME type, kind, size in bytes, tags), at most `limit` rows (default 200,
  upper limit 1,000) with `total`/`truncated`; the summary only with
  `includeSummary`. No `id` — the door addresses exclusively by path.
- `doc_grep_path` returns by default at most 30 hits (`limit`, up to 1,000).
- `doc_write` is for new documents; changes to existing ones go via
  `doc_edit`, `doc_replace_lines`, `doc_append` (appends without reading) and
  `doc_insert_after_heading` (inserts under a heading, found via
  the title instead of a line number; a non-unique title is rejected with
  the lines of the hits, `level` distinguishes; `position=end` —
  default — appends to the end of the section, `start` directly under the
  heading).

`doc_move`, `doc_copy`, `doc_delete` and `doc_restore` are included because none of
them destroys anything irrevocably: `doc_delete` is a soft delete into the trash
`_vance/trash/`. For move and copy **both** paths (`path` and
`newPath`) are path parameters — neither end may leave the prefixes.

**The trash stays blocked — except for one retrieval:** it lies under
`_vance/`, and no write tool may go there (rule 4) — no second
deleting, no moving out, no copying in. The reserved check
applies to write tools for every path parameter, so also for the source
of a `doc_copy` from `_vance/`.

**`doc_restore`** is the one way back: it undoes what the door
itself did (`path` = the `trashPath` that `doc_delete` returns). Because
the source in the trash lies outside every prefix, the door does not check
it, but **both ends of the journey**: according to the trash entry
(`_trash-original-path`, not asserted by the caller) the document must have lived within the prefixes
of the access — otherwise `newPath` could fetch foreign contents into reach —, and the target (original or `newPath`) must lie within the prefixes and
outside `_vance/`. Without an original entry and without `newPath` it is
rejected; an occupied target is rejected by the tool itself. A whole-project row
checks only the reserved area.

Deliberately **not** included: `doc_purge` (irreversible — the only protection against
an accidental delete) and `doc_list_trash` — emptying or browsing the trash
stays reserved for the owner's own surfaces; likewise
`doc_create`.

### 4.2 `workflow` — inspecting and debugging workflow runs

The tool family `workflow_*` from [workflows.md](workflows.md) §8.12, the way a human
looks at and controls a run in the run view.

| Mode | Tools |
|---|---|
| `ro` | `workflow_list`, `workflow_get`, `workflow_runs`, `workflow_run_get` |
| `rw` | ro + `workflow_start`, `workflow_control`, `workflow_breakpoints`, `workflow_simulate`, `workflow_restart` |

- **Project-wide, without path prefix** (§3: `workflow` + `paths` is a load error). A run
  is bound to the project of the route; a run of another project is "unknown".
- **Rights are checked by the tool itself.** As with the document tools, the call bypasses the
  dispatcher barrier; the `workflow_*` tools therefore enforce `Project READ`
  (read) or `Project WRITE` (control, start) with the caller's own account. A
  READER account does not get beyond reading with `mode: rw`.
- **`workflow_start` only via `name`.** A `path` argument is rejected: on this door
  one starts a plan from `_vance/workflows/` (writing there needs ADMIN), not an
  arbitrary project document — that stays a decision of a human in the run view.
  The start tool's lock for self-written plans (`requireAuthoredPlan`) additionally applies:
  an external agent with `doc` rw cannot write itself an executable plan and
  start it.
- **Debugging really executes.** Step mode, breakpoints and restart are not a dry run
  (workflows.md §8.10/§8.11): tools, scripts, shell commands and agents of the plans run along.
  `workflow_simulate` skips a risky step. Whoever gives an external agent
  `workflow` with `rw` thereby allows it to execute plans that the admin of this
  project has released — no more, but also not only reading.
- **Only where Magrathea runs.** The family exists only with `vance.services.magrathea`. On a
  brain without it the capability is simply not offered (no boot error); if only
  *one* tool of the family is missing, the boot aborts — a rename must not silently shrink the outward
  contract.

### 4.3 `file` — files in workspace directories

The brain-side working trees of the project (named **root dirs**, `runner_file_*`) — not documents.

| Mode | Tools |
|---|---|
| `ro` | `runner_file_read`, `runner_file_list`, `runner_file_find`, `runner_file_grep`, `runner_file_head_tail`, `runner_file_count` |
| `rw` | ro + `runner_file_write`, `runner_file_edit` |

- **The `work_*` backends, not the `file_*` wrappers.** The wrappers resolve a work target per
  process ([work-target.md](work-target.md)); this door has no process. The backends
  take an explicit `dirName` — and only that makes a directory restriction possible.
- **`dirName` is mandatory and must be in `dirs` of the entry.** The normal path falls back without
  specification to a temp root dir of the process; here there is no default. Another
  directory or none is `isError:true`. The confinement *within* the directory
  (`../`, symlinks) is done by the workspace service, as on every surface
  (`WorkspaceConfinementE2ETest`).
- **Deliberately not included:** `runner_file_delete` — a hard delete; the delete of the
  document door goes into a trash, this one has none.
- **Right:** `Project EXECUTE`, as the tool dispatcher demands on the normal path of every call.
  The workspace tools have no finer right that they would check themselves — the door therefore
  makes up for it. A READER account does not get at workspace files, not even with `mode: ro`.

### 4.4 `exec` — commands in these directories

Arbitrary shell code in the sandbox of the project: the highest trust level of this door.

| Mode | Tools |
|---|---|
| `rw` | `runner_exec_run`, `exec_status`, `runner_exec_tail`, `exec_stat`, `exec_status`, `runner_exec_kill` |

- **Directory as with `file`:** `runner_exec_run` requires `dirName` from `dirs`; the command runs
  there as its working directory.
- **Jobs are bound to their directory.** The follow-up tools (`status`, `tail`, `stat`, `check`,
  `kill`) take a job `id`; it is checked against the execution registry: the job must belong to
  this project **and** run in a directory of the entry. An unknown one, a
  foreign one and a job without a recorded directory answer alike ("Unknown exec job") — the
  job IDs of others are not confirmed.
- **Right:** `Project EXECUTE` as with `file`.
- **What is missing on this door, and why it is nevertheless defensible.** The Shooty guard of the
  exec-run family (command safety from the recipe) applies only with a process context; this door has
  none, so the guard is **not** in play here. The barriers are instead: the
  sealed child env and the isolation of the runner (as far as the operator has configured it — as on every exec surface), a **named
  caller** (§3), `rw`, a **fixed directory list** and `Project EXECUTE`. Whoever releases `exec`
  gives the caller thereby the rights of a worker in these directories — no more, but also
  no less. The same holds for a `file` with `rw` in the same directory: what is written
  can be executed by the `exec` entry.
- **Deliberately not included:** `script_run_doc` — executing code belongs to `exec` and its
  rules, not in a surface that calls itself `file`.

### 4.5 Hard rules of the surface

Hard rules of the surface (`McpProjectService.violationOf`):

0. **Capability gate:** a call to a tool of a capability that the entry does not
   release is `isError:true` — even if the tool exists. Before all other rules.
0a. **Directory gate (`file`/`exec`):** `dirName` mandatory and in `dirs`; job IDs only for jobs
   of these directories (§4.3/§4.4). And `Project EXECUTE` before every call of the two families.
1. **Path-only addressing (`doc` only):** `id`/`documentId` are rejected —
   `doc_read` by id checks only the tenant, path confinement would be undermined.
2. **Project pin:** a `projectId` argument that deviates from the route project
   is rejected.
3. **Path prefixes:** a path-filtered entry requires per call an
   explicit path `pathPrefix` scope **within** its prefixes; every passed path parameter
   is checked (aliases included). The whole-project
   wildcard `*` is rejected for path-filtered entries (fail-closed against
   default scopes of the listing tools).
4. **`_vance/` is never writable** (and thus neither is the trash) — hard in code, not configurable,
   otherwise an `rw` entry with an empty prefix could rewrite its own access
   config. Leading slashes are removed as in `DocumentService`
   (`//_vance/…` would otherwise land unchecked). Doubly secured: the
   document write path demands ADMIN for `_vance/` anyway (R4).
5. **If-Match is the norm** (`doc_write.expectedContentHash`) — live collab
   with the web UI runs over the same merge/lock path as with the internal
   agent; `lockedFor: [AI]` blocks the external agent automatically
   (`document_locked` as a tool error).

## 5. Authorization — three layers, one direction

1. **Filter chain + endpoint gate:** JWT/integration token →
   `SecurityContext` → `READ` on the target project.
2. **Config filter:** entry match, `ro`/`rw`, path prefixes — narrowing only.
3. **Tool-side enforcement:** the write tools enforce per-document
   `WRITE` themselves (`KindToolSupport.enforceDocWrite`, R3/R4). Deliberately
   **not** by the `ToolDispatcher` (its EXECUTE gate would already
   deny read access for READER); the Shooty TOOL point covers only the
   exec-run family and only calls with process context — both do not apply to
   this process-less document surface.
   For `file` and `exec` there is no finer tool right: there the door itself demands
   `Project EXECUTE` (§4.3), because it bypasses the dispatcher barrier that would otherwise demand it.

## 6. Auth & token: scope profile `mcp-project`

One ID statically configured: an integration token.

No new token system — reuse of the
[integration tokens](integration-tokens.md) with the profile `mcp-project`
(long-lived, revocable, project-pinned):

```
surfaces: POST /mcp/*, GET /mcp/*    (project route, relative to the tenant root)
```

**Route separation is the surface declaration, not the project pin:** the
 global `POST /mcp` matches no profile pattern and is declared in no profile
 — unreachable in the filter for an `mcp-project` token
 (fail-closed via `IntegrationTokenAuthService`). Whoever may go *only* to the project-sharp surface gets
 necessarily an integration token with this profile; whoever should additionally have the
 global door gets a deliberately second credential. Two trust models, two
 IDs.

## 7. Limits

- **Only `doc`, `workflow`, `file` and `exec`** (§4); further destructive ops and sessions/chat over MCP
  are follow-up phases (sessions explicitly deferred — think spawns, quotas
  and the WS topic first, see planning §8).
- **No tool result cap** as on the global path; `doc_read` truncates by default at
  12,000 characters (`maxChars` up to 50,000), `workflow_run_get` truncates step outputs to 1,500 characters
  (`outputCut`), but variables and result of a run not — a run with
  very large variables returns correspondingly large responses.
- **Revocation latency:** revocation carries via cache event **or** TTL —
  in the worst case 30 s.
