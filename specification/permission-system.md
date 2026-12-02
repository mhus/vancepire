# Permission System — Roles in the Core, Provider as the Role Source

> Vancetope authorizes every access via a narrow, abstract interface
> (`PermissionService.enforce(SecurityContext, Resource, Action)`). The
> **role model belongs to the core**: the roles (`TenantRole`, `ProjectRole`),
> what each role may do (role table) and the structural rules
> (core preconditions). A **permission provider** says only *who has which role*,
> and may additionally forbid — never extend. Shipped is the
> **local provider** (roles in MongoDB, `role_assignments`); a commercial
> **governor** binds a company system instead. Exactly **one** provider per
> instance.
>
> **Guiding principle:** few roles, fixed meaning. Four tenant roles, three
> project roles; everything deeper (session/process/document/inbox) **inherits** from the
> project. No per-object ACLs.
>
> Status: implemented (2026-10-24). Roles, role table, core preconditions,
> local provider, role management (REST, `/me`, LLM tools,
> web UI) and the rule against privilege escalation via foreign
> identities are built and tested. The former simple-auth modules
> (`vance-addon-*-simpleauth`) have been dissolved. Plan and decisions:
> `../../planning/archive/permission-roles.md`;
> background: `planning/archive/permission-system-concept.md`.

## 1. Architecture

| Layer | Knows | Task |
|-------|-------|---------|
| **Enforcement point** (controller, WS handler, tools, loaders) | `Resource` + `Action` | asks `enforce(ctx, Resource, Action)` — "may the subject do that?" |
| **Core** (`PermissionService`, `vance-shared`) | roles, role table, preconditions | decides |
| **Provider** (local or governor addon) | who has which role; own prohibitions | delivers roles, may forbid |

**Hard rule:** call sites speak `(Resource, Action)` — no
`if (user.isAdmin())`, no role names. Roles are queried directly only at
the few places that are *about roles* (§5).

**Core types:**
- `TenantRole`, `ProjectRole`, `RoleScopeType`, `RoleSubjectType` (`vance-api`, `de.mhus.vance.api.roles`) — pure wire enums; the ranking is the declaration order and is evaluated in `Roles` (`vance-shared`).
- `PermissionService` — `check(...)`/`enforce(...)` (throws `PermissionDeniedException` → REST 403, WS error frame) and the role-shaped helpers `tenantRoleOf`, `projectRoleOf`, `mayActAs`/`enforceMayActAs`, `storesTenantRoles`.
- `RoleTable` — what each role may do (stage 4), a pure function.
- `CorePreconditions` — the structural rules (stage 3), can only forbid.
- `PermissionProvider` — SPI: `tenantRole(tenant, user)`, `projectRole(subject, tenant, project)`, `vetoes(subject, resource, action)`, `storesTenantRoles()`.
- `Resource` (sealed) — `Tenant`, `Project`, `Document`, `Setting`, `Session`, `ThinkProcess`, `Team`, `User`, `InboxItem`. Records carry the `name` foreign keys of their parents, never Mongo `id`.
- `Action` — `READ, WRITE, CREATE, DELETE, START, EXECUTE, ADMIN, IMPERSONATE`.
- `SecurityContext` — `record(subjectType, subjectId, tenantId, teams[], restrictedToProject)`. `SYSTEM` singleton for internal callers.

## 2. Roles

### 2.1 Tenant roles (totally ordered)

| Role | May (in addition to the role below) |
|---|---|
| `USER` | work in projects of which he is a member |
| `CREATOR` | create projects — becomes their project ADMIN in doing so |
| `ADMIN` | manage users and teams; full rights in **all** projects of the tenant (even without membership, also in foreign `_user_*` hubs) — **except** writing to `_tenant` |
| `TENANT_ADMIN` | the tenant configuration (everything under `_tenant`: AI providers + secrets, emergency stop, kit catalog, tool templates, MCP servers, lease definitions …); appoint TENANT_ADMIN |

Every authenticated user of a tenant holds at least `USER` — only the higher
roles are stored. Tenant roles go **only to users**, never to
teams; service accounts (`_` prefix) hold only `USER`.

### 2.2 Project roles (totally ordered) — the membership

| Role | May |
|---|---|
| `READER` | read (documents, sessions) |
| `MEMBER` | work: write, start and control sessions/processes |
| `ADMIN` | configure the project (`_vance/`, members), archive, delete, rename; `runAs`/`privileged` |

Project roles go to users **and teams**; the role of a user is the
strongest from own and team membership. Whoever creates a project becomes
its project ADMIN. System projects (`_tenant`, `_user_*`) have no
members — there the structure applies (§3.1).

### 2.3 Trust model ADMIN

ADMIN stands on the same **trust level** as a system administrator:
legally and organizationally one must trust him — or dismiss him.
Technically he may read and write everywhere in the tenant, except
writing `_tenant`. There is deliberately no action of its own for looking into
foreign sessions — READ on `Session` suffices. Whoever has to protect data from the ADMIN
(e.g. HR) gets a **tenant of their own**.

### 2.4 Open projects via teams

There is no tenant-wide membership. Whoever wants to open a project for everyone
enters a team (e.g. "all") as `MEMBER` — one entry instead of a
second kind of membership that every check would have to think of.

## 3. Check flow in `PermissionService.check`

```
1. Credential narrowing    forbids   a project-pinned token stays in its project
2. SYSTEM trust (R1)       allows    SYSTEM subject / WriteReason.SYSTEM
3. Core preconditions      forbids   structural rules (§3.1)
4. Role table              allows    roles from the provider × table (§3.2)
5. Provider veto           forbids   PermissionProvider.vetoes
```

Allowed is only what stage 4 allows and neither 1, 3 nor 5 forbids (or what
stage 2 lets through). If the provider throws, it is denied (fail-closed);
`tenantRoleOf` falls back to `USER` on an error — an outage of the
governor does not make normal work depend on high rights, but
also raises none.

Stage 1 reads `SecurityContext.restrictedToProject`. On the tool path this context does not arise from the
request, but from the `ToolInvocationContext`: `forToolSubject(ctx)` and `writeActor(ctx, path)` fold
`confinedToProject` in, the `ToolDispatcher` does the same. Whoever builds a tool context from `ctx.userId()` alone
loses the narrowing — `CredentialConfinementGuardTest` forbids that. The form `forToolSubject(tenantId, user)` stays
for acting on behalf of another person. Workflow runs carry the pin in the `StartRecord`
([workflows](workflows.md) §10a, [integration-tokens](integration-tokens.md) §3.2).

### 3.1 Core preconditions (stage 3)

| Target | Rule |
|---|---|
| every resource | Tenant boundary: a user never acts cross-tenant |
| Project `_tenant` | read: **no** precondition; everything else only `TENANT_ADMIN` |
| Path `_vance/…` in another project, writing | Project ADMIN or Tenant ADMIN |
| own hub `_user_<login>` | the owner holds it as Project ADMIN; a service account only as MEMBER (cannot rewrite its `_vance/` configuration) |
| foreign hub `_user_<other>`, every other `_` project | Tenant ADMIN |
| `User` resource or user-scoped `Setting` of another, not reading | his tenant role ≤ own (§5.2) |

`_vance` here is a **path prefix**, not a project name; the system **tenant**
`_vance` is unaffected. The reservation applies at the enforce points
(LLM tools/REST/WebDAV/script API); internal services write as SYSTEM.

### 3.2 Role table (stage 4)

"P-…" = project role, "T-…" = tenant role; a row is satisfied if
**one** entry applies.

| Resource | READ | WRITE / CREATE / DELETE / START / EXECUTE | ADMIN / IMPERSONATE |
|---|---|---|---|
| `Tenant` | T-USER | CREATE: T-CREATOR · WRITE/DELETE: T-ADMIN · START/EXECUTE: T-USER | T-TENANT_ADMIN |
| `Project`/`Session`/`ThinkProcess`/`Document` | P-READER, T-ADMIN (`_tenant`: anyone) | P-MEMBER, T-ADMIN | P-ADMIN, T-ADMIN |
| `Setting` project scope | like the project | like the project | like the project |
| `Setting` user scope | own user, T-ADMIN | own user, T-ADMIN | own user, T-ADMIN |
| `Setting` tenant scope | T-USER | T-TENANT_ADMIN | T-TENANT_ADMIN |
| `User` / `Team` | T-USER | T-ADMIN | T-ADMIN |
| `InboxItem` | assignee or team colleague of the assignee (R5), every action | | |

**Meaning of the tenant actions at call sites:** `Tenant READ` = member;
`Tenant START` = kick off work (session bootstrap, Fook message);
`Tenant CREATE` = create a project (project dialog, `project_create`, copy
project — plus ADMIN on the source); `Tenant WRITE` = manage members and projects
of the tenant (user/team management, list all projects,
change project groups); `Tenant ADMIN` = tenant configuration (models,
power, budgets, insights, OAuth, leases, kit catalog, tool templates, tenant data).

**R5 exists twice** — in `RoleTable` (WS gate via `Resource.InboxItem`)
and in `InboxAuthz#mayDecide` (`vance-brain`, REST). The module boundary enforces
that; change both or neither.

## 4. Provider

`PermissionService` injects **exactly one** `PermissionProvider`; 0 or >1 →
**boot fail** with a clear message. The guard applies in every context that
scans `vance-shared` — brain **and** anus.

- **Local provider** (`LocalPermissionProvider`, core) — reads
  `role_assignments` via `RoleAssignmentService`. Registered via the
  auto-configuration `LocalPermissionProviderConfiguration`
  (`@ConditionalOnMissingBean(PermissionProvider)`), so it steps aside as soon as
  an addon brings another provider. `storesTenantRoles() = true`, no
  veto.
- **Governor** (EE addon) — maps the roles of a company system onto the
  Vance roles and may additionally forbid (e.g. block documents or settings
  for certain roles). It delivers **only tenant roles**;
  project memberships stay in Vance. `storesTenantRoles() = false` —
  Vance then rejects changing tenant roles.
- **One provider per instance.** SaaS instance = local roles; enterprise with
  governor = instance of its own.
- **Caching.** Roles are cached with a short TTL (local: 45 s per scope via
  `TtlTenantCache`, local changes invalidate immediately, no
  cross-pod invalidation). A revoked role therefore takes effect only after the
  TTL expires — with a governor after its cache duration.
- **No emergency access of its own.** A misconfigured governor cannot
  lock anybody out via anus: anus acts as SYSTEM (stage 2). If the
  governor fails, everyone is `USER`.

**Test exceptions:** `RecordingPermissionProvider` (`vance-shared`) makes everyone
TENANT_ADMIN and leaves the verdict to the test via the veto. In
`qa/ai-test`, `AitestAllowAllPermissionConfig` (test classpath only,
before the local auto-configuration) registers a provider with maximum roles;
`PermissionDenialE2ETest` excludes it and checks against the real local
provider.

## 5. Where roles are queried directly

Exhaustive — everything else goes via `check(Resource, Action)`:

- **Role assignment** (`RoleAdministrationService`, §5.1).
- **Own roles for the web UI:** part of `GET /brain/{tenant}/me[?project=]` (`MeDto.tenantRole`/`projectRole`, [web-ui](web-ui.md)). Admin tiles appear only with a matching role **and** matching `WebUiLevel`. `WebUiLevel` is a display preference, not a role.
- **Bootstrap** (`RoleBootstrap`, §8).
- **No privilege escalation via foreign identities** (§5.2).
- Stages 3 and 4 in the `PermissionService` itself.

### 5.1 Assignment rules

`RoleAdministrationService` is the one place with the rules — REST, the
approval of role requests and anus all go through it:

- **Authority:** tenant roles need `Tenant WRITE` (ADMIN), memberships ADMIN on the project.
- **Nobody above themselves:** assign no tenant role above one's own, change no role of someone who stands above.
- **The last TENANT_ADMIN stays:** demoting him is rejected — also for the operator.
- **Tenant roles only for persons:** not to teams, service accounts only `USER`.
- **Only what exists:** a role names an existing user, an existing team or project — otherwise whoever gets the name later inherits it. System projects have no members. Therefore deleting **and** creating a user or team clears its roles and open role requests (`UserLifecycleListener`/`TeamLifecycleListener` → `RoleBootstrap`).
- **External tenant roles stay external** (`storesTenantRoles() = false`).

Violations throw `RoleAssignmentException` (REST: 404 for unknown things, 409 for
rule breaches); missing authority `PermissionDeniedException` (403).

### 5.2 No privilege escalation via foreign identities

The assignment rule checks only which role someone **holds**. `_tenant` however is
only as tight as the ways in which someone **acts as another user** who
is already TENANT_ADMIN. Rule: **nobody acts as or on someone
whose tenant role lies above one's own**
(`PermissionService.mayActAs`).

| Way | Check |
|---|---|
| `runAs` in a privileged scheduler/hook/event | on writing (`DocumentService.enforceExecutionIdentity`): role of the old **and** the new `runAs` ≤ own |
| Execution identity without `runAs` — the creator (`createdBy`) | on writing an executable document: role of the creator ≤ own |
| User management (password, status, deleting, user-scoped settings) | core precondition on `User`/`Setting(user)` (§3.1) |
| foreign hubs | no way of its own — a hook there runs as its creator or with `runAs` |

Which documents are executable and which `runAs` they declare is known to
the loaders themselves (`RunAsReader`: `UrsaSchedulerLoader`, `UrsaEventLoader`,
`UrsaHookLoader`); the document layer parses nothing. Checked under the
real subject, never under `WriteReason.SYSTEM`. If an author is later
demoted, his document keeps running — whoever demotes can delete it.

"On writing" means every way in which the content or location of a document
arises: create, replace content (text and binary), restore a version
(the `runAs` of the old version is checked), fetch from the trash and
move. For move and restore the **target path** counts —
`_vance/` rule (`CREATE` at the target), `privileged` gate and identity rule —
otherwise a harmless location would be the detour into an executed one.

## 5a. Write-actor contract: *input* vs. *policy*

Every `DocumentService` write takes a `WriteActor` = (`subject`, `reason`).
The authorization belongs to the `PermissionService` (§3); the call site however has a
non-delegable duty: **to deliver an honest authorization *input*** — who acts (`subject`) and
which character the write has
(`reason`).

**`reason` triage (hard):**

- **`WriteReason.SYSTEM`** only for **truly internal plumbing with a code-determined path** — migration, bootstrap, lifecycle logs (`_vance/logs/…`), Slart recipe persist, kit install, scheduler/OAuth controller. Stage 2 lets that through before roles are looked at. **Only server code can build a SYSTEM-reason actor.**
- **`WriteReason.USER`** for **every write whose target path comes from the caller** — LLM tools, REST, WebDAV, script API (`vance.documents.*`), template apply with a user-chosen target, addon editors. The actor carries the **real subject** (user + teams, via `SecurityContextFactory.forToolSubject` → `null userId` ⇒ `SecurityContext.SYSTEM` for headless/scheduler runs).

**Dedicated authoring of a `_vance/` namespace (pattern):** the `scheduler_set`/`hook_set`/`event_set` tools and the scheduler/hook REST controllers explicitly `enforce` **Project ADMIN** and then write `WriteActor.system(subject)` (keeping the real subject for the audit). The `privileged` gate and the identity rule (§5.2) nevertheless check under the real subject.

**Anti-pattern:** a user-driven write that passes `WriteActor.SYSTEM` through **without a check of its own** because it is "convenient" — that bypasses `_vance/` protection, lock and `privileged`. Criterion: *is the target path code-fixed or caller-controlled?* Caller-controlled ⇒ `USER`, except for a dedicated `_vance/` authoring tool with its own ADMIN check.

## 6. Privileged documents & `runAs`

Scheduler, hook and event documents can carry a `runAs: <user>`, so that
the spawned process runs under a foreign identity — a privilege escalation
**via configuration**. Safeguard:

- `$meta.privileged: true` is seeded onto `DocumentDocument.privileged` on creation (analogous to `$meta.lockedForInitial`).
- **`runAs` is honored only if the persisted source document is `privileged`.** The Ursa loaders silently drop a `runAs` from a non-privileged document; without `runAs` the document runs as its creator.
- **Creating or changing a privileged document** needs `Document ADMIN` (Project ADMIN) — checked under `WriteReason.USER`, also on the SYSTEM channel of the authoring tools.
- **Who may run as whom** is regulated by §5.2.

Code-internal `runAs` in Java is the `SecurityContext.SYSTEM` mechanism —
no check, no flag. The action `IMPERSONATE` is the abstract verb for it
(table: like ADMIN); it stands separately so that a governor can forbid it independently.

## 7. Enforcement points

Inbound layers call `enforce`, services trust their callers. Wired up
are among others: document REST (per-doc READ/WRITE/CREATE), project/tenant admin
(§3.2), Damogran compose (`Project WRITE/READ`), Office (`Document WRITE` before
token issuance), execution (cross-project scope guard in the `ExecutionRouter` +
tail/kill), cross-project spawn (`Project START`), Trillian session send
(`Session EXECUTE`), kit tools (`Project WRITE/READ` on the target project),
tool template apply (`Project ADMIN` on the target project, symmetric to the
REST twin `ToolTemplatesAdminController`), inbox
REST+WS (`InboxItem` READ/WRITE, R5), role management (§8) and the central
`ToolDispatcher` (`EXECUTE` on the deepest scope resource, with a
team-resolved subject). The doc tools check at the resolution point:
path accesses `Project READ` in `EddieContext.resolveProject`, accesses **by
document ID** `Document READ` in `EddieContext.requireReadableById`.

The tool path resolves team memberships via a short-TTL cache
(`ToolDispatcher`), cross-scope tool actions via
`SecurityContextFactory.forToolSubject(...)`.

## 8. Storage, bootstrap & management

**Storage.** `role_assignments` (`RoleAssignmentDocument`, core), key
`(tenantId, scopeType, scopeId, subjectType, subjectId)` → exactly one role per
subject and scope; `tenantRole` for scope TENANT, `projectRole` for PROJECT.
Additive only, no deny entries. `createdBy` is who last set the role
(`bootstrap` for seeds).

**Bootstrap** (`RoleBootstrap`, writes without assignment rules, idempotent):

- **Tenant bootstrap admin** → TENANT_ADMIN (`BootstrapBrainService` for Acme, anus setup wizard for the first user of a tenant — the "root account").
- **Project creator** → Project ADMIN (`ProjectLifecycleService.create`).
- **Trillian account** → MEMBER in the project of the control session; a deliberately set entry is not overwritten.

- **`_user_<login>` hub** → owner rule (§3.1), no entry needed.

**Management:**

- **REST** — `/brain/{tenant}/admin/roles/tenant` (GET list, PUT `/{user}` with `TenantRoleSetRequest`; `USER` removes the entry) and `/brain/{tenant}/admin/roles/projects/{project}` (GET, PUT `ProjectRoleSetRequest`, DELETE `?subjectType&subjectId`).
- **Web UI** — tenant role in the user management (`users.html`, card "Tenant role", offers only roles up to one's own); members in the project tab of the settings (`ProjectMembersSection`, hidden for non-admins).
- **LLM tools** — `role_list` (ADMIN of the scope); `role_grant`/`role_revoke` change directly within one's own authority and beyond that become a **request** (§8b); `role_request_grant`/`role_request_revoke` always only request.
- **anus** — `role list|show|set|remove` (operator, SYSTEM; the structural rules apply), runs headless via `--sudo`.

## 8a. Account lifecycle: roles follow the name, not the document

A role is keyed on `(tenant, username)`, not on the Mongo ID — so it
does **not** disappear with the user document. And names come back:
service accounts follow a scheme (`_trillian-void-a7f3`), human logins
are reused. A TENANT_ADMIN role left lying around would be **silently**
inherited by the next account of the same name.

The seam is **`UserLifecycleListener`** (`vance-shared`) —
`onUserCreated`/`onUserDeleted`. `RoleUserLifecycleListener` calls in both
cases `RoleBootstrap.revokeAll`: roles gone, role requests on the name
expired.

- **Both ends, not only `delete`.** Whoever cleans up at create makes inheriting impossible *without* having to prove that the delete path ever ran.
- **The halves fail differently.** `onUserDeleted` runs **before** the removal, an exception **aborts the deletion**; `onUserCreated` runs after the insert, an error is logged.
- **First create, then seed.** The create listener would wipe a seed before the account — all seeding paths seed after the create.

`RoleBootstrap.revokeAll` stays for cleaners **without** a user document
(`TrillianSessionLifecycleHook`, `TrillianProjectDataHandler`); idempotence is
mandatory. For `user/project inspect|delete|rename`,
`RoleSubjectUserDataHandler` (OWNED — roles go or move along),
`RoleAuthorUserDataHandler` (RECORD — who assigned) and
`RoleScopeProjectDataHandler` (memberships follow the project) provide the data.

## 8b. Role requests

An agent changes roles with the authority of the calling user — and thereby never
beyond it: nobody assigns a tenant role above their own, nobody
changes someone with a stronger one, and a project membership needs
ADMIN on the project (`RoleAdministrationService`). What fails there because
it exceeds one's own authority (`PermissionDeniedException` or
`RoleAssignmentException.Kind.BEYOND_AUTHORITY`) automatically becomes a **request**
in `role_grant`, `role_revoke` and `account_create`
(`RoleChangeSupport`). All other rejections (last TENANT_ADMIN,
service account, unknown name, external tenant roles) stay errors — a
request would fail there at the decider too.

Thus the injection protection, formerly called "never directly", stays limited to
what is necessary: an agent reading foreign text cannot achieve with a direct
tool anything that the user could not do themselves in the settings.
What goes beyond that is decided by a human.

`role_request_*` and
`user_project_request` (Trillian) always only request. They write a `RoleRequestDocument`
(`role_requests`) and create an inbox item (`APPROVAL`, never `LOW`) for someone
who may decide (Project ADMIN, otherwise Tenant ADMIN; for TENANT_ADMIN
only a TENANT_ADMIN). Only the approval executes `RoleRequestEffect` — as
the answerer, through `RoleAdministrationService`, so with their authority
and all rules at the time of the decision. Identical open requests are
reused; undecided ones expire after seven days
(`RoleRequestExpirySweeper`). The stated reason is shown as an unconfirmed
claim, never as system text.

## 8c. Agent tools for accounts, teams and roles

For tenant admins, Eddie manages accounts, teams and roles via tools. They
check like the REST controllers and always act as the calling user.
Without a user (headless) they are rejected instead of running as SYSTEM, likewise from
a process pinned to its project (`AdminToolSupport`). All tools are
`deferred`, labels OPERATOR/EXECUTIVE. Manual: `_vance/eddie/manuals/accounts-teams.md`.

| Tool | Right | Quota / protection |
|---|---|---|
| `account_list`, `account_describe` | `Tenant WRITE` (`account_describe` for the own account without) | without `_vance-*` and tombstones; shows tenant role, own project roles, teams + their project roles |
| `account_create` | `Tenant WRITE` | Seats; persons only; **no password** (chat history, export, provider) — login via settings or SSO; optional `tenantRole`/`projectRoles` via `RoleChangeSupport`, every role reports its result, a rejected one does not undo the account |
| `account_update` | `User ADMIN` | title/email only |
| `account_disable` / `account_enable` | `User ADMIN` | never the own account; enable checks the quota of the account kind. Deleting stays anus (`user delete`) |
| `team_create` | `Tenant WRITE` | team quota; members must exist |
| `team_update` | `Team ADMIN` | title/`enabled`, enabling checks the quota; never changes the member list |
| `team_delete` | `Team ADMIN` | name twice (`confirmName`); reports the projects whose membership lapses |
| `team_member_add` / `team_member_remove` | `Team ADMIN` | atomic (`$addToSet`/`$pull` in `TeamService`), otherwise a read-modify-write loses parallel changes |
| `role_grant` / `role_revoke` | as §8 | direct or request (§8b); revoking a tenant role sets `USER` |

`team_member_add` acts directly, although a member inherits the project roles of the
team: `Team ADMIN` is Tenant ADMIN, and he has full rights in
every project anyway.

## 9. Transition from the former simple auth

No automatic migration. The old collection `permission_grants` is no
longer read; after the switch the operator assigns the roles via anus
(`role set`), first at least one TENANT_ADMIN per tenant. Until then
every user is `USER` without membership. Orientation: tenant grant `ADMIN` →
TENANT_ADMIN; project grants `ADMIN`/`WRITER`/`READER` → `ADMIN`/`MEMBER`/`READER`;
tenant-wide WRITER/READER → memberships per project or a team containing
everyone.

## 10. Non-goals

Deliberately excluded: user-defined roles, per-document ACLs,
field/attribute-level rights, deny entries in the local storage (prohibitions
come only from the provider veto), role expiry, cross-tenant rights, a provider
per tenant, an operator role in the model, session/process-granular rights.
The `document-lock` (`lockedFor`) stays orthogonal — soft edit protection,
not authorization.
