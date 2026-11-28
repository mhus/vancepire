<script setup lang="ts">
/**
 * Generic Tab-Shell for the Cortex view. Wraps every doc-type in a
 * shared toolbar (path, reload, properties-deep-link, dirty indicator,
 * mime-type) and dispatches the body to the view component the
 * docTypeRegistry resolved.
 *
 * Modes:
 *  - {@code 'code'}          → CodeEditor from `@vance/components`, with
 *    text-selection mirroring into the cortex store so the
 *    {@code doc_get_selection} client tool can surface it.
 *  - {@code 'image'}         → ImageView from `src/document/`, read-only.
 *  - {@code 'typed-model'}   → domain view from `src/document/` (Tree,
 *    List, Checklist, Records, Chart, Sheet, Graph, Diagram, Slides,
 *    Mindmap). The shell parses {@code inlineText} via the binding's
 *    codec, passes the parsed model as {@code :doc}, listens for
 *    {@code @update:doc} and serializes back. Parse errors fall back
 *    to a CodeEditor view on the raw text so the user can rescue
 *    malformed documents.
 *  - {@code 'kind-registry'} → view + codec resolved from
 *    {@code @vance/kind-registry} (the host's built-ins). Same render contract as {@code typed-model}; the host
 *    just sourced the entry differently.
 */
import { computed, inject, onBeforeUnmount, ref, shallowRef, toRef, watch } from 'vue';
import type { Ref } from 'vue';
import { useI18n } from 'vue-i18n';
import {
  CodeEditor,
  VButton,
  VIconButton,
  VLockBadge,
  VReviewBadge,
  VSegment,
  accentColorDotClass,
  provideDocumentReferrer,
  useConfirm,
} from '@/components';
import { brainFetch, brainFetchBlob } from '@vance/shared';
import type { DocumentDto, FollowUpRequestDto, FollowUpResponseDto } from '@vance/generated';
import { ReviewState, WriterRole } from '@vance/generated';
import type { FollowUpExtensionOptions } from '@/components';
import { resolveKindFor } from '@vance/kind-registry';
import ImageView from '@/kindViews/ImageView.vue';
import DocumentPreview from '@/kindViews/DocumentPreview.vue';
import type { CortexDocument } from '../types';
import { useCortexStore } from '../stores/cortexStore';
import { resolveBinding } from '../docTypeRegistry';
import { useViewEditMode } from '../useViewEditMode';
import { resolveRunAdapter } from '../runners/runnerRegistry';
import { hasServerTag, isJsDocument } from '../runners/jsDocument';
import type { RunHandle } from '../runners/types';
import { useDocumentNotes } from '../composables/useDocumentNotes';
import { useScriptValidation } from '../composables/useScriptValidation';
import CortexValidatePanel from './CortexValidatePanel.vue';
import CortexHactarDialog from './CortexHactarDialog.vue';
import DocumentPropertiesPanel from './DocumentPropertiesPanel.vue';
import DocumentNotesPanel from './DocumentNotesPanel.vue';

interface Props {
  document: CortexDocument;
  /** Chat session id — Hactar binds its think-process to this session. */
  sessionId?: string | null;
}

const props = defineProps<Props>();

const emit = defineEmits<{
  (e: 'update', text: string): void;
}>();

const store = useCortexStore();
const { t } = useI18n();
const confirmAction = useConfirm();

const binding = computed(() => resolveBinding(props.document));

// A tab is one document, which makes it the right place to declare the
// base for relative `vance:` references rendered inside it — a link
// reading `vance:analysis.yaml` in this document means the file next to
// *this* document. Embedded content re-declares its own (see
// EmbeddedKindBox), so nesting resolves against the innermost document.
provideDocumentReferrer(computed(() => props.document.path ?? ''));

const reloading = ref(false);
const downloading = ref(false);

async function onDownload(): Promise<void> {
  if (downloading.value) return;
  downloading.value = true;
  try {
    const { blob, filename } = await brainFetchBlob(
      `documents/${encodeURIComponent(props.document.id)}/content?download=true`,
    );
    const url = URL.createObjectURL(blob);
    try {
      const a = window.document.createElement('a');
      a.href = url;
      a.download = filename ?? props.document.name;
      a.style.display = 'none';
      window.document.body.appendChild(a);
      a.click();
      a.remove();
    } finally {
      setTimeout(() => URL.revokeObjectURL(url), 0);
    }
  } catch (e) {
    console.warn('Failed to download document', e);
  } finally {
    downloading.value = false;
  }
}

/** Age tabs save manually — the toolbar's explicit encrypt-and-save (planning §5.3). */
async function onManualSave(): Promise<void> {
  await store.saveTab(props.document.id, { manual: true });
}

async function onReload(): Promise<void> {
  if (reloading.value) return;
  if (props.document.dirty) {
    const ok = await confirmAction({
      title: t('cortex.shell.reloadDirtyTitle'),
      message: t('cortex.shell.reloadDirtyMessage', { path: props.document.path }),
      confirmLabel: t('cortex.shell.reload'),
    });
    if (!ok) return;
  }
  reloading.value = true;
  try {
    await store.reloadTab(props.document.id);
  } catch (e) {
    console.warn('Failed to reload document', e);
  } finally {
    reloading.value = false;
  }
}

// Properties panel state — persisted per browser tab in sessionStorage
// so the user's preference survives doc switches inside the same
// session, but doesn't bleed across browser tabs / restarts.
const PROPS_OPEN_KEY = 'editor:propertiesOpen';
function loadPropsOpen(): boolean {
  try {
    return sessionStorage.getItem(PROPS_OPEN_KEY) === '1';
  } catch {
    return false;
  }
}
const propertiesOpen = ref(loadPropsOpen());
watch(propertiesOpen, (v) => {
  try {
    sessionStorage.setItem(PROPS_OPEN_KEY, v ? '1' : '0');
  } catch { /* sessionStorage unavailable */ }
});

// Notes panel state — same sessionStorage pattern as propertiesOpen.
// Open per-browser-tab default; survives doc-switches within the same
// editor session but doesn't bleed across browser tabs.
const NOTES_OPEN_KEY = 'editor:notesOpen';
function loadNotesOpen(): boolean {
  try {
    return sessionStorage.getItem(NOTES_OPEN_KEY) === '1';
  } catch {
    return false;
  }
}
const notesOpen = ref(loadNotesOpen());
watch(notesOpen, (v) => {
  try {
    sessionStorage.setItem(NOTES_OPEN_KEY, v ? '1' : '0');
  } catch { /* sessionStorage unavailable */ }
});

// Sticky-notes composable — wired to this tab's document. Mutates the
// document's embedded `notes` map directly (it's the same reactive
// object the store owns), so the editor's gutter dots and the panel
// list update without a parent refetch.
const documentRef = toRef(props, 'document') as unknown as
    import('vue').Ref<CortexDocument | null>;
const docNotes = useDocumentNotes(documentRef);

/**
 * Highlighted note in the panel — set by a click on a gutter anchor in
 * the editor. The panel watches this and scroll-into-view + pulses the
 * matching card briefly.
 */
const highlightedNoteId = ref<string | null>(null);

async function onAddUnanchoredNote(): Promise<void> {
  if (!notesOpen.value) notesOpen.value = true;
  const created = await docNotes.addNote('', null);
  if (created) highlightedNoteId.value = created.id;
}

async function onUpdateNote(noteId: string, patch: { text?: string; done?: boolean }): Promise<void> {
  await docNotes.updateNote(noteId, patch);
}

async function onDeleteNote(noteId: string): Promise<void> {
  await docNotes.deleteNote(noteId);
  if (highlightedNoteId.value === noteId) highlightedNoteId.value = null;
}

async function onReorderNote(noteId: string, toIndex: number): Promise<void> {
  await docNotes.moveNoteTo(noteId, toIndex);
}

function onJumpToLine(_line: number): void {
  // Editor scroll-to-line is a v2 — for now the gutter dot is visible
  // anyway when the user opens the panel. Hook left intentionally
  // empty until CodeEditor gains a programmatic-scroll API.
}

/** Editor → panel: clicked the dot at this line. */
function onNoteAnchorClick(line: number): void {
  const note = docNotes.noteAtLine(line);
  if (!note) return;
  if (!notesOpen.value) notesOpen.value = true;
  highlightedNoteId.value = note.id;
}

/** Editor → panel: clicked the empty gutter at this line. Create new note. */
async function onNoteGutterClick(line: number): Promise<void> {
  if (!notesOpen.value) notesOpen.value = true;
  const created = await docNotes.addNote('', line);
  if (created) highlightedNoteId.value = created.id;
}

// A USER-locked document still shows the Edit view (so the user can
// read the code with full syntax highlighting), but the editor is
// read-only — keystrokes are dropped, save is moot. The lock badge in
// the header carries the visual cue; the editor itself just gates the
// keystrokes via CodeEditor's readOnly prop. The other lock roles
// don't affect the human user's view — AI and KIT block other writer
// classes.
const isUserLocked = computed<boolean>(() =>
  (props.document.lockedFor ?? []).includes(WriterRole.USER),
);

const isReadOnly = computed<boolean>(() => isUserLocked.value);

// Derive a language hint for CodeEditor. Path extension wins over the
// server-supplied mime: a file named {@code foo.js} should highlight
// as JS whether the server returns {@code text/javascript},
// {@code application/octet-stream} or nothing at all. Server mime is
// only consulted when the extension doesn't pin a language.
const effectiveMimeType = computed<string>(() => {
  const lower = props.document.path.toLowerCase();
  if (lower.endsWith('.md') || lower.endsWith('.markdown')) return 'text/markdown';
  if (lower.endsWith('.json')) return 'application/json';
  if (lower.endsWith('.yaml') || lower.endsWith('.yml')) return 'application/yaml';
  if (
    lower.endsWith('.js')
    || lower.endsWith('.mjs')
    || lower.endsWith('.mjsh')
    || lower.endsWith('.cjs')
  ) return 'text/javascript';
  if (lower.endsWith('.ts') || lower.endsWith('.tsx')) return 'text/typescript';
  if (lower.endsWith('.py')) return 'text/x-python';
  if (lower.endsWith('.sh') || lower.endsWith('.bash')) return 'text/x-shellscript';
  if (lower.endsWith('.r')) return 'text/x-r';
  if (lower.endsWith('.java')) return 'text/x-java';
  if (lower.endsWith('.html') || lower.endsWith('.htm')) return 'text/html';
  if (lower.endsWith('.css')) return 'text/css';
  if (lower.endsWith('.xml')) return 'application/xml';
  if (lower.endsWith('.sql')) return 'application/sql';
  if (lower.endsWith('.tex') || lower.endsWith('.sty') || lower.endsWith('.cls') || lower.endsWith('.ltx') || lower.endsWith('.dtx')) return 'text/x-tex';
  if (lower.endsWith('.bib') || lower.endsWith('.bst')) return 'text/x-bibtex';
  const explicit = props.document.mimeType;
  return explicit && explicit.trim() ? explicit : 'text/plain';
});

interface RawSelection {
  from: number;
  to: number;
  text: string;
}

// ─── Follow-up suggestion config ───
// Wired to POST /brain/{tenant}/follow-up/{project} in edit mode
// (cursor set). The CodeEditor's idle-trigger fires after 3s of
// inactivity and calls this fetch callback with the full doc text
// and cursor offset. The user can switch the whole feature off via
// the View menu ("Auto — suggest completions on idle"); EditorApp
// provides the toggle and cortexUrl persists it in the URL.
const followUpEnabled = inject<Ref<boolean>>('vance:follow-up-enabled', ref(true));
const followUpOptions = computed<FollowUpExtensionOptions | null>(() => {
  const project = store.projectId;
  if (!project || !followUpEnabled.value) return null;
  return {
    fetch: async (text: string, cursor: number): Promise<string | null> => {
      const body: FollowUpRequestDto = {
        text,
        cursor,
        count: 1,
        mode: 'text-editor',
      };
      const resp = await brainFetch<FollowUpResponseDto>(
        'POST',
        `follow-up/${encodeURIComponent(project)}`,
        { body },
      );
      const first = resp.suggestions?.[0]?.text?.trim() ?? null;
      return first && first.length > 0 ? first : null;
    },
    acceptHint: '↹ Tab',
  };
});

function onSelectionChanged(sel: RawSelection): void {
  if (sel.from === sel.to || !sel.text) {
    store.clearSelection();
    return;
  }
  store.setSelection({
    docId: props.document.id,
    docPath: props.document.path,
    from: sel.from,
    to: sel.to,
    text: sel.text,
  });
}

onBeforeUnmount(() => {
  store.clearSelection();
});

// ImageView and the addon kind views consume a DocumentDto. Build a
// partial DTO from the trimmed CortexDocument shape — required-but-
// unused fields get inert defaults that don't affect rendering.
const docDtoForView = computed<DocumentDto>(() => ({
  reviewState: props.document.reviewState ?? ReviewState.UNKNOWN,
  id: props.document.id,
  projectId: store.projectId ?? '',
  path: props.document.path,
  name: props.document.name,
  title: props.document.title ?? undefined,
  mimeType: props.document.mimeType ?? undefined,
  size: 0,
  tags: [],
  inline: !!props.document.inlineText,
  inlineText: props.document.inlineText || undefined,
  kind: props.document.kind ?? undefined,
  headers: {},
  autoSummary: false,
  summaryDirty: false,
  notes: props.document.notes ?? {},
  lockedFor: props.document.lockedFor ?? [],
}));

// ─── Parse / serialize for typed-model + kind-registry modes ─────
//
// Both modes share the same render contract. They differ only in how
// the parse/serialize function pair is sourced — typed-model uses our
// hand-rolled codec, kind-registry uses KindEntry.parse/serialize. The
// shell hides that detail from the view.

interface CodecPair {
  parse?: (body: string, mime: string) => unknown;
  serialize?: (doc: unknown, mime: string) => string;
  isParseError?: (e: unknown) => boolean;
}

const codecPair = computed<CodecPair | null>(() => {
  const b = binding.value;
  if (b.mode === 'typed-model' && b.codec) {
    return {
      parse: b.codec.parse,
      serialize: b.codec.serialize,
    };
  }
  if (b.mode === 'kind-registry' && b.kindEntry) {
    return {
      parse: b.kindEntry.parse as CodecPair['parse'],
      serialize: b.kindEntry.serialize as CodecPair['serialize'],
      isParseError: b.kindEntry.isParseError,
    };
  }
  return null;
});

interface ParseResult {
  model: unknown | null;
  error: string | null;
}

const parseResult = computed<ParseResult>(() => {
  const pair = codecPair.value;
  if (!pair?.parse) {
    return { model: null, error: null };
  }
  const mime = props.document.mimeType ?? '';
  try {
    return { model: pair.parse(props.document.inlineText, mime), error: null };
  } catch (e) {
    // KindEntry.isParseError lets the view distinguish its own codec
    // errors (show the banner) from unrelated bugs (rethrow). Hand-
    // rolled bindings don't provide one — treat every throw as parse.
    const isParseErr = pair.isParseError ? pair.isParseError(e) : true;
    if (!isParseErr) throw e;
    const msg = e instanceof Error ? e.message : String(e);
    return { model: null, error: msg };
  }
});

function onModelUpdate(model: unknown): void {
  const pair = codecPair.value;
  if (!pair?.serialize) return; // read-only view (e.g. mindmap render)
  const mime = props.document.mimeType ?? '';
  let text: string;
  try {
    text = pair.serialize(model, mime);
  } catch (e) {
    console.warn('Codec serialize failed; dropping update', e);
    return;
  }
  if (text !== props.document.inlineText) {
    emit('update', text);
  }
}

// Active view for the 'view-modes' (typed-model + kind-registry).
// KindEntry has both .editor (preferred) and .view (fallback);
// typed-model has just .view.
import type { Component } from 'vue';
const activeView = computed<Component | undefined>(() => {
  const b = binding.value;
  if (b.mode === 'typed-model') return b.view;
  if (b.mode === 'kind-registry') return b.kindEntry?.editor ?? b.kindEntry?.view;
  return undefined;
});

// What gets passed to the view: a parsed model when there's a parser,
// otherwise the DocumentDto so display-only views (PDF-like addons)
// can fetch their own bytes.
const viewBindings = computed<Record<string, unknown>>(() => {
  if (codecPair.value?.parse) {
    // projectId + docPath let identity-aware typed-model views (Sheet)
    // call their server endpoints; other views ignore the extra props.
    return {
      doc: parseResult.value.model,
      projectId: store.projectId ?? '',
      docPath: props.document.path,
      // Offered, not enforced — a view that knows the prop can grey its
      // controls out, one that does not simply ignores it (same contract as
      // projectId / docPath above) and is caught by the guard in
      // onModelUpdate instead.
      readOnly: isReadOnly.value,
    };
  }
  return { document: docDtoForView.value };
});

const isViewMode = computed<boolean>(
  () => binding.value.mode === 'typed-model' || binding.value.mode === 'kind-registry',
);

// Documents in the catch-all 'code' binding can still have a
// live-preview component — Markdown (rendered HTML) and TeX (KaTeX
// formulas) are the built-in examples. The Kind Registry's
// codePreview field supplies the component; when set, the shell
// shows a View/Edit toggle exactly like typed-model modes.
const codePreviewKind = computed(() => {
  // Check by MIME type first.
  const mime = effectiveMimeType.value;
  const kind = resolveKindFor(null, mime);
  if (kind?.codePreview) return kind;
  // Also check by file extension for files without a server-supplied
  // MIME type — .tex files often arrive as text/plain.
  const lower = props.document.path.toLowerCase();
  if (lower.endsWith('.tex') || lower.endsWith('.ltx') || lower.endsWith('.latex')) {
    const texKind = resolveKindFor(null, 'text/x-tex');
    if (texKind?.codePreview) return texKind;
  }
  if (lower.endsWith('.md') || lower.endsWith('.markdown')) {
    const mdKind = resolveKindFor(null, 'text/markdown');
    if (mdKind?.codePreview) return mdKind;
  }
  return undefined;
});

const showToggle = computed<boolean>(
  // A locked age document must not offer the raw-source editor — its
  // "source" is ciphertext, and editing it would corrupt the document
  // (the store's update guard refuses the writes anyway).
  () => (isViewMode.value && binding.value.id !== 'kind-registry:age')
    || codePreviewKind.value !== undefined,
);

// ─── View / Edit toggle ──────────────────────────────────────────
//
// For typed-model and kind-registry modes the user can flip between
// the rendered view (Mermaid diagram, Marpit slides, ListView,
// ChecklistView, …) and the raw source in a CodeEditor — mirrors the
// preview / raw tab pair in DocumentApp.vue. Persisted per browser
// tab in sessionStorage (same pattern as propertiesOpen/notesOpen) so
// a user who prefers 'edit' keeps it across doc switches.

const viewEditMode = useViewEditMode();

// In a view-capable mode, 'edit' falls back to the same CodeEditor
// the catch-all 'code' mode uses — same selection-tracking, same
// keyboard model.
const showRawEditor = computed<boolean>(
  () => isViewMode.value && viewEditMode.value === 'edit',
);

/**
 * True when the visible body is a {@link CodeEditor} rather than a
 * rendering — the three source-editing branches below.
 *
 * <p>Printing needs to know, because CodeMirror keeps only the lines
 * around the viewport in the DOM: printing what is on screen would
 * silently drop most of a long file, and nothing about the paper would
 * say so. The print layer therefore takes the full text from the model
 * instead — see the print-only `<pre>` in the template.
 */
const printsSource = computed<boolean>(
  () => (binding.value.mode === 'code'
      && !(codePreviewKind.value && viewEditMode.value === 'view'))
    || (isViewMode.value && (showRawEditor.value || parseResult.value.error != null)),
);

// ─── Run adapter (orthogonal capability) ─────────────────────────
//
// resolveRunAdapter is independent of the doc-type binding — a JS
// file might be 'code' mode (catch-all), a Python file might one day
// be a typed-model view, both can be runnable. The shell composes
// view + run UI.

const runAdapter = computed(() => resolveRunAdapter(props.document));
// shallowRef preserves the RunHandle's internal Ref<T> shape — the
// template + script access {@code .state.value} / {@code .logLines.value}
// directly, no deep-unwrap surprises.
const runHandle = shallowRef<RunHandle | null>(null);
const argsJson = ref('{}');
const argsError = ref<string | null>(null);
const runStarting = ref(false);

const runState = computed(() => runHandle.value?.state.value ?? 'idle');
const isRunning = computed(
  () => runStarting.value
    || runState.value === 'starting'
    || runState.value === 'running',
);

async function onRun(): Promise<void> {
  if (!runAdapter.value || !store.projectId) return;
  if (isRunning.value) return;
  // Parse args before starting so a typo doesn't kick off a no-op
  // execution. {} is the implicit default for an empty input.
  let parsedArgs: Record<string, unknown> = {};
  argsError.value = null;
  const raw = argsJson.value.trim();
  if (raw && raw !== '{}') {
    try {
      const v = JSON.parse(raw);
      if (v === null || typeof v !== 'object' || Array.isArray(v)) {
        throw new Error('args must be a JSON object');
      }
      parsedArgs = v as Record<string, unknown>;
    } catch (e) {
      argsError.value = e instanceof Error ? e.message : 'Invalid JSON';
      return;
    }
  }
  // Detach the previous handle to free its WS / poll listeners
  // before allocating a new one for the same tab.
  if (runHandle.value) {
    runHandle.value.detach();
    runHandle.value = null;
  }
  runStarting.value = true;
  try {
    // Backend's scripts/execute loads the document body server-side
    // via scriptId — if our local buffer has uncommitted edits the
    // 2s auto-save debounce wouldn't have flushed yet, so the run
    // would silently execute the previous version. Flush now to
    // guarantee server sees what the user just typed.
    if (props.document.dirty) {
      await store.saveTab(props.document.id);
    }
    const handle = await runAdapter.value.execute({
      doc: props.document,
      projectId: store.projectId,
      args: parsedArgs,
    });
    runHandle.value = handle;
  } catch (e) {
    argsError.value = e instanceof Error ? e.message : 'Run failed';
  } finally {
    runStarting.value = false;
  }
}

async function onCancel(): Promise<void> {
  if (!runHandle.value) return;
  await runHandle.value.cancel();
}

function onCloseLogPanel(): void {
  if (runHandle.value) {
    // Terminal-state handle: detach is fine. Mid-run: detach also
    // OK — we keep the backend execution running, just stop
    // listening. The user can navigate back via the next Run.
    runHandle.value.detach();
    runHandle.value = null;
  }
}

// Tab switch: drop the previous tab's handle so its WS listeners
// don't leak. The new tab starts with no handle until the user hits
// Run.
watch(
  () => props.document.id,
  () => {
    if (runHandle.value) {
      runHandle.value.detach();
      runHandle.value = null;
    }
    argsJson.value = '{}';
    argsError.value = null;
  },
);

// Final cleanup when the shell unmounts (Cortex closed).
onBeforeUnmount(() => {
  if (runHandle.value) {
    runHandle.value.detach();
    runHandle.value = null;
  }
});

// ─── Validate + Hactar (JS-only for V1) ─────────────────────────
//
// Gated on the *language*, not on the run adapter: validating and
// generating work for a frontend script just as well as for a
// server-side one, while Run needs the `@server` header tag. Python /
// Shell get their own (or none); the per-language gating keeps the
// toolbar from showing buttons whose endpoint would 404.
//
// Quick and deep validate are two toolbar buttons of their own — the
// modal that used to offer both behind one "Validate" button was a
// click that never carried a decision, and it covered the code its
// warnings point at. Output goes to the inline panel below the editor.

const validation = useScriptValidation(() => props.document);
const showSlart = ref(false);
/** Mode the script-generate dialog opens in. {@code 'CREATE'} blanks
 *  the editor context; {@code 'UPDATE'} includes the current body
 *  and (optionally) the prior run-failure reason from the run panel. */
const slartMode = ref<'CREATE' | 'UPDATE'>('CREATE');

const isJsLanguage = computed<boolean>(() => isJsDocument(props.document));

/** JS that declares {@code @server} — the brain may execute it, and
 *  Slart's SCRIPT_JS architect (which writes against the server-side
 *  `vance.*` API) is the right tool to rewrite it. A frontend script
 *  is neither. */
const isServerScript = computed<boolean>(
  () => isJsLanguage.value && hasServerTag(props.document.inlineText),
);

/** Heuristic: editor is "empty" when there is no content yet (new
 *  doc) or only whitespace. Drives which of the two architect
 *  buttons (Generate vs. Update) is shown. */
const editorHasContent = computed<boolean>(
  () => (props.document.inlineText ?? '').trim().length > 0,
);

function onSlartApply(code: string): void {
  emit('update', code);
}

function openSlart(mode: 'CREATE' | 'UPDATE'): void {
  slartMode.value = mode;
  showSlart.value = true;
}

function fmtResult(v: unknown): string {
  if (v === null || v === undefined) return '(no return value)';
  if (typeof v === 'string') return v;
  try {
    return JSON.stringify(v, null, 2);
  } catch {
    return String(v);
  }
}

function fmtDuration(ms: number | null): string {
  if (ms == null) return '';
  if (ms < 1000) return `${ms} ms`;
  return `${(ms / 1000).toFixed(2)} s`;
}

// ─── Generic run actions ─────────────────────────────────────────
//
// Runners can declare post-run actions (e.g. "Open PDF" for TeX)
// via RunHandle.actions. The shell renders them as buttons in the
// log panel without knowing about any specific runner.
</script>

<template>
  <div class="h-full flex flex-col min-h-0 min-w-0">
    <!-- Toolbar: path, View/Edit toggle, reload, download, properties. -->
    <div
      class="doc-bar"
    >
      <VIconButton
        icon="refresh"
        :label="document.dirty ? $t('cortex.shell.reloadDirty') : $t('cortex.shell.reload')"
        :disabled="reloading"
        @click="onReload"
      />
      <span
        v-if="document.color"
        class="size-2.5 rounded-full flex-shrink-0"
        :class="accentColorDotClass(document.color)"
        :aria-label="`color ${document.color}`"
      />
      <span class="doc-path hidden md:inline">{{ document.path }}</span>
      <VLockBadge :locked-for="document.lockedFor" />
      <VReviewBadge :review-state="document.reviewState" />
      <VSegment
        v-if="showToggle"
        v-model="viewEditMode"
        :aria-label="$t('cortex.shell.viewEditToggle')"
        :options="[
          {
            value: 'view',
            label: $t('cortex.shell.view'),
            icon: 'show',
            title: $t('cortex.shell.renderedView'),
          },
          { value: 'edit', label: $t('cortex.shell.edit'), icon: 'edit', title: $t('cortex.shell.rawSource') },
        ]"
      />
      <!-- Run controls — only when an adapter matches this doc. The
           args input stays inline; an empty / '{}' string is the
           implicit default so the user can just hit Run. Age documents
           never run: the backend reads the body server-side and would
           execute ciphertext. -->
      <template v-if="runAdapter && !document.age">
        <VButton
          v-if="!isRunning"
          variant="secondary"
          size="sm"
          icon="play"
          :title="$t('cortex.shell.runTitle', { label: runAdapter.label })"
          @click="onRun"
        >{{ runAdapter.label }}</VButton>
        <VButton
          v-else
          variant="secondary"
          size="sm"
          icon="stop"
          :title="$t('cortex.shell.cancelRun')"
          @click="onCancel"
        >{{ $t('cortex.shell.cancelRunLabel') }}</VButton>
        <input
          v-model="argsJson"
          type="text"
          spellcheck="false"
          class="doc-args"
          :class="{ 'doc-args-error': argsError }"
          :title="argsError ?? $t('cortex.shell.argsHint')"
          placeholder="{}"
        />
      </template>
      <!-- JS-only side actions. Validate runs quick (parse) + deep
           (LLM review) and applies to any JS. Slart writes server-side
           SCRIPT_JS, so Update only shows for a document that declares
           `@server`; Generate stays on an empty file — that is the
           bootstrap path, and the script it writes carries the tag.
           Hidden for age documents: the script pipeline reads the body
           server-side, which for them is ciphertext. -->
      <template v-if="isJsLanguage && !document.age">
        <VButton
          variant="secondary"
          size="sm"
          icon="check"
          :loading="validation.quickBusy.value"
          :title="$t('cortex.shell.quickValidate')"
          @click="validation.runQuick()"
        >{{ $t('cortex.shell.validate') }}</VButton>
        <VButton
          variant="secondary"
          size="sm"
          icon="search"
          :loading="validation.deepBusy.value"
          :title="$t('cortex.shell.deepReview')"
          @click="validation.runDeep()"
        >{{ $t('cortex.shell.deepReviewLabel') }}</VButton>
        <VButton
          v-if="!editorHasContent"
          variant="secondary"
          size="sm"
          icon="ai"
          :title="$t('cortex.shell.generateScript')"
          @click="openSlart('CREATE')"
        >{{ $t('cortex.shell.generate') }}</VButton>
        <VButton
          v-else-if="isServerScript"
          variant="secondary"
          size="sm"
          icon="ai"
          :title="$t('cortex.shell.updateScript')"
          @click="openSlart('UPDATE')"
        >{{ $t('cortex.shell.update') }}</VButton>
      </template>
      <VIconButton
        icon="download"
        :label="$t('cortex.shell.download', { name: document.name })"
        :disabled="downloading"
        @click="onDownload"
      />
      <VIconButton
        icon="properties"
        :label="propertiesOpen ? $t('cortex.shell.hideProperties') : $t('cortex.shell.showProperties')"
        :active="propertiesOpen"
        @click="propertiesOpen = !propertiesOpen"
      />
      <VIconButton
        icon="note"
        :label="notesOpen ? $t('cortex.shell.hideNotes') : $t('cortex.shell.showNotes')"
        :active="notesOpen"
        :badge="docNotes.notes.value.length"
        @click="notesOpen = !notesOpen"
      />
      <!-- Age tabs save manually (planning/archive/age-encryption.md §5.3) — every
           save re-encrypts, so this is the one explicit encrypt-and-save
           button; Ctrl+S / File→Save route to the same store call. -->
      <VButton
        v-if="document.age"
        variant="secondary"
        size="sm"
        icon="lock"
        :disabled="!document.dirty"
        :title="$t('cortex.age.saveTitle')"
        @click="onManualSave"
      >{{ $t('cortex.age.save') }}</VButton>
      <span
        v-if="document.dirty && binding.editLocation === 'client-memory'"
        class="doc-dirty"
        :title="$t('cortex.shell.unsaved')"
      />
      <span class="flex-1" />
      <span
        class="opacity-50 text-xs font-mono hidden lg:inline"
        :title="`binding=${binding.id} mode=${binding.mode} kind=${document.kind ?? 'null'} mime=${document.mimeType ?? 'null'}`"
      >
        [{{ binding.id }}]
        {{ binding.mode === 'code' ? effectiveMimeType : (document.mimeType ?? binding.mode) }}
      </span>
    </div>

    <!-- Collapsible Properties panel — sits between the header strip
         and the body. Toggle button in the header drives the visibility;
         the panel owns its own scroll so a long Archives list doesn't
         push the editor off-screen. -->
    <div
      v-if="propertiesOpen"
      class="shrink-0 max-h-[50%] overflow-y-auto"
    >
      <DocumentPropertiesPanel :document="document" />
    </div>

    <!-- Editor body + optional notes side-panel. The body branches below
         live in a flex-col on the LEFT; the notes panel slots in as a
         fixed-width column on the RIGHT when toggled. Keeps both side-by-side
         even when the Cortex right-panel (chat) is also present. -->
    <div class="flex-1 flex flex-row min-h-0 min-w-0">
      <div class="flex-1 flex flex-col min-h-0 min-w-0">

    <!-- Code mode: CodeEditor on the raw text. Documents with a
         codePreview Kind (Markdown, TeX) get a rendered Preview/Edit
         toggle on top — the component comes from the Kind Registry,
         not hardcoded here. -->
    <!-- `data-print-root` on each rendered body: Cmd+P puts the document
         on paper and leaves the shell, the tree and the chat panel out
         (see `style/print.css`). Every branch marks itself, so what
         prints is whatever the reader is looking at. -->
    <div
      v-if="binding.mode === 'code' && codePreviewKind && viewEditMode === 'view'"
      data-print-root
      class="flex-1 min-h-0 overflow-auto p-4"
    >
      <component
        :is="codePreviewKind.codePreview"
        :source="document.inlineText"
        :document-id="codePreviewKind.id === 'markdown' ? document.id : null"
      />
    </div>
    <div
      v-else-if="binding.mode === 'code'"
      class="flex-1 min-h-0 overflow-hidden cortex-code-host"
    >
      <CodeEditor
        :model-value="document.inlineText"
        :mime-type="effectiveMimeType"
        :note-lines="docNotes.linesWithNotes.value"
        :read-only="isReadOnly"
        :follow-up="followUpOptions"
        @update:model-value="(v: string) => emit('update', v)"
        @selection-changed="onSelectionChanged"
        @note-anchor-click="onNoteAnchorClick"
        @note-gutter-click="onNoteGutterClick"
      />
    </div>

    <!-- Image mode: ImageView, read-only. -->
    <div
      v-else-if="binding.mode === 'image'"
      data-print-root
      class="flex-1 min-h-0 overflow-auto bg-base-200/40 flex items-start justify-center p-4"
    >
      <ImageView mode="editor" :document="docDtoForView" />
    </div>

    <!-- Preview mode: binary docs that should NEVER hit the CodeEditor
         (PDF/DOCX/XLSX/archive/audio/video/…). DocumentPreview handles
         the renderable subset (PDF via the browser's native viewer, DOCX via mammoth, XLSX
         via SheetJS) and falls back to a "binary file" placeholder for
         the rest. The metadata strip at top gives the user a visible
         confirmation of which file is open and what we know about it
         even when no preview is available. -->
    <template v-else-if="binding.mode === 'preview'">
      <div class="px-4 py-2 bg-base-200/40 border-b border-base-300 text-xs flex flex-wrap gap-x-4 gap-y-1 shrink-0">
        <span class="opacity-60">{{ $t('cortex.shell.path') }}</span>
        <span class="font-mono">{{ document.path }}</span>
        <span class="opacity-60">{{ $t('cortex.shell.mime') }}</span>
        <span class="font-mono">{{ document.mimeType ?? '—' }}</span>
        <span class="opacity-60 italic">{{ $t('cortex.shell.readOnly') }}</span>
      </div>
      <div class="flex-1 min-h-0 overflow-auto p-4 bg-base-200/40">
        <DocumentPreview
          :document-id="document.id"
          :mime-type="document.mimeType ?? null"
        />
      </div>
    </template>

    <!-- typed-model + kind-registry share the same render contract. -->
    <template v-else-if="isViewMode">
      <!-- User flipped the View/Edit toggle to 'edit' — raw source on
           inlineText with the same CodeEditor the catch-all uses. -->
      <div
        v-if="showRawEditor"
        class="flex-1 min-h-0 overflow-hidden cortex-code-host"
      >
        <CodeEditor
          :model-value="document.inlineText"
          :mime-type="effectiveMimeType"
          :note-lines="docNotes.linesWithNotes.value"
          :follow-up="followUpOptions"
          @update:model-value="(v: string) => emit('update', v)"
          @selection-changed="onSelectionChanged"
          @note-anchor-click="onNoteAnchorClick"
          @note-gutter-click="onNoteGutterClick"
        />
      </div>
      <!-- Parse error fallback — show the raw text in a CodeEditor so
           the user can rescue a malformed body. -->
      <div
        v-else-if="parseResult.error"
        class="flex-1 min-h-0 flex flex-col overflow-hidden"
      >
        <div class="px-3 py-2 bg-error/10 text-error text-xs border-b border-error/30">
          Could not parse as {{ document.kind }} — falling back to raw editor.
          {{ parseResult.error }}
        </div>
        <div class="flex-1 min-h-0 overflow-hidden cortex-code-host">
          <CodeEditor
            :model-value="document.inlineText"
            :mime-type="effectiveMimeType"
            :note-lines="docNotes.linesWithNotes.value"
            :follow-up="followUpOptions"
            @update:model-value="(v: string) => emit('update', v)"
            @selection-changed="onSelectionChanged"
            @note-anchor-click="onNoteAnchorClick"
            @note-gutter-click="onNoteGutterClick"
          />
        </div>
      </div>
      <div v-else data-print-root class="flex-1 min-h-0 min-w-0 overflow-auto">
        <!-- Keyed by document: two documents of the same kind (kanban1 →
             kanban2) share this component type, so without the key Vue
             reuses the instance and views that load on mount keep showing
             the previous document's data under the new title. -->
        <component
          :is="activeView"
          :key="document.id"
          mode="editor"
          v-bind="viewBindings"
          @update:doc="onModelUpdate"
        />
      </div>
    </template>

    <!-- The source editor's print body. CodeMirror virtualises its
         viewport, so the editor on screen is not a printable copy of
         the file — this renders the full text from the model instead
         and claims the print root for it. Invisible on screen, and the
         `v-if` keeps it mutually exclusive with the rendered bodies
         above: never two print roots on one page. -->
    <pre
      v-if="printsSource"
      data-print-root
      class="print-only cortex-print-source"
    >{{ document.inlineText }}</pre>

    <!-- Run log panel — collapses the editor area when a run is
         active or just finished. Closes with the ✕ button; future
         runs reopen it. -->
    <div
      v-if="runHandle"
      class="flex-none border-t border-base-300 flex flex-col overflow-hidden"
      style="max-height: 45%; min-height: 8rem;"
    >
      <div class="flex items-center gap-2 px-3 py-1 bg-base-200 text-xs font-mono border-b border-base-300">
        <span
          class="px-1.5 py-0.5 rounded uppercase tracking-wide"
          :class="{
            'bg-info/15 text-info': runState === 'running' || runState === 'starting',
            'bg-success/15 text-success': runState === 'finished',
            'bg-error/15 text-error': runState === 'failed',
            'bg-base-300': runState === 'cancelled' || runState === 'idle',
          }"
        >{{ runState }}</span>
        <span v-if="runHandle.durationMs.value != null" class="opacity-70">
          {{ fmtDuration(runHandle.durationMs.value) }}
        </span>
        <span class="flex-1" />
        <VIconButton
          icon="close"
          size="sm"
          :label="$t('cortex.shell.closeLog')"
          @click="onCloseLogPanel"
        />
      </div>

      <div
        v-if="runHandle.error.value"
        class="px-3 py-1.5 bg-error/10 text-error text-xs font-mono whitespace-pre-wrap border-b border-error/30"
      >{{ runHandle.error.value }}</div>

      <div class="flex-1 min-h-0 overflow-y-auto font-mono text-xs p-2 leading-tight">
        <div
          v-for="(line, i) in runHandle.logLines.value"
          :key="i"
          class="whitespace-pre-wrap"
        >{{ line }}</div>
        <div v-if="runHandle.logLines.value.length === 0" class="opacity-50">
          {{ $t('cortex.shell.noLogOutput') }}
        </div>
      </div>

      <div
        v-if="runState === 'finished' && runHandle.result.value !== null"
        class="border-t border-base-300 px-3 py-1.5 bg-base-200/40 font-mono text-xs whitespace-pre-wrap max-h-32 overflow-y-auto"
      >
        <div class="opacity-60 mb-1">{{ $t('cortex.shell.result') }}</div>
        {{ fmtResult(runHandle.result.value) }}
      </div>
      <!-- Generic run actions (e.g. "Open PDF" for TeX) -->
      <div
        v-if="runHandle?.actions?.value.length"
        class="border-t border-base-300 px-3 py-1.5 bg-success/5 flex items-center gap-2 flex-wrap"
      >
        <button
          v-for="action in runHandle.actions.value"
          :key="action.id"
          type="button"
          class="text-xs px-2 py-0.5 rounded border border-success/40 bg-success/10 text-success hover:bg-success/20"
          @click="action.execute()"
        >
          {{ action.icon ? action.icon + ' ' : '' }}{{ action.label }}
        </button>
      </div>
    </div>

    <!-- Validate results — same shape as the run log panel, and open
         alongside it: a deep review of the script that just failed is
         exactly when both are wanted at once. -->
    <CortexValidatePanel
      v-if="validation.open.value"
      :document="document"
      :validation="validation"
    />

      </div>
      <DocumentNotesPanel
        v-if="notesOpen"
        :notes="docNotes.notes.value"
        :highlighted-note-id="highlightedNoteId"
        @add="onAddUnanchoredNote"
        @update="onUpdateNote"
        @delete="onDeleteNote"
        @jump-to-line="onJumpToLine"
        @reorder="onReorderNote"
      />
    </div>

    <CortexHactarDialog
      v-if="showSlart && store.projectId"
      :document="document"
      :project-id="store.projectId"
      :session-id="sessionId ?? null"
      :mode="slartMode"
      @close="showSlart = false"
      @apply="onSlartApply"
    />
  </div>
</template>

<style scoped>
/* corporate-design §6.2 — the document's own bar under the tabs. */
.doc-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  min-height: 40px;
  padding: 0 10px;
  border-bottom: 1px solid var(--v-separator);
  background: var(--v-surface);
  font-size: 13px;
}
.doc-path {
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-family: var(--v-font-mono);
  font-size: 12.5px;
  color: var(--v-label-secondary);
}
.doc-args {
  width: 8rem;
  height: 28px;
  padding: 0 8px;
  border: 1px solid var(--v-border);
  border-radius: var(--v-radius-control);
  background: var(--v-surface);
  font-family: var(--v-font-mono);
  font-size: 12px;
}
.doc-args-error { border-color: var(--v-danger); }
.doc-dirty { display: inline-block; width: 8px; height: 8px; border-radius: 4px; background: var(--v-label-tertiary); }
/* CodeEditor renders a <label class="v-field"> with an inner
 * .code-editor div that only carries a min-height — by default the
 * label/.code-editor pair is content-sized and grows past the
 * Cortex-bounded parent, so CodeMirror's internal scroller never
 * activates. Force the host chain into flex-fill so the editor
 * matches the bounded parent and CodeMirror handles its own scroll. */
.cortex-code-host {
  display: flex;
  flex-direction: column;
}
.cortex-code-host :deep(.v-field) {
  flex: 1 1 0;
  min-height: 0;
}
.cortex-code-host :deep(.code-editor) {
  flex: 1 1 0;
  min-height: 0;
}

/* The print-only source body. It carries the print root itself, so the
 * global `[data-print-root] pre` wrapping rule (a descendant selector)
 * does not reach it — the wrapping lives here instead. Without it a
 * long line runs off the sheet instead of breaking. */
.cortex-print-source {
  margin: 0;
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 10pt;
  line-height: 1.4;
  white-space: pre-wrap;
  word-break: break-word;
}
</style>
