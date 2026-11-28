<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  type BrainWsApi,
  WebSocketClosedError,
  WebSocketRequestError,
  markdownToSpeech,
  MIN_RATE,
  MAX_RATE,
  MIN_VOLUME,
  MAX_VOLUME,
} from '@vance/shared';
import {
  buildUtterance,
  isSpeechSynthesisSupported,
} from '../platform/speechWeb';
import {
  getSpeakerEnabled,
  getSpeechRate,
  getSpeechVolume,
  getTalkCommands,
  resolveSpeechLanguage,
  saveSpeakerEnabled,
  type TalkCommandAction,
  type TalkCommandConfig,
} from '../platform/speechSettings';
import type {
  ActiveInboxContext,
  AttachmentRef,
  BoundDocSelection,
  ChatMessageDto,
  ChatModelStateDto,
  ChatRole,
  ProcessCommandRequest,
  ProcessCommandResponse,
  ProcessPauseRequest,
  ProcessSteerRequest,
  ProcessSteerResponse,
  QuestionSetAnswerDto,
} from '@vance/generated';
import {
  uploadChatboxAttachments,
  ChatboxUploadError,
} from '@composables/useChatboxUpload';
import { VAlert, VDropdown, VIcon, VRange, VTextarea, VIconButton } from '@components/index';
import { OPTIMISTIC_PREFIX } from './optimisticEcho';
import { matchTalkCommand, stripCommandTail } from './talkCommands';
import { caretInFirstLine, pushHistoryEntry } from './composerHistory';
import ModelPickerDialog from './ModelPickerDialog.vue';
import { shortModelName } from './modelPicker';

/**
 * Mirrors {@code ChatApp.MediationState}. Non-null while the bound
 * session is one Eddie switched us into. Lets {@link send} intercept
 * the {@code /hub} slash command so it bounces back to Eddie instead
 * of being forwarded to the mediated worker.
 */
interface MediationState {
  workerProjectName: string;
}

const props = defineProps<{
  socket: BrainWsApi;
  /** Resolved chat-process name — needed to address `process-steer`. */
  chatProcessName: string | null;
  /** Project that owns this chat session — needed for attachment uploads. */
  chatProjectId: string;
  /** Active mediation state, or null when bound to the hub directly. */
  mediation?: MediationState | null;
  /** Current follow-up suggestion (reply mode). When set AND the
   *  composer is empty, pressing Space accepts the suggestion (writes
   *  it into the input plus a trailing space, shell-autosuggestion
   *  style) instead of inserting the space. */
  followUpSuggestion?: string | null;
  /** Force the narrow-viewport tools layout (burger `⋯` toggle + popup)
   *  regardless of viewport width. Used by hosts that embed the composer
   *  in a fixed-width container (e.g. Cortex's right panel) where the
   *  `max-width: 1024px` media-query gate doesn't fire even though the
   *  composer itself has too little room. */
  compactTools?: boolean;
  /** Host-provided "current file" hint. When set, the attachment
   *  picker becomes a dropdown that offers attaching this existing
   *  document by id (no upload — it's already in the project) in
   *  addition to the regular from-computer file pick. Drives the
   *  Cortex chat panel's "attach active tab" affordance. */
  currentFileSource?: ComposerCurrentFileSource | null;
  /** Lazy-reconnect hook. When set, the composer calls this before
   *  each WS send if {@code socket.closed()} so the parent can swap in
   *  a fresh socket transparently (typical: server-side idle close).
   *  Returns {@code true} when the socket is ready, {@code false} when
   *  the reconnect failed — in which case the parent has already
   *  switched to its failure UI and the send is aborted. */
  ensureConnected?: () => Promise<boolean>;
  /** Stable per-chat identifier used to persist the in-progress
   *  composer draft to {@code sessionStorage}, so the user's typed
   *  text survives a WS reconnect (the parent destroys the composer
   *  via {@code v-if="liveOk"} when the socket drops — e.g. after the
   *  laptop wakes from sleep). When unset, draft persistence is off. */
  draftKey?: string | null;
  /** Per-message "bound file" hint. Cortex sets this to the document
   *  currently bound to the chat (the `bind file` affordance) so the
   *  brain inlines it into this turn — the agent sees the file the user
   *  is working on. Per-turn, not persisted. /chat leaves it unset. */
  boundDocumentId?: string | null;
  /** Per-message character range the user has selected inside the
   *  bound document at send time. Only the range travels — the model
   *  reads the selected text on demand via {@code doc_get_selection}.
   *  Cortex sets this when the selection lives inside the bound doc;
   *  /chat leaves it unset. */
  boundDocSelection?: BoundDocSelection | null;
  /**
   * Which inbox thread (and picked contribution) the reader has open beside this
   * chat. Ids only; the agent reads the thread with `thread_get`. Set by the
   * inbox page — every other host leaves it unset.
   */
  activeInbox?: ActiveInboxContext | null;
  /**
   * A turn the host knows is running that this composer did not start —
   * set after a reconnect landed in the middle of one (see the
   * {@code session-resume} reply). Folded into the same busy state as a
   * local send, so the spinner and the stop button behave identically
   * whether the turn is ours or inherited. The host clears it on the
   * chat-process's end-of-turn ping.
   */
  turnActive?: boolean;
}>();

/**
 * Reference to an already-existing document in the chat's project that
 * the host wants to surface as a one-click attachment. {@code label}
 * is whatever the host wants displayed (typically the file path).
 */
export interface ComposerCurrentFileSource {
  documentId: string;
  label: string;
}

/**
 * One pending attachment that is already a server-side document — no
 * upload step needed. Distinct from {@link selectedFiles} (browser
 * {@code File} objects that need a multipart POST first).
 */
interface AttachedDoc {
  documentId: string;
  label: string;
}

const emit = defineEmits<{
  /** Slash-command interception: user typed `/hub`. Parent closes the
   *  worker socket and reopens against the hub. */
  (e: 'hub'): void;
  /** User typed {@code /who} — parent triggers the session-who lookup. */
  (e: 'who'): void;
  /** User typed {@code //verb [args]} — a direct engine command. Parent
   *  round-trips a {@code process-command} WS request and renders the
   *  outcome as an ephemeral activity line. See
   *  planning/archive/engine-commands.md §2. */
  (e: 'engine-command', line: string): void;
  /** User typed {@code /skill …} (or {@code /skill-list} / {@code /skill-clear})
   *  — skill activate/clear/list. Parent round-trips a {@code process-skill}
   *  WS request and renders the outcome. Mirrors the foot slash commands. */
  (e: 'skill-command', line: string): void;
  /** Optimistic local echo — composer pushed a temp user bubble. Parent
   *  appends to its live messages and will dedup later when the
   *  canonical server frame arrives (matched by id-prefix + role + content). */
  (e: 'local-echo', message: ChatMessageDto): void;
  /** Rollback a previously-emitted local echo because the server
   *  refused the steer. Parent removes the entry matching this id. */
  (e: 'rollback-echo', messageId: string): void;
  /** Composer text changed — parent uses this to drive the follow-up
   *  suggestion's empty-input gate. */
  (e: 'text-changed', text: string): void;
  /** User pressed Space against an active follow-up suggestion. Parent
   *  marks the suggestion as accepted so it doesn't re-appear when the
   *  composer goes empty again on the same assistant message. */
  (e: 'follow-up-accepted'): void;
  /** Composer focus state changed — parent uses this to gate the
   *  follow-up REST call (only fire when the user is plausibly about
   *  to type). */
  (e: 'focus-changed', focused: boolean): void;
  /** User hit the stop button. Lets the host drop a {@code turnActive} it
   *  set from a resume — the composer cannot clear a prop it does not own. */
  (e: 'paused'): void;
}>();

const { t } = useI18n();

// ──────────────── Composer state ────────────────

// Draft persistence. The composer lives behind a {@code v-if} on the
// WS-liveness flag, so a reconnect (laptop sleep/wake, idle close)
// destroys and recreates it — without persistence the user's typed
// text is gone. We mirror {@link composerText} into sessionStorage
// under a per-chat key so the same chat in the same tab restores it,
// and a different chat (or a fresh tab) gets a clean slate.
const DRAFT_STORAGE_PREFIX = 'vance.chat.composerDraft:';

function draftStorageKey(): string | null {
  return props.draftKey ? `${DRAFT_STORAGE_PREFIX}${props.draftKey}` : null;
}

function readDraft(): string {
  const key = draftStorageKey();
  if (!key) return '';
  try {
    return window.sessionStorage.getItem(key) ?? '';
  } catch {
    return '';
  }
}

function writeDraft(value: string): void {
  const key = draftStorageKey();
  if (!key) return;
  try {
    if (value) window.sessionStorage.setItem(key, value);
    else window.sessionStorage.removeItem(key);
  } catch { /* quota / disabled — silently skip */ }
}

// ──────────────── Input history (ArrowUp overlay) ────────────────
//
// Terminal-style: ArrowUp with the caret in the first composer line opens
// an overlay above the input listing what this user has sent in this chat,
// newest at the bottom. Plain Enter inserts the selected entry into the
// prompt (no send — the user may still edit), ESC / ArrowDown past the
// newest entry / any other key / an outside click closes it. Entries hold
// the user's raw text, captured before auto-AI rewriting — the history is
// what was typed, not what went onto the wire.

const HISTORY_STORAGE_PREFIX = 'vance.chat.composerHistory:';

function historyStorageKey(): string | null {
  return props.draftKey ? `${HISTORY_STORAGE_PREFIX}${props.draftKey}` : null;
}

/** Persisted per chat via localStorage (a history should outlive reloads, so
 * sessionStorage is too short-lived). Without a {@code draftKey} the history
 * stays in-memory only — the host opted out of persistence entirely. */
function readHistory(): string[] {
  const key = historyStorageKey();
  if (!key) return [];
  try {
    const raw = window.localStorage.getItem(key);
    if (!raw) return [];
    const parsed: unknown = JSON.parse(raw);
    if (!Array.isArray(parsed)) return [];
    return parsed.filter((e): e is string => typeof e === 'string');
  } catch {
    return [];
  }
}

function writeHistory(entries: string[]): void {
  const key = historyStorageKey();
  if (!key) return;
  try {
    window.localStorage.setItem(key, JSON.stringify(entries));
  } catch { /* quota / disabled — silently skip */ }
}

function recordHistoryEntry(text: string): void {
  historyEntries.value = pushHistoryEntry(historyEntries.value, text);
  writeHistory(historyEntries.value);
}

const historyEntries = ref<string[]>(readHistory());
const historyOpen = ref(false);
/** Selected overlay entry — index into {@link historyEntries} (0 = oldest). */
const historyIndex = ref(0);
const historyListRef = ref<HTMLElement | null>(null);
const composerFieldRef = ref<InstanceType<typeof VTextarea> | null>(null);

function composerTextarea(): HTMLTextAreaElement | null {
  return composerFieldRef.value?.fieldRef ?? null;
}

function openHistory(): void {
  if (historyEntries.value.length === 0) return;
  historyOpen.value = true;
  historyIndex.value = historyEntries.value.length - 1;
  scrollHistorySelectionIntoView();
}

function closeHistory(): void {
  historyOpen.value = false;
}

function moveHistorySelection(delta: number): void {
  const next = historyIndex.value + delta;
  if (next < 0 || next >= historyEntries.value.length) return;
  historyIndex.value = next;
  scrollHistorySelectionIntoView();
}

/** Replace the prompt with the picked entry and place the caret at its end. */
function acceptHistoryEntry(index: number): void {
  const entry = historyEntries.value[index];
  if (entry === undefined) return;
  composerText.value = entry;
  closeHistory();
  void nextTick(() => {
    const el = composerTextarea();
    if (!el) return;
    el.focus();
    el.setSelectionRange(el.value.length, el.value.length);
  });
}

/** Keep the selected entry in view — it can sit outside the overlay's
 * scroll window after opening or a jump; {@code block: 'nearest'} scrolls
 * the minimum needed. Runs after the DOM (re-)rendered the selection. */
function scrollHistorySelectionIntoView(): void {
  void nextTick(() => {
    historyListRef.value
      ?.querySelector<HTMLElement>('[data-history-selected="true"]')
      ?.scrollIntoView({ block: 'nearest' });
  });
}

/** Any pointerdown outside the overlay list closes it — clicking elsewhere
 * in the composer (e.g. the send button) proceeds with its normal action. */
function onHistoryGlobalPointerDown(event: PointerEvent): void {
  const list = historyListRef.value;
  if (list && event.target instanceof Node && !list.contains(event.target)) {
    closeHistory();
  }
}

watch(historyOpen, (open) => {
  if (open) document.addEventListener('pointerdown', onHistoryGlobalPointerDown, true);
  else document.removeEventListener('pointerdown', onHistoryGlobalPointerDown, true);
});

const composerText = ref(readDraft());
/**
 * A send this composer started and is still awaiting the {@code
 * process-steer} reply for. Distinct from {@link sending}: an inherited
 * turn (host-set {@code turnActive}) is equally busy but has no promise of
 * ours to settle, and clearing one must not clear the other.
 */
const localSend = ref(false);
/** Busy either way — ours or the host's. Everything user-facing reads this. */
const sending = computed(() => localSend.value || props.turnActive === true);
/**
 * The only state that may keep the user from hitting send: a send this
 * composer started (or an upload). A running engine turn does NOT block —
 * the persist-bound steer ack queues the message and the engine picks it
 * up at its next loop boundary (planning/archive/active-message-queue.md §2).
 */
const sendBlocked = computed(() => localSend.value || uploading.value);
const uploading = ref(false);
const sendError = ref<string | null>(null);

/**
 * Auto-AI mode — when on, every send prepends {@code @ai } to the
 * message so the agent reacts to every turn from this tab (typical
 * "pilot" role in a multi-user session). Starting a message with
 * {@code @no } escapes the prepend for that single turn. Toggle via
 * the {@code /aa} slash command. State is per-tab in-memory; a
 * reload resets it to off. See planning/archive/multi-user-sessions.md §6.
 */
const autoAiOn = ref(false);

function handleAutoAiCmd(arg: string | null): void {
  if (arg === 'status' || arg === null && false /* /aa toggles */) {
    // Will fall through to status display below.
  }
  if (arg === 'on') autoAiOn.value = true;
  else if (arg === 'off') autoAiOn.value = false;
  else if (arg === null) autoAiOn.value = !autoAiOn.value;
  // 'status' is read-only — no state change, just feedback.
  const label = autoAiOn.value
    ? t('chat.autoAi.statusOn')
    : t('chat.autoAi.statusOff');
  sendError.value = label;
  if (autoAiFeedbackTimer) clearTimeout(autoAiFeedbackTimer);
  autoAiFeedbackTimer = setTimeout(() => {
    if (sendError.value === label) sendError.value = null;
    autoAiFeedbackTimer = null;
  }, 2500);
}

let autoAiFeedbackTimer: ReturnType<typeof setTimeout> | null = null;

/**
 * Returns the effective text that goes onto the wire. Encodes the
 * auto-AI rules:
 * <ul>
 *   <li>Leading {@code @no} (space-terminated, case-insensitive) is
 *       stripped — the user wants this turn to NOT wake the agent,
 *       overrides auto-prepend.</li>
 *   <li>If auto is on and the result does not already start with a
 *       {@code @<word>} mention, {@code @ai } is prepended.</li>
 * </ul>
 */
function applyAutoAi(text: string): string {
  const noPrefix = /^@no(?:\s+|$)/i;
  if (noPrefix.test(text)) {
    return text.replace(noPrefix, '').trim();
  }
  if (!autoAiOn.value) return text;
  // Already addressed manually — leave as-is.
  if (/^@\w/.test(text)) return text;
  return text.length === 0 ? '@ai' : `@ai ${text}`;
}

// Mirror composer text upward so the parent can drive the follow-up
// ghost-bubble visibility (only shown while the composer is empty),
// and into sessionStorage so a WS reconnect doesn't lose the draft.
watch(composerText, (next) => {
  emit('text-changed', next);
  writeDraft(next);
}, { immediate: true });

const selectedFiles = ref<File[]>([]);
const selectedDocs = ref<AttachedDoc[]>([]);
const dragActive = ref(false);

function attachCurrentFile(): void {
  const src = props.currentFileSource;
  if (!src) return;
  // Same doc shouldn't appear twice in the same turn — silently
  // dedupe so a double-click on the menu item is harmless.
  if (selectedDocs.value.some((d) => d.documentId === src.documentId)) return;
  selectedDocs.value = [...selectedDocs.value, { ...src }];
}

function removeAttachedDoc(idx: number): void {
  const next = selectedDocs.value.slice();
  next.splice(idx, 1);
  selectedDocs.value = next;
}

/**
 * Collapse the DaisyUI attachment-picker dropdown by blurring the
 * currently-focused element. Daisy's CSS-only dropdown stays open as
 * long as the trigger or any child holds focus.
 */
function closeAttachmentMenu(): void {
  const ae = document.activeElement;
  if (ae && ae instanceof HTMLElement) ae.blur();
}

/**
 * Composer mode: single-line (Enter sends, Shift+Enter hard break) stays
 * exactly one row tall; multi-line (Ctrl/Cmd+Enter sends, Enter breaks)
 * auto-grows with the text up to a cap and scrolls beyond it. Toggled by
 * the ¶ button pinned next to the send button in the card's toolbar row.
 */
const multiline = ref(false);

/**
 * Model + reasoning picker (planning/archive/model-picker.md §5). The state feeds
 * the button's tooltip; it is read once per chat process via `//model get`
 * (off the lane, so it answers while a turn runs) and replaced by what the
 * dialog reports after an apply.
 */
const modelPickerOpen = ref(false);
const modelState = ref<ChatModelStateDto | null>(null);
const modelButtonLabel = computed(() => {
  const s = modelState.value;
  if (!s) return t('chat.modelPicker.button');
  return t('chat.modelPicker.buttonState', { model: shortModelName(s.model), level: s.thinking });
});
watch(
  () => props.chatProcessName,
  async (name) => {
    modelState.value = null;
    if (!name) return;
    try {
      const reply = await props.socket.send<ProcessCommandRequest, ProcessCommandResponse>('process-command', {
        processName: name,
        command: 'model',
        params: { text: 'get' },
      });
      if (name === props.chatProcessName && reply.value) {
        modelState.value = reply.value as ChatModelStateDto;
      }
    } catch {
      // Tooltip falls back to the plain label; the dialog reports errors itself.
    }
  },
  { immediate: true },
);
const composerPlaceholder = computed(() => {
  if (autoAiOn.value) return t('chat.autoAi.placeholder');
  return multiline.value
    ? t('chat.composerPlaceholderMulti')
    : t('chat.composerPlaceholderSingle');
});

/**
 * Narrow-viewport composer toolbar — the multiline toggle, speech
 * cluster, and file-picker collapse into a single {@code ⋯} menu
 * button on phones. Toggled open by tapping the button; closed again
 * by re-tapping it.
 */
const composerToolsOpen = ref<boolean>(false);

/** Sequence for optimistic temp message ids — never collides with server ids. */
let optimisticSeq = 0;

// ──────────────── Speech-to-text via browser SpeechRecognition ────────────────
//
// Web Speech API: standard `SpeechRecognition` in Safari 14.1+, plus a
// `webkitSpeechRecognition` alias in Chrome and Edge. Firefox ships
// the constructor only behind a build flag, so we detect at runtime
// and hide the button entirely when the API is missing — no fallback.

interface SpeechRecognitionAlternative { transcript: string }
interface SpeechRecognitionResult {
  isFinal: boolean;
  0: SpeechRecognitionAlternative;
}
interface SpeechRecognitionResultList { resultIndex: number; results: SpeechRecognitionResult[] }
interface SpeechRecognitionErrorEvent { error: string }
interface SpeechRecognitionLike {
  continuous: boolean;
  interimResults: boolean;
  lang: string;
  onresult: ((event: SpeechRecognitionResultList & { results: SpeechRecognitionResult[]; resultIndex: number }) => void) | null;
  onerror: ((event: SpeechRecognitionErrorEvent) => void) | null;
  onend: (() => void) | null;
  start(): void;
  stop(): void;
}
type SpeechRecognitionCtor = new () => SpeechRecognitionLike;

const speechSupported = ref(false);
const speechRecording = ref(false);
const speechError = ref<string | null>(null);
let recognition: SpeechRecognitionLike | null = null;
// Tracked so onBeforeUnmount can cancel a pending mic-restart — otherwise
// recognition.stop()'s async onend reschedules startMic() AFTER teardown,
// leaving an orphaned continuous recognizer looping with the mic live.
let micRestartTimer: number | null = null;
let composerUnmounted = false;
// Set for fatal STT errors (permission revoked / network) so onend does not
// busy-restart the recognizer ~20×/s until the idle timeout.
let speechFatalError = false;
// Remembers whether the speaker (TTS) was already on before talk mode forced
// it on, so exiting talk mode doesn't clobber a pre-existing TTS preference.
let speakerWasOnBeforeTalk = false;

function initSpeechRecognition(): void {
  const w = window as unknown as {
    SpeechRecognition?: SpeechRecognitionCtor;
    webkitSpeechRecognition?: SpeechRecognitionCtor;
  };
  const Ctor = w.SpeechRecognition ?? w.webkitSpeechRecognition;
  if (!Ctor) return;
  speechSupported.value = true;
  const instance = new Ctor();
  instance.continuous = true;
  instance.interimResults = false;
  instance.lang = resolveSpeechLanguage();
  instance.onresult = (event) => {
    for (let i = event.resultIndex; i < event.results.length; i++) {
      const r = event.results[i];
      if (!r.isFinal) continue;
      const phrase = (r[0].transcript ?? '').trim();
      if (!phrase) continue;
      if (talkStatus.value === 'OFF') {
        // Plain speech-to-text (mic button, no talk mode): just dictate
        // into the composer, no command interpretation.
        appendToComposer(phrase);
      } else {
        handleTalkPhrase(phrase);
      }
    }
  };
  instance.onerror = (event) => {
    speechError.value = t('chat.speech.microphoneError', { error: event.error });
    speechRecording.value = false;
    // Fatal errors won't recover on retry — suppress the auto-restart so
    // onend doesn't spin start→onerror→onend ~20×/s until the idle timeout.
    if (event.error === 'not-allowed'
        || event.error === 'service-not-allowed'
        || event.error === 'network') {
      speechFatalError = true;
    }
  };
  instance.onend = () => {
    speechRecording.value = false;
    if (composerUnmounted || speechFatalError) return;
    if (talkMode.value && !speakerSpeaking.value && !sending.value) {
      micRestartTimer = window.setTimeout(() => {
        micRestartTimer = null;
        if (!composerUnmounted && !speechFatalError
            && talkMode.value && !speakerSpeaking.value && !sending.value
            && !speechRecording.value) {
          startMic();
        }
      }, 50);
    }
  };
  recognition = instance;
}

function startMic(): void {
  if (!recognition) return;
  if (speechRecording.value) return;
  speechError.value = null;
  recognition.lang = resolveSpeechLanguage();
  try {
    recognition.start();
    speechRecording.value = true;
  } catch (e) {
    speechRecording.value = false;
    speechError.value = e instanceof Error ? e.message : t('chat.speech.recordStartFailed');
  }
}

function stopMic(): void {
  if (!recognition) return;
  if (!speechRecording.value) return;
  try { recognition.stop(); } catch { /* already stopped */ }
}

function toggleSpeech(): void {
  if (!recognition) return;
  if (talkMode.value) {
    disableTalkMode();
    return;
  }
  if (speechRecording.value) stopMic();
  else startMic();
}

// ──────────────── Speaker (text-to-speech queue) ────────────────

const speakerSupported = ref(false);
const speakerEnabled = ref(false);
const speakerSpeaking = ref(false);
/**
 * Set true by the parent once the REST history snapshot has finished
 * loading. Until then {@link speakMessage} no-ops so the speaker
 * never reads aloud backfill content.
 */
const speakerLiveReady = ref(false);
// Live rate / volume seeded from the persisted profile defaults at
// mount time. The composer exposes both as quick-adjust sliders that
// are intentionally session-only — moving them affects the running
// chat but does NOT write back to the server. The user's persistent
// defaults live on the profile page; reload the chat tab to pick up
// a fresh profile default here.
const speechRate = ref<number>(getSpeechRate());
const speechVolume = ref<number>(getSpeechVolume());

function initSpeechSynthesis(): void {
  if (!isSpeechSynthesisSupported()) return;
  speakerSupported.value = true;
  speakerEnabled.value = getSpeakerEnabled();
}

function speakMessage(content: string): void {
  if (!speakerEnabled.value || !speakerSupported.value) return;
  if (!speakerLiveReady.value) return;
  // Talk mode paused → stay silent; the user stepped away or is
  // thinking and only "<name> weiter" resumes.
  if (talkStatus.value === 'PAUSED') return;
  const text = markdownToSpeech(content);
  if (!text) return;
  const utter = buildUtterance(text, resolveSpeechLanguage(), {
    rate: speechRate.value,
    volume: speechVolume.value,
  });
  if (!utter) return;
  utter.onstart = () => {
    speakerSpeaking.value = true;
    if (talkMode.value && speechRecording.value) {
      stopMic();
    }
  };
  utter.onend = () => {
    if (window.speechSynthesis && !window.speechSynthesis.speaking) {
      speakerSpeaking.value = false;
      if (talkMode.value) {
        noteTalkActivity();
        if (!speechRecording.value && !sending.value) startMic();
      }
    }
  };
  utter.onerror = () => {
    speakerSpeaking.value = false;
    if (talkMode.value && !speechRecording.value && !sending.value) {
      startMic();
    }
  };
  window.speechSynthesis.speak(utter);
}

function toggleSpeaker(): void {
  if (!speakerSupported.value) return;
  if (talkMode.value) {
    disableTalkMode();
    return;
  }
  const next = !speakerEnabled.value;
  speakerEnabled.value = next;
  void saveSpeakerEnabled(next);
  if (!next) {
    window.speechSynthesis.cancel();
    speakerSpeaking.value = false;
  }
}

function onRateInput(value: number): void {
  if (!Number.isFinite(value)) return;
  // Session-only override — not persisted. See speechRate / speechVolume
  // definition above.
  speechRate.value = value;
}

function onVolumeInput(value: number): void {
  if (!Number.isFinite(value)) return;
  speechVolume.value = value;
}

// ──────────────── Talk-Mode (hands-free phone-call UX) ────────────────
//
// Übermode that orchestrates mic + speaker as a two-stage pipeline:
//
//   Stage 1 (capture): the composer runs in multiline "block" mode and
//     every final STT phrase is appended to it — nothing is sent on an
//     STT silence gap, because that signal is unreliable (the user
//     pauses to think and the sentence isn't finished). A later
//     "direct mode" may add silence-based auto-send; v1 is block-only.
//   Stage 2 (analyze): each phrase is checked against a spoken-command
//     table (`<triggerName> <word>`, e.g. "Computer senden") gated by
//     the current talk status. A match runs the action (send / clear /
//     pause / resume / end) and the command text is stripped from the
//     dictated content.
//
// Status model:
//   • ACTIVE — accumulate speech; send/clear/pause/end honored.
//   • LISTENING — dictation discarded, but the assistant still reads its
//     reply aloud. Entered by "send" when the auto-pause preference is
//     on: the user hands over deliberately and listens, instead of
//     dictating into the next message while the answer arrives.
//   • PAUSED — keep listening but discard dictation; only resume/clear/
//     end honored, and the assistant stays silent. Lets the user talk
//     to someone in the room without polluting the message.
//
// LISTENING and PAUSED are separate on purpose: both stop dictation, but
// only PAUSED silences the speaker. Folding them into one status would
// force "hand over and listen" and "I'm talking to someone else" to
// share an answer to the question "should the reply be read out loud",
// and they have opposite ones.
//
// Other rules (unchanged from the original talk mode):
//   • while the speaker is reading the reply, the mic is paused.
//   • idle-timeout (120s without mic input AND without assistant
//     output) hard-disables the whole stack.
//   • manually clicking 🎤 or 🔊 while talk mode is on also hard-
//     disables — the user taking back control.

type TalkStatus = 'OFF' | 'ACTIVE' | 'LISTENING' | 'PAUSED';

const TALK_MODE_STORAGE_KEY = 'vance.chat.talkMode';
const TALK_MODE_IDLE_MS = 120_000;

/** Which command actions are honored in each status. */
const TALK_ALLOWED: Readonly<Record<TalkStatus, readonly TalkCommandAction[]>> = {
  OFF: [],
  ACTIVE: ['send', 'clear', 'pause', 'end'],
  // LISTENING also honors "pause" — that is how the user cuts a reply
  // short and goes fully quiet without leaving talk mode.
  LISTENING: ['resume', 'clear', 'pause', 'end'],
  PAUSED: ['resume', 'clear', 'end'],
};

const talkStatus = ref<TalkStatus>('OFF');
/** True whenever talk mode is on at all (ACTIVE or PAUSED). */
const talkMode = computed<boolean>(() => talkStatus.value !== 'OFF');
const talkCommands = ref<TalkCommandConfig>(getTalkCommands());
let talkIdleTimer: number | null = null;

function readTalkModeStored(): boolean {
  try {
    return window.sessionStorage.getItem(TALK_MODE_STORAGE_KEY) === '1';
  } catch {
    return false;
  }
}

function writeTalkModeStored(on: boolean): void {
  try {
    if (on) window.sessionStorage.setItem(TALK_MODE_STORAGE_KEY, '1');
    else window.sessionStorage.removeItem(TALK_MODE_STORAGE_KEY);
  } catch { /* ignore */ }
}

function clearTalkIdle(): void {
  if (talkIdleTimer !== null) {
    window.clearTimeout(talkIdleTimer);
    talkIdleTimer = null;
  }
}

function noteTalkActivity(): void {
  if (!talkMode.value) return;
  clearTalkIdle();
  talkIdleTimer = window.setTimeout(() => {
    speechError.value = t('chat.speech.talkModeIdleOff');
    disableTalkMode();
  }, TALK_MODE_IDLE_MS);
}

// ──────────────── Talk-Mode command analysis ────────────────

/** Append a dictated phrase to the composer (space-joined). */
function appendToComposer(phrase: string): void {
  composerText.value = composerText.value
    ? `${composerText.value} ${phrase}`
    : phrase;
}

function runTalkAction(action: TalkCommandAction): void {
  switch (action) {
    case 'send':
      if (composerText.value.trim() && !sending.value && !uploading.value) {
        void send();
        // Auto-pause: hand over and listen. The mic keeps running so
        // "<name> weiter" resumes, but nothing said in the meantime
        // lands in the next message. The reply is still read aloud —
        // that is what separates LISTENING from PAUSED.
        if (talkCommands.value.autoPause) listenTalkMode();
      }
      break;
    case 'clear':
      composerText.value = '';
      break;
    case 'pause':
      pauseTalkMode();
      break;
    case 'resume':
      resumeTalkMode();
      break;
    case 'end':
      disableTalkMode();
      break;
  }
}

/** Stage-2 entry point for a final phrase while talk mode is on. */
function handleTalkPhrase(phrase: string): void {
  noteTalkActivity();
  const match = matchTalkCommand(
    phrase, talkCommands.value, TALK_ALLOWED[talkStatus.value]);
  if (match) {
    const content = stripCommandTail(phrase, match.firstToken);
    // Dictated content that preceded the command is kept (ACTIVE only);
    // in PAUSED everything but the command is discarded.
    if (content && talkStatus.value === 'ACTIVE') appendToComposer(content);
    runTalkAction(match.action);
    return;
  }
  if (talkStatus.value === 'ACTIVE') appendToComposer(phrase);
  // PAUSED with no command → discard (talking to the room / thinking).
}

// ──────────────── Talk-Mode lifecycle ────────────────

const talkModeSupported = computed<boolean>(
  () => speechSupported.value && speakerSupported.value);

function enableTalkMode(): void {
  if (talkMode.value) return;
  if (!talkModeSupported.value) return;
  talkStatus.value = 'ACTIVE';
  talkCommands.value = getTalkCommands();
  writeTalkModeStored(true);
  speechError.value = null;
  speechFatalError = false; // explicit (re-)activation clears a prior fatal STT error
  // Block mode dictates into a growing prompt — force multiline so the
  // user sees the whole buffer before "<name> senden" commits it.
  multiline.value = true;
  // Remember the pre-talk speaker state so exiting talk mode doesn't
  // clobber a user who runs with TTS on persistently.
  speakerWasOnBeforeTalk = speakerEnabled.value;
  if (!speakerEnabled.value) {
    speakerEnabled.value = true;
    void saveSpeakerEnabled(true);
  }
  if (!speakerSpeaking.value && !speechRecording.value) {
    startMic();
  }
  noteTalkActivity();
}

/**
 * Hand over and listen: stop dictating, keep the speaker on. Entered by
 * the "send" command when auto-pause is configured — never silences a
 * reply in flight, which is the whole point of the status.
 */
function listenTalkMode(): void {
  if (talkStatus.value !== 'ACTIVE') return;
  talkStatus.value = 'LISTENING';
  speechError.value = t('chat.speech.talkModeListening');
  // Mic untouched: it is either running (and its phrases get discarded
  // until "resume") or stopped because the speaker has the floor, in
  // which case the utterance's onend restarts it.
  noteTalkActivity();
}

function pauseTalkMode(): void {
  if (talkStatus.value !== 'ACTIVE' && talkStatus.value !== 'LISTENING') return;
  talkStatus.value = 'PAUSED';
  speechError.value = t('chat.speech.talkModePaused');
  // Silence the assistant; keep the mic running so "resume" is heard.
  if (window.speechSynthesis && window.speechSynthesis.speaking) {
    window.speechSynthesis.cancel();
  }
  speakerSpeaking.value = false;
  if (!speechRecording.value) startMic();
  noteTalkActivity();
}

function resumeTalkMode(): void {
  if (talkStatus.value !== 'PAUSED' && talkStatus.value !== 'LISTENING') return;
  talkStatus.value = 'ACTIVE';
  speechError.value = null;
  if (!speechRecording.value && !speakerSpeaking.value) startMic();
  noteTalkActivity();
}

function disableTalkMode(): void {
  if (!talkMode.value) return;
  talkStatus.value = 'OFF';
  writeTalkModeStored(false);
  clearTalkIdle();
  stopMic();
  if (window.speechSynthesis && window.speechSynthesis.speaking) {
    window.speechSynthesis.cancel();
  }
  speakerSpeaking.value = false;
  // Only turn TTS off if talk mode was what enabled it — otherwise leave the
  // user's pre-existing persisted speaker preference untouched.
  if (speakerEnabled.value && !speakerWasOnBeforeTalk) {
    speakerEnabled.value = false;
    void saveSpeakerEnabled(false);
  }
}

function toggleTalkMode(): void {
  if (talkMode.value) disableTalkMode();
  else enableTalkMode();
}

// ──────────────── Send / pause ────────────────

async function send(): Promise<void> {
  const text = composerText.value.trim();
  const filesSnapshot = selectedFiles.value.slice();
  const docsSnapshot = selectedDocs.value.slice();

  // Input history — record the user's raw text before any interception
  // branch clears the composer, terminal-style. Failed sends stay in the
  // history too: re-picking the prompt with ArrowUp is the retry path.
  if (text) recordHistoryEntry(text);
  // While bound to a worker via Eddie's MEDIATE handover, the user can
  // type {@code /hub} to bounce back to Eddie. We intercept it here
  // so the brain's MediationEndHandler picks up the control frame
  // instead of process-steer enqueueing "/hub" as a chat message.
  if (
    props.mediation && text === '/hub'
    && filesSnapshot.length === 0
    && docsSnapshot.length === 0
  ) {
    composerText.value = '';
    emit('hub');
    return;
  }

  // `/who` — multi-user participant lookup (see
  // planning/archive/multi-user-sessions.md §7). Frontend-only command: never
  // sent to the engine as chat input; bounced up to the parent which
  // round-trips a {@code session-who} WS request and renders the
  // reply as an ephemeral activity line.
  if (
    text === '/who'
    && filesSnapshot.length === 0
    && docsSnapshot.length === 0
  ) {
    composerText.value = '';
    emit('who');
    return;
  }

  // `/aa` — auto-AI toggle (see planning/archive/multi-user-sessions.md §6).
  // Frontend-only slash command: flips the prepend-@ai-to-every-message
  // mode on or off. Lets a pilot keep talking to the agent without
  // typing the mention on every turn, while leaving the navigator
  // free to comment without unintentionally waking the agent. `@no`
  // at the start of a message escapes the auto-prepend for that turn.
  if (
    (text === '/aa'
        || text === '/aa on'
        || text === '/aa off'
        || text === '/aa status')
    && filesSnapshot.length === 0
    && docsSnapshot.length === 0
  ) {
    composerText.value = '';
    handleAutoAiCmd(text.length === 3 ? null : text.slice(4));
    return;
  }

  // `//verb [args]` — direct engine command (see
  // planning/archive/engine-commands.md §2). Frontend-only interception: never
  // sent to the engine as chat input (a leading `//` would otherwise be
  // steered and the LLM would just interpret it). The parent round-trips
  // a {@code process-command} WS request and renders the outcome.
  if (
    text.startsWith('//')
    && filesSnapshot.length === 0
    && docsSnapshot.length === 0
  ) {
    composerText.value = '';
    emit('engine-command', text);
    return;
  }

  // `/skill …` (+ /skill-list, /skill-clear) — skill activate/clear/list,
  // mirroring the foot slash commands. Frontend-only interception: the
  // parent round-trips process-skill; never sent to the engine as chat.
  const skillHead = text.split(/\s+/)[0];
  if (
    (skillHead === '/skill' || skillHead === '/skill-list' || skillHead === '/skill-clear')
    && filesSnapshot.length === 0
    && docsSnapshot.length === 0
  ) {
    composerText.value = '';
    emit('skill-command', text);
    return;
  }

  // Allow attachment-only sends so the user can drop a PDF and hit
  // send without typing — Arthur can then ask "what should I do with
  // this?" rather than the UI silently rejecting the click.
  if (sendBlocked.value || !props.chatProcessName) return;
  if (!text && filesSnapshot.length === 0 && docsSnapshot.length === 0) return;
  localSend.value = true;
  sendError.value = null;
  noteTalkActivity();

  // Apply auto-AI rewriting just before the wire-send — keeps the
  // user's typed text untouched in echoes / drafts / history.
  const wireText = applyAutoAi(text);

  // Stage 1 — upload attachments.
  let attachmentRefs: AttachmentRef[] = [];
  if (filesSnapshot.length > 0) {
    uploading.value = true;
    try {
      attachmentRefs = await uploadChatboxAttachments(
        props.chatProjectId, filesSnapshot);
    } catch (e) {
      if (e instanceof ChatboxUploadError) {
        sendError.value = e.message;
      } else {
        sendError.value = e instanceof Error
          ? e.message
          : 'Attachment upload failed.';
      }
      localSend.value = false;
      uploading.value = false;
      return;
    }
    uploading.value = false;
  }

  // Merge the upload-derived AttachmentRefs with the already-existing
  // document references (Cortex "current file" path). Existing refs go
  // first so the agent sees the user's contextual pick before the
  // ad-hoc uploads.
  const allAttachments: AttachmentRef[] = [
    ...docsSnapshot.map((d) => ({ documentId: d.documentId })),
    ...attachmentRefs,
  ];

  // Stage 2 — emit the optimistic echo (the parent appends to its
  // message stream), clear the composer, and send the steer.
  // The echo carries the wire-text (auto-AI rewriting applied) so
  // what the user sees in the local stream matches what landed in
  // chat history and what other participants will see.
  const optimisticId = `${OPTIMISTIC_PREFIX}${++optimisticSeq}`;
  const echoText = filesSnapshot.length > 0 || docsSnapshot.length > 0
    ? attachmentEchoPrefix(filesSnapshot, docsSnapshot) + wireText
    : wireText;
  emit('local-echo', {
    messageId: optimisticId,
    thinkProcessId: '',
    role: 'USER' as unknown as ChatRole,
    content: echoText,
    createdAt: new Date(),
    addressedToAgent: true,
  });
  composerText.value = '';
  selectedFiles.value = [];
  selectedDocs.value = [];

  try {
    // The WS may have been closed by the server during idle, OR it may be
    // open but the session unbound after an auto-reconnect (socket back up
    // before session-resume completed / after a swallowed resume failure).
    // A steer on an unbound connection earns a 403 "requires a bound
    // session", so checking props.socket.closed() alone is not enough.
    // The ensure hook guarantees socket-up AND session-bound; call it
    // unconditionally (it is cheap / idempotent when already bound).
    if (props.ensureConnected) {
      const ready = await props.ensureConnected();
      if (!ready) {
        throw new WebSocketClosedError('Reconnect failed');
      }
    } else if (props.socket.closed()) {
      // Host manages binding itself and wired no hook — best effort: a
      // closed socket cannot send.
      throw new WebSocketClosedError('Connection closed');
    }
    // Per-turn voice-mode signal — see specification/public/voice-mode.md.
    const voiceMode = speakerEnabled.value || talkMode.value;
    await props.socket.send<ProcessSteerRequest, ProcessSteerResponse>('process-steer', {
      processName: props.chatProcessName,
      content: wireText,
      attachments: allAttachments.length > 0 ? allAttachments : undefined,
      voiceMode: voiceMode ? true : undefined,
      boundDocumentId: props.boundDocumentId ?? undefined,
      boundDocSelection: props.boundDocSelection ?? undefined,
      activeInbox: props.activeInbox ?? undefined,
      questionAnswers: pendingQuestionAnswers,
    });
  } catch (e) {
    emit('rollback-echo', optimisticId);
    // Restore composer state so the user's input isn't lost (typical
    // case: WebSocket closed silently while idle, send fails on the
    // first frame). The textarea is not disabled during send, so the
    // user may have typed something new in the meantime — prepend the
    // failed text rather than overwrite, and dedupe re-added files/docs.
    if (text) {
      composerText.value = composerText.value
        ? `${text}\n\n${composerText.value}`
        : text;
    }
    if (filesSnapshot.length > 0) {
      const fileKey = (f: File): string => `${f.name}|${f.size}|${f.lastModified}`;
      const existing = new Set(selectedFiles.value.map(fileKey));
      selectedFiles.value = [
        ...filesSnapshot.filter((f) => !existing.has(fileKey(f))),
        ...selectedFiles.value,
      ];
    }
    if (docsSnapshot.length > 0) {
      const existing = new Set(selectedDocs.value.map((d) => d.documentId));
      selectedDocs.value = [
        ...docsSnapshot.filter((d) => !existing.has(d.documentId)),
        ...selectedDocs.value,
      ];
    }
    if (e instanceof WebSocketRequestError) {
      sendError.value = `${e.message} (code ${e.errorCode})`;
    } else {
      sendError.value = e instanceof Error ? e.message : t('chat.failedToSend');
    }
  } finally {
    localSend.value = false;
  }
}

/**
 * Fire-and-forget {@code process-pause} for the bound session. Pauses
 * everything alive in the session (chat + workers) and immediately
 * drops the local "sending" spinner so the composer is usable again.
 *
 * <p><b>Always fireable — never gated on the client's busy guess.</b>
 * Mirrors foot's ESC contract ({@code ChatInputService#requestPauseFromInterrupt}):
 * the busy state is a client-side reconstruction from turn-boundary pings
 * and goes stale on a reconnect mid-turn, so gating the stop on it would
 * silently disarm the user's only interrupt exactly when it matters. The
 * brain knows which processes are actually interruptible and skips the
 * rest. With no bound session there is nothing to pause — stay silent.
 */
function pause(): void {
  if (!props.chatProcessName) return;
  try {
    props.socket.sendNoReply<ProcessPauseRequest>('process-pause', {});
  } catch (e) {
    sendError.value = e instanceof Error ? e.message : t('chat.pauseFailed');
  }
  localSend.value = false;
  // The inherited half of the busy state belongs to the host — it set the
  // prop, only it can drop it.
  emit('paused');
}

function onComposerFocusIn(): void {
  emit('focus-changed', true);
}

function onComposerFocusOut(event: FocusEvent): void {
  // {@code focusout} bubbles before the new {@code focusin} fires, so
  // {@code relatedTarget} tells us whether focus is moving to another
  // element inside the same wrapper (e.g. the speech-rate slider in
  // the toolbar) — in which case the composer is still "active".
  const next = event.relatedTarget as Node | null;
  const root = event.currentTarget as HTMLElement;
  if (next && root.contains(next)) return;
  emit('focus-changed', false);
}

function onComposerKeydown(event: KeyboardEvent): void {
  // Input-history overlay: while open, arrows browse, plain Enter inserts
  // the picked entry, ESC closes. Any other key closes the overlay and
  // falls through — the user never has to dismiss it before typing or
  // sending.
  if (historyOpen.value) {
    const plain = !event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey;
    if (event.key === 'ArrowUp' && plain) {
      event.preventDefault();
      moveHistorySelection(-1);
      return;
    }
    if (event.key === 'ArrowDown' && plain) {
      event.preventDefault();
      if (historyIndex.value >= historyEntries.value.length - 1) {
        closeHistory();
      } else {
        moveHistorySelection(1);
      }
      return;
    }
    if (event.key === 'Enter' && plain) {
      event.preventDefault();
      acceptHistoryEntry(historyIndex.value);
      return;
    }
    if (event.key === 'Escape') {
      event.preventDefault();
      closeHistory();
      return;
    }
    closeHistory();
    // fall through: the key still does its normal thing
  }
  // Escape — always send the pause/stop to the engine (same contract as
  // foot's ESC, see pause()). The history overlay above claims Escape first
  // while it is open; with the overlay closed this is the user's one-key
  // interrupt and must never be swallowed by composer state.
  if (event.key === 'Escape') {
    event.preventDefault();
    pause();
    return;
  }
  // ArrowUp opens the overlay when the caret sits in the first composer
  // line — there is no line above it, so claiming the key loses nothing.
  if (event.key === 'ArrowUp'
      && !event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey
      && historyEntries.value.length > 0) {
    const el = composerTextarea();
    if (el && caretInFirstLine(el.value, el.selectionStart)) {
      event.preventDefault();
      openHistory();
      return;
    }
  }
  // F4 — toggle auto-AI mode (see planning/archive/multi-user-sessions.md §6).
  // Universal across browsers and platforms, no modifier needed, no
  // conflict with text-editing shortcuts.
  if (event.key === 'F4'
      && !event.ctrlKey && !event.metaKey && !event.altKey && !event.shiftKey) {
    event.preventDefault();
    handleAutoAiCmd(null);
    return;
  }
  // Follow-up acceptance: Space (or Tab) against an active suggestion
  // while the composer is empty writes the suggestion into the input
  // instead of inserting whitespace. Shell-autosuggestion style.
  if (
    !event.ctrlKey && !event.metaKey && !event.altKey &&
    composerText.value.length === 0 &&
    props.followUpSuggestion &&
    (event.key === ' ' || event.key === 'Tab')
  ) {
    event.preventDefault();
    const appendSpace = event.key === ' ';
    composerText.value = props.followUpSuggestion + (appendSpace ? ' ' : '');
    emit('follow-up-accepted');
    return;
  }
  if (event.key !== 'Enter') return;
  if (multiline.value) {
    if (event.ctrlKey || event.metaKey) {
      event.preventDefault();
      void send();
    }
    return;
  }
  if (!event.shiftKey) {
    event.preventDefault();
    void send();
  }
}

// ──────────────── Drag-and-drop / picker ────────────────

const fileInputRef = ref<HTMLInputElement | null>(null);

function onComposerDragEnter(event: DragEvent): void {
  if (sendBlocked.value) return;
  event.preventDefault();
  dragActive.value = true;
}

function onComposerDragOver(event: DragEvent): void {
  if (sendBlocked.value) return;
  event.preventDefault();
  dragActive.value = true;
}

function onComposerDragLeave(event: DragEvent): void {
  const related = event.relatedTarget as Node | null;
  if (related && (event.currentTarget as Node).contains(related)) return;
  dragActive.value = false;
}

function onComposerDrop(event: DragEvent): void {
  event.preventDefault();
  dragActive.value = false;
  if (sendBlocked.value) return;
  const incoming = event.dataTransfer?.files;
  if (!incoming || incoming.length === 0) return;
  appendFiles(Array.from(incoming));
}

function onFilePickerChange(event: Event): void {
  const input = event.target as HTMLInputElement;
  if (input.files) {
    appendFiles(Array.from(input.files));
  }
  input.value = '';
}

function appendFiles(incoming: File[]): void {
  const merged = selectedFiles.value.slice();
  const fingerprint = (f: File): string => `${f.name}|${f.size}|${f.lastModified}`;
  const seen = new Set(merged.map(fingerprint));
  for (const f of incoming) {
    const key = fingerprint(f);
    if (!seen.has(key)) {
      merged.push(f);
      seen.add(key);
    }
  }
  selectedFiles.value = merged;
}

function removeFile(index: number): void {
  const next = selectedFiles.value.slice();
  next.splice(index, 1);
  selectedFiles.value = next;
}

function attachmentEchoPrefix(files: File[], docs: AttachedDoc[]): string {
  const lines: string[] = [];
  for (const d of docs) {
    lines.push(`📄 ${d.label}`);
  }
  for (const f of files) {
    lines.push(`📎 ${f.name} _(${formatBytes(f.size)})_`);
  }
  return lines.length > 0 ? lines.join('\n') + '\n\n' : '';
}

function formatBytes(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / (1024 * 1024)).toFixed(2)} MB`;
}

// ──────────────── Imperative API ────────────────

/** Open the TTS gate. Called by the parent once the initial REST
 *  history snapshot has loaded — from that point on, every non-USER
 *  {@code chat-message-appended} frame gets spoken when the speaker
 *  is enabled. */
function markSpeakerLive(): void {
  speakerLiveReady.value = true;
}

/** Replace the composer text — used by the wizard prompt-ready
 *  handoff and by the ASK_USER picker click. */
function setText(text: string): void {
  composerText.value = text;
}

/** Replace text AND send immediately. Used by the ASK_USER picker
 *  flow: the picker's option label is the canonical reply, no
 *  edit step expected. */
async function setTextAndSend(
  text: string,
  extra?: { questionAnswers?: QuestionSetAnswerDto },
): Promise<void> {
  if (sending.value) return;
  composerText.value = text;
  pendingQuestionAnswers = extra?.questionAnswers;
  try {
    await send();
  } finally {
    pendingQuestionAnswers = undefined;
  }
}

/** Structured answers of a questions fence riding on the next send only. */
let pendingQuestionAnswers: QuestionSetAnswerDto | undefined;

defineExpose({
  speakMessage,
  noteTalkActivity,
  markSpeakerLive,
  setText,
  setTextAndSend,
});

// ──────────────── Lifecycle ────────────────

onMounted(() => {
  initSpeechRecognition();
  initSpeechSynthesis();
  // Restore Talk-Mode from sessionStorage. Tab-scoped: survives a
  // session switch (this composer remounts via :key="sessionId" on
  // the parent), but not a tab restart.
  if (readTalkModeStored()) {
    enableTalkMode();
  }
});

onBeforeUnmount(() => {
  // Tear down Talk-Mode timers but keep the persisted flag — a
  // session switch (component remount) is expected to resurrect it
  // from sessionStorage on the next mount.
  composerUnmounted = true; // stops onend from rescheduling startMic post-teardown
  if (micRestartTimer !== null) {
    window.clearTimeout(micRestartTimer);
    micRestartTimer = null;
  }
  clearTalkIdle();
  // History-overlay global listener — the watch only fires on state
  // changes, so an overlay that is still open at teardown needs an
  // explicit removal here.
  document.removeEventListener('pointerdown', onHistoryGlobalPointerDown, true);
  if (recognition && speechRecording.value) {
    try { recognition.stop(); } catch { /* already stopped */ }
  }
  if (speakerSupported.value && window.speechSynthesis.speaking) {
    window.speechSynthesis.cancel();
  }
});
</script>

<template>
  <div
    class="p-4 relative h-full"
    :class="{ 'composer--compact': compactTools }"
    @dragenter="onComposerDragEnter"
    @dragover="onComposerDragOver"
    @dragleave="onComposerDragLeave"
    @drop="onComposerDrop"
  >
    <!-- Drag-overlay: lights up the entire composer footer while a
         file is being dragged over. pointer-events-none so the
         underlying composer keeps its event handlers. -->
    <div
      v-if="dragActive"
      class="absolute inset-0 flex items-center justify-center
             border-2 border-dashed border-primary
             bg-primary/10 rounded pointer-events-none z-10"
    >
      <span class="text-sm font-semibold text-primary">
        {{ $t('chat.attachments.dropToAttach') }}
      </span>
    </div>

    <VAlert v-if="sendError" variant="error" class="mb-2 max-w-3xl mx-auto">{{ sendError }}</VAlert>
    <VAlert v-if="speechError" variant="warning" class="mb-2 max-w-3xl mx-auto">{{ speechError }}</VAlert>

    <!-- Pending-attachment chips. Cleared by send() on success;
         per-chip close removes a single entry before send. Two flavours:
         a document icon for already-existing docs (no upload step) and a
         paperclip for to-be-uploaded files. -->
    <div
      v-if="selectedFiles.length > 0 || selectedDocs.length > 0"
      class="max-w-3xl mx-auto mb-2 flex flex-wrap gap-2"
    >
      <div
        v-for="(doc, idx) in selectedDocs"
        :key="`doc-${doc.documentId}`"
        class="flex items-center gap-2 px-2 py-1
               border border-primary/40 rounded bg-primary/5 text-sm"
      >
        <VIcon name="document" />
        <span class="font-mono truncate max-w-xs">{{ doc.label }}</span>
        <VIconButton icon="close" :label="$t('chat.attachments.remove')" size="sm"
          :disabled="sendBlocked"
          @click="removeAttachedDoc(idx)"
         />
      </div>
      <div
        v-for="(file, idx) in selectedFiles"
        :key="`att-${file.name}-${idx}`"
        class="flex items-center gap-2 px-2 py-1
               border border-base-300 rounded bg-base-200 text-sm"
      >
        <VIcon name="attach" />
        <span class="font-mono truncate max-w-xs">{{ file.name }}</span>
        <span class="text-xs opacity-60">{{ formatBytes(file.size) }}</span>
        <VIconButton icon="close" :label="$t('chat.attachments.remove')" size="sm"
          :disabled="sendBlocked"
          @click="removeFile(idx)"
         />
      </div>
    </div>

    <!-- Composer card: one centered, rounded frame that owns the border and
         the focus ring. The textarea renders `plain` (frameless) inside it;
         the toolbar row below carries the speech/attachment tools on the
         left and the ¶ multiline toggle + send on the right. Single-line by
         default; multi-line mode auto-grows up to 8 rows, then scrolls. -->
    <div
      class="max-w-3xl mx-auto relative rounded-2xl border border-base-300
             bg-base-100 shadow-sm transition-shadow
             focus-within:border-primary focus-within:shadow-md"
    >
      <!-- Input-history overlay (ArrowUp): newest entry at the bottom,
           nearest to the input. Anchored to the composer card like the
           compact tools popup. mousedown.prevent keeps the caret in the
           textarea; the click handler then accepts the entry. -->
      <div
        v-if="historyOpen"
        ref="historyListRef"
        class="absolute left-0 right-0 bottom-full mb-2 z-40
               max-h-72 overflow-y-auto py-1 rounded-xl
               border border-base-300 bg-base-100 shadow-lg"
      >
        <div class="sticky top-0 z-10 bg-base-100 px-3 pt-1 pb-1 text-xs opacity-60 flex justify-between gap-2">
          <span>{{ $t('chat.historyTitle') }}</span>
          <span class="whitespace-nowrap">{{ $t('chat.historyHint') }}</span>
        </div>
        <button
          v-for="(entry, idx) in historyEntries"
          :key="idx"
          type="button"
          class="block w-full text-left px-3 py-1 text-sm font-mono whitespace-nowrap truncate hover:bg-base-200"
          :class="idx === historyIndex ? 'bg-primary/10' : ''"
          :title="entry"
          :data-history-selected="idx === historyIndex ? 'true' : 'false'"
          @mousedown.prevent
          @click="acceptHistoryEntry(idx)"
        >{{ entry }}</button>
      </div>
      <div class="px-3 pt-1" @focusin="onComposerFocusIn" @focusout="onComposerFocusOut">
        <VTextarea
          ref="composerFieldRef"
          v-model="composerText"
          :placeholder="composerPlaceholder"
          :rows="multiline ? 2 : 1"
          :auto-grow="multiline"
          :max-rows="8"
          :mono="false"
          plain
          @keydown="onComposerKeydown"
        />
      </div>
      <div class="flex items-center gap-1 px-2 pb-1.5">
        <!-- Narrow-viewport menu toggle. CSS hides it on wide screens
             and turns .composer-tools into a popup on narrow. -->
        <span class="composer-tools-toggle">
          <VIconButton
            icon="more"
            size="sm"
            :active="composerToolsOpen"
            :label="composerToolsOpen ? $t('chat.composer.hideTools') : $t('chat.composer.showTools')"
            @click="composerToolsOpen = !composerToolsOpen"
          />
        </span>
        <div
          class="composer-tools"
          :class="{ 'composer-tools--open': composerToolsOpen }"
        >
          <div v-if="speechSupported || speakerSupported" class="flex gap-1 items-center">
            <VIconButton
              v-if="talkModeSupported"
              size="sm"
              :icon="talkStatus === 'PAUSED' ? 'pause' : talkStatus === 'LISTENING' ? 'listening' : 'call'"
              :active="talkStatus !== 'OFF'"
              :class="talkStatus === 'ACTIVE' ? 'animate-pulse' : ''"
              :label="talkStatus === 'PAUSED' ? $t('chat.speech.talkModePausedHint')
                : talkStatus === 'LISTENING' ? $t('chat.speech.talkModeListeningHint')
                : talkStatus === 'ACTIVE' ? $t('chat.speech.talkModeStop')
                : $t('chat.speech.talkModeStart')"
              @click="toggleTalkMode"
            />
            <VIconButton icon="voice" :label="speechRecording ? $t('chat.speech.stopSpeechToText') : $t('chat.speech.startSpeechToText')" size="sm"
              v-if="speechSupported"
              :active="speechRecording"
              :class="speechRecording ? 'animate-pulse' : ''"
              @click="toggleSpeech"
             />
            <VIconButton
              v-if="speakerSupported"
              size="sm"
              :icon="speakerEnabled ? 'volume' : 'mute'"
              :active="speakerEnabled"
              :class="speakerEnabled && speakerSpeaking ? 'animate-pulse' : ''"
              :label="speakerEnabled ? $t('chat.speech.muteIncoming') : $t('chat.speech.readAloud')"
              @click="toggleSpeaker"
            />
            <!-- Quick-adjust sliders for volume + rate. Session-only
                 overrides; the persistent defaults live on the profile
                 page and are picked up on the next mount. -->
            <VRange
              v-if="speakerSupported"
              size="xs"
              class="w-16"
              :min="MIN_VOLUME"
              :max="MAX_VOLUME"
              :step="0.05"
              :model-value="speechVolume"
              :title="$t('chat.speech.volume') + ': ' + Math.round(speechVolume * 100) + '%'"
              @input="onVolumeInput"
            />
            <VRange
              v-if="speakerSupported"
              size="xs"
              class="w-16"
              :min="MIN_RATE"
              :max="MAX_RATE"
              :step="0.05"
              :model-value="speechRate"
              :title="$t('chat.speech.rate') + ': ' + speechRate.toFixed(2) + '×'"
              @input="onRateInput"
            />
          </div>
          <!-- Hidden file picker — paperclip button below opens it.
               Drag-and-drop on the surrounding footer bypasses this
               input entirely; this is just the explicit-pick path. -->
          <input
            ref="fileInputRef"
            type="file"
            class="hidden"
            multiple
            @change="onFilePickerChange"
          />
          <!-- Host (e.g. Cortex) declared a current-file source → render
               the attach button as a DaisyUI dropdown so the user can choose
               between picking a fresh file and attaching the contextual
               one without a roundtrip. Without that source we keep the
               single-click direct picker — same UX as standalone chat. -->
          <VDropdown
            v-if="currentFileSource"
            position="top"
            trigger-variant="ghost"
            trigger-size="sm"
            :trigger-disabled="sending || uploading || !chatProcessName"
            :trigger-title="$t('chat.attachments.pickerTooltip')"
            menu-class="mb-2 w-72"
          >
            <template #trigger><VIcon name="attach" /></template>
            <li>
              <a @click="closeAttachmentMenu(); fileInputRef?.click()">
                <VIcon name="attach" />
                <span class="flex-1">{{ $t('chat.attachments.pickFromComputer') }}</span>
              </a>
            </li>
            <li>
              <a @click="closeAttachmentMenu(); attachCurrentFile()">
                <VIcon name="document" />
                <span class="flex-1 min-w-0">
                  <span class="block text-xs opacity-60">
                    {{ $t('chat.attachments.attachCurrentFile') }}
                  </span>
                  <span class="block truncate font-mono">{{ currentFileSource.label }}</span>
                </span>
              </a>
            </li>
          </VDropdown>
          <VIconButton
            v-else
            icon="attach"
            size="sm"
            :disabled="sendBlocked || !chatProcessName"
            :label="$t('chat.attachments.pickerTooltip')"
            @click="() => fileInputRef?.click()"
          />
        </div>
        <div class="flex-1"></div>
        <VIconButton
          icon="ai"
          size="sm"
          :active="!!modelState && (modelState.modelOverridden || modelState.thinkingOverridden)"
          :disabled="!chatProcessName || !chatProjectId"
          :label="modelButtonLabel"
          data-testid="model-picker-button"
          @click="modelPickerOpen = true"
        />
        <!-- Multi-line toggle — the pilcrow marks the paragraph mode.
             Stays pinned next to the input in every viewport (it is NOT
             part of the collapsible tools cluster). -->
        <VIconButton
          icon="multiline"
          size="sm"
          :active="multiline"
          :label="multiline ? $t('chat.multilineToggleSingle') : $t('chat.multilineToggleMulti')"
          @click="multiline = !multiline"
        />
        <VIconButton icon="send" :label="$t('chat.send')" size="sm"
          :disabled="(!composerText.trim() && selectedFiles.length === 0 && selectedDocs.length === 0)
            || sendBlocked || !chatProcessName"
          :loading="sendBlocked"
          @click="send"
         />
        <VIconButton icon="pause" :label="$t('chat.pauseTooltip')" size="sm"
          @click="pause"
         />
      </div>
    </div>
    <ModelPickerDialog
      v-if="modelPickerOpen && chatProcessName"
      v-model:open="modelPickerOpen"
      :socket="socket"
      :process-name="chatProcessName"
      :project-id="chatProjectId"
      @applied="(s: ChatModelStateDto) => (modelState = s)"
    />
  </div>
</template>

<style scoped>
.composer-tools-toggle {
  display: none;
}
.composer-tools {
  display: flex;
  gap: 0.5rem;
  align-items: center;
}

/* Forced-compact mode for embedded hosts (e.g. Cortex's right panel)
   where the parent column is narrow but the viewport isn't — the
   media-query gate below would otherwise leave the full toolbar in
   place and overflow horizontally. Mirrors the narrow-viewport rules
   1:1; keep both blocks in sync. The popup anchors to the composer card
   (nearest positioned ancestor) and opens above it. */
.composer--compact .composer-tools-toggle {
  display: inline-flex;
}
.composer--compact .composer-tools {
  display: none;
}
.composer--compact .composer-tools.composer-tools--open {
  display: flex;
  position: absolute;
  bottom: calc(100% + 0.5rem);
  left: 0;
  z-index: 50;
  padding: 0.5rem;
  background-color: var(--color-base-100);
  border: 1px solid var(--color-base-300);
  border-radius: 0.5rem;
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.15);
}

/* Compact-toolbar threshold pulled up from the phone breakpoint to
   1024px so iPad-sized viewports (portrait 768, landscape 1024) get
   the popup variant — the inline toolbar plus voice / attachment
   buttons squeezed the prompt input to a few characters wide on
   tablets. Laptops at >= 1025px keep the full inline toolbar. */
@media (max-width: 1024px) {
  .composer-tools-toggle {
    display: inline-flex;
  }
  .composer-tools {
    display: none;
  }
  .composer-tools.composer-tools--open {
    display: flex;
    position: absolute;
    bottom: calc(100% + 0.5rem);
    left: 0;
    z-index: 20;
    padding: 0.5rem;
    background-color: var(--color-base-100);
    border: 1px solid var(--color-base-300);
    border-radius: 0.5rem;
    box-shadow: 0 4px 12px rgba(0, 0, 0, 0.15);
  }
}
</style>
