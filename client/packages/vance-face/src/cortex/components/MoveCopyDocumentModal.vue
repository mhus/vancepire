<script setup lang="ts">
/**
 * Move or copy the active document — into another folder, optionally into
 * another project, optionally under a new name. The target defaults to where
 * the document already is.
 *
 * <p>Project and folder are filterable comboboxes. The folder suggestions are
 * the existing folders of the *selected* project (they follow the project
 * choice); typing a path that does not exist is allowed and creates it.
 *
 * <p>Moving into another project re-homes the document (same id). Its version
 * history is a separate choice, offered only in that case. "Open afterwards"
 * is the parent's job — this dialog only reports the choice.
 *
 * <p>The parent passes the actual call so a server error (e.g. a name taken at
 * the target) stays inline and the form is kept.
 */
import { computed, ref, watch } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  VAlert,
  VButton,
  VCheckbox,
  VCombobox,
  VInput,
  VModal,
  VSegment,
} from '@/components';
import { useDocuments } from '@/composables/useDocuments';
import { useTenantProjects } from '@/composables/useTenantProjects';
import type { MoveCopyMode, MoveCopyRequest } from '../moveCopyDocument';

interface Props {
  open: boolean;
  currentProject: string;
  /** Full path of the document, e.g. {@code notes/todo.md}. */
  currentPath: string;
  run: (request: MoveCopyRequest) => Promise<void>;
}

const { t } = useI18n();
const props = defineProps<Props>();
const emit = defineEmits<{ (e: 'update:open', open: boolean): void }>();

const { projects, reload } = useTenantProjects({ hideSystemProject: true });
const { folders: loadedFolders, loadFolders } = useDocuments();
// Own copy of the suggestions: loadFolders writes one shared ref, so a slow
// answer for a project chosen earlier could overwrite the current project's.
const folders = ref<string[]>([]);
let folderRequest = 0;

const mode = ref<MoveCopyMode>('move');
const projectName = ref<string | null>(props.currentProject);
const folder = ref<string | null>('');
const name = ref('');
const keepArchives = ref(true);
const openAfter = ref(true);
const error = ref<string | null>(null);
const busy = ref(false);

const currentFolder = computed(() => {
  const slash = props.currentPath.lastIndexOf('/');
  return slash < 0 ? '' : props.currentPath.slice(0, slash);
});
const currentName = computed(() => {
  const slash = props.currentPath.lastIndexOf('/');
  return slash < 0 ? props.currentPath : props.currentPath.slice(slash + 1);
});

const sameProject = computed(() => projectName.value === props.currentProject);
const modeOptions = computed(() => [
  { value: 'move' as const, label: t('cortex.moveCopy.move') },
  { value: 'copy' as const, label: t('cortex.moveCopy.copy') },
]);
// The project the document lives in is always a valid choice — also when the
// surface hides it from project lists (the tenant project, say), where it would
// otherwise show up as "unknown" and block even a move inside it.
const projectOptions = computed(() => {
  const options = projects.value.map((p) => ({
    value: p.name,
    label: p.title ? `${p.title} (${p.name})` : p.name,
  }));
  if (props.currentProject && !options.some((o) => o.value === props.currentProject)) {
    options.unshift({ value: props.currentProject, label: props.currentProject });
  }
  return options;
});
const folderOptions = computed(() => [
  { value: '', label: t('cortex.moveCopy.rootFolder') },
  ...folders.value.map((f) => ({ value: f, label: f })),
]);
const projectKnown = computed(
  () => !!projectName.value && projectOptions.value.some((o) => o.value === projectName.value),
);

watch(
  () => props.open,
  (open) => {
    if (!open) return;
    mode.value = 'move';
    projectName.value = props.currentProject;
    folder.value = currentFolder.value;
    name.value = currentName.value;
    keepArchives.value = true;
    openAfter.value = true;
    error.value = null;
    void reload();
  },
  { immediate: true },
);

// Suggestions follow the chosen project; an unknown (still being typed) name
// would only produce a 404 on the list call, so it is not asked for.
watch(
  [() => props.open, projectName, projectKnown],
  ([open, project, known]) => {
    const request = ++folderRequest;
    folders.value = [];
    if (!open || !project || !known) return;
    void loadFolders(project).then(() => {
      if (request === folderRequest) folders.value = [...loadedFolders.value];
    });
  },
  { immediate: true },
);

function close(): void {
  emit('update:open', false);
}

function normalisedFolder(): string {
  return (folder.value ?? '').trim().replace(/^\/+|\/+$/g, '');
}

async function submit(): Promise<void> {
  const target = normalisedFolder();
  const finalName = name.value.trim();
  if (!finalName || finalName.includes('/') || finalName.includes('\\') || finalName === '.' || finalName === '..') {
    error.value = t('documents.rename.invalid');
    return;
  }
  if (!projectKnown.value || !projectName.value) {
    error.value = t('cortex.moveCopy.unknownProject');
    return;
  }
  if (sameProject.value && target === currentFolder.value && finalName === currentName.value) {
    error.value = t(mode.value === 'copy' ? 'cortex.moveCopy.sameSpotCopy' : 'cortex.moveCopy.sameSpot');
    return;
  }
  busy.value = true;
  error.value = null;
  try {
    await props.run({
      mode: mode.value,
      projectName: projectName.value,
      folder: target,
      name: finalName,
      keepArchives: keepArchives.value,
      openAfter: openAfter.value,
    });
    close();
  } catch (e) {
    error.value = e instanceof Error ? e.message : t('cortex.moveCopy.failed');
  } finally {
    busy.value = false;
  }
}
</script>

<template>
  <VModal
    :model-value="open"
    :title="$t('cortex.moveCopy.title')"
    size="sm"
    @update:model-value="(v: boolean) => emit('update:open', v)"
  >
    <form id="move-copy-document-form" class="flex flex-col gap-4" @submit.prevent="submit">
      <VSegment v-model="mode" :options="modeOptions" :aria-label="$t('cortex.moveCopy.title')" :disabled="busy" />
      <VCombobox
        v-model="projectName"
        :options="projectOptions"
        :label="$t('cortex.moveCopy.project')"
        select-on-focus
        :custom-value-hint="$t('cortex.moveCopy.unknownProject')"
        :no-matches-hint="$t('cortex.moveCopy.noMatches')"
        :disabled="busy"
      />
      <VCombobox
        v-model="folder"
        :options="folderOptions"
        :label="$t('cortex.moveCopy.folder')"
        :custom-value-hint="$t('cortex.moveCopy.newFolder')"
        :no-matches-hint="$t('cortex.moveCopy.noMatches')"
        :disabled="busy"
      />
      <VInput v-model="name" :label="$t('cortex.moveCopy.name')" :disabled="busy" />
      <VCheckbox
        v-if="mode === 'move' && !sameProject"
        v-model="keepArchives"
        :label="$t('cortex.moveCopy.keepArchives')"
        :help="$t('cortex.moveCopy.keepArchivesHelp')"
        :disabled="busy"
      />
      <VCheckbox v-model="openAfter" :label="$t('cortex.moveCopy.openAfter')" :disabled="busy" />
      <VAlert v-if="error" variant="error">{{ error }}</VAlert>
    </form>

    <template #actions>
      <VButton type="button" variant="secondary" :disabled="busy" @click="close">
        {{ $t('common.cancel') }}
      </VButton>
      <VButton type="submit" form="move-copy-document-form" variant="primary" :disabled="busy">
        {{ mode === 'move' ? $t('cortex.moveCopy.confirmMove') : $t('cortex.moveCopy.confirmCopy') }}
      </VButton>
    </template>
  </VModal>
</template>
