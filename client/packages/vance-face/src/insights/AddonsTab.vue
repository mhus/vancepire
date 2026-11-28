<script setup lang="ts">
import { onMounted } from 'vue';
import { VAlert, VButton, VEmptyState } from '@/components';
import { useAddonInsights } from '@/composables/useAddons';

const state = useAddonInsights();

onMounted(() => {
  void state.load();
});

function refresh(): void {
  void state.load();
}
</script>

<template>
  <div class="flex flex-col gap-3 p-4">
    <div class="flex flex-wrap items-end gap-3 text-sm">
      <VButton variant="plain" size="sm" icon="refresh" @click="refresh">{{ $t('insights.addons.refresh') }}</VButton>
      <div class="text-xs opacity-60 ml-auto">
        {{ $t('insights.addons.count', { n: state.addons.value.length }, state.addons.value.length) }}
      </div>
    </div>

    <div v-if="state.loading.value" class="text-sm opacity-60">{{ $t('insights.addons.loading') }}</div>

    <VAlert v-else-if="state.error.value" variant="error">
      {{ state.error.value }}
    </VAlert>

    <VEmptyState
      v-else-if="state.addons.value.length === 0"
      :headline="$t('insights.addons.emptyHeadline')"
      :body="$t('insights.addons.emptyBody')"
    />

    <table v-else class="table table-sm">
      <thead>
        <tr>
          <th class="w-64">{{ $t('insights.addons.colAddon') }}</th>
          <th>{{ $t('insights.addons.colNotes') }}</th>
        </tr>
      </thead>
      <tbody>
        <tr v-for="addon in state.addons.value" :key="addon.name">
          <td class="text-sm">
            <span class="font-medium">{{ addon.displayName }}</span>
            <div class="text-[10px] opacity-50 font-mono">{{ addon.name }}</div>
          </td>
          <td class="text-xs">
            <span v-if="addon.status">{{ addon.status }}</span>
            <span v-else class="opacity-30">—</span>
          </td>
        </tr>
      </tbody>
    </table>
  </div>
</template>
