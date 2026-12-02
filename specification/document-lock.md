# Vancetope — Document Lock

> A soft, voluntary edit-protection mechanism per document. Every document carries a `lockedFor: Set<WriterRole>` with the blocked writer classes (`AI`, `USER`, `KIT`); a write attempt by a blocked class is rejected by the `DocumentService`. The lock is orthogonal to the real rights system — it catches accidents, not malicious access. Every participant can release it at any time.
>
> See also: [document-versioning](document-versioning.md) | [documents-channel](documents-channel.md) | [kits](kits.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Vancetope documents are written by many actors: human in Cortex / Foot, LLM via document tools, scripts via `vance.documents.write`, engines, kit apply on import. The **rights system** (tenant/project membership, role) remains untouched by this — it regulates **who may access** a document at all. Here it is about the orthogonal question: **should a certain document catch accidental write accesses, although the writer is allowed in principle?**

Typical triggers:

- **Kit import:** skills, manuals, recipe files from a kit should not be overwritten by the LLM when it gets "creative" during the session.
- **User fork:** the user has heavily adapted a kit default and wants to protect against future kit updates — but keep working on it themselves.
- **Operator freeze:** an audit/contract document should not be changed accidentally by a human; but kit apply may refresh it if the template was upstreamed.
- **Full freeze:** a note marked "done" — nobody touches it without an explicit unlock.

**Soft lock:** every participant (human via UI, LLM via own tool, kit operator via CLI flag) can release the lock if they make the conscious decision. There is no master override hierarchy, no cryptographic locking. That is intentional — Vancetope data should stay repairable at any time.

## 2. Data model

### 2.1 WriterRole enum

Three writer classes, in `vance-api`:

```java
public enum WriterRole {
    AI,     // LLM/tools, engine spawns, script API
    USER,   // manual user write (Cortex save, Foot, REST PUT /content)
    KIT     // KitApplyService on install/update
}
```

The roles are **independently selectable** — no auto-add logic, no "if X then also Y" magic. The user marks what they want to lock, the server stores exactly that. Common meaningful combinations:

| `lockedFor`        | Meaning                                              |
|--------------------|------------------------------------------------------|
| `{}`               | no lock (default)                                    |
| `{AI}`             | AI protection: kit default the LLM should not touch  |
| `{AI, USER}`       | Operator freeze: only kit apply still refreshes      |
| `{AI, KIT}`        | User fork: user edits, kit/AI stay away              |
| `{AI, USER, KIT}`  | Full freeze: nobody writes any more                  |

Other combinations (`{USER}`, `{KIT}`, `{USER, KIT}` without AI) are also permitted — even if semantically unusual.

### 2.2 Persistence — live state vs. initial hint

**Live, authoritative** on `DocumentDocument` (`vance-shared`):

```java
@Builder.Default
private Set<WriterRole> lockedFor = EnumSet.noneOf(WriterRole.class);
```

The field is live state in the Mongo record, **not** part of the file content. Every user/LLM action changes only this value. Migration: missing ⇒ empty set, no backfill action needed.

**Initial hint** in the `$meta` header of the file (optional, markdown only):

```yaml
---
$meta:
  lockedForInitial: [AI, KIT]
---
# Skill: Threat Modeling
…
```

Behavior:

- On document create, `DocumentDocument.lockedFor` is seeded once from `$meta.lockedForInitial` (via `DocumentService.parseLockedForInitial`).
- On later writes the field is **read but ignored** — user toggles do not travel back into the file content.
- Different field names (`lockedFor` vs. `lockedForInitial`) make it immediately visible in a diff: one is a seed, the other live state.
- YAML and JSON `$meta` strategies drop list values on parsing — header content lands as `Map<String,String>`. For these formats `$meta.lockedForInitial` therefore does **not** seed; the kit manifest override (`documents: [{path, lockedForInitial}]`) is the fallback.

### 2.3 API surface

`DocumentDto` (in `vance-api`) carries the field as a sorted array:

```typescript
interface DocumentDto {
  …
  lockedFor: WriterRole[];
}
```

TS generation produces `WriterRole` as a real enum (`WriterRole.AI` etc.); sets serialize stably via `EnumSet` iteration order.

## 3. Enforcement

### 3.1 WriterIdentity → WriterRole mapping

The `DocumentService` maps an inbound `WriterIdentity` (with `editorId` / `userId` / `displayName`) to the `WriterRole` of the writer:

| `WriterIdentity.editorId` | → Role |
|---------------------------|---------|
| `_kit` (sentinel `EDITOR_ID_KIT`) | `KIT` |
| `_tool` (sentinel `EDITOR_ID_TOOL`), null | `AI` |
| any other ID (real client UUID) | `USER` |

`DocumentService.KIT_IDENTITY` and `TOOL_IDENTITY` are the ready-made sentinel records. `KitApplyService` calls all document writes with `KIT_IDENTITY`; LLM tools use `TOOL_IDENTITY`; REST controllers build the identity from JWT + `X-Editor-Id` header — see `documents-channel.md` §Writer identity.

### 3.2 Check matrix

`DocumentService.requireWriteAllowed(doc, identity)` is the central gate, called in every mutating method (`replaceContent`, `update`, `delete`, `trash`):

```
lockedFor contains →   AI                | USER              | KIT
─────────────────────┼───────────────────┼───────────────────┼───────────────────
Writer role: AI     | DocumentLocked    | OK                | OK
Writer role: USER   | OK                | DocumentLocked    | OK
Writer role: KIT    | OK                | OK                | DocumentLocked
```

The `DocumentService.DocumentLockedException` (inner class) carries `blockedRole` + `lockedFor` (defensive copy, unmodifiable). A user-driven REST lock change does **not** run through this check — otherwise a locked document could never be unlocked. `setLockedFor(id, roles)` writes only the `lockedFor` field, no content.

### 3.3 Error behavior — three surfaces

**REST.** `@ExceptionHandler` in the `DocumentController` maps `DocumentLockedException` to HTTP 409 with a structured body:

```json
{
  "error": "document_locked",
  "blockedRole": "USER",
  "lockedFor": ["AI", "USER"],
  "message": "Document is locked against USER writes (lockedFor=[AI, USER])"
}
```

The web UI catches this and can offer a "Document is locked — unlock first?" action.

**LLM tools.** The `ToolDispatcher` has a specific catch for `DocumentLockedException` and translates it into a `ToolException` with a clear `document_locked:` prefix:

```
document_locked: write blocked because the document's lockedFor set
contains USER (full set: [AI,USER]). Ask the user to unlock via the
document properties panel, or call doc_lock_remove if you have
a clear reason.
```

This way the model sees a recognizable signal instead of a generic "Tool failed: …" wrapper and can decide whether to ask the user or unlock itself.

**Kit apply.** The `KitInstaller` catches `DocumentLockedException(KIT)` per file and treats it as skip-with-log: the individual document stays unchanged, other files of the same kit update run through normally. Skipped paths land in `KitOperationResultDto.documentsSkipped` and are visible in the op report.

## 4. Lock mutation

### 4.1 REST

```
PATCH /brain/{tenant}/documents/{id}/lock
Body: { "lockedFor": ["AI", "KIT"] }
```

Deliberately an endpoint of its own, **not** part of `PUT /documents/{id}` — prevents a single write call from accidentally changing content **and** lock status at the same time. The body is `DocumentLockRequest` (in `vance-api`); `null`/empty `lockedFor` clears the lock. The response is the fresh `DocumentDto`.

### 4.2 LLM tools

Three tools in the document tool set:

- **`doc_lock_set(documentId, lockedFor)`** — complete reassignment. An empty array clears the lock.
- **`doc_lock_add(documentId, role)`** — add one role. No-op if already in.
- **`doc_lock_remove(documentId, role)`** — remove one role. No-op if not in.

All three tools write via `DocumentService.setLockedFor(...)`, which itself is not blocked by the lock check (otherwise no way to unlock). There is **no** "reason" requirement when removing roles — the three roles are independent and the user is pointed to this via the tool description.

### 4.3 Web UI

`DocumentPropertiesPanel` in Cortex shows three independent checkboxes (`AI` / `USER` / `KIT`) with hover tooltips ("Block LLM / tool writes", "Block manual user writes", "Freeze against kit-apply updates"). No UI magic — boxes are freely selectable. Lock changes are persisted together with title/tags/MIME/color via the single "Save properties" button; internally the save fires first the `PATCH /lock` and then the `PUT /documents/{id}`, if both are dirty.

`VLockBadge` (in `packages/vance-face/src/components/`) renders in the tab header next to the path a 🔒 icon with compact role initials (e.g. `A·K` for `{AI, KIT}`) plus tooltip "Locked against: AI, KIT". An empty `lockedFor` does not render the badge at all.

**USER lock and code editor.** If `USER ∈ lockedFor`, the `DocumentTabShell` passes the `CodeEditor` in `readOnly` mode to the user tab — the edit view is still shown (the user can read, syntax highlighting stays, notes visible), but keystrokes are dropped at the CodeMirror level. Save is additionally caught by the 409 from the server. Typed-model views (ChecklistView, MindmapView, …) currently have **no** general lock gating — follow-up.

## 5. Kit apply

With the `$meta.lockedForInitial` seed from §2.2 the seed side is trivial. The actual effect of a `KIT` entry in the lock set shows on re-apply:

| Apply state                                  | Behavior                             |
|----------------------------------------------|--------------------------------------|
| Document does not exist                      | Create + seed from `$meta.lockedForInitial` |
| Exists, `KIT ∉ lockedFor`                    | Content is overwritten; `lockedFor` stays |
| Exists, `KIT ∈ lockedFor`                    | Write skipped; path in op report `documentsSkipped` |

The lock level **does not migrate** from a kit update to existing documents — if the kit author changes their `$meta.lockedForInitial` between two versions, only new installations see the new seed. A force reset to kit defaults requires an explicit operator command (planned: `wb kit apply --reset-locks --force`; not yet implemented).

**Binary files** (PDFs, images, …) carry no `$meta` header. Optional fallback in the kit manifest:

```yaml
documents:
  - path: assets/cheatsheet.pdf
    lockedForInitial: [AI]
```

Deliberately the same field name as the `$meta` key, so that the mental mapper fits.

## 6. What the lock does NOT do

- **No rights model.** Tenant/project membership and action permissions remain the only authorization sources. A user without write permission still fails at the permission check, completely independent of the lock.
- **No cryptographic locking.** An operator with Mongo access can set/clear the field directly. That is intentional — the lock is meant to block accidents, not to prevent disaster recovery.
- **No document delete protection at system level.** Garbage collection (e.g. `_chatbox/...` expiry, session cleanup) runs today via `delete(id)` with `TOOL_IDENTITY` → `AI` role. A user who absolutely wants to freeze a session workspace can set a `USER` lock, but cleanup would then no longer be able to clean it up. If the need becomes real: a fourth `SYSTEM` role as bypass.
- **No inheritance across directory hierarchies.** Locks are per document. Pattern-based locks (e.g. `_vance/manuals/*` as a group) are out of scope for v1.
- **No audit log for lock changes.** `document_archives` (see `document-versioning.md`) will archive the lock level along later if the need arises — currently there is no who/when trace.
- **No time-based auto-unlock.** Locks stay until they are removed manually.

## 7. Implementation references

| Layer | File |
|-------|-------|
| Enum | `vance-api/.../api/documents/WriterRole.java` |
| DTOs | `vance-api/.../api/documents/DocumentDto.java`, `DocumentLockRequest.java` |
| Document field | `vance-shared/.../document/DocumentDocument.java` (`lockedFor`) |
| Service gate | `vance-shared/.../document/DocumentService.java` — `requireWriteAllowed`, `setLockedFor`, `writerRoleOf`, `normalizeLockedFor`, `parseLockedForInitial`, `DocumentLockedException`, `KIT_IDENTITY` |
| REST | `vance-brain/.../brain/documents/DocumentController.java` — `updateLock`, `handleDocumentLocked` |
| LLM tools | `vance-brain/.../brain/tools/document/DocLock{Set,Add,Remove}Tool.java` |
| Tool dispatcher | `vance-brain/.../brain/tools/ToolDispatcher.java` — `document_locked:` translation |
| Kit apply | `vance-brain/.../brain/kit/KitInstaller.java` — skip-on-KIT + `documentsSkipped` report |
| Web UI | `vance-face/.../cortex/components/DocumentPropertiesPanel.vue`, `DocumentTabShell.vue` (USER read-only), `components/VLockBadge.vue` |
| Tests | `vance-shared/.../test/.../document/DocumentLockTest.java` |
