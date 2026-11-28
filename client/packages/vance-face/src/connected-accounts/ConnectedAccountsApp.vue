<script setup lang="ts">
import { EditorShell } from '@/components';
import IntegrationTokenSection from './IntegrationTokenSection.vue';
</script>

<template>
  <EditorShell :title="$t('connectedAccounts.pageTitle')">
    <div class="p-6 flex flex-col gap-4 max-w-3xl">
      <IntegrationTokenSection />
    </div>
  </EditorShell>
</template>
