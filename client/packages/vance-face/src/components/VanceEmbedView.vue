<script setup lang="ts">
/**
 * Tiny wrapper around {@link EmbeddedKindBox} that takes a raw
 * {@code vance:} URI string and parses it into an {@link EmbedRef}
 * internally. Designed to be {@code provide}d to deeply-nested
 * Module-Federation remotes (the canvas editor's {@code vanceEmbed}
 * NodeView) so they can render embeds without depending on
 * vance-face's parser at compile time.
 *
 * Spec: specification/public/inline-and-embedded-content.md §11.
 */
import { computed } from 'vue';
import EmbeddedKindBox from './EmbeddedKindBox.vue';
import {
  parseVanceUri,
  referrerDirOf,
  VanceUriParseError,
} from '@/kindRenderers/parseVanceUri';
import { useDocumentReferrer } from './documentReferrer';

const props = defineProps<{ uri: string }>();

// The URI was authored inside a document (a workpage embed block, a
// canvas node), so a rootless one means "next to that document".
const referrerPath = useDocumentReferrer();

const parsed = computed(() => {
  try {
    return parseVanceUri(props.uri, {
      text: '',
      imageStyle: false,
      referrerDir: referrerDirOf(referrerPath.value),
    });
  } catch (e) {
    if (e instanceof VanceUriParseError) return null;
    throw e;
  }
});
</script>

<template>
  <EmbeddedKindBox v-if="parsed" :embed-ref="parsed" />
  <div v-else class="vance-embed-view__invalid">Invalid embed URI: {{ uri }}</div>
</template>

<style scoped>
.vance-embed-view__invalid {
  padding: 0.5rem;
  font-size: 0.85rem;
  color: var(--color-error);
  font-family: monospace;
}
</style>
