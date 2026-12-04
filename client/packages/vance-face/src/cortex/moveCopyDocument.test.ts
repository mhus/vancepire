// What is pinned: the order of the steps (everything saved first, the jump
// last), which server answers are errors and which are not, that a finished
// cross-project move is never reported as failed because the list refresh
// failed, and where "open afterwards" goes for the same vs. another project.
import { beforeEach, describe, expect, it, vi } from 'vitest';
import { moveOrCopyDocument, type MoveCopyDeps, type MoveCopyRequest } from './moveCopyDocument';

const calls: string[] = [];

function makeDeps(overrides: Partial<MoveCopyDeps> = {}): MoveCopyDeps {
  const track =
    <T>(name: string, value: T) =>
    (): Promise<T> => {
      calls.push(name);
      return Promise.resolve(value);
    };
  return {
    sourceProject: 'alpha',
    sourceId: 'doc-1',
    saveAllDirty: track('save', undefined),
    moveFile: vi.fn((_id: string, path: string) => {
      calls.push(`moveFile:${path}`);
      return Promise.resolve();
    }),
    moveChunk: vi.fn(() => {
      calls.push('moveChunk');
      return Promise.resolve({ moved: 1, skipped: 0, cursor: null, done: true });
    }),
    copyChunk: vi.fn(() => {
      calls.push('copyChunk');
      return Promise.resolve({ copied: 1, overwritten: 0, skipped: 0, cursor: null, done: true });
    }),
    lastError: () => null,
    closeTab: vi.fn(() => {
      calls.push('closeTab');
    }),
    loadList: vi.fn((project: string) => {
      calls.push(`loadList:${project}`);
      return Promise.resolve();
    }),
    openFile: vi.fn((id: string) => {
      calls.push(`openFile:${id}`);
      return Promise.resolve();
    }),
    revealCreated: vi.fn((path: string) => {
      calls.push(`reveal:${path}`);
      return Promise.resolve();
    }),
    findByPath: vi.fn(() => Promise.resolve({ id: 'copy-1' })),
    navigate: vi.fn((url: string) => {
      calls.push(`navigate:${url}`);
    }),
    messages: { failed: 'failed', moveSkipped: 'move skipped', copySkipped: 'copy skipped' },
    ...overrides,
  } as MoveCopyDeps;
}

function request(overrides: Partial<MoveCopyRequest> = {}): MoveCopyRequest {
  return {
    mode: 'move',
    projectName: 'alpha',
    folder: 'inbox',
    name: 'todo.md',
    keepArchives: true,
    openAfter: true,
    ...overrides,
  };
}

describe('moveOrCopyDocument', () => {
  beforeEach(() => {
    calls.length = 0;
  });

  describe('move inside the project', () => {
    it('renames, refreshes the list, opens the document and reveals it', async () => {
      await moveOrCopyDocument(request(), makeDeps());
      expect(calls).toEqual([
        'save',
        'moveFile:inbox/todo.md',
        'loadList:alpha',
        'openFile:doc-1',
        'reveal:inbox/todo.md',
      ]);
    });

    it('uses the bare name for the project root', async () => {
      await moveOrCopyDocument(request({ folder: '' }), makeDeps());
      expect(calls).toContain('moveFile:todo.md');
    });

    it('does not open the result when not asked to', async () => {
      await moveOrCopyDocument(request({ openAfter: false }), makeDeps());
      expect(calls).toEqual(['save', 'moveFile:inbox/todo.md', 'loadList:alpha']);
    });

    it('does not reach the chunk endpoint and does not navigate', async () => {
      const deps = makeDeps();
      await moveOrCopyDocument(request(), deps);
      expect(deps.moveChunk).not.toHaveBeenCalled();
      expect(deps.navigate).not.toHaveBeenCalled();
    });
  });

  describe('move to another project', () => {
    const toBeta = (o: Partial<MoveCopyRequest> = {}): MoveCopyRequest => request({ projectName: 'beta', ...o });

    it('moves via the chunk endpoint and jumps to the target project last', async () => {
      const deps = makeDeps();
      await moveOrCopyDocument(toBeta({ keepArchives: false }), deps);
      expect(deps.moveChunk).toHaveBeenCalledWith('alpha', {
        ids: ['doc-1'],
        targetProjectId: 'beta',
        targetFolder: 'inbox',
        targetName: 'todo.md',
        keepArchives: false,
      });
      expect(calls).toEqual([
        'save',
        'moveChunk',
        'closeTab',
        'loadList:alpha',
        'navigate:/cortex?project=beta&open=doc-1&doc=doc-1',
      ]);
    });

    it('stays where it is when not asked to open', async () => {
      const deps = makeDeps();
      await moveOrCopyDocument(toBeta({ openAfter: false }), deps);
      expect(deps.navigate).not.toHaveBeenCalled();
      expect(deps.closeTab).toHaveBeenCalledWith('doc-1');
    });

    it('fails with the server message and leaves the tab open', async () => {
      const deps = makeDeps({
        moveChunk: vi.fn(() => Promise.resolve(null)),
        lastError: () => 'boom',
      });
      await expect(moveOrCopyDocument(toBeta(), deps)).rejects.toThrow('boom');
      expect(deps.closeTab).not.toHaveBeenCalled();
      expect(deps.navigate).not.toHaveBeenCalled();
    });

    it('falls back to the generic message when the composable kept none', async () => {
      const deps = makeDeps({ moveChunk: vi.fn(() => Promise.resolve(null)) });
      await expect(moveOrCopyDocument(toBeta(), deps)).rejects.toThrow('failed');
    });

    it('treats "nothing moved" as an error', async () => {
      const deps = makeDeps({
        moveChunk: vi.fn(() => Promise.resolve({ moved: 0, skipped: 1, cursor: null, done: true })),
      });
      await expect(moveOrCopyDocument(toBeta(), deps)).rejects.toThrow('move skipped');
      expect(deps.closeTab).not.toHaveBeenCalled();
    });

    it('does not report a finished move as failed when the list refresh fails', async () => {
      const warn = vi.spyOn(console, 'warn').mockImplementation(() => {});
      const deps = makeDeps({ loadList: vi.fn(() => Promise.reject(new Error('list down'))) });
      await expect(moveOrCopyDocument(toBeta(), deps)).resolves.toBeUndefined();
      expect(deps.navigate).toHaveBeenCalledTimes(1);
      warn.mockRestore();
    });
  });

  describe('copy', () => {
    it('copies inside the project and opens the copy by its path', async () => {
      const deps = makeDeps();
      await moveOrCopyDocument(request({ mode: 'copy', name: 'todo-2.md' }), deps);
      expect(deps.copyChunk).toHaveBeenCalledWith('alpha', {
        ids: ['doc-1'],
        targetProjectId: 'alpha',
        targetFolder: 'inbox',
        targetName: 'todo-2.md',
      });
      expect(deps.findByPath).toHaveBeenCalledWith('alpha', 'inbox/todo-2.md');
      expect(calls).toEqual(['save', 'copyChunk', 'loadList:alpha', 'openFile:copy-1', 'reveal:inbox/todo-2.md']);
    });

    it('jumps to the copy in another project and keeps the source document', async () => {
      const deps = makeDeps();
      await moveOrCopyDocument(request({ mode: 'copy', projectName: 'beta' }), deps);
      expect(deps.closeTab).not.toHaveBeenCalled();
      expect(deps.navigate).toHaveBeenCalledWith('/cortex?project=beta&open=copy-1&doc=copy-1');
    });

    it('does not look the copy up when not asked to open it', async () => {
      const deps = makeDeps();
      await moveOrCopyDocument(request({ mode: 'copy', openAfter: false }), deps);
      expect(deps.findByPath).not.toHaveBeenCalled();
      expect(deps.openFile).not.toHaveBeenCalled();
    });

    it('treats "nothing copied" as an error', async () => {
      const deps = makeDeps({
        copyChunk: vi.fn(() =>
          Promise.resolve({ copied: 0, overwritten: 0, skipped: 1, cursor: null, done: true }),
        ),
      });
      await expect(moveOrCopyDocument(request({ mode: 'copy' }), deps)).rejects.toThrow('copy skipped');
    });

    it('counts an overwrite as a copy', async () => {
      const deps = makeDeps({
        copyChunk: vi.fn(() =>
          Promise.resolve({ copied: 0, overwritten: 1, skipped: 0, cursor: null, done: true }),
        ),
      });
      await expect(moveOrCopyDocument(request({ mode: 'copy' }), deps)).resolves.toBeUndefined();
    });
  });

  it('saves before anything else and stops when saving fails', async () => {
    const deps = makeDeps({ saveAllDirty: vi.fn(() => Promise.reject(new Error('save failed'))) });
    await expect(moveOrCopyDocument(request({ projectName: 'beta' }), deps)).rejects.toThrow('save failed');
    expect(deps.moveChunk).not.toHaveBeenCalled();
    expect(deps.navigate).not.toHaveBeenCalled();
  });
});
