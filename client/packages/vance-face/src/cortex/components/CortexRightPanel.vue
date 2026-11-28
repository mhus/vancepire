<script setup lang="ts">
/**
 * Cortex right-panel container. Switches between Chat, Discussion and Help.
 *
 * <p>Chat is the agent conversation (CortexChatPanel — owns WS session,
 * tool service attachment, message stream). Help shows per-document
 * markdown loaded from the brain's bundled help files; the path is
 * derived from the active document's binding (see {@link resolveHelpPath}).
 *
 * <p>The chat panel stays mounted across tab switches (keep-alive) so
 * its WebSocket and message buffer survive when the user peeks at Help.
 * The help panel can re-mount cheaply — it's just a markdown render.
 *
 * <p>Discussion (threads whose object is the open document) is kept mounted for
 * a different reason than Chat: it holds a two-level position (list vs. one
 * thread open), and remounting would throw the reader back to the list every
 * time they glanced at another tab.
 */
import { computed, ref } from 'vue';
import type { CortexDocument } from '../types';
import { resolveHelpPath } from '../help';
import CortexChatPanel from './CortexChatPanel.vue';
import SessionPickerPanel from '@/components/SessionPickerPanel.vue';
import CortexThreadsPanel from './CortexThreadsPanel.vue';
import CortexHelpPanel from './CortexHelpPanel.vue';
import type { CortexClientToolService } from '../clientToolService';
import type { ChatPanelToolService } from '@/chat/ChatSidePanel.vue';

interface Props {
  /**
   * The bound session, or {@code null} when none is. The tabs exist either way:
   * the panel's identity is the tab strip, and Discussion is about the open
   * document, not about a conversation. Before this the whole strip only
   * appeared once a session was bound, which made the document's own
   * discussions unreachable until you happened to start a chat.
   */
  sessionId: string | null;
  projectId: string;
  toolService?: CortexClientToolService | null;
  /** Facelift desktop agent tools — attached by the chat panel on the
   *  same socket/bind lifecycle; absent outside the desktop app. */
  desktopToolService?: ChatPanelToolService | null;
  activeDocument: CortexDocument | null;
  boundDocumentId?: string | null;
}

const props = defineProps<Props>();

const emit = defineEmits<{
  /** A session was picked in the Chat tab's picker. */
  (e: 'open-session', sessionId: string): void;
}>();

type RightTab = 'chat' | 'threads' | 'help';
const activeTab = ref<RightTab>('chat');

const helpPath = computed<string | null>(() => resolveHelpPath(props.activeDocument));

</script>

<template>
  <div class="h-full flex flex-col min-h-0">
    <div
      class="flex items-stretch border-b border-base-300 bg-base-200 text-sm shrink-0"
      role="tablist"
      :aria-label="$t('cortex.rightPanel.title')"
    >
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'chat'"
        class="px-4 py-1.5 border-r border-base-300"
        :class="activeTab === 'chat' ? 'bg-base-100 font-semibold' : 'opacity-70 hover:bg-base-100/40'"
        @click="activeTab = 'chat'"
      >{{ $t('cortex.rightPanel.chat') }}</button>
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'threads'"
        class="px-4 py-1.5 border-r border-base-300"
        :class="activeTab === 'threads' ? 'bg-base-100 font-semibold' : 'opacity-70 hover:bg-base-100/40'"
        @click="activeTab = 'threads'"
      >{{ $t('cortexThreads.tab') }}</button>
      <button
        type="button"
        role="tab"
        :aria-selected="activeTab === 'help'"
        class="px-4 py-1.5"
        :class="activeTab === 'help' ? 'bg-base-100 font-semibold' : 'opacity-70 hover:bg-base-100/40'"
        @click="activeTab = 'help'"
      >{{ $t('cortex.rightPanel.help') }}</button>
    </div>
    <div class="flex-1 min-h-0">
      <!-- v-show keeps the chat panel mounted while the user is on the
           Help tab, preserving its WS state + message buffer. -->
      <div v-show="activeTab === 'chat'" class="h-full">
        <!-- Keyed on the session, because binding the WS happens in the
             panel's `onMounted` and releasing it in `onBeforeUnmount`. Without
             the key, switching from one session straight to another would keep
             the same instance and neither would run — the panel would show
             session B while the socket stayed bound to A. Entering and leaving
             a chat work without it (null ↔ id mounts and unmounts on their
             own); this covers the third case. -->
        <CortexChatPanel
          v-if="sessionId"
          :key="sessionId"
          :session-id="sessionId"
          :project-id="projectId"
          :tool-service="toolService ?? null"
          :desktop-tool-service="desktopToolService ?? null"
          :bound-document-id="boundDocumentId ?? null"
        />
        <SessionPickerPanel
          v-else
          :project-id="projectId"
          @open-session="(id: string) => emit('open-session', id)"
        />
      </div>
      <!-- Kept mounted (the panel holds a two-level position), so it is told
           when it is on screen: everything it fetches follows the document in
           the foreground, and doing that behind a hidden tab is work for
           nobody. -->
      <div v-show="activeTab === 'threads'" class="h-full">
        <CortexThreadsPanel
          :active-document="activeDocument"
          :visible="activeTab === 'threads'"
        />
      </div>
      <div v-show="activeTab === 'help'" class="h-full">
        <CortexHelpPanel :help-path="helpPath" />
      </div>
    </div>
  </div>
</template>
