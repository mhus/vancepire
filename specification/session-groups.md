# Vancetope — Session Groups

> Per-user grouping of the sessions of a project — pure UI ordering, analogous to project groups. No functional role: no scope level, no rights, no cascade, no influence on think processes, memory or orchestration. Every user organizes their own session list; the grouping is a per-user view fact and therefore does **not** hang on the (possibly shared) session document, but the group holds the member list.
>
> See also: [architecture-scopes-clients](architecture-scopes-clients.md) | [multi-user-sessions](multi-user-sessions.md) | [web-ui](web-ui.md)

---

## 1. Purpose

The sessions of a project grow over time into a flat list, sorted only by `pinned` + `lastActivityAt` (plus text filter and tags). Session groups give the user a coarse visual bracket over it — like **project groups** bundle projects in the scope tree.

Session groups are **not a new scope level**. The scope tree (tenant → project group → project → session → think process, see [architecture-scopes-clients](architecture-scopes-clients.md)) stays untouched. They are a view level between project and session list and exist exclusively for UI organization.

## 2. Scope — per user, per project

Session groups are scoped to `(tenantId, projectId, userId)`. Consequences:

- Every user sees and manages **only their own** groups.
- The same shared session (`SessionDocument.allowMultipleClients`, see [multi-user-sessions](multi-user-sessions.md)) can be sorted differently in the groups of different users — without conflict.

Contrast to project groups (`ProjectGroupDocument`): those are **shared tenant-wide** (`(tenantId, name)`) and referenced via `ProjectDocument.projectGroupId`.

## 3. Why the reference is reversed

The obvious way — a field `sessionGroupId` on the `SessionDocument`, analogous to `ProjectDocument.projectGroupId` — does **not** hold here. The project group pattern works only because a project belongs to exactly one tenant-wide shared group.

With per-user groups + shared sessions this breaks: a shared session could simultaneously lie in user A's group "Research" and user B's group "Customer project X". A single `sessionGroupId` field on the shared document can carry only **one** assignment — B's private view would overwrite A's.

**Decision:** the group (per user) owns the assignment. The `SessionDocument` stays untouched; every group holds the list of its member `sessionId`s.

## 4. Data model — `SessionGroupDocument`

In `vance-shared`, package `de.mhus.vance.shared.sessiongroup`, collection `session_groups`:

```java
@Document(collection = "session_groups")
// Unique index: (tenantId, projectId, userId, name)
public class SessionGroupDocument {
    @Id String id;              // Mongo ObjectId, persistence only
    String tenantId;            // → TenantDocument.name
    String projectId;           // → ProjectDocument.name
    String userId;              // owner of the group
    String name;                // business key in the (tenant,project,user) scope
    @Nullable String title;     // display name
    int sortIndex;              // manual group order
    List<String> sessionIds;    // members (→ SessionDocument.sessionId), pure set membership
    @Nullable Instant createdAt;
}
```

- `name` follows the identifier convention (`^[a-z0-9][a-z0-9_-]*$`), is the business key and **immutable**.
- `title` is the display name (not unique).
- Deliberately **omitted** compared with `ProjectGroupDocument`: no `enabled`, no reserved `archived` special name. Archived sessions are handled by the existing `SessionStatus.ARCHIVED` + `includeArchived` filter, not by a group.

### 4.1 `sessionIds` is set membership, not an order

The list order is **not significant**. Sessions continue to render within a group in the server sorting (`pinned + lastActivityAt`). Only the groups among themselves order manually via `sortIndex`. Manual per-session ordering deliberately does not exist (no maintenance effort on new messages).

### 4.2 Invariants

- **A session in at most one group per user.** On assignment the service removes the `sessionId` from all other groups of the same `(tenant, project, user)`. "Without group" = listed in no group (no sentinel document).
- **References are soft.** `sessionIds` are no hard FK. On rendering, IDs that do not (or no longer) resolve in the loaded session list visible to the user (deleted / archived-and-filtered-out / no longer shared) are ignored. No cleanup cascade needed on session delete.

## 5. Service — `SessionGroupService`

In `vance-shared`, holds the data sovereignty over `SessionGroupDocument`. No other service accesses the collection or the (package-private) `SessionGroupRepository` directly.

| Method | Behavior |
|---|---|
| `list(tenant, project, user)` | All groups, sorted by `sortIndex`. |
| `create(tenant, project, user, name, title)` | New group, `sortIndex = max+1`. `SessionGroupAlreadyExistsException` on name collision. |
| `rename(tenant, project, user, name, title)` | Only `title` mutable. `SessionGroupNotFoundException` if missing. |
| `delete(tenant, project, user, name)` | Deletes the group; member sessions thereby become ungrouped (not deleted). |
| `reorder(tenant, project, user, orderedNames)` | Sets `sortIndex` from the list position; unknown names ignored. |
| `assign(tenant, project, user, sessionId, groupName)` | Moves into `groupName`; `null` = ungroup. |
| `unassign(tenant, project, user, sessionId)` | Remove from all groups. |

**Atomic list ops:** `assign`/`unassign` run via `MongoTemplate` — `$pull` of the `sessionId` from all groups in the scope (`updateMulti`), then `$addToSet` into the target group (`updateFirst`). A move thus touches two documents sequentially, each atomically; as a rare single-user action without contention this is uncritical.

## 6. REST API

**User-facing, not `/admin`** (in contrast to project groups). Controller `SessionGroupController` in `vance-brain` under `/brain/{tenant}/session-groups`. `userId` comes from the authenticated request; `projectId` via query param or body. Project-level access is enforced per operation (`Resource.Project` + `READ`/`CREATE`/`WRITE`/`DELETE`).

| Verb + path | Body | Result |
|---|---|---|
| `GET  …/session-groups?projectId=` | — | `List<SessionGroupDto>` |
| `POST …/session-groups` | `SessionGroupCreateRequest {projectId, name, title}` | `201` + `SessionGroupDto` |
| `PUT  …/session-groups/{name}?projectId=` | `SessionGroupRenameRequest {title}` | `SessionGroupDto` |
| `DELETE …/session-groups/{name}?projectId=` | — | `204` |
| `PUT  …/session-groups/order?projectId=` | `SessionGroupReorderRequest {orderedNames[]}` | reordered `List<SessionGroupDto>` |
| `PUT  …/session-groups/assign?projectId=` | `SessionGroupAssignRequest {sessionId, groupName?}` | `204` |

`assign` with missing/`null` `groupName` = ungroup (one endpoint for assign/move/remove). DTOs live in `vance-api` package `de.mhus.vance.api.session`, `@GenerateTypeScript("session")`; `SessionSummaryRichDto` stays **unchanged** — the group membership does not live on the session.

## 7. Frontend

Shared REST layer `@vance/shared` `rest/session-groups.ts`; composable `useSessionGroups` (`vance-face`, `projectId` per call) encapsulates list/create/rename/delete/reorder/assign. No direct REST code in components.

### 7.1 settings.html — management

The session groups card appears on the settings page in the tab "Project" as soon as a **project** scope is selected (the sidebar selection supplies the project — no separate selector). Create (name is slugified, the original goes into `title` if empty), inline rename, delete with confirmation, session count per group. i18n under `scopes.sessionGroups.*`.

### 7.2 /chat — full scope (`PickerView.vue`)

- **Grouped display:** "Without group" leads, named groups follow by `sortIndex`. Sessions within keep the server sorting.
- **Move session — primarily drag & drop:** session cards are draggable (MIME `application/x-vance-session`), group blocks including "Without group" are drop zones with highlight + auto-scroll → `assign`.
- **Create group** via the "+ Group" modal (slugify as with scopes).
- **Group order** via ▲/▼ buttons per header → `reorder`.
- **Delete** per group (with confirmation), **collapse** per block.
- i18n under `chat.picker.groups.*`.

### 7.3 /cortex — read-only (`SessionPickerPanel.vue`)

The same grouped display as chat, but **without** drag / create / reorder / delete. Only a sticky group header with collapse toggle + session count + list. A click on a session opens it in the Cortex tab.

### 7.4 Live updates & persistence

No live WS sync (consistent with "live updates only in the chat editor", see [web-ui](web-ui.md) §3–§4). Group changes become visible via REST reload.

**Collapse state** is persisted per user/per project — analogous to the project sidebar (`ProjectListSidebar`). Endpoint `GET`/`PUT /brain/{tenant}/me/ui-state/session-groups` (`SessionGroupsUiStateDto {collapsedKeys}`), storage key `webui.sessionGroups.collapsed` on the `_user_<login>` project. Keys are client-namespaced as `<projectId>::<key>`, so that same-named groups of different projects do not share the same state. Deliberately **separate** from the project sidebar `SidebarUiStateDto`, so that the two independent components do not overwrite each other. Chat and Cortex pickers share the state (composable `useSessionGroupCollapse`, debounced save).

## 8. What session groups are not

- **No scope, no rights, no cascade** — no effect on think processes, memory, suspend, orchestration.
- **No order within the group** — sessions stay auto-sorted.
- **No rule-based assignment** (e.g. "group by tag") — purely manual.
- **Not shared** — unlike project groups each user sees only their own.
