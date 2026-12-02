# Vancetope — Document Review

> Who wrote the content of a document last, and has a human checked it since? Every document carries a `reviewState` that the `DocumentService` sets centrally on every content write — regardless of whether anybody has switched on an approval process. The fact itself is always recorded and displayed; only the release of unapproved documents hangs on a setting.
>
> See also: [document-lock](document-lock.md) | [document-versioning](document-versioning.md) | [documents-channel](documents-channel.md) | [web-ui](web-ui.md) | corporate-design

---

## 1. Purpose

Documents are written by humans and by AI. Before a document goes outward (to a customer, into a foreign system), one wants to know whether a human has looked at it after the last AI change. This concept answers exactly this question — and only it. It is **not** an access lock (for that: [document-lock](document-lock.md)) and **no** lifecycle (for that: `DocumentStatus` `ACTIVE`/`ARCHIVED`).

The state is **always** written. Thus an approval process can be switched on at any time without the history being missing.

## 2. Data model

`ReviewState` (enum in `vance-api`, `@GenerateTypeScript("documents")`), on `DocumentDocument.reviewState`:

| Value | Meaning |
|---|---|
| `UNKNOWN` | Origin not known: legacy stock, foreign sources (mounts), kit content. Claimed neither as human nor as AI. |
| `HUMAN` | Written by a human, never touched by an AI since. |
| `AI_EDITED` | Last touched by an AI; no human has approved since. |
| `REVIEW_REQUESTED` | Approval requested. |
| `APPROVED` | A human has approved exactly this content. |
| `REJECTED` | A human has rejected. |

- A **state field**, orthogonal to `status` and `lockedFor`.
- **Legacy stock:** no stored value counts as `UNKNOWN` (`DocumentDocument.effectiveReviewState()`); there is no migration. The display thus claims nothing about documents whose origin was not recorded.
- `DocumentDto` and `DocumentSummary` carry `reviewState` (never `null`, default `UNKNOWN`). The field is not writable via `PUT /documents/{id}`.

## 3. State rule

The rule lives in **one** place (`DocumentReviewPolicy`) and is pure and stateless. `DocumentService` calls it from the write paths that change what a recipient would get to see. The role of the writer comes from `writerRoleOf(WriterIdentity)` — the same derivation as with the soft lock (`AI`, `USER`, `KIT`).

New document:

| Writer | Start state |
|---|---|
| `AI` | `AI_EDITED` |
| `USER` | `HUMAN` |
| `KIT` | `UNKNOWN` — the content was not written here by a person |

Content change of an existing document:

| Writer | from | to |
|---|---|---|
| `AI` | any (also `APPROVED`) | `AI_EDITED` |
| `USER` | `HUMAN` | `HUMAN` |
| `USER` | `UNKNOWN` | `UNKNOWN` — editing does not clarify the origin; only an approval leads out |
| `USER` | `AI_EDITED` | `AI_EDITED` — editing is no approval |
| `USER` | `APPROVED` | `HUMAN` — the approval applied to the old content |
| `USER` | `REVIEW_REQUESTED`, `REJECTED` | `AI_EDITED` — the origin of the content is not recorded here, the cautious reading applies |
| `KIT` | any | unchanged |

### 3.1 Which paths count

What matters is whether the **content** (or its presentation) changes, not which method was called.

| Path | Changes the state? |
|---|---|
| `create` (all overloads) | yes — start state from the identity |
| `replaceContent` | yes, only if content or mime change (no-op writes move nothing) |
| `replaceBinaryContent` | yes, only if the bytes or the mime change |
| `update` | yes on a changed inline text, title or mime type; no on tags, path and the maintenance flags |
| `restoreArchive`, "restore as a new document" | yes — state from the archived version (§3.4), not from the restoring person |
| `setKind` | yes, only on a changed kind — changes how the content is read and rendered; decided by the writer (without identity as AI) |
| Color, notes, lock, summary, RAG flags, claim/release, deep review cache | no |
| Trash, delete | no (lifecycle) |

The auto summary and the other background maintenance paths run past the `DocumentService` via direct updates and never touch the state.

### 3.2 Identity without an editor id

A write without an editor id counts as `AI` (`writerRoleOf`). The REST controller therefore creates new documents with a human identity of its own (`_rest`), so that a document created via the UI or the REST API starts as `HUMAN`. Tool, script and scheduler paths use `TOOL_IDENTITY` and thus count as AI.

### 3.3 Derived documents

Duplicating, copying into another project and the PDF export inherit the origin of the source (`DocumentReviewPolicy.forDerivedCopy`, as an explicit start state to `create`): `AI_EDITED`, `REVIEW_REQUESTED` and `REJECTED` → `AI_EDITED`; `UNKNOWN` → `UNKNOWN`; `HUMAN` and `APPROVED` → `HUMAN` (an approval belongs to the source and is not copied along). Otherwise an AI or foreign document could be turned into a seemingly human one by "duplicate".

### 3.4 Restored versions

The archive (`document_archives`) writes the `reviewState` of the version **along**, in both archiving paths (`archiveCurrent` on overwrite, `archiveSnapshot` on "create version now"). On restoring the same rule applies as for copies (`DocumentReviewPolicy.forRestoredVersion` → `forDerivedCopy`): the content was not written by the restoring person, it keeps its origin.

| State of the archived version | after restoring |
|---|---|
| `AI_EDITED`, `REVIEW_REQUESTED`, `REJECTED` | `AI_EDITED` |
| `HUMAN`, `APPROVED` | `HUMAN` — an approval belonged to the state at that time and is not brought back |
| `UNKNOWN` | `UNKNOWN` |
| no state stored (archives from before the feature) | `UNKNOWN` |

The current version that is overwritten in the process is archived first with **its** state — an "undo" brings it back together with its state. Without this rule an approved document would stay `APPROVED` although its content has become a different one, and an old AI version could come back as human text.

## 4. Display

The state appears as an icon (Lucide, vocabulary `review-*` in `@vance/components`):

| State | Icon | Tooltip (`en.ts`) |
|---|---|---|
| `UNKNOWN` | Question mark | Origin unknown |
| `HUMAN` | Face | Written by a person |
| `AI_EDITED` | Robot | Last edited by AI, not yet reviewed |
| `REVIEW_REQUESTED` | Clock | Waiting for approval |
| `APPROVED` | Check mark | Approved by a person |
| `REJECTED` | Cross | Rejected |

Places:

- **Document list** of the documents page: a column of its own "RS" (review status, tooltip "Review status") between name and kind.
- **Cortex:** in the head of the document tab, next to the lock badge.

The origin (`UNKNOWN`, `HUMAN`, `AI_EDITED`) is **always** displayed; a mode setting concerns only the approval process and the release of unapproved documents, never the display. The shape carries the meaning (never color alone); tooltip and `aria-label` name the state. Shared component: `VReviewBadge` (`vance-face/src/components`). The tab in Cortex takes over the state after every save from the server response.

## 5. Approval

A human approves or rejects the content of a document. Both run via **one** service path and **one** endpoint, for a single document as for a selection.

### 5.1 Service

`DocumentService.decideReview(id, decision, comment, identity, actor)` with `ReviewDecision` `APPROVE` / `REJECT`:

- **Only a person decides.** An identity that maps to `AI` or `KIT` (no editor id, tool, script, kit) is rejected with `ReviewDeniedException`. There is no agent tool for approving.
- Otherwise the caller needs `WRITE` on the document (`PermissionService`, as with every write).
- State afterwards: `APPROVED` or `REJECTED`, from any starting state.
- **Evidence** (`DocumentReview`, `DocumentDto.review`): who, when, SHA-256 of the content, comment (trimmed, empty = none). It stays standing when later writes reset the state, until the next decision replaces it.
- **Bound to the content:** the hash is computed before writing, and the update is tied to the current `storageId`. If someone writes in between (every content write replaces the blob), the update hits nothing, and it ends in `ReviewContentChangedException` — nothing is recorded for content that nobody has looked at.
- Review is metadata: it moves neither `updatedAt` nor does it count as a content write.

### 5.2 Endpoint

`POST /brain/{tenant}/documents/review` with `DocumentReviewRequest` (`ids`, at most 1000, `decision`, optional `comment`). Every ID is decided on its own and reported in the `DocumentReviewResponse` (`ReviewOutcome`: `DONE`, `DENIED`, `NOT_FOUND`, `CHANGED`, `FAILED`, plus `done`/`failed`); a refusal does not stop the others. Duplicate IDs count once; a document of another tenant is `NOT_FOUND`. The controller passes the human identity from §3.2.

### 5.3 Surface

- **Cortex:** tab "Review" in the document settings — state, last decision (who, when, comment), comment field, "Approve" / "Reject". It takes effect immediately and does not wait for "Save properties". The tab head takes over the new state.
- **Document list:** in the selection bar "Approve" and "Reject" with a confirmation dialog (optional comment). Only documents count, selected folders do not. Afterwards the list reloads and reports how many decisions were recorded and why others were not.

The actions are always available; the setting (§7.2) concerns only the release.

## 6. Requesting approval

An agent can ask a human for approval, but never approve itself.

- **Tool `doc_review_request`** (deferred, label `worker`): `path` or `id`, optional `note`. It sets the document to `REVIEW_REQUESTED` (`DocumentService.requestReview` — whoever has `WRITE` may ask; also an agent) and creates an **approval entry** in the inbox of the person for whom the session works. Without such a person (headless) the tool gives an error. If a request is already open, it does not create a second one. If the document is already approved on the current content, there is nothing to request.
- **The answer is the decision.** The entry carries an inbox effect (`DocumentReviewEffect`, `effectType` `document-review`, `effectRef` `<documentId>@<content hash>`). "Yes" calls `decideReview(APPROVE)`, "No" `REJECT` — as the answering person, with their rights, not as the system. Only a person decides: an auto-answer or abstention triggers no effect, a missing answerer is rejected.
- **Bound to the content.** If the content has changed since the request, the answer is **not** applied; the entry stays answered and the failure is noted on it. The agent has to ask again after writing — an approval via an old question on unseen content would be pointless.
- **Display of the facts.** `describe` delivers to the decider the document, current state and whether the content is unchanged since the request — from the document itself, not from the text of the entry that the agent wrote.
- The person can instead decide at any time in the Cortex tab "Review" or in the document list (§5); both lead via `decideReview`.

## 7. Release

Goal of the concept: **content produced by AI and not approved is not released outward unnoticed.**

### 7.1 `isReleasable` and the verdict

`DocumentReleaseService.isReleasable(doc)` is the fact about the content; `DocumentReviewPolicy.releaseVerdict` derives it from the state:

| State | Verdict |
|---|---|
| `HUMAN` | `RELEASABLE` |
| `APPROVED`, hash of the approval = current content | `RELEASABLE` |
| `APPROVED`, different content or no evidence | `NOT_APPROVED` |
| `AI_EDITED`, `REVIEW_REQUESTED`, `REJECTED` | `NOT_APPROVED` |
| `UNKNOWN` | `UNVERIFIED` — is **never blocked**, only provided with a note, so that a blocking mode stays usable on legacy stock and mounts |

"Approved" is thus verifiable, no flag: the hash is computed only if an approval has to be compared.

### 7.2 The setting

`documents.review.releaseCheck` — `off` (default) · `warn` · `block`, on tenant and project. Both are read, **the stricter value applies**: a project can tighten the setting of the tenant, never loosen it. An unknown value is read as `warn`, not as `off`. It concerns only the release; the display of the state and the approval actions are independent of it. There is no restriction on who may approve: whoever has `WRITE` may.

The **setting template** (`_vance/setting_forms/document-review.yaml`, category `documents`, available in the tenant and in normal projects) offers the three values in the guided settings surface.

| Mode | Not approved (`NOT_APPROVED`) | Unknown origin (`UNVERIFIED`) |
|---|---|---|
| `off` | nothing | nothing |
| `warn` | goes out, with a note | goes out, with a note |
| `block` | **is not sent** | goes out, with a note |

### 7.3 Where it is checked

It is checked in the **mail handler** (`smtp`), before anything is read or sent: `block` refuses with a `ShareException` ("… It was not sent."), `warn` appends a note to the success message and enters `releaseCheck` into the audit details. Only an **attached document** is checked; a plain link or snippet is not. Paths leading inward (`inbox`, `app`) are not checked — the request entry goes there.

Not covered: download and export by the person themselves, WebDAV, MCP read access. That is no dispatch by Vancetope.

## 8. Boundary conditions

- The state is a **fact about the content**, no protection. It prevents no write and no dispatch.
- Mount documents (`_ext/…`, mirrored from a foreign source) also carry a state, but have no writer in the sense of this concept; they appear as `UNKNOWN`.
- Whoever has `WRITE` on the document may approve or reject; there is deliberately no approver role of its own — the goal is protection against release, not a role hierarchy.

## 9. Tests

- `DocumentReviewPolicyTest` — the transition table from §3, row by row.
- `DocumentServiceReviewStateTest` — the write paths from §3.1 (create per identity and with an explicit start state, update with content/title/tags/path, legacy stock).
- `DocumentControllerDuplicateTest` — the inheritance from §3.3 (all four source states).
- `DocumentServiceReviewStateTest` (restore, kind) — origin per archive state, archive without state, the current version is archived first, "as a new document", `setKind` per writer and with the same kind; `DocumentArchiveServiceTest` — both archiving paths write the state along.
- `DocumentServiceReviewStateTest` (approval) — decision including hash and comment, AI/kit identity rejected, content changed in the meantime, unknown ID.
- `DocumentControllerReviewTest` — one result per ID in order, a refusal does not stop the others, foreign tenant, human identity, duplicate IDs.
- `DocumentReviewPolicyTest` (verdict), `ReleaseCheckModeTest`, `ReleaseAssessmentTest`, `DocumentReleaseServiceTest` — verdict per state, mode reading and tightening, `blocks`/`warns`/message, hash only on comparison.
- `SmtpShareHandlerTest` — `block` sends and reads nothing, `warn` sends with a note, no check without a document.
- `DocumentReviewEffectTest`, `DocReviewRequestToolTest` — the answer decides as the answering person, changed content is not applied, the tool creates an entry and marks the document.
