<script setup lang="ts">
import { computed, inject, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import type { StorageCleanupResultDto } from '@vance/generated';
import { VAlert, VButton, VCard, VGroup, VGroupRow, useConfirm } from '@/components';
import { INJECT_INSIGHTS_PROJECT_SCOPE } from '@/composables/useInsightsNavigation';
import { useStorageCleanup } from '@/composables/useStorageCleanup';
import CleanupDialog from './CleanupDialog.vue';

/**
 * Insights → Storage: the tenant's storage quota and what can be cleaned up.
 *
 * <p>The quota is tenant-wide ({@code storage.quota.maxBytes}); the three pools
 * (live, trash, archives) follow the scope picked in the sidebar. All figures
 * come from {@code GET /brain/{tenant}/storage/breakdown}.
 */
const { t } = useI18n();
const cleanup = useStorageCleanup();
const confirmAction = useConfirm();

/**
 * Project scope comes from the sidebar (InsightsApp.filterProjectId), not
 * from a per-tab dropdown — the sidebar already has the "Whole tenant vs
 * one project" selector and every project-scoped tab reads the same value
 * via provide/inject. {@code null} / empty string = whole tenant.
 */
const projectScope = inject(
    INJECT_INSIGHTS_PROJECT_SCOPE,
    ref<string | null>(null),
);

const cleanupDialogOpen = ref(false);
const cleanupBusy = ref(false);
const lastCleanup = ref<{ action: string; freedBytes: number } | null>(null);

/** Normalised scope for the cleanup calls: {@code null} when the sidebar says tenant-wide. */
const cleanupProjectId = computed<string | null>(() => {
  const v = projectScope.value;
  return v && v.trim().length > 0 ? v : null;
});

const cleanupError = computed<string | null>(() => cleanup.error.value);
const cleanupLoading = computed(() => cleanup.loading.value);

async function refreshCleanup(): Promise<void> {
  await cleanup.loadBreakdown(cleanupProjectId.value);
}

watch(projectScope, () => {
  void refreshCleanup();
});

async function onEmptyTrash(): Promise<void> {
  const breakdown = cleanup.breakdown.value;
  if (!breakdown || breakdown.trashBytes === 0) return;
  if (!await confirmAction({
    message: t('insights.storage.emptyTrashConfirm', {
      bytes: formatBytesShort(breakdown.trashBytes),
      count: breakdown.trashCount,
    }),
    confirmLabel: t('insights.storage.emptyTrashConfirmLabel'),
    danger: true,
  })) return;
  cleanupBusy.value = true;
  try {
    const result = await cleanup.emptyTrash(cleanupProjectId.value);
    lastCleanup.value = { action: 'trash', freedBytes: result.freedBytes };
    // The breakdown has already been refreshed inside the composable.
  } finally {
    cleanupBusy.value = false;
  }
}

function onOpenArchiveDialog(): void {
  cleanupDialogOpen.value = true;
}

function onArchiveDone(result: StorageCleanupResultDto): void {
  lastCleanup.value = { action: 'archives', freedBytes: result.freedBytes };
}

/** Tiny byte formatter for the inline preview line — keeps the card compact. */
function formatBytesShort(bytes: number): string {
  if (bytes < 1024) return `${bytes} B`;
  if (bytes < 1024 * 1024) return `${(bytes / 1024).toFixed(1)} KB`;
  if (bytes < 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024).toFixed(1)} MB`;
  if (bytes < 1024 * 1024 * 1024 * 1024) return `${(bytes / 1024 / 1024 / 1024).toFixed(2)} GB`;
  return `${(bytes / 1024 / 1024 / 1024 / 1024).toFixed(2)} TB`;
}

onMounted(refreshCleanup);

/** Percent of the storage quota in use; {@code null} until loaded or when there is no limit. */
const storagePercent = computed<number | null>(() => {
  const b = cleanup.breakdown.value;
  return b && b.limitBytes > 0 ? b.percentUsed : null;
});

/** Severity from the percent, if a quota is configured. */
const storageSeverity = computed<'ok' | 'warning' | 'danger' | null>(() => {
  if (storagePercent.value == null) return null;
  if (storagePercent.value >= 100) return 'danger';
  if (storagePercent.value >= 80) return 'warning';
  return 'ok';
});
</script>

<template>
  <div class="flex flex-col gap-6 p-4 max-w-5xl">
    <section class="flex flex-col gap-2">
      <h3 class="storage-heading">{{ $t('insights.storage.documentsHeading') }}</h3>

      <VCard :title="$t('insights.storage.storageTitle')">
        <p class="storage-hint">
          {{
            cleanupProjectId
              ? $t('insights.storage.scopeProject', { project: cleanupProjectId })
              : $t('insights.storage.scopeTenantHint')
          }}
        </p>
        <div class="storage-controls">
          <div class="storage-actions">
            <VButton
              variant="secondary"
              size="sm"
              icon="refresh"
              :disabled="cleanupLoading || cleanupBusy"
              @click="refreshCleanup"
            >
              {{ $t('insights.storage.refreshBreakdown') }}
            </VButton>
            <VButton
              variant="secondary"
              size="sm"
              icon="delete"
              :disabled="cleanupBusy || (cleanup.breakdown.value?.trashBytes ?? 0) === 0"
              :loading="cleanupBusy"
              @click="onEmptyTrash"
            >
              {{ $t('insights.storage.emptyTrash') }}
            </VButton>
            <VButton
              variant="secondary"
              size="sm"
              icon="crop"
              :disabled="cleanupBusy || (cleanup.breakdown.value?.archiveCount ?? 0) === 0"
              @click="onOpenArchiveDialog"
            >
              {{ $t('insights.storage.thinArchives') }}
            </VButton>
          </div>
        </div>

        <VAlert v-if="cleanupError" variant="error" class="mt-3">
          <span>{{ cleanupError }}</span>
        </VAlert>

        <VAlert v-if="lastCleanup" variant="success" class="mt-3">
          <span>
            {{
              $t('insights.storage.cleanupDone', {
                action: lastCleanup.action === 'trash'
                  ? $t('insights.storage.cleanupActionTrash')
                  : $t('insights.storage.cleanupActionArchives'),
                bytes: formatBytesShort(lastCleanup.freedBytes),
              })
            }}
          </span>
        </VAlert>

        <VGroup class="mt-3">
          <VGroupRow
            :label="$t('insights.storage.storageLive')"
            :value="cleanup.breakdown.value ? formatBytesShort(cleanup.breakdown.value.liveBytes) : '—'"
          />
          <VGroupRow
            :label="$t('insights.storage.storageTrash')"
            :description="$t('insights.storage.storageTrashHint', { count: cleanup.breakdown.value?.trashCount ?? 0 })"
            :value="cleanup.breakdown.value ? formatBytesShort(cleanup.breakdown.value.trashBytes) : '—'"
          />
          <VGroupRow
            :label="$t('insights.storage.storageArchives')"
            :description="$t('insights.storage.storageArchivesHint', { count: cleanup.breakdown.value?.archiveCount ?? 0 })"
            :value="cleanup.breakdown.value ? formatBytesShort(cleanup.breakdown.value.archiveBytes) : '—'"
          />
        </VGroup>

        <p
          v-if="storagePercent != null"
          class="storage-meter"
          :data-severity="storageSeverity"
        >
          <span class="storage-meter__label">{{ $t('insights.storage.storagePercent', { percent: storagePercent }) }}</span>
          <span class="storage-meter__track" aria-hidden="true">
            <span class="storage-meter__fill" :style="{ width: `${Math.min(100, storagePercent)}%` }" />
          </span>
        </p>

        <p
          v-if="cleanup.breakdown.value && cleanup.breakdown.value.reclaimableBytes > 0"
          class="storage-hint"
        >
          {{
            $t('insights.storage.reclaimableHint', {
              bytes: formatBytesShort(cleanup.breakdown.value.reclaimableBytes),
            })
          }}
        </p>
      </VCard>

      <CleanupDialog
        :open="cleanupDialogOpen"
        :project-id="cleanupProjectId"
        :breakdown="cleanup.breakdown.value"
        @close="cleanupDialogOpen = false"
        @done="onArchiveDone"
      />
    </section>
  </div>
</template>

<style scoped>
.storage-controls {
  display: flex;
  flex-wrap: wrap;
  align-items: end;
  gap: 12px;
  justify-content: space-between;
}
.storage-actions {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}
.storage-hint {
  margin: 8px 0 0;
  font-size: 0.75rem;
  color: color-mix(in oklab, var(--color-base-content) 60%, transparent);
}
.storage-heading {
  font-size: 11px;
  font-weight: 600;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--v-label-secondary);
  margin: 0;
  padding: 0 4px;
}
.storage-meter {
  display: flex;
  align-items: center;
  gap: 12px;
  margin: 8px 0 0;
}
.storage-meter__label {
  font-variant-numeric: tabular-nums;
  font-size: 0.875rem;
  min-width: 4ch;
  text-align: right;
}
.storage-meter__track {
  flex: 1;
  height: 6px;
  background: color-mix(in oklab, var(--color-base-content) 12%, transparent);
  border-radius: 9999px;
  overflow: hidden;
}
.storage-meter__fill {
  display: block;
  height: 100%;
  background: var(--v-success);
  transition: width 200ms ease;
}
.storage-meter[data-severity='warning'] .storage-meter__fill {
  background: var(--v-warning);
}
.storage-meter[data-severity='danger'] .storage-meter__fill {
  background: var(--v-danger);
}
</style>
