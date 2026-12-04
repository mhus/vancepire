<script setup lang="ts">
/**
 * Unified editor surface for the {@code /cortex} route. Two boot modes are
 * driven purely by URL params:
 *
 *  - With {@code ?sessionId=…}: session-bound. Resolves session →
 *    project, restores open-tabs from the session document, mounts
 *    the chat right-panel + {@code CortexClientToolService} tool
 *    surface, enables the bind-icon and chat-bound persistence.
 *  - With {@code ?project=…} (no sessionId): chatless. Project comes
 *    from URL, optional {@code ?doc=…} deep-link, optional
 *    {@code ?path=…&create=1} to auto-open the create-document modal.
 *    Right-panel collapses by default; the user can toggle it open
 *    (session-picker content lands here later).
 *
 * The right-panel toggle is always available regardless of mode —
 * a stupid show/hide switch on top of the slot.
 */
import { computed, nextTick, onBeforeUnmount, onMounted, provide, ref, watch, type Ref } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  type Crumb,
  EditorShell,
  type FocusZone,
  VAlert,
  VANCE_LINK_HANDLER_KEY,
  type VanceLinkHandler,
  VButton,
  VDropdown,
  VEmptyState,
  VIcon,
  VIconButton,
  useConfirm,
} from '@/components';
import { brainFetch } from '@vance/shared';
import type {
  DocumentDto,
  SessionSummaryRichDto,
} from '@vance/generated';
import { useTenantProjects } from '@composables/useTenantProjects';
import DocumentPresenceStrip from '@/ws/DocumentPresenceStrip.vue';
import { brainFetchText } from '@vance/shared';
import { resolveKindFor } from '@vance/kind-registry';
import {
  isAudioVideoMime,
  tryThreeWayMerge,
} from '@/composables/useDocumentChangeReaction';
import { onDocumentChanged } from '@/ws/wsConnectionStore';
import { useDocumentRefStore } from '@/kindViews/documentRefStore';
import { isBinaryDoc, isBinaryMime } from './stores/cortexStore';
import { isAgeDocument } from '@vance/age';
import { useCortexStore } from './stores/cortexStore';
import {
  readCortexView,
  writeCortexView,
  type CortexView,
} from './cortexUrl';
import { resolveDocumentIdByPath } from './resolveDocumentPath';
import { resolveHelpPath } from './help';
import { CortexClientToolService } from './clientToolService';
import { DesktopAgentToolService } from '@/platform/desktopAgentTools';
import { useDocumentInvalidate } from './composables/useDocumentInvalidate';
import FileTreeSidebar from './components/FileTreeSidebar.vue';
import EditorTabs from './components/EditorTabs.vue';
import TabRendererHost from './components/TabRendererHost.vue';
import CortexRightPanel from './components/CortexRightPanel.vue';
import CreateDocumentModal, {
  type CreateModalResult,
} from './components/CreateDocumentModal.vue';
import NewFolderModal from './components/NewFolderModal.vue';
import NewMarkdownModal from './components/NewMarkdownModal.vue';
import MoveCopyDocumentModal from './components/MoveCopyDocumentModal.vue';
import { moveOrCopyDocument, type MoveCopyRequest } from './moveCopyDocument';
import RenameDocumentModal from './components/RenameDocumentModal.vue';
import { useDocuments } from '@/composables/useDocuments';
import OpenDocumentModal from './components/OpenDocumentModal.vue';
import TranslateDialog from './components/TranslateDialog.vue';
import AgeTransformDialog from './components/AgeTransformDialog.vue';
import {
  cortexMenuItemLabel,
  cortexMenuItemsFor,
  isCortexMenuItemEnabled,
  type CortexMenuContext,
  type CortexMenuItem,
} from '@/platform/cortexMenu';
import { registerTranslateMenuItems } from './translateMenu';
import {
  IN_PLACE_NAVIGATION_EVENT,
  navigateTo,
  pushUrl,
  replaceUrl,
} from '@/platform/navigate';
import { recallProject, rememberProject } from '@/platform/lastProject';

// How the chat binds to a Cortex document for per-turn LLM context.
//  - 'auto'   (default): the bound doc follows the active tab, and the
//              current text selection rides along with each steer.
//  - 'pinned': the bound doc is locked to one specific document
//              regardless of which tab is active (the old "bind file"
//              behaviour).
//  - 'off':    nothing is bound.
type ChatBindMode = 'auto' | 'pinned' | 'off';

// Session-id is read from the URL synchronously so the rest of the
// script setup can branch on it (e.g. {@link clientToolService}). Boot
// still happens in {@link onMounted}.
const initialSessionId = new URLSearchParams(window.location.search).get('sessionId');
const sessionId = ref<string | null>(initialSessionId);
const sessionTitle = ref<string | null>(null);
const projectId = ref<string | null>(null);
// Chat-binding mode + the explicitly pinned document (only meaningful
// while {@link chatBindMode} is 'pinned'). The document actually bound
// to the chat this turn is derived from these — see
// {@link chatBoundDocumentId}.
const chatBindMode = ref<ChatBindMode>('auto');
const pinnedDocumentId = ref<string | null>(null);
const focusZone = ref<FocusZone>('main');
// The file tree, for the imperative "reveal" calls the breadcrumb makes.
const treeRef = ref<InstanceType<typeof FileTreeSidebar> | null>(null);

// Auto-Target: when on (default), the document tree auto-reveals the
// active tab's file — same effect as clicking the 🎯 button in the tree
// header, but on every tab switch. Like the suggestions toggle this is a
// genuine user PREFERENCE, not per-view state: it persists in localStorage
// so it survives refresh, hard navigations (chat ↔ chatless, explorer →
// cortex) and new browser tabs. The URL `at` param only *mirrors* the
// current value (so a shared/bookmarked URL carries it); on boot
// localStorage wins over the URL. Toggled via the View menu.
const AUTOTARGET_STORAGE_KEY = 'vance:cortex:auto-target';
function loadAutoTargetPref(): boolean {
  try {
    const raw = window.localStorage.getItem(AUTOTARGET_STORAGE_KEY);
    if (raw === null) {
      // No stored choice yet — honour an explicit URL override once
      // (e.g. a shared link with at=0), otherwise default on.
      return new URLSearchParams(window.location.search).get('at') !== '0';
    }
    return raw !== '0';
  } catch {
    return true; // storage unavailable (private mode, …) → default on
  }
}
const autoTarget = ref(loadAutoTargetPref());

// Follow-up suggestions: when on (default), the code editor asks the
// brain for an inline completion after a few seconds of typing pause
// and shows it as a ghost tooltip at the cursor (accept with Tab).
// This is a genuine user PREFERENCE, not per-view state: it persists in
// localStorage so it survives refresh, hard navigations (chat ↔ chatless,
// explorer → cortex) and new browser tabs. The URL `sg` param only
// *mirrors* the current value (so a shared/bookmarked URL carries it);
// on boot localStorage wins over the URL. Toggled via the View menu;
// DocumentTabShell injects the flag.
const SUGGESTIONS_STORAGE_KEY = 'vance:cortex:suggestions';
function loadSuggestionsPref(): boolean {
  try {
    const raw = window.localStorage.getItem(SUGGESTIONS_STORAGE_KEY);
    if (raw === null) {
      // No stored choice yet — honour an explicit URL override once
      // (e.g. a shared link with sg=0), otherwise default on.
      return new URLSearchParams(window.location.search).get('sg') !== '0';
    }
    return raw !== '0';
  } catch {
    return true; // storage unavailable (private mode, …) → default on
  }
}
const suggestionsEnabled = ref(loadSuggestionsPref());

// Session-bound mode = there's a sessionId on this tab. Used everywhere
// the chat-bound logic, persistence, bind-icon, etc. needs to gate.
const hasSession = computed(() => sessionId.value !== null);

// Right-panel visibility — stupid show/hide toggle. Default is open
// when chat is available, closed otherwise. The toggle works regardless
// of state; when no session is bound the slot stays empty (session-
// picker lands in phase 2).
const rightPanelOpen = ref(hasSession.value);

const store = useCortexStore();

// The document actually bound to the chat this turn — forwarded down to
// the composer as per-turn LLM context. Derived from {@link chatBindMode}:
// in 'auto' it tracks the active tab so it always reflects the file the
// user is looking at; in 'pinned' it stays on the pinned document (unless
// that tab was closed); 'off' binds nothing.
const chatBoundDocumentId = computed<string | null>(() => {
  if (!hasSession.value) return null;
  switch (chatBindMode.value) {
    case 'auto':
      return store.activeTab?.id ?? null;
    case 'pinned':
      return pinnedDocumentId.value
        && store.openTabs.some((t) => t.id === pinnedDocumentId.value)
        ? pinnedDocumentId.value
        : null;
    default:
      return null;
  }
});

// Hijack vance:-doc links inside any descendant MarkdownView so a plain
// click opens the document as a tab instead of navigating away. Both
// modes benefit — chatless mode just doesn't have a chat bubble to do
// this for. Cross-project refs fall through to the default jump.
const onVanceLink: VanceLinkHandler = async ({
  documentId, projectId: refProjectId, newTab,
}) => {
  if (newTab) return false;
  if (!store.projectId || refProjectId !== store.projectId) return false;
  focusZone.value = 'main';
  try {
    await store.openFile(documentId);
  } catch (e) {
    console.warn('Editor: failed to open vance: link in editor', e);
    return false;
  }
  return true;
};
provide(VANCE_LINK_HANDLER_KEY, onVanceLink);

// Follow-up suggestion toggle for the code editors inside the tab
// shells (see the View menu + cortexUrl `sg` param).
provide('vance:follow-up-enabled', suggestionsEnabled);


const { projects: tenantProjects, reload: loadTenantProjects } = useTenantProjects();

const bootError = ref<string | null>(null);
const saving = ref(false);
const saveError = ref<string | null>(null);
const exportingPdf = ref(false);
const exportPdfError = ref<string | null>(null);

const showCreate = ref(false);
const createPrefill = ref<{ path: string } | null>(null);

const showNewFolder = ref(false);
const newFolderInitial = ref('');

const showNewMarkdown = ref(false);
const newMarkdownInitial = ref('');

const showRename = ref(false);
const showMoveCopy = ref(false);
const documentsApi = useDocuments();

const showOpenDocument = ref(false);

// True while initial state restoration is running. While set, the
// state-persistence watcher is muted — otherwise the per-{@code openFile}
// rebuild would echo the restored state straight back to the server.
const restoring = ref(false);

// True from setup until the boot sequence (project resolve, tree load,
// restoreView) has finished, but only when the URL declares tabs to open.
// Closes the gap before `restoring` flips on, where the editor would
// otherwise flash "No document open" for a document that is on its way.
const booting = ref(readCortexView().open.length > 0);

async function bootCortex(): Promise<void> {
  const params = new URLSearchParams(window.location.search);
  const pid = params.get('project') ?? params.get('projectId');
  if (sessionId.value) {
    await resolveSession(sessionId.value);
  } else if (pid) {
    await resolveProject(pid);
    // Optional URL-driven actions for the explorer → chatless handoff.
    // Read the one-shot params before restoreView(), which strips them.
    const createPath = params.get('path');
    if (params.get('create') === '1') {
      createPrefill.value = { path: createPath ?? '' };
      showCreate.value = true;
    } else if (createPath) {
      await openPathHandoff(pid, createPath);
    }
    // Open the tabs the URL declares (create/path are dropped in the process).
    await restoreView();
  } else {
    // Bare /cortex: fall back to the project this tab last worked in rather
    // than bouncing to the explorer. Checked against the project list first —
    // a remembered name can be stale, and resolveProject would turn that into
    // a boot error where the redirect below is the honest answer.
    await loadTenantProjects();
    const remembered = recallProject(tenantProjects.value.map((p) => p.name));
    if (remembered) {
      await resolveProject(remembered);
      await restoreView();
    } else {
      navigateTo('/documents', { replace: true });
    }
  }
}

onMounted(async () => {
  try {
    await bootCortex();
  } finally {
    booting.value = false;
  }
});

/**
 * Cortex bootstrap: resolve project via the session list, restore
 * open-tabs from the session document. The list is owner-scoped so
 * the user only sees their own sessions; if id is not found we surface
 * a recoverable error rather than redirecting.
 */
async function resolveSession(id: string): Promise<void> {
  try {
    const sessions = await brainFetch<SessionSummaryRichDto[]>('GET', 'sessions');
    const match = sessions.find((s) => s.sessionId === id);
    if (!match) {
      bootError.value = `Session ${id} not found.`;
      return;
    }
    projectId.value = match.projectId;
    rememberProject(match.projectId);
    sessionTitle.value = match.title ?? null;
    // See resolveProject() — seed the documentRefStore so embed
    // NodeViews can resolve `vance:` URIs without an explicit project
    // authority.
    useDocumentRefStore().setCurrentProject(match.projectId);
    void loadTenantProjects();
    await store.loadList(match.projectId);
    await restoreView();
  } catch (e) {
    bootError.value = e instanceof Error ? e.message : 'Failed to load session.';
  }
}

/**
 * Chatless bootstrap: project is given via URL — no session involved.
 * Tab state is ephemeral by design (deep-links via {@code ?doc=…} cover
 * the bookmark case; we don't persist multi-tab state to the server).
 */
async function resolveProject(pid: string): Promise<void> {
  try {
    projectId.value = pid;
    rememberProject(pid);
    // Seed the documentRefStore so any embedded `vance:` URI inside
    // a doc (workspace embed-block, chat history loaded later, …) can
    // resolve without an explicit authority. Without this, the embed
    // NodeView fails with "No project context to resolve vance: URI".
    useDocumentRefStore().setCurrentProject(pid);
    void loadTenantProjects();
    await store.loadList(pid);
  } catch (e) {
    bootError.value = e instanceof Error ? e.message : 'Failed to load project.';
  }
}

// ──────────────── URL-as-truth view-state ────────────────
// Cortex holds its whole per-view state (open tabs, active tab, chat-bind,
// auto-target) in the URL — see cortexUrl.ts for the rationale. That makes
// it survive hard navigations (chat ↔ chatless), browser history, F5 and
// bookmarking, and keeps every browser tab independent with no shared
// storage to race on. The LLM-facing "bound file" travels with each steer
// (see ChatComposer.boundDocumentId), so none of this needs the server.

// The last active-doc id we wrote to the URL. Used to decide push vs.
// replace: switching the active document is navigable history (pushState);
// pure open-set or preference edits update the current entry (replaceState).
let lastActiveDoc: string | null = null;

/**
 * Resolve a `?path=` deep-link into the URL's open-tab set.
 *
 * Cortex addresses tabs by document id, but a link from outside only knows the
 * path: a starred tile stores `(project, path)` because that is the stable
 * business key, and a run's definition link does the same. Resolving here rather
 * than at the sender keeps Mongo ids out of stored data and out of the address
 * bar.
 *
 * The loaded file list is only a fast path: it is one page (500 entries), so a
 * miss there says nothing about whether the document exists. The authority is
 * `documents/by-path`, and only its 404 justifies the boot error.
 *
 * Rewrites the URL *before* {@link restoreView} runs, so the resolved tab travels
 * through the normal open/doc contract instead of needing a second opening path.
 * A path that does not resolve is a dead end for the whole navigation, so it
 * surfaces as a boot error rather than an empty editor.
 *
 * The write is *awaited*, and the whole handoff hangs on it: the rewrite goes
 * through the router now, which updates the address bar a few microtasks after
 * the call returns. Without the await, {@link restoreView} read the address as
 * it was *before* this — a URL with `path=` and no `open=` — opened nothing,
 * and then normalised that empty view back onto the URL, cancelling the
 * in-flight write. The tile flashed the right address and landed on an empty
 * Cortex.
 */
async function openPathHandoff(pid: string, rawPath: string): Promise<void> {
  const wanted = rawPath.replace(/^\/+/, '');
  if (!wanted) return;
  let id: string | null;
  try {
    id = await resolveDocumentIdByPath(pid, wanted, store.files);
  } catch (e) {
    bootError.value = e instanceof Error ? e.message : `Failed to resolve '${wanted}'.`;
    return;
  }
  if (!id) {
    bootError.value = `No document '${wanted}' in project '${pid}'.`;
    return;
  }
  const view = readCortexView();
  const open = view.open.includes(id) ? view.open : [...view.open, id];
  const qs = writeCortexView(window.location.search, { ...view, open, doc: id });
  await replaceUrl(`/cortex${qs ? `?${qs}` : ''}`);
}

/** Snapshot the current view from the store + preference refs. */
function currentView(): CortexView {
  return {
    open: store.openTabs.map((t) => t.id),
    doc: store.activeTabId ?? null,
    bind: chatBindMode.value,
    pinned: chatBindMode.value === 'pinned' ? pinnedDocumentId.value : null,
    autoTarget: autoTarget.value,
    suggestions: suggestionsEnabled.value,
  };
}

/**
 * Write the current view into the URL. The equality guard is the central
 * anti-flip-flop net: if the target URL already matches, we write nothing,
 * so a popstate-driven store mutation can never echo back a redundant
 * history write.
 */
function syncUrl(mode: 'push' | 'replace'): void {
  const qs = writeCortexView(window.location.search, currentView());
  const next = `${window.location.pathname}${qs ? `?${qs}` : ''}`;
  if (next === `${window.location.pathname}${window.location.search}`) return;
  if (mode === 'push') pushUrl(next);
  else replaceUrl(next);
}

/**
 * Bring the store + preferences in line with whatever the URL declares.
 * Used on boot and on browser back/forward (popstate). Runs under the
 * {@link restoring} guard so the sync watchers stay muted while we mutate;
 * the equality guard in {@link syncUrl} covers any late watcher flush.
 */
async function restoreView(): Promise<void> {
  const view = readCortexView();
  restoring.value = true;
  try {
    // Open tabs the URL declares that aren't open yet (URL order).
    for (const id of view.open) {
      try {
        await store.openFile(id);
      } catch {
        // Document gone or unreadable — skip silently.
      }
    }
    // Close tabs the URL no longer lists (back/forward reverting an open).
    // Persist unsaved edits first so a history step can't drop them.
    for (const tab of [...store.openTabs]) {
      if (view.open.includes(tab.id)) continue;
      if (tab.dirty) {
        try {
          await store.saveTab(tab.id);
        } catch {
          // best-effort — closing anyway to honour the URL
        }
      }
      store.closeTab(tab.id);
    }
    // Active tab.
    if (view.doc && store.openTabs.some((t) => t.id === view.doc)) {
      store.setActiveTab(view.doc);
    }
    // Preferences, with a graceful fallback when the pinned doc is gone.
    if (view.bind === 'pinned' && view.pinned && store.openTabs.some((t) => t.id === view.pinned)) {
      chatBindMode.value = 'pinned';
      pinnedDocumentId.value = view.pinned;
    } else if (view.bind === 'off') {
      chatBindMode.value = 'off';
      pinnedDocumentId.value = null;
    } else {
      chatBindMode.value = 'auto';
      pinnedDocumentId.value = null;
    }
    // autoTarget + suggestionsEnabled are NOT restored from the URL here:
    // both are localStorage-backed user preferences (source of truth), the
    // URL merely mirrors them. Overwriting from the URL would flip a pref
    // back on after a hard navigation dropped the at/sg param.
    lastActiveDoc = store.activeTabId ?? null;
    // Normalise the URL once (canonical param set, transient params dropped).
    syncUrl('replace');
  } finally {
    restoring.value = false;
  }
}

// Mirror open tabs + active tab into the URL. Active-doc changes are
// navigable (pushState); background open/close or a pinned-doc cleanup
// only rewrite the current entry (replaceState). Also drop a stale 'pinned'
// binding when its tab is closed — otherwise it would silently bind nothing.
watch(
  () => [
    store.openTabs.map((t) => t.id).join(','),
    store.activeTabId ?? '',
  ] as const,
  () => {
    if (restoring.value) return;
    if (
      chatBindMode.value === 'pinned'
      && pinnedDocumentId.value
      && !store.openTabs.some((t) => t.id === pinnedDocumentId.value)
    ) {
      chatBindMode.value = 'auto';
      pinnedDocumentId.value = null;
    }
    const active = store.activeTabId ?? null;
    const mode = active !== lastActiveDoc ? 'push' : 'replace';
    lastActiveDoc = active;
    syncUrl(mode);
  },
);

// Preference edits (bind mode / pinned doc / auto-target / suggestions)
// are not navigation — update the current history entry in place.
watch([chatBindMode, pinnedDocumentId, autoTarget, suggestionsEnabled], () => {
  if (restoring.value) return;
  syncUrl('replace');
});

// Persist the suggestions + auto-target preferences across sessions/tabs.
// Unlike the other view-state these two are user-scoped, so they ALSO live
// in localStorage — the URL only mirrors them (see the ref declarations).
watch(suggestionsEnabled, (on) => {
  try {
    window.localStorage.setItem(SUGGESTIONS_STORAGE_KEY, on ? '1' : '0');
  } catch {
    // storage unavailable — preference stays session-only, that's fine
  }
});
watch(autoTarget, (on) => {
  try {
    window.localStorage.setItem(AUTOTARGET_STORAGE_KEY, on ? '1' : '0');
  } catch {
    // storage unavailable — preference stays session-only, that's fine
  }
});

// The project is the first breadcrumb — repeating it in the title read
// as "Cortex · test1 · test1 › …". The title carries what the crumbs
// cannot: which session this window is bound to.
const title = computed<string>(() => {
  if (hasSession.value && sessionTitle.value) return `Cortex · ${sessionTitle.value}`;
  return 'Cortex';
});

const projectLabel = computed<string | null>(() => {
  const id = projectId.value;
  if (!id) return null;
  const p = tenantProjects.value.find((x) => x.name === id);
  const titleStr = p?.title?.trim();
  return titleStr && titleStr.length > 0 ? titleStr : id;
});

/**
 * Session mode: jump back to chat picker with project pre-selected.
 * Chatless mode: jump back to /documents explorer with the same
 * project selected.
 */
function onProjectCrumbClick(): void {
  const id = projectId.value;
  if (!id) return;
  if (hasSession.value) {
    navigateTo(`/chat?project=${encodeURIComponent(id)}`);
  } else {
    navigateTo(`/documents?projectId=${encodeURIComponent(id)}`);
  }
}

/**
 * Show where the active document lives: expand the tree down to its
 * folder and scroll it into view.
 */
function onPathCrumbClick(): void {
  const path = store.activeTab?.path;
  if (!path) return;
  focusZone.value = 'sidebar';
  void nextTick(() => treeRef.value?.revealFolder(path));
}

const breadcrumbs = computed<Crumb[]>(() => {
  const crumbs: Crumb[] = [];
  if (projectLabel.value && projectId.value) {
    crumbs.push({ text: projectLabel.value, onClick: onProjectCrumbClick });
  } else if (projectLabel.value) {
    crumbs.push(projectLabel.value);
  }
  const path = store.activeTab?.path;
  if (path) {
    crumbs.push(path.includes('/') ? { text: path, onClick: onPathCrumbClick } : path);
  }
  return crumbs;
});

// ──────────────── Browser history (back/forward) ────────────────
// Replay the URL's view on popstate. restoreView() reconciles open tabs,
// active tab and preferences to match the history entry and writes nothing
// back (the URL is already at the target), so there is no flip-flop.
//
// Also re-reads sessionId from the URL so an in-place session switch
// (pushState) is correctly reverted when the user navigates back to the
// chatless URL. When the sessionId changes, a full reload is the safest
// path — the WS binding state, tool service, and chat panel all need
// to re-initialise for the new context.
function onPopState(): void {
  const urlSessionId = new URLSearchParams(window.location.search).get('sessionId');
  if (urlSessionId !== sessionId.value) {
    // Session context changed (back/forward across an in-place switch) —
    // reload to let the page boot cleanly with the new URL state.
    window.location.reload();
    return;
  }
  void restoreView();
}

const activeTab = computed(() => store.activeTab);

// ──────────────── Menu contributions ────────────────
// View, Actions and Extras each carry a slot at the bottom, fed by
// `platform/cortexMenu`. Two sources land in it: this file's own translate
// entries and nothing else. See
// platform/cortexMenu.ts for why the hard-wired entries above stay where
// they are.
//
// `t` is bound as `msg` because `t` is taken half a dozen times in this file
// as the name of a tab in a callback.
const { t: msg } = useI18n();
const confirmAction = useConfirm();

/** Errors and warnings from a menu entry. One line, dismissed by the next. */
const menuNotice = ref<{ text: string; variant: 'error' | 'warning' } | null>(null);

const menuContext = computed<CortexMenuContext | null>(() => {
  if (!projectId.value) return null;
  const tab = activeTab.value;
  const sel = store.currentSelection;
  return {
    projectId: projectId.value,
    document: tab
      ? {
          id: tab.id,
          path: tab.path,
          name: tab.name,
          mimeType: tab.mimeType ?? null,
          kind: tab.kind ?? null,
          // The editor's text, not the stored one: it is what the reader sees.
          text: tab.inlineText,
          dirty: tab.dirty,
        }
      : null,
    selection: sel
      ? { docPath: sel.docPath, from: sel.from, to: sel.to, text: sel.text }
      : null,
    openDocument: async (id: string) => {
      await store.openFile(id);
    },
    revealPath: async (path: string) => {
      await store.expandTo(path);
    },
  };
});

function contributedItems(slot: 'view' | 'actions' | 'extras'): CortexMenuItem[] {
  const ctx = menuContext.value;
  if (!ctx) return [];
  return cortexMenuItemsFor(slot, ctx);
}

const viewMenuItems = computed(() => contributedItems('view'));
const actionsMenuItems = computed(() => contributedItems('actions'));
const extrasMenuItems = computed(() => contributedItems('extras'));

function menuItemEnabled(item: CortexMenuItem): boolean {
  const ctx = menuContext.value;
  return ctx !== null && isCortexMenuItemEnabled(item, ctx);
}

function menuItemLabel(item: CortexMenuItem): string {
  return cortexMenuItemLabel(item);
}

/**
 * Run a contributed entry. A failure surfaces as a named line rather than as
 * nothing happening.
 */
async function runMenuItem(item: CortexMenuItem): Promise<void> {
  const ctx = menuContext.value;
  if (!ctx || !isCortexMenuItemEnabled(item, ctx)) return;
  menuNotice.value = null;
  try {
    await item.run(ctx);
  } catch (e) {
    menuNotice.value = {
      text: `${menuItemLabel(item)}: ${e instanceof Error ? e.message : 'failed'}`,
      variant: 'error',
    };
  }
}

// ──────────────── Translate ────────────────
const showTranslate = ref(false);
const translateMode = ref<'document' | 'selection'>('document');

/** The text the dialog works on — the whole body, or the marked passage. */
const translateSource = computed<string>(() => {
  if (translateMode.value === 'selection') return store.currentSelection?.text ?? '';
  return activeTab.value?.inlineText ?? '';
});

function openTranslate(mode: 'document' | 'selection'): void {
  if (!activeTab.value) return;
  translateMode.value = mode;
  showTranslate.value = true;
}

// ──────────────── Age Encrypt / Decrypt ────────────────
const showAgeTransform = ref(false);
const ageTransformMode = ref<'encrypt' | 'decrypt'>('encrypt');

/**
 * Actions → Encrypt is offered for ordinary text documents only: age
 * documents and binaries (no text buffer to encrypt)
 * (a computed answer, not the document) are out.
 */
const canEncryptActive = computed<boolean>(() => {
  const t = activeTab.value;
  if (!t || t.age) return false;
  if (isAgeDocument(t.kind, t.mimeType)) return false;
  return !isBinaryDoc(t);
});

/** Actions → Decrypt — only age documents (locked or unlocked alike). */
const canDecryptActive = computed<boolean>(() => !!activeTab.value?.age);

function openAgeTransform(mode: 'encrypt' | 'decrypt'): void {
  if (!activeTab.value) return;
  if (mode === 'encrypt' && !canEncryptActive.value) return;
  if (mode === 'decrypt' && !canDecryptActive.value) return;
  ageTransformMode.value = mode;
  showAgeTransform.value = true;
}

/**
 * Write the finished translation next to its source and open it.
 *
 * Same folder, the name the reader confirmed, the source's MIME type — a
 * translated Markdown file is still Markdown. A name that is already taken
 * comes back from the server as a conflict; it is reported rather than
 * resolved, because picking `manual.de.2.md` on somebody's behalf hides that
 * a translation already exists.
 */
async function onTranslated(
  payload: { text: string; name: string; truncated: boolean },
): Promise<void> {
  const source = activeTab.value;
  if (!source) return;
  const slash = source.path.lastIndexOf('/');
  const folder = slash >= 0 ? source.path.slice(0, slash) : '';
  const path = folder ? `${folder}/${payload.name}` : payload.name;
  try {
    await store.createFile({
      path,
      mimeType: source.mimeType ?? null,
      inlineText: payload.text,
    });
    await store.expandTo(path);
    menuNotice.value = payload.truncated
      ? { text: msg('cortex.translate.maybeTruncated'), variant: 'warning' }
      : null;
  } catch (e) {
    menuNotice.value = {
      text: `${msg('cortex.translate.failed')} ${e instanceof Error ? e.message : ''}`.trim(),
      variant: 'error',
    };
  }
}

/**
 * Help for the active document's kind, but only when there is no chat
 * session. With a session the same content lives in the right panel's
 * *Help* sub-tab; without one that panel is the session picker, so the
 * document help would be unreachable. Feeding EditorShell a path makes
 * it render the topbar "?" instead — one help surface at a time, never
 * two.
 */
const shellHelpPath = computed<string | undefined>(() =>
  hasSession.value ? undefined : resolveHelpPath(activeTab.value));


// ──────────────── Live document-change reactions ────────────────
interface TabReaction {
  path: string;
  pendingChange: Ref<string | null>;
  recentEditor: Ref<{ displayName: string; setAt: number } | null>;
  unsubscribe: () => void;
  fadeTimer: ReturnType<typeof setTimeout> | null;
}

const tabReactions = new Map<string, TabReaction>();
const tabReactionRevision = ref(0);
const RECENT_EDITOR_TTL_MS = 2500;

function tryApplyForTab(
  tabId: string,
  notification: { kind?: string },
): Promise<boolean> {
  const tab = store.openTabs.find((t) => t.id === tabId);
  if (!tab) {
    return Promise.resolve(true);
  }
  return runTryApply(tab, notification.kind ?? 'upserted');
}

/**
 * Body → canonical body for a kind with a full codec (parse + serialize), or
 * `null` when the kind has none. A body that does not parse is returned as it
 * is, so a broken document still takes part in the merge as plain text.
 */
function canonicalizerFor(
  tab: ReturnType<typeof store.openTabs.find> & object,
): ((text: string) => string) | null {
  const mime = tab.mimeType ?? '';
  const entry = resolveKindFor(tab.kind ?? null, mime);
  const { parse, serialize } = entry ?? {};
  if (!parse || !serialize) return null;
  return (text) => {
    try {
      return serialize(parse(text, mime), mime);
    } catch {
      return text;
    }
  };
}

async function runTryApply(
  tab: ReturnType<typeof store.openTabs.find> & object,
  _kind: string,
): Promise<boolean> {
  const mime = tab.mimeType ?? '';
  if (isAudioVideoMime(mime)) {
    return false;
  }
  if (!isBinaryMime(mime) && tab.dirty) {
    // No 3-way merge for age documents: the remote body is ciphertext,
    // so "merging" the decrypted buffer against it is meaningless noise.
    // The pending-change banner carries the decision instead — keep local
    // (next manual save wins) or accept remote (reload re-decrypts).
    // See planning/archive/age-encryption.md §5.3.
    if (tab.age) return false;
    const remoteText = await brainFetchText(
      `documents/${encodeURIComponent(tab.id)}/content`,
    );
    if (remoteText === null) {
      return false;
    }
    let outcome = tryThreeWayMerge(
      tab.baselineInlineText,
      tab.inlineText,
      remoteText,
    );
    if (!outcome.ok) {
      // A line merge cannot see through formatting: a writer that serialises
      // the whole body (a server tool, another client's codec) rewrites every
      // line even for a one-field change, and then any local edit "conflicts".
      // A codec kind can say what the same content looks like canonically, so
      // retry on those forms. Only as a fallback — the plain merge keeps
      // comments and layout, the canonical one does not.
      const canon = canonicalizerFor(tab);
      if (canon) {
        outcome = tryThreeWayMerge(
          canon(tab.baselineInlineText),
          canon(tab.inlineText),
          canon(remoteText),
        );
      }
    }
    if (!outcome.ok) {
      return false;
    }
    tab.inlineText = outcome.merged;
    tab.baselineInlineText = outcome.remote;
    tab.dirty = outcome.merged !== outcome.remote;
    return true;
  }
  await store.reloadTab(tab.id);
  return true;
}

function attachTabReaction(tab: ReturnType<typeof store.openTabs.find> & object): void {
  const pending: Ref<string | null> = ref(null);
  const recent: Ref<{ displayName: string; setAt: number } | null> = ref(null);
  const path = tab.path;
  const reaction: TabReaction = {
    path,
    pendingChange: pending,
    recentEditor: recent,
    unsubscribe: () => {},
    fadeTimer: null,
  };
  reaction.unsubscribe = onDocumentChanged(path, async (notification) => {
    const kind = notification.kind ?? 'upserted';
    try {
      const handled = await tryApplyForTab(tab.id, notification);
      if (!handled) {
        pending.value = kind;
        tabReactionRevision.value++;
      } else {
        const name = notification.editorDisplayName ?? notification.editorUserId ?? null;
        if (name) {
          recent.value = { displayName: name, setAt: Date.now() };
          if (reaction.fadeTimer) clearTimeout(reaction.fadeTimer);
          reaction.fadeTimer = setTimeout(() => {
            recent.value = null;
            reaction.fadeTimer = null;
            tabReactionRevision.value++;
          }, RECENT_EDITOR_TTL_MS);
          tabReactionRevision.value++;
        }
      }
    } catch (e) {
      console.warn(`[documents.changed] tryApply threw for tab='${path}':`, e);
      pending.value = kind;
      tabReactionRevision.value++;
    }
  });
  tabReactions.set(tab.id, reaction);
}

function detachTabReaction(tabId: string): void {
  const r = tabReactions.get(tabId);
  if (!r) return;
  try { r.unsubscribe(); } catch { /* ignore */ }
  if (r.fadeTimer) { clearTimeout(r.fadeTimer); r.fadeTimer = null; }
  tabReactions.delete(tabId);
  tabReactionRevision.value++;
}

watch(
  () => store.openTabs.map((t) => ({ id: t.id, path: t.path })),
  (current, previous) => {
    const currentIds = new Set(current.map((t) => t.id));
    for (const old of previous ?? []) {
      if (!currentIds.has(old.id)) detachTabReaction(old.id);
    }
    for (const t of current) {
      const existing = tabReactions.get(t.id);
      if (!existing) {
        const tabObj = store.openTabs.find((x) => x.id === t.id);
        if (tabObj) attachTabReaction(tabObj);
      } else if (existing.path !== t.path) {
        detachTabReaction(t.id);
        const tabObj = store.openTabs.find((x) => x.id === t.id);
        if (tabObj) attachTabReaction(tabObj);
      }
    }
  },
  { immediate: true, deep: true },
);

onBeforeUnmount(() => {
  for (const id of Array.from(tabReactions.keys())) detachTabReaction(id);
});

// Session-channel {@code document-invalidate} frames — server-side
// tools (doc_write / doc_edit / doc_note_*) telling us their target was
// just mutated on behalf of this session. A second route next to the
// documents-channel push. Debounce + 3-way-merge on
// dirty tabs (same path as the documents.changed handler above), and
// expose an {@code isAgentEditing} flag for the topbar banner.
const openTabIdsRef = computed(() => store.openTabs.map((t) => t.id));
const { isAgentEditing } = useDocumentInvalidate({
  openDocumentIds: openTabIdsRef,
  apply: async (docId, _kind) => {
    const tab = store.openTabs.find((t) => t.id === docId);
    if (!tab) return;
    try {
      const handled = await runTryApply(tab, 'upserted');
      if (!handled) {
        const r = tabReactions.get(tab.id);
        if (r) {
          r.pendingChange.value = 'upserted';
          tabReactionRevision.value++;
        }
      }
    } catch (e) {
      console.warn(`[document-invalidate] apply for tab='${tab.path}' threw:`, e);
    }
  },
});

const activePendingChange = computed<string | null>(() => {
  // eslint-disable-next-line @typescript-eslint/no-unused-expressions
  tabReactionRevision.value;
  const id = activeTab.value?.id;
  if (!id) return null;
  return tabReactions.get(id)?.pendingChange.value ?? null;
});

const activeRecentEditor = computed<{ displayName: string } | null>(() => {
  // eslint-disable-next-line @typescript-eslint/no-unused-expressions
  tabReactionRevision.value;
  const id = activeTab.value?.id;
  if (!id) return null;
  return tabReactions.get(id)?.recentEditor.value ?? null;
});

function keepLocalForActive(): void {
  const id = activeTab.value?.id;
  if (!id) return;
  const r = tabReactions.get(id);
  if (r) {
    r.pendingChange.value = null;
    tabReactionRevision.value++;
  }
}

async function acceptRemoteForActive(): Promise<void> {
  const tab = activeTab.value;
  if (!tab) return;
  const r = tabReactions.get(tab.id);
  if (r) {
    r.pendingChange.value = null;
    tabReactionRevision.value++;
  }
  await store.reloadTab(tab.id);
}

const chatBoundDocumentPath = computed<string | null>(() => {
  const id = chatBoundDocumentId.value;
  if (!id) return null;
  const tab = store.openTabs.find((t) => t.id === id);
  return tab?.path ?? null;
});

const hasDirtyTabs = computed<boolean>(() => store.openTabs.some((t) => t.dirty));

/** Whether the File → Export PDF entry is actionable. Requires an active
 *  text document — binary files (images, existing PDFs, office binaries)
 *  have no text body to feed the renderer. */
const canExportPdf = computed<boolean>(() =>
  activeTab.value !== null && !isBinaryDoc(activeTab.value));

const isActiveTabBound = computed<boolean>(() =>
  activeTab.value !== null && chatBoundDocumentId.value === activeTab.value.id,
);

const chatBoundDocumentPathDisplay = computed<string | null>(() => {
  const p = chatBoundDocumentPath.value;
  if (!p) return null;
  const MAX = 32;
  if (p.length <= MAX) return p;
  return '…' + p.slice(p.length - (MAX - 1));
});

// Short, mode-aware label for the topbar bind chip. Switching happens
// through the "Chat" menu; the chip is a status readout only.
const bindStatusLabel = computed<string>(() => {
  if (chatBindMode.value === 'off') return msg('cortex.bindUnbound');
  const p = chatBoundDocumentPathDisplay.value;
  if (chatBindMode.value === 'auto') {
    return p ? msg('cortex.bindAutoWithPath', { path: p }) : msg('cortex.bindAuto');
  }
  return p ?? msg('cortex.bindPinnedClosed');
});

const bindIconTooltip = computed<string>(() => {
  switch (chatBindMode.value) {
    case 'off':
      return msg('cortex.bindOffTooltip');
    case 'auto':
      return chatBoundDocumentPath.value
        ? msg('cortex.bindAutoTooltip', { path: chatBoundDocumentPath.value })
        : msg('cortex.bindAutoTooltipEmpty');
    default:
      return chatBoundDocumentPath.value
        ? msg('cortex.bindPinnedTooltip', { path: chatBoundDocumentPath.value })
        : msg('cortex.bindPinnedTooltipClosed');
  }
});

/**
 * The client-tool surface Cortex exposes to the LLM agent. Built only
 * when a session is bound — chatless mode has no agent to talk to.
 *
 * <p>Reactive: when the session changes in-place (e.g. the session
 * picker bootstraps a new session and {@link enterSession} switches to
 * it without a full page reload), a fresh {@code CortexClientToolService}
 * is created so the new session's tool surface starts clean.
 */

// Facelift desktop agent tools — one instance for the page lifetime;
// inert (no bridge) outside the desktop app. The chat panel attaches it
// on the same socket/bind lifecycle as the Cortex surface above.
const desktopAgentTools = DesktopAgentToolService.create();
const clientToolService = computed<CortexClientToolService | null>(() => {
  if (!sessionId.value) return null;
  return new CortexClientToolService({
    getSelection: () => store.currentSelection,
    getActiveTab: () => {
      const tab = store.activeTab;
      if (!tab) return null;
      return { documentId: tab.id, path: tab.path };
    },
    openFileByPath: async (path) => {
      const pid = projectId.value;
      if (!pid) return null;
      const normalised = path.replace(/^\/+/, '');
      // Resolved against the server, not looked up in the loaded rows: the
      // tree loads folder by folder, so a document in a folder nobody has
      // opened is simply not in `store.files` — and answering "no such
      // document" for a document that exists is the worst of the options.
      const id = await resolveDocumentIdByPath(pid, normalised, store.files);
      if (!id) return null;
      const alreadyOpen = store.openTabs.some((t) => t.id === id);
      focusZone.value = 'main';
      await store.openFile(id);
      return { documentId: id, path: normalised, alreadyOpen };
    },
  });
});

/**
 * A package folder in the tree was clicked: open the app behind it. The
 * manifest row is resolved against the server — the folder may never have
 * been opened, so it is not in the loaded rows.
 */
async function onOpenPackage(folderPath: string): Promise<void> {
  const pid = projectId.value;
  if (!pid) return;
  try {
    const id = await resolveDocumentIdByPath(pid, `${folderPath}/_app.yaml`, store.files);
    if (!id) return;
    focusZone.value = 'main';
    await store.openFile(id);
  } catch (e) {
    menuNotice.value = {
      text: e instanceof Error ? e.message : String(e),
      variant: 'error',
    };
  }
}

async function onSave(): Promise<void> {
  if (!activeTab.value) return;
  saving.value = true;
  saveError.value = null;
  try {
    await store.saveActive(true);
  } catch (e) {
    saveError.value = e instanceof Error ? e.message : 'Save failed';
  } finally {
    saving.value = false;
  }
}

function onNew(): void {
  // Prefill the directory from the currently active tab so "New file…"
  // in the same folder is one-click. Without an active tab, suggest
  // `documents` — the conventional user-content folder — instead of
  // leaving the field blank.
  const ref = activeTab.value;
  let path: string;
  if (ref) {
    const idx = ref.path.lastIndexOf('/');
    path = idx >= 0 ? ref.path.slice(0, idx) : '';
  } else {
    path = 'documents';
  }
  createPrefill.value = { path };
  showCreate.value = true;
}

async function onCreateConfirm(result: CreateModalResult): Promise<void> {
  if (!projectId.value) return;
  if (result.kind === 'inline') {
    await store.createFile({
      path: result.fullPath,
      title: result.title,
      tags: result.tags,
      mimeType: result.mimeType,
      inlineText: result.inlineText,
    });
    // Make the new file's folder visible — it may be one nobody has opened.
    await revealCreated(result.fullPath);
  } else if (result.kind === 'templateCreated') {
    // The template was applied server-side. Load and expand the folders on
    // the way to the new document, then open it.
    //
    // Resolved by path against the server, NOT looked up in the loaded rows:
    // the tree loads folder by folder, so a document in a folder nobody has
    // opened is not in `store.files` — and a miss there used to be silence:
    // the document existed, but the user landed on an empty Cortex and had to
    // go find it. Observed with an app template in a project of 605 documents.
    await revealCreated(result.path);
    try {
      const id = await resolveDocumentIdByPath(projectId.value, result.path, store.files);
      if (id) await store.openFile(id);
      else treeError.value = `Created ${result.path}, but the server does not report it.`;
    } catch (e) {
      // The document exists — the modal would have stayed open otherwise. Only
      // opening it failed, so say which file to go and open by hand instead of
      // leaving an empty editor that looks like nothing happened.
      treeError.value = `Created ${result.path}, but could not open it: `
        + (e instanceof Error ? e.message : 'unknown error');
    }
  } else {
    let uploaded: { id: string; path: string } | null = null;
    for (const file of result.files) {
      uploaded = await store.uploadExternalFile(file, result.targetFolder);
    }
    // Open the uploaded file as a tab if there was exactly one. Taken from the
    // upload's own result rather than "the last row in the list" — with
    // folder-wise loading, list order is no longer a proxy for recency.
    if (result.files.length === 1 && uploaded) {
      await revealCreated(uploaded.path);
      await store.openFile(uploaded.id);
    }
  }
  showCreate.value = false;
  createPrefill.value = null;
}

function onNewMarkdown(): void {
  newMarkdownInitial.value = activeFolder();
  showNewMarkdown.value = true;
}

async function createMarkdown(fullPath: string): Promise<void> {
  await store.createFile({
    path: fullPath,
    mimeType: 'text/markdown',
    inlineText: '',
  });
  await revealCreated(fullPath);
}

/**
 * Expands the tree to a document that was just created. The document
 * exists at this point, so a failure here must not be reported as a failed
 * create — it is logged and the tree simply stays as it was.
 */
async function revealCreated(path: string): Promise<void> {
  try {
    await store.expandTo(path);
  } catch (e) {
    console.warn('Cortex: could not expand the tree to ' + path, e);
  }
}

/**
 * Copy the active document next to itself and open the copy. Unsaved edits
 * are saved first — the server copies what it has, and the user means the
 * text on screen.
 */
async function onDuplicate(): Promise<void> {
  const tab = activeTab.value;
  if (!tab) return;
  menuNotice.value = null;
  try {
    if (tab.dirty) await store.saveTab(tab.id, { manual: true });
    const copy = await store.duplicateFile(tab.id);
    await revealCreated(copy.path);
  } catch (e) {
    menuNotice.value = {
      text: `${msg('cortex.menu.duplicate')}: ${e instanceof Error ? e.message : 'failed'}`,
      variant: 'error',
    };
  }
}

/** Rename keeps the folder — only the last path segment changes. */
async function renameActive(newName: string): Promise<void> {
  const tab = activeTab.value;
  if (!tab) return;
  const slash = tab.path.lastIndexOf('/');
  const newPath = slash < 0 ? newName : `${tab.path.slice(0, slash + 1)}${newName}`;
  await store.moveFile(tab.id, newPath);
}

/**
 * Move or copy the active document (see MoveCopyDocumentModal).
 *
 * <p>A move inside the project is the ordinary path change; across projects the
 * server re-homes the row (same id, history optional). A copy goes through the
 * chunk endpoint, which reports skips — a name taken at the target is an error
 * here, not a silent no-op.
 *
 * <p>"Open afterwards" stays in the current context when the result is in this
 * project; otherwise the Cortex jumps to the target project with the document
 * open — the same hard jump a cross-project `vance:` link takes, since the whole
 * view state lives in the URL.
 */
async function runMoveCopy(req: MoveCopyRequest): Promise<void> {
  const tab = activeTab.value;
  const sourceProject = store.projectId;
  if (!tab || !sourceProject) return;
  await moveOrCopyDocument(req, {
    sourceProject,
    sourceId: tab.id,
    saveAllDirty: () => store.saveAllDirty(true),
    moveFile: (id, newPath) => store.moveFile(id, newPath),
    moveChunk: (project, args) => documentsApi.moveChunk(project, args),
    copyChunk: (project, args) => documentsApi.copyChunk(project, args),
    lastError: () => documentsApi.error.value,
    closeTab: (id) => store.closeTab(id),
    loadList: (project) => store.loadList(project),
    openFile: (id) => store.openFile(id),
    revealCreated,
    findByPath: (project, path) =>
      brainFetch<DocumentDto>(
        'GET',
        `documents/by-path?${new URLSearchParams({ projectId: project, path })}`,
      ),
    navigate: (url) => window.location.assign(url),
    messages: {
      failed: msg('cortex.moveCopy.failed'),
      moveSkipped: msg('cortex.moveCopy.moveSkipped'),
      copySkipped: msg('cortex.moveCopy.copySkipped'),
    },
  });
}

function isKnownPath(path: string): boolean {
  return store.files.some((f) => f.path === path);
}

/** Folder of the active tab, or `documents` when nothing is open. */
function activeFolder(): string {
  const ref = activeTab.value;
  if (!ref) return 'documents';
  const idx = ref.path.lastIndexOf('/');
  return idx >= 0 ? ref.path.slice(0, idx) : '';
}

function onNewFolder(): void {
  newFolderInitial.value = activeFolder();
  showNewFolder.value = true;
}

function onNewFolderConfirm(path: string): void {
  store.addVirtualFolder(path);
  showNewFolder.value = false;
}

/**
 * Quick-open picked a document: close the dialog, hand the id to the
 * store. The tree reveals the file itself when Auto-Target is on — same
 * as a click in the file tree, no separate expandTo here.
 */
async function onOpenDocumentPick(id: string): Promise<void> {
  showOpenDocument.value = false;
  focusZone.value = 'main';
  await store.openFile(id);
}

async function onDelete(id: string): Promise<void> {
  if (!await confirmAction({
    message: msg('cortex.confirmDelete'),
    confirmLabel: msg('common.delete'),
  })) return;
  await store.deleteFile(id);
}

// ──────────────── File-tree drag & drop ────────────────
const treeError = ref<string | null>(null);

async function onMoveFile(payload: { id: string; targetFolder: string }): Promise<void> {
  const doc = store.files.find((f) => f.id === payload.id)
    ?? store.openTabs.find((t) => t.id === payload.id);
  if (!doc) return;
  const slash = doc.path.lastIndexOf('/');
  const basename = slash === -1 ? doc.path : doc.path.slice(slash + 1);
  const newPath = payload.targetFolder
    ? `${payload.targetFolder}/${basename}`
    : basename;
  if (newPath === doc.path) return;
  treeError.value = null;
  try {
    await store.moveFile(payload.id, newPath);
  } catch (e) {
    treeError.value = e instanceof Error ? e.message : 'Move failed';
  }
}

async function onUploadFiles(payload: { files: File[]; targetFolder: string }): Promise<void> {
  treeError.value = null;
  const failures: string[] = [];
  for (const file of payload.files) {
    try {
      await store.uploadExternalFile(file, payload.targetFolder);
    } catch (e) {
      const msg = e instanceof Error ? e.message : 'Upload failed';
      failures.push(`${file.name}: ${msg}`);
    }
  }
  if (failures.length > 0) {
    treeError.value = failures.join('\n');
  }
}

/**
 * The folder prefix (with trailing slash) of the currently active
 * document, or '' when at the project root / no doc is open. Used to
 * return the Documents explorer to the folder the user was working in
 * rather than the project root.
 */
function currentFolderPrefix(): string {
  const path = store.activeTab?.path;
  if (!path) return '';
  const idx = path.lastIndexOf('/');
  return idx >= 0 ? path.slice(0, idx + 1) : '';
}

/**
 * Back to the Documents explorer — always available, with or without a
 * bound session. Returns the explorer to the folder of the active tab
 * rather than the project root.
 */
function backToDocuments(): void {
  if (!projectId.value) {
    navigateTo('/documents');
    return;
  }
  const params = new URLSearchParams();
  params.set('projectId', projectId.value);
  const folder = currentFolderPrefix();
  if (folder) params.set('path', folder);
  navigateTo(`/documents?${params.toString()}`);
}

/**
 * Back to the chat this Cortex window is bound to. Only meaningful in
 * session mode — chatless Cortex has no chat to return to.
 */
function backToChat(): void {
  if (!sessionId.value) return;
  const params = new URLSearchParams();
  params.set('sessionId', sessionId.value);
  if (projectId.value) params.set('project', projectId.value);
  navigateTo(`/chat?${params.toString()}`);
}

async function onSaveAll(): Promise<void> {
  saving.value = true;
  saveError.value = null;
  try {
    await store.saveAllDirty(true);
  } catch (e) {
    saveError.value = e instanceof Error ? e.message : 'Save failed';
  } finally {
    saving.value = false;
  }
}

/**
 * Export the active text document as PDF via the same render pipeline
 * the {@code report_from_markdown} agent tool uses (commonmark-java →
 * openhtmltopdf). The server writes the PDF to a sibling path (extension
 * swapped to {@code .pdf}), creating or overwriting it, and returns the
 * resulting {@link DocumentDto}. We refresh the file tree and open the
 * PDF tab — reloading first if it was already open from a prior export.
 *
 * <p>Binary documents (images, existing PDFs, office binaries) are
 * refused: the menu item is disabled for them, and the handler guards
 * again as defense in depth.
 */
async function onExportPdf(): Promise<void> {
  const tab = activeTab.value;
  if (!tab || !projectId.value) return;
  if (isBinaryDoc(tab)) return;
  exportingPdf.value = true;
  exportPdfError.value = null;
  try {
    const dto = await brainFetch<DocumentDto>(
      'POST',
      `documents/${encodeURIComponent(tab.id)}/export-pdf`,
    );
    await store.loadList(projectId.value);
    // reloadTab is a no-op when the tab isn't open yet; openFile then
    // either focuses the existing (now-refreshed) tab or opens a fresh one.
    await store.reloadTab(dto.id);
    await store.openFile(dto.id);
  } catch (e) {
    exportPdfError.value = e instanceof Error ? e.message : 'PDF export failed';
  } finally {
    exportingPdf.value = false;
  }
}

/**
 * Close a tab the reader asked to close.
 *
 * <p><b>Save, do not ask.</b> Cortex auto-saves — 2 s debounced, on tab
 * switch, and on unmount — so `dirty` is a state that lasts seconds, not
 * unsaved work. A "discard your changes?" prompt would therefore fire only
 * inside that window and ask about edits that were about to be written
 * anyway. Closing flushes them instead, which is what every other exit from a
 * tab already does (see the URL-sync path above and the `activeTabId` watch).
 *
 * <p>The prompt belongs to the one case where something really would be lost:
 * the save **failed**. Then the reader is told why and decides.
 */
async function requestCloseTab(id: string): Promise<void> {
  const tab = store.openTabs.find((t) => t.id === id);
  if (tab?.dirty) {
    try {
      await store.saveTab(id);
    } catch (e) {
      const reason = e instanceof Error ? e.message : String(e);
      const label = tab.title || tab.path;
      if (!await confirmAction({
        message: msg('cortex.confirmDiscardUnsaved', { label, reason }),
        confirmLabel: msg('common.close'),
      })) {
        return;
      }
    }
  }
  store.closeTab(id);
}

function onCloseActiveTab(): void {
  if (!activeTab.value) return;
  void requestCloseTab(activeTab.value.id);
}

function onBindModeAuto(): void {
  chatBindMode.value = 'auto';
  pinnedDocumentId.value = null;
}

function onPinActiveTab(): void {
  if (!activeTab.value) return;
  chatBindMode.value = 'pinned';
  pinnedDocumentId.value = activeTab.value.id;
}

function onUnbindChat(): void {
  chatBindMode.value = 'off';
  pinnedDocumentId.value = null;
}

function closeMenus(): void {
  const el = document.activeElement;
  if (el instanceof HTMLElement) el.blur();
}

/**
 * Click handler of a menu-bar entry. daisyUI 5's `menu-disabled` only
 * greys the entry out — keyboard activation still fires the click — so the
 * enabled state is checked here, not left to the class.
 */
function menuAction(enabled: boolean, action: () => void): void {
  if (!enabled) return;
  closeMenus();
  action();
}

watch(title, (t) => {
  document.title = t;
}, { immediate: true });

// ─── Auto-save with debounce ───────────────────────────────────────
const AUTO_SAVE_DEBOUNCE_MS = 2000;
let autoSaveTimer: ReturnType<typeof setTimeout> | null = null;

function scheduleAutoSave(): void {
  if (autoSaveTimer !== null) clearTimeout(autoSaveTimer);
  autoSaveTimer = setTimeout(() => {
    autoSaveTimer = null;
    void store.saveAllDirty();
  }, AUTO_SAVE_DEBOUNCE_MS);
}

watch(
  () => store.openTabs.map((t) => `${t.id}:${t.inlineText.length}:${t.dirty ? 1 : 0}`).join('|'),
  () => {
    if (restoring.value) return;
    if (store.openTabs.some((t) => t.dirty)) {
      scheduleAutoSave();
    }
  },
);

watch(
  () => store.activeTabId,
  (_curr, prev) => {
    if (!prev || restoring.value) return;
    const previousTab = store.openTabs.find((t) => t.id === prev);
    if (previousTab?.dirty) {
      void store.saveTab(prev);
    }
  },
);

function onBeforeUnload(e: BeforeUnloadEvent): void {
  if (store.openTabs.some((t) => t.dirty)) {
    e.preventDefault();
    e.returnValue = '';
  }
}

function onKeyDown(e: KeyboardEvent): void {
  const cmd = e.metaKey || e.ctrlKey;
  if (!cmd) return;
  const key = e.key.toLowerCase();
  if (key === 's') {
    e.preventDefault();
    void store.saveAllDirty(true);
    return;
  }
  if (key === 'w' && activeTab.value) {
    e.preventDefault();
    void requestCloseTab(activeTab.value.id);
    return;
  }
  // Quick-open (⌘O). Must beat the browser's own open-file dialog. ⌘P is
  // deliberately left alone so the browser's print dialog still opens.
  if (key === 'o') {
    e.preventDefault();
    showOpenDocument.value = true;
    return;
  }
}

/**
 * A deep link (`/cortex?project=…&doc=…`, e.g. the "Open" button of an app
 * overview) arrived while Cortex is already showing. Unlike back/forward this
 * is additive: the linked documents open as tabs next to the ones already
 * open, and the URL is then rewritten to the full state again.
 */
async function onInPlaceNavigation(): Promise<void> {
  const params = new URLSearchParams(window.location.search);
  const pid = params.get('project') ?? params.get('projectId');
  if (pid && pid !== projectId.value) {
    // Another project: every store and binding belongs to the old one.
    window.location.reload();
    return;
  }
  const view = readCortexView();
  if (view.open.length === 0) return;
  restoring.value = true;
  try {
    focusZone.value = 'main';
    for (const id of view.open) {
      try {
        await store.openFile(id);
      } catch {
        // Document gone or unreadable — skip silently.
      }
    }
    if (view.doc && store.openTabs.some((t) => t.id === view.doc)) {
      store.setActiveTab(view.doc);
    }
    lastActiveDoc = store.activeTabId ?? null;
    syncUrl('replace');
  } finally {
    restoring.value = false;
  }
}

onMounted(() => {
  window.addEventListener(IN_PLACE_NAVIGATION_EVENT, onInPlaceNavigation);
  window.addEventListener('beforeunload', onBeforeUnload);
  window.addEventListener('keydown', onKeyDown);
  window.addEventListener('popstate', onPopState);
  // Idempotent by id — the workspace router mounts and unmounts the Cortex,
  // and a registry that grew per mount would show translate three times.
  registerTranslateMenuItems({ t: msg, open: openTranslate });
});

onBeforeUnmount(() => {
  window.removeEventListener(IN_PLACE_NAVIGATION_EVENT, onInPlaceNavigation);
  window.removeEventListener('beforeunload', onBeforeUnload);
  window.removeEventListener('keydown', onKeyDown);
  window.removeEventListener('popstate', onPopState);
  if (autoSaveTimer !== null) {
    clearTimeout(autoSaveTimer);
    autoSaveTimer = null;
  }
  void store.saveAllDirty();
  desktopAgentTools.detach();
});

const bootReadyKey = computed(() => !!projectId.value);

/**
 * Right-panel toggle.
 *
 * In session mode, "hide the chat" means **leave the session** — drop
 * the {@code sessionId} and show the picker in the slot the chat just
 * vacated. This matches the user's mental model: the toggle is a single
 * "am I currently in a chat?" switch, not a panel-visibility checkbox.
 *
 * <p>This used to reload, and the open tabs had to ride along through the
 * address bar to survive it. In place they simply stay — they live in the
 * store. One deliberate difference from the reload: it landed with the right
 * panel *closed* (a side effect of `rightPanelOpen` defaulting to
 * `hasSession` at boot, not a decision), whereas leaving now shows the
 * session list, which is what the toggle promises.
 *
 * In chatless mode the toggle is a stupid show/hide of the picker
 * panel — no URL change.
 */
function toggleRightPanel(): void {
  if (hasSession.value) {
    leaveSessionInPlace();
    return;
  }
  // Help overlays the same column rather than replacing the panel, so
  // this button always means "show me the sessions" — except when they
  // are already visible with nothing on top, where it means "hide
  // them". Closing help therefore reveals the picker instead of
  // leaving an empty column, which is what makes the overlay
  // escapable in one click.
  if (helpOpen.value) {
    helpOpen.value = false;
    rightPanelOpen.value = true;
    return;
  }
  rightPanelOpen.value = !rightPanelOpen.value;
}

const toggleTooltip = computed<string>(() => {
  if (hasSession.value) return msg('cortex.leaveChat');
  return rightPanelOpen.value ? 'Hide sessions' : 'Show sessions';
});

/**
 * Help-drawer state, owned here rather than inside EditorShell so the
 * session toggle can reason about it. Opening help does *not* touch the
 * session panel: help lays itself over the same column and the session
 * stays on underneath, so closing help puts the user back where they
 * were rather than into an empty column.
 */
const helpOpen = ref(false);

/** Left segment of the topbar's right-panel switcher; the help "?" is
 *  the right one and appears only when {@link shellHelpPath} is set. */
const panelToggle = computed(() => ({
  icon: 'chat' as const,
  title: toggleTooltip.value,
  active: rightPanelOpen.value,
}));

/**
 * Enter a chat from the (chatless-mode) session picker. Carry the current
 * open tabs into the session URL so opening a chat doesn't wipe the
 * documents the user had open — the reported bug this whole change fixes.
 *
 * <p>When {@code sid} matches the session already bound on the WS
 * (bootstrap just created + bound it), we switch <em>in-place</em>:
 * update the reactive {@code sessionId} ref, resolve the session
 * metadata, and push the URL — no full page reload. This avoids the
 * WebSocket being torn down and re-created, which was causing a
 * {@code session_bound_elsewhere} conflict (the old connection's
 * registry entry hadn't been cleaned up yet when the new one tried to
 * resume the same session).
 *
 * <p>For sessions picked from the list (not just bootstrapped), the
 * WS hasn't bound the session yet, so a full navigation is still
 * needed — the page reload will establish the WS and bind cleanly.
 */
async function enterSession(sid: string): Promise<void> {
  // Always in-place. This used to reload the page for a session that was not
  // already bound, "so the page boots fresh and binds the WS" — but boot never
  // did the binding: `CortexChatPanel` binds in its own `onMounted`, and that
  // fires the moment `sessionId` turns from null into an id and the panel
  // appears. The reload was doing nothing the mount does not do, at the price
  // of throwing away the whole workspace (and, since the cluster, the socket
  // as well) on the way into a chat.
  await switchToSessionInPlace(sid);
}

/**
 * In-place session switch: update reactive state and the URL without
 * a page reload. The WS binding is already in place (caller guarantees
 * this via {@code markBound}); we just need to resolve the session
 * metadata and let Vue reactivity mount the chat panel.
 */
/**
 * Leave the chat without leaving Cortex.
 *
 * <p>The mirror of {@link switchToSessionInPlace}, and it needs no teardown of
 * its own: dropping {@code sessionId} unmounts {@code CortexChatPanel}, whose
 * `onBeforeUnmount` releases the WS session (with the store's 10s grace, so
 * stepping back in is free). The open tabs are untouched because they live in
 * the store, not in the URL — which is also why this no longer reloads. The
 * old reload carried them through the address bar to survive itself.
 */
function leaveSessionInPlace(): void {
  sessionId.value = null;
  sessionTitle.value = null;
  // Right panel stays open: leaving a chat means "show me the sessions", and
  // the picker renders in the same slot the chat just vacated.
  rightPanelOpen.value = true;
  const qs = writeCortexView(`project=${projectId.value ?? ''}`, currentView());
  pushUrl(`/cortex?${qs}`);
}

async function switchToSessionInPlace(sid: string): Promise<void> {
  sessionId.value = sid;
  rightPanelOpen.value = true;
  // Update the URL so a refresh / bookmark lands on the session. Awaited for
  // the same reason as in openPathHandoff: resolveSession ends in
  // restoreView, which reads the address back — and the router writes it a
  // few microtasks after this call returns.
  const qs = writeCortexView(`sessionId=${sid}&project=${projectId.value ?? ''}`, currentView());
  await pushUrl(`/cortex?${qs}`);
  await resolveSession(sid);
}
</script>

<template>
  <EditorShell
    v-if="bootReadyKey"
    v-model:focus-zone="focusZone"
    :title="title"
    :breadcrumbs="breadcrumbs"
    :full-height="true"
    focus-model="auto"
    :show-sidebar="true"
    :show-right-panel="rightPanelOpen"
    :help-path="shellHelpPath"
    v-model:help-open="helpOpen"
    :panel-toggle="panelToggle"
    @toggle-panel="toggleRightPanel"
    title-clickable
    @title-click="focusZone = 'sidebar'"
  >
    <template #topbar-extra>
      <transition name="recent-editor-fade">
        <span
          v-if="isAgentEditing"
          class="mr-2 inline-flex items-center gap-1 text-xs
                 text-info font-medium select-none animate-pulse"
          :title="$t('documents.agentEditing.tooltip')"
        >
          <VIcon name="edit" />
          {{ $t('documents.agentEditing.label') }}
        </span>
      </transition>

      <transition name="recent-editor-fade">
        <span
          v-if="activeRecentEditor && activeTab?.path"
          class="mr-2 inline-flex items-center gap-1 text-xs
                 text-base-content/70 font-medium select-none"
          :title="$t('documents.recentEditor.tooltip', { name: activeRecentEditor.displayName })"
        >
          <span class="cortex-dot cortex-dot-live" aria-hidden="true" />
          {{ activeRecentEditor.displayName }}
        </span>
      </transition>

      <div
        v-if="activePendingChange && activeTab?.path"
        class="cortex-pending mr-3"
        :title="activePendingChange === 'deleted'
                ? $t('documents.externallyChanged.deletedTooltip')
                : $t('documents.externallyChanged.upsertedTooltip')"
      >
        <VIcon name="warning" class="cortex-warning-icon" />
        <span>{{ activePendingChange === 'deleted'
                 ? $t('documents.externallyChanged.deleted')
                 : $t('documents.externallyChanged.upserted') }}</span>
        <VButton variant="secondary" size="xs" @click="keepLocalForActive()">
          {{ $t('documents.externallyChanged.keepLocal') }}
        </VButton>
        <VButton variant="secondary" size="xs" @click="acceptRemoteForActive()">
          {{ $t('documents.externallyChanged.acceptRemote') }}
        </VButton>
      </div>
      <DocumentPresenceStrip
        v-if="activeTab?.path"
        :path="activeTab.path"
        class="mr-2"
      />
      <!-- Two ways out, not one: Documents is always reachable, the chat
           only exists in session mode. Icon-only with the label in the
           tooltip — the topbar spends its width on the breadcrumb. -->
      <VIconButton icon="folder" :label="$t('cortex.backToDocuments')" @click="backToDocuments" />
      <VIconButton
        v-if="hasSession"
        icon="chat"
        :label="$t('cortex.backToChat')"
        @click="backToChat"
      />
    </template>

    <template #sidebar>
      <div class="flex flex-col h-full min-h-0">
        <div class="flex-1 min-h-0 overflow-y-auto">
          <VAlert v-if="treeError" variant="error" class="m-2">
            <span>{{ treeError }}</span>
          </VAlert>
          <FileTreeSidebar
            v-if="projectId"
            ref="treeRef"
            :root="store.fileTree"
            :active-file-id="store.activeTabId"
            :active-file-path="store.activeTab?.path ?? null"
            :auto-reveal="autoTarget"
            @open-file="(id: string) => { focusZone = 'main'; store.openFile(id); }"
            @open-package="onOpenPackage"
            @delete-file="onDelete"
            @move-file="onMoveFile"
            @upload-files="onUploadFiles"
            @reload="() => projectId && store.loadList(projectId)"
          />
          <div v-else-if="bootError" class="p-3 text-sm">
            <VAlert variant="error">{{ bootError }}</VAlert>
          </div>
          <div v-else class="p-3 text-sm opacity-60">
            Loading…
          </div>
        </div>
      </div>
    </template>

    <div class="flex flex-col h-full min-h-0">
      <!-- File/Chat menu bar. -->
      <div
        class="flex items-center gap-1 px-2 py-1 border-b border-base-300 bg-base-200 text-sm shrink-0"
      >
        <VDropdown menu-class="mt-1 w-56">
          <template #trigger>{{ $t('cortex.menu.file') }}</template>
            <li>
              <a @click="closeMenus(); onNew()">
                <span class="flex-1">{{ $t('cortex.menu.newFile') }}</span>
              </a>
            </li>
            <li>
              <a @click="closeMenus(); onNewMarkdown()">
                <span class="flex-1">{{ $t('cortex.menu.newMarkdown') }}</span>
              </a>
            </li>
            <li>
              <a @click="closeMenus(); onNewFolder()">
                <span class="flex-1">{{ $t('cortex.menu.newFolder') }}</span>
              </a>
            </li>
            <li>
              <a @click="closeMenus(); showOpenDocument = true">
                <span class="flex-1">{{ $t('cortex.menu.open') }}</span>
                <kbd class="kbd kbd-xs">⌘O</kbd>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !activeTab }"
                :aria-disabled="!activeTab || undefined"
                @click="menuAction(!!activeTab, () => onDuplicate())"
              >
                <span class="flex-1">{{ $t('cortex.menu.duplicate') }}</span>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !activeTab }"
                :aria-disabled="!activeTab || undefined"
                @click="menuAction(!!activeTab, () => (showMoveCopy = true))"
              >
                <span class="flex-1">{{ $t('cortex.menu.moveCopy') }}</span>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !activeTab }"
                :aria-disabled="!activeTab || undefined"
                @click="menuAction(!!activeTab, () => (showRename = true))"
              >
                <span class="flex-1">{{ $t('cortex.menu.rename') }}</span>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !activeTab || !activeTab.dirty }"
                :aria-disabled="(!activeTab || !activeTab.dirty) || undefined"
                @click="menuAction(!!activeTab?.dirty, () => onSave())"
              >
                <span class="flex-1">{{ $t('cortex.menu.save') }}</span>
                <kbd class="kbd kbd-xs">⌘S</kbd>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !hasDirtyTabs }"
                :aria-disabled="!hasDirtyTabs || undefined"
                @click="menuAction(!!hasDirtyTabs, () => onSaveAll())"
              >
                <span class="flex-1">{{ $t('cortex.menu.saveAll') }}</span>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !canExportPdf || exportingPdf }"
                :aria-disabled="(!canExportPdf || exportingPdf) || undefined"
                @click="menuAction(canExportPdf && !exportingPdf, () => onExportPdf())"
              >
                <span class="flex-1">{{ $t('cortex.menu.exportPdf') }}</span>
                <span v-if="exportingPdf" class="loading loading-spinner loading-xs" />
              </a>
            </li>
            <li><div class="divider my-0" /></li>
            <li>
              <a
                :class="{ 'menu-disabled': !activeTab }"
                :aria-disabled="!activeTab || undefined"
                @click="menuAction(!!activeTab, () => onCloseActiveTab())"
              >
                <span class="flex-1">{{ $t('cortex.menu.closeTab') }}</span>
                <kbd class="kbd kbd-xs">⌘W</kbd>
              </a>
            </li>
            <li><div class="divider my-0" /></li>
            <li>
              <a @click="closeMenus(); backToDocuments()">
                <span class="flex-1">{{ $t('cortex.backToDocuments') }}</span>
              </a>
            </li>
            <li v-if="hasSession">
              <a @click="closeMenus(); backToChat()">
                <span class="flex-1">{{ $t('cortex.backToChat') }}</span>
              </a>
            </li>
        </VDropdown>

        <VDropdown menu-class="mt-1 w-64">
          <template #trigger>{{ $t('cortex.menu.view') }}</template>
            <li>
              <a @click="closeMenus(); autoTarget = !autoTarget">
                <span class="w-4 inline-flex justify-center"><VIcon v-if="autoTarget" name="check" /></span>
                <span class="flex-1">{{ $t('cortex.menu.autoReveal') }}</span>
              </a>
            </li>
            <li>
              <a @click="closeMenus(); suggestionsEnabled = !suggestionsEnabled">
                <span class="w-4 inline-flex justify-center"><VIcon v-if="suggestionsEnabled" name="check" /></span>
                <span class="flex-1">{{ $t('cortex.menu.autoComplete') }}</span>
              </a>
            </li>
            <!-- Contribution slot. Below a separator and below the host's own
                 entries, which a contribution can follow but never reorder. -->
            <template v-if="viewMenuItems.length">
              <li><div class="divider my-0" /></li>
              <li
                v-for="item in viewMenuItems"
                :key="item.id"
              >
                <a
                  :class="{ 'menu-disabled': !menuItemEnabled(item) }"
                  :aria-disabled="!menuItemEnabled(item) || undefined"
                  @click="menuAction(menuItemEnabled(item), () => runMenuItem(item))"
                >
                  <span class="flex-1">{{ menuItemLabel(item) }}</span>
                </a>
              </li>
            </template>
        </VDropdown>

        <VDropdown v-if="projectId" menu-class="mt-1 w-64">
          <template #trigger>{{ $t('cortex.menu.actions') }}</template>
            <!-- Age Encrypt / Decrypt — durable transformation into a NEW
                 document; the original stays untouched. Encrypt works on
                 the active tab's buffer, Decrypt on the stored armored
                 body (planning/archive/age-encryption.md §5.4). -->
            <li>
              <a
                :class="{ 'menu-disabled': !canEncryptActive }"
                :aria-disabled="!canEncryptActive || undefined"
                @click="menuAction(!!canEncryptActive, () => openAgeTransform('encrypt'))"
              >
                <span class="w-4 inline-flex justify-center"><VIcon name="lock" /></span>
                <span class="flex-1">{{ $t('cortex.menu.ageEncrypt') }}</span>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !canDecryptActive }"
                :aria-disabled="!canDecryptActive || undefined"
                @click="menuAction(!!canDecryptActive, () => openAgeTransform('decrypt'))"
              >
                <span class="w-4 inline-flex justify-center"><VIcon name="unlock" /></span>
                <span class="flex-1">{{ $t('cortex.menu.ageDecrypt') }}</span>
              </a>
            </li>
            <template v-if="actionsMenuItems.length">
              <li><div class="divider my-0" /></li>
              <li
                v-for="item in actionsMenuItems"
                :key="item.id"
              >
                <a
                  :class="{ 'menu-disabled': !menuItemEnabled(item) }"
                  :aria-disabled="!menuItemEnabled(item) || undefined"
                  @click="menuAction(menuItemEnabled(item), () => runMenuItem(item))"
                >
                  <span class="flex-1">{{ menuItemLabel(item) }}</span>
                </a>
              </li>
            </template>
        </VDropdown>

        <!-- Extras. Purely a contribution slot — it has no entries of its own
             and is not rendered when nothing contributes any, because an empty
             menu is a promise the bar cannot keep. -->
        <VDropdown v-if="extrasMenuItems.length" menu-class="mt-1 w-64">
          <template #trigger>{{ $t('cortex.menu.extras') }}</template>
            <li
              v-for="item in extrasMenuItems"
              :key="item.id"
            >
              <a
                :class="{ 'menu-disabled': !menuItemEnabled(item) }"
                :aria-disabled="!menuItemEnabled(item) || undefined"
                @click="menuAction(menuItemEnabled(item), () => runMenuItem(item))"
              >
                <span class="flex-1">{{ menuItemLabel(item) }}</span>
              </a>
            </li>
        </VDropdown>

        <VDropdown v-if="hasSession" menu-class="mt-1 w-72">
          <template #trigger>{{ $t('cortex.menu.chat') }}</template>
            <li>
              <a @click="closeMenus(); onBindModeAuto()">
                <span class="w-4 inline-flex justify-center"><VIcon v-if="chatBindMode === 'auto'" name="check" /></span>
                <span class="flex-1">{{ $t('cortex.menu.autoFollow') }}</span>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': !activeTab }"
                :aria-disabled="!activeTab || undefined"
                @click="menuAction(!!activeTab, () => onPinActiveTab())"
              >
                <span class="w-4 inline-flex justify-center"><VIcon v-if="chatBindMode === 'pinned'" name="check" /></span>
                <span class="flex-1">{{ $t('cortex.menu.pinToTab') }}</span>
              </a>
            </li>
            <li>
              <a
                :class="{ 'menu-disabled': chatBindMode === 'off' }"
                :aria-disabled="(chatBindMode === 'off') || undefined"
                @click="menuAction(chatBindMode !== 'off', () => onUnbindChat())"
              >
                <span class="w-4 inline-flex justify-center"><VIcon v-if="chatBindMode === 'off'" name="check" /></span>
                <span class="flex-1">{{ $t('cortex.menu.unbindChat') }}</span>
              </a>
            </li>
        </VDropdown>

        <span class="flex-1" />

        <template v-if="hasSession">
          <span
            v-if="clientToolService?.isExecuting.value"
            class="text-xs px-2 py-0.5 rounded bg-warning/15 text-warning border border-warning/30 animate-pulse"
            :title="$t('cortex.menu.agentEditingTitle')"
          >{{ $t('cortex.menu.agentEditing') }}</span>
          <span
            v-else
            class="text-xs px-2 py-0.5 rounded font-mono flex items-center gap-1 select-none"
            :class="chatBindMode === 'off'
              ? 'opacity-50'
              : (isActiveTabBound ? 'text-primary bg-primary/10' : 'opacity-70')"
            :title="bindIconTooltip"
          >
            <VIcon name="link" />
            <span>{{ bindStatusLabel }}</span>
          </span>
        </template>
      </div>

      <!-- Outcome of a menu entry: a failed handler, or a translation that
           came back suspiciously short. Directly under the bar it belongs to,
           and dismissed by clicking it. -->
      <VAlert
        v-if="menuNotice"
        :variant="menuNotice.variant"
        class="m-2 cursor-pointer"
        @click="menuNotice = null"
      >
        <span>{{ menuNotice.text }}</span>
      </VAlert>

      <EditorTabs
        :tabs="store.openTabs"
        :active-tab-id="store.activeTabId"
        :opening="store.opening || restoring || booting"
        @select="store.setActiveTab"
        @close="requestCloseTab"
      />

      <VAlert v-if="saveError" variant="error" class="m-2">{{ saveError }}</VAlert>
      <VAlert v-if="exportPdfError" variant="error" class="m-2">{{ exportPdfError }}</VAlert>

      <div v-if="!activeTab" class="flex-1 flex items-center justify-center">
        <VEmptyState
          v-if="store.opening || restoring || booting"
          :headline="$t('cortex.menu.openingDocumentHeadline')"
        >
          <template #icon>
            <span class="loading loading-spinner loading-md" />
          </template>
        </VEmptyState>
        <VEmptyState
          v-else
          :headline="$t('cortex.menu.noDocumentHeadline')"
          :body="$t('cortex.menu.noDocumentBody')"
        />
      </div>

      <div v-else class="flex-1 min-h-0 overflow-hidden">
        <TabRendererHost
          :document="activeTab"
          :session-id="sessionId"
          @update="store.updateActiveContent"
        />
      </div>
    </div>

    <template #right-panel>
      <!-- The tab strip is the right panel's identity, so it renders with or
           without a bound session: Discussion is about the open document. The
           Chat tab falls back to the session picker on its own. -->
      <CortexRightPanel
        v-if="projectId"
        :session-id="hasSession && sessionId && clientToolService ? sessionId : null"
        :project-id="projectId"
        :tool-service="clientToolService"
        :desktop-tool-service="desktopAgentTools.available ? desktopAgentTools : null"
        :active-document="activeTab"
        :bound-document-id="chatBoundDocumentId"
        @open-session="enterSession"
      />
      <div
        v-else
        class="h-full p-3 text-sm opacity-60"
      >
        No project context.
      </div>
    </template>
  </EditorShell>

  <CreateDocumentModal
    v-model:open="showCreate"
    :project-id="projectId"
    :initial-path="createPrefill?.path ?? ''"
    :consume-draft="!hasSession"
    @confirm="onCreateConfirm"
  />

  <NewMarkdownModal
    v-model:open="showNewMarkdown"
    :initial-path="newMarkdownInitial"
    :create="createMarkdown"
    :is-taken="isKnownPath"
  />

  <RenameDocumentModal
    v-model:open="showRename"
    :current-name="activeTab?.name ?? ''"
    :rename="renameActive"
  />

  <MoveCopyDocumentModal
    v-model:open="showMoveCopy"
    :current-project="store.projectId ?? ''"
    :current-path="activeTab?.path ?? ''"
    :run="runMoveCopy"
  />

  <NewFolderModal
    v-model:open="showNewFolder"
    :initial-path="newFolderInitial"
    @confirm="onNewFolderConfirm"
  />

  <OpenDocumentModal
    v-if="projectId"
    v-model:open="showOpenDocument"
    :project-id="projectId"
    @open="onOpenDocumentPick"
  />


  <TranslateDialog
    v-if="projectId && activeTab"
    v-model="showTranslate"
    :mode="translateMode"
    :project-id="projectId"
    :source-name="activeTab.name"
    :source-text="translateSource"
    @translated="onTranslated"
  />

  <AgeTransformDialog
    v-if="projectId && activeTab"
    v-model="showAgeTransform"
    :mode="ageTransformMode"
    :document="activeTab"
  />
</template>

<style>
/* corporate-design §3.3 — status as dot or tinted surface, not loud fills. */
.cortex-dot { display: inline-block; width: 8px; height: 8px; border-radius: 4px; }
.cortex-dot-live { background: var(--v-success); }
.cortex-pending {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 2px 4px 2px 8px;
  border-radius: var(--v-radius-control);
  background: color-mix(in srgb, var(--v-warning) 12%, transparent);
  font-size: 12px;
  font-weight: 500;
  color: var(--v-label);
}
.cortex-warning-icon { color: var(--v-warning); }
.recent-editor-fade-enter-active,
.recent-editor-fade-leave-active {
  transition: opacity 0.6s ease-in-out;
}
.recent-editor-fade-enter-from,
.recent-editor-fade-leave-to {
  opacity: 0;
}

@media (max-width: 1366px) {
  .editor-shell-grid[data-focus='main']:not([data-help-open]),
  .editor-shell-grid[data-focus='right']:not([data-help-open]),
  .editor-shell-grid[data-focus='footer']:not([data-help-open]) {
    --shell-sidebar-w: 0;
  }
}
</style>
