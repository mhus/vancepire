# Foreign Document Access

> Cross-project document access within a tenant via a dedicated, read-centric tool family `foreign_*`. Replaces the existing `cross_doc_*` family and unites it with the new read path.

## 1. Motivation & distinction

The normal case in Vancetope is strict project isolation: `doc_*` tools work implicitly in the current project of the think process, and the scope cascade **never sees sideways** (`architecture-scopes-clients.md` — "between projects nothing is visible, exchange only through the shared parent level"). That is a statement about **automatic memory/context visibility**, not a prohibition of access.

But there is a real need for **explicit, authorized on-demand access** across the project boundary:

- "Have a look at project XY, that's how we solved it there — I'd like to have that here too."
- "Copy the results of the search run from project XY over here."

`foreign_*` serves exactly that: it is **not** a memory bleed, but a tool that a model has to reach for deliberately, gated through the normal permission chain. The shared parent level of two projects is the tenant — `foreign_*` consistently stays **tenant-internal**.

Until now only Eddie (as hub agent with "spot"/`workingProjectId`) could de facto reach into foreign projects. With `foreign_*` the access becomes an **engine-neutral, permission-driven** feature — Arthur in particular should be able to **read** foreign projects without getting write rights there.

## 2. Core invariant

> **A process may read any project on which its subject is READER — but write only where it has CREATE.**

The "read-only for Arthur" promise thus does **not** come from the tool selection, but from the permission: Arthur is typically only a READER on foreign projects, so every write into the foreign project fails closed at the missing CREATE/DELETE. This is consistent with the Vancetope rule "enforcement points never speak roles" (no `if(isAdmin())`, no engine-role gate for documents) — see `permission-system.md`.

## 3. Tool surface

All tools are server tools (`@Component` in `vance-brain`), `deferred` (discoverable via `tool_list`), and are enabled per recipe via `allowedToolsAdd`. `projectId`/`fromProjectId` are **mandatory** — this deliberately sets the family apart from the implicit `doc_*` tools.

| Tool | Purpose | Permission |
|---|---|---|
| `foreign_project_list(query?)` | List readable projects; the optional `query` filters on name/title. Without `query` = all readable. | `ProjectService.listReadableBy` |
| `foreign_doc_list(projectId, folder?)` | List documents of a foreign project (optionally under `folder`). | `Project READ` |
| `foreign_doc_search(projectId, query)` | Metadata/path search (title/summary/tags/path) in the foreign project. **No RAG/vector query.** | `Project READ` |
| `foreign_doc_read(projectId, path\|id)` | Read the content of a foreign document. | `Project READ` + `Document READ` |
| `foreign_doc_copy(fromProjectId, fromPath, toProjectId?, toPath?)` | Copy; `toProjectId` default = current project, `toPath` default = `fromPath`. | `READ` on source + `CREATE` on target |
| `foreign_doc_move(fromProjectId, fromPath, toProjectId?, toPath?)` | Copy-then-trash. For orchestrators (Eddie/Trillian), **not** in Arthur's recipe. | `READ`+`DELETE` source + `CREATE` target |

### 3.1 Why one `foreign_doc_copy` instead of two

Direction is a parameter, not a second tool. The most frequent case ("from XY to here") is `foreign_doc_copy(fromProjectId=XY, fromPath=…)` with `toProjectId` omitted. Eddie's old case "current → foreign" is the same call with `toProjectId` set. This keeps the number of commands small (stated goal) and lets the read-only guarantee fall cleanly out of the permission.

### 3.2 Copy semantics

`foreign_doc_copy`/`foreign_doc_move` create a **fresh copy**: content plus selected meta, **no** `lineageId` link across the project boundary (behavior like kit apply). The target document is independent in the new project. It is written as `WriteReason.USER` (target path is caller-controlled).

## 4. Security constraints

- **Tenant-internal:** no cross-tenant access. Target/source outside the tenant → error (`CROSS_PROJECT_NOT_IN_TENANT`), analogous to the existing `DocLinkTool`.
- **Filtered lists do not mean "does not exist":** `foreign_project_list`
  and the generic `project_list` return what the caller may read —
  not what exists. An agent that infers non-existence from the absence
  and reports it upward turns a missing grant into a
  phantom project (really happened, see the surroundings of `trillian-engine.md` §9a).
  `project_list` therefore says so in the result itself
  (`filteredByPermissions` + `note`) and in its description; it does not reveal names or
  total counts.
- **System projects filtered:** projects with a `_` prefix (`_vance`, `_tenant`, `_user_*`) do **not** appear in `foreign_project_list` and are rejected as a target for copy/move (as with `cross_doc_copy` today). `foreign_doc_list`/`_search` hide `_vance/…` paths so that no config/manual documents leak across projects.
- **Access denied:** missing READ on the target project → `CROSS_PROJECT_DENIED` (tool error message, no process abort).
- **Enforcement point:** project resolution + READ check centrally, analogous to `EddieContext.resolveProject` (the `projectId` param is caller-controllable, hence a hard `PermissionService.enforce` per call).

## 5. Engine assignment

- **Arthur:** the recipe receives tools 1–5 via `allowedToolsAdd` (`foreign_project_list`, `foreign_doc_list/search/read`, `foreign_doc_copy`). `foreign_doc_move` **not**. De facto read-only on foreign projects through permission.
- **Eddie / Trillian:** additionally receive `foreign_doc_move` (write/move orchestration). No engine-role gate — enabling happens purely via the respective recipe.

## 6. Relation to the previous `cross_doc_*` family

`cross_doc_list_projects`, `cross_doc_copy`, `cross_doc_move` are transferred into `foreign_*`:

| old | new |
|---|---|
| `cross_doc_list_projects` | `foreign_project_list` |
| `cross_doc_copy` | `foreign_doc_copy` |
| `cross_doc_move` | `foreign_doc_move` |

Reason for the rename: `foreign_*` says immediately "an *other* project" and generalizes across object types (`foreign_doc_*` + `foreign_project_*`), whereas `cross_doc_list_projects` is already skewed today (doc prefix, but lists projects). Recipes and manual hooks that reference the old names are carried along (see the implementation plan `planning/archive/foreign-document-access.md`).

## 7. Deliberate non-goals (v1)

- **No cross-project RAG/vector search** — `foreign_doc_search` is metadata/path search. Semantic search across project boundaries remains the RAG non-goal (`rag.md`).
- **No knowledge graph across project boundaries** — stays on the KG roadmap.
- **No provenance/update link** of copied documents (no lineage across projects). A later "update from source" would be a v2 extension.
