<script setup lang="ts">
/**
 * The launcher: the editor list and the account status.
 *
 * <p>Split out of the old `IndexApp.vue`, which carried this and the login
 * form in one component behind a `mode` ref. The two had nothing in common
 * except the URL they happened to share: this one needs a tenant and a
 * session, the login screen must work without any of them.
 *
 * <p>It is a route rather than its own page because of how this workspace is
 * actually used — the way through here is `documents → landing → inbox →
 * landing → chat`, so the landing is entered more often than any single
 * editor. Left outside the cluster it would have cost *two* full page loads
 * per editor switch instead of one.
 */
import { computed, onMounted, ref } from 'vue';
import { getActiveUiLevel, type WebUiLevel } from '@/platform';
import { EditorShell, VAlert } from '@/components';
import { editorHref } from '@/platform/editorHref';
import { isTenantLlmConfigured } from '@/platform/llmSettings';
import { useMe } from '@/composables/useMe';
import { tenantRoleAtLeast } from '@/composables/useRoles';
import { TenantRole } from '@vance/generated';


// Two independent filters decide which tiles show:
//
//   * UI level (the reader's own preference, from `/me`): standard — chat /
//     documents / inbox; expert — + settings / runs.
//   * Tenant role (from the same `/me` answer): insights and users are
//     tenant-administration surfaces and show for ADMIN and up, whatever the
//     level.
//
// Server-side authorization remains the authoritative gate; this just keeps
// the page tidy. An unknown role (no answer yet) reads as no admin: a tile
// that answers 403 is worse than a missing one.
const uiLevel = ref<WebUiLevel>(getActiveUiLevel());
const account = useMe();
const myTenantRole = computed<TenantRole | null>(() => account.me.value?.tenantRole ?? null);

const showExpertTiles = computed(() => uiLevel.value === 'expert');
const showAdminTiles = computed(() => tenantRoleAtLeast(myTenantRole.value, TenantRole.ADMIN));

// Fresh tenants often have no default LLM yet; every chat turn then fails.
// Only an answered "no" warns — an unknown result (failed check) stays quiet.
const llmMissing = ref(false);

onMounted(() => {
  void isTenantLlmConfigured().then((configured) => {
    llmMissing.value = configured === false;
  });
  // Fresh on every visit — the landing is entered often and the account
  // changes underneath it. On the first visit this joins the boot request.
  void account.load().then(() => {
    uiLevel.value = getActiveUiLevel();
  });
  // Re-read on every visit rather than once per session: the reader can change
  // their UI level in the profile page, which is outside this bundle and
  // returns here by a full page load — but a second tab would not.
  uiLevel.value = getActiveUiLevel();
});
</script>

<template>
  <EditorShell :title="$t('common.home')">
    <div class="container mx-auto px-4 py-8 max-w-3xl">
      <h2 class="text-lg font-semibold mb-4">{{ $t('index.sectionTitle') }}</h2>
      <ul class="flex flex-col gap-2">
          <!-- Standard tier — always visible. The three cluster editors are
               <RouterLink>s: staying inside the shell is the whole point.
               The tiles below them leave it, and are plain <a>. -->
          <li>
            <RouterLink class="tile-row" to="/chat">
                <div class="font-semibold">{{ $t('index.chat.title') }}</div>
                <div class="text-sm opacity-70">{{ $t('index.chat.description') }}</div>
                <VAlert v-if="llmMissing" variant="warning" class="mt-2">
                  {{ $t('index.chat.llmNotConfigured') }}
                </VAlert>
            </RouterLink>
          </li>
          <li>
            <RouterLink class="tile-row" to="/documents">
                <div class="font-semibold">{{ $t('index.documents.title') }}</div>
                <div class="text-sm opacity-70">{{ $t('index.documents.description') }}</div>
            </RouterLink>
          </li>
          <li>
            <RouterLink class="tile-row" to="/inbox">
                <div class="font-semibold">{{ $t('index.inbox.title') }}</div>
                <div class="text-sm opacity-70">{{ $t('index.inbox.description') }}</div>
            </RouterLink>
          </li>

          <!-- Expert tier — power-user surfaces (runs). Settings is reached
               from the user menu, not from a tile. -->
          <!-- Insights is an operations view: tenant role ADMIN and up. -->
          <li v-if="showAdminTiles">
            <a class="tile-row" :href="editorHref('insights')">
                <div class="font-semibold">{{ $t('index.insights.title') }}</div>
                <div class="text-sm opacity-70">{{ $t('index.insights.description') }}</div>
            </a>
          </li>
          <!-- Without a project in the query the run view opens on its own
               project sidebar, so the tile needs no parameter. -->
          <li v-if="showExpertTiles">
            <a class="tile-row" :href="editorHref('runs')">
                <div class="font-semibold">{{ $t('index.runs.title') }}</div>
                <div class="text-sm opacity-70">{{ $t('index.runs.description') }}</div>
            </a>
          </li>
          <!-- Admin tier — tenant-management surfaces, for the tenant role
               ADMIN and up. The brain still denies everyone else at the
               REST layer; this is just a clutter filter. -->
          <li v-if="showAdminTiles">
            <a class="tile-row" :href="editorHref('users')">
                <div class="font-semibold">{{ $t('index.users.title') }}</div>
                <div class="text-sm opacity-70">{{ $t('index.users.description') }}</div>
            </a>
          </li>
        </ul>
    </div>
  </EditorShell>
</template>

<style scoped>
/* Tailwind 4 no longer gives scoped <style> blocks implicit access to the
   theme/utilities for @apply — pull them in from the main stylesheet. */
@reference "../style/app.css";
/* Each tile is a bordered card — same look as a document-picker row
 * via VDataList. The whole tile is the link (block, no underline).
 * Hover lifts the border to primary, matching the documents/inbox
 * picker rows. {@code @apply} runs the Tailwind+DaisyUI tokens
 * through the build so the colors track the active theme. */
.tile-row {
  @apply block w-full bg-base-100 border border-base-300 rounded-lg shadow-sm p-4
         text-base-content no-underline cursor-pointer
         transition-colors hover:border-primary;
}
.tile-row:focus-visible {
  @apply outline outline-2 outline-primary outline-offset-2;
}
</style>
