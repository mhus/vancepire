<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import type { BrainWsApi } from '@vance/shared';
import type {
  ChatMessageAppendedData,
  ChatMessageChunkData,
  ChatMessageDto,
  ChatRole,
  DocumentDto,
  PlanProposedNotification,
  ProcessModeChangedNotification,
  ProcessProgressNotification,
  ProcessQueueNotification,
  TodoItem,
  TodosUpdatedNotification,
} from '@vance/generated';
import { useChatHistory } from '@composables/useChatHistory';
import { useConversationExport } from '@composables/useConversationExport';
import { useTenantProjects } from '@composables/useTenantProjects';
import { useDocumentRefStore } from '@/kindViews/documentRefStore';
import { SessionHeader, VAlert, VButton, VIcon } from '@components/index';
import { getUsername } from '@vance/shared';
import {
  useSessionRoster,
  type RosterChange,
} from '@/cortex/composables/useSessionRoster';
import MessageBubble from './MessageBubble.vue';
import type { QuestionAnswersDetail, QuestionsChatContext } from '@/kindViews/questionsAnswers';
import FollowUpGhost from './FollowUpGhost.vue';
import PlanModeIndicator from './PlanModeIndicator.vue';
import ChatActivityStrip from './ChatActivityStrip.vue';
import ChatTheme from './ChatTheme.vue';
import { applyProgress, createActivityState } from './chatActivity';
import { OPTIMISTIC_PREFIX } from './optimisticEcho';
import {
  freezeDraftToWorkingLog,
  isDraftCommit,
  isInterimNote,
  isWorkingLogEntry,
  supersededWorkingLog,
} from './workingLog';
import { buildFollowUpContext, type FollowUpContext } from './followUpContext';
import { useWsConnection } from '@/ws/wsConnectionStore';
import { planClosureContent } from './planClosure';
import { resolvedUiTheme } from '@/platform';

type ProcessModeName = 'NORMAL' | 'EXPLORING' | 'PLANNING' | 'EXECUTING';

/**
 * Mirrors {@code ChatApp.MediationState}. Non-null while the bound
 * session is one Eddie switched us into. Drives the mediation banner
 * and lets the composer (sibling component) intercept the {@code /hub}
 * slash command.
 */
interface MediationState {
  workerProjectName: string;
}

const props = defineProps<{
  socket: BrainWsApi;
  sessionId: string;
  mediation?: MediationState | null;
  /** Resolved chat-process name — for filtering worker vs main-chat frames. */
  chatProcessName: string | null;
  /** Project that owns this session — used for the header label and
   *  the document-ref store. */
  chatProjectId: string;
  /**
   * Chat theme name for this session — resolved server-side from the
   *  recipe's {@code webTheme} (see ChatTheme.vue). {@code null} means
   *  "no theme known"; the frame then fetches the {@code default}
   *  theme. */
  chatTheme?: string | null;
  /** Active follow-up reply suggestion (reply mode). Rendered as a
   *  ghost bubble below the most-recent assistant message; {@code null}
   *  hides the bubble entirely. Computed by the parent so the
   *  composer (sibling) can use the same value for Space-acceptance. */
  followUpSuggestion?: string | null;
  /**
   * Marks the message list as the page's print root — Cmd+P then puts
   * the whole conversation on paper and nothing else (see
   * `style/print.css`).
   *
   * <p>Opt-in, because this component is also a side panel: in Cortex
   * and in the inbox the chat sits *next to* the thing the reader came
   * for, and claiming the print root there would print the panel and
   * hide the document / the thread list. Only the surface where the
   * conversation IS the page sets it — {@code ChatApp}.
   */
  printable?: boolean;
}>();

const emit = defineEmits<{
  /** User clicked "back to sessions" in the header. */
  (event: 'leave'): void;
  /** User clicked the mediation banner's "back to hub" button. */
  (event: 'hub'): void;
  /** A non-USER non-worker chat message arrived — TTS gate. */
  (event: 'speak-message', content: string): void;
  /** Any chat message arrived — talk-mode idle reset gate. */
  (event: 'note-activity'): void;
  /** The initial REST history snapshot finished loading — opens the
   *  composer's TTS gate so future frames count as live. */
  (event: 'history-loaded'): void;
  /** A {@code vance:/wizards/<name>?...} link was activated in a chat
   *  message — the right panel should switch to the wizards tab and
   *  open the named wizard with the URL prefill. */
  (event: 'wizard-deep-link', detail: { name: string; prefill: Record<string, string> }): void;
  /** A {@code questions} fence wizard sent its answers — the composer
   *  sends the readable text with the structured answers attached. */
  (event: 'question-answers', detail: QuestionAnswersDetail): void;
  /** Display title for {@code chatProjectId} is now known — emitted
   *  on mount once tenant projects load, and on any subsequent change.
   *  Parent uses this for the topbar breadcrumb. */
  (event: 'project-resolved', payload: { name: string; title: string }): void;
  /** User clicked the follow-up ghost bubble — parent routes this to
   *  the composer's setText + acceptCurrent. */
  (event: 'accept-follow-up'): void;
  /** The bounded main-chat transcript and its final message changed.
   *  Parent uses this to drive the follow-up suggestion fetch. */
  (event: 'follow-up-context-changed', payload: FollowUpContext | null): void;
  /** A chat-export document was created (success). Cortex listens to
   *  this and opens the document as a new tab; the chat editor itself
   *  shows a transient banner via its internal {@code exportFeedback}
   *  state. */
  (event: 'conversation-exported', payload: { documentId: string; document: DocumentDto }): void;
}>();

const { t: _ } = useI18n();
const { planStatesOnResume } = useWsConnection();

/**
 * Authenticated user of this tab — used by {@link MessageBubble} to
 * decide whether a USER bubble is mine (right-side / primary
 * colour) or someone else's (left-side / accent colour with name
 * header) in a multi-user session. See
 * planning/archive/multi-user-sessions.md §6.
 */
const currentUserId = computed<string | null>(() => getUsername());

/**
 * Ephemeral participant activity feed — see
 * planning/archive/multi-user-sessions.md §7. Roster join/leave deltas are
 * rendered as a thin separator below the chat messages, NOT
 * persisted as ChatMessageDocuments (would flap on reconnects and
 * waste prompt tokens). The session-roster baseline at attach time
 * is silently swallowed so a fresh page load doesn't spam "X joined"
 * for everyone already present.
 */
interface ActivityEvent {
  id: string;
  kind: 'joined' | 'left' | 'who' | 'command';
  /** Single display name for joined/left, full participant list (joined as
   *  comma-separated string) for 'who', pre-rendered result line for
   *  'command' (the `//verb` engine-command feedback). */
  displayName: string;
  at: Date;
  /** Message after which this event should render — snapshotted to the
   *  last message in {@link allMessages} at push time. {@code null}
   *  means "render above all messages" (event arrived before any
   *  message did). Pinning to a messageId keeps the event inline in
   *  the chat flow instead of sliding down each time a new bubble
   *  appears at the bottom. */
  afterMessageId: string | null;
}
const activityEvents = ref<ActivityEvent[]>([]);
let activitySeq = 0;

function lastMessageIdSnapshot(): string | null {
  const msgs = allMessages.value;
  for (let i = msgs.length - 1; i >= 0; i--) {
    const id = msgs[i].messageId;
    if (id) return id;
  }
  return null;
}
const sessionIdRef = computed(() => props.sessionId);
const { onChange: onRosterChange, onInitial: onRosterInitial } =
  useSessionRoster(sessionIdRef);
// On (re-)attach to a shared session, surface the current roster as
// a "currently here" activity line — same render as the /who slash
// command output, but triggered automatically.
onRosterInitial((list) => {
  if (list.length === 0) return;
  const names = list
    .map((p) => p.displayName?.trim() || p.userId)
    .filter((n): n is string => Boolean(n));
  if (names.length === 0) return;
  activityEvents.value.push({
    id: `act-${++activitySeq}`,
    kind: 'who',
    displayName: names.join(', '),
    at: new Date(),
    afterMessageId: lastMessageIdSnapshot(),
  });
});
onRosterChange((change: RosterChange) => {
  const anchor = lastMessageIdSnapshot();
  for (const p of change.joined) {
    activityEvents.value.push({
      id: `act-${++activitySeq}`,
      kind: 'joined',
      displayName: p.displayName ?? p.userId,
      at: change.at,
      afterMessageId: anchor,
    });
  }
  for (const p of change.left) {
    activityEvents.value.push({
      id: `act-${++activitySeq}`,
      kind: 'left',
      displayName: p.displayName ?? p.userId,
      at: change.at,
      afterMessageId: anchor,
    });
  }
});
// Reset the ephemeral feed when the chat-view is rebound to a fresh
// session — otherwise the previous session's activity would bleed
// into the next one.
watch(
  () => props.sessionId,
  () => {
    activityEvents.value = [];
  },
);

/**
 * Pushes a "who is here right now" activity line — called by the
 * parent (ChatApp) after a successful {@code session-who} WS reply.
 * Exposed via {@link defineExpose} below.
 */
/**
 * Activity events grouped by their anchor messageId. Used by the
 * template to interleave roster join/leave/who lines into the message
 * stream right where they arrived, instead of dumping them all at the
 * bottom (which made the feed slide down whenever a new bubble landed).
 * Key {@code ''} holds the leading bucket — events that arrived before
 * any message did.
 */
const activityEventsByAnchor = computed<Map<string, ActivityEvent[]>>(() => {
  const map = new Map<string, ActivityEvent[]>();
  for (const evt of activityEvents.value) {
    const key = evt.afterMessageId ?? '';
    let bucket = map.get(key);
    if (!bucket) {
      bucket = [];
      map.set(key, bucket);
    }
    bucket.push(evt);
  }
  return map;
});
const leadingActivityEvents = computed<ActivityEvent[]>(
  () => activityEventsByAnchor.value.get('') ?? [],
);
function activityEventsAfter(messageId: string | undefined): ActivityEvent[] {
  if (!messageId) return [];
  return activityEventsByAnchor.value.get(messageId) ?? [];
}

function pushWhoActivity(names: string[]): void {
  activityEvents.value.push({
    id: `act-${++activitySeq}`,
    kind: 'who',
    displayName: names.join(', '),
    at: new Date(),
    afterMessageId: lastMessageIdSnapshot(),
  });
}

/**
 * Pushes a {@code //verb} engine-command result as an ephemeral line —
 * called by the parent (ChatApp) after a {@code process-command} reply.
 * The {@code line} is pre-rendered (e.g. {@code "// echo → ok: …"}).
 * Exposed via {@link defineExpose} below.
 */
function pushCommandActivity(line: string): void {
  activityEvents.value.push({
    id: `act-${++activitySeq}`,
    kind: 'command',
    displayName: line,
    at: new Date(),
    afterMessageId: lastMessageIdSnapshot(),
  });
}


const { messages: history, loading: historyLoading, error: historyError, load, reset } =
  useChatHistory();

/** Messages received via chat-message-appended after history load. Same shape as history. */
const liveMessages = ref<ChatMessageDto[]>([]);

/**
 * Whether a message came from a sub-process (worker) rather than the main
 * chat process. Its bubble renders in the compact green worker variant of
 * {@link MessageBubble}, mirroring the foot client's {@code worker()}
 * channel.
 *
 * <p>Derived from {@code processName}, which both the live
 * {@code chat-message-appended} frame and the REST history carry — so a
 * reload keeps the worker notes looking like notes instead of promoting them
 * to main-chat turns (planning/archive/process-visibility.md §5.3). Being a computed
 * derivation rather than a tracked Set also means it self-corrects once
 * {@code chatProcessName} arrives from the bootstrap response.
 */
/** A questions fence stays answerable only while it is the open end of the conversation. */
function hasLaterUserMessage(index: number): boolean {
  const list = allMessages.value;
  for (let i = index + 1; i < list.length; i++) {
    if (String(list[i]?.role) === 'USER') return true;
  }
  return false;
}

const QUESTIONS_FENCE = '```questions';

/** Question-set ids a user message was marked as the answer to (`meta.questionsAnswered`). */
const answeredQuestionSetIds = computed<ReadonlySet<string>>(() => {
  const ids = new Set<string>();
  for (const m of allMessages.value) {
    const id = m.meta?.['questionsAnswered'];
    if (String(m.role) === 'USER' && typeof id === 'string') ids.add(id);
  }
  return ids;
});

/**
 * The questions context of a message — only for messages that carry a
 * `questions` fence, so the other bubbles keep a stable (absent) prop.
 */
function questionsContextFor(index: number): QuestionsChatContext | undefined {
  const list = allMessages.value;
  const own = list[index];
  if (!own || String(own.role) === 'USER' || !own.content?.includes(QUESTIONS_FENCE)) return undefined;
  let laterQuestions = false;
  for (let i = index + 1; i < list.length; i++) {
    const m = list[i];
    if (m && String(m.role) !== 'USER' && m.content?.includes(QUESTIONS_FENCE)) {
      laterQuestions = true;
      break;
    }
  }
  return {
    laterUserMessage: hasLaterUserMessage(index),
    laterQuestions,
    answeredSetIds: answeredQuestionSetIds.value,
  };
}

/** The wizard of a {@code questions} fence dispatched its answers (bubbling DOM event). */
function onQuestionAnswers(ev: Event): void {
  const detail = (ev as CustomEvent<QuestionAnswersDetail>).detail;
  if (detail?.answers && detail.content) emit('question-answers', detail);
}

function isWorkerMessage(msg: ChatMessageDto): boolean {
  return isWorkerProcess(msg.processName);
}

/** Per-process buffer of streaming chunks waiting for their commit frame.
 *  `thinking` accumulates the reasoning side-channel, which streams before
 *  the answer content. */
const streamingDrafts = ref<
  Map<string, { role: ChatRole; content: string; thinking: string; processName: string }>
>(new Map());

// ──────────────── Plan-Mode state (Arthur Plan-Mode flow) ────────────────

const chatProcessMode = ref<ProcessModeName>('NORMAL');
const chatTodos = ref<TodoItem[]>([]);
const planMeta = ref<{ version: number; summary?: string } | null>(null);

const modeBadge = computed<string | null>(() => {
  if (chatProcessMode.value === 'NORMAL') return null;
  return chatProcessMode.value.toLowerCase();
});

// ──────────────── Project label (header chip) ────────────────

const { projects: tenantProjects, reload: loadTenantProjects } = useTenantProjects();

const chatProjectLabel = computed<string>(() => {
  const id = props.chatProjectId;
  if (!id) return '';
  const p = tenantProjects.value.find((x) => x.name === id);
  const title = p?.title?.trim();
  return title && title.length > 0 ? title : id;
});

// Keep the embedded-document resolver and the save-as-document promote
// path informed about the chat's current project — both fall back to
// this store value when a vance:/-link or a kindbox action omits the
// authority segment.
const documentRefStore = useDocumentRefStore();
watch(() => props.chatProjectId, (id) => {
  documentRefStore.setCurrentProject(id);
}, { immediate: true });

// Surface the resolved project title up to ChatApp for the breadcrumb.
// The label computed above falls back to the technical id when the
// tenant project list hasn't loaded yet; we emit the resolution
// anyway so the breadcrumb at least shows something stable.
watch(chatProjectLabel, (label) => {
  if (props.chatProjectId && label) {
    emit('project-resolved', { name: props.chatProjectId, title: label });
  }
}, { immediate: true });

const messageContainer = ref<HTMLElement | null>(null);

/**
 * Combined history + live tail. Live messages are appended in arrival order.
 * If a live message has the same id as one already in history, drop the
 * duplicate (idempotent reload).
 */
const allMessages = computed<ChatMessageDto[]>(() => {
  const seen = new Set<string>();
  const result: ChatMessageDto[] = [];
  for (const m of history.value) {
    if (m.messageId && !seen.has(m.messageId)) {
      seen.add(m.messageId);
      result.push(m);
    }
  }
  for (const m of liveMessages.value) {
    if (m.messageId && !seen.has(m.messageId)) {
      seen.add(m.messageId);
      result.push(m);
    }
  }
  return result;
});

/**
 * Bounded, speaker-aware transcript of the committed main conversation.
 * Roles need not alternate and USER turns retain their display names for
 * shared sessions. Worker side-channel messages are deliberately excluded.
 */
const followUpContext = computed<FollowUpContext | null>(() => {
  // Working-log noise (interim notes, frozen round drafts) is live-only
  // observability — neither canonical turns for the export nor context
  // for follow-up suggestions.
  return buildFollowUpContext(
    allMessages.value.filter(
      (message) =>
        !isWorkerMessage(message)
        && !isInterimNote(message.meta)
        && !isWorkingLogEntry(message),
    ),
  );
});

watch(followUpContext, (next) => {
  emit('follow-up-context-changed', next);
}, { immediate: true });

/** Index in {@code allMessages} of the exact message after which the
 *  follow-up ghost should be rendered. {@code -1} when there is no
 *  active follow-up. */
const followUpAnchorIndex = computed<number>(() => {
  if (!props.followUpSuggestion) return -1;
  const anchorMessageId = followUpContext.value?.anchorMessageId;
  if (!anchorMessageId) return -1;
  return allMessages.value.findIndex((message) => message.messageId === anchorMessageId);
});

function onAcceptFollowUp(): void {
  emit('accept-follow-up');
}

/** Sticky chat-process draft for the optimistic streaming bubble. */
const visibleDraft = computed(() => {
  if (!props.chatProcessName) return null;
  const entry = streamingDrafts.value.get(props.chatProcessName);
  // Show as soon as either channel has data — reasoning streams in
  // before the first answer chunk.
  if (!entry || (!entry.content && !entry.thinking)) return null;
  return entry;
});

const visibleWorkerDrafts = computed(() => {
  const out: Array<{ role: ChatRole; content: string; thinking: string; processName: string }> = [];
  for (const [name, entry] of streamingDrafts.value.entries()) {
    if (!entry.content) continue;
    if (name === props.chatProcessName) continue;
    out.push(entry);
  }
  return out;
});

function isWorkerProcess(processName: string | null | undefined): boolean {
  if (!processName) return false;
  if (!props.chatProcessName) return false;
  return processName !== props.chatProcessName;
}

function isChatProcess(processName: string | null | undefined): boolean {
  if (!processName) return false;
  if (!props.chatProcessName) return false;
  return processName === props.chatProcessName;
}

// Distance from the bottom edge (in px) within which incoming messages
// still count as "the user is reading at the end" and auto-scroll stays on.
const NEAR_BOTTOM_THRESHOLD_PX = 100;

function appendMessageBubble(data: ChatMessageAppendedData): void {
  // Capture the scroll position before the DOM grows: if the user has
  // scrolled up to read, incoming frames must not yank the view down.
  const wasNearBottom = isNearBottom();
  // Dedupe against optimistic local echo: when the canonical user
  // message arrives from the server, drop the matching `tmp_*` entry
  // that the composer pushed at send-time.
  const optimisticIdx = liveMessages.value.findIndex(
    (m) =>
      m.messageId.startsWith(OPTIMISTIC_PREFIX) &&
      m.role === data.role &&
      m.content === data.content,
  );
  if (optimisticIdx >= 0) {
    liveMessages.value.splice(optimisticIdx, 1);
  }
  // Interim working-log notes (meta.kind='interim' — engine loop
  // narration like "[redbull] round 11/12") are side-channel
  // observability, not the canonical commit of the streaming draft:
  // freeze the finished round's streamed text into a live-only bubble
  // so it stays visible (live finding 2026-10-04: every round note
  // wiped the text the user was reading), and never speak the note.
  const interimNote = isInterimNote(data.meta);
  const draft = streamingDrafts.value.get(data.processName);
  if (interimNote && !isDraftCommit(draft, data.content)) {
    // Interim note that is NOT the persisted round text (narration):
    // freeze the streamed text so it stays visible. A server-persisted
    // round text supersedes its draft directly below instead.
    const frozen = freezeDraftToWorkingLog(draft);
    if (frozen) liveMessages.value.push(frozen);
  }
  liveMessages.value.push({
    messageId: data.chatMessageId,
    thinkProcessId: data.thinkProcessId,
    processName: data.processName,
    role: data.role,
    content: data.content,
    thinking: data.thinking,
    createdAt: data.createdAt,
    meta: data.meta,
    senderUserId: data.senderUserId,
    senderDisplayName: data.senderDisplayName,
    addressedToAgent: data.addressedToAgent,
  });
  streamingDrafts.value.delete(data.processName);
  if (!interimNote) {
    // Canonical commit: the persisted message supersedes both the
    // streaming draft and a live-only preview with the same content
    // (the janx ACCEPT case replays the final round's text as reply).
    liveMessages.value = supersededWorkingLog(
      liveMessages.value,
      data.processName,
      data.content,
    );
  }
  // Speak non-USER messages from the main chat process when the
  // composer's speaker is enabled — sibling component, so emit up.
  if (!interimNote && String(data.role) !== 'USER' && !isWorkerProcess(data.processName)) {
    emit('speak-message', data.content);
  }
  // Any frame counts as activity for talk-mode's idle timer.
  emit('note-activity');
  if (wasNearBottom) scrollToBottom();
}

function appendChunk(data: ChatMessageChunkData): void {
  const existing = streamingDrafts.value.get(data.processName);
  if (existing && existing.role === data.role) {
    existing.content += data.chunk;
  } else {
    streamingDrafts.value.set(data.processName, {
      role: data.role,
      content: data.chunk,
      thinking: '',
      processName: data.processName,
    });
  }
  // Capture the scroll position before the draft grows (DOM updates
  // only on the next tick, but be explicit about reading it first).
  const wasNearBottom = isNearBottom();
  // Trigger reactivity on the Map.
  streamingDrafts.value = new Map(streamingDrafts.value);
  if (wasNearBottom) scrollToBottom();
}

/**
 * Accumulate a reasoning ("thinking") delta into the process draft. The
 * reasoning side-channel streams before the answer content; the draft
 * bubble shows it live in an expanded "thoughts" section, and the
 * canonical {@code chat-message-appended} (with its verbatim `thinking`
 * field) supersedes it on commit.
 */
function appendThinkingChunk(data: ChatMessageChunkData): void {
  const existing = streamingDrafts.value.get(data.processName);
  if (existing && existing.role === data.role) {
    existing.thinking += data.chunk;
  } else {
    streamingDrafts.value.set(data.processName, {
      role: data.role,
      content: '',
      thinking: data.chunk,
      processName: data.processName,
    });
  }
  // Capture the scroll position before the draft grows (DOM updates
  // only on the next tick, but be explicit about reading it first).
  const wasNearBottom = isNearBottom();
  // Trigger reactivity on the Map.
  streamingDrafts.value = new Map(streamingDrafts.value);
  if (wasNearBottom) scrollToBottom();
}

function onProcessModeChanged(data: ProcessModeChangedNotification): void {
  if (!isChatProcess(data.processName)) return;
  const next = (data.newMode as unknown as ProcessModeName) ?? 'NORMAL';
  chatProcessMode.value = next;
  if (next === 'NORMAL') {
    const closed = chatTodos.value;
    chatTodos.value = [];
    planMeta.value = null;
    if (closed.length > 0) renderPlanClosureNotice(closed);
  }
}

function onTodosUpdated(data: TodosUpdatedNotification): void {
  if (!isChatProcess(data.processName)) return;
  const previous = chatTodos.value;
  chatTodos.value = data.todos ?? [];
  // Box closed by an emptied projection (Benjy DONE auto-clear,
  // Frankie all-completed auto-clear) — the content would vanish with
  // the panel. One final notice keeps it in the transcript. The
  // mode→NORMAL path above is the other closure trigger; whichever
  // frame arrives first flips `chatTodos` to empty, so the notice
  // renders exactly once.
  if (previous.length > 0 && chatTodos.value.length === 0) {
    renderPlanClosureNotice(previous);
  }
}
function onPlanProposed(data: PlanProposedNotification): void {
  if (!isChatProcess(data.processName)) return;
  planMeta.value = {
    version: data.planVersion ?? 1,
    summary: data.summary ?? undefined,
  };
}

function resetPlanModeState(): void {
  chatProcessMode.value = 'NORMAL';
  chatTodos.value = [];
  planMeta.value = null;
}

// ──────────────── Plan-box closure notice ────────────────
//
// When the plan box closes, its content would vanish with the panel.
// Render one local SYSTEM bubble carrying the final list so the
// transcript keeps the info — that is the deal that lets engines
// clear the projection at process end (Benjy DONE, Frankie
// all-completed) without the user losing sight of what was done.
// Local-only on purpose: the box is a projection, not a message —
// nothing to persist or reload; where the content matters long-term
// it is already in the transcript (Benjy's final report carries the
// full item list). Ids carry no `tmp_` prefix: the optimistic-echo
// dedupe in appendMessageBubble must never match them.

let planClosureSeq = 0;

function renderPlanClosureNotice(closedTodos: TodoItem[]): void {
  if (closedTodos.length === 0) return;
  const content = planClosureContent(
    closedTodos,
    _?.('chat.planMode.closedNotice') ?? 'Plan box closed — final state:',
  );
  const wasNearBottom = isNearBottom();
  liveMessages.value.push({
    messageId: `plan-closure-${Date.now()}-${planClosureSeq++}`,
    thinkProcessId: '',
    processName: props.chatProcessName ?? undefined,
    role: 'SYSTEM' as unknown as ChatRole,
    content,
    createdAt: new Date(),
    addressedToAgent: false,
  });
  if (wasNearBottom) scrollToBottom();
}

// ──────────────── Plan-state restore on bind ────────────────
//
// The pushed todos-updated / process-mode-changed restore frames race
// this component's chat-process pointer: the pointer arrives only after
// the bind round-trip completes, so the frames land while
// isChatProcess still rejects them. The resume reply therefore carries
// the plan state itself (planStates, §5.2b — same rationale as the
// busy-restore in activeProcesses); the store captures it, and here it
// is applied as soon as BOTH the pointer and the captured states are
// known — whichever arrives later wins. Live frames take over from
// there.

watch(
  [() => props.chatProcessName, planStatesOnResume],
  ([name]) => {
    if (!name) return;
    const mine = planStatesOnResume.value.find((p) => p.processName === name);
    if (!mine) return;
    // Wire enums arrive as Java enum *names* — see onProcessModeChanged.
    chatProcessMode.value = (mine.mode as unknown as ProcessModeName) ?? 'NORMAL';
    chatTodos.value = mine.todos ?? [];
  },
  { immediate: true },
);
// ──────────────── Live activity strip ────────────────
//
// Tool calls, provider retries and compaction pings arrive on the
// ephemeral progress side-channel. They are NOT rendered as messages —
// the channel is never persisted, so bubbles would vanish on reload and
// leave gaps in the transcript. Instead they fold into one line above the
// composer; see chatActivity.ts for the reducer and the reasoning.

const activityState = ref(createActivityState());

function onProgress(data: ProcessProgressNotification): void {
  // Reactivity: the reducer mutates in place (it owns the correlation
  // bookkeeping), so hand Vue a fresh reference when something changed.
  if (applyProgress(activityState.value, data, props.chatProcessName, Date.now())) {
    activityState.value = { ...activityState.value };
  }
}

/**
 * Whether the user is "reading at the end" of the transcript: true when the
 * container has no scrollbar at all (content fits the viewport) or when
 * the scroll position is within {@link NEAR_BOTTOM_THRESHOLD_PX} of the
 * bottom edge. Incoming messages auto-scroll only in this state, so
 * reading further up is never interrupted.
 */
function isNearBottom(): boolean {
  const el = messageContainer.value;
  if (!el) return true;
  if (el.scrollHeight <= el.clientHeight) return true;
  return el.scrollHeight - el.scrollTop - el.clientHeight <= NEAR_BOTTOM_THRESHOLD_PX;
}

function scrollToBottom(): void {
  nextTick(() => {
    const el = messageContainer.value;
    if (el) el.scrollTop = el.scrollHeight;
  });
}

// ──────────────── Imperative API ────────────────
//
// The composer (a sibling component) drives optimistic local echoes
// via emits routed through the parent. Parent calls these methods
// imperatively on this component's ref.

/** Ids of optimistic echoes the engine has not picked up yet. */
const queuedEchoIds = ref<string[]>([]);

function isQueued(messageId?: string): boolean {
  return !!messageId && queuedEchoIds.value.includes(messageId);
}

function appendLocalEcho(message: ChatMessageDto): void {
  liveMessages.value.push(message);
  // Active message queue (planning/archive/active-message-queue.md §4 P3): a send
  // while a turn is in flight is persisted immediately but picked up only
  // at the engine's next loop boundary — mark the bubble until then.
  if (activityState.value.turnActive && message.messageId) {
    queuedEchoIds.value = [...queuedEchoIds.value, message.messageId];
  }
  scrollToBottom();
}

function rollbackLocalEcho(messageId: string): void {
  const idx = liveMessages.value.findIndex((m) => m.messageId === messageId);
  if (idx >= 0) liveMessages.value.splice(idx, 1);
  queuedEchoIds.value = queuedEchoIds.value.filter((id) => id !== messageId);
}

/**
 * The engine drained its pending queue at a loop boundary — what was
 * queued is being worked on now. A drain takes the whole queue, so every
 * queued badge of this process clears with the frame (the {@code added}
 * half is for the other clients' views; the sender already has its
 * bubble).
 */
function onProcessQueue(data: ProcessQueueNotification): void {
  if (!isChatProcess(data.processName)) return;
  if (!data.drainedIds || data.drainedIds.length === 0) return;
  queuedEchoIds.value = [];
}

defineExpose({ appendLocalEcho, rollbackLocalEcho, pushWhoActivity, pushCommandActivity });

// ──────────────── Wizard deep-link plumbing ────────────────
//
// MarkdownView dispatches a 'vance-open-wizard' CustomEvent when the
// user clicks a {@code vance:/wizards/<name>?...} link. We forward it
// to the parent so it can call into the right-panel's openWizard().

function onWizardDeepLink(ev: Event): void {
  const detail = (ev as CustomEvent<{ name?: string; prefill?: Record<string, string> }>).detail;
  if (!detail || !detail.name) return;
  emit('wizard-deep-link', { name: detail.name, prefill: detail.prefill ?? {} });
}

// ──────────────── Lifecycle ────────────────

const subscriptions: Array<() => void> = [];

function subscribeToSocket(): void {
  // Replace any previous subscriptions in-place — used both on initial
  // mount and after ChatApp swaps in a fresh socket via ensureConnected
  // (server-side idle close followed by reconnect-on-send). The
  // {@code socket} prop ref changes, our subscribers are still bound
  // to the dead instance, hence the re-attach.
  for (const off of subscriptions) off();
  subscriptions.length = 0;
  subscriptions.push(
    props.socket.on<ChatMessageAppendedData>('chat-message-appended', appendMessageBubble),
    props.socket.on<ChatMessageChunkData>('chat-message-stream-chunk', appendChunk),
    props.socket.on<ChatMessageChunkData>('chat-message-thinking-chunk', appendThinkingChunk),
    props.socket.on<ProcessModeChangedNotification>(
      'process-mode-changed', onProcessModeChanged),
    props.socket.on<TodosUpdatedNotification>('todos-updated', onTodosUpdated),
    props.socket.on<PlanProposedNotification>('plan-proposed', onPlanProposed),
    props.socket.on<ProcessProgressNotification>('process-progress', onProgress),
    props.socket.on<ProcessQueueNotification>('process-queue', onProcessQueue),
  );
}

watch(() => props.socket, (next, prev) => {
  if (next === prev) return;
  subscribeToSocket();
});

onMounted(async () => {
  subscribeToSocket();
  await Promise.all([
    load(props.sessionId),
    loadTenantProjects(),
  ]);
  scrollToBottom();
  // From here on, any chat-message-appended frame is by definition a
  // fresh server-side event, not a history backfill — let the composer
  // open its TTS gate.
  emit('history-loaded');
  window.addEventListener('vance-open-wizard', onWizardDeepLink);
});

onBeforeUnmount(() => {
  window.removeEventListener('vance-open-wizard', onWizardDeepLink);
  for (const off of subscriptions) off();
  reset();
});

watch(() => props.sessionId, async (newId, oldId) => {
  if (!newId || newId === oldId) return;
  liveMessages.value = [];
  streamingDrafts.value = new Map();
  resetPlanModeState();
  // Another session's tool calls must not linger in the strip.
  activityState.value = createActivityState();
  exportFeedback.value = null;
  if (exportFeedbackTimer) {
    clearTimeout(exportFeedbackTimer);
    exportFeedbackTimer = null;
  }
  await load(newId);
  scrollToBottom();
});

// ──────────────── Save conversation as document ────────────────
//
// User-facing affordance: the chat header offers a "Save as document"
// button. The button writes a Markdown file under
// `conversations/chat-{ts}.md` in the chat's own project, with
// `autoSummary=false` and `ragEnabled='off'` — the conversation itself
// is already indexed for the session, so re-summarising / re-embedding
// the export would just duplicate work. The cortex editor additionally
// opens the resulting document as a new tab; the chat editor only
// shows a transient banner.

const { saveConversationAsDocument } = useConversationExport();
const exporting = ref(false);
const exportFeedback = ref<{ kind: 'success' | 'error'; message: string } | null>(null);
let exportFeedbackTimer: ReturnType<typeof setTimeout> | null = null;

/** Filtered list of turns that would actually contribute to the export.
 *  Mirrors {@code useConversationExport}'s role-filter so the button
 *  greys out when there is nothing exportable (empty session, only
 *  worker side-chatter, only SYSTEM messages). */
const exportableTurns = computed<ChatMessageDto[]>(() =>
  allMessages.value.filter((m) => {
    if (isWorkerMessage(m)) return false;
    if (isInterimNote(m.meta) || isWorkingLogEntry(m)) return false;
    const role = String(m.role);
    if (role !== 'USER' && role !== 'ASSISTANT') return false;
    return (m.content?.trim().length ?? 0) > 0;
  }),
);

const canExportConversation = computed(() => exportableTurns.value.length > 0);

async function onSaveConversation(): Promise<void> {
  if (exporting.value || !canExportConversation.value) return;
  if (!props.chatProjectId) return;
  exporting.value = true;
  exportFeedback.value = null;
  try {
    const doc = await saveConversationAsDocument({
      projectId: props.chatProjectId,
      sessionId: props.sessionId,
      turns: exportableTurns.value,
    });
    if (!doc) {
      exportFeedback.value = {
        kind: 'error',
        message: _('chat.export.saveFailed'),
      };
    } else {
      exportFeedback.value = {
        kind: 'success',
        message: _('chat.export.saveSucceeded', { path: doc.path }),
      };
      emit('conversation-exported', { documentId: doc.id, document: doc });
    }
  } catch (e) {
    exportFeedback.value = {
      kind: 'error',
      message: e instanceof Error ? e.message : _('chat.export.saveFailed'),
    };
  } finally {
    exporting.value = false;
    if (exportFeedbackTimer) clearTimeout(exportFeedbackTimer);
    exportFeedbackTimer = setTimeout(() => {
      exportFeedback.value = null;
      exportFeedbackTimer = null;
    }, 5000);
  }
}

onBeforeUnmount(() => {
  if (exportFeedbackTimer) {
    clearTimeout(exportFeedbackTimer);
    exportFeedbackTimer = null;
  }
});
</script>

<template>
  <div class="h-full min-h-0 flex flex-col" @vance-question-answers="onQuestionAnswers">
    <header class="px-6 py-3 border-b border-base-300 bg-base-100 flex items-center gap-3">
      <SessionHeader
        :session-id="sessionId"
        :can-save="canExportConversation"
        :exporting="exporting"
        @archived="emit('leave')"
        @deleted="emit('leave')"
        @save="onSaveConversation"
      />
      <span
        v-if="modeBadge"
        class="text-xs uppercase tracking-wide px-1.5 py-0.5 rounded bg-(--v-selection) text-(--v-accent-text)"
        :title="$t('chat.planMode.modeBadgeTooltip')"
      >
        {{ modeBadge }}
      </span>
    </header>

    <!-- Mediation banner — Eddie handed us over to a worker; the
         composer below sends straight to that worker's Arthur. -->
    <div
      v-if="mediation"
      class="px-6 py-2 border-b border-base-300 bg-(--v-selection) flex items-center gap-3 text-sm"
    >
      <VIcon name="link" class="text-(--v-accent-text)" />
      <span class="flex-1 min-w-0 truncate">
        {{ $t('chat.mediation.banner', { project: mediation.workerProjectName }) }}
      </span>
      <VButton variant="plain" size="sm" @click="emit('hub')">
        {{ $t('chat.mediation.backToHub') }}
      </VButton>
    </div>

    <!-- Chat theme scope root: the transcript scroll container. The
         session theme's CSS is scoped server-side to `.chat-theme`,
         and `data-mode` mirrors the resolved light/dark mode so a
         theme can address its own root (see ChatTheme.vue). -->
    <div
      ref="messageContainer"
      class="flex-1 min-h-0 overflow-y-auto px-6 py-4 chat-theme"
      :data-mode="resolvedUiTheme"
    >
      <!-- `data-print-root` is what Cmd+P prints: the conversation, all
           of it, without the shell around it. The print layer unwinds
           this container's scroll region so the whole history flows
           onto paper instead of the visible screenful — see
           `style/print.css`. Only set when this view owns the page
           (see the {@code printable} prop). -->
      <!-- Chat session theme frame: fetches the recipe's chat theme CSS
           and scopes it to the transcript. `default` when the
           session carries no theme — the server-side default is the
           normal state (rule-free bundle, visual no-op). -->
      <ChatTheme
        :theme-name="chatTheme ?? 'default'"
        :project-id="chatProjectId || null"
      >
      <div
        :data-print-root="printable ? '' : null"
        class="max-w-5xl mx-auto flex flex-col gap-3"
      >
        <VAlert
          v-if="exportFeedback"
          class="no-print"
          :variant="exportFeedback.kind"
        >{{ exportFeedback.message }}</VAlert>
        <div v-if="historyLoading" class="text-sm opacity-60">
          {{ $t('chat.historyLoading') }}
        </div>
        <VAlert v-else-if="historyError" variant="error">{{ historyError }}</VAlert>

        <!-- Ephemeral roster activity that arrived before any message
             — non-persistent, see planning/archive/multi-user-sessions.md §7.
             Subsequent join/leave/who events render inline after the
             message they followed, so the feed stays anchored to the
             chat flow instead of sliding down on every new bubble. -->
        <div
          v-for="evt in leadingActivityEvents"
          :key="evt.id"
          class="flex items-center gap-2 text-xs opacity-60 my-2"
        >
          <div class="flex-1 border-t border-base-300" />
          <span v-if="evt.kind === 'who'">
            <VIcon name="team" class="inline-block align-text-bottom" />
            <span class="ml-1">{{ _('chat.activity.whoHeader') }}</span>
            <span class="font-medium ml-1">{{ evt.displayName }}</span>
          </span>
          <span v-else-if="evt.kind === 'command'" class="font-mono">{{ evt.displayName }}</span>
          <span v-else>
            <VIcon name="team" class="inline-block align-text-bottom" />
            <span class="font-medium ml-1">{{ evt.displayName }}</span>
            <span class="ml-1">{{
              evt.kind === 'joined'
                ? _('chat.activity.joined')
                : _('chat.activity.left')
            }}</span>
          </span>
          <div class="flex-1 border-t border-base-300" />
        </div>

        <template v-for="(msg, idx) in allMessages" :key="msg.messageId">
          <MessageBubble
            :role="String(msg.role)"
            :content="msg.content"
            :thinking="msg.thinking"
            :created-at="msg.createdAt"
            :worker="isWorkerMessage(msg)"
            :meta="msg.meta"
            :questions-context="questionsContextFor(idx)"
            :sender-user-id="msg.senderUserId"
            :sender-display-name="msg.senderDisplayName"
            :current-user-id="currentUserId"
          />
          <div
            v-if="isQueued(msg.messageId)"
            class="flex items-center gap-1 text-xs opacity-60 -mt-1 mb-2 no-print"
          >
            <VIcon name="waiting" />
            <span>{{ _('chat.queuedBadge') }}</span>
          </div>
          <FollowUpGhost
            v-if="idx === followUpAnchorIndex && !visibleDraft"
            class="no-print"
            :suggestion="followUpSuggestion ?? null"
            @accept="onAcceptFollowUp"
          />
          <div
            v-for="evt in activityEventsAfter(msg.messageId)"
            :key="evt.id"
            class="flex items-center gap-2 text-xs opacity-60 my-2"
          >
            <div class="flex-1 border-t border-base-300" />
            <span v-if="evt.kind === 'who'">
              <VIcon name="team" class="inline-block align-text-bottom" />
              <span class="ml-1">{{ _('chat.activity.whoHeader') }}</span>
              <span class="font-medium ml-1">{{ evt.displayName }}</span>
            </span>
            <span v-else-if="evt.kind === 'command'" class="font-mono">{{ evt.displayName }}</span>
            <span v-else>
              <VIcon name="team" class="inline-block align-text-bottom" />
              <span class="font-medium ml-1">{{ evt.displayName }}</span>
              <span class="ml-1">{{
                evt.kind === 'joined'
                  ? _('chat.activity.joined')
                  : _('chat.activity.left')
              }}</span>
            </span>
            <div class="flex-1 border-t border-base-300" />
          </div>
        </template>

        <MessageBubble
          v-if="visibleDraft"
          :role="String(visibleDraft.role)"
          :content="visibleDraft.content"
          :thinking="visibleDraft.thinking"
          :streaming="true"
        />

        <MessageBubble
          v-for="draft in visibleWorkerDrafts"
          :key="`worker-draft-${draft.processName}`"
          :role="String(draft.role)"
          :content="draft.content"
          :worker="true"
          :process-name="draft.processName"
          :streaming="true"
        />
      </div>
      </ChatTheme>
    </div>

    <ChatActivityStrip
      :state="activityState"
      :suppressed="historyLoading"
    />

    <PlanModeIndicator
      :mode="chatProcessMode"
      :todos="chatTodos"
      :plan-meta="planMeta"
    />
  </div>
</template>
