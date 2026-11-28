<script setup lang="ts">
/**
 * Multi-project document Explorer — the new shape of /documents.
 * Browses projects, folders and file metadata, but never renders a
 * document body: a click on a file row hands off to
 * {@code /cortex?project=X&doc=Y}, which mounts the unified
 * Cortex editor surface (chatless when no sessionId is given).
 *
 * Editing (title, tags, body, versions, archives) lives in Cortex
 * now — keeping the Explorer focused on structure + bulk actions
 * lets the two views share the dispatch / properties / archives code
 * exactly once.
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import {
  EditorShell,
  ProjectListSidebar,
  VAlert,
  VButton,
  VCheckbox,
  VEmptyState,
  VIcon,
  VIconButton,
  VInput,
  VToolbar,
  VModal,
  VSelect,
  RowActionsMenu,
  accentColorDotClass,
  type FocusZone,
  type RowMenuItem,
  VReviewBadge,
} from '@/components';
import { useI18n } from 'vue-i18n';
import { useTenantProjects } from '@composables/useTenantProjects';
import { useDocuments } from '@composables/useDocuments';
import { brainFetch } from '@vance/shared';
import type { DocumentFoldersResponse, DocumentSummary } from '@vance/generated';
import { ReviewDecision, ReviewOutcome } from '@vance/generated';
import DocumentIcon from './DocumentIcon.vue';
import { navigateTo, pushUrl } from '@/platform/navigate';
import { packageIcon } from '@/util/packageIcon';
import { resolveDocumentIdByPath } from '@/cortex/resolveDocumentPath';
import { getActiveUiLevel } from '@/platform';
import { recallProject, rememberProject } from '@/platform/lastProject';
import { isHiddenFolder } from '@/util/hiddenFolders';

const { t } = useI18n();
const projectsState = useTenantProjects({ hideSystemProject: true });
const PAGE_SIZE = 50;
const docsState = useDocuments(PAGE_SIZE);

const selectedProjectId = ref<string | null>(null);
const focusZone = ref<FocusZone>('main');
const search = ref('');

// Root of the project document tree — the explorer opens at '/' unless
// the URL carries an explicit ?path=.
const DEFAULT_PATH_PREFIX = '';

const pendingDraft = ref(false);

onMounted(async () => {
  await projectsState.reload();
  const params = new URLSearchParams(window.location.search);
  const queryProject = params.get('projectId');
  const queryPath = params.get('path');
  pendingDraft.value = params.get('createDraft') === '1';
  if (queryProject && projectsState.projects.value.some((p) => p.name === queryProject)) {
    selectedProjectId.value = queryProject;
  } else if (projectsState.projects.value.length > 0) {
    // No project in the URL: the one this tab last worked in, and only
    // then the alphabetically first — which is a project nobody chose.
    selectedProjectId.value = recallProject(projectsState.projects.value.map((p) => p.name))
      ?? projectsState.projects.value[0].name;
  }
  rememberProject(selectedProjectId.value);
  // When the Inbox handed off a draft and the URL pre-selected a
  // project, forward the user straight to Notepad. Otherwise we
  // wait for the user to pick a project from the sidebar.
  if (pendingDraft.value && selectedProjectId.value && queryProject) {
    forwardDraftToNotepad(selectedProjectId.value);
    return;
  }
  if (selectedProjectId.value) {
    docsState.pathPrefix.value = queryPath ?? DEFAULT_PATH_PREFIX;
    await docsState.loadPage(selectedProjectId.value, 0, docsState.pathPrefix.value);
    // The project-wide folder list is NOT loaded here. Its only consumers are
    // the move/copy dialogs' target suggestions, and it costs a distinct-scan
    // over every document path in the project — with a mount, a quantity with
    // no upper bound. Loaded when one of those dialogs opens instead.
  }
  window.addEventListener('popstate', onPopstate);
});

function forwardDraftToNotepad(projectId: string): void {
  const params = new URLSearchParams();
  params.set('project', projectId);
  params.set('create', '1');
  navigateTo(`/cortex?${params.toString()}`);
}

onBeforeUnmount(() => {
  window.removeEventListener('popstate', onPopstate);
});

// URL sync — project + path live in the address bar so browser
// back/forward step through the directory walk and refresh keeps
// position.
function syncUrl(): void {
  const params = new URLSearchParams();
  if (selectedProjectId.value) params.set('projectId', selectedProjectId.value);
  if (docsState.pathPrefix.value) params.set('path', docsState.pathPrefix.value);
  const next = `${window.location.pathname}?${params.toString()}`;
  if (next !== `${window.location.pathname}${window.location.search}`) {
    pushUrl(next);
  }
}

function onPopstate(): void {
  const params = new URLSearchParams(window.location.search);
  const queryProject = params.get('projectId');
  const queryPath = params.get('path') ?? '';
  if (queryProject && queryProject !== selectedProjectId.value) {
    selectedProjectId.value = queryProject;
  }
  if (queryPath !== docsState.pathPrefix.value && selectedProjectId.value) {
    void docsState.loadPage(selectedProjectId.value, 0, queryPath);
  }
}

watch(selectedProjectId, async (next, prev) => {
  if (!next) return;
  rememberProject(next);
  // Inbox draft handoff: as soon as the user picks a project, jump
  // to Notepad with create=1 — the modal there consumes the draft.
  if (pendingDraft.value) {
    forwardDraftToNotepad(next);
    return;
  }
  if (prev == null) return; // initial bind handled by onMounted
  docsState.pathPrefix.value = DEFAULT_PATH_PREFIX;
  search.value = '';
  await docsState.loadPage(next, 0, DEFAULT_PATH_PREFIX);
  // Folder list intentionally not refetched — see onMounted. It belongs to the
  // previous project now, so drop it and let the next dialog fetch it.
  docsState.folders.value = [];
  syncUrl();
});

const breadcrumbSegments = computed<string[]>(() => {
  const prefix = docsState.pathPrefix.value.replace(/\/+$/, '');
  if (!prefix) return [];
  return prefix.split('/');
});

function navigateToSegment(idx: number): void {
  if (!selectedProjectId.value) return;
  const segs = breadcrumbSegments.value.slice(0, idx + 1);
  const newPath = segs.length > 0 ? `${segs.join('/')}/` : '';
  void docsState.loadPage(selectedProjectId.value, 0, newPath);
  syncUrl();
}

function navigateToRoot(): void {
  if (!selectedProjectId.value) return;
  void docsState.loadPage(selectedProjectId.value, 0, '');
  syncUrl();
}

function pathSegmentBack(): void {
  if (!selectedProjectId.value) return;
  const current = docsState.pathPrefix.value;
  if (!current) return;
  const trimmed = current.replace(/\/+$/, '');
  const idx = trimmed.lastIndexOf('/');
  const next = idx >= 0 ? `${trimmed.slice(0, idx)}/` : '';
  void docsState.loadPage(selectedProjectId.value, 0, next);
  syncUrl();
}

function navigateIntoFolder(folder: string): void {
  if (!selectedProjectId.value) return;
  const base = docsState.pathPrefix.value.replace(/\/+$/, '');
  const next = base ? `${base}/${folder}/` : `${folder}/`;
  void docsState.loadPage(selectedProjectId.value, 0, next);
  syncUrl();
}

/**
 * A subfolder that is a package (it holds an app manifest). Opened like a
 * document, not browsed — the way a bundle behaves in a file manager.
 */
function packageOf(folder: string): { kind: string | null; app: string | null } | null {
  return docsState.subFolderPackages.value[folder] ?? null;
}

/**
 * A click on a subfolder row. A plain click on a package opens its app in the
 * Cortex; Cmd/Alt (or any plain folder) steps into the folder instead.
 */
async function onFolderClick(folder: string, ev: MouseEvent): Promise<void> {
  const pid = selectedProjectId.value;
  if (!pid || !packageOf(folder) || ev.metaKey || ev.altKey) {
    navigateIntoFolder(folder);
    return;
  }
  try {
    const id = await resolveDocumentIdByPath(pid, `${folderPrefixOf(folder)}_app.yaml`);
    if (id) openInNotepad(id);
    else navigateIntoFolder(folder);
  } catch {
    // Not answerable right now — browsing the folder is the safe fallback.
    navigateIntoFolder(folder);
  }
}

function openInNotepad(docId: string): void {
  if (!selectedProjectId.value) return;
  const params = new URLSearchParams();
  params.set('project', selectedProjectId.value);
  params.set('doc', docId);
  navigateTo(`/cortex?${params.toString()}`);
}

function openCreateInNotepad(): void {
  if (!selectedProjectId.value) return;
  const params = new URLSearchParams();
  params.set('project', selectedProjectId.value);
  params.set('path', docsState.pathPrefix.value.replace(/\/+$/, ''));
  params.set('create', '1');
  navigateTo(`/cortex?${params.toString()}`);
}

/**
 * Into the Cortex for this project — no document opened, no create modal,
 * the editor as it boots. Chatless (`?project=` without session) is
 * tab-ephemeral by design, so what the reader gets is an empty editor,
 * which is exactly the point: quick-open (⌘O) takes it from there.
 */
function openInCortex(): void {
  if (!selectedProjectId.value) return;
  const params = new URLSearchParams();
  params.set('project', selectedProjectId.value);
  navigateTo(`/cortex?${params.toString()}`);
}

// Server-side filter through the existing endpoint: re-load on every
// non-trivial change with a small debounce so typing doesn't flood
// the brain. Empty string clears the filter.
let searchTimer: ReturnType<typeof setTimeout> | null = null;
watch(search, (v) => {
  if (searchTimer) clearTimeout(searchTimer);
  searchTimer = setTimeout(() => {
    if (!selectedProjectId.value) return;
    void docsState.loadPage(
      selectedProjectId.value,
      0,
      docsState.pathPrefix.value,
      undefined,
      v.trim(),
    );
  }, 250);
});

async function onProjectListDataChanged(): Promise<void> {
  await projectsState.reload();
}

function formatSize(bytes: number | null | undefined): string {
  if (bytes == null) return '—';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(2)} MB`;
}

function formatDate(ms: number | null | undefined): string {
  if (!ms) return '—';
  return new Date(ms).toLocaleDateString();
}

function fileBasename(path: string): string {
  const idx = path.lastIndexOf('/');
  return idx >= 0 ? path.slice(idx + 1) : path;
}

const isEmpty = computed(() =>
  visibleSubFolders.value.length === 0 && docsState.items.value.length === 0,
);

const totalPages = computed(() =>
  Math.max(1, Math.ceil(docsState.totalCount.value / docsState.pageSize.value)),
);

function gotoPage(p: number): void {
  if (!selectedProjectId.value) return;
  if (p < 0 || p >= totalPages.value) return;
  void docsState.loadPage(selectedProjectId.value, p, docsState.pathPrefix.value);
}

// ── Multi-select ────────────────────────────────────────────────
// Selection is scoped to the currently loaded page/folder: any
// reload (folder walk, paging, project switch, search) replaces
// docsState.items with a fresh array, so we clear both sets then.
//
// Documents are tracked by id. Folders have no id (they are virtual
// path prefixes), so they are tracked by their full prefix. All bulk
// actions expand folders server-side (export directly, move/trash via
// the chunk loop).
const selectedIds = ref<Set<string>>(new Set());
const selectedFolders = ref<Set<string>>(new Set());

watch(
  () => docsState.items.value,
  () => {
    selectedIds.value = new Set();
    selectedFolders.value = new Set();
    notice.value = '';
  },
);

function isSelected(id: string): boolean {
  return selectedIds.value.has(id);
}

function toggleDoc(id: string): void {
  const next = new Set(selectedIds.value);
  if (next.has(id)) next.delete(id);
  else next.add(id);
  selectedIds.value = next;
}

/**
 * The subfolders of the current folder as listed: the standard surface leaves
 * the system folder at the project root out. Everything that selects or counts
 * folders goes through this, so a hidden row is never selected by "select all".
 */
const visibleSubFolders = computed<string[]>(() =>
  docsState.subFolders.value.filter(
    (f) => !isHiddenFolder(docsState.pathPrefix.value, f, getActiveUiLevel()),
  ),
);

/** Full path prefix of a visible subfolder (matches navigateIntoFolder). */
function folderPrefixOf(folder: string): string {
  const base = docsState.pathPrefix.value.replace(/\/+$/, '');
  return base ? `${base}/${folder}/` : `${folder}/`;
}

function isFolderSelected(folder: string): boolean {
  return selectedFolders.value.has(folderPrefixOf(folder));
}

function toggleFolder(folder: string): void {
  const key = folderPrefixOf(folder);
  const next = new Set(selectedFolders.value);
  if (next.has(key)) next.delete(key);
  else next.add(key);
  selectedFolders.value = next;
}

const allSelected = computed<boolean>(() => {
  const docs = docsState.items.value;
  const folders = visibleSubFolders.value;
  if (docs.length === 0 && folders.length === 0) return false;
  return docs.every((d) => selectedIds.value.has(d.id))
    && folders.every((f) => selectedFolders.value.has(folderPrefixOf(f)));
});

const someSelected = computed<boolean>(
  () => selectedIds.value.size + selectedFolders.value.size > 0 && !allSelected.value,
);

function toggleAll(): void {
  if (allSelected.value) {
    selectedIds.value = new Set();
    selectedFolders.value = new Set();
  } else {
    selectedIds.value = new Set(docsState.items.value.map((d) => d.id));
    selectedFolders.value = new Set(visibleSubFolders.value.map((f) => folderPrefixOf(f)));
  }
}

const selectedCount = computed<number>(
  () => selectedIds.value.size + selectedFolders.value.size,
);

function clearSelection(): void {
  selectedIds.value = new Set();
  selectedFolders.value = new Set();
}

// ── Bulk actions ────────────────────────────────────────────────
// Export, move and trash all accept documents (by id) and folders (by
// prefix, expanded server-side). Move and trash run as client-driven,
// server-executed chunk loops (see confirmMove / confirmTrash) so they
// scale, show progress and can be cancelled.
const bulkBusy = ref(false);
const showTrashModal = ref(false);
const showMoveModal = ref(false);
const moveTargetPath = ref('');
const showCopyModal = ref(false);
const copyTargetProject = ref<string>('');
const copyTargetPath = ref('');
const copyFolderSuggestions = ref<string[]>([]);
const copyFoldersLoading = ref(false);
// Off on every open: overwriting is destructive, so it is a per-run decision
// rather than a setting that survives into the next copy.
const copyOverwrite = ref(false);
// Own flag: the cross-project fetch below bypasses the composable state.
const copyFoldersTruncated = ref(false);

const moveFolderSuggestions = computed(() =>
  docsState.folders.value.map((f) => f),
);

// Review: approve or reject the selected documents. Only documents count (a
// selected folder is not a document), each is decided on its own, and the
// server reports what it recorded and what it refused.
const showReviewModal = ref(false);
const reviewDecision = ref<ReviewDecision>(ReviewDecision.APPROVE);
const reviewComment = ref('');
// Counted when the dialog opens: the selection is cleared once the list reloads,
// and the dialog fades out showing whatever it last read.
const reviewCount = ref(0);

function openReviewModal(decision: ReviewDecision): void {
  reviewDecision.value = decision;
  reviewComment.value = '';
  reviewCount.value = selectedIds.value.size;
  showReviewModal.value = true;
}

async function confirmReview(): Promise<void> {
  const pid = selectedProjectId.value;
  if (!pid) return;
  bulkBusy.value = true;
  try {
    const res = await docsState.reviewDocuments(
      [...selectedIds.value],
      reviewDecision.value,
      reviewComment.value,
    );
    if (!res) return; // error surfaced via docsState.error
    await docsState.loadPage(pid, docsState.page.value, docsState.pathPrefix.value);
    const firstRefusal = res.results.find((r) => r.outcome !== ReviewOutcome.DONE);
    notice.value = firstRefusal
      ? t('documents.selection.reviewDonePartial', {
          done: res.done,
          failed: res.failed,
          reason: t(`documents.reviewOutcome.${firstRefusal.outcome}`),
        })
      : t('documents.selection.reviewDone', { done: res.done });
  } finally {
    bulkBusy.value = false;
    showReviewModal.value = false;
  }
}

async function confirmTrash(): Promise<void> {
  const pid = selectedProjectId.value;
  if (!pid) return;
  const ids = [...selectedIds.value];
  const folders = [...selectedFolders.value];
  bulkBusy.value = true;
  bulkAbort.value = false;
  bulkProgress.value = 0;
  let trashedTotal = 0;
  let skippedTotal = 0;
  let cursor: string | undefined;
  try {
    let done = false;
    while (!done && !bulkAbort.value) {
      const r = await docsState.trashChunk(pid, { ids, folders, limit: MOVE_CHUNK, cursor });
      if (!r) break; // error surfaced via docsState.error
      trashedTotal += r.trashed;
      skippedTotal += r.skipped;
      bulkProgress.value = trashedTotal;
      cursor = r.cursor ?? undefined;
      done = r.done;
    }
    await docsState.loadPage(pid, docsState.page.value, docsState.pathPrefix.value);
    notice.value = t('documents.selection.trashDone', {
      trashed: trashedTotal,
      skipped: skippedTotal,
    });
  } finally {
    bulkBusy.value = false;
    showTrashModal.value = false;
  }
}

// ── Per-row action menu (single-file actions) ───────────────────
// Context-dependent "⋯" menu on every document row. Currently the only
// action is "unpack", offered when the row is a ZIP; future single-file
// actions (rename, duplicate, download, …) slot into rowMenuItems.
const notice = ref('');

function isZip(doc: DocumentSummary): boolean {
  const mime = (doc.mimeType ?? '').toLowerCase();
  return doc.path.toLowerCase().endsWith('.zip')
    || mime === 'application/zip'
    || mime === 'application/x-zip-compressed';
}

function rowMenuItems(doc: DocumentSummary): RowMenuItem[] {
  const items: RowMenuItem[] = [
    { key: 'rename', label: t('documents.rowMenu.rename') },
    { key: 'duplicate', label: t('documents.rowMenu.duplicate') },
  ];
  if (isZip(doc)) items.push({ key: 'unpack', label: t('documents.rowMenu.unpack') });
  items.push({ key: 'delete', label: t('documents.rowMenu.delete'), danger: true });
  return items;
}

const folderMenuItems: RowMenuItem[] = [
  { key: 'rename', label: t('documents.rowMenu.rename') },
];

function onFolderAction(folder: string, key: string): void {
  if (key === 'rename') openRename('folder', folderPrefixOf(folder), folder);
}

async function onRowAction(doc: DocumentSummary, key: string): Promise<void> {
  if (key === 'rename') {
    openRename('file', doc.path, fileBasename(doc.path));
    return;
  }
  if (key === 'delete') {
    pendingDelete.value = doc;
    return;
  }
  if (key === 'duplicate') {
    const pid = selectedProjectId.value;
    if (!pid) return;
    notice.value = '';
    const copy = await docsState.duplicate(pid, doc.id);
    if (!copy) return; // failure already surfaced via docsState.error
    // Reload first — it fires the items watch which clears the notice — then
    // name the copy so the summary survives the refresh.
    await docsState.loadPage(pid, docsState.page.value, docsState.pathPrefix.value);
    notice.value = t('documents.rowMenu.duplicateDone', { name: fileBasename(copy.path) });
    return;
  }
  if (key !== 'unpack') return;
  const pid = selectedProjectId.value;
  if (!pid) return;
  notice.value = '';
  const result = await docsState.unpack(pid, doc.id);
  if (!result) return; // failure already surfaced via docsState.error
  // Reload first — it fires the items watch which clears the notice — then
  // set the summary so it survives the refresh.
  await docsState.loadPage(pid, docsState.page.value, docsState.pathPrefix.value);
  notice.value = t('documents.rowMenu.unpackDone', {
    extracted: result.extracted,
    folder: result.targetFolder,
    skipped: result.skipped.length,
    failed: result.failed.length,
  });
}

// Single-file delete (moves to trash, like the bulk action) with a
// confirm scoped to the one row.
const pendingDelete = ref<DocumentSummary | null>(null);
const deleteBusy = ref(false);

// Rename — single row action for a file (one call) or a folder (chunked,
// cursor loop with progress/abort, per-doc WRITE check).
const renameTarget = ref<{ kind: 'file' | 'folder'; path: string; currentName: string } | null>(null);
const renameName = ref('');
const renameError = ref('');

function openRename(kind: 'file' | 'folder', path: string, currentName: string): void {
  renameTarget.value = { kind, path, currentName };
  renameName.value = currentName;
  renameError.value = '';
}

async function confirmRename(): Promise<void> {
  const target = renameTarget.value;
  const pid = selectedProjectId.value;
  if (!target || !pid) return;
  const newName = renameName.value.trim();
  if (!newName || newName.includes('/')) {
    renameError.value = t('documents.rename.invalid');
    return;
  }
  if (newName === target.currentName) {
    renameTarget.value = null;
    return;
  }
  bulkBusy.value = true;
  bulkAbort.value = false;
  bulkProgress.value = 0;
  let renamedTotal = 0;
  let skippedTotal = 0;
  let cursor: string | undefined;
  try {
    let done = false;
    while (!done && !bulkAbort.value) {
      const r = await docsState.renameChunk(pid, {
        path: target.path,
        newName,
        limit: MOVE_CHUNK,
        cursor,
      });
      if (!r) break; // error surfaced via docsState.error
      renamedTotal += r.renamed;
      skippedTotal += r.skipped;
      bulkProgress.value = renamedTotal;
      cursor = r.cursor ?? undefined;
      done = r.done;
    }
    await docsState.loadPage(pid, docsState.page.value, docsState.pathPrefix.value);
    notice.value = t('documents.rename.done', {
      renamed: renamedTotal,
      skipped: skippedTotal,
    });
  } finally {
    bulkBusy.value = false;
    renameTarget.value = null;
  }
}

async function confirmRowDelete(): Promise<void> {
  const doc = pendingDelete.value;
  if (!doc) return;
  deleteBusy.value = true;
  try {
    const ok = await docsState.remove(doc.id);
    if (ok) {
      // remove() splices the row in place (no items reassign), so also drop
      // it from the selection set by hand.
      const next = new Set(selectedIds.value);
      next.delete(doc.id);
      selectedIds.value = next;
      pendingDelete.value = null;
    }
  } finally {
    deleteBusy.value = false;
  }
}

const exportBusy = ref(false);

async function exportSelected(): Promise<void> {
  const pid = selectedProjectId.value;
  if (!pid || selectedIds.value.size + selectedFolders.value.size === 0) return;
  exportBusy.value = true;
  try {
    const result = await docsState.exportZip(
      pid,
      [...selectedIds.value],
      [...selectedFolders.value],
    );
    if (!result) return;
    // Blob → temporary object URL → programmatic download. The server
    // streamed the archive; the blob only lives briefly in the browser.
    const url = URL.createObjectURL(result.blob);
    const a = document.createElement('a');
    a.href = url;
    a.download = result.filename || 'documents.zip';
    document.body.appendChild(a);
    a.click();
    a.remove();
    URL.revokeObjectURL(url);
  } finally {
    exportBusy.value = false;
  }
}

function openMoveModal(): void {
  moveTargetPath.value = docsState.pathPrefix.value.replace(/\/+$/, '');
  if (selectedProjectId.value && docsState.folders.value.length === 0) {
    void docsState.loadFolders(selectedProjectId.value);
  }
  showMoveModal.value = true;
}

// ── Copy ────────────────────────────────────────────────────────
// Copy is like move but creates a new document in the target project
// (default: current project) instead of updating the source path. The
// dialog lets the user pick a target project first; switching the
// project reloads the folder list for that project.
const copyProjectOptions = computed(() => [
  { value: '', label: t('documents.selection.copyCurrentProject') },
  ...projectsState.projects.value.map((p) => ({ value: p.name, label: p.title || p.name })),
]);

async function openCopyModal(): Promise<void> {
  copyTargetProject.value = '';
  copyOverwrite.value = false;
  copyTargetPath.value = docsState.pathPrefix.value.replace(/\/+$/, '');
  if (selectedProjectId.value && docsState.folders.value.length === 0) {
    // Awaited, unlike the move dialog's fire-and-forget: the suggestions are
    // copied into a local list right below, so they have to be there.
    await docsState.loadFolders(selectedProjectId.value);
  }
  copyFolderSuggestions.value = docsState.folders.value.map((f) => f);
  copyFoldersTruncated.value = docsState.foldersTruncated.value;
  showCopyModal.value = true;
}

async function onCopyProjectChange(): Promise<void> {
  const targetPid = copyTargetProject.value || selectedProjectId.value;
  if (!targetPid) return;
  copyFoldersLoading.value = true;
  copyTargetPath.value = '';
  try {
    // Use a fresh fetch — docsState.loadFolders would overwrite the
    // current project's folder list in the shared composable state.
    const params = new URLSearchParams({ projectId: targetPid });
    const data = await brainFetch<DocumentFoldersResponse>(
      'GET',
      `documents/folders?${params}`,
    );
    copyFolderSuggestions.value = data.folders ?? [];
    copyFoldersTruncated.value = data.truncated === true;
  } catch {
    copyFolderSuggestions.value = [];
  } finally {
    copyFoldersLoading.value = false;
  }
}

async function confirmCopy(): Promise<void> {
  const pid = selectedProjectId.value;
  if (!pid) return;
  const targetProject = copyTargetProject.value || pid;
  const target = copyTargetPath.value.replace(/\/+$/, '');
  const ids = [...selectedIds.value];
  const folders = [...selectedFolders.value];
  bulkBusy.value = true;
  bulkAbort.value = false;
  bulkProgress.value = 0;
  const overwrite = copyOverwrite.value;
  let copiedTotal = 0;
  let overwrittenTotal = 0;
  let skippedTotal = 0;
  let cursor: string | undefined;
  try {
    let done = false;
    while (!done && !bulkAbort.value) {
      const r = await docsState.copyChunk(pid, {
        ids,
        folders,
        targetProjectId: targetProject,
        targetFolder: target,
        overwrite,
        limit: MOVE_CHUNK,
        cursor,
      });
      if (!r) break; // error surfaced via docsState.error
      copiedTotal += r.copied;
      overwrittenTotal += r.overwritten;
      skippedTotal += r.skipped;
      // Progress counts written documents, new or replaced alike.
      bulkProgress.value = copiedTotal + overwrittenTotal;
      cursor = r.cursor ?? undefined;
      done = r.done;
    }
    // Only mention replacements when they were asked for — an always-present
    // "0 overwritten" would be noise in the common case.
    notice.value = overwrite
      ? t('documents.selection.copyDoneOverwrite', {
          copied: copiedTotal,
          overwritten: overwrittenTotal,
          skipped: skippedTotal,
        })
      : t('documents.selection.copyDone', {
          copied: copiedTotal,
          skipped: skippedTotal,
        });
  } finally {
    bulkBusy.value = false;
    showCopyModal.value = false;
  }
}

// Chunked move: the server executes one bounded chunk per call and skips
// anything it can't move (no permission / collision / cycle); we drive the
// loop, show progress and can cancel between chunks. Passing the cursor back
// makes it O(N) and terminating (stop when the server reports done).
const MOVE_CHUNK = 25;
const bulkProgress = ref(0);
const bulkAbort = ref(false);

async function confirmMove(): Promise<void> {
  const pid = selectedProjectId.value;
  if (!pid) return;
  const target = moveTargetPath.value.replace(/\/+$/, '');
  const ids = [...selectedIds.value];
  const folders = [...selectedFolders.value];
  bulkBusy.value = true;
  bulkAbort.value = false;
  bulkProgress.value = 0;
  let movedTotal = 0;
  let skippedTotal = 0;
  let cursor: string | undefined;
  try {
    let done = false;
    while (!done && !bulkAbort.value) {
      const r = await docsState.moveChunk(pid, {
        ids,
        folders,
        targetFolder: target,
        limit: MOVE_CHUNK,
        cursor,
      });
      if (!r) break; // error surfaced via docsState.error
      movedTotal += r.moved;
      skippedTotal += r.skipped;
      bulkProgress.value = movedTotal;
      cursor = r.cursor ?? undefined;
      done = r.done;
    }
    // Refresh — the items watch clears the selection on the fresh page — then
    // set the summary so it survives the reload.
    await docsState.loadPage(pid, docsState.page.value, docsState.pathPrefix.value);
    notice.value = t('documents.selection.moveDone', {
      moved: movedTotal,
      skipped: skippedTotal,
    });
  } finally {
    bulkBusy.value = false;
    showMoveModal.value = false;
  }
}

// ── External file drop (Finder → current folder) ────────────────
// Same upload path as Cortex's file tree: each OS file is POSTed to
// documents/upload with a path anchored at the folder currently in
// view (docsState.pathPrefix). Dropping into a virtual folder makes
// it real on the first successful upload.
const isDragOver = ref(false);
const uploadBusy = ref(false);
// dragenter/dragleave fire per child element, so a plain boolean
// flickers — count depth and only clear the highlight at zero.
let dragDepth = 0;

function dragHasFiles(e: DragEvent): boolean {
  return Array.from(e.dataTransfer?.types ?? []).includes('Files');
}

function onDragEnter(e: DragEvent): void {
  if (!dragHasFiles(e)) return;
  dragDepth += 1;
  isDragOver.value = true;
}

function onDragOver(e: DragEvent): void {
  if (!dragHasFiles(e)) return;
  e.preventDefault(); // required to allow the drop
  if (e.dataTransfer) e.dataTransfer.dropEffect = 'copy';
}

function onDragLeave(e: DragEvent): void {
  if (!dragHasFiles(e)) return;
  dragDepth = Math.max(0, dragDepth - 1);
  if (dragDepth === 0) isDragOver.value = false;
}

async function onDrop(e: DragEvent): Promise<void> {
  if (!dragHasFiles(e)) return;
  e.preventDefault();
  dragDepth = 0;
  isDragOver.value = false;
  const pid = selectedProjectId.value;
  const files = Array.from(e.dataTransfer?.files ?? []);
  if (!pid || files.length === 0) return;
  const base = docsState.pathPrefix.value.replace(/\/+$/, '');
  uploadBusy.value = true;
  try {
    for (const file of files) {
      const path = base ? `${base}/${file.name}` : file.name;
      await docsState.upload(pid, { file, path });
    }
  } finally {
    uploadBusy.value = false;
  }
}

// ── Virtual folder ──────────────────────────────────────────────
// The server has no folder entity — folders are just path prefixes on
// documents. "New folder" therefore navigates into a not-yet-existing
// prefix: the list shows empty until the first document is saved there
// (drop, upload, or "+ New"), and leaving the path drops it again.
const showNewFolderModal = ref(false);
const newFolderName = ref('');
const newFolderError = ref('');

function openNewFolder(): void {
  newFolderName.value = '';
  newFolderError.value = '';
  showNewFolderModal.value = true;
}

function confirmNewFolder(): void {
  if (!selectedProjectId.value) return;
  const name = newFolderName.value.trim().replace(/^\/+|\/+$/g, '');
  if (!name) {
    newFolderError.value = t('documents.newFolderDialog.nameRequired');
    return;
  }
  const base = docsState.pathPrefix.value.replace(/\/+$/, '');
  const virtualPath = base ? `${base}/${name}/` : `${name}/`;
  showNewFolderModal.value = false;
  void docsState.loadPage(selectedProjectId.value, 0, virtualPath);
  syncUrl();
}
</script>

<template>
  <EditorShell
    v-model:focus-zone="focusZone"
    :title="$t('documents.title')"
    :full-height="true"
    focus-model="auto"
    :show-sidebar="true"
  >
    <!-- The way over to the Cortex lives in the topbar, mirroring the Cortex's
         own "back to documents" button there: the two editors point at each
         other from the same place. -->
    <template #topbar-extra>
      <VIconButton
        v-if="selectedProjectId"
        icon="open-in-app"
        :label="$t('documents.openCortexTitle')"
        @click="openInCortex"
      />
    </template>
    <template #sidebar>
      <div class="flex flex-col gap-2">
        <ProjectListSidebar
          v-model:selected-project="selectedProjectId"
          :groups="projectsState.groups.value"
          :projects="projectsState.projects.value"
          :loading="projectsState.loading.value"
          :error="projectsState.error.value"
          :heading="$t('documents.projectsTitle')"
          :filter-placeholder="$t('documents.projectFilterPlaceholder')"
          :ungrouped-label="$t('documents.ungrouped')"
          edit-enabled
          @focus-main="focusZone = 'main'"
          @data-changed="onProjectListDataChanged"
        >
          <template #loading>
            {{ $t('chat.picker.loading') }}
          </template>
          <template #filter-no-match="{ filter }">
            {{ $t('documents.projectFilterNoMatch', { filter }) }}
          </template>
        </ProjectListSidebar>
      </div>
    </template>

    <div v-if="!selectedProjectId" class="h-full flex items-center justify-center">
      <VEmptyState
        :headline="$t('documents.empty.noProjectHeadline')"
        :body="$t('documents.empty.noProjectBody')"
      />
    </div>

    <div
      v-else
      class="h-full min-h-0 flex flex-col relative"
      @dragenter="onDragEnter"
      @dragover="onDragOver"
      @dragleave="onDragLeave"
      @drop="onDrop"
    >
      <!-- Path crumb + search + actions (corporate-design §6.2): context left,
           icon actions right, "New document" the one primary action. -->
      <VToolbar>
        <VIconButton
          icon="back"
          :label="$t('documents.pathBack')"
          :disabled="!docsState.pathPrefix.value"
          @click="pathSegmentBack"
        />
        <nav class="doc-crumbs">
          <button type="button" class="doc-crumb" @click="navigateToRoot">/</button>
          <template v-for="(seg, idx) in breadcrumbSegments" :key="idx">
            <span v-if="idx > 0" class="doc-crumb-sep">/</span>
            <button type="button" class="doc-crumb" @click="navigateToSegment(idx)">{{ seg }}</button>
          </template>
        </nav>
        <template #end>
          <div class="w-[200px] shrink-0">
            <VInput
              v-model="search"
              size="sm"
              :placeholder="$t('documents.searchPlaceholder')"
            />
          </div>
          <VIconButton icon="add-folder" :label="$t('documents.newFolder')" @click="openNewFolder" />
          <VIconButton icon="add-file" tooltip="left" :label="$t('documents.addNew')" @click="openCreateInNotepad" />
        </template>
      </VToolbar>

      <!-- Bulk-action bar — appears once at least one document is selected -->
      <div
        v-if="selectedCount > 0"
        class="doc-selectionbar"
      >
        <span class="font-medium">
          {{ $t('documents.selection.count', { count: selectedCount }) }}
        </span>
        <VButton variant="plain" size="sm" @click="clearSelection">
          {{ $t('documents.selection.clear') }}
        </VButton>
        <div class="flex-1"></div>
        <VButton
          variant="secondary"
          size="sm"
          icon="download"
          :loading="exportBusy"
          :disabled="bulkBusy"
          @click="exportSelected"
        >
          {{ $t('documents.selection.export') }}
        </VButton>
        <VButton
          variant="secondary"
          size="sm"
          icon="check"
          :disabled="bulkBusy || exportBusy || selectedIds.size === 0"
          @click="openReviewModal(ReviewDecision.APPROVE)"
        >
          {{ $t('documents.selection.approve') }}
        </VButton>
        <VButton
          variant="secondary"
          size="sm"
          icon="close"
          :disabled="bulkBusy || exportBusy || selectedIds.size === 0"
          @click="openReviewModal(ReviewDecision.REJECT)"
        >
          {{ $t('documents.selection.reject') }}
        </VButton>
        <VButton
          variant="secondary"
          size="sm"
          :disabled="bulkBusy || exportBusy"
          @click="openMoveModal"
        >
          {{ $t('documents.selection.move') }}
        </VButton>
        <VButton
          variant="secondary"
          size="sm"
          icon="copy"
          :disabled="bulkBusy || exportBusy"
          @click="openCopyModal"
        >
          {{ $t('documents.selection.copy') }}
        </VButton>
        <VButton
          variant="danger"
          size="sm"
          icon="delete"
          :disabled="bulkBusy || exportBusy"
          @click="showTrashModal = true"
        >
          {{ $t('documents.selection.trash') }}
        </VButton>
      </div>

      <VAlert v-if="docsState.error.value" variant="error" class="m-4">
        <span>{{ docsState.error.value }}</span>
      </VAlert>

      <VAlert v-if="notice" variant="success" class="m-4">
        <span>{{ notice }}</span>
      </VAlert>

      <div class="flex-1 min-h-0 overflow-y-auto">
        <div v-if="docsState.loading.value" class="p-6 text-sm opacity-60">
          {{ $t('documents.loading') }}
        </div>
        <div v-else-if="isEmpty" class="p-6">
          <VEmptyState
            :headline="$t('documents.empty.folderHeadline')"
            :body="$t('documents.empty.folderBody')"
          />
        </div>
        <table v-else class="w-full text-sm">
          <thead class="doc-thead sticky top-0 z-[1]">
            <tr>
              <th class="text-left pl-4 pr-1 py-2 w-8">
                <VCheckbox
                  :model-value="allSelected"
                  :indeterminate="someSelected"
                  :disabled="docsState.items.value.length === 0 && visibleSubFolders.length === 0"
                  @update:model-value="toggleAll"
                />
              </th>
              <th class="text-left px-2 py-2 w-8"></th>
              <th class="text-left px-2 py-2">{{ $t('explorer.colName') }}</th>
              <th class="text-left px-2 py-2 w-12" :title="$t('explorer.colStatusTitle')">{{ $t('explorer.colStatus') }}</th>
              <th class="text-left px-2 py-2 w-24">{{ $t('explorer.colKind') }}</th>
              <th class="text-left px-2 py-2 w-32">{{ $t('explorer.colTags') }}</th>
              <th class="text-right px-2 py-2 w-20">{{ $t('explorer.colSize') }}</th>
              <th class="text-left px-2 py-2 w-28">{{ $t('explorer.colCreated') }}</th>
              <th class="text-left px-2 py-2 w-28">{{ $t('explorer.colUpdated') }}</th>
              <th class="text-left px-2 py-2 w-32">{{ $t('explorer.colBy') }}</th>
              <th class="w-10 pr-3 py-2"></th>
            </tr>
          </thead>
          <tbody>
            <tr
              v-for="folder in visibleSubFolders"
              :key="`f:${folder}`"
              class="doc-row"
              :class="{ 'doc-row-selected': isFolderSelected(folder) }"
              :title="packageOf(folder) ? $t('documents.openAppTitle') : undefined"
              @click="onFolderClick(folder, $event)"
            >
              <td class="pl-4 pr-1 py-1.5" @click.stop>
                <VCheckbox
                  :model-value="isFolderSelected(folder)"
                  @update:model-value="toggleFolder(folder)"
                />
              </td>
              <td class="px-2 py-1.5">
                <VIcon :name="packageOf(folder) ? packageIcon(packageOf(folder)?.app) : 'folder'" class="doc-row-icon" />
              </td>
              <td class="px-2 py-1.5 font-medium">{{ folder }}</td>
              <td class="px-2 py-1.5"></td>
              <td class="px-2 py-1.5 doc-meta">{{ packageOf(folder) ? (packageOf(folder)?.kind ?? 'application') : $t('explorer.folder') }}</td>
              <td class="px-2 py-1.5"></td>
              <td class="px-2 py-1.5"></td>
              <td class="px-2 py-1.5"></td>
              <td class="px-2 py-1.5"></td>
              <td class="px-2 py-1.5"></td>
              <td class="pr-3 py-1.5 text-right" @click.stop>
                <RowActionsMenu
                  :items="folderMenuItems"
                  :title="$t('documents.rowMenu.title')"
                  @select="(k) => onFolderAction(folder, k)"
                />
              </td>
            </tr>
            <tr
              v-for="doc in docsState.items.value"
              :key="doc.id"
              class="doc-row"
              :class="{ 'doc-row-selected': isSelected(doc.id) }"
              @click="openInNotepad(doc.id)"
            >
              <td class="pl-4 pr-1 py-1.5" @click.stop>
                <VCheckbox
                  :model-value="isSelected(doc.id)"
                  @update:model-value="toggleDoc(doc.id)"
                />
              </td>
              <td class="px-2 py-1.5">
                <DocumentIcon :kind="doc.kind ?? null" :mime-type="doc.mimeType ?? null" />
              </td>
              <td class="px-2 py-1.5">
                <div class="flex items-center gap-2 min-w-0">
                  <span
                    v-if="doc.color"
                    class="size-2 rounded-full flex-shrink-0"
                    :class="accentColorDotClass(doc.color)"
                    :aria-label="`color ${doc.color}`"
                  />
                  <div class="font-medium truncate">{{ doc.title || fileBasename(doc.path) }}</div>
                </div>
                <div class="text-xs opacity-60 font-mono truncate">{{ doc.path }}</div>
              </td>
              <td class="px-2 py-1.5">
                <VReviewBadge :review-state="doc.reviewState" />
              </td>
              <td class="px-2 py-1.5 text-xs opacity-70">{{ doc.kind ?? '—' }}</td>
              <td class="px-2 py-1.5 text-xs opacity-70 truncate">
                {{ (doc.tags ?? []).join(', ') }}
              </td>
              <td class="px-2 py-1.5 text-right text-xs">{{ formatSize(doc.size) }}</td>
              <td class="px-2 py-1.5 text-xs">{{ formatDate(doc.createdAtMs) }}</td>
              <td class="px-2 py-1.5 text-xs">{{ formatDate(doc.updatedAtMs) }}</td>
              <td class="px-2 py-1.5 text-xs opacity-70 truncate">{{ doc.createdBy ?? '—' }}</td>
              <td class="pr-3 py-1.5 text-right" @click.stop>
                <RowActionsMenu
                  :items="rowMenuItems(doc)"
                  :title="$t('documents.rowMenu.title')"
                  :empty-label="$t('documents.rowMenu.empty')"
                  @select="(k) => onRowAction(doc, k)"
                />
              </td>
            </tr>
          </tbody>
        </table>
      </div>

      <div
        v-if="totalPages > 1"
        class="doc-pager"
      >
        <VIconButton
          icon="back"
          :label="$t('documents.pagePrevious')"
          :disabled="docsState.page.value === 0"
          @click="gotoPage(docsState.page.value - 1)"
        />
        <span class="opacity-70">
          {{ docsState.page.value + 1 }} / {{ totalPages }}
          <span class="opacity-50 ml-2">({{ docsState.totalCount.value }} {{ t('documents.totalItems') }})</span>
        </span>
        <VIconButton
          icon="forward"
          :label="$t('documents.pageNext')"
          :disabled="docsState.page.value >= totalPages - 1"
          @click="gotoPage(docsState.page.value + 1)"
        />
      </div>

      <!-- External file drop overlay -->
      <div
        v-if="isDragOver"
        class="absolute inset-0 z-10 flex items-center justify-center bg-primary/10 border-2 border-dashed border-primary pointer-events-none"
      >
        <span class="text-sm font-medium text-primary">{{ $t('documents.dropHint') }}</span>
      </div>
    </div>

    <!-- Bulk move to another folder -->
    <VModal
      v-model="showMoveModal"
      :title="$t('documents.selection.moveTitle')"
      :description="bulkBusy ? undefined : $t('documents.selection.moveBody', { count: selectedCount })"
      size="sm"
      :close-on-backdrop="!bulkBusy"
    >
      <p v-if="bulkBusy" class="text-sm">
        {{ $t('documents.selection.moveRunning', { moved: bulkProgress }) }}
      </p>
      <div v-else class="flex flex-col gap-1">
        <VInput
          v-model="moveTargetPath"
          :label="$t('documents.selection.moveTargetLabel')"
          :placeholder="$t('documents.selection.customPathPlaceholder')"
          :suggestions="moveFolderSuggestions"
        />
        <p v-if="docsState.foldersTruncated.value" class="text-xs text-(--v-label-secondary)">
          {{ $t('documents.selection.folderSuggestionsTruncated') }}
        </p>
      </div>
      <template #actions>
        <VButton
          v-if="bulkBusy"
          variant="secondary"
          :disabled="bulkAbort"
          @click="bulkAbort = true"
        >
          {{ $t('documents.selection.stop') }}
        </VButton>
        <VButton v-else variant="secondary" @click="showMoveModal = false">
          {{ $t('common.cancel') }}
        </VButton>
        <VButton variant="primary" :loading="bulkBusy" @click="confirmMove">
          {{ $t('documents.selection.moveConfirm') }}
        </VButton>
      </template>
    </VModal>

    <!-- Bulk copy to another project/folder -->
    <VModal
      v-model="showCopyModal"
      :title="$t('documents.selection.copyTitle')"
      :description="bulkBusy ? undefined : $t('documents.selection.copyBody', { count: selectedCount })"
      size="sm"
      :close-on-backdrop="!bulkBusy"
    >
      <p v-if="bulkBusy" class="text-sm">
        {{ $t('documents.selection.copyRunning', { copied: bulkProgress }) }}
      </p>
      <div v-else class="flex flex-col gap-4">
        <VSelect
          v-model="copyTargetProject"
          :options="copyProjectOptions"
          :label="$t('documents.selection.copyTargetProjectLabel')"
          @update:model-value="onCopyProjectChange"
        />
        <div class="flex flex-col gap-1">
          <VInput
            v-model="copyTargetPath"
            :label="$t('documents.selection.copyTargetFolderLabel')"
            :placeholder="$t('documents.selection.customPathPlaceholder')"
            :suggestions="copyFolderSuggestions"
            :disabled="copyFoldersLoading"
          />
          <p v-if="copyFoldersTruncated" class="text-xs text-(--v-label-secondary)">
            {{ $t('documents.selection.folderSuggestionsTruncated') }}
          </p>
        </div>
        <VCheckbox
          v-model="copyOverwrite"
          :label="$t('documents.selection.copyOverwriteLabel')"
          :help="$t('documents.selection.copyOverwriteHelp')"
        />
      </div>
      <template #actions>
        <VButton
          v-if="bulkBusy"
          variant="secondary"
          :disabled="bulkAbort"
          @click="bulkAbort = true"
        >
          {{ $t('documents.selection.stop') }}
        </VButton>
        <VButton v-else variant="secondary" @click="showCopyModal = false">
          {{ $t('common.cancel') }}
        </VButton>
        <VButton variant="primary" :loading="bulkBusy" @click="confirmCopy">
          {{ $t('documents.selection.copyConfirm') }}
        </VButton>
      </template>
    </VModal>

    <!-- Bulk review: approve / reject the selected documents -->
    <VModal
      v-model="showReviewModal"
      :title="reviewDecision === ReviewDecision.APPROVE
        ? $t('documents.selection.approveTitle')
        : $t('documents.selection.rejectTitle')"
      size="sm"
      :close-on-backdrop="!bulkBusy"
    >
      <p class="text-sm">
        {{ reviewDecision === ReviewDecision.APPROVE
          ? $t('documents.selection.approveBody', { count: reviewCount })
          : $t('documents.selection.rejectBody', { count: reviewCount }) }}
      </p>
      <div class="mt-2">
        <VInput
          v-model="reviewComment"
          :label="$t('documents.selection.reviewCommentLabel')"
          :placeholder="$t('documents.selection.reviewCommentPlaceholder')"
          :disabled="bulkBusy"
        />
      </div>
      <template #actions>
        <VButton variant="secondary" :disabled="bulkBusy" @click="showReviewModal = false">
          {{ $t('common.cancel') }}
        </VButton>
        <VButton variant="primary" filled :loading="bulkBusy" @click="confirmReview">
          {{ reviewDecision === ReviewDecision.APPROVE
            ? $t('documents.selection.approve')
            : $t('documents.selection.reject') }}
        </VButton>
      </template>
    </VModal>

    <!-- Bulk move to trash -->
    <VModal
      v-model="showTrashModal"
      :title="$t('documents.selection.trashTitle')"
      size="sm"
      :close-on-backdrop="!bulkBusy"
    >
      <p v-if="bulkBusy" class="text-sm">
        {{ $t('documents.selection.trashRunning', { trashed: bulkProgress }) }}
      </p>
      <p v-else class="text-sm">
        {{ $t('documents.selection.trashBody', { count: selectedCount }) }}
      </p>
      <template #actions>
        <VButton
          v-if="bulkBusy"
          variant="secondary"
          :disabled="bulkAbort"
          @click="bulkAbort = true"
        >
          {{ $t('documents.selection.stop') }}
        </VButton>
        <VButton v-else variant="secondary" @click="showTrashModal = false">
          {{ $t('common.cancel') }}
        </VButton>
        <VButton variant="danger" filled :loading="bulkBusy" @click="confirmTrash">
          {{ $t('documents.selection.trash') }}
        </VButton>
      </template>
    </VModal>

    <!-- Rename (file: one call, folder: chunked) -->
    <VModal
      :model-value="renameTarget !== null"
      :title="$t('documents.rename.title')"
      size="sm"
      :close-on-backdrop="!bulkBusy"
      @update:model-value="(v) => { if (!v && !bulkBusy) renameTarget = null; }"
    >
      <p v-if="bulkBusy" class="text-sm">
        {{ $t('documents.rename.running', { renamed: bulkProgress }) }}
      </p>
      <form v-else id="document-rename-form" @submit.prevent="confirmRename">
        <VInput
          v-model="renameName"
          :label="$t('documents.rename.label')"
          :error="renameError"
        />
      </form>
      <template #actions>
        <VButton
          v-if="bulkBusy"
          variant="secondary"
          :disabled="bulkAbort"
          @click="bulkAbort = true"
        >
          {{ $t('documents.selection.stop') }}
        </VButton>
        <VButton v-else variant="secondary" @click="renameTarget = null">
          {{ $t('common.cancel') }}
        </VButton>
        <VButton type="submit" form="document-rename-form" variant="primary" :loading="bulkBusy">
          {{ $t('documents.rename.confirm') }}
        </VButton>
      </template>
    </VModal>

    <!-- Single-file delete (→ trash) -->
    <VModal
      :model-value="pendingDelete !== null"
      :title="$t('documents.selection.trashTitle')"
      size="sm"
      :close-on-backdrop="!deleteBusy"
      @update:model-value="(v) => { if (!v) pendingDelete = null; }"
    >
      <p class="text-sm">
        {{ $t('documents.rowMenu.deleteBody', {
          name: pendingDelete ? (pendingDelete.title || fileBasename(pendingDelete.path)) : '',
        }) }}
      </p>
      <template #actions>
        <VButton variant="secondary" :disabled="deleteBusy" @click="pendingDelete = null">
          {{ $t('common.cancel') }}
        </VButton>
        <VButton variant="danger" filled :loading="deleteBusy" @click="confirmRowDelete">
          {{ $t('documents.selection.trash') }}
        </VButton>
      </template>
    </VModal>

    <!-- New (virtual) folder -->
    <VModal v-model="showNewFolderModal" :title="$t('documents.newFolderDialog.title')" size="sm">
      <form id="document-new-folder-form" @submit.prevent="confirmNewFolder">
        <VInput
          v-model="newFolderName"
          :label="$t('documents.newFolderDialog.nameLabel')"
          :placeholder="$t('documents.newFolderDialog.namePlaceholder')"
          :help="$t('documents.newFolderDialog.nameHelp')"
          :error="newFolderError"
        />
      </form>
      <template #actions>
        <VButton variant="secondary" @click="showNewFolderModal = false">
          {{ $t('common.cancel') }}
        </VButton>
        <VButton type="submit" form="document-new-folder-form" variant="primary">
          {{ $t('documents.newFolderDialog.create') }}
        </VButton>
      </template>
    </VModal>
  </EditorShell>
</template>

<style scoped>
/* corporate-design §6.2/§7.3 — path crumbs, selection bar, rows. */
.doc-crumbs { display: flex; align-items: center; gap: 2px; min-width: 0; overflow: hidden; font-family: var(--v-font-mono); font-size: 12.5px; }
.doc-crumb { padding: 2px 4px; border: 0; border-radius: 4px; background: transparent; color: var(--v-label-secondary); cursor: pointer; white-space: nowrap; }
.doc-crumb:hover { background: var(--v-fill); color: var(--v-label); }
.doc-crumb-sep { color: var(--v-label-tertiary); }
.doc-selectionbar {
  display: flex;
  align-items: center;
  gap: 10px;
  min-height: 36px;
  padding: 2px 16px;
  border-bottom: 1px solid var(--v-separator);
  font-size: 12px;
  color: var(--v-label-secondary);
}
.doc-selectionbar { background: var(--v-selection); color: var(--v-label); font-size: 13px; }
.doc-thead { background: var(--v-surface); font-size: 12px; font-weight: 500; color: var(--v-label-secondary); }
.doc-thead :deep(th) { border-bottom: 1px solid var(--v-separator); }
.doc-row { border-bottom: 1px solid var(--v-separator); cursor: pointer; }
.doc-row:hover { background: color-mix(in srgb, var(--v-fill) 50%, transparent); }
.doc-row-selected { background: var(--v-selection); }
.doc-row-icon { color: var(--v-label-secondary); }
.doc-meta { color: var(--v-label-secondary); }
.doc-pager { display: flex; align-items: center; gap: 8px; padding: 6px 12px; border-top: 1px solid var(--v-separator); font-size: 13px; color: var(--v-label-secondary); }
</style>
