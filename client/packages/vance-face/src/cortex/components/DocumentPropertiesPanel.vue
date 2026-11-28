<script setup lang="ts">
/**
 * Collapsible Properties panel that lives between the document header
 * (path + Run/Validate/Slart buttons) and the body in DocumentTabShell.
 *
 * v1 surfaces:
 *  - Editable: name (rename — folder stays), title, tags
 *    (comma-separated), color, mime type
 *  - Read-only: path, kind, size, createdAt, createdBy, summary,
 *    front-matter headers
 *  - Nested: {@link DocumentArchives} for the versions list (uses the
 *    existing component as-is; restores re-fetch the doc into the tab).
 */
import { computed, ref, watch } from 'vue';
import { VAlert, VButton, VCheckbox, VColorPicker, VInput, VReviewBadge, VSelect } from '@/components';
import type { AccentColor, DocumentDto } from '@vance/generated';
import { ReviewDecision, ReviewOutcome, ReviewState, WriterRole } from '@vance/generated';
import { useI18n } from 'vue-i18n';
import DocumentArchives from '@/kindViews/DocumentArchives.vue';
import type { CortexDocument } from '../types';
import { useCortexStore } from '../stores/cortexStore';

const props = defineProps<{
  document: CortexDocument;
}>();

const store = useCortexStore();
const { t } = useI18n();

// Tab state for the property panel. Three tabs keep the growing set of
// fields compact: editable meta+lock (one Save button), read-only
// details, and the versions/archives list. Persisted per browser tab in
// sessionStorage — same pattern as propertiesOpen/notesOpen in the shell.
type PropTab = 'general' | 'review' | 'details' | 'versions';
const PROP_TAB_KEY = 'editor:propertiesTab';
function loadPropTab(): PropTab {
  try {
    const v = sessionStorage.getItem(PROP_TAB_KEY);
    if (v === 'review' || v === 'details' || v === 'versions') return v;
  } catch { /* sessionStorage unavailable */ }
  return 'general';
}
const activeTab = ref<PropTab>(loadPropTab());
// Lazy-mount the versions tab: DocumentArchives fetches on mount, so we
// only pay that network call once the user actually opens the tab. Once
// mounted it stays alive and self-reloads on doc switch via its own
// id-watcher.
const versionsMounted = ref(activeTab.value === 'versions');
watch(activeTab, (v) => {
  if (v === 'versions') versionsMounted.value = true;
  try {
    sessionStorage.setItem(PROP_TAB_KEY, v);
  } catch { /* sessionStorage unavailable */ }
});
// Labels resolved per render so a language switch reaches the tab strip.
const tabs = computed<Array<{ id: PropTab; label: string }>>(() => [
  { id: 'general', label: t('cortex.properties.tabGeneral') },
  { id: 'review', label: t('cortex.properties.tabReview') },
  { id: 'details', label: t('cortex.properties.tabDetails') },
  { id: 'versions', label: t('cortex.properties.tabVersions') },
]);

const editName = ref('');
const editTitle = ref('');
const editTags = ref('');
const editColor = ref<AccentColor | null>(null);
const editMime = ref<string>('');
const lockAi = ref(false);
const lockUser = ref(false);
const lockKit = ref(false);
const saving = ref(false);
const error = ref<string | null>(null);

const mimeOptions = computed(() => {
  const docGroup = t('documents.mime.groupDoc');
  const codeGroup = t('documents.mime.groupCode');
  const webGroup = t('documents.mime.groupWeb');
  const base = [
    { value: 'text/markdown', label: 'Markdown (.md)', group: docGroup },
    { value: 'text/plain', label: 'Plain text (.txt)', group: docGroup },
    { value: 'application/json', label: 'JSON', group: docGroup },
    { value: 'application/yaml', label: 'YAML', group: docGroup },
    { value: 'application/xml', label: 'XML', group: docGroup },
    { value: 'application/javascript', label: 'JavaScript (.js)', group: codeGroup },
    { value: 'application/typescript', label: 'TypeScript (.ts)', group: codeGroup },
    { value: 'text/x-python', label: 'Python (.py)', group: codeGroup },
    { value: 'application/x-sh', label: 'Bash / Shell (.sh)', group: codeGroup },
    { value: 'text/x-r', label: 'R (.r)', group: codeGroup },
    { value: 'text/x-java-source', label: 'Java (.java)', group: codeGroup },
    { value: 'application/sql', label: 'SQL', group: codeGroup },
    { value: 'text/x-tex', label: 'LaTeX (.tex, .sty, .cls, .ltx, .dtx)', group: codeGroup },
    { value: 'text/x-bibtex', label: 'BibTeX (.bib, .bst)', group: codeGroup },
    { value: 'text/html', label: 'HTML', group: webGroup },
    { value: 'text/css', label: 'CSS', group: webGroup },
  ];
  // Preserve the current mimeType if it's not in the curated list — the
  // user otherwise loses information just by opening the panel.
  const current = editMime.value;
  if (current && !base.some((o) => o.value === current)) {
    base.unshift({ value: current, label: current, group: docGroup });
  }
  return base;
});

// Seed editable fields whenever the document changes (tab switch or
// after a refresh). User edits in progress get overwritten — caller
// is expected to either save or close the panel before switching.
watch(
  () => props.document.id,
  () => {
    editName.value = props.document.name ?? '';
    editTitle.value = props.document.title ?? '';
    editTags.value = (props.document.tags ?? []).join(', ');
    editColor.value = props.document.color ?? null;
    editMime.value = props.document.mimeType ?? '';
    seedLockFlags();
    error.value = null;
  },
  { immediate: true },
);

// Also resync lock checkboxes when the doc's lockedFor changes from
// outside (e.g. an LLM tool toggled the lock while we have the tab open).
watch(
  () => props.document.lockedFor,
  () => seedLockFlags(),
  { deep: true },
);

function seedLockFlags(): void {
  const set = new Set(props.document.lockedFor ?? []);
  lockAi.value = set.has(WriterRole.AI);
  lockUser.value = set.has(WriterRole.USER);
  lockKit.value = set.has(WriterRole.KIT);
}

const isLockDirty = computed<boolean>(() => {
  const current = new Set(props.document.lockedFor ?? []);
  const desired = new Set<WriterRole>();
  if (lockAi.value) desired.add(WriterRole.AI);
  if (lockUser.value) desired.add(WriterRole.USER);
  if (lockKit.value) desired.add(WriterRole.KIT);
  if (current.size !== desired.size) return true;
  for (const r of current) if (!desired.has(r)) return true;
  return false;
});

const isDirty = computed<boolean>(() => {
  const nameNow = props.document.name ?? '';
  const titleNow = props.document.title ?? '';
  const tagsNow = (props.document.tags ?? []).join(', ');
  const colorNow = props.document.color ?? null;
  const mimeNow = props.document.mimeType ?? '';
  return (
    editName.value.trim() !== nameNow
    || editTitle.value !== titleNow
    || editTags.value !== tagsNow
    || editColor.value !== colorNow
    || editMime.value !== mimeNow
    || isLockDirty.value
  );
});

// Replace the trailing segment of the current document path with the
// edited name, keeping the folder unchanged. Returns null when the
// name didn't change, is empty, or contains a slash (the rename input
// is filename-only — moves go through a separate path edit, not this
// panel).
function buildRenamedPath(): string | null {
  const trimmed = editName.value.trim();
  if (!trimmed || trimmed === props.document.name) return null;
  if (trimmed.includes('/')) {
    throw new Error('Name must not contain "/" — use the path field to move the document.');
  }
  const path = props.document.path;
  const slash = path.lastIndexOf('/');
  return slash < 0 ? trimmed : `${path.substring(0, slash + 1)}${trimmed}`;
}

// Read-only front-matter / upload-inferred headers from
// {@code DocumentDocument.headers}. Sorted by key for stable display.
const headerEntries = computed<Array<[string, string]>>(() => {
  const map = props.document.headers ?? {};
  return Object.entries(map).sort(([a], [b]) => a.localeCompare(b));
});

function formatSize(bytes: number | null | undefined): string {
  if (bytes == null) return '—';
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  return `${(bytes / 1024 / 1024).toFixed(2)} MB`;
}

function formatDate(ms: number | null | undefined): string {
  if (!ms) return '—';
  return new Date(ms).toLocaleString();
}

async function onSave(): Promise<void> {
  saving.value = true;
  error.value = null;
  try {
    const tags = editTags.value
      .split(',')
      .map((s) => s.trim())
      .filter((s) => s.length > 0);
    const wasColor = props.document.color ?? null;
    const wasMime = props.document.mimeType ?? '';
    const body: import('../stores/cortexStore').MetaUpdateBody = {
      title: editTitle.value.trim() || null,
      tags,
    };
    if (editColor.value !== wasColor) {
      if (editColor.value === null) {
        body.clearColor = true;
      } else {
        body.color = editColor.value;
      }
    }
    if (editMime.value !== wasMime && editMime.value) {
      body.mimeType = editMime.value;
    }
    const renamedPath = buildRenamedPath();
    if (renamedPath !== null) {
      body.newPath = renamedPath;
    }
    // Lock update runs first — if the user is removing USER from the
    // lock so they can also rename in the same save, the rename below
    // would otherwise hit the lock check on the existing setting.
    if (isLockDirty.value) {
      const desired: WriterRole[] = [];
      if (lockAi.value) desired.push(WriterRole.AI);
      if (lockUser.value) desired.push(WriterRole.USER);
      if (lockKit.value) desired.push(WriterRole.KIT);
      await store.updateLock(props.document.id, desired);
    }
    // Only fire the meta update if something other than the lock changed.
    const metaDirty
      = editName.value.trim() !== (props.document.name ?? '')
      || editTitle.value !== (props.document.title ?? '')
      || editTags.value !== (props.document.tags ?? []).join(', ')
      || editColor.value !== wasColor
      || editMime.value !== wasMime;
    if (metaDirty) {
      await store.updateMeta(props.document.id, body);
    }
  } catch (e) {
    error.value = e instanceof Error ? e.message : 'Failed to save properties';
  } finally {
    saving.value = false;
  }
}

// DocumentArchives expects a DocumentDto — build a partial one from
// the CortexDocument. Only the {@code id} field is functionally
// consulted by the archives panel (load + restore go by id).
const dtoForArchives = computed<DocumentDto>(() => ({
  reviewState: props.document.reviewState ?? ReviewState.UNKNOWN,
  id: props.document.id,
  projectId: store.projectId ?? '',
  path: props.document.path,
  name: props.document.name,
  title: props.document.title ?? undefined,
  color: props.document.color ?? undefined,
  mimeType: props.document.mimeType ?? undefined,
  size: props.document.size ?? 0,
  tags: props.document.tags ?? [],
  createdAtMs: props.document.createdAtMs ?? undefined,
  createdBy: props.document.createdBy ?? undefined,
  inline: !!props.document.inlineText,
  inlineText: props.document.inlineText || undefined,
  kind: props.document.kind ?? undefined,
  headers: props.document.headers ?? {},
  autoSummary: props.document.autoSummary ?? false,
  summaryDirty: props.document.summaryDirty ?? false,
  summary: props.document.summary ?? undefined,
  notes: props.document.notes ?? {},
  lockedFor: props.document.lockedFor ?? [],
}));

// ── Review: a person approves or rejects the content ───────────
// Same endpoint as the bulk action in the documents list; here for the one open
// document. The tab's badge and this block refresh from the server on success.
const reviewComment = ref('');
const reviewBusy = ref(false);
const reviewError = ref<string | null>(null);

async function onReview(decision: ReviewDecision): Promise<void> {
  reviewBusy.value = true;
  reviewError.value = null;
  try {
    const result = await store.reviewDocument(props.document.id, decision, reviewComment.value);
    if (result.outcome === ReviewOutcome.DONE) {
      reviewComment.value = '';
    } else {
      reviewError.value = result.message
        ? `${t(`documents.reviewOutcome.${result.outcome}`)}: ${result.message}`
        : t(`documents.reviewOutcome.${result.outcome}`);
    }
  } catch (e) {
    reviewError.value = e instanceof Error ? e.message : String(e);
  } finally {
    reviewBusy.value = false;
  }
}

const reviewStateLabel = computed<string>(() =>
  t(`documents.review.${props.document.reviewState ?? ReviewState.UNKNOWN}`),
);

async function onRestored(): Promise<void> {
  // Re-pull the document so the body + meta in the tab match the
  // restored version.
  await store.reloadTab(props.document.id);
}

async function onCreated(created: DocumentDto): Promise<void> {
  // A version was restored into a new document — refresh the file list so
  // the new file shows up, then open it in its own tab.
  if (store.projectId) await store.loadList(store.projectId);
  await store.openFile(created.id);
}
</script>

<template>
  <div class="properties-panel border-b border-base-300 bg-base-100 px-3 py-2 text-xs">
    <!-- Tab bar. Hand-rolled buttons (not DaisyUI `tabs`, which is
         forbidden outside src/components/) — matches the header-strip
         button styling in DocumentTabShell. -->
    <div class="flex items-center gap-1 border-b border-base-300 mb-2 -mx-1 px-1">
      <button
        v-for="tab in tabs"
        :key="tab.id"
        type="button"
        class="px-2 py-1 rounded-t border-b-2 -mb-px transition-colors"
        :class="activeTab === tab.id
          ? 'border-primary opacity-100 font-medium'
          : 'border-transparent opacity-50 hover:opacity-80'"
        @click="activeTab = tab.id"
      >{{ tab.label }}</button>
    </div>

    <!-- Tab 1 — Eigenschaften: everything editable, one shared Save. -->
    <div v-show="activeTab === 'general'">
      <div class="grid grid-cols-2 gap-x-2 gap-y-1">
        <VInput
          v-model="editName"
          :label="$t('cortex.properties.name')"
          :placeholder="$t('cortex.properties.namePlaceholder')"
          :disabled="saving"
        />
        <VInput
          v-model="editTitle"
          :label="$t('cortex.properties.title')"
          :placeholder="$t('cortex.properties.titlePlaceholder')"
          :disabled="saving"
        />
        <VInput
          v-model="editTags"
          :label="$t('cortex.properties.tags')"
          :placeholder="$t('cortex.properties.tagsPlaceholder')"
          :disabled="saving"
        />
        <VSelect
          v-model="editMime"
          :options="mimeOptions"
          :label="$t('cortex.properties.mime')"
          :disabled="saving"
        />
        <div class="col-span-2">
          <VColorPicker
            v-model="editColor"
            :label="$t('cortex.properties.color')"
            allow-clear
            :disabled="saving"
          />
        </div>
      </div>

      <div class="mt-2 border-t border-base-300 pt-2">
        <div class="opacity-60 mb-1">{{ $t('cortex.properties.lock') }}</div>
        <div class="flex flex-wrap items-center gap-x-4 gap-y-1">
          <span :title="$t('cortex.properties.lockAiTitle')">
            <VCheckbox v-model="lockAi" :label="$t('cortex.properties.lockAi')" :disabled="saving" />
          </span>
          <span :title="$t('cortex.properties.lockUserTitle')">
            <VCheckbox
              v-model="lockUser"
              :label="$t('cortex.properties.lockUser')"
              :disabled="saving"
            />
          </span>
          <span :title="$t('cortex.properties.lockKitTitle')">
            <VCheckbox
              v-model="lockKit"
              :label="$t('cortex.properties.lockKit')"
              :disabled="saving"
            />
          </span>
        </div>
      </div>

      <VAlert v-if="error" variant="error" class="mt-2">{{ error }}</VAlert>

      <div class="mt-2 flex justify-end">
        <VButton
          size="sm"
          variant="primary"
          :disabled="!isDirty"
          :loading="saving"
          @click="onSave"
        >{{ $t('cortex.properties.save') }}</VButton>
      </div>
    </div>

    <!-- Tab — Review: who last wrote the content, and a person approves or
         rejects it. Separate from the editable fields: it acts at once and
         does not wait for the Save button. -->
    <div v-show="activeTab === 'review'">
      <div>
        <div class="flex items-center gap-2">
          <VReviewBadge :review-state="document.reviewState" />
          <span>{{ reviewStateLabel }}</span>
        </div>
        <div v-if="document.review" class="mt-1 opacity-70">
          {{ $t('cortex.properties.reviewLast', {
            by: document.review.reviewedBy ?? '—',
            at: formatDate(document.review.reviewedAtMs),
          }) }}
          <span v-if="document.review.comment"> — {{ document.review.comment }}</span>
        </div>
        <div class="mt-1 flex flex-wrap items-end gap-2">
          <div class="flex-1 min-w-[10rem]">
            <VInput
              v-model="reviewComment"
              :placeholder="$t('cortex.properties.reviewCommentPlaceholder')"
              :disabled="reviewBusy"
            />
          </div>
          <VButton
            size="sm"
            variant="primary"
            icon="check"
            :loading="reviewBusy"
            @click="onReview(ReviewDecision.APPROVE)"
          >{{ $t('cortex.properties.reviewApprove') }}</VButton>
          <VButton
            size="sm"
            variant="secondary"
            icon="close"
            :disabled="reviewBusy"
            @click="onReview(ReviewDecision.REJECT)"
          >{{ $t('cortex.properties.reviewReject') }}</VButton>
        </div>
        <VAlert v-if="reviewError" variant="error" class="mt-1">{{ reviewError }}</VAlert>
      </div>

    </div>

    <!-- Tab 2 — Details: read-only meta, front-matter headers, summary. -->
    <div v-show="activeTab === 'details'">
      <dl class="grid grid-cols-[max-content_1fr] gap-x-3 gap-y-0.5">
        <dt class="opacity-60">{{ $t('cortex.properties.path') }}</dt>
        <dd class="font-mono break-all">{{ document.path }}</dd>
        <dt class="opacity-60">{{ $t('cortex.properties.kind') }}</dt>
        <dd class="font-mono">{{ document.kind ?? '—' }}</dd>
        <dt class="opacity-60">{{ $t('cortex.properties.size') }}</dt>
        <dd>{{ formatSize(document.size) }}</dd>
        <dt class="opacity-60">{{ $t('cortex.properties.created') }}</dt>
        <dd>{{ formatDate(document.createdAtMs) }}</dd>
        <dt class="opacity-60">{{ $t('cortex.properties.by') }}</dt>
        <dd>{{ document.createdBy ?? '—' }}</dd>
      </dl>

      <div v-if="headerEntries.length > 0" class="mt-2">
        <div class="opacity-60 mb-0.5">{{ $t('cortex.properties.headers') }}</div>
        <dl class="grid grid-cols-[max-content_1fr] gap-x-3 gap-y-0.5 bg-base-200 rounded px-2 py-1">
          <template v-for="[k, v] in headerEntries" :key="k">
            <dt class="font-mono opacity-70">{{ k }}</dt>
            <dd class="font-mono break-all whitespace-pre-wrap">{{ v }}</dd>
          </template>
        </dl>
      </div>

      <div v-if="document.summary" class="mt-2">
        <div class="opacity-60 mb-0.5">{{ $t('cortex.properties.summary') }}</div>
        <div class="bg-base-200 rounded px-2 py-1 whitespace-pre-wrap">
          {{ document.summary }}
        </div>
      </div>
    </div>

    <!-- Tab 3 — Versionen: archives list + restore. Lazy-mounted so the
         archives fetch only fires once the tab is first opened. -->
    <div v-if="versionsMounted" v-show="activeTab === 'versions'">
      <DocumentArchives
        :document="dtoForArchives"
        :current-text="document.inlineText"
        :current-dirty="document.dirty"
        :encrypted="!!document.age"
        @restored="onRestored"
        @created="onCreated"
      />
    </div>
  </div>
</template>

<style scoped>
/* Tighter field footprint than the shared defaults: the panel sits above
 * the document body and the user wants it compact, not the roomy default
 * we use in modals. We target the field parts via :deep() because
 * VInput / VSelect / VColorPicker live in @vance/components — see VInput
 * for the `v-field*` hook-class convention. */
.properties-panel :deep(.v-field) {
  gap: 0.125rem;
}
.properties-panel :deep(.v-field-label) {
  font-size: 0.7rem;
  opacity: 0.7;
}
.properties-panel :deep(.input),
.properties-panel :deep(.select) {
  height: 1.75rem;
  min-height: 1.75rem;
  font-size: 0.75rem;
  padding-left: 0.5rem;
  padding-right: 0.5rem;
}
</style>
