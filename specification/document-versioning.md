# Vancetope — Document Versioning

> Every overwritten document leaves an archived version behind. Versions live in a Mongo collection of their own, are tied to the active document by a stable `lineageId`, and can be inspected, restored or deleted individually. The feature can be deactivated per project via the setting cascade.
>
> See also: [project-lifecycle](project-lifecycle.md) | [rag](rag.md) | [settings-system](settings-system.md) | [web-ui](web-ui.md)

---

## 1. Purpose

Vancetope is a think tool — users write, refactor and delete notes, tables, mindmaps and small code snippets frequently. Without versioning every overwrite irrevocably costs the old content. Document versioning is the safety net: after every noteworthy edit the previous version lies there as a standalone, at any time restorable archive version.

Deliberately left out (v1):

- **no diff viewer** — only a read-only preview per version, the comparison is done by the browser when the user opens the tabs side by side.
- **no automatic thinning** — versions stay until they are deleted manually or the active document is deleted. Retention policies are explicitly later.
- **no versioning for trash/`_vance/trash/`** — soft delete and versioning are orthogonal, a second protective layer for deleted documents is not necessary.
- **no versioned restore history** — the restore itself archives the previous live version (see §4), but Vancetope does not track "who restored to which version when". The who/when lives in the `createdBy` field of the resulting archive entries.

## 2. Data model

### 2.1 Lineage ID on the active document

`DocumentDocument` gets three new fields:

| Field | Type | Description |
|------|------|-------------|
| `lineageId` | `String` (UUID, indexed) | Assigned once on create, immutable afterwards. Carried along on rename, on inline⇄storage switch and on restore. Connects the active document with all archive entries of its history. |
| `lastArchivedAt` | `@Nullable Instant` | Wall clock of the last archive entry for this document. `null` until the first archive step has run. Together with the min-interval setting it decides whether the next save creates a new archive version. |
| `version` (`@Version`) | `@Nullable Long` | Spring Data optimistic lock. Throws `OptimisticLockingFailureException` on parallel writers so that archive-then-overwrite does not collide through a parallel save race. |

### 2.2 Archive collection

A collection of its own `document_archives`. Deliberately separate from `documents`, because:

- Active lookups (`tenantId + projectId + path` unique) stay performant — no filter on a status needed.
- Different query patterns: active → by `path`, archive → by `lineageId + archivedAt`.
- Lifecycle separation — archives can never accidentally come back via the live API.

```java
@Document(collection = "document_archives")
class DocumentArchiveDocument {
    @Id String id;
    String lineageId;            // shared with live + all siblings
    String originalDocumentId;   // live doc id at time of archive
    String tenantId;
    String projectId;
    String path;
    String name;
    @Nullable String title;
    List<String> tags;
    @Nullable String mimeType;
    long size;
    @Nullable String storageId;  // moved from live (no blob copy)
    @Nullable String inlineText; // snapshot for inline docs
    @Nullable String kind;
    Map<String, String> headers;
    @Nullable String createdBy;  // original creator (not the archiver)
    Instant archivedAt;          // = version label
}
```

Indexes:

- `(tenantId, projectId, lineageId, archivedAt desc)` — main access: version list per document.
- `(lineageId)` — fallbacks (e.g. lineage-wide delete).

`archivedAt` (millisecond resolution) suffices as a human-readable version label. Uniqueness is guaranteed by Mongo's `_id` (ObjectId).

## 3. Storage lifecycle

Storage blob ownership is **strictly exclusive** — no reference counting, no sharing between live and archive. This allows blobs to be deleted without complication as soon as their owning document or archive disappears.

### 3.1 Archive-on-write (pointer move, no copy)

On overwrite in `DocumentService.update`:

1. Read the live document (`findById`).
2. If the content actually changes AND the cascade setting `documents.archive.enabled` is active AND `lastArchivedAt` (or `createdAt`, if no archive exists yet) is older than the min interval: `DocumentArchiveService.archiveCurrent(live)`.
3. `archiveCurrent` builds the archive entry and **moves** `live.storageId` (pointer copy onto the new archive document, then `null` on the live). Inline text is copied along as a string (small, cheap).
4. The live update writes the **new** blob (or new inline text) — the old blob now lives on under the archive entry, the existing "delete old storage blob" branch in the update path must be skipped in this case.

Consequence: archiving itself costs only a Mongo insert and a pointer update — no blob read/write, no second GridFS file.

### 3.2a Restore as copy (new file)

Besides the overwrite restore (§3.2) a version can be restored into a **new** document next to the live document (`DocumentService.restoreArchiveToNewDocument`) — the live document stays completely untouched. The content is written via the regular `create` path (fresh `lineageId`, uniqueness check, header parse, event). Without an explicit `newPath` the name is derived from the live path: `foo.yaml` → `foo-version-<N>-<date>.yaml`, with `N` = 1-based chronological position of the version and `date` = its `archivedAt` (UTC, `yyyyMMdd-HHmmss`). The date prevents the generated name from ever overwriting a real user file; a residual conflict (the same version twice in the same second) gets a counter suffix. Authorization: `READ` on the source, `CREATE` on the target (in the `create` path).

### 3.2 Restore (copy)

Asymmetric to archiving — on restore no pointer is shared:

1. `DocumentArchiveService.restore(archive)` returns a `RestorePayload`.
2. For an inline archive the payload carries the snapshot text.
3. For a storage archive `restore` calls `StorageService.duplicate(archive.storageId, archive.tenantId)` — a new blob arises, the archive blob stays untouched.
4. `DocumentService.restoreArchive(liveDocId, archiveId)` calls **first** `archiveCurrent(live)` (so the current version is captured as a version, the restore is visible as an undoable event), then the payload is applied to the live record.

So restore is: "take over the old version, save the current version as a new version". Nobody loses work accidentally by executing a restore.

### 3.3 Delete

| Action | Effect on live | Effect on archive |
|---|---|---|
| `DocumentService.trash(id)` (soft delete into `_vance/trash/`) | Path move, record stays. | unchanged — archives hang on `lineageId`, not on `path`. |
| `DocumentService.delete(id)` (hard delete from `_vance/trash/`) | Live row + live blob deleted. | `DocumentArchiveService.deleteAllForLineage(tenantId, projectId, lineageId)` — all archive rows + their blobs deleted. |
| `DocumentService.deleteArchive(archiveId)` | unchanged. | One archive removed: row + blob. |

A hard delete of a live document cleans up the version history as well — archives without a living counterpart would be orphaned storage.

### 3.4 Orphan sweep (cluster master, safety net)

The normal paths in §3.1–§3.3 are cut so that no blob should "orphan" — `archiveCurrent` does a pointer move, `restore` duplicates, `delete` cleans up in cascade. In practice remnants remain nevertheless:

- **Crash in hard delete.** `DocumentService.delete` calls (1) `storageService.delete(liveBlob)`, (2) `repository.delete(doc)`, (3) `archiveService.deleteAllForLineage(...)`. If the process dies between steps 2 and 3, the complete archive series stays hanging — no live doc row any more to attach to.
- **Crash on doc write.** On create/update `DocumentService` first writes the blob (`storageService.store`) and persists the `DocumentDocument` row only afterwards. If the process dies between the two steps, the blob stays behind without a reference.

`OrphanStorageSweepTick` calls hourly `StorageOrphanCleanupService.sweepOnce(now, gracePeriod, batchSize)` in two phases:

**Phase 1 — orphan archives.** For every archive entry it is checked whether at least one live doc with the same `lineageId` exists. If not, the archive (incl. blob via `deleteArchive`) is deleted. **No grace period** — in the normal world an archive is never created without a living anchor, because `archiveCurrent` works by pointer move and the live doc row carries the `lineageId` until the end of the `update` call. An archive without a live doc is therefore definitely a hard-delete crumb.

**Phase 2 — orphan storage.** Cursor over `storage_data` with `isFinal: true AND createdAt < now − gracePeriod` (default `PT1H`). Per batch a single `$in` lookup against `documents.storageId` and `document_archives.storageId`; everything in the batch that is referenced by neither doc nor archive is soft-deleted via `storageService.delete`. The existing `StorageCleanupScheduler` does the final chunk wipe after the soft-delete window.

**Why the `gracePeriod` is necessary.** Because of the crash-on-doc-write case above: between `storageService.store()` and `repository.save(doc)` there is a window in which the blob lives without a reference — if the sweep cleaned it immediately, it would also hit still-running, legitimate write operations. `gracePeriod` must be longer than the longest expected doc write; `PT1H` is generous for regular use cases (typical doc writes are in the millisecond range).

**Why no `gracePeriod` is necessary for archives.** `archiveCurrent` writes **no** new blob — it takes over the `storageId` from the live doc by pointer move. During the archive save in Mongo the live doc row continues to point at the same blob (the caller updates the live doc storage ID only after `archiveCurrent` has returned). At no point does a blob exist that neither doc nor archive points to, **because an archive would receive a blob newly assigned**.

**Memory + index.** Cursor-based, batch size per config (`vance.storage.orphanSweep.batchSize`, default 500). Three indexes carry the sweep queries:

- `documents.storageId` — `@Indexed(sparse=true)` (inline docs without storage do not enter the index).
- `document_archives.storageId` — `@Indexed(sparse=true)`.
- `storage_data.final_createdAt_idx` — compound partial `{ isFinal: 1, createdAt: 1 }` with `partialFilter: { isFinal: true }`. One entry per blob, not per chunk.

**What the sweep does not try:**

- Race against normal cleanup: between steps 2 and 3 of `DocumentService.delete` archives of a still-to-be-cleaned lineage would appear as orphans. The sweep then deletes them itself — so it cleans only what the standard cascade would have wanted anyway. Multiple deletes of the same row are idempotent for `storageService.delete` (soft-delete marker), for the archive itself the second variant runs into `findById.isEmpty()` and is a no-op.
- RootDir files on the runner (`readme/runner.md`) — those lie outside `storage_data`. A cleanup path of their own.
- RAG chunks (`rag_chunks`) — a separate domain, a service of its own.

## 4. Trigger logic

`DocumentService.update` decides before every inline-text write whether an archive entry arises. Cascade order (the first false answer wins):

1. **Operator kill switch** `vance.documents.archive.enabled` (`application.yml`, default `true`). `false` ⇒ never archive.
2. **Cascade setting** `documents.archive.enabled` (project → `_vance` → application default `true`). `false` ⇒ never archive.
3. **Content diff**: archive only if `newInlineText != existing.inlineText`. Pure metadata edits (title, tags, path, MIME type, ragEnabled) create no version.
4. **Min interval**: `lastArchivedAt` (or `createdAt` as a fallback for the first version) plus the cascade setting `documents.archive.minVersionIntervalSeconds` (default 600s/10min) must lie in the past. Save bursts within this window collapse onto the last written version — the user gets one version per edit session, not per keystroke.

`shouldArchiveOnSave(doc)` (package-private in `DocumentService`) encapsulates the decision — tested individually.

**Restore** deliberately ignores the trigger logic and always archives. Otherwise a restore directly after a save would lose the current state.

**Manual version ("Create new version")** — `DocumentService.createVersionNow(docId, actor)` writes a snapshot on explicit user action. It **bypasses the min interval** (point 4) — the cooldown exists only to bundle autosave bursts, a deliberate click is none. It **keeps however the content diff** against the *most recent archive version* (`DocumentArchiveService.findLatestForLineage`): if the current content is byte-identical to the last version, **no** new version arises (`Reason.UNCHANGED`). Thus repeated clicking prevents duplicates. The on/off cascade (points 1+2) continues to apply (`Reason.DISABLED` if archiving is off). The snapshot runs via `DocumentArchiveService.archiveSnapshot` — blob **duplicate** instead of pointer move, because no new content follows and the live document must keep its blob (symmetric to the restore duplicate).

**Concurrency**: the `@Version` field on the live document protects against archive-then-overwrite races. If a parallel writer loses, the UI runs into its standard retry / error path.

## 5. REST API

All endpoints under `/brain/{tenant}/documents/{id}/archives*`, JWT-authorized, resource permissions as on the live document:

| Method | Path | Permission | Description |
|---------|------|-----------|--------------|
| `POST` | `/archives` | `WRITE` | Manual snapshot ("Create new version"). Bypasses the min interval, keeps the content diff. Response: `DocumentArchiveCreateResponse{created, reason, archive?}` — `reason ∈ CREATED/UNCHANGED/DISABLED`. |
| `GET` | `/archives` | `READ` | List of all archive versions (newest first) + count. Lightweight — `DocumentArchiveSummary` without `inlineText`. |
| `GET` | `/archives/{archiveId}` | `READ` | Complete `DocumentArchiveDto` incl. snapshot `inlineText` for inline versions. |
| `GET` | `/archives/{archiveId}/content` | `READ` | Stream body — same contract as `/documents/{id}/content`. For storage-backed previews / download. |
| `POST` | `/archives/{archiveId}/restore` | `WRITE` | Archives the current live version, writes the archive content onto the live. Response: updated `DocumentDto`. |
| `POST` | `/archives/{archiveId}/restore-copy` | `READ` (source) + `CREATE` (target) | Restore into a **new** file next to the live document — live stays untouched. Optional `?path=`; without it `foo-version-<N>-<date>.<ext>` is generated (collision-free). Response: `DocumentDto` of the new document. |
| `DELETE` | `/archives/{archiveId}` | `DELETE` | Removes a version permanently (row + blob). Live stays untouched. |

Lineage safety: every endpoint validates that `archive.lineageId == document.lineageId && archive.tenantId == document.tenantId`. Mismatch ⇒ 404 (not 403/400 — no leak about the existence of foreign lineages).

DTO inventory (`vance-api`):

- `DocumentArchiveSummary` (`@GenerateTypeScript`) — list entry.
- `DocumentArchiveDto` (`@GenerateTypeScript`) — detail view.
- `DocumentArchiveListResponse` (`@GenerateTypeScript`) — wrapper with `totalCount`.
- `DocumentArchiveCreateResponse` (`@GenerateTypeScript`) — result of the manual snapshot (`created`/`reason`/`archive?`).

TypeScript types arise automatically via `generate-java-to-ts-maven-plugin`; the `index.ts` of `@vance/generated` re-exports them by hand (see CLAUDE.md → DTO generation).

## 6. Settings

| Key | Type | Scope cascade | Default | Effect |
|-----|-----|---------------|---------|--------|
| `documents.archive.enabled` | `BOOLEAN` | project → `_vance` → `application.yml` (`vance.documents.archive.enabled`) | `true` | `false` switches archiving off completely for the project. Existing archives stay — they remain readable, only new ones do not arise. |
| `documents.archive.minVersionIntervalSeconds` | `LONG`/`STRING` | project → `_vance` → `application.yml` (`vance.documents.archive.min-version-interval-seconds`) | `600` (10 min) | Minimum distance between two archive entries per document. |

Operator override (highest priority): `vance.documents.archive.enabled` in `application.yml` — `false` deactivates the feature for the entire brain instance, independent of project/tenant settings.

Setting reads run via the existing `SettingService` cascade (`getBooleanValueCascade`, `getStringValueCascade`), no new resolvers.

## 7. Web UI

In the document editor (`vance-face`) a new block "Versions" appears **below the auto-summary panel**:

- **Header** always shows the count; clickable to collapse/expand.
- **Button "Create new version"** at the top of the expanded panel: triggers the manual snapshot (`POST /archives`). On success the list is reloaded; on `UNCHANGED`/`DISABLED` a short inline message appears instead of a new list entry.
- **Expanded list**: scrollable, each row = one archive entry with `archivedAt` date (local time zone), path, size and `[Restore]` / `[Delete]` buttons.
- **Click on a row**: opens a preview modal with a read-only display of the `inlineText`. There is no saving there.
- **Restore confirmation** in its own modal: explains explicitly that the current content is automatically saved as a new version (no data loss through accidental restore).
- **"Into new file"** per row: restore as a copy (§3.2a). A confirmation modal explains that a new document with an auto-generated name arises next to it and nothing is overwritten. On success the Cortex reloads the file list and opens the new file in a tab (`@created` → `store.loadList` + `store.openFile`).
- **Delete confirmation** likewise in the modal, with a note that only this version is removed and the live document stays untouched.

Component: `DocumentArchives.vue` — uses the Vancetope primitives (`VModal`, `VButton`, `VAlert`), no direct DaisyUI classes outside `src/components/`. Composable: `useDocumentArchives.ts` encapsulates the six REST calls (list/get/content/restore/delete/create) + local list/preview state.

After a successful restore `DocumentArchives` swaps out the selection via the `restored` event in `DocumentApp.vue`, so that the opened document immediately shows the restored content — no second round trip needed.

i18n strings under `documents.archives.*` in `en.ts` + `de.ts`.

## 8. Service cut

```
DocumentService              live document lifecycle, trigger decision
   │
   ├─ archiveCurrent ────►   DocumentArchiveService.archiveCurrent
   ├─ delete         ────►   DocumentArchiveService.deleteAllForLineage
   ├─ listArchives   ────►   DocumentArchiveService.listForLineage
   ├─ countArchives  ────►   DocumentArchiveService.countForLineage
   ├─ findArchive    ────►   DocumentArchiveService.findById
   ├─ deleteArchive  ────►   DocumentArchiveService.deleteArchive
   └─ restoreArchive ──┬─►   DocumentArchiveService.archiveCurrent (live)
                       └─►   DocumentArchiveService.restore (payload)

DocumentArchiveService       data sovereignty over document_archives
                             blob move on archive, blob copy on restore
                             blob delete on row delete
```

Data sovereignty rule (from CLAUDE.md): no other service accesses `document_archives` directly. `DocumentArchiveRepository` is package-private; `DocumentService` is the only caller.

## 9. What is NOT in scope (v1)

- **Diff viewer** between two versions.
- **Thinning / retention** (condensed keeping of older versions, e.g. one per hour / day / week).
- **Quotas** — no limit on the number or total bytes per document or project.
- **Cross-tenant restore** — all operations are strictly scoped (tenant, project, lineage).
- **Archives in RAG / auto-summary** — only the live version is indexed; version contents never flow into the vector store or the summary.
- **CLI surface** — the foot CLI has no archive commands of its own; the web UI is the v1 frontend.
- **Audit / activity feed** — no event log of its own; the normal `event_log` gets no versioning events. If needed this is added in `events.md`.

## 10. Migration

Newly introduced fields on the `DocumentDocument`:

- `lineageId` — for existing documents the field is empty (`""`) after the Mongo default. On first read `DocumentService` need not perform a migration; **but**: an empty `lineageId` blocks archiving (`archiveCurrent` throws otherwise). Therefore the next save creates a fresh `UUID` for every document (see point below). The alternative would be a boot-time migrator; in v1 the lazy path suffices.
- `lastArchivedAt` — `null` starts OK.
- `version` — Spring Data starts with `null`; the first `save()` writes `1`.

**Lazy backfill** for documents created before this feature: `DocumentService.update` fills an empty `lineageId` with a fresh UUID on the first save. There is no separate migrator — the version history begins with the first edit after rollout.

**Note for tests / bootstrap**: if code works directly with `DocumentDocument` builders, it must set a `lineageId` — otherwise the protective check in `archiveCurrent` applies. `DocumentService.create` does this automatically (`UUID.randomUUID()`); the update path adds it lazily.

## 11. LLM tools

Three tools give the agent access to the version history — thin adapters over `DocumentService`, authorization at the resolution source (`KindToolSupport.loadDocumentForWrite`/`loadDocument`) **and** at the `DocumentService` chokepoint (F1, doubled). Doc selector `path` **or** `id` (like `doc_read`). Namespace deliberately `doc_version_*`, so as not to collide with the existing `doc_restore` (trash restore, a different domain).

| Tool | Permission | Backing | Description |
|------|-----------|---------|--------------|
| `doc_version_snapshot` | `WRITE` | `createVersionNow` | Manual snapshot. Bypasses the cooldown, keeps the content diff. Returns `created`/`reason` (`CREATED`/`UNCHANGED`/`DISABLED`) + on success `archiveId`/`archivedAtMs`. `UNCHANGED` is **not** an error. |
| `doc_version_list` | `READ` | `listArchives` | Versions newest-first: `archiveId`, `archivedAtMs`, `size`, `path`. Gives the model the `archiveId` for the restore. |
| `doc_version_restore` | `WRITE` (overwrite) / `READ`+`CREATE` (copy) | `restoreArchive` / `restoreArchiveToNewDocument` | Writes a chosen version (by `archiveId`) back onto the live document (archived beforehand, undoable). With `newFile:true` or `newPath` instead a restore into a **new** file next to it (§3.2a). Lineage mismatch → error. |

Classes under `vance-brain/tools/kinds/` (`DocVersionSnapshotTool`/`DocVersionListTool`/`DocVersionRestoreTool`), `@Component` → auto-discovery. Labels `doc-management`/`eddie`/`document` + `read`/`write`. Manual `_vance/manuals/document-versions.md` (discoverable via `how_do_i`, without a prompt hook). **Delineation:** `doc_version_restore` reverts the content of a living document; a *deleted* document is still brought back by `doc_restore` from `_vance/trash/`.
