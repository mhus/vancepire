<script setup lang="ts">
import { computed } from 'vue';
import type {
  BoundDocSelection,
  DocumentDto,
} from '@vance/generated';
import ChatSidePanel from '@/chat/ChatSidePanel.vue';
import type { ComposerCurrentFileSource } from '@/chat/ChatComposer.vue';
import { useCortexStore } from '../stores/cortexStore';
import type { CortexClientToolService } from '../clientToolService';
import type { ChatPanelToolService } from '@/chat/ChatSidePanel.vue';
import { navigateTo } from '@/platform/navigate';

/**
 * Cortex's half of the chat side panel: everything the conversation should
 * know about the document the user is looking at.
 *
 * <p>The session bind, the takeover states and the ChatView/ChatComposer pair
 * live in {@code ChatSidePanel} — shared with the inbox, which has no
 * documents and therefore passes none of this. What is left here is exactly
 * the Cortex-store reads.
 */

interface Props {
  sessionId: string;
  projectId: string;
  /**
   * Owned by the parent app — single instance for the lifetime of the
   * Cortex view.
   */
  toolService?: CortexClientToolService | null;
  /** Facelift desktop agent tools — attached on the same socket/bind
   *  lifecycle as {@link toolService}; absent outside the desktop app. */
  desktopToolService?: ChatPanelToolService | null;
  /**
   * Document currently bound to the chat (the `bind file` affordance,
   * owned by EditorApp).
   */
  boundDocumentId?: string | null;
}

const props = defineProps<Props>();

const cortexStore = useCortexStore();

/**
 * Surfaces the Cortex active tab as a one-click chat attachment. Reactive,
 * so the composer's dropdown label always reflects what the user is
 * currently looking at in the main editor. {@code null} when no tab is
 * open (Cortex starts blank for fresh sessions) — the composer then
 * falls back to the plain native file-picker UX.
 */
const currentFileSource = computed<ComposerCurrentFileSource | null>(() => {
  const tab = cortexStore.activeTab;
  if (!tab) return null;
  return { documentId: tab.id, label: tab.path };
});

/**
 * Per-turn text-selection hint forwarded to the brain via
 * {@code ProcessSteerRequest.boundDocSelection}. Only surfaced when the
 * user's current selection lives inside the document that is actually
 * bound to the chat this turn — otherwise the range would point into a
 * file the agent isn't being shown. Only the {@code from}/{@code to}
 * range travels; the model reads the selected text on demand via
 * {@code doc_get_selection}.
 */
const boundDocSelection = computed<BoundDocSelection | null>(() => {
  const boundId = props.boundDocumentId ?? null;
  if (!boundId) return null;
  const sel = cortexStore.currentSelection;
  if (!sel || sel.docId !== boundId) return null;
  if (sel.from === sel.to) return null;
  return { from: sel.from, to: sel.to };
});



function onLeave(): void {
  // ChatView emits 'leave' when the user archives/deletes the session
  // via SessionHeader. Bounce back to /chat so they can pick a
  // different session — Cortex without a session has nothing to do.
  navigateTo('/chat');
}

/**
 * Open the freshly-saved conversation-export document as a Cortex tab so
 * the user can rename/move it without leaving the editor. The chat-side
 * banner (rendered inside ChatView) still shows the success path; this
 * handler just adds the "open it" affordance that's unique to Cortex.
 */
async function onConversationExported(
  payload: { documentId: string; document: DocumentDto },
): Promise<void> {
  try {
    await cortexStore.openFile(payload.documentId);
  } catch (e) {
    console.warn('Failed to open exported conversation in Cortex', e);
  }
}
</script>

<template>
  <ChatSidePanel
    :session-id="sessionId"
    :project-id="projectId"
    :tool-service="toolService ?? null"
    :desktop-tool-service="desktopToolService ?? null"
    :bound-document-id="boundDocumentId ?? null"
    :bound-doc-selection="boundDocSelection"
    :current-file-source="currentFileSource"
    :draft-key="`cortex:${sessionId}`"
    @leave="onLeave"
    @conversation-exported="onConversationExported"
  />
</template>
