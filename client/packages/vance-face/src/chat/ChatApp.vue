<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  WebSocketRequestError,
  getUsername,
  setActiveSessionId,
} from '@vance/shared';
import type {
  ChatMessageDto,
  DocumentDto,
  ProcessCommandRequest,
  ProcessCommandResponse,
  ProcessProgressNotification,
  SessionListRequest,
  SessionListResponse,
  SessionRosterData,
  SwitchToNotification,
} from '@vance/generated';
import { EngineCommandOutcome } from '@vance/generated';
import {
  bindSession,
  ensureBound as wsEnsureBound,
  ensureConnected as wsEnsureConnected,
  markBound,
  unbindNow,
  useWsConnection,
} from '@/ws/wsConnectionStore';
import {
  type Crumb,
  EditorShell,
  type FocusZone,
  VAlert,
  VButton,
} from '@components/index';
import PickerView from './PickerView.vue';
import ChatView from './ChatView.vue';
import ChatComposer from './ChatComposer.vue';
import type { QuestionAnswersDetail } from '@/kindViews/questionsAnswers';
import ChatRightPanel from './ChatRightPanel.vue';
import { navigateTo, pushUrl, replaceUrl } from '@/platform/navigate';
import { rememberProject } from '@/platform/lastProject';
import {
  useFollowUpSuggestion,
  type FollowUpConversationContext,
} from '@composables/useFollowUpSuggestion';
import { ChatClientToolService } from './chatClientToolService';
import { DesktopAgentToolService } from '@/platform/desktopAgentTools';
import { parseSkillCommand, sendSkillCommand } from './skillCommand';

const { t } = useI18n();

type Mode = 'connecting' | 'picker' | 'live' | 'occupied' | 'failed';

const mode = ref<Mode>('connecting');
const errorMessage = ref<string | null>(null);

// Tab-singleton WebSocket: store owns lifecycle, reconnect, and the
// active session binding. ChatApp only drives mode + session-picker UX
// on top of it.
const {
  socket,
  status: wsStatus,
  activeSessionId,
  bindConflict,
  chatTurnActiveOnResume,
} = useWsConnection();

// When the user dismisses the global "take over?" dialog (bindConflict
// clears without binding here), don't leave the view stuck on
// "Connecting…". /chat has a session picker — fall back to it so the
// user can pick another session or re-attempt. Binding here clears the
// conflict via activeSessionId instead, so we only redirect the decline.
watch(bindConflict, (now, prev) => {
  if (prev && now === null
      && activeSessionId.value !== prev
      && mode.value !== 'live') {
    mode.value = 'picker';
  }
});

/**
 * True while the store reports the underlying WebSocket is not in the
 * happy {@code 'connected'} state — i.e. reconnecting or down. Drives
 * the chip in the top-right ({@link connectionState}) and the
 * lazy-reconnect path for the composer. The actual user-facing
 * "Verbindung verloren" UX is rendered by {@code &lt;ReconnectOverlay&gt;}
 * which is mounted globally inside {@link EditorShell}.
 */
const socketDown = computed(
  () => wsStatus.value === 'reconnecting' || wsStatus.value === 'down',
);

/**
 * Banner / UI state shown while the WS is bound to a session Eddie
 * switched us to (spec §8.5). Cleared when we switch back to the hub
 * or pick a different session through the picker.
 */
interface MediationState {
  workerProjectName: string;
}
const mediation = ref<MediationState | null>(null);

/**
 * Single-level back-stack: the session id we were bound to before the
 * current switch-to. `null` means we're at the hub already.
 */
const previousSessionId = ref<string | null>(null);

const username = computed<string | null>(() => getUsername());

const connectionState = computed<'connected' | 'idle' | 'occupied' | undefined>(() => {
  // socketDown wins over live: the session is still bound and the
  // editor stays mounted, but the WS is gone until the next send. Spec
  // §6.4 maps "disconnect with reconnect pending" to the grey idle dot.
  if (mode.value === 'live' && socketDown.value) return 'idle';
  if (mode.value === 'live') return 'connected';
  if (mode.value === 'occupied') return 'occupied';
  if (mode.value === 'picker' || mode.value === 'connecting') return 'idle';
  return undefined;
});

const connectionTooltip = computed<string | undefined>(() => {
  if (mode.value === 'live' && socketDown.value) {
    return t('header.connection.reconnecting');
  }
  return undefined;
});

// ──────────────── Session-resolved state ────────────────
//
// Filled by {@link resolveSessionAndProcess} once a session has been
// bound. Composer + RightPanel + ChatView all read these; they hang
// off ChatApp instead of any specific child because the WS lookup
// crosses component boundaries.

const chatProcessName = ref<string | null>(null);
const chatProjectId = ref<string>('');
/**
 * Chat theme name of the bound session (the recipe's `webTheme`,
 * resolved server-side on session-list), or {@code null} when the
 * session carries none — the chat view then styles with the bundled
 * default theme. Fetched together with the project id in
 * {@link resolveSessionAndProcess}; see ChatTheme.vue.
 */
const chatTheme = ref<string | null>(null);
/**
 * Display name of the bound session, fetched together with the
 * project id in {@link resolveSessionAndProcess}. Empty when no
 * session is bound or the session-list lookup failed. Drives the
 * second breadcrumb segment in live mode.
 */
const sessionDisplayName = ref<string | null>(null);

// ──────────────── Picker project selection ────────────────
//
// The picker's currently-selected project lives here so the URL,
// breadcrumb, and PickerView all agree on a single source of truth.
// User clicks in the project list flow upward via {@code project-pick},
// trigger a pushState, and become navigable through the browser
// back/forward stack. Title is resolved by PickerView (only it has the
// project list) and reported via {@code project-resolved}.

const pickerProjectName = ref<string | null>(null);
/**
 * Display title of the currently relevant project — picker selection
 * in picker mode, the bound session's owning project in live mode.
 * Both PickerView and ChatView feed this via {@code project-resolved}.
 */
const currentProjectTitle = ref<string | null>(null);

function urlProjectName(): string | null {
  const id = new URLSearchParams(window.location.search).get('project');
  return id && id.length > 0 ? id : null;
}

function pushProjectToUrl(name: string | null, mode: 'push' | 'replace' = 'push'): void {
  const url = new URL(window.location.href);
  if (name) url.searchParams.set('project', name);
  else url.searchParams.delete('project');
  if (url.toString() === window.location.href) return;
  if (mode === 'push') {
    pushUrl(url.toString());
  } else {
    replaceUrl(url.toString());
  }
}

// Both project refs feed the tab's project memory, so whichever way the
// reader got here — picked in the list, deep-linked, or bound to a session
// that carries its own project — the next editor opens where they are.
// Blank is ignored by rememberProject: leaving picker mode nulls the picker
// selection, and that is not the reader leaving the project.
watch(pickerProjectName, (name) => rememberProject(name));
watch(chatProjectId, (name) => rememberProject(name));

function onPickerProjectPick(payload: { name: string; title: string }): void {
  pickerProjectName.value = payload.name;
  currentProjectTitle.value = payload.title;
  pushProjectToUrl(payload.name, 'push');
}

function onPickerProjectResolved(payload: { name: string; title: string }): void {
  if (payload.name === pickerProjectName.value) {
    currentProjectTitle.value = payload.title;
  }
}

function onChatViewProjectResolved(payload: { name: string; title: string }): void {
  if (payload.name === chatProjectId.value) {
    currentProjectTitle.value = payload.title;
  }
}

/**
 * Click handler for the project segment of the live-mode breadcrumb.
 * Unbinds the current session, transitions to picker mode with the
 * same project pre-selected, and rewrites the URL in one step (single
 * history entry rather than two).
 */
function goToPickerWithProject(projectName: string): void {
  if (!projectName) return;
  const url = new URL(window.location.href);
  url.searchParams.delete('sessionId');
  url.searchParams.set('project', projectName);
  if (url.toString() !== window.location.href) {
    pushUrl(url.toString());
  }
  pickerProjectName.value = projectName;
  // Land on the sessions list, not the project list — user just told
  // us they want to navigate this project's sessions.
  focusZone.value = 'main';
  void leaveLive();
}

const breadcrumbs = computed<Crumb[]>(() => {
  if (liveOk.value) {
    const projectText = currentProjectTitle.value || chatProjectId.value;
    const session = sessionDisplayName.value || t('chat.breadcrumb.unnamedSession');
    if (projectText && chatProjectId.value) {
      const projectId = chatProjectId.value;
      return [
        { text: projectText, onClick: () => goToPickerWithProject(projectId) },
        session,
      ];
    }
    return [session];
  }
  if (pickerMode.value && currentProjectTitle.value) {
    return [currentProjectTitle.value];
  }
  return [];
});

async function resolveSessionAndProcess(sessionId: string): Promise<void> {
  if (!socket.value) return;
  try {
    const resp = await socket.value.send<SessionListRequest, SessionListResponse>(
      'session-list', {});
    const summary = resp.sessions?.find((s) => s.sessionId === sessionId);
    chatProjectId.value = summary?.projectId ?? '';
    sessionDisplayName.value = summary?.displayName ?? null;
    // The recipe-driven chat theme (server-resolved name; the frame
    // maps null → default). A failed lookup is a styling no-op,
    // never an error state.
    chatTheme.value = summary?.chatTheme ?? null;
  } catch {
    chatProjectId.value = '';
    sessionDisplayName.value = null;
    chatTheme.value = null;
  }
  // The chat-process name is fixed by SessionChatBootstrapper to
  // CHAT_PROCESS_NAME = "chat" — exactly one per session.
  chatProcessName.value = 'chat';
}

// ──────────────── Progress events (right-panel feed) ────────────────

const PROGRESS_CAP = 50;
const progressEvents = ref<ProcessProgressNotification[]>([]);

/**
 * A turn the server told us about, rather than one we started.
 *
 * <p>The composer's own busy flag is its pending {@code process-steer}
 * promise, which a reconnect rejects — while the engine keeps working. This
 * carries the state across that gap: set from the {@code session-resume}
 * reply, cleared by the chat-process's own end-of-turn ping.
 */
const serverTurnActive = ref(false);

watch(chatTurnActiveOnResume, (active) => {
  serverTurnActive.value = active;
}, { immediate: true });

/** Tags that end a turn — normal finish, and the two ways it can be cut short. */
const TURN_CLOSING_TAGS = ['ENGINE_TURN_END', 'ENGINE_PAUSED', 'ENGINE_CLOSED'];

function recordProgress(data: ProcessProgressNotification): void {
  progressEvents.value.push(data);
  if (progressEvents.value.length > PROGRESS_CAP) {
    progressEvents.value.splice(0, progressEvents.value.length - PROGRESS_CAP);
  }
  // Scoped to the chat-process: a worker ending its turn says nothing about
  // whether the conversation is still busy (same rule as chatActivity).
  if (serverTurnActive.value
      && data.processName === chatProcessName.value
      && TURN_CLOSING_TAGS.includes(String(data.status?.tag ?? ''))) {
    serverTurnActive.value = false;
  }
}

// ──────────────── Focus model ────────────────

const focusZone = ref<FocusZone>('main');

// ──────────────── Child refs (for imperative cross-component calls) ────────────────

const chatViewRef = ref<InstanceType<typeof ChatView> | null>(null);
const composerRef = ref<InstanceType<typeof ChatComposer> | null>(null);
const rightPanelRef = ref<InstanceType<typeof ChatRightPanel> | null>(null);

// ──────────────── Client-tool attachment (chat-scoped) ────────────────
//
// The chat session is the one place a client tool is "always available":
// Cortex and the inbox register their tools only while their page is open,
// but the conversation is always alive and the reader always in front of it.
// One instance for the page lifetime, outliving session switches; attached to
// the WS only once the session is server-bound (registering on a bare socket
// earns a 403 "requires a bound session" — the same gate ChatSidePanel uses).
const clientToolService = new ChatClientToolService();
// Desktop agent tools: registers the client_file_* family when the
// Facelift desktop bridge exists AND the user released the tools for
// this account. In every other host this stays an inert no-op.
const desktopAgentTools = DesktopAgentToolService.create();
let attachedToolSocket: typeof socket.value = null;
watch(
  [socket, () => mode.value === 'live'],
  async ([next, live]) => {
    if (!live || !next) {
      if (attachedToolSocket) attachedToolSocket = null;
      return;
    }
    if (next === attachedToolSocket) return;
    const target = next;
    attachedToolSocket = target;
    try {
      await desktopAgentTools.refreshEnabled();
      await desktopAgentTools.attach(target);
      await clientToolService.attach(target);
    } catch (regError) {
      if (attachedToolSocket === target) attachedToolSocket = null;
      console.warn('[chat] Failed to register client tools', regError);
    }
  },
  { immediate: true },
);

// ──────────────── Cross-component event routing ────────────────

function onLocalEchoFromComposer(msg: ChatMessageDto): void {
  chatViewRef.value?.appendLocalEcho(msg);
}
function onRollbackEchoFromComposer(messageId: string): void {
  chatViewRef.value?.rollbackLocalEcho(messageId);
}
function onSpeakMessageFromView(text: string): void {
  composerRef.value?.speakMessage(text);
}
function onNoteActivityFromView(): void {
  composerRef.value?.noteTalkActivity();
}
function onHistoryLoadedFromView(): void {
  composerRef.value?.markSpeakerLive();
}
function onQuestionAnswersFromView(detail: QuestionAnswersDetail): void {
  void composerRef.value?.setTextAndSend(detail.content, { questionAnswers: detail.answers });
}

/**
 * Handles the {@code /who} slash-command from the composer.
 * Round-trips a {@code session-who} WS request and renders the
 * current participant list as an ephemeral activity line. See
 * planning/archive/multi-user-sessions.md §7.
 */
async function onWhoFromComposer(): Promise<void> {
  const sock = socket.value;
  if (!sock) return;
  try {
    const reply = await sock.send<unknown, SessionRosterData>('session-who', {});
    const names = (reply.participants ?? [])
      .map((p) => p.displayName?.trim() || p.userId)
      .filter((n): n is string => Boolean(n));
    chatViewRef.value?.pushWhoActivity(
      names.length > 0 ? names : [t('chat.activity.whoEmpty')],
    );
  } catch (e) {
    console.warn('[chat] /who lookup failed', e);
    chatViewRef.value?.pushWhoActivity([t('chat.activity.whoFailed')]);
  }
}

/**
 * Handles a {@code //verb [args]} engine command from the composer.
 * Round-trips a {@code process-command} WS request and renders the
 * outcome as an ephemeral activity line. See planning/archive/engine-commands.md §2.
 */
async function onEngineCommandFromComposer(line: string): Promise<void> {
  const sock = socket.value;
  if (!sock) return;
  const process = chatProcessName.value;
  if (!process) {
    chatViewRef.value?.pushCommandActivity(`${line} → no active process`);
    return;
  }
  const body = line.replace(/^\/\//, '').trim();
  if (!body) return;
  const sp = body.search(/\s/);
  const verb = sp < 0 ? body : body.slice(0, sp);
  const rest = sp < 0 ? '' : body.slice(sp + 1).trim();
  // v1 arg grammar: raw remainder rides as a single `text` param
  // (planning/archive/engine-commands.md §5).
  const params = rest ? { text: rest } : undefined;
  try {
    const reply = await sock.send<ProcessCommandRequest, ProcessCommandResponse>(
      'process-command',
      { processName: process, command: verb, params },
    );
    chatViewRef.value?.pushCommandActivity(renderEngineCommand(reply));
  } catch (e) {
    const msg = e instanceof Error ? e.message : String(e);
    chatViewRef.value?.pushCommandActivity(`// ${verb} → error: ${msg}`);
  }
}

function renderEngineCommand(r: ProcessCommandResponse): string {
  const label = `// ${r.command}`;
  const detail = r.message ? `: ${r.message}` : '';
  if (r.outcome === EngineCommandOutcome.OK) {
    let valueSuffix = '';
    if (r.value != null) {
      const v = typeof r.value === 'string' ? r.value : JSON.stringify(r.value);
      valueSuffix = `  ${v}`;
    }
    return `${label} → ok${detail}${valueSuffix}`;
  }
  if (r.outcome === EngineCommandOutcome.UNKNOWN) {
    return `${label} → unknown command${detail}`;
  }
  return `${label} → error${detail}`;
}

/**
 * Handles a {@code /skill …} (or {@code /skill-list} / {@code /skill-clear})
 * command from the composer. Parsing, round-trip and reply rendering live
 * in the shared {@code skillCommand.ts} — every composer host gets the same
 * behaviour; Cortex dropped this command for as long as it lived only here.
 */
async function onSkillCommandFromComposer(line: string): Promise<void> {
  const sock = socket.value;
  if (!sock) return;
  const process = chatProcessName.value;
  if (!process) {
    chatViewRef.value?.pushCommandActivity(`${line} → no active process`);
    return;
  }
  const reply = await sendSkillCommand(sock, process, parseSkillCommand(line), chatProjectId.value || undefined);
  chatViewRef.value?.pushCommandActivity(reply);
}
function onWizardDeepLinkFromView(detail: { name: string; prefill: Record<string, string> }): void {
  rightPanelRef.value?.openWizard(detail.name, detail.prefill);
}
function onPromptReadyFromRightPanel(prompt: string): void {
  composerRef.value?.setText(prompt);
}

// ──────────────── Follow-up ghost bubble ────────────────
//
// Reply-mode suggestion ({@code follow-up/{project}}) for the recent,
// speaker-aware main-chat transcript. Shown as a ghost bubble in
// {@link ChatView} whenever the composer is empty; Space/Tab/click in
// the composer accepts it into the input.

/** Mirrored from {@link ChatView}'s {@code follow-up-context-changed} emit. */
const followUpConversationContext = ref<FollowUpConversationContext | null>(null);
/** Mirrored from {@link ChatComposer}'s {@code text-changed} emit. */
const composerText = ref<string>('');
/** Mirrored from {@link ChatComposer}'s {@code focus-changed} emit.
 *  Gates the follow-up fetch — we only ask the LLM when the user is
 *  plausibly about to type. */
const composerFocused = ref<boolean>(false);

const followUpProjectId = computed<string | null>(() => chatProjectId.value || null);

/** Disable while the composer is sending — the suggestion would only
 *  cause UI noise during the send/stream window. */
const followUpEnabled = computed<boolean>(() => mode.value === 'live');

const {
  activeSuggestion: followUpSuggestion,
  acceptCurrent: acceptFollowUp,
} = useFollowUpSuggestion({
  conversationContext: followUpConversationContext,
  composerText,
  projectId: followUpProjectId,
  enabled: followUpEnabled,
  requestActive: composerFocused,
});

function onFollowUpContextChangedFromView(
  context: FollowUpConversationContext | null,
): void {
  followUpConversationContext.value = context;
}
function onComposerTextChanged(text: string): void {
  composerText.value = text;
}
function onComposerFocusChanged(focused: boolean): void {
  composerFocused.value = focused;
}
function onAcceptFollowUpFromView(): void {
  const suggestion = followUpSuggestion.value;
  if (!suggestion) return;
  composerRef.value?.setText(suggestion + ' ');
  acceptFollowUp();
}

/**
 * ChatView just persisted the conversation as a Markdown document.
 * /chat has no in-place editor surface, so we open the document
 * in a new browser tab via /documents — the user keeps their
 * chat session alive in the original tab and can move/rename the
 * export there. Cortex handles its own event by opening the document
 * as a tab inside the same window (see CortexChatPanel).
 */
function onConversationExportedFromView(payload: { documentId: string; document: DocumentDto }): void {
  const projectId = payload.document.projectId ?? chatProjectId.value;
  if (!projectId) return;
  const url = `/cortex?project=${encodeURIComponent(projectId)}`
    + `&doc=${encodeURIComponent(payload.documentId)}`;
  window.open(url, '_blank', 'noopener');
}
function onFollowUpAcceptedFromComposer(): void {
  acceptFollowUp();
}

// ──────────────── URL state ────────────────

function urlSessionId(): string | null {
  const params = new URLSearchParams(window.location.search);
  const id = params.get('sessionId');
  return id && id.length > 0 ? id : null;
}

function pushSessionIdToUrl(sessionId: string | null): void {
  const url = new URL(window.location.href);
  if (sessionId) url.searchParams.set('sessionId', sessionId);
  else url.searchParams.delete('sessionId');
  // pushState adds a new history entry — Browser-Back from chat goes
  // back to the picker. The check below guards against duplicate
  // entries when the URL didn't actually change (notably when this
  // is called via the popstate handler after the browser already
  // navigated).
  if (url.toString() !== window.location.href) {
    pushUrl(url.toString());
  }
}

// ──────────────── WS socket lifecycle ────────────────
//
// The tab-singleton WebSocket lives in {@code wsConnectionStore}.
// ChatApp drives session-binding through the store and lets the store
// handle connect + reconnect + auto-resume after socket loss. The
// &lt;ReconnectOverlay&gt; renders the user-facing "Verbindung verloren"
// state; ChatApp's {@code mode} only flips to {@code 'failed'} for
// session-level errors (404/403) or initial-handshake refusal.

async function openSocketForPicker(): Promise<boolean> {
  try {
    await wsEnsureConnected();
  } catch (e) {
    mode.value = 'failed';
    // e.message from WebSocketClosedError is hard-coded English (the
    // shared layer is platform-neutral). Use the localized string so
    // the banner doesn't mix languages with the buttons below.
    errorMessage.value = t('chat.failedToOpen');
    console.warn('[chat] openSocketForPicker failed:', e);
    return false;
  }
  // Picker mode has no session bound — drop any leftover binding so the
  // singleton socket lands in the same "no session" state a fresh tab
  // would be in. Reset session-scoped UI state.
  await unbindNow();
  progressEvents.value = [];
  chatProcessName.value = null;
  chatProjectId.value = '';
  chatTheme.value = null;
  return true;
}

// Re-subscribe to switch-to + progress on every socket swap (e.g. after
// an auto-reconnect by the store). The notification subscription has
// its own composable that does the same dance internally.
let switchToUnsubscribe: (() => void) | null = null;
let progressUnsubscribe: (() => void) | null = null;

watch(
  socket,
  (next) => {
    switchToUnsubscribe?.();
    switchToUnsubscribe = null;
    progressUnsubscribe?.();
    progressUnsubscribe = null;
    if (next) {
      switchToUnsubscribe = next.on<SwitchToNotification>(
        'switch-to', (data) => { void onSwitchTo(data); });
      progressUnsubscribe = next.on<ProcessProgressNotification>(
        'process-progress', recordProgress);
    }
  },
  { immediate: true },
);

/**
 * Composer-facing pre-send hook. Returns {@code true} once the
 * tab-singleton WebSocket is up <em>and</em> the session is
 * server-confirmed bound. Socket-up alone is not enough: after an
 * auto-reconnect the socket comes back before the {@code session-resume}
 * completes (or the resume failed and was swallowed), and a steer sent on
 * that unbound connection earns a 403 "requires a bound session". The
 * store's {@link wsEnsureBound} re-binds the desired session if needed.
 * Falsy result triggers the composer's "send failed" banner.
 */
async function ensureConnected(): Promise<boolean> {
  try {
    return await wsEnsureBound();
  } catch {
    return false;
  }
}

async function openAndBind(sessionId: string): Promise<boolean> {
  try {
    await wsEnsureConnected();
  } catch (e) {
    mode.value = 'failed';
    errorMessage.value = t('chat.failedToOpen');
    console.warn('[chat] openAndBind ensureConnected failed:', e);
    return false;
  }

  try {
    await bindSession(sessionId);
    setActiveSessionId(sessionId);
    pushSessionIdToUrl(sessionId);
    errorMessage.value = null;
    mode.value = 'live';
    await resolveSessionAndProcess(sessionId);
    return true;
  } catch (e) {
    if (e instanceof WebSocketRequestError) {
      if (e.errorCode === 409 && e.reason === 'session_bound_elsewhere') {
        // Same user, session live in another window — the global
        // SessionTakeoverDialog owns this UX (the store flagged
        // bindConflict). Stay in 'connecting' rather than showing the
        // "occupied by another user" copy, which is for the private-
        // session-held-by-someone-else case.
        return false;
      }
      switch (e.errorCode) {
        case 409:
          mode.value = 'occupied';
          errorMessage.value = t('chat.sessionOccupiedBy', { id: sessionId });
          return false;
        case 404:
          setActiveSessionId(null);
          pushSessionIdToUrl(null);
          mode.value = 'picker';
          errorMessage.value = t('chat.sessionNotFound', { id: sessionId });
          return false;
        case 403:
          mode.value = 'failed';
          errorMessage.value = t('chat.sessionForbidden', { id: sessionId });
          return false;
      }
    }
    mode.value = 'failed';
    errorMessage.value = t('chat.failedToResume');
    console.warn('[chat] openAndBind session-resume failed:', e);
    return false;
  }
}

async function onSwitchTo(data: SwitchToNotification): Promise<void> {
  const target = data.targetSessionId;
  if (!target) return;
  const fromSessionId = activeSessionId.value;
  const ok = await openAndBind(target);
  if (!ok) return;
  previousSessionId.value = fromSessionId;
  mediation.value = {
    workerProjectName: data.targetProjectId || data.targetProcessName || target,
  };
}

async function backToHub(): Promise<void> {
  const target = previousSessionId.value;
  if (!target) return;
  const ok = await openAndBind(target);
  if (!ok) return;
  previousSessionId.value = null;
  mediation.value = null;
}

async function onSessionPicked(sessionId: string): Promise<void> {
  errorMessage.value = null;
  await openAndBind(sessionId);
}

async function onSessionBootstrapped(sessionId: string): Promise<void> {
  errorMessage.value = null;
  // session-bootstrap creates + binds in one roundtrip; sync the store's
  // view of "what's bound" without sending another session-resume.
  markBound(sessionId);
  pushSessionIdToUrl(sessionId);
  mode.value = 'live';
  await resolveSessionAndProcess(sessionId);
}

async function leaveLive(): Promise<void> {
  // Drop the session binding immediately — the user explicitly wants
  // out of this conversation. {@link openSocketForPicker} below also
  // resets session-scoped UI state (chatProjectId, chatProcessName,
  // progressEvents).
  await unbindNow();
  pushSessionIdToUrl(null);
  sessionDisplayName.value = null;
  mediation.value = null;
  previousSessionId.value = null;
  const ok = await openSocketForPicker();
  if (!ok) return; // mode flipped to 'failed' inside openSocketForPicker
  mode.value = 'picker';
}

function backToPicker(): void {
  errorMessage.value = null;
  pushSessionIdToUrl(null);
  mode.value = 'picker';
}

/**
 * Retry-banner entry-point. Mirrors {@code onMounted}: if there's an
 * active or URL-hinted session, bind to it; otherwise re-open the
 * picker socket. Needed because the initial handshake can fail before
 * any session is bound — without this, the failed banner would only
 * show "Back to picker" (which can't render without a socket).
 */
async function retryConnect(): Promise<void> {
  errorMessage.value = null;
  const target = activeSessionId.value ?? urlSessionId();
  if (target) {
    await openAndBind(target);
  } else {
    const ok = await openSocketForPicker();
    if (ok) mode.value = 'picker';
  }
}

/**
 * Browser back/forward routes through here. Reads the current URL
 * and either binds to the new session id, or — if the URL no longer
 * carries a sessionId — drops back to the picker. We deliberately
 * compare against {@link activeSessionId} so popstate events that
 * land on the same URL (e.g. a programmatic replaceState elsewhere)
 * become no-ops. The {@code ?project=} parameter steers the picker's
 * project selection along the same axis.
 */
async function onPopstate(): Promise<void> {
  const id = urlSessionId();
  if (id) {
    if (id !== activeSessionId.value) {
      await openAndBind(id);
    }
  } else if (mode.value === 'live') {
    await leaveLive();
  }
  // Project changes are independent of session — both can shift in
  // a single popstate when the user navigates directly across
  // different URLs. Sync the picker selection too.
  const project = urlProjectName();
  if (project !== pickerProjectName.value) {
    pickerProjectName.value = project;
    if (!project) currentProjectTitle.value = null;
  }
}

onMounted(async () => {
  // Only URL-hint triggers auto-bind. Stale localStorage sessionId is
  // intentionally ignored — opening /chat with no params lands
  // in the picker so the user explicitly picks a session.
  const hinted = urlSessionId();
  // Project from URL is seeded before mount completes so PickerView
  // sees it via the v-model prop on its first render.
  pickerProjectName.value = urlProjectName();
  if (hinted) {
    await openAndBind(hinted);
  } else {
    const ok = await openSocketForPicker();
    if (ok) mode.value = 'picker';
  }
  window.addEventListener('popstate', onPopstate);
});

onBeforeUnmount(() => {
  window.removeEventListener('popstate', onPopstate);
  switchToUnsubscribe?.();
  progressUnsubscribe?.();
  clientToolService.detach();
  desktopAgentTools.detach();
  // Don't close the singleton socket — the store owns it and may share
  // it across HMR / future-SPA navigations. Just let the session go.
  void unbindNow();
});

// Mode-driven cleanup: when we leave live mode (back to picker / failed),
// the composer is unmounted, but if a user is staring at the picker with
// stale chatProcessName around the watch is harmless. Tracked here for
// clarity rather than as a side-effect of leaveLive alone.
watch(mode, (next) => {
  if (next !== 'live') {
    progressEvents.value = [];
  }
});

const liveOk = computed<boolean>(() =>
  mode.value === 'live' && socket.value !== null && activeSessionId.value !== null);

const pickerMode = computed<boolean>(() =>
  mode.value === 'picker' && socket.value !== null);

/**
 * Title-click in the topbar — same affordance, different action per
 * mode. In picker mode it focuses the project-list sidebar; in live
 * mode it leaves the session back to the picker (which is why the
 * old "← Sessions" button inside ChatView's header is gone).
 */
function onTitleClick(): void {
  if (pickerMode.value) {
    focusZone.value = 'sidebar';
  } else if (liveOk.value) {
    void leaveLive();
  }
}

/**
 * Switch from the plain chat view to the Cortex view for this session.
 * Cortex picks up the same sessionId from the URL and restores its own
 * state (open tabs, chat-bound document) from the chat session record.
 *
 * <p>Implemented as a hard navigation rather than an SPA route because
 * the two views live in separate Vite entries (/chat, /cortex);
 * the user's reverse path is the {@code ← Chat} button in Cortex.
 */
function openInCortex(): void {
  const id = activeSessionId.value;
  if (!id) return;
  navigateTo(`/cortex?sessionId=${encodeURIComponent(id)}`);
}
</script>

<template>
  <EditorShell
    v-model:focus-zone="focusZone"
    :title="$t('chat.pageTitle')"
    :breadcrumbs="breadcrumbs"
    :connection-state="connectionState"
    :connection-tooltip="connectionTooltip"
    :full-height="true"
    focus-model="auto"
    :show-sidebar="pickerMode"
    :show-right-panel="liveOk"
    :show-footer="liveOk"
    :title-clickable="pickerMode || liveOk"
    @title-click="onTitleClick"
  >
    <!-- Topbar action: jump from the plain chat view into Cortex for
         the current session. Hidden in picker mode where there's no
         session to anchor Cortex to. The session's projectId is the
         one Cortex will scope its file tree to.

         Also hidden on phone-class viewports — Cortex's three-zone
         layout (file tree + editor + chat) is unusable below ~768px,
         so we don't tempt the user into a broken view. iPad portrait
         (768px) is the smallest size where Cortex still works. -->
    <template v-if="liveOk" #topbar-extra>
      <VButton
        size="sm"
        variant="plain"
        icon="open-in-app"
        class="hidden md:inline-flex"
        @click="openInCortex"
      >
        {{ $t('chat.openCortex') }}
      </VButton>
    </template>

    <!-- Sidebar slot — picker mode only. PickerView teleports its
         project-list aside into the target div below so the project
         nav lives in the EditorShell sidebar zone (proper focus +
         reclaim handle) rather than as a private sub-aside in main. -->
    <template #sidebar>
      <div
        v-if="pickerMode"
        id="vance-picker-projects-target"
        class="h-full"
      />
    </template>
    <div class="h-full min-h-0 flex flex-col">
      <div v-if="errorMessage" class="px-6 pt-4">
        <VAlert :variant="mode === 'occupied' ? 'warning' : 'error'">
          {{ errorMessage }}
          <template v-if="mode === 'occupied'">
            <div class="mt-2 flex gap-2">
              <VButton variant="secondary" @click="backToPicker">
                {{ $t('chat.pickAnotherSession') }}
              </VButton>
              <VButton variant="plain" @click="openAndBind(activeSessionId ?? '')">
                {{ $t('chat.tryAgain') }}
              </VButton>
            </div>
          </template>
          <template v-else-if="mode === 'failed'">
            <div class="mt-2 flex gap-2">
              <!-- "Back to picker" only makes sense once we've bound to
                   a session — before that, there's nothing to go back to
                   and the picker can't render without a socket anyway. -->
              <VButton
                v-if="activeSessionId"
                variant="secondary"
                @click="backToPicker"
              >
                {{ $t('chat.backToPicker') }}
              </VButton>
              <VButton variant="plain" @click="retryConnect">
                {{ $t('chat.tryAgain') }}
              </VButton>
            </div>
          </template>
        </VAlert>
      </div>

      <div class="flex-1 min-h-0">
        <PickerView
          v-if="mode === 'picker' && socket"
          v-model:selected-project="pickerProjectName"
          :socket="socket"
          :username="username"
          @session-picked="onSessionPicked"
          @session-bootstrapped="onSessionBootstrapped"
          @focus-main="focusZone = 'main'"
          @project-pick="onPickerProjectPick"
          @project-resolved="onPickerProjectResolved"
        />

        <ChatView
          v-else-if="liveOk"
          ref="chatViewRef"
          :key="activeSessionId ?? ''"
          :socket="socket!"
          :session-id="activeSessionId!"
          :mediation="mediation"
          :chat-process-name="chatProcessName"
          :chat-project-id="chatProjectId"
          :chat-theme="chatTheme"
          :follow-up-suggestion="followUpSuggestion"
          printable
          @leave="leaveLive"
          @hub="backToHub"
          @speak-message="onSpeakMessageFromView"
          @note-activity="onNoteActivityFromView"
          @history-loaded="onHistoryLoadedFromView"
          @question-answers="onQuestionAnswersFromView"
          @wizard-deep-link="onWizardDeepLinkFromView"
          @project-resolved="onChatViewProjectResolved"
          @follow-up-context-changed="onFollowUpContextChangedFromView"
          @accept-follow-up="onAcceptFollowUpFromView"
          @conversation-exported="onConversationExportedFromView"
        />

        <div v-else-if="mode === 'connecting'" class="p-6 text-sm opacity-60">
          {{ $t('chat.connecting') }}
        </div>
      </div>
    </div>

    <!-- Slots are registered unconditionally so EditorShell's
         {@code hasRightCell} / {@code hasFooterSlot} computeds pick
         them up reactively. The inner v-if hides the actual components
         in picker/connecting/failed modes — picker briefly shows two
         empty rails until the user picks a session. -->
    <template #right-panel>
      <ChatRightPanel
        v-if="liveOk"
        ref="rightPanelRef"
        :socket="socket!"
        :events="progressEvents"
        :project-id="chatProjectId || undefined"
        :session-key="chatProcessName ?? undefined"
        :session-id="activeSessionId ?? undefined"
        @prompt-ready="onPromptReadyFromRightPanel"
      />
    </template>

    <template #footer>
      <ChatComposer
        v-if="liveOk"
        ref="composerRef"
        :key="activeSessionId ?? ''"
        :socket="socket!"
        :chat-process-name="chatProcessName"
        :chat-project-id="chatProjectId"
        :mediation="mediation"
        :follow-up-suggestion="followUpSuggestion"
        :ensure-connected="ensureConnected"
        :draft-key="activeSessionId ?? undefined"
        :turn-active="serverTurnActive"
        @hub="backToHub"
        @paused="serverTurnActive = false"
        @who="onWhoFromComposer"
        @engine-command="onEngineCommandFromComposer"
        @skill-command="onSkillCommandFromComposer"
        @local-echo="onLocalEchoFromComposer"
        @rollback-echo="onRollbackEchoFromComposer"
        @text-changed="onComposerTextChanged"
        @follow-up-accepted="onFollowUpAcceptedFromComposer"
        @focus-changed="onComposerFocusChanged"
      />
    </template>
  </EditorShell>
</template>
