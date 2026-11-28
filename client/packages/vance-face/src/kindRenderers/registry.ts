/**
 * Kind-Renderer-Registry — Compile-Time-Map kind → renderer pair
 * (inline/embedded). Extension: add a View component + an entry
 * here + `mvn install`. No plugin system, no runtime discovery.
 *
 * Spec: specification/public/inline-and-embedded-content.md §4 / §11.4.
 */
import { defineAsyncComponent, type Component } from 'vue';

export type RenderChannel = 'inline' | 'embedded';

export interface KindRenderer {
  /** Render the kind from inline fence-body content. */
  inline?: Component;
  /** Render the kind from a loaded Document (embedded channel). */
  embedded?: Component;
  /** Display label for header / fallback cards. */
  label: string;
  /** Icon (emoji or short text) for the box header. */
  icon: string;
}

// Async-loaded views keep the initial bundle small. Each view module
// is fetched on first encounter (chat-stream with a mindmap, an
// embedded PDF, etc.).
const MindmapView = defineAsyncComponent(() => import('@/kindViews/MindmapView.vue'));
const DiagramView = defineAsyncComponent(() => import('@/kindViews/DiagramView.vue'));
const ListView    = defineAsyncComponent(() => import('@/kindViews/ListView.vue'));
const ChecklistView = defineAsyncComponent(() => import('@/kindViews/ChecklistView.vue'));
const TreeView    = defineAsyncComponent(() => import('@/kindViews/TreeView.vue'));
const RecordsView = defineAsyncComponent(() => import('@/kindViews/RecordsView.vue'));
const GraphView   = defineAsyncComponent(() => import('@/kindViews/GraphView.vue'));
const ChartView   = defineAsyncComponent(() => import('@/kindViews/ChartView.vue'));
const MapView     = defineAsyncComponent(() => import('@/kindViews/MapView.vue'));
const SheetSummaryView = defineAsyncComponent(() => import('@/kindViews/SheetSummaryView.vue'));
const SlidesView  = defineAsyncComponent(() => import('@/kindViews/SlidesView.vue'));
const ImageView   = defineAsyncComponent(() => import('@/kindViews/ImageView.vue'));
const PdfView     = defineAsyncComponent(() => import('@/kindViews/PdfView.vue'));
const DocxView    = defineAsyncComponent(() => import('@/kindViews/DocxView.vue'));
const XlsxView    = defineAsyncComponent(() => import('@/kindViews/XlsxView.vue'));
const AudioView   = defineAsyncComponent(() => import('@/kindViews/AudioView.vue'));
const VideoView   = defineAsyncComponent(() => import('@/kindViews/VideoView.vue'));
const YouTubeView = defineAsyncComponent(() => import('@/kindViews/YouTubeView.vue'));
const FormulaView  = defineAsyncComponent(() => import('@/kindViews/FormulaView.vue'));
const QrCodeView  = defineAsyncComponent(() => import('@/kindViews/QrCodeView.vue'));
const QuestionsView = defineAsyncComponent(() => import('@/kindViews/QuestionsView.vue'));

/**
 * Registry of Vance-specific rich-content renderers. ONLY Vance kinds
 * land here — code-language fences ({@code ```java}, {@code ```json},
 * {@code ```yaml}, …) intentionally fall back to standard Markdown
 * {@code <pre><code class="language-…">} rendering via marked. A
 * canvas-style code-editor for inline code-snippets is more visual
 * noise than value in chat, and amplifies misbehaving LLM outputs
 * that wrap whole action JSON in {@code ```json} fences.
 *
 * Spec: specification/public/inline-and-embedded-content.md §4 + §8.
 */
export const kindRegistry: Record<string, KindRenderer> = {
  // Vance structured kinds — share their full View across the three
  // modes (editor / inline / embedded) via the `mode` prop.
  mindmap: { inline: MindmapView, embedded: MindmapView, label: 'Mindmap', icon: '🧠' },
  tree:    { inline: TreeView,    embedded: TreeView,    label: 'Tree',    icon: '🌳' },
  list:    { inline: ListView,    embedded: ListView,    label: 'List',    icon: '•'  },
  items:   { inline: ListView,    embedded: ListView,    label: 'Items',   icon: '•'  },
  checklist: { inline: ChecklistView, embedded: ChecklistView, label: 'Checklist', icon: '☑' },
  records: { inline: RecordsView, embedded: RecordsView, label: 'Records', icon: '▤'  },
  graph:   { inline: GraphView,   embedded: GraphView,   label: 'Graph',   icon: '🕸' },
  chart:   { inline: ChartView,   embedded: ChartView,   label: 'Chart',   icon: '📊' },
  map:     { inline: MapView,     embedded: MapView,     label: 'Map',     icon: '🗺' },
  // Mermaid / Gantt / sequence / pie / … — DiagramView parses the
  // fenced mermaid block (or full markdown document with one) and
  // renders via the bundled mermaid runtime. Embedded mode reads the
  // body from doc.inlineText (populated by documentRefStore).
  diagram: { inline: DiagramView, embedded: DiagramView, label: 'Diagram', icon: '📈' },

  // Slides are embedded-only by design (spec inline-and-embedded-content
  // §8 + doc-kind-slides §1): presentation artefacts belong in the
  // document store, not inline in a chat stream.
  slides: { embedded: SlidesView, label: 'Slides', icon: '📽️' },

  // Binary kinds — embedded only (no inline fence form). Spec §8.
  image: { embedded: ImageView, label: 'Image', icon: '🖼' },
  svg:   { embedded: ImageView, label: 'SVG',   icon: '🖼' },
  pdf:   { embedded: PdfView,   label: 'PDF',   icon: '📄' },
  // Office formats: client-side read-only preview via mammoth.js
  // (DOCX) and SheetJS (XLSX). Editing lives in a future layer
  // backed by tenant-configured ONLYOFFICE/Collabora — see
  // planning/web-office-suite.md.
  docx:  { embedded: DocxView,  label: 'Word',  icon: '📝' },
  xlsx:  { embedded: XlsxView,  label: 'Excel', icon: '📊' },
  audio: { embedded: AudioView, label: 'Audio', icon: '🔊' },
  video: { embedded: VideoView, label: 'Video', icon: '🎬' },

  // External-source embeds — inline-only (no Document load).
  // The fence body carries the URL or video ID.
  youtube: { inline: YouTubeView, label: 'YouTube', icon: '▶' },

  // Math / chemistry formulas — KaTeX + mhchem. Body is raw LaTeX
  // (display mode by default; `mixed=true` for delimiter parsing).
  formula: { inline: FormulaView, embedded: FormulaView, label: 'Formula', icon: 'ƒ' },

  // QR Code — payload (usually a URL) drawn as a scannable symbol.
  // Stored documents render from their body; the inline fence body
  // IS the payload (options via fence params).
  qrcode: { inline: QrCodeView, embedded: QrCodeView, label: 'QR Code', icon: '🔳' },

  // Questions — several questions to the user at once. Inline in a chat it
  // is a wizard that sends structured answers (doc-kind-questions.md);
  // embedded / editor show the questions read-only.
  questions: { inline: QuestionsView, embedded: QuestionsView, label: 'Questions', icon: '❓' },

  // Sheet: embedded-only data card (read-only mini-grid) with a
  // "Bearbeiten" dialog that opens the full SheetView editor — mirrors
  // the finance-tree summary pattern. Authoring lives in the Cortex
  // kind editor.
  sheet: { embedded: SheetSummaryView, label: 'Sheet', icon: '▦' },
};

/**
 * Fence-language aliases — dialect / tool names that route to an
 * existing kind's renderer instead of falling back to a plain code
 * block. Keys are lowercase; values must be real {@link kindRegistry}
 * entries (one hop, no alias-to-alias chains).
 *
 * `mermaid` → `diagram`: the Vance kind fence is named after the kind
 * (`diagram`, not the tool — the bistromath spec pins that naming rule),
 * but every LLM's training data says ```mermaid, and GitHub / GitLab /
 * Obsidian / Notion all render that fence natively (the very industry
 * alignment the diagram spec cites as its rationale). Aliasing on the
 * renderer side makes the fallback fail-safe: a model that ignores the
 * how_do_i hard-rule and emits a ```mermaid fence still gets a rendered
 * diagram instead of plain text. Authoring guidance stays `diagram`.
 */
const kindAliases: Record<string, string> = {
  mermaid: 'diagram',
};

/** Resolve aliases to their canonical kind. Unknown kinds pass through. */
function canonicalKind(kind: string): string {
  return kindAliases[kind] ?? kind;
}

/**
 * Look up a renderer for the given kind + channel combination. Returns
 * `null` when no entry exists or the entry does not provide an adapter
 * for this channel (e.g. `pdf` has no `inline`).
 */
export function resolveRenderer(
  kind: string | undefined | null,
  channel: RenderChannel,
): KindRenderer | null {
  if (!kind) return null;
  const entry = kindRegistry[canonicalKind(kind.toLowerCase())];
  if (!entry) return null;
  if (channel === 'inline' && !entry.inline) return null;
  if (channel === 'embedded' && !entry.embedded) return null;
  return entry;
}

/** True when *any* renderer exists for the kind (either channel). */
export function hasRenderer(kind: string | undefined | null): boolean {
  if (!kind) return false;
  return canonicalKind(kind.toLowerCase()) in kindRegistry;
}

/** Display label for an unknown kind — used by fallback cards. */
export function kindLabel(kind: string | undefined | null): string {
  if (!kind) return 'Document';
  const entry = kindRegistry[canonicalKind(kind.toLowerCase())];
  return entry?.label ?? kind;
}

/** Display icon for an unknown kind — used by fallback cards. */
export function kindIcon(kind: string | undefined | null): string {
  if (!kind) return '📄';
  const entry = kindRegistry[canonicalKind(kind.toLowerCase())];
  return entry?.icon ?? '📄';
}
