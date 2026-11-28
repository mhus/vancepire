import type { Component } from 'vue';
import { defineAsyncComponent } from 'vue';
import { resolveKindFor, type KindEntry } from '@vance/kind-registry';

import ListView from '@/kindViews/ListView.vue';
import TreeView from '@/kindViews/TreeView.vue';
import RecordsView from '@/kindViews/RecordsView.vue';
import SheetView from '@/kindViews/SheetView.vue';
// Heavy views — lazy-load to keep the cortex bundle lean, mirroring
// the pattern in documents/DocumentApp.vue.
//
// Mindmap belongs here and sat in the static block above until now: at 602 KB
// (markmap-lib + markmap-view) it is by a wide margin the heaviest view in the
// tree, and it was preloaded on every /cortex open — the four that stayed
// static are 5–24 KB, where a round trip would cost more than it saves.
const MindmapView = defineAsyncComponent(
  () => import('@/kindViews/MindmapView.vue'),
);
const ChecklistView = defineAsyncComponent(
  () => import('@/kindViews/ChecklistView.vue'),
);
const ChartView = defineAsyncComponent(
  () => import('@/kindViews/ChartView.vue'),
);
const GraphView = defineAsyncComponent(
  () => import('@/kindViews/GraphView.vue'),
);
const MapView = defineAsyncComponent(
  () => import('@/kindViews/MapView.vue'),
);
const SlidesView = defineAsyncComponent(
  () => import('@/kindViews/SlidesView.vue'),
);
const DiagramView = defineAsyncComponent(
  () => import('@/kindViews/DiagramView.vue'),
);

// The four data codecs live in `@vance/shared` so surfaces outside this host
// can reach them too — a Brain addon's bundle cannot import from `vance-face`.
// The presentation codecs below stay here: a program has little reason to write
// a chart or a slide deck, and an embed already displays one.
import {
  isListMime,
  isRecordsMime,
  isSheetMime,
  isTreeMime,
  parseList,
  parseRecords,
  parseSheet,
  parseTree,
  readKindFromBody,
  serializeList,
  serializeRecords,
  serializeSheet,
  serializeTree,
} from '@vance/shared';
import {
  parseChecklist,
  serializeChecklist,
  isChecklistMime,
} from '@/kindViews/checklistCodec';
import {
  parseChart,
  serializeChart,
  isChartMime,
} from '@/kindViews/chartCodec';
import {
  parseGraph,
  serializeGraph,
  isGraphMime,
} from '@/kindViews/graphCodec';
import {
  parseMap,
  serializeMap,
  isMapMime,
} from '@/kindViews/mapCodec';
import {
  parseSlides,
  serializeSlides,
  isSlidesMime,
} from '@/kindViews/slidesCodec';
import {
  parseDiagram,
  serializeDiagram,
  isDiagramMime,
} from '@/kindViews/diagramCodec';

import type { CortexDocument } from './types';
import { isBinaryDoc } from './stores/cortexStore';

/**
 * Symmetric codec interface — type-erased at the registry boundary so
 * the heterogeneous list of bindings can sit in a single array. The
 * concrete view receives the parsed shape it expects; type-checking
 * happens at the per-binding wiring below.
 */
export interface DocCodec {
  parse(body: string, mimeType: string): unknown;
  serialize(doc: unknown, mimeType: string): string;
}

/**
 * Binding entry: which DocumentTabShell mode handles this document, and
 * how its edits should be persisted. The first entry whose {@link match}
 * returns true wins; the catch-all {@code code} entry must stay last.
 *
 * Modes:
 *  - {@code 'code'} — CodeEditor with text-selection mirroring
 *  - {@code 'image'} — ImageView, read-only
 *  - {@code 'typed-model'} — domain view (Checklist/List/Tree/...) that
 *    consumes a codec-parsed model via {@code :doc} and emits
 *    {@code @update:doc}; the shell parses on render and serializes on
 *    update.
 *  - {@code 'kind-registry'} — view + codec resolved from
 *    {@code @vance/kind-registry} (host built-ins + addon contributions
 *    like Calendar). The shell delegates parse/serialize to the
 *    KindEntry; read-only when {@code serialize} is absent.
 */
export type BindingMode =
  | 'code'
  | 'image'
  | 'preview'
  | 'typed-model'
  | 'kind-registry';

export interface DocTypeBinding {
  /** Unique identifier — used for debug logs and future addon dispatch. */
  id: string;
  /** Body-render strategy. */
  mode: BindingMode;
  /**
   * Where edits go.
   *  - {@code 'client-memory'} — DocumentTabShell emits {@code update}
   *    with the new text; cortexStore writes it on save.
   *  - {@code 'server-side'} — read-only (image, view-only kind entries).
   */
  editLocation: 'client-memory' | 'server-side';
  /** Required for {@code typed-model}: the Vue component to mount. */
  view?: Component;
  /** Required for {@code typed-model}: parse/serialize against inlineText. */
  codec?: DocCodec;
  /** Required for {@code kind-registry}: the resolved entry. */
  kindEntry?: KindEntry;
}

const IMAGE_EXTS = [
  '.png',
  '.jpg',
  '.jpeg',
  '.gif',
  '.webp',
  '.svg',
  '.bmp',
  '.ico',
];

/**
 * Matches a document whose declared {@code kind} equals one of the
 * given values AND whose mime-type the codec accepts. The kind check is
 * what distinguishes a {@code kind: list} document from a generic
 * markdown file with the same mime-type.
 */
function kindAndMime(
  kinds: string[],
  mimeCheck: (m: string | null | undefined) => boolean,
): (doc: CortexDocument) => boolean {
  const lc = kinds.map((k) => k.toLowerCase());
  return (doc) => {
    const k = (doc.kind ?? '').toLowerCase();
    if (!lc.includes(k)) return false;
    return mimeCheck(doc.mimeType);
  };
}

const listCodec: DocCodec = {
  parse: (body, mime) => parseList(body, mime),
  serialize: (doc, mime) =>
    serializeList(doc as Parameters<typeof serializeList>[0], mime),
};
const checklistCodec: DocCodec = {
  parse: (body, mime) => parseChecklist(body, mime),
  serialize: (doc, mime) =>
    serializeChecklist(doc as Parameters<typeof serializeChecklist>[0], mime),
};
const treeCodec: DocCodec = {
  parse: (body, mime) => parseTree(body, mime),
  serialize: (doc, mime) =>
    serializeTree(doc as Parameters<typeof serializeTree>[0], mime),
};
const recordsCodec: DocCodec = {
  parse: (body, mime) => parseRecords(body, mime),
  serialize: (doc, mime) =>
    serializeRecords(doc as Parameters<typeof serializeRecords>[0], mime),
};
const chartCodec: DocCodec = {
  parse: (body, mime) => parseChart(body, mime),
  serialize: (doc, mime) =>
    serializeChart(doc as Parameters<typeof serializeChart>[0], mime),
};
const sheetCodec: DocCodec = {
  parse: (body, mime) => parseSheet(body, mime),
  serialize: (doc, mime) =>
    serializeSheet(doc as Parameters<typeof serializeSheet>[0], mime),
};
const graphCodec: DocCodec = {
  parse: (body, mime) => parseGraph(body, mime),
  serialize: (doc, mime) =>
    serializeGraph(doc as Parameters<typeof serializeGraph>[0], mime),
};
const mapCodec: DocCodec = {
  parse: (body, mime) => parseMap(body, mime),
  serialize: (doc, mime) =>
    serializeMap(doc as Parameters<typeof serializeMap>[0], mime),
};
const slidesCodec: DocCodec = {
  parse: (body, mime) => parseSlides(body, mime),
  serialize: (doc, mime) =>
    serializeSlides(doc as Parameters<typeof serializeSlides>[0], mime),
};
const diagramCodec: DocCodec = {
  parse: (body, mime) => parseDiagram(body, mime),
  serialize: (doc, mime) =>
    serializeDiagram(doc as Parameters<typeof serializeDiagram>[0], mime),
};

/**
 * Hand-rolled bindings for kinds that DocumentApp still dispatches via
 * hard-coded {@code if/else} (not via the Kind Registry). When those
 * kinds migrate to the registry, the corresponding entry here goes
 * away. Order matters — first match wins; the {@code code} catch-all
 * must stay last.
 */
interface HandRolledBinding {
  id: string;
  match: (doc: CortexDocument) => boolean;
  mode: Exclude<BindingMode, 'kind-registry'>;
  editLocation: 'client-memory' | 'server-side';
  view?: Component;
  codec?: DocCodec;
}

const handRolled: HandRolledBinding[] = [
  // ── Editable typed-model views ───────────────────────────────────
  {
    id: 'tree',
    match: kindAndMime(['tree'], isTreeMime),
    mode: 'typed-model',
    editLocation: 'client-memory',
    view: TreeView,
    codec: treeCodec,
  },
  {
    id: 'list',
    match: kindAndMime(['list'], isListMime),
    mode: 'typed-model',
    editLocation: 'client-memory',
    view: ListView,
    codec: listCodec,
  },
  {
    id: 'checklist',
    match: kindAndMime(['checklist'], isChecklistMime),
    mode: 'typed-model',
    editLocation: 'client-memory',
    view: ChecklistView,
    codec: checklistCodec,
  },
  {
    id: 'records',
    match: kindAndMime(['records'], isRecordsMime),
    mode: 'typed-model',
    editLocation: 'client-memory',
    view: RecordsView,
    codec: recordsCodec,
  },
  {
    id: 'chart',
    match: kindAndMime(['chart'], isChartMime),
    mode: 'typed-model',
    editLocation: 'client-memory',
    view: ChartView,
    codec: chartCodec,
  },
  {
    id: 'sheet',
    match: kindAndMime(['sheet'], isSheetMime),
    mode: 'typed-model',
    editLocation: 'client-memory',
    view: SheetView,
    codec: sheetCodec,
  },
  {
    id: 'graph',
    match: kindAndMime(['graph'], isGraphMime),
    mode: 'typed-model',
    editLocation: 'client-memory',
    view: GraphView,
    codec: graphCodec,
  },
  // Map: read-only Leaflet renderer in v1 — interactive editing
  // (drag-pin, polygon-draw) is a later layer. The doc is still
  // editable via the Raw code tab.
  {
    id: 'map',
    match: kindAndMime(['map'], isMapMime),
    mode: 'typed-model',
    editLocation: 'server-side',
    view: MapView,
    codec: mapCodec,
  },
  // ── Render-only views (no @update:doc emit in the source view) ──
  // Mindmap shares TreeDocument with TreeView; the MindmapView
  // markmap-renders read-only. Source-edit happens via TreeView for
  // kind: tree — for kind: mindmap we show the markmap.
  {
    id: 'mindmap',
    match: kindAndMime(['mindmap'], isTreeMime),
    mode: 'typed-model',
    editLocation: 'server-side',
    view: MindmapView,
    codec: treeCodec,
  },
  {
    id: 'slides',
    match: kindAndMime(['slides'], isSlidesMime),
    mode: 'typed-model',
    editLocation: 'server-side',
    view: SlidesView,
    codec: slidesCodec,
  },
  {
    id: 'diagram',
    match: kindAndMime(['diagram'], isDiagramMime),
    mode: 'typed-model',
    editLocation: 'server-side',
    view: DiagramView,
    codec: diagramCodec,
  },
  // ── Image: mime-type or extension; read-only. ──
  {
    id: 'image',
    match: (doc) => {
      const m = (doc.mimeType ?? '').toLowerCase();
      if (m.startsWith('image/')) return true;
      const p = doc.path.toLowerCase();
      return IMAGE_EXTS.some((ext) => p.endsWith(ext));
    },
    mode: 'image',
    editLocation: 'server-side',
  },
  // ── Preview: every non-image binary (PDF, DOCX, XLSX, archive,
  //    audio/video, …). Mounts DocumentPreview, read-only — the
  //    catch-all CodeEditor below would otherwise render an empty
  //    body (binary mimes never load inlineText) that a save would
  //    push back as 0 bytes, destroying the file.
  {
    id: 'preview',
    match: (doc) => isBinaryDoc(doc),
    mode: 'preview',
    editLocation: 'server-side',
  },
  // ── Catch-all: CodeEditor on the raw inlineText. Must stay last. ──
  {
    id: 'code',
    match: () => true,
    mode: 'code',
    editLocation: 'client-memory',
  },
];

/**
 * Resolve which binding renders the given document.
 *
 * Lookup order:
 *  1. {@code kind: application} (the {@code _app.yaml} manifest of an
 *     app folder) — dispatch by the manifest's {@code app:} discriminator
 *     to the addon-registered {@code application:<type>} entry. Falls
 *     through to the catch-all CodeEditor when the addon bundle isn't
 *     loaded or the discriminator is missing.
 *  2. {@code @vance/kind-registry} — addon-contributed Kinds (e.g.
 *     Calendar) and any host built-ins that have migrated to the
 *     registry.
 *  3. Hand-rolled bindings — for the kinds DocumentApp still dispatches
 *     via hard-coded {@code if/else}.
 *  4. Catch-all CodeEditor on the raw inlineText.
 */
/**
 * The kind to dispatch on: the row's own, or — when it has none — the one
 * the body declares in its `$meta` / front matter.
 *
 * <p>Needed for **mounted** documents. Their row is built from a `stat`,
 * which fetches no bytes, so `kind` is null until something reads the body;
 * the server learns it from the stream it serves (see
 * `DocumentService.learnKindWhileStreaming`), but Cortex asks for the
 * metadata *before* the content, so on the first open the DTO it holds is
 * still the one from before that read. Sniffing the body we already have
 * closes that gap without a second round trip — and it is the same
 * projection the server persists, not a competing rule.
 */
function effectiveKind(doc: CortexDocument): string | null | undefined {
  if (doc.kind) return doc.kind;
  return readKindFromBody(doc.inlineText, doc.mimeType) ?? doc.kind;
}

export function resolveBinding(input: CortexDocument): DocTypeBinding {
  const sniffed = effectiveKind(input);
  const doc = sniffed === input.kind ? input : { ...input, kind: sniffed };
  const kindEntry = resolveKindFor(doc.kind, doc.mimeType);
  // Only dispatch to kind-registry mode when the entry has a full
  // view + codec. Entries with only codePreview (Markdown, TeX) stay
  // in the catch-all 'code' binding — the shell checks codePreview
  // separately for the View/Edit toggle.
  if (kindEntry?.view) {
    return {
      id: `kind-registry:${kindEntry.id}`,
      mode: 'kind-registry',
      editLocation: kindEntry.serialize ? 'client-memory' : 'server-side',
      kindEntry,
    };
  }
  for (const entry of handRolled) {
    if (entry.match(doc)) {
      return {
        id: entry.id,
        mode: entry.mode,
        editLocation: entry.editLocation,
        view: entry.view,
        codec: entry.codec,
      };
    }
  }
  // The last hand-rolled entry is the catch-all; defensive return in
  // case the array is empty.
  const fallback = handRolled[handRolled.length - 1];
  return {
    id: fallback.id,
    mode: fallback.mode,
    editLocation: fallback.editLocation,
    view: fallback.view,
    codec: fallback.codec,
  };
}
