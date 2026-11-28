<script setup lang="ts">
import { computed, provide, ref, toRef } from 'vue';
import { MarkdownView, VIcon } from '@components/index';
import { uiTheme, paletteStyle } from '@composables/useUiTheme';
import { useI18n } from 'vue-i18n';
import { QUESTIONS_CONTEXT_KEY, type QuestionsChatContext } from '@/kindViews/questionsAnswers';

// Action-type values mirror constants in
// {@code ChatMessageDocument.ACTION_TYPE_*}.
const ACTION_TYPE_REJECT = 'REJECT';
const ACTION_TYPE_WAIT = 'WAIT';

// Role on the wire is the Java enum *name* (`"USER"` / `"ASSISTANT"` /
// `"SYSTEM"`) — Jackson serialises enums by name. We don't import
// {@code ChatRole} from `@vance/generated` here because it is generated
// as a *numeric* enum, which makes Vue's runtime prop-type check
// expect a Number and warn on every incoming string. Treat the role
// as a plain string at the component boundary instead.
type RoleName = 'USER' | 'ASSISTANT' | 'SYSTEM';

const props = withDefaults(defineProps<{
  role: RoleName | string;
  content: string;
  /**
   * The model's reasoning ("thinking") text for ASSISTANT messages
   * (from {@code ChatMessageDto.thinking}, or the live-streamed
   * reasoning side-channel on a draft). Rendered as a "thoughts"
   * section above the answer — auto-expanded while {@code streaming},
   * collapsed once committed. Absent for models without reasoning
   * markup and for non-ASSISTANT roles.
   */
  thinking?: string | null;
  /** ISO string or epoch-millis number — both rendered as relative/local. */
  createdAt?: string | number | Date;
  /** True if the bubble is still streaming (no canonical message yet). */
  streaming?: boolean;
  /**
   * True for sub-process (worker) chat echoes — recipes spawned by the
   * main chat (e.g. {@code rezept-suche}). Renders compact, green, and
   * truncated to {@link #lineMaxChars} so the worker chatter doesn't
   * compete with the main thread for visual weight. Mirrors the foot
   * client's {@code worker()} channel.
   */
  worker?: boolean;
  /** Optional sub-process name shown as a prefix in worker mode. */
  processName?: string;
  /** Max characters for worker truncation (0 = disabled). Defaults to
   *  the env-configured {@code uiTheme.lineMaxChars}. */
  lineMaxChars?: number;
  /**
   * Optional structured metadata mirroring
   * {@code ChatMessageDto.meta} — typed side-channels such as
   * {@code actionType} or {@code kind}; unknown keys are ignored.
   */
  meta?: Record<string, unknown>;
  /**
   * Where this message stands in the conversation, for a {@code questions}
   * fence in it — whether the wizard may still send. Handed to the fence's
   * wizard through {@link QUESTIONS_CONTEXT_KEY}; without it the wizard is
   * read-only.
   */
  questionsContext?: QuestionsChatContext;
  /**
   * UserId of the message author for USER turns (from
   * {@code ChatMessageDto.senderUserId}). {@code null} for legacy rows
   * and for non-USER roles — those render the way they always have.
   * See planning/archive/multi-user-sessions.md §6.
   */
  senderUserId?: string | null;
  /** Display-name of the message author (from senderDisplayName). */
  senderDisplayName?: string | null;
  /**
   * Authenticated user of the current tab — used to decide whether a
   * USER bubble is "mine" (right-side / primary colour) or "someone
   * else's" (left-side / accent colour, with display-name header).
   */
  currentUserId?: string | null;
}>(), {
  worker: false,
  lineMaxChars: () => uiTheme.lineMaxChars,
  questionsContext: undefined,
});

provide(QUESTIONS_CONTEXT_KEY, toRef(props, 'questionsContext'));

/** Working-log note (meta.kind='interim') — engine loop narration like
 * "[redbull] round 11/12". Rendered dimmed: side-channel observability,
 * not a canonical turn answer (see workingLog.ts). */
const interimNote = computed(() => props.meta?.['kind'] === 'interim');

/**
 * Engine-action type from {@code meta.actionType}. Drives the
 * render-mode dispatch — see spec §11. Absent on USER messages,
 * fallback-text replies (LLM emitted raw text instead of an
 * arthur_action / eddie_action tool call), and legacy messages
 * persisted before the actionType tagging landed.
 */
const actionType = computed<string | null>(() => {
  const v = props.meta?.['actionType'];
  return typeof v === 'string' && v.trim() ? v.trim().toUpperCase() : null;
});

const isReject = computed(() => actionType.value === ACTION_TYPE_REJECT);
const isWait   = computed(() => actionType.value === ACTION_TYPE_WAIT);

const isUser = computed(() => props.role === 'USER');
const isAssistant = computed(() => props.role === 'ASSISTANT');
const isSystem = computed(() => props.role === 'SYSTEM');

/**
 * Reasoning ("thoughts") present on this bubble — for ASSISTANT
 * messages that carried reasoning markup, including the draft's
 * live-streamed reasoning before the answer content arrives.
 */
const hasThinking = computed<boolean>(() =>
  isAssistant.value && (props.thinking?.trim().length ?? 0) > 0,
);

/**
 * Multi-user awareness — see planning/archive/multi-user-sessions.md §6.
 *
 * - {@code isOtherUser} is true for USER bubbles that another
 *   participant wrote (their {@code senderUserId} differs from the
 *   current tab's authenticated user). Legacy rows without
 *   {@code senderUserId} stay treated as "mine" for backward
 *   compatibility — they predate the multi-user wiring.
 * - {@code otherDisplayName} is the label rendered above the
 *   foreign-user bubble.
 */
const isOtherUser = computed(() => {
  if (!isUser.value) return false;
  const sender = props.senderUserId;
  if (!sender) return false;
  const me = props.currentUserId;
  if (!me) return false;
  return sender !== me;
});

const otherDisplayName = computed<string>(() => {
  const name = props.senderDisplayName;
  if (name && name.trim()) return name;
  return props.senderUserId ?? '';
});

/**
 * Deterministic accent colour per author so the same participant
 * keeps the same chip across the session. Mirrors the palette used
 * by {@code SessionParticipants.vue}.
 */
const PALETTE = [
  '#ef4444', '#f97316', '#f59e0b', '#84cc16',
  '#22c55e', '#14b8a6', '#06b6d4', '#3b82f6',
  '#6366f1', '#8b5cf6', '#a855f7', '#ec4899',
];

const otherUserColour = computed<string>(() => {
  const userId = props.senderUserId ?? '';
  let hash = 0;
  for (let i = 0; i < userId.length; i++) {
    hash = ((hash << 5) - hash + userId.charCodeAt(i)) | 0;
  }
  return PALETTE[Math.abs(hash) % PALETTE.length];
});

/**
 * True when the message contains rich-content artifacts (fenced code
 * blocks with a kind tag, or {@code vance:} Markdown links). Such
 * messages get a full-width bubble so the {@code <KindBox>} canvas
 * (mindmap, table, graph, PDF preview, …) is readable rather than
 * squeezed into the chat's default {@code max-w-[85%]}. See
 * specification/public/inline-and-embedded-content.md §11.6.
 */
const hasRichContent = computed<boolean>(() => {
  const src = props.content;
  if (!src) return false;
  // Fenced block with non-empty lang tag (the kind discriminator).
  if (/^ {0,3}```[A-Za-z][\w-]*/m.test(src)) return true;
  // Markdown link or image with vance: URI.
  if (/!?\[[^\]]*\]\(vance:/.test(src)) return true;
  return false;
});

/**
 * Display-form of the message body. Replaces the engine-internal
 * "--- BEGIN/END CHILD REPLY ---" framing that
 * {@code ParentNotificationListener.enrichWithLastReply} emits in
 * {@code <process-event>} markers with compact visual chevrons
 * (>>>> / <<<<). Also drops the diagnostic lead-in line that
 * accompanies the BEGIN marker. New RELAY-output is already stripped
 * server-side by Arthur/Eddie's {@code unwrapChildReply}; this is
 * the safety net for historical chat-messages and for any fallback
 * paths where the LLM regurgitates the marker as content.
 */
const displayContent = computed<string>(() => {
  const src = props.content;
  if (!src) return '';
  return src
    .replace(/Last assistant reply from this child \(verbatim\):\s*\n?/g, '')
    .replace(/\n?-{3,}\s*BEGIN CHILD REPLY\s*-{3,}\n?/g, '\n\n>>>>\n')
    .replace(/\n?-{3,}\s*END CHILD REPLY\s*-{3,}\n?/g, '\n<<<<\n\n');
});

const workerText = computed<string>(() => {
  if (!props.worker) return '';
  const max = props.lineMaxChars;
  // Collapse newlines so a long multi-line worker reply stays one
  // visual row — the user only needs the gist; full content is in
  // the engine's own log if they want detail.
  const flat = props.content.replace(/\s+/g, ' ').trim();
  if (max <= 0 || flat.length <= max) return flat;
  return flat.slice(0, Math.max(0, max - 3)) + '...';
});

const formatted = computed<string>(() => {
  if (!props.createdAt) return '';
  const d = props.createdAt instanceof Date ? props.createdAt : new Date(props.createdAt);
  if (isNaN(d.getTime())) return '';
  return d.toLocaleTimeString();
});

// Inline-style overrides from env. Resolved at module load (Vite
// inlines `import.meta.env` at build time), so these don't need to
// be reactive.
const workerStyle = computed(() => paletteStyle(uiTheme.worker));
const userStyle = computed(() => paletteStyle(uiTheme.user));
const assistantStyle = computed(() => paletteStyle(uiTheme.assistant));
const systemStyle = computed(() => paletteStyle(uiTheme.system));

const bubbleStyle = computed(() => {
  if (isUser.value) return userStyle.value;
  if (isAssistant.value) return assistantStyle.value;
  if (isSystem.value) return systemStyle.value;
  return null;
});

const { t: _ } = useI18n();

/**
 * Show the hover-Copy affordance on regular USER/ASSISTANT bubbles with
 * non-empty content. WAIT and REJECT bubbles render their own
 * surface (progress dots / refusal tone) — adding a copy
 * shortcut on top of those would muddy the visual contract.
 */
const canCopyContent = computed(() =>
  !props.worker
  && (isUser.value || isAssistant.value)
  && !isWait.value
  && !isReject.value
  && (props.content?.trim().length ?? 0) > 0,
);

const copyJustHappened = ref(false);
let copyFeedbackTimer: ReturnType<typeof setTimeout> | null = null;

async function onCopyMarkdown(): Promise<void> {
  if (!props.content) return;
  if (typeof navigator === 'undefined' || !navigator.clipboard) return;
  try {
    await navigator.clipboard.writeText(props.content);
    copyJustHappened.value = true;
    if (copyFeedbackTimer) clearTimeout(copyFeedbackTimer);
    copyFeedbackTimer = setTimeout(() => {
      copyJustHappened.value = false;
      copyFeedbackTimer = null;
    }, 1500);
  } catch {
    // Browser blocked clipboard access — fail silently; the user gets
    // no badge and can fall back to manual selection.
  }
}
</script>

<template>
  <!-- Worker-channel echo: compact one-liner, no markdown render.
       Default colour is the `--v-success` token; an env-defined fg
       override (`VITE_VANCE_COLOR_WORKER`) wins via inline style. -->
  <div v-if="worker" class="flex justify-start">
    <div
      class="max-w-[85%] text-xs truncate flex items-center gap-2"
      :class="workerStyle ? '' : 'text-(--v-success)'"
      :style="workerStyle ?? undefined"
    >
      <span class="font-mono opacity-70">[{{ processName ?? '?' }} · {{ String(role).toLowerCase() }}]</span>
      <span class="truncate">{{ workerText }}</span>
      <span v-if="streaming" class="inline-block w-1.5 h-1.5 rounded-full bg-(--v-success) animate-pulse shrink-0" />
    </div>
  </div>

  <div
    v-else
    class="flex"
    :class="[
      /* Inert chat-theme hooks (no styling of their own): a session
       * theme scopes its rules under .chat-theme (see ChatTheme.vue),
       * and these classes are the stable per-role anchors it can
       * target — msg-user / msg-assistant / msg-system. */
      `msg-row msg-${String(role).toLowerCase()}`,
      (isUser && !isOtherUser) ? 'justify-end' : 'justify-start',
    ]"
  >
    <div
      class="rounded-2xl px-4 py-2.5 shadow-sm relative group"
      :class="[
        interimNote ? 'opacity-60 text-sm' : '',
        hasRichContent ? 'w-full' : 'max-w-[85%]',
        bubbleStyle ? '' : (isOtherUser ? 'text-(--v-accent-on)' : ''),
        bubbleStyle ? '' : (isUser && !isOtherUser ? 'bg-primary text-primary-content' : ''),
        bubbleStyle ? '' : (isAssistant ? 'bg-base-100 border border-base-300' : ''),
        bubbleStyle ? '' : (isSystem ? 'bg-base-200 text-sm italic opacity-80' : ''),
      ]"
      :style="isOtherUser && !bubbleStyle
        ? { backgroundColor: otherUserColour }
        : (bubbleStyle ?? undefined)"
    >
      <button
        v-if="canCopyContent"
        type="button"
        class="mb-copy-btn no-print"
        :class="copyJustHappened ? 'mb-copy-btn--done' : ''"
        :title="copyJustHappened
          ? (_?.('chat.bubble.copyDone') ?? 'Copied')
          : (_?.('chat.bubble.copy') ?? 'Copy as Markdown')"
        :aria-label="copyJustHappened
          ? (_?.('chat.bubble.copyDone') ?? 'Copied')
          : (_?.('chat.bubble.copy') ?? 'Copy as Markdown')"
        @click="onCopyMarkdown"
      ><VIcon :name="copyJustHappened ? 'check' : 'copy'" /></button>
      <div
        v-if="isOtherUser"
        class="text-xs font-semibold mb-1 flex items-center gap-2 opacity-95"
      >
        <span>{{ otherDisplayName }}</span>
        <span v-if="formatted" class="opacity-70 font-normal">· {{ formatted }}</span>
      </div>
      <div
        v-else-if="!isUser"
        class="text-xs opacity-60 mb-1 flex items-center gap-2"
      >
        <span>{{ String(role).toLowerCase() }}</span>
        <span v-if="streaming" class="inline-block w-1.5 h-1.5 rounded-full bg-(--v-success) animate-pulse" />
        <span v-if="formatted" class="opacity-60">· {{ formatted }}</span>
      </div>
      <!-- Reasoning ("thoughts") — collapsed by default. Present only on
           the final ASSISTANT message; the raw narration the model
           streamed live is captured + persisted server-side verbatim
           (see web-ui.md §6.5) so it stays reviewable after the stream
           ends. Rendered verbatim (not Markdown) to preserve the raw
           thoughts exactly, including any <think> markup. -->
      <details v-if="hasThinking" class="mb-thinking" :open="streaming">
        <summary class="mb-thinking-summary">
          <VIcon name="thinking" class="inline-block align-text-bottom" />
          {{ _?.('chat.bubble.thoughts') ?? 'Gedanken' }}
        </summary>
        <pre class="mb-thinking-body">{{ thinking }}</pre>
      </details>
      <!-- WAIT — async work in flight; show only a thin status line, no
           full bubble payload. -->
      <div v-if="isWait" class="text-xs italic opacity-70">
        <span class="inline-block w-1.5 h-1.5 rounded-full bg-(--v-warning) animate-pulse mr-2" />
        {{ displayContent }}
      </div>
      <!-- REJECT — out-of-scope refusal; render in muted/warning tone. -->
      <div v-else-if="isReject" class="text-sm italic opacity-80">
        <MarkdownView :source="displayContent" />
      </div>
      <!-- ANSWER / RELAY / untagged: default Markdown rendering. -->
      <MarkdownView v-else :source="displayContent" />
    </div>
  </div>
</template>

<style scoped>
/* The reference sits under the message, separated by a hairline that
   inherits the bubble's own colour — a fixed grey would be invisible on
   the primary-coloured "my message" bubble and harsh on the light one. */

.mb-copy-btn {
  position: absolute;
  top: 0.25rem;
  right: 0.25rem;
  border: none;
  background: color-mix(in oklab, var(--color-base-100) 80%, transparent);
  backdrop-filter: blur(2px);
  cursor: pointer;
  font-size: 0.85rem;
  line-height: 1;
  padding: 0.2rem 0.4rem;
  border-radius: 0.3rem;
  opacity: 0;
  transition: opacity 120ms ease-out, background 120ms ease-out;
  color: var(--color-base-content);
  z-index: 1;
}
.group:hover .mb-copy-btn,
.mb-copy-btn:focus-visible {
  opacity: 0.85;
}
.mb-copy-btn:hover {
  opacity: 1;
  background: var(--color-base-100);
}
.mb-copy-btn--done {
  opacity: 1 !important;
  color: var(--color-success);
}
.mb-thinking {
  margin-bottom: 0.5rem;
  border-left: 2px solid color-mix(in oklab, var(--color-base-content) 20%, transparent);
  padding-left: 0.6rem;
}
.mb-thinking-summary {
  cursor: pointer;
  font-size: 0.75rem;
  opacity: 0.6;
  user-select: none;
  list-style: none;
}
.mb-thinking-summary:hover {
  opacity: 0.85;
}
.mb-thinking-body {
  margin-top: 0.35rem;
  font-size: 0.8rem;
  opacity: 0.75;
  white-space: pre-wrap;
  word-break: break-word;
  font-family: inherit;
  margin-bottom: 0;
}
</style>
