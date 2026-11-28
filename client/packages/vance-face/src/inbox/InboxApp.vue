<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  EditorShell,
  type FocusZone,
  MarkdownView,
  VAlert,
  VButton,
  VCard,
  VCheckbox,
  VEmptyState,
  VGroup,
  VGroupRow,
  VInput,
  VModal,
  VSelect,
  VTextarea,
  VIconButton,
} from '@/components';
import { useInbox, type AssignedToFilter, type InboxFilter } from '@/composables/useInbox';
import { useTeams } from '@/composables/useTeams';
import { getUsername, hubProjectName, safeUrl } from '@vance/shared';
import { VBadge, VIcon } from '@/components';
import SessionPickerPanel from '@/components/SessionPickerPanel.vue';
import ChatSidePanel from '@/chat/ChatSidePanel.vue';
import { InboxClientToolService } from '@/inbox/inboxClientToolService';
import { setDocumentDraft } from '@/platform';
import InboxThreadPanel from '@/inbox/InboxThreadPanel.vue';
import InboxReactionBar from '@/inbox/InboxReactionBar.vue';
import { navigateTo, pushUrl, replaceUrl } from '@/platform/navigate';
import {
  AnswerOutcome,
  Criticality,
  InboxRecipientKind,
  MaximegalonStatus,
  MaximegalonType,
  type InboxRecipientDto,
  type MaximegalonDocumentRef,
  type MaximegalonDto,
} from '@vance/generated';

const { t } = useI18n();
const inbox = useInbox();
const teamsState = useTeams();

const currentUser = getUsername() ?? 'unknown';

// ─────── Sidebar selection ───────
// One radio-like choice across the whole sidebar:
//   { kind: 'inbox', tag?: string }   — own pending/answered with optional tag filter
//   { kind: 'archive' }               — own archived items
//   { kind: 'team', teamName }        — items assigned to other team members
type SidebarSelection =
  | { kind: 'inbox'; tag: string | null }
  | { kind: 'archive' }
  | { kind: 'team'; teamName: string };

const selection = ref<SidebarSelection>({ kind: 'inbox', tag: null });

/**
 * Two-way bound focus zone for {@code <EditorShell>}'s focus model.
 * Local writes (e.g. on sidebar-nav click) shift the focus directly;
 * EditorShell still drives reads from its own pointer/focus/escape
 * listeners.
 */
const focusZone = ref<FocusZone>('main');

function isSelected(other: SidebarSelection): boolean {
  const s = selection.value;
  if (s.kind !== other.kind) return false;
  if (s.kind === 'inbox') return s.tag === (other as Extract<SidebarSelection, { kind: 'inbox' }>).tag;
  if (s.kind === 'team') return s.teamName === (other as Extract<SidebarSelection, { kind: 'team' }>).teamName;
  return true;
}

function selectInbox(tag: string | null = null): void {
  selection.value = { kind: 'inbox', tag };
}

function selectArchive(): void {
  selection.value = { kind: 'archive' };
}

function selectTeam(teamName: string): void {
  selection.value = { kind: 'team', teamName };
}

// Translate sidebar selection → backend filter.
function selectionToFilter(s: SidebarSelection): InboxFilter {
  if (s.kind === 'inbox') {
    return {
      assignedTo: { kind: 'self' },
      status: MaximegalonStatus.PENDING,
      tag: s.tag,
    };
  }
  if (s.kind === 'archive') {
    return {
      assignedTo: { kind: 'self' },
      status: MaximegalonStatus.ARCHIVED,
      tag: null,
    };
  }
  // team
  return {
    assignedTo: { kind: 'team', teamName: s.teamName } as AssignedToFilter,
    status: null,
    tag: null,
  };
}

// ─────── URL state ───────
//
// `?item=<id>` carries the master-detail mode: empty = list view,
// present = detail view. Push on selection change so the browser
// back-button takes the user from detail back to the list. Read on
// mount and on popstate to keep state and URL in sync.

function readItemFromUrl(): string | null {
  return new URLSearchParams(window.location.search).get('item');
}

function pushItemToUrl(id: string | null): void {
  const url = new URL(window.location.href);
  if (id) url.searchParams.set('item', id);
  else url.searchParams.delete('item');
  if (url.toString() !== window.location.href) {
    pushUrl(url.toString());
  }
}

async function onPopstate(): Promise<void> {
  const id = readItemFromUrl();
  if (id && inbox.selected.value?.id !== id) {
    await inbox.loadOne(id);
  } else if (!id && inbox.selected.value) {
    inbox.clearSelection();
  }
}

// Single source of truth: any time `inbox.selected` changes, mirror
// that into the URL. Includes both user-action paths (openItem, the
// close-button) and the filter-change watcher below that calls
// clearSelection.
watch(() => inbox.selected.value?.id ?? null, (id) => {
  pushItemToUrl(id);
});

// ─────── Lifecycle ───────
onMounted(async () => {
  await Promise.all([teamsState.reload(), inbox.loadTags()]);
  await inbox.loadList(selectionToFilter(selection.value));
  // Deep-link restore: if the URL points at an item, load it.
  const initial = readItemFromUrl();
  if (initial) {
    await inbox.loadOne(initial);
  }
  window.addEventListener('popstate', onPopstate);
});

onBeforeUnmount(() => {
  window.removeEventListener('popstate', onPopstate);
  clearTimeout(composeSentTimer);
  clearTimeout(composeSearchTimer);
});

watch(selection, async (next) => {
  inbox.clearSelection();
  await inbox.loadList(selectionToFilter(next));
}, { deep: true });

// ─────── Item open / close ───────
async function openItem(item: MaximegalonDto): Promise<void> {
  if (!item.id) return;
  await inbox.loadOne(item.id);
}

function closeItem(): void {
  inbox.clearSelection();
}

/**
 * Back to the list the item came from, re-rendered. A settled message —
 * answered, dismissed, delegated or archived — has left the desk, and staying
 * would render the detail of something already gone; the reload lands the
 * row where its new state puts it (out of the PENDING views, badged in the
 * team view).
 */
async function backToList(): Promise<void> {
  closeItem();
  await inbox.loadList(selectionToFilter(selection.value));
}

/**
 * Human label for the current list view — drives the sub-header.
 * Mirrors what {@link breadcrumbs} renders in the topbar, just
 * without the leading project name.
 */
const viewLabel = computed<string>(() => {
  const s = selection.value;
  if (s.kind === 'archive') return t('inbox.sidebar.archive');
  if (s.kind === 'team') return t('inbox.breadcrumbTeam', { team: s.teamName });
  if (s.kind === 'inbox' && s.tag) return '#' + s.tag;
  return t('inbox.sidebar.inbox');
});

/**
 * Whether the viewer has read this message — {@code readBy} is the per-message
 * truth (maximegalon-system §2), so a marked row is one they have not seen
 * yet and a row without the mark is read. The nav badge counts a different
 * question (anything still open in the thread, including unread replies).
 */
function isUnread(item: MaximegalonDto): boolean {
  return !(item.readBy?.includes(currentUser) ?? false);
}

function formatTimestamp(value?: Date | string | null): string {
  if (!value) return '';
  const d = value instanceof Date ? value : new Date(value);
  if (Number.isNaN(d.getTime())) return String(value);
  return d.toLocaleString();
}

function shortPreview(text: string | null | undefined, max = 100): string {
  if (!text) return '';
  return text.length > max ? text.substring(0, max) + '…' : text;
}

// ─────── Answer flows ───────
const feedbackText = ref('');
const reasonText = ref('');
const submitting = ref(false);

/**
 * Colour of the effect box by request state. A failed effect means the
 * approval was given but the change did not happen — that must not look
 * like a routine notice.
 */
const effectVariant = computed<'warning' | 'error' | 'success' | 'info'>(() => {
  switch (inbox.effect.value?.status) {
    case 'PENDING': return 'warning';
    case 'FAILED': return 'error';
    case 'APPROVED': return 'success';
    default: return 'info';
  }
});

const isEffectPending = computed<boolean>(() => inbox.effect.value?.status === 'PENDING');

watch(() => inbox.selected.value?.id, () => {
  feedbackText.value = '';
  reasonText.value = '';
});

async function submitApproval(approved: boolean): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    const ok = await inbox.answer(sel.id, AnswerOutcome.DECIDED, { approved });
    if (ok) await settleAnsweredItem(sel.id);
  } finally {
    submitting.value = false;
  }
}

/**
 * An answered ask is done in one gesture: off the desk (the archive), then
 * back to the list — the answer is what the buttons were for, and an
 * answered item left open is a zombie detail. Archiving does not touch a
 * pending effect: it runs on the server either way, and its result can
 * still be read from the archive view.
 */
async function settleAnsweredItem(id: string): Promise<void> {
  await inbox.archive(id);
  await backToList();
}

async function submitDecision(chosen: unknown): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    const ok = await inbox.answer(sel.id, AnswerOutcome.DECIDED, { chosen });
    if (ok) await settleAnsweredItem(sel.id);
  } finally {
    submitting.value = false;
  }
}

async function submitFeedback(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  if (!feedbackText.value.trim()) return;
  submitting.value = true;
  try {
    const ok = await inbox.answer(sel.id, AnswerOutcome.DECIDED, { text: feedbackText.value.trim() });
    if (ok) await settleAnsweredItem(sel.id);
  } finally {
    submitting.value = false;
  }
}

async function submitInsufficientInfo(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    const ok = await inbox.answer(sel.id, AnswerOutcome.INSUFFICIENT_INFO, null, reasonText.value.trim() || null);
    if (ok) await settleAnsweredItem(sel.id);
  } finally {
    submitting.value = false;
  }
}

async function submitUndecidable(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    const ok = await inbox.answer(sel.id, AnswerOutcome.UNDECIDABLE, null, reasonText.value.trim() || null);
    if (ok) await settleAnsweredItem(sel.id);
  } finally {
    submitting.value = false;
  }
}

async function archiveItem(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    const ok = await inbox.archive(sel.id);
    if (ok) await backToList();
  } finally {
    submitting.value = false;
  }
}

async function unarchiveItem(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    await inbox.unarchive(sel.id);
  } finally {
    submitting.value = false;
  }
}

// ─── Bulk archive by type ───────────────────────────────────────────────
//
// Lets the user clear out the noise items (output text, output image,
// feedback, …) in one go. Modal exposes a checkbox per type; submit
// loops through the visible list and archives each matching active
// item via the existing per-id endpoint. No new server route — keeps
// the change small.

const showBulkArchive = ref(false);
const bulkArchiveBusy = ref(false);
const bulkArchiveTypes = ref<Record<MaximegalonType, boolean>>(
  Object.fromEntries(
    Object.values(MaximegalonType).map((t) => [
      t,
      // Default-on for the loud output-only types; explicit user-facing
      // request types (approval, decision, ordering, structure-edit)
      // start off so they don't get archived by accident.
      t === MaximegalonType.OUTPUT_TEXT
        || t === MaximegalonType.OUTPUT_IMAGE
        || t === MaximegalonType.OUTPUT_DOCUMENT
        || t === MaximegalonType.FEEDBACK,
    ]),
  ) as Record<MaximegalonType, boolean>,
);

const inboxItemTypeValues = Object.values(MaximegalonType) as MaximegalonType[];

/**
 * Items in the current list that match the selected types AND are
 * still archive-able (have an id, not yet archived). The user might
 * be on the archive view too — bulk-archive only operates on active
 * items there's nothing sensible to do otherwise.
 */
const bulkArchiveCandidates = computed(() => {
  return inbox.items.value.filter((item) => {
    if (!item.id) return false;
    if (item.status === MaximegalonStatus.ARCHIVED) return false;
    return bulkArchiveTypes.value[item.type] === true;
  });
});

function openBulkArchive(): void {
  showBulkArchive.value = true;
}

async function submitBulkArchive(): Promise<void> {
  const candidates = bulkArchiveCandidates.value.slice();
  if (candidates.length === 0) {
    showBulkArchive.value = false;
    return;
  }
  bulkArchiveBusy.value = true;
  try {
    // Sequential to keep server load steady + give the user a
    // deterministic order. Failures don't stop the loop — the
    // composable surfaces the last error in {@code inbox.error}.
    for (const item of candidates) {
      if (item.id) await inbox.archive(item.id);
    }
  } finally {
    bulkArchiveBusy.value = false;
    showBulkArchive.value = false;
  }
}

/**
 * Hand the current item over to the document editor as a fresh
 * draft. The Document editor reads the draft on mount (one-shot)
 * and opens its create-modal prefilled with title / path / content
 * — see specification/public/web-ui.md §… (Inbox → Document handoff).
 */
async function toDocument(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel) return;
  const ts = sel.createdAt
    ? new Date(sel.createdAt).toISOString().slice(0, 10)
    : new Date().toISOString().slice(0, 10);
  // Slug for the suggested file path. Keep it conservative — the
  // user can edit before saving.
  const slug = (sel.title || sel.id || 'inbox-item')
    .toLowerCase()
    .replace(/[^a-z0-9]+/g, '-')
    .replace(/^-+|-+$/g, '')
    .slice(0, 60) || 'inbox-item';
  setDocumentDraft({
    title: sel.title ?? '',
    path: `inbox/${ts}-${slug}.md`,
    content: sel.body ?? '',
    mimeType: 'text/markdown',
    source: `Inbox item «${sel.title ?? '(no title)'}» from ${sel.originatorUserId}`,
  });
  // Archive the item — once it's been promoted to a document, it's
  // no longer pending in the inbox. Skip if already archived.
  if (sel.id && sel.status !== MaximegalonStatus.ARCHIVED) {
    submitting.value = true;
    try {
      await inbox.archive(sel.id);
    } finally {
      submitting.value = false;
    }
  }
  // Same-tab navigation — the Document editor mounts fresh and
  // consumes the draft on its first onMounted.
  navigateTo('/documents?createDraft=1');
}

async function dismissItem(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    const ok = await inbox.dismiss(sel.id);
    if (ok) await backToList();
  } finally {
    submitting.value = false;
  }
}

// ─────── Delegate modal ───────
const delegateOpen = ref(false);
const delegateTarget = ref('');
const delegateNote = ref('');
const delegating = ref(false);

const delegateOptions = computed(() => {
  // Build the union of all team-mates the current user can delegate
  // to, deduped, sorted, self excluded. Username strings only.
  const set = new Set<string>();
  for (const t of teamsState.teams.value) {
    for (const m of t.members) {
      if (m && m !== currentUser) set.add(m);
    }
  }
  return [...set].sort().map((u) => ({ value: u, label: u }));
});

function openDelegateModal(): void {
  delegateTarget.value = delegateOptions.value[0]?.value ?? '';
  delegateNote.value = '';
  delegateOpen.value = true;
}

async function confirmDelegate(): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id || !delegateTarget.value) return;
  delegating.value = true;
  try {
    const ok = await inbox.delegate(sel.id, delegateTarget.value, delegateNote.value || null);
    if (ok) {
      delegateOpen.value = false;
      // Delegated away is settled for this desk: the item now lives in
      // somebody else's inbox, and this list is not it.
      await backToList();
    }
  } finally {
    delegating.value = false;
  }
}

// ─── Compose modal ─────────────────────────────────────────────────────
//
// The free "put a message in somebody's inbox" the Web-UI was missing: the
// share path needs an object to deliver, a discussion needs a document, and
// a chat is a different surface. Never an ask — nothing waits on a hand-
// written message; a wanted reply happens in the thread's clarification.

/** A picked search result: what the send addresses, plus the label to show. */
type ComposeSelection = { kind: 'user' | 'team'; name: string; label: string };

const composeOpen = ref(false);
const composeTarget = ref<ComposeSelection | null>(null);
const composeQuery = ref('');
const composeTitle = ref('');
const composeBody = ref('');
const composing = ref(false);

/** "Message sent to X" — shown above the list for a few seconds. */
const composeFeedback = ref<
  { kind: 'user'; name: string } | { kind: 'team'; team: string; count: number } | null
>(null);
let composeSentTimer: ReturnType<typeof setTimeout> | undefined;
let composeSearchTimer: ReturnType<typeof setTimeout> | undefined;

/**
 * The server answers a refused send with a stable code — the same contract
 * as the thread endpoints. Turning it into a sentence is this client's job:
 * the raw code says nothing to a reader. Unknown text passes through
 * unswallowed.
 */
const COMPOSE_REASONS = new Set(['no_deliverable_members']);

const composeErrorText = computed<string | null>(() => {
  const raw = inbox.error.value;
  if (!raw) return null;
  return COMPOSE_REASONS.has(raw)
    ? t('inbox.compose.reason.no_deliverable_members')
    : raw;
});

/** 300 ms of quiet before a keystroke becomes a query — search-as-you-type without a request per letter. */
watch(composeQuery, (q) => {
  clearTimeout(composeSearchTimer);
  composeSearchTimer = setTimeout(() => { void inbox.searchRecipients(q); }, 300);
});

function pickRecipient(r: InboxRecipientDto): void {
  composeTarget.value = {
    kind: r.kind === InboxRecipientKind.TEAM ? 'team' : 'user',
    name: r.name,
    label: r.displayName || r.name,
  };
}

/** The exposed inner input of the search field — see {@link focusComposeSearch}. */
const composeSearchInput = ref<{ input: HTMLInputElement | null } | null>(null);

/**
 * Puts the caret in the "To" search. After a tick, because the field only
 * exists once the modal's search branch is rendered — the modal itself
 * mounts through {@code showModal()}, and a focus on a not-yet-existing (or
 * not-yet-visible) input is silently dropped.
 */
async function focusComposeSearch(): Promise<void> {
  await nextTick();
  composeSearchInput.value?.input?.focus();
}

/** Back to the search — the "Change" path, with the same focus the open has. */
function clearComposeTarget(): void {
  composeTarget.value = null;
  void focusComposeSearch();
}

function openCompose(): void {
  // Open straight onto the search, caret in the field: picking the address is
  // the first thing a compose does, and a preselected one is one keystroke of
  // friction. Send stays disabled until an address is picked.
  composeTarget.value = null;
  composeQuery.value = '';
  composeTitle.value = '';
  composeBody.value = '';
  // A stale error from before the dialog (a failed list load, a refused
  // mutation) is not a compose error — the modal shows the error channel and
  // would present it as if this send had failed.
  inbox.error.value = null;
  // The initial page: teams plus the first users, no query needed.
  void inbox.searchRecipients('');
  composeOpen.value = true;
  void focusComposeSearch();
}

async function confirmCompose(): Promise<void> {
  const target = composeTarget.value;
  if (!target || !composeTitle.value.trim()) return;
  composing.value = true;
  try {
    const delivered = await inbox.compose(
      composeTitle.value.trim(),
      composeBody.value.trim() || null,
      { kind: target.kind, name: target.name },
    );
    if (!delivered) return;
    composeOpen.value = false;
    composeFeedback.value = target.kind === 'team'
      ? { kind: 'team', team: target.label, count: delivered.length }
      : { kind: 'user', name: target.label };
    clearTimeout(composeSentTimer);
    composeSentTimer = setTimeout(() => { composeFeedback.value = null; }, 5000);
    // The list, the tag sidebar and the badge can all have moved (a self-
    // delivered item, the origin tag) — one reload reconciles them.
    await Promise.all([
      inbox.loadList(selectionToFilter(selection.value)),
      inbox.loadTags(),
    ]);
  } finally {
    composing.value = false;
  }
}

// ─────── Item-type detection ───────
function isAsk(item: MaximegalonDto): boolean {
  return item.requiresAction === true && item.status === MaximegalonStatus.PENDING;
}

function decisionOptions(item: MaximegalonDto): string[] {
  const raw = item.payload?.options;
  if (Array.isArray(raw)) return raw.map((o) => String(o));
  return [];
}

/**
 * The document an item is about. A typed field now, not a shape read out of
 * {@code payload} — the same move that made it queryable server-side: asking
 * "which threads are about this document" is a question across every item type,
 * and {@code payload} is type-specific by contract.
 *
 * <p>Still guarded: a ref without an id has nothing to open, and a link that
 * lands on an empty Cortex is worse than no link.
 */
const sharedDocument = computed<MaximegalonDocumentRef | null>(() => {
  const ref = inbox.selected.value?.documentRef;
  if (!ref?.documentId || !ref.projectId) return null;
  return ref;
});

/**
 * A link a Milliways share carried. Read by shape like the document ref, and
 * only rendered when {@code safeUrl} would also render it — a `javascript:`
 * URL in an inbox item runs on our own origin as soon as somebody clicks it.
 */
const sharedLink = computed<{ href: string; title: string } | null>(() => {
  const raw = inbox.selected.value?.payload?.link;
  if (!raw || typeof raw !== 'object') return null;
  const ref = raw as Record<string, unknown>;
  const href = safeUrl(typeof ref.url === 'string' ? ref.url : null);
  if (!href) return null;
  return { href, title: typeof ref.title === 'string' && ref.title ? ref.title : href };
});

/**
 * Quoted foreign text. Rendered as a plain-text quote, never through
 * {@code MarkdownView}: a search hit containing `[click](evil)` would
 * otherwise become a link that looks like a colleague wrote it.
 */
const sharedSnippet = computed<string | null>(() => {
  const raw = inbox.selected.value?.payload?.snippet;
  return typeof raw === 'string' && raw.trim() ? raw : null;
});

/** Cortex deep-link: a lone {@code doc} id opens as a single tab. */
function cortexLink(ref: MaximegalonDocumentRef): string {
  return `/cortex?project=${encodeURIComponent(ref.projectId)}`
    + `&doc=${encodeURIComponent(ref.documentId)}`;
}

// ─── Thread ────────────────────────────────────────────────────────────
//
// Thin pass-throughs: the composable owns the requests and folds the answer
// back into `selected`, so the panel re-renders from the server's version
// rather than from a guess about what the mutation did.

async function onThreadPost(body: string, parentId: string | null): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    await inbox.postMessage(sel.id, body, parentId);
  } finally {
    submitting.value = false;
  }
}

/** Not guarded by `submitting`: reporting a read must never block the UI. */
async function onThreadRead(): Promise<void> {
  const sel = inbox.selected.value;
  if (sel?.id) await inbox.markRead(sel.id);
}

async function onThreadInvite(userId: string): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    await inbox.invite(sel.id, userId);
  } finally {
    submitting.value = false;
  }
}

/**
 * Take someone out of the thread again. Refused by the server for the
 * originator and for the assignee of an open ask; the reason lands in the
 * thread panel's alert.
 */
async function onThreadRemove(userId: string): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    await inbox.removeParticipant(sel.id, userId);
  } finally {
    submitting.value = false;
  }
}

async function onThreadFollow(following: boolean): Promise<void> {
  const sel = inbox.selected.value;
  if (!sel?.id) return;
  submitting.value = true;
  try {
    await inbox.setFollowing(sel.id, following);
  } finally {
    submitting.value = false;
  }
}

async function onThreadReact(
  key: string, on: boolean, messageId: string | null,
): Promise<void> {
  const sel = inbox.selected.value;
  if (sel?.id) await inbox.react(sel.id, key, on, messageId);
}

/**
 * Reacting straight from the list. Same call as in the open thread, only the
 * item comes from the row instead of the selection — the mutation answers with
 * the whole thread, which the composable folds back into the row.
 *
 * <p>Not guarded by `submitting`: that flag belongs to the open item's answer
 * buttons, and a reaction in the list has nothing to do with them.
 */
async function onListReact(item: MaximegalonDto, key: string, on: boolean): Promise<void> {
  if (item.id) await inbox.react(item.id, key, on, null);
}

// ─── Chat side panel ───────────────────────────────────────────────────
//
// Same right-hand column as Cortex, minus the Help tab: a session picker
// until one is chosen, then the conversation.

/**
 * The project the conversation runs in.
 *
 * <p>A thread deliberately carries no {@code projectId} (see
 * `maximegalon-system.md`), so the inbox has none to inherit — and taking it
 * from whichever thread is selected would swap the session list, and the open
 * chat with it, on every click through the list. Fixed for the page instead:
 * the user's own Hub project, which is where their assistant already lives and
 * is the symmetric choice to an inbox that is likewise theirs. `?project=`
 * overrides it for the case where someone wants the conversation to sit in a
 * shared project — the agent otherwise reaches foreign documents through the
 * `foreign_*` tools.
 */
const chatProjectId = new URLSearchParams(window.location.search).get('project')
  || hubProjectName(currentUser);

/**
 * The session shown in the panel, or {@code null} for the picker. Lives in the
 * URL so a reload lands back in the same conversation — and so a link can
 * carry it.
 */
const chatSessionId = ref<string | null>(
  new URLSearchParams(window.location.search).get('chat'),
);

/**
 * Whether the column is open at all. Closed by default: the inbox is the point
 * of the page, and the chat is something the reader asks for — except when a
 * URL named a session, which is that request already made.
 */
const chatPanelOpen = ref<boolean>(chatSessionId.value !== null);

/**
 * The contribution the reader picked inside the open thread. Lives here, not in
 * the thread panel: the chat beside the list has to send it with every turn, and
 * two copies of "what is picked" would drift.
 *
 * <p>Cleared whenever the open thread changes — a message id means nothing in
 * another thread, and a stale one would point the agent at the wrong text.
 */
const selectedMessageId = ref<string | null>(null);
watch(() => inbox.selected.value?.id, () => { selectedMessageId.value = null; });

/**
 * What the chat sends with each turn: which thread is open beside it, and which
 * contribution is picked. Ids only — the agent reads the thread with
 * `thread_get` when it matters.
 */
const activeInbox = computed<{ threadId: string; messageId?: string } | null>(() => {
  const id = inbox.selected.value?.id;
  if (!id) return null;
  return selectedMessageId.value
    ? { threadId: id, messageId: selectedMessageId.value }
    : { threadId: id };
});

/**
 * The page's client-tool surface: one tool, so the agent can put a thread on the
 * reader's screen. Owned here because it has to outlive the chat panel's
 * remounts (a session switch must not drop the registration mid-turn).
 */
const clientToolService = new InboxClientToolService({
  showThread: async (threadId: string, messageId?: string | null) => {
    const row = inbox.items.value.find((i) => i.id === threadId);
    // Only what the reader currently has listed. Fetching an unlisted thread
    // would move them somewhere their filter says they are not.
    if (!row) return false;
    await openItem(row);
    selectedMessageId.value = messageId ?? null;
    if (messageId) {
      // The thread panel renders after the fetch resolves; one frame is enough
      // and a missing anchor is a no-op rather than an error.
      await nextTick();
      document.getElementById(`inbox-msg-${messageId}`)
        ?.scrollIntoView({ behavior: 'smooth', block: 'center' });
    }
    return true;
  },
});

const panelToggle = computed(() => ({
  icon: 'chat' as const,
  title: chatPanelOpen.value ? t('inbox.chat.hide') : t('inbox.chat.show'),
  active: chatPanelOpen.value,
}));

function toggleChatPanel(): void {
  chatPanelOpen.value = !chatPanelOpen.value;
}

/** Keep {@code ?chat=} in step without adding a history entry per switch. */
function writeChatParam(sid: string | null): void {
  const url = new URL(window.location.href);
  if (sid) url.searchParams.set('chat', sid);
  else url.searchParams.delete('chat');
  replaceUrl(url.toString());
}

/**
 * Open a session in the panel. In place, with no navigation: unlike Cortex
 * there are no open tabs whose loss a reload would cost, and reloading would
 * throw away the list scroll position and the selected thread. The panel is
 * keyed on the id, so switching remounts it and it binds the new session
 * itself.
 */
function openChatSession(sid: string): void {
  chatSessionId.value = sid;
  chatPanelOpen.value = true;
  writeChatParam(sid);
}

/**
 * Back to the picker — the session ended, or the user asked for the hub.
 * Cortex leaves for /chat here because it has nothing left to show; the
 * inbox does, so it stays put.
 */
function leaveChatSession(): void {
  chatSessionId.value = null;
  writeChatParam(null);
}

const breadcrumbs = computed<string[]>(() => {
  // Breadcrumbs carry the path *within* the editor — the editor name
  // itself is in the topbar title and would otherwise read twice.
  const c: string[] = [];
  const s = selection.value;
  if (s.kind === 'inbox' && s.tag) c.push('#' + s.tag);
  if (s.kind === 'archive') c.push(t('inbox.breadcrumbArchive'));
  if (s.kind === 'team') c.push(t('inbox.breadcrumbTeam', { team: s.teamName }));
  if (inbox.selected.value) c.push(shortPreview(inbox.selected.value.title, 40));
  return c;
});
</script>

<template>
  <EditorShell
    v-model:focus-zone="focusZone"
    :title="$t('inbox.pageTitle')"
    :breadcrumbs="breadcrumbs"
    :full-height="true"
    :show-sidebar="true"
    focus-model="auto"
    :show-right-panel="chatPanelOpen"
    :panel-toggle="panelToggle"
    title-clickable
    @title-click="focusZone = 'sidebar'"
    @toggle-panel="toggleChatPanel"
  >
    <!-- ─── Sidebar ─── -->
    <!--
      Each nav button uses {@code @pointerdown.stop="focusZone='main'"}
      so that clicking a nav option jumps focus straight to the main
      zone without first flashing through 'sidebar' (which is what
      EditorShell's aside-level pointerdown listener would otherwise
      assign on the way to the click). The {@code .stop} swallows the
      bubble; click fires normally and runs selectXxx. Clicking the
      sidebar's empty space still focuses the sidebar.
    -->
    <template #sidebar>
      <nav class="flex flex-col gap-1 p-2">
        <button
          class="sidebar-item"
          :class="{ 'sidebar-item--active': isSelected({ kind: 'inbox', tag: null }) }"
          type="button"
          @pointerdown.stop="focusZone = 'main'"
          @click="selectInbox(null)"
        >{{ $t('inbox.sidebar.inbox') }}</button>

        <button
          v-for="tag in inbox.tags.value"
          :key="'t-' + tag"
          class="sidebar-item sidebar-item--child"
          :class="{ 'sidebar-item--active': isSelected({ kind: 'inbox', tag }) }"
          type="button"
          @pointerdown.stop="focusZone = 'main'"
          @click="selectInbox(tag)"
        >#{{ tag }}</button>

        <button
          class="sidebar-item mt-2"
          :class="{ 'sidebar-item--active': isSelected({ kind: 'archive' }) }"
          type="button"
          @pointerdown.stop="focusZone = 'main'"
          @click="selectArchive"
        >{{ $t('inbox.sidebar.archive') }}</button>

        <div class="mt-3 text-xs uppercase text-(--v-label-tertiary) px-2">
          {{ $t('inbox.sidebar.teamInbox') }}
        </div>
        <div v-if="teamsState.loading.value" class="px-2 text-xs text-(--v-label-secondary)">
          {{ $t('inbox.sidebar.loadingTeams') }}
        </div>
        <div v-else-if="teamsState.teams.value.length === 0" class="px-2 text-xs text-(--v-label-secondary)">
          {{ $t('inbox.sidebar.noTeams') }}
        </div>
        <button
          v-for="team in teamsState.teams.value"
          :key="'team-' + team.id"
          class="sidebar-item sidebar-item--child"
          :class="{ 'sidebar-item--active': isSelected({ kind: 'team', teamName: team.name }) }"
          type="button"
          @pointerdown.stop="focusZone = 'main'"
          @click="selectTeam(team.name)"
        >{{ team.title || team.name }}</button>
      </nav>
    </template>

    <!-- ─── Main: list ↔ detail switcher ─── -->
    <div class="h-full min-h-0 flex flex-col">
      <!-- Sub-header A: list mode. Picker-style full-width strip with
           the current view label on the left and the bulk-archive
           escape hatch on the right. Hidden in archive view (nothing
           to archive there). Mirrors the documents picker sub-header. -->
      <div
        v-if="!inbox.selected.value"
        class="px-6 pt-4 pb-3 border-b border-(--v-separator) bg-(--v-surface) flex items-center gap-3"
      >
        <div class="flex-1 min-w-0 font-semibold truncate">{{ viewLabel }}</div>
        <VButton
          v-if="selection.kind !== 'archive' && inbox.items.value.length > 0"
          variant="secondary"
          size="sm"
          @click="openBulkArchive"
        >{{ $t('inbox.bulkArchive.button') }}</VButton>
        <VButton
          variant="primary"
          size="sm"
          icon="add"
          @click="openCompose"
        >{{ $t('inbox.compose.button') }}</VButton>
      </div>

      <!-- Sub-header B: detail mode. Back-button on the left + the
           item title; type and criticality move to the right. -->
      <div
        v-else
        class="px-6 pt-4 pb-3 border-b border-(--v-separator) bg-(--v-surface) flex items-center gap-x-3 gap-y-1 flex-wrap"
      >
        <div class="flex items-center gap-3 min-w-0 flex-1 basis-[16rem]">
          <VIconButton icon="back" :label="$t('inbox.detail.backToList')" size="sm"
            @click="closeItem"
           />
          <span class="font-semibold truncate">
            {{ inbox.selected.value.title || $t('inbox.detail.noTitle') }}
          </span>
        </div>
        <div class="text-xs text-(--v-label-secondary) flex items-center gap-3 shrink-0">
          <span>{{ inbox.selected.value.type }}</span>
          <VBadge
            v-if="inbox.selected.value.criticality !== Criticality.NORMAL"
            variant="warning"
            size="sm"
            soft
          >{{ inbox.selected.value.criticality }}</VBadge>
        </div>
      </div>

      <!-- Scrollable content area. -->
      <div class="flex-1 min-h-0 overflow-y-auto">
        <div class="container mx-auto px-4 py-4 max-w-4xl">
    <section v-if="!inbox.selected.value" class="inbox-list p-2">
      <VAlert v-if="inbox.error.value" variant="error" class="mb-3">
        <span>{{ inbox.error.value }}</span>
      </VAlert>
      <!-- Transient by design: the proof of delivery is the empty composer,
           and a success that stays would become furniture. -->
      <VAlert v-if="composeFeedback" variant="success" class="mb-3">
        <span v-if="composeFeedback.kind === 'user'">
          {{ $t('inbox.compose.sent', { user: composeFeedback.name }) }}
        </span>
        <span v-else-if="composeFeedback.count === 1">
          {{ $t('inbox.compose.sentTeamOne', { team: composeFeedback.team }) }}
        </span>
        <span v-else>
          {{ $t('inbox.compose.sentTeam', { team: composeFeedback.team, n: composeFeedback.count }) }}
        </span>
      </VAlert>
      <VEmptyState
        v-if="!inbox.loading.value && inbox.items.value.length === 0"
        :headline="$t('inbox.list.emptyHeadline')"
        :body="$t('inbox.list.emptyBody')"
      />
      <ul class="flex flex-col gap-1">
        <li
          v-for="item in inbox.items.value"
          :key="item.id ?? ''"
          class="list-row"
          @click="openItem(item)"
        >
          <div class="flex items-center justify-between gap-2">
            <span class="font-medium truncate">
              {{ item.title || $t('inbox.list.noTitle') }}
            </span>
            <span class="text-xs text-(--v-label-tertiary) shrink-0">{{ formatTimestamp(item.createdAt) }}</span>
          </div>
          <div class="flex items-center gap-2 text-xs text-(--v-label-secondary)">
            <VBadge v-if="isUnread(item)" variant="primary" size="sm">
              {{ $t('inbox.list.unread') }}
            </VBadge>
            <span>{{ item.type }}</span>
            <VBadge v-if="item.criticality !== Criticality.NORMAL" variant="warning" size="sm" soft>{{ item.criticality }}</VBadge>
            <span v-if="item.assignedToUserId !== currentUser" class="text-(--v-label-tertiary) inline-flex items-center gap-1">
              <VIcon name="arrow-right" />{{ item.assignedToUserId }}
            </span>
            <span v-if="item.status !== MaximegalonStatus.PENDING" class="text-(--v-label-tertiary)">{{ item.status }}</span>
            <!-- That a thread has a discussion is worth seeing before opening
                 it. Absent when the server sent no count (an older brain) and
                 when there is none — "0 replies" is noise on every row. -->
            <span v-if="item.messageCount" class="text-(--v-label-tertiary)">
              {{ $t('inbox.list.replies', item.messageCount) }}
            </span>
          </div>
          <div v-if="item.tags && item.tags.length" class="mt-1 flex gap-1 flex-wrap">
            <VBadge
              v-for="tag in item.tags"
              :key="tag"
              variant="ghost"
              size="sm"
            >{{ tag }}</VBadge>
          </div>
          <!-- Reactions, right here. Clicks stop at the bar: the row opens the
               item, and agreeing with a question is not the same gesture as
               going in to answer it. -->
          <div class="mt-1" @click.stop>
            <InboxReactionBar
              :reactions="item.reactions"
              @react="(key: string, on: boolean) => onListReact(item, key, on)"
            />
          </div>
        </li>
      </ul>
    </section>

    <section v-else class="inbox-detail p-2">
      <!-- Back to list now lives in the full-width sub-header above
           (mirrors the document detail view); the card jumps straight
           into the item content. -->
      <VCard>
          <template #header>
            <div class="flex items-center justify-between gap-2">
              <span class="font-semibold truncate">
                {{ inbox.selected.value.title || $t('inbox.detail.noTitle') }}
              </span>
              <span class="text-xs text-(--v-label-secondary)">{{ inbox.selected.value.type }}</span>
            </div>
          </template>

          <div class="text-xs text-(--v-label-secondary) flex flex-wrap gap-3 mb-3">
            <span>{{ $t('inbox.detail.fromLabel', { user: inbox.selected.value.originatorUserId }) }}</span>
            <span>{{ $t('inbox.detail.toLabel', { user: inbox.selected.value.assignedToUserId }) }}</span>
            <span>{{ $t('inbox.detail.statusLabel', { status: inbox.selected.value.status }) }}</span>
            <span v-if="inbox.selected.value.criticality !== Criticality.NORMAL">
              {{ $t('inbox.detail.criticalityLabel', { criticality: inbox.selected.value.criticality }) }}
            </span>
            <span>{{ formatTimestamp(inbox.selected.value.createdAt) }}</span>
          </div>

          <!-- What answering this item executes on the server. Rendered
               BEFORE the body on purpose: these facts come from the
               effect's own storage, while the body below only quotes what
               the requesting agent claimed. Seeing the claim first would
               frame the decision by the very text that may be hostile. -->
          <VAlert
            v-if="inbox.effect.value"
            :variant="effectVariant"
            class="mb-3"
          >
            <div class="flex flex-col gap-2 w-full">
              <div class="flex items-center gap-2 flex-wrap">
                <span class="font-semibold">{{ $t('inbox.effect.title') }}</span>
                <VBadge>{{ inbox.effect.value.status }}</VBadge>
              </div>
              <dl class="grid grid-cols-[auto_1fr] gap-x-4 gap-y-1 text-sm">
                <template v-for="fact in inbox.effect.value.facts" :key="fact.label">
                  <dt class="text-(--v-label-secondary)">{{ fact.label }}</dt>
                  <dd class="font-medium break-all">{{ fact.value }}</dd>
                </template>
              </dl>
              <div v-if="inbox.effect.value.statusDetail" class="text-sm">
                {{ $t('inbox.effect.detail', { detail: inbox.effect.value.statusDetail }) }}
              </div>
              <div v-if="isEffectPending" class="text-xs text-(--v-label-secondary)">
                {{ $t('inbox.effect.hint') }}
              </div>
            </div>
          </VAlert>

          <MarkdownView
            v-if="inbox.selected.value.body"
            :source="inbox.selected.value.body"
          />
          <div v-else class="text-(--v-label-secondary)">{{ $t('inbox.detail.noBody') }}</div>

          <!-- The document this item points at. A share carries a
               pointer, never the content — so the link out is the whole
               point of the item, not an extra. -->
          <div
            v-if="sharedDocument"
            class="mt-3 p-3 rounded-(--v-radius-group) border border-(--v-separator) flex items-center justify-between gap-3"
          >
            <div class="min-w-0">
              <div class="text-xs text-(--v-label-secondary)">{{ $t('share.inbox.documentLabel') }}</div>
              <div class="font-medium truncate">
                {{ sharedDocument.title || sharedDocument.path }}
              </div>
              <div class="text-xs text-(--v-label-tertiary) font-mono truncate">
                {{ sharedDocument.projectId }}/{{ sharedDocument.path }}
              </div>
            </div>
            <VButton
              variant="secondary"
              size="sm"
              :href="cortexLink(sharedDocument)"
            >{{ $t('share.inbox.openInCortex') }}</VButton>
          </div>

          <!-- A shared link. Same shape-driven reading as the document card:
               a share can carry a link, a snippet, a document, or several. -->
          <div
            v-if="sharedLink"
            class="mt-3 p-3 rounded-(--v-radius-group) border border-(--v-separator)"
          >
            <div class="text-xs text-(--v-label-secondary)">{{ $t('share.inbox.linkLabel') }}</div>
            <a
              :href="sharedLink.href"
              target="_blank"
              rel="noopener noreferrer nofollow"
              class="font-medium text-(--v-accent-text) hover:underline break-all"
            >{{ sharedLink.title }}</a>
          </div>

          <!-- Foreign text: a quote, never Markdown. -->
          <blockquote
            v-if="sharedSnippet"
            class="mt-3 border-l-2 border-(--v-separator) pl-3 text-sm text-(--v-label-secondary) whitespace-pre-wrap"
          >{{ sharedSnippet }}</blockquote>

          <div
            v-if="inbox.selected.value.payload && Object.keys(inbox.selected.value.payload).length > 0"
            class="mt-3 text-xs"
          >
            <details>
              <summary class="cursor-pointer text-(--v-label-secondary)">{{ $t('inbox.detail.payload') }}</summary>
              <pre class="text-xs bg-(--v-fill) p-2 rounded-(--v-radius-control) mt-1 overflow-auto">{{ JSON.stringify(inbox.selected.value.payload, null, 2) }}</pre>
            </details>
          </div>

          <div
            v-if="inbox.selected.value.answer"
            class="mt-3 p-3 rounded-(--v-radius-group) bg-(--v-fill) text-sm"
          >
            <div class="text-(--v-label-secondary) text-xs mb-1">{{ $t('inbox.detail.answer') }}</div>
            <div>{{ $t('inbox.detail.answerOutcome', { outcome: inbox.selected.value.answer.outcome }) }}</div>
            <div v-if="inbox.selected.value.answer.value">
              {{ $t('inbox.detail.answerValue') }}
              <code>{{ JSON.stringify(inbox.selected.value.answer.value) }}</code>
            </div>
            <div v-if="inbox.selected.value.answer.reason">
              {{ $t('inbox.detail.answerReason', { reason: inbox.selected.value.answer.reason }) }}
            </div>
            <div class="text-(--v-label-secondary) text-xs mt-1">
              {{ $t('inbox.detail.answerBy', { user: inbox.selected.value.answer.answeredBy }) }}
            </div>
          </div>

          <!-- ─── Action bar ───
               Stacks three logical groups vertically so the feedback
               textarea / approval buttons / decision options aren't
               glued to the fallback inputs and the secondary tray. -->
          <template #actions>
            <div class="flex flex-col gap-4 w-full">
              <!-- Group 1: primary answer (type-specific). -->
              <!-- APPROVAL: Yes / No -->
              <div
                v-if="isAsk(inbox.selected.value) && inbox.selected.value.type === MaximegalonType.APPROVAL"
                class="flex flex-wrap gap-2"
              >
                <VButton variant="secondary" :loading="submitting" @click="submitApproval(true)">
                  {{ $t('inbox.actions.yes') }}
                </VButton>
                <VButton variant="secondary" :loading="submitting" @click="submitApproval(false)">
                  {{ $t('inbox.actions.no') }}
                </VButton>
              </div>

              <!-- DECISION: option-buttons. Labels are domain text from
                   the server payload — not translated here. -->
              <div
                v-else-if="isAsk(inbox.selected.value) && inbox.selected.value.type === MaximegalonType.DECISION"
                class="flex flex-wrap gap-2"
              >
                <VButton
                  v-for="opt in decisionOptions(inbox.selected.value)"
                  :key="opt"
                  variant="secondary"
                  :loading="submitting"
                  @click="submitDecision(opt)"
                >{{ opt }}</VButton>
                <span v-if="decisionOptions(inbox.selected.value).length === 0" class="text-xs text-(--v-label-secondary)">
                  {{ $t('inbox.actions.noOptionsHint') }}
                </span>
              </div>

              <!-- FEEDBACK: full-width textarea, Send button below
                   right-aligned. The textarea wants space; squeezing
                   it next to a button on one line ate that space. -->
              <div
                v-else-if="isAsk(inbox.selected.value) && inbox.selected.value.type === MaximegalonType.FEEDBACK"
                class="flex flex-col gap-2"
              >
                <VTextarea
                  v-model="feedbackText"
                  label=""
                  :rows="4"
                  :disabled="submitting"
                />
                <div class="flex justify-end">
                  <VButton
                    variant="primary"
                    :loading="submitting"
                    :disabled="!feedbackText.trim()"
                    @click="submitFeedback"
                  >{{ $t('inbox.actions.send') }}</VButton>
                </div>
              </div>

              <!-- Group 2: fallback row — "I can't answer". Always
                   shown for ask items, sits visually under the primary
                   answer with a subtle separator so the user sees it
                   as a different intent. -->
              <div
                v-if="isAsk(inbox.selected.value)"
                class="flex flex-wrap items-center gap-2 pt-3 border-t border-(--v-separator)"
              >
                <div class="flex-1 min-w-[14rem]">
                  <VInput
                    v-model="reasonText"
                    :placeholder="$t('inbox.actions.reasonPlaceholder')"
                    :disabled="submitting"
                  />
                </div>
                <VButton variant="plain" :loading="submitting" @click="submitInsufficientInfo">
                  {{ $t('inbox.actions.insufficientInfo') }}
                </VButton>
                <VButton variant="plain" :loading="submitting" @click="submitUndecidable">
                  {{ $t('inbox.actions.undecidable') }}
                </VButton>
              </div>

              <!-- Group 3: secondary actions tray, right-aligned.
                   Always visible — even for non-ask items the user
                   may want to dismiss / archive / send to documents. -->
              <div
                class="flex flex-wrap gap-2 justify-end"
                :class="isAsk(inbox.selected.value) ? 'pt-3 border-t border-(--v-separator)' : ''"
              >
                <VButton
                  variant="plain"
                  :disabled="submitting"
                  @click="toDocument"
                >{{ $t('inbox.actions.toDocument') }}</VButton>
                <VButton
                  variant="plain"
                  :disabled="submitting"
                  @click="openDelegateModal"
                >{{ $t('inbox.actions.delegate') }}</VButton>
                <VButton
                  v-if="inbox.selected.value.status !== MaximegalonStatus.DISMISSED"
                  variant="plain"
                  :disabled="submitting"
                  @click="dismissItem"
                >{{ $t('inbox.actions.dismiss') }}</VButton>
                <!-- Primary only when there is nothing to answer: on an ask item
                     the answer is the point, and archiving must not out-shout it. -->
                <VButton
                  v-if="inbox.selected.value.status === MaximegalonStatus.ARCHIVED"
                  :variant="isAsk(inbox.selected.value) ? 'secondary' : 'primary'"
                  :loading="submitting"
                  @click="unarchiveItem"
                >{{ $t('inbox.actions.unarchive') }}</VButton>
                <VButton
                  v-else
                  :variant="isAsk(inbox.selected.value) ? 'secondary' : 'primary'"
                  :loading="submitting"
                  @click="archiveItem"
                >{{ $t('inbox.actions.archive') }}</VButton>
              </div>

              <!-- The clarification on the way to the decision. Below the
                   action tray on purpose: the question and its buttons stay
                   the point of the panel, the discussion supports them. -->
              <InboxThreadPanel
                :item="inbox.selected.value"
                :busy="submitting"
                :error="inbox.error.value"
                :selected-message-id="selectedMessageId"
                @select-message="(id: string | null) => selectedMessageId = id"
                @post="onThreadPost"
                @read="onThreadRead"
                @invite="onThreadInvite"
                @remove="onThreadRemove"
                @follow="onThreadFollow"
                @react="onThreadReact"
              />
            </div>
          </template>
        </VCard>
      </section>
        </div>
      </div>
    </div>

    <!-- ─── Bulk-archive modal: pick types + archive matching items ─── -->
    <VModal
      v-model="showBulkArchive"
      :title="$t('inbox.bulkArchive.title')"
      :description="$t('inbox.bulkArchive.body')"
      size="sm"
      :close-on-backdrop="!bulkArchiveBusy"
    >
      <div class="flex flex-col gap-4">
        <fieldset class="flex flex-col gap-1.5">
          <legend class="text-xs font-semibold text-(--v-label-secondary) mb-1">
            {{ $t('inbox.bulkArchive.typesLegend') }}
          </legend>
          <VCheckbox
            v-for="type in inboxItemTypeValues"
            :key="type"
            v-model="bulkArchiveTypes[type]"
            :label="type"
            :disabled="bulkArchiveBusy"
          />
        </fieldset>
        <div class="text-xs text-(--v-label-secondary)">
          <span v-if="bulkArchiveCandidates.length === 0">
            {{ $t('inbox.bulkArchive.countNone') }}
          </span>
          <span v-else>
            {{ $t('inbox.bulkArchive.countLabel', { n: bulkArchiveCandidates.length }) }}
          </span>
        </div>
      </div>
      <template #actions>
        <VButton
          variant="secondary"
          :disabled="bulkArchiveBusy"
          @click="showBulkArchive = false"
        >{{ $t('inbox.bulkArchive.cancel') }}</VButton>
        <VButton
          variant="primary"
          :loading="bulkArchiveBusy"
          :disabled="bulkArchiveCandidates.length === 0"
          @click="submitBulkArchive"
        >{{ $t('inbox.bulkArchive.confirm', { n: bulkArchiveCandidates.length }) }}</VButton>
      </template>
    </VModal>

    <!-- Delegate modal -->
    <VModal
      v-model="delegateOpen"
      :title="$t('inbox.delegate.title')"
      :description="$t('inbox.delegate.body')"
      size="sm"
      :close-on-backdrop="!delegating"
    >
      <div class="flex flex-col gap-4">
        <VSelect
          v-model="delegateTarget"
          :options="delegateOptions"
          :label="$t('inbox.delegate.recipient')"
          :disabled="delegating || delegateOptions.length === 0"
        />
        <VTextarea
          v-model="delegateNote"
          :label="$t('inbox.delegate.note')"
          :rows="3"
          :disabled="delegating"
        />
      </div>
      <template #actions>
        <VButton variant="secondary" :disabled="delegating" @click="delegateOpen = false">
          {{ $t('inbox.delegate.cancel') }}
        </VButton>
        <VButton
          variant="primary"
          :loading="delegating"
          :disabled="!delegateTarget || delegateOptions.length === 0"
          @click="confirmDelegate"
        >{{ $t('inbox.delegate.confirm') }}</VButton>
      </template>
    </VModal>

    <!-- ─── Compose modal: write a message into somebody's inbox ─── -->
    <VModal
      v-model="composeOpen"
      :title="$t('inbox.compose.title')"
      :description="$t('inbox.compose.body')"
      :close-on-backdrop="!composing"
    >
      <div class="flex flex-col gap-4">
        <!-- The address: either a picked target, or the search that picks one.
             Pickers are not directories — the list is bounded, and refining
             the query is the way forward. -->
        <div v-if="composeTarget" class="flex flex-col gap-1">
          <span class="text-xs font-semibold text-(--v-label-secondary)">
            {{ $t('inbox.compose.recipient') }}
          </span>
          <VGroup>
            <VGroupRow
              :icon="composeTarget.kind === 'team' ? 'team' : 'user'"
              :label="composeTarget.label"
            >
              <VBadge
                v-if="composeTarget.kind === 'user' && composeTarget.name === currentUser"
                variant="info"
                size="sm"
                soft
              >{{ $t('inbox.compose.selfLabel') }}</VBadge>
              <VButton
                variant="secondary"
                size="sm"
                :disabled="composing"
                @click="clearComposeTarget"
              >{{ $t('inbox.compose.change') }}</VButton>
            </VGroupRow>
          </VGroup>
        </div>
        <div v-else class="flex flex-col gap-2">
          <VInput
            ref="composeSearchInput"
            v-model="composeQuery"
            :label="$t('inbox.compose.recipient')"
            :placeholder="$t('inbox.compose.searchPlaceholder')"
            :disabled="composing"
          />
          <div
            v-if="inbox.recipientResults.value.length > 0"
            class="max-h-64 overflow-y-auto"
          >
            <VGroup>
              <VGroupRow
                v-for="r in inbox.recipientResults.value"
                :key="r.kind + ':' + r.name"
                navigates
                :icon="r.kind === InboxRecipientKind.TEAM ? 'team' : 'user'"
                :label="r.displayName"
                :meta="r.displayName !== r.name ? r.name : undefined"
                @click="!composing && pickRecipient(r)"
              >
                <VBadge v-if="r.name === currentUser" variant="info" size="sm" soft>
                  {{ $t('inbox.compose.selfLabel') }}
                </VBadge>
              </VGroupRow>
            </VGroup>
          </div>
          <div v-else class="text-xs text-(--v-label-secondary)">{{ $t('inbox.compose.noMatches') }}</div>
          <div v-if="inbox.recipientsTruncated.value" class="text-xs text-(--v-label-secondary)">
            {{ $t('inbox.compose.truncated', { n: inbox.recipientResults.value.length }) }}
          </div>
        </div>
        <VInput
          v-model="composeTitle"
          :label="$t('inbox.compose.subject')"
          :disabled="composing"
        />
        <VTextarea
          v-model="composeBody"
          :label="$t('inbox.compose.message')"
          :rows="6"
          :disabled="composing"
        />
        <!-- Inline, not behind the modal: the user is mid-interaction with the
             search — an error they cannot see helps nobody. -->
        <VAlert v-if="composeErrorText" variant="error">
          <span>{{ composeErrorText }}</span>
        </VAlert>
      </div>
      <template #actions>
        <VButton variant="secondary" :disabled="composing" @click="composeOpen = false">
          {{ $t('inbox.compose.cancel') }}
        </VButton>
        <VButton
          variant="primary"
          :loading="composing"
          :disabled="!composeTarget || !composeTitle.trim()"
          @click="confirmCompose"
        >{{ $t('inbox.compose.send') }}</VButton>
      </template>
    </VModal>

    <!-- ─── Right column: the conversation beside the inbox ───
         Page-level, not per-thread: the reader keeps one chat while working
         through the list. Keyed on the session so picking another one
         remounts the panel and it binds the new session cleanly. -->
    <template #right-panel>
      <ChatSidePanel
        v-if="chatSessionId"
        :key="chatSessionId"
        :session-id="chatSessionId"
        :project-id="chatProjectId"
        :draft-key="`inbox:${chatSessionId}`"
        :back-label="$t('inbox.chat.sessions')"
        :tool-service="clientToolService"
        :active-inbox="activeInbox"
        @leave="leaveChatSession"
        @back="leaveChatSession"
      />
      <SessionPickerPanel
        v-else
        :project-id="chatProjectId"
        @open-session="openChatSession"
      />
    </template>
  </EditorShell>
</template>

<style scoped>
/* Layout (sidebar / list / detail) now comes from {@code <EditorShell>}'s
 * focus-model — zone widths, borders, backgrounds, transitions all
 * live there. We only keep the inner-content styles for sidebar nav
 * items and list rows. */

.sidebar-item {
  display: block;
  text-align: left;
  padding: 0.4rem 0.6rem;
  border-radius: var(--v-radius-control);
  font-size: 0.875rem;
  background: transparent;
  cursor: pointer;
  width: 100%;
}
.sidebar-item:hover {
  background: var(--v-fill);
}
.sidebar-item--active {
  background: var(--v-selection);
  color: var(--v-accent-text);
  font-weight: 500;
}
.sidebar-item--child {
  padding-left: 1.5rem;
  font-size: 0.8125rem;
}

.list-row {
  padding: 0.6rem 0.75rem;
  border-radius: var(--v-radius-control);
  cursor: pointer;
}
.list-row:hover {
  background: color-mix(in srgb, var(--v-fill) 50%, transparent);
}
</style>
