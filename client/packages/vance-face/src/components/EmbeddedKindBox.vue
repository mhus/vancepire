<script setup lang="ts">
/**
 * Wrapper around {@link KindBox} for the embedded channel —
 * Markdown links / images with {@code vance:} URI.
 *
 * Default actions (spec §4 + §11.6):
 *   - Copy (primary) — Document source-content to clipboard
 *   - Open (primary) — navigate to the Document editor
 *   - Download (secondary) — original-file blob
 *
 * Renderer comes from {@link kindRegistry}, keyed on the effective
 * kind (kindHint first-paint, then verified against the loaded
 * Document's metadata).
 */
import { computed, inject, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { navigateTo } from '@/platform/navigate';
import KindBox from './KindBox.vue';
import { VIconButton } from '@vance/components';
import MarkdownView from './MarkdownView.vue';
import { kindIcon, kindLabel, resolveRenderer } from '@/kindRenderers/registry';
import { useDocumentRefStore } from '@/kindViews/documentRefStore';
import type { EmbedRef } from '@/kindRenderers/parseVanceUri';
import { onDocumentChanged } from '@/ws/wsConnectionStore';
import { VANCE_LINK_HANDLER_KEY } from './vanceLinkHandler';
import { provideDocumentReferrer } from './documentReferrer';

interface Props {
  embedRef: EmbedRef;
}

const props = defineProps<Props>();

const store = useDocumentRefStore();
const doc = ref<Awaited<ReturnType<typeof store.resolve>> | null>(null);
const loadError = ref<string | null>(null);
// Same interception protocol as the inline-anchor path in MarkdownView:
// a host (Cortex) can provide a handler to take ownership of plain
// "Open" clicks and render the document in-place instead of letting us
// jump to /documents.
const vanceLinkHandler = inject(VANCE_LINK_HANDLER_KEY, null);

// Embedded content brings its own base for relative references: a link
// inside the embedded document means "next to *that* document", not next
// to the one that embedded it. Declared from the ref rather than the
// loaded doc so it is right before the fetch returns — and it is the
// resolved path, so it already carries the host's own base.
//
// Only the path travels, not the project: a relative reference inside a
// document embedded from *another* project still resolves in the current
// one. Carrying the project too would need a second channel, and the
// case (cross-project embed whose content links relatively) has no
// caller yet — noted here so it is a known gap rather than a surprise.
provideDocumentReferrer(computed(() => props.embedRef.path));

/**
 * Media kinds where the link/image source path (or explicit `?kind=`
 * hint) is authoritative over a generic `doc.kind` from the resolver.
 * Rationale: `![alt](foo.png)` is a user-visible commitment to
 * render foo.png as an image; if the document store classified the
 * underlying file as a plain `document`, we still want the inline
 * preview rather than a generic doc card. The spec's "doc.kind wins"
 * rule (§3.3) targets *structured* kinds (mindmap, sheet, …) where
 * the document carries domain semantics the hint can't predict — for
 * raw media the file extension is the ground truth.
 */
const MEDIA_KIND_HINTS = new Set(['image', 'svg', 'audio', 'video', 'pdf']);

const effectiveKind = computed<string>(() => {
  const hint = props.embedRef.kindHint;
  if (hint && MEDIA_KIND_HINTS.has(hint)) return hint;
  // Loaded doc kind wins over hint (§3.3 conflict-resolution).
  return (doc.value?.kind ?? hint ?? 'document').toLowerCase();
});

const renderer = computed(() => resolveRenderer(effectiveKind.value, 'embedded'));

// Textual kinds have no structured embedded renderer — instead of a bare
// card, render their body as Markdown inline (a `kind: text`/`markdown` doc
// like a computed `durchschnitt.md` is far more useful shown than linked).
const TEXTUAL_KINDS = new Set(['text', 'markdown', 'md', 'plain']);
const textBody = computed<string | null>(() => {
  if (renderer.value || !doc.value) return null;
  if (!TEXTUAL_KINDS.has(effectiveKind.value)) return null;
  return doc.value.inlineText ?? '';
});
const label = computed(() => kindLabel(effectiveKind.value));
const icon = computed(() => kindIcon(effectiveKind.value));
const title = computed(() => doc.value?.title ?? props.embedRef.text ?? props.embedRef.path);

async function load() {
  loadError.value = null;
  try {
    doc.value = await store.resolve(props.embedRef);
  } catch (e) {
    loadError.value = (e as Error).message;
  }
}

/**
 * Auto-refresh: when a {@code documents.changed} frame arrives for this
 * embed's path (delivered whenever any subscription — e.g. a folder-bound
 * app's prefix subscription — covers it), drop the cached snapshot and
 * re-resolve so the rendered content reflects the new file. Without the
 * cache-invalidate the store would hand back the stale snapshot. This is
 * what makes a workspace form's onSave recompute show up live in an
 * embedded diagram.
 */
function reloadFresh() {
  const project = props.embedRef.project ?? store.currentProject;
  if (project) store.invalidate(project, props.embedRef.path);
  void load();
}

let unsubscribeChanged: (() => void) | null = null;
function subscribeChanged(path: string) {
  unsubscribeChanged?.();
  unsubscribeChanged = onDocumentChanged(path, reloadFresh);
}

onMounted(() => {
  subscribeChanged(props.embedRef.path);
  void load();
});
watch(() => props.embedRef.path, (path) => {
  subscribeChanged(path);
  reloadFresh();
});
onBeforeUnmount(() => unsubscribeChanged?.());

function onCopy(): void {
  if (typeof navigator === 'undefined' || !navigator.clipboard) return;
  if (doc.value?.inlineText != null) {
    void navigator.clipboard.writeText(doc.value.inlineText);
  } else {
    // Fall back to URI when content isn't loaded yet / is binary.
    void navigator.clipboard.writeText(props.embedRef.raw);
  }
}

async function onOpen(event?: MouseEvent): Promise<void> {
  // Mirror the inline-link path in MarkdownView: deep-link into the
  // documents editor via the resolved document id. Without an id
  // (resolve failed) we can't navigate — keep the user where they are.
  const documentId = doc.value?.id;
  if (!documentId) return;
  const projectId = props.embedRef.project ?? doc.value?.projectId;
  if (!projectId) return;
  const newTab = !!event && (event.metaKey || event.ctrlKey || event.shiftKey);
  // Plain click: give an injected host (Cortex) a chance to open the
  // document in-place. Modifier-click bypasses the handler so the user
  // can always escape into a real browser tab.
  if (vanceLinkHandler && !newTab) {
    try {
      const handled = await vanceLinkHandler({
        documentId,
        projectId,
        embedRef: props.embedRef,
        newTab,
      });
      if (handled) return;
    } catch (e) {
      console.warn('EmbeddedKindBox: vance link handler threw', e);
      // Fall through to default navigation rather than swallow.
    }
  }
  const url = `/cortex?project=${encodeURIComponent(projectId)}`
    + `&doc=${encodeURIComponent(documentId)}`;
  if (newTab) {
    window.open(url, '_blank', 'noopener');
  } else {
    navigateTo(url);
  }
}

function onDownload(): void {
  // Without a content-bearing REST endpoint surfaced via the store
  // we fall back to opening the document editor where the user can
  // download from the raw tab.
  onOpen();
}
</script>

<template>
  <KindBox
    :kind="effectiveKind"
    :label="label"
    :icon="icon"
    :title="title"
  >
    <template #actions>
      <VIconButton icon="copy" size="sm" :label="$t?.('chat.kindBox.copy') ?? 'Copy'" @click="onCopy" />
      <VIconButton icon="open-in-app" size="sm" :label="$t?.('chat.kindBox.open') ?? 'Open'" @click="(e: MouseEvent) => onOpen(e)" />
      <VIconButton icon="download" size="sm" :label="$t?.('chat.kindBox.download') ?? 'Download'" @click="onDownload" />
    </template>

    <div v-if="loadError" class="kbx-error">
      {{ loadError }}
    </div>
    <div v-else-if="!doc" class="kbx-loading">
      <span class="kbx-skeleton" />
    </div>
    <component
      v-else-if="renderer"
      :is="renderer.embedded"
      mode="embedded"
      :document="doc"
      :embed-ref="embedRef"
    />
    <MarkdownView v-else-if="textBody != null" :source="textBody" />
    <div v-else class="kbx-fallback">
      <span class="opacity-70">{{ embedRef.path }}</span>
    </div>
  </KindBox>
</template>

<style scoped>
.kbx-act {
  border: none;
  background: transparent;
  cursor: pointer;
  font-size: 0.8rem;
  padding: 0.15rem 0.4rem;
  border-radius: 0.25rem;
  opacity: 0.7;
}
.kbx-act:hover {
  background: color-mix(in oklab, var(--color-base-content) 10%, transparent);
  opacity: 1;
}
.kbx-loading {
  display: flex;
  justify-content: center;
  padding: 1.5rem 0;
}
.kbx-skeleton {
  width: 100%;
  height: 4rem;
  background: linear-gradient(
    90deg,
    color-mix(in oklab, var(--color-base-content) 5%, transparent) 25%,
    color-mix(in oklab, var(--color-base-content) 12%, transparent) 50%,
    color-mix(in oklab, var(--color-base-content) 5%, transparent) 75%
  );
  background-size: 200% 100%;
  animation: kbx-shimmer 1.4s infinite;
  border-radius: 0.25rem;
}
@keyframes kbx-shimmer {
  0% { background-position: 200% 0; }
  100% { background-position: -200% 0; }
}
.kbx-error {
  color: var(--color-error);
  padding: 0.5rem;
  font-size: 0.85rem;
}
.kbx-fallback {
  padding: 0.5rem;
  font-size: 0.9rem;
}
</style>
