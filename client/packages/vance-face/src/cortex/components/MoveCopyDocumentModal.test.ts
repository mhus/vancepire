// @vitest-environment jsdom
//
// The move/copy dialog of the Cortex File menu. What is pinned: the defaults
// (where the document is now), the refusals that never reach the server (same
// spot, a name that is a path, an unknown project), when the version-history
// checkbox exists, that the current project is a valid choice even where the
// project list hides it, that a slow folder answer for a project chosen
// earlier never replaces the current project's suggestions, and that a failing
// `run` keeps the dialog open with the message.
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest';
import { mount, flushPromises, type VueWrapper } from '@vue/test-utils';
import { createI18n } from 'vue-i18n';
import { VCheckbox, VCombobox } from '@vance/components';
import en from '@/i18n/en';

const state = vi.hoisted(() => ({
  projects: null as null | { value: { name: string; title?: string }[] },
  folders: null as null | { value: string[] },
  folderCalls: [] as { project: string; resolve: (folders: string[]) => void }[],
}));

vi.mock('@/composables/useTenantProjects', async () => {
  const { ref: vueRef } = await import('vue');
  state.projects = vueRef([{ name: 'alpha' }, { name: 'beta' }]);
  return {
    useTenantProjects: () => ({ projects: state.projects, reload: vi.fn().mockResolvedValue(undefined) }),
  };
});

vi.mock('@/composables/useDocuments', async () => {
  const { ref: vueRef } = await import('vue');
  state.folders = vueRef<string[]>([]);
  return {
    useDocuments: () => ({
      folders: state.folders,
      loadFolders: (project: string) =>
        new Promise<void>((done) => {
          state.folderCalls.push({
            project,
            resolve: (folders) => {
              state.folders!.value = folders;
              done();
            },
          });
        }),
    }),
  };
});

import MoveCopyDocumentModal, { type MoveCopyRequest } from './MoveCopyDocumentModal.vue';

// jsdom has no modal <dialog>; VModal drives it through these two calls.
HTMLDialogElement.prototype.showModal = function showModal(this: HTMLDialogElement): void {
  this.setAttribute('open', '');
};
HTMLDialogElement.prototype.close = function close(this: HTMLDialogElement): void {
  this.removeAttribute('open');
};

const i18n = createI18n({ legacy: false, locale: 'en', messages: { en } });

// eslint-disable-next-line @typescript-eslint/no-explicit-any
type Wrapper = VueWrapper<any>;

function mountDialog(run: (r: MoveCopyRequest) => Promise<void> = async () => {}, currentProject = 'alpha'): Wrapper {
  return mount(MoveCopyDocumentModal, {
    props: { open: true, currentProject, currentPath: 'notes/todo.md', run },
    global: { plugins: [i18n] },
    attachTo: document.body,
  });
}

function inputs(wrapper: Wrapper): { project: Wrapper; folder: Wrapper; name: Wrapper } {
  const all = wrapper.findAll('input:not([type=checkbox])');
  return { project: all[0] as Wrapper, folder: all[1] as Wrapper, name: all[2] as Wrapper };
}

async function submit(wrapper: Wrapper): Promise<void> {
  await wrapper.find('form').trigger('submit');
  await flushPromises();
}

async function chooseProject(wrapper: Wrapper, project: string): Promise<void> {
  const input = inputs(wrapper).project;
  await input.setValue(project);
  await input.trigger('blur');
  await flushPromises();
}

describe('MoveCopyDocumentModal', () => {
  beforeEach(() => {
    state.folderCalls.length = 0;
    state.folders!.value = [];
    state.projects!.value = [{ name: 'alpha' }, { name: 'beta' }];
  });

  afterEach(() => {
    document.body.innerHTML = '';
  });

  it('starts at the current project, folder and name', () => {
    const wrapper = mountDialog();
    const { project, folder, name } = inputs(wrapper);
    expect((project.element as HTMLInputElement).value).toBe('alpha');
    expect((folder.element as HTMLInputElement).value).toBe('notes');
    expect((name.element as HTMLInputElement).value).toBe('todo.md');
  });

  it('refuses the unchanged spot without calling run, for move and for copy', async () => {
    const run = vi.fn().mockResolvedValue(undefined);
    const wrapper = mountDialog(run);
    await submit(wrapper);
    expect(run).not.toHaveBeenCalled();
    expect(wrapper.text()).toContain(en.cortex.moveCopy.sameSpot);

    const copy = wrapper.findAll('button').find((b) => b.text() === en.cortex.moveCopy.copy);
    await copy!.trigger('click');
    await submit(wrapper);
    expect(run).not.toHaveBeenCalled();
    expect(wrapper.text()).toContain(en.cortex.moveCopy.sameSpotCopy);
  });

  it.each(['a/b.md', 'a\\b.md', '.', '..', '   '])('refuses the name %j', async (bad) => {
    const run = vi.fn().mockResolvedValue(undefined);
    const wrapper = mountDialog(run);
    await inputs(wrapper).name.setValue(bad);
    await submit(wrapper);
    expect(run).not.toHaveBeenCalled();
  });

  it('refuses a project that is not in the list', async () => {
    const run = vi.fn().mockResolvedValue(undefined);
    const wrapper = mountDialog(run);
    await chooseProject(wrapper, 'nope');
    await submit(wrapper);
    expect(run).not.toHaveBeenCalled();
    expect(wrapper.text()).toContain(en.cortex.moveCopy.unknownProject);
  });

  it('offers the current project even when the list hides it', async () => {
    state.projects!.value = [{ name: 'beta' }];
    const run = vi.fn().mockResolvedValue(undefined);
    const wrapper = mountDialog(run, '_tenant');
    await inputs(wrapper).folder.setValue('inbox');
    await inputs(wrapper).folder.trigger('blur');
    await submit(wrapper);
    expect(run).toHaveBeenCalledTimes(1);
    expect(run.mock.calls[0][0]).toMatchObject({ projectName: '_tenant', folder: 'inbox' });
  });

  it('reports the choices to run, with the folder normalised', async () => {
    const run = vi.fn().mockResolvedValue(undefined);
    const wrapper = mountDialog(run);
    await chooseProject(wrapper, 'beta');
    await inputs(wrapper).folder.setValue('/archive/2026/');
    await inputs(wrapper).folder.trigger('blur');
    await inputs(wrapper).name.setValue('done.md');
    await submit(wrapper);
    expect(run).toHaveBeenCalledWith({
      mode: 'move',
      projectName: 'beta',
      folder: 'archive/2026',
      name: 'done.md',
      keepArchives: true,
      openAfter: true,
    });
  });

  it('shows the version-history choice only for a move into another project', async () => {
    const wrapper = mountDialog();
    const hasKeep = (): boolean =>
      wrapper.findAllComponents(VCheckbox).some((c) => c.props('label') === en.cortex.moveCopy.keepArchives);
    expect(hasKeep()).toBe(false);
    await chooseProject(wrapper, 'beta');
    expect(hasKeep()).toBe(true);
    const copy = wrapper.findAll('button').find((b) => b.text() === en.cortex.moveCopy.copy);
    await copy!.trigger('click');
    expect(hasKeep()).toBe(false);
  });

  it('keeps the dialog open and shows the message when run fails', async () => {
    const run = vi.fn().mockRejectedValue(new Error('name taken'));
    const wrapper = mountDialog(run);
    await inputs(wrapper).name.setValue('other.md');
    await submit(wrapper);
    expect(wrapper.text()).toContain('name taken');
    expect(wrapper.emitted('update:open')).toBeUndefined();
  });

  it('closes after a successful run', async () => {
    const wrapper = mountDialog();
    await inputs(wrapper).name.setValue('other.md');
    await submit(wrapper);
    expect(wrapper.emitted('update:open')?.at(-1)).toEqual([false]);
  });

  it('ignores a late folder answer for a project chosen earlier', async () => {
    const wrapper = mountDialog();
    expect(state.folderCalls.map((c) => c.project)).toEqual(['alpha']);
    await chooseProject(wrapper, 'beta');
    expect(state.folderCalls.map((c) => c.project)).toEqual(['alpha', 'beta']);

    state.folderCalls[1].resolve(['from-beta']);
    await flushPromises();
    state.folderCalls[0].resolve(['from-alpha']);
    await flushPromises();

    const folderOptions = wrapper.findAllComponents(VCombobox)[1].props('options') as { value: string }[];
    expect(folderOptions.map((o) => o.value)).toEqual(['', 'from-beta']);
  });
});
