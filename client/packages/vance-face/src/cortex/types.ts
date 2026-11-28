/**
 * In-memory representation of a document open in Cortex. Mirrors the
 * server's DocumentDto, plus a {@code dirty} flag tracking unsaved
 * edits in the current tab.
 */
export interface CortexDocument {
  id: string;
  path: string;
  name: string;
  title?: string | null;
  mimeType?: string | null;
  /**
   * Document kind from {@code DocumentDto.kind} — e.g. "list",
   * "checklist", "tree", "records", "sheet", "chart", "graph", "image".
   * The DocumentTabShell uses {@code (kind, mimeType)} pairs to pick a
   * typed-model renderer; absent / unknown kinds fall back to the
   * Code-Tab.
   */
  kind?: string | null;
  inlineText: string;
  /** True when {@link inlineText} has been edited since load/save. */
  dirty: boolean;
  /**
   * Snapshot of {@link inlineText} as of the last server-acknowledged
   * sync — set on every load and after every successful save. Drives the
   * dirty check the live-change reaction layer consults to decide
   * whether a {@code documents.changed} event can be absorbed silently
   * or needs a conflict banner; Phase B will also use it as the
   * {@code text1} side of a 3-way merge.
   */
  baselineInlineText: string;
  /**
   * Last hash the deep-validator reviewed. Populated from
   * {@code DocumentDto.lastDeepReviewedHash}; the cached-warnings
   * panel uses it to decide whether the cached findings still apply
   * to the current body.
   */
  lastDeepReviewedHash?: string | null;
  /**
   * JSON-encoded {@code ScriptDeepWarning[]} from the most recent
   * deep-validate run, mirrored from the server DTO so the dialog
   * can show "cached findings" without an extra fetch.
   */
  lastDeepReviewWarningsJson?: string | null;

  /**
   * Accent color from the restricted 12-value palette; {@code null}
   * means no color set. Mirrors {@code DocumentDto.color} /
   * {@code DocumentSummary.color} so the file tree and the properties
   * panel render the same accent without an extra fetch.
   */
  color?: import('@vance/generated').AccentColor | null;

  // ─── Mirrored DocumentDto metadata ──────────────────────────────
  // Populated on the full {@code openFile} fetch (not on the list
  // summary) so the Properties panel can render them without an
  // extra round-trip. Stay {@code null}/undefined on documents that
  // are still represented only by their {@link DocumentSummary}.
  tags?: string[] | null;
  size?: number | null;
  createdAtMs?: number | null;
  createdBy?: string | null;
  summary?: string | null;
  summarizedAtMs?: number | null;
  autoSummary?: boolean | null;
  summaryDirty?: boolean | null;
  ragEnabled?: boolean | null;
  /**
   * Parsed front-matter (or upload-inferred) headers from the backend's
   * {@code DocumentDocument.headers}. Read-only metadata surfaced in
   * the Properties panel. Empty for documents without front matter.
   */
  headers?: Record<string, string>;
  /**
   * Sticky-notes attached to this document, keyed by note id. Loaded
   * once together with the document; mutated through the dedicated
   * {@code /notes} REST endpoints via the {@code useDocumentNotes}
   * composable. Empty when the document has no notes.
   */
  notes?: Record<string, import('@vance/generated').DocumentNoteDto>;

  /**
   * Soft document-lock — writer roles blocked from mutating the
   * document. Mirrors {@code DocumentDto.lockedFor}; mutated through
   * the dedicated {@code PATCH /lock} endpoint via
   * {@code cortexStore.updateLock}. Empty when no lock is set.
   */
  lockedFor?: import('@vance/generated').WriterRole[];

  /**
   * Review state — who last wrote the content and whether a person approved
   * it. Mirrors {@code DocumentDto.reviewState}.
   */
  reviewState?: import('@vance/generated').ReviewState;

  /** The last review decision (who, when, why); absent until a person decided. */
  review?: import('@vance/generated').DocumentReviewDto;

  /**
   * Age-encryption state of the tab. Set by the store's load path for
   * every age-encrypted document (see {@code cortex/ageDocument.ts});
   * absent for ordinary documents. While unlocked, {@code kind} /
   * {@code mimeType} carry the *inner* (decrypted) values so binding
   * resolution dispatches to the inner editor — the server-visible age
   * markers live here instead.
   */
  age?: AgeTabState;
}

/**
 * State of an open age-encrypted document (planning/archive/age-encryption.md
 * §5.1–5.3).
 */
export interface AgeTabState {
  /** The armored body as last loaded from the server — decrypt source for unlock retries. */
  readonly armored: string;
  /** No available secret fit — the tab renders the locked view instead of an editor. */
  locked: boolean;
  /** Why the last unlock failed: {@code 'notArmored'} for corrupt bodies, {@code 'noKey'} when no secret fit. */
  error: 'noKey' | 'notArmored' | null;
  /** The document's server-side kind / mime (the age markers). */
  readonly originalKind: string | null;
  readonly originalMimeType: string | null;
  /** Index into the key store's passphrase list, when a passphrase unlocked — the save path re-encrypts with it. */
  unlockedPassphraseIndex?: number | null;
}

/**
 * Folder-tree node, assembled from the folder listings loaded so far
 * (see {@code folderTree.ts}). One node per folder the session has heard
 * of — which is not the same as one per folder that has been read.
 */
/** What the server says about a package folder. */
export interface FolderPackage {
  /** The application type ({@code kanban}, {@code wiki}, …) or {@code null}. */
  app: string | null;
  /**
   * The manifest document's id, once the folder's rows are loaded. The
   * manifest is the package itself, so the tree does not list it as a file;
   * this is how the package row knows when its own app is the active tab.
   */
  manifestId?: string | null;
}

export interface FolderNode {
  /** Full path prefix, e.g. {@code "utils/math"} */
  path: string;
  /** Last path segment, e.g. {@code "math"} */
  name: string;
  /**
   * Set when this folder is a package — it holds an application manifest and
   * is opened as a unit instead of browsed. Known from the parent's listing,
   * so it is there before the folder itself has been loaded.
   */
  package: FolderPackage | null;
  /** Direct sub-folders — empty until this folder has been loaded. */
  children: FolderNode[];
  /** Files directly inside this folder — likewise. */
  files: CortexDocument[];
  /**
   * Whether this folder's listing has been fetched. A node can exist
   * without it: the parent's listing names the folder, and only opening it
   * asks the server what is inside.
   */
  loaded: boolean;
  /** A fetch for this folder is in flight. */
  loading: boolean;
  /** Why the last fetch failed, or {@code null}. */
  error: string | null;
  /**
   * Files the server counted but did not send (one page per folder). Shown
   * as a row rather than dropped: a silently truncated folder is what made
   * documents look deleted.
   */
  moreFiles: number;
}

