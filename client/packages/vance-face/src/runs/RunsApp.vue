<script setup lang="ts">
/**
 * The run view: instances, not definitions.
 *
 * <p>Every runtime that produces runs contributes rows through the same
 * server-side facade — Magrathea workflows, plan-shaped ThinkProcesses
 * (Vogon, Marvin). The page never branches on
 * which one a row came from; the source is a filter and a label, and the
 * only source-specific rendering is the extra block on the detail.
 *
 * <p>Usually reached by deep link (from the Cortex flow view, from
 * Insights) — a list of instances is where you go when you are looking
 * for one, not somewhere you browse. It also has a landing tile in the
 * expert tier, so the way here does not hang off another editor alone;
 * without `?project=` it opens on its own project sidebar.
 *
 * <p>Design: {@code planning/archive/runs-view.md}.
 */
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import { EditorShell, ProjectListSidebar, VAlert, VEmptyState, VSelect } from '@/components';
import { VIconButton } from '@vance/components';
import type { RunRestartRequest, RunSimulateRequest } from '@vance/generated';
import { useTenantProjects } from '@/composables/useTenantProjects';
import { recallProject, rememberProject } from '@/platform';
import { useRuns } from './useRuns';
import RunStatusBadge from './RunStatusBadge.vue';
import RunDetailPanel from './RunDetailPanel.vue';
import NewRunPanel from './NewRunPanel.vue';
import { pollPlan, type PollPlan } from './polling';

const { t } = useI18n();
const tenantProjects = useTenantProjects();
const { runs, detail, loading, detailLoading, error, acting,
  loadRuns, loadDetail, perform, setBreakpoints, simulate, restart, clearDetail } = useRuns();

const params = new URLSearchParams(window.location.search);
const projectId = ref<string | null>(params.get('project'));
const selectedRunId = ref<string>(params.get('run') ?? '');
const sourceFilter = ref<string>('');

// A new run can be prepared by link: `start=<document path>` (the Cortex Run
// button) or `workflow=<name>`. Either opens the form instead of a detail.
const startPath = ref<string>(params.get('start') ?? '');
const startWorkflow = ref<string>(params.get('workflow') ?? '');
const newRunOpen = ref<boolean>(!!startPath.value || !!startWorkflow.value);

const focusZone = ref<'sidebar' | 'main' | 'right' | 'footer'>('main');

// Hides the project sidebar and the run list so the detail gets the full width.
const NAV_HIDDEN_KEY = 'vance.runs.navHidden';
function readNavHidden(): boolean {
  try {
    return window.localStorage.getItem(NAV_HIDDEN_KEY) === '1';
  } catch {
    return false;
  }
}
const navHidden = ref<boolean>(readNavHidden());
watch(navHidden, (hidden) => {
  try {
    window.localStorage.setItem(NAV_HIDDEN_KEY, hidden ? '1' : '0');
  } catch {
    // storage unavailable: the toggle still works for this page view
  }
});

/** Sources present in the current list — a filter built from data. */
const sourceOptions = computed(() => {
  const seen = [...new Set(runs.value.map((r) => r.source))];
  return [{ value: '', label: t('runs.filter.allSources') },
    ...seen.map((s) => ({ value: s, label: s }))];
});

/** The run itself gets the whole area as an IDE frame; forms and hints keep the padded, scrolling one. */
const showsRun = computed(() => !(newRunOpen.value && projectId.value) && !detailLoading.value && !!detail.value);

const visibleRuns = computed(() => sourceFilter.value
  ? runs.value.filter((r) => r.source === sourceFilter.value)
  : runs.value);

/** Keep the URL addressable — the whole point of the deep link. */
function syncUrl(): void {
  const next = new URLSearchParams();
  if (projectId.value) next.set('project', projectId.value);
  if (selectedRunId.value) next.set('run', selectedRunId.value);
  window.history.replaceState({}, '', `${window.location.pathname}?${next}`);
}

function openNewRun(): void {
  startPath.value = '';
  startWorkflow.value = '';
  newRunOpen.value = true;
}

function closeNewRun(): void {
  newRunOpen.value = false;
  startPath.value = '';
  startWorkflow.value = '';
}

/** A started run is what the user wants to see next: list it and open it. */
async function onStarted(runId: string): Promise<void> {
  closeNewRun();
  if (projectId.value) await loadRuns(projectId.value);
  await selectRun(runId);
}

async function selectRun(runId: string): Promise<void> {
  newRunOpen.value = false;
  selectedRunId.value = runId;
  syncUrl();
  if (projectId.value) await loadDetail(projectId.value, runId);
}

/** Act, then reload the list: a stopped run changes its row too. */
async function runAction(action: string): Promise<void> {
  if (!projectId.value || !selectedRunId.value) return;
  await perform(projectId.value, selectedRunId.value, action);
  await loadRuns(projectId.value);
}

/** The reader clicked a state of the plan: send the breakpoint set as it should be now. */
async function onSetBreakpoints(states: string[]): Promise<void> {
  if (!projectId.value || !selectedRunId.value) return;
  await setBreakpoints(projectId.value, selectedRunId.value, states);
}

/** The reader gave the halted run a result instead of executing its next state. */
async function onSimulate(body: RunSimulateRequest): Promise<void> {
  if (!projectId.value || !selectedRunId.value) return;
  await simulate(projectId.value, selectedRunId.value, body);
  await loadRuns(projectId.value);
}

/** The reader asked for the run again: start it, then go to the new run. */
async function onRestart(body: RunRestartRequest): Promise<void> {
  if (!projectId.value || !selectedRunId.value) return;
  const started = await restart(projectId.value, selectedRunId.value, body);
  if (!started) return;
  await loadRuns(projectId.value);
  await selectRun(started);
}

async function refresh(): Promise<void> {
  if (!projectId.value) return;
  await loadRuns(projectId.value);
  if (selectedRunId.value) await loadDetail(projectId.value, selectedRunId.value);
}

watch(projectId, async (next) => {
  rememberProject(next);
  newRunOpen.value = false;
  selectedRunId.value = '';
  clearDetail();
  syncUrl();
  await refresh();
});

/** A freshly created project should be selectable without a reload. */
async function onProjectListDataChanged(): Promise<void> {
  await tenantProjects.reload();
}

// An open run that can still change is read again: a debug step runs a state
// and halts again a moment after the click, and the answer to the click only
// shows the instant it was given. A paused run is read more slowly — in-flight
// work still finishes under a pause.
let pollTimer: number | undefined;
let firstPollTimer: number | undefined;

function stopPolling(): void {
  if (pollTimer !== undefined) {
    window.clearInterval(pollTimer);
    pollTimer = undefined;
  }
  if (firstPollTimer !== undefined) {
    window.clearTimeout(firstPollTimer);
    firstPollTimer = undefined;
  }
}

async function pollOnce(): Promise<void> {
  if (document.hidden || !projectId.value || !selectedRunId.value) return;
  await loadDetail(projectId.value, selectedRunId.value, { silent: true });
  await loadRuns(projectId.value, { silent: true });
}

function startPolling(plan: PollPlan): void {
  stopPolling();
  if (plan.firstMs !== null) firstPollTimer = window.setTimeout(pollOnce, plan.firstMs);
  pollTimer = window.setInterval(pollOnce, plan.everyMs);
}

watch(
  () => detail.value?.summary.status,
  (status) => {
    const plan = pollPlan(status);
    if (plan) startPolling(plan);
    else stopPolling();
  },
  { immediate: true },
);
onBeforeUnmount(stopPolling);

onMounted(async () => {
  await tenantProjects.reload();
  if (!projectId.value && tenantProjects.projects.value.length > 0) {
    // The tab's last project before the alphabetically first one: arriving
    // here from another editor should stay where the reader was.
    projectId.value = recallProject(tenantProjects.projects.value.map((p) => p.name))
      ?? tenantProjects.projects.value[0].name;
    return; // the watcher loads
  }
  rememberProject(projectId.value);
  await refresh();
});
</script>

<template>
  <EditorShell
    v-model:focus-zone="focusZone"
    :title="t('runs.pageTitle')"
    :full-height="true"
    :show-sidebar="!navHidden"
    :focus-model="navHidden ? 'off' : 'auto'"
  >
    <template #topbar-extra>
      <VIconButton
        icon="sidebar"
        size="sm"
        :active="!navHidden"
        :label="navHidden ? t('runs.showNav') : t('runs.hideNav')"
        @click="navHidden = !navHidden"
      />
      <VIconButton
        icon="add"
        size="sm"
        :active="newRunOpen"
        :label="t('runs.newRun')"
        :disabled="!projectId"
        @click="openNewRun"
      />
      <VIconButton
        icon="refresh"
        size="sm"
        :label="t('runs.refresh')"
        :disabled="loading"
        @click="refresh"
      />
    </template>

    <!-- Project selection is the same widget as everywhere else. The
         run list used to sit here, which put two unrelated choices —
         which project, which run — into one column. -->
    <template #sidebar>
      <ProjectListSidebar
        v-model:selected-project="projectId"
        :groups="tenantProjects.groups.value"
        :projects="tenantProjects.projects.value"
        :loading="tenantProjects.loading.value"
        :error="tenantProjects.error.value"
        :heading="t('runs.sidebar.projectsHeading')"
        :filter-placeholder="t('runs.sidebar.filterPlaceholder')"
        @focus-main="focusZone = 'main'"
        @data-changed="onProjectListDataChanged"
      />
    </template>

    <!-- Master-detail: the runs of the chosen project on the left, the
         chosen run on the right. Both belong to the same question, so
         they share the content area. -->
    <div :class="['split', { 'split--wide': navHidden }]">
      <div v-show="!navHidden" class="list">
        <div class="list-head">
          <VSelect v-model="sourceFilter" size="sm" :options="sourceOptions" />
          <span class="count">{{ t('runs.count', { n: visibleRuns.length }) }}</span>
        </div>

        <p v-if="loading" class="hint">{{ t('runs.loading') }}</p>
        <VEmptyState
          v-else-if="visibleRuns.length === 0"
          :headline="t('runs.empty.headline')"
          :body="t('runs.empty.body')"
        />
        <ul v-else class="rows">
          <li v-for="run in visibleRuns" :key="run.runId">
            <button
              type="button"
              :class="['row', { 'row--active': run.runId === selectedRunId }]"
              @click="selectRun(run.runId)"
            >
              <span class="row-top">
                <span class="row-name">{{ run.name }}</span>
                <RunStatusBadge :status="run.status" />
              </span>
              <span class="row-sub">
                <span class="row-source">{{ run.source }}</span>
                <span v-if="run.step">· {{ run.step }}</span>
                <span v-if="run.startedAt" class="row-time">{{ run.startedAt }}</span>
              </span>
            </button>
          </li>
        </ul>
      </div>

      <div :class="['detail', { 'detail--ide': showsRun }]">
        <VAlert v-if="error" variant="error">{{ error }}</VAlert>
        <NewRunPanel
          v-if="newRunOpen && projectId"
          :key="`${projectId}|${startPath}|${startWorkflow}`"
          :project-id="projectId"
          :start-path="startPath || undefined"
          :initial-workflow="startWorkflow || undefined"
          @started="onStarted"
          @cancel="closeNewRun"
        />
        <p v-else-if="detailLoading" class="hint">{{ t('runs.loadingDetail') }}</p>
        <RunDetailPanel
          v-else-if="detail"
          :detail="detail"
          :project-id="projectId ?? ''"
          :acting="acting"
          @open-run="selectRun"
          @action="runAction"
          @set-breakpoints="onSetBreakpoints"
          @simulate="onSimulate"
          @restart="onRestart"
        />
        <VEmptyState
          v-else
          :headline="t('runs.select.headline')"
          :body="t('runs.select.body')"
        />
      </div>
    </div>
  </EditorShell>
</template>

<style scoped>
/* Fixed list column, elastic detail: the rows have a natural width
   (a name and a badge) while the detail grows with the viewport. */
.split {
  display: grid; grid-template-columns: minmax(14rem, 22rem) 1fr;
  height: 100%; min-height: 0;
}
.list { display: flex; flex-direction: column; min-height: 0; border-right: 1px solid var(--color-base-300); }
.detail { padding: 0.75rem; overflow-y: auto; min-height: 0; }
.detail--ide { padding: 0; overflow: hidden; display: flex; flex-direction: column; }
.detail--ide > :deep(.ide) { flex: 1 1 0; }
@media (max-width: 60rem) {
  .split { grid-template-columns: 1fr; grid-template-rows: minmax(0, 40%) 1fr; }
  .list { border-right: 0; border-bottom: 1px solid var(--color-base-300); }
}
.split.split--wide { grid-template-columns: 1fr; grid-template-rows: 1fr; }
/* With the navigation hidden the form is not held to its reading width. */
.split--wide .detail :deep(.new-run) { max-width: none; }
.list-head {
  display: flex; align-items: center; gap: 0.5rem;
  padding: 0.5rem; border-bottom: 1px solid var(--color-base-300);
}
.count { font-size: 0.72rem; opacity: 0.6; margin-left: auto; }
.rows { list-style: none; margin: 0; padding: 0; overflow-y: auto; }
.row {
  display: flex; flex-direction: column; gap: 0.15rem; width: 100%;
  padding: 0.5rem 0.6rem; text-align: left; background: transparent;
  border: 0; border-bottom: 1px solid var(--color-base-300); cursor: pointer;
}
.row:hover { background: color-mix(in oklab, var(--color-base-content) 5%, transparent); }
.row--active { background: color-mix(in oklab, var(--color-primary) 12%, transparent); }
.row-top { display: flex; align-items: center; gap: 0.4rem; }
.row-name {
  font-size: 0.85rem; font-weight: 600; overflow: hidden;
  text-overflow: ellipsis; white-space: nowrap;
}
.row-sub { display: flex; gap: 0.3rem; font-size: 0.7rem; opacity: 0.6; }
.row-source { font-family: ui-monospace, monospace; }
.row-time { margin-left: auto; }
.hint { font-size: 0.85rem; opacity: 0.6; padding: 0.5rem; }
</style>
