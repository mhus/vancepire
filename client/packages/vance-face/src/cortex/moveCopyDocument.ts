/**
 * The action behind the Cortex "Move / copy to…" dialog: what happens to the
 * active document and to the view once the user confirmed.
 *
 * <p>Same project: the move is a rename, the tree is refreshed and the result
 * opened in place. Another project: the move goes through the chunk endpoint
 * (the row is re-homed, version history optional), a copy likewise; the result
 * is opened by a hard jump to that project, because the whole Cortex view state
 * lives in the URL — the same jump a cross-project `vance:` link takes.
 *
 * <p>Everything the action touches arrives through {@link MoveCopyDeps}, so the
 * sequence (save first, fail loudly, never report a finished move as failed,
 * jump last) is testable without the store, the network or `window`.
 */
import type { DocumentCopyChunkResponse, DocumentMoveChunkResponse } from '@vance/generated';

export type MoveCopyMode = 'move' | 'copy';

export interface MoveCopyRequest {
  mode: MoveCopyMode;
  projectName: string;
  /** Folder without leading/trailing slash; empty for the project root. */
  folder: string;
  /** Final file name. */
  name: string;
  /** Move across projects only: the version history follows the document. */
  keepArchives: boolean;
  /** Open the result afterwards (switching project if it lives elsewhere). */
  openAfter: boolean;
}

export interface MoveCopyDeps {
  /** Project of the document being moved or copied. */
  sourceProject: string;
  /** Id of the document (the active tab). */
  sourceId: string;
  /** Flush every unsaved tab — a cross-project jump reloads the page. */
  saveAllDirty: () => Promise<void>;
  /** Same-project move: change the path of one document. */
  moveFile: (id: string, newPath: string) => Promise<void>;
  moveChunk: (
    project: string,
    args: {
      ids: string[];
      targetProjectId: string;
      targetFolder: string;
      targetName: string;
      keepArchives: boolean;
    },
  ) => Promise<DocumentMoveChunkResponse | null>;
  copyChunk: (
    project: string,
    args: { ids: string[]; targetProjectId: string; targetFolder: string; targetName: string },
  ) => Promise<DocumentCopyChunkResponse | null>;
  /** Message of the last failed chunk call, if the composable kept one. */
  lastError: () => string | null;
  closeTab: (id: string) => void;
  loadList: (project: string) => Promise<void>;
  openFile: (id: string) => Promise<void>;
  /** Expand the tree to a path; must not throw (best effort). */
  revealCreated: (path: string) => Promise<void>;
  /** Look up a document by project and path (to open a fresh copy). */
  findByPath: (project: string, path: string) => Promise<{ id: string }>;
  /** Hard navigation to the given app URL. */
  navigate: (url: string) => void;
  messages: { failed: string; moveSkipped: string; copySkipped: string };
}

export async function moveOrCopyDocument(req: MoveCopyRequest, deps: MoveCopyDeps): Promise<void> {
  const { sourceProject, sourceId } = deps;
  await deps.saveAllDirty();
  const sameProject = req.projectName === sourceProject;
  const newPath = req.folder ? `${req.folder}/${req.name}` : req.name;
  let openId: string | null = null;

  if (req.mode === 'move') {
    if (sameProject) {
      await deps.moveFile(sourceId, newPath);
    } else {
      const res = await deps.moveChunk(sourceProject, {
        ids: [sourceId],
        targetProjectId: req.projectName,
        targetFolder: req.folder,
        targetName: req.name,
        keepArchives: req.keepArchives,
      });
      if (!res) throw new Error(deps.lastError() ?? deps.messages.failed);
      if (res.moved === 0) throw new Error(deps.messages.moveSkipped);
      deps.closeTab(sourceId);
      // The move is done; a failing list refresh must not report it as failed
      // (the dialog would stay open on a different active tab).
      await deps.loadList(sourceProject).catch((e: unknown) => {
        console.warn('Failed to refresh the file list after a move', e);
      });
    }
    openId = sourceId;
  } else {
    const res = await deps.copyChunk(sourceProject, {
      ids: [sourceId],
      targetProjectId: req.projectName,
      targetFolder: req.folder,
      targetName: req.name,
    });
    if (!res) throw new Error(deps.lastError() ?? deps.messages.failed);
    if (res.copied + res.overwritten === 0) throw new Error(deps.messages.copySkipped);
    if (req.openAfter) {
      openId = (await deps.findByPath(req.projectName, newPath)).id;
    }
  }

  if (sameProject) {
    await deps.loadList(sourceProject);
    if (req.openAfter && openId) {
      await deps.openFile(openId);
      await deps.revealCreated(newPath);
    }
    return;
  }
  if (req.openAfter && openId) {
    const params = new URLSearchParams({ project: req.projectName, open: openId, doc: openId });
    deps.navigate(`/cortex?${params}`);
  }
}
