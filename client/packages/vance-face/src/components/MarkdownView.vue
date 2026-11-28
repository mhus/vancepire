<script lang="ts">
/**
 * Markdown renderer with Vance-specific rich-content dispatch.
 *
 * - Standard Markdown via {@code marked} + the shared sanitiser
 *   ({@code sanitizeHtml.ts}), block + inline.
 * - Code blocks with a kind tag → {@link InlineKindBox} (canvas
 *   rendering by registry).
 * - Markdown links / images with {@code vance:} URI → {@link
 *   EmbeddedKindBox} (Document resolved via store).
 *
 * Uses a render function rather than a template because the
 * walked block stream is a heterogeneous array of VNodes
 * (component instances + sanitized-HTML chunks), which Vue templates
 * can't iterate over via `<component :is="vnode">` directly.
 *
 * Spec: specification/public/inline-and-embedded-content.md §11.7.
 */
import { computed, defineComponent, h, inject, ref, type PropType, type VNode } from 'vue';
import { marked, type Tokens } from 'marked';
import { sanitizeHtml as sanitize } from './sanitizeHtml';
import { navigateTo } from '@/platform/navigate';
import InlineKindBox from './InlineKindBox.vue';
import EmbeddedKindBox from './EmbeddedKindBox.vue';
import { hasRenderer } from '@/kindRenderers/registry';
import { parseFenceLang } from '@/kindRenderers/parseFenceLang';
import {
  isVanceUri,
  parseVanceUri,
  referrerDirOf,
  type EmbedRef,
} from '@/kindRenderers/parseVanceUri';
// KaTeX is NOT imported statically. This component sits in the shared
// `components` barrel, which every entry preloads — a static import put a
// 252 KB LaTeX engine on pages that can never render a formula. It is
// fetched the first time a math token is actually seen,
// and the `katexEpoch` bump below re-renders that same node with the real
// output once the engine is in. The stylesheet rides along with the chunk.
type KatexApi = typeof import('katex').default;
let katex: KatexApi | null = null;
let katexPending: Promise<unknown> | null = null;
/** Bumped once — and only once — when the engine becomes available. */
const katexEpoch = ref(0);

function loadKatex(): void {
  if (katex || katexPending) return;
  katexPending = Promise.all([import('katex'), import('katex/dist/katex.min.css')])
    .then(([mod]) => {
      katex = mod.default;
      katexEpoch.value += 1;
    })
    .catch(() => {
      // Engine unreachable — every formula stays as its own source text,
      // which is readable. Not retried: a second failure renders the same.
    });
}

const HTML_ESCAPES: Record<string, string> = {
  '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;',
};

function escapeHtml(s: string): string {
  return s.replace(/[&<>"']/g, (c) => HTML_ESCAPES[c]);
}

/**
 * Kinds that get an EmbeddedKindBox preview card appended underneath
 * a paragraph when they appear as an inline {@code vance:}-link mixed
 * with other text. Identical to the {@code MEDIA_KIND_HINTS} set in
 * {@link EmbeddedKindBox} — duplicated locally to avoid an import
 * cycle and because the two sets serve subtly different jobs: this
 * one decides *whether* to render a preview at all (mixed-paragraph
 * routing), the other decides whether the hint outranks the loaded
 * doc.kind during render.
 */
const PREVIEW_MEDIA_KINDS = new Set(['image', 'svg', 'audio', 'video', 'pdf']);
import { useDocumentRefStore } from '@/kindViews/documentRefStore';
import { getOpenDocumentsInNewTab } from '@/platform/webUiSession';
import { VANCE_LINK_HANDLER_KEY } from './vanceLinkHandler';
import { useDocumentReferrer } from './documentReferrer';

// Re-export the host-interception contract from its dedicated module so
// existing import paths (`from '@/components/MarkdownView.vue'` and the
// `@/components` barrel) keep working — the symbol itself lives in
// {@link ./vanceLinkHandler} to dodge the circular import with
// {@link EmbeddedKindBox}.
export {
  VANCE_LINK_HANDLER_KEY,
  type VanceLinkHandler,
  type VanceLinkInterception,
} from './vanceLinkHandler';

marked.setOptions({
  gfm: true,
  breaks: true,
});

/**
 * Match a YAML-style frontmatter block at the very start of a document
 * (Jekyll / Obsidian / Vance chat-export convention). Without this,
 * {@code marked} would parse the closing {@code ---} as a setext-h2
 * underline, blowing up the last frontmatter line into a giant heading
 * — exactly the regression the chat-export feature surfaced. The
 * leading {@code ^---\n} is anchored so block-level {@code ---}
 * horizontal rules in the middle of a document keep their meaning.
 */
const FRONTMATTER_RE = /^---\r?\n([\s\S]*?)\r?\n---\r?\n?/;

interface FrontmatterEntry {
  key: string;
  value: string;
}

interface FrontmatterParseResult {
  entries: FrontmatterEntry[];
  body: string;
}

function unquoteYamlScalar(raw: string): string {
  const v = raw.trim();
  if (v.length >= 2) {
    if (v.startsWith('"') && v.endsWith('"')) {
      return v.slice(1, -1).replace(/\\\\/g, '\\').replace(/\\"/g, '"');
    }
    if (v.startsWith("'") && v.endsWith("'")) {
      return v.slice(1, -1).replace(/''/g, "'");
    }
  }
  return v;
}

/**
 * Pull a leading YAML frontmatter block out of the source. Returns the
 * entries (preserved in declaration order) and the body with the block
 * stripped. The parser is intentionally minimal — we render
 * frontmatter as a flat key/value chip strip, not a full structured
 * panel; nested YAML, lists, anchors and block scalars fall back to
 * raw lines.
 */
function extractFrontmatter(source: string): FrontmatterParseResult {
  const match = source.match(FRONTMATTER_RE);
  if (!match) return { entries: [], body: source };
  const inner = match[1];
  const entries: FrontmatterEntry[] = [];
  for (const line of inner.split(/\r?\n/)) {
    const trimmed = line.trim();
    if (!trimmed || trimmed.startsWith('#')) continue;
    const idx = trimmed.indexOf(':');
    if (idx <= 0) {
      // Lines that don't look like `key: value` are surfaced verbatim
      // so the user at least sees the original content rather than a
      // silently dropped row.
      entries.push({ key: '', value: trimmed });
      continue;
    }
    const key = trimmed.slice(0, idx).trim();
    const value = unquoteYamlScalar(trimmed.slice(idx + 1));
    entries.push({ key, value });
  }
  return { entries, body: source.slice(match[0].length) };
}

function renderFrontmatterVNode(entries: readonly FrontmatterEntry[]): VNode | null {
  if (entries.length === 0) return null;
  return h(
    'div',
    { class: 'markdown-view__frontmatter', role: 'note' },
    entries.map((entry) =>
      h('div', { class: 'markdown-view__fm-row' }, [
        entry.key
          ? h('span', { class: 'markdown-view__fm-key' }, `${entry.key}:`)
          : null,
        h('span', { class: 'markdown-view__fm-val' }, entry.value),
      ]),
    ),
  );
}

/**
 * Markdown links inside Vance content never address the Face UI itself
 * — a relative href like `documents/coding-modelle-vergleich.md` is
 * always meant as a Vance Document reference. Rewrite such hrefs to
 * the `vance:` scheme so they flow through the same EmbeddedKindBox /
 * click-delegation path as an explicit `vance:/...` URI would.
 *
 * <b>The scheme is all this adds.</b> A rootless href stays rootless
 * (`foo.md` → `vance:foo.md`) so it keeps meaning "next to this
 * document", and `..` survives for the resolver to collapse; a rooted
 * one stays rooted (`/foo.md` → `vance:/foo.md`). Anchoring everything
 * at the project root here — as this did — silently retargeted every
 * relative link written inside a document in a subfolder.
 *
 * Pass through:
 * - anything with an explicit scheme (http, https, mailto, tel, vance, …)
 * - fragment-only links (#section)
 * - protocol-relative URLs (//example.com/…)
 */
function rewriteHrefIfRelative(href: string | undefined | null): string {
  if (!href) return href ?? '';
  const trimmed = href.trim();
  if (!trimmed) return href;
  if (/^[a-z][a-z0-9+.-]*:/i.test(trimmed)) return href;
  if (trimmed.startsWith('#') || trimmed.startsWith('//')) return href;
  return `vance:${trimmed.replace(/^(\.\/)+/, '')}`;
}

// Force external http(s) links to open in a new tab. `vance:` URIs are
// handled by the click delegation below (preventDefault + manual nav),
// so target/rel on them would be inert anyway — we skip the attribute
// to keep the markup tidy. Internal protocol-relative or relative URLs
// (rare in chat) stay same-tab so deep-link UX inside the app survives.
marked.use({
  renderer: {
    link({ href, title, tokens }) {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const text = (this as any).parser.parseInline(tokens);
      const resolvedHref = rewriteHrefIfRelative(href);
      const isExternal = /^https?:\/\//i.test(resolvedHref);
      const titleAttr = title ? ` title="${title.replace(/"/g, '&quot;')}"` : '';
      const targetAttr = isExternal ? ' target="_blank" rel="noopener noreferrer"' : '';
      return `<a href="${resolvedHref}"${titleAttr}${targetAttr}>${text}</a>`;
    },
  },
});

/**
 * KaTeX math rendering for Markdown.
 *
 * Registers two custom marked token types that intercept the four
 * standard LaTeX math delimiters and render them through KaTeX:
 *
 *   - {@code $$...$$} and {@code \[...\]} → display math (block-level)
 *   - {@code $...$}     and {@code \(...\)} → inline math
 *
 * The {@code \(...\)} / {@code \[...\]} forms are the canonical LaTeX
 * escape sequences and the primary target — LLM chat output
 * predominantly uses these. The {@code $...$} form is supported as a
 * secondary delimiter; escaped dollar signs ({@code \$}) are safe
 * because marked's built-in escape tokeniser runs before extension
 * tokenisers and consumes {@code \$} as a literal before the math
 * matcher ever sees it.
 *
 * {@code throwOnError: false} makes malformed formulas degrade to a
 * red error span instead of crashing the entire Markdown render.
 */
interface MathToken extends Tokens.Generic {
  text: string;
  displayMode: boolean;
}

function renderKatex(token: MathToken): string {
  if (!katex) {
    loadKatex();
    // First sight of math on this page: show the formula's own source rather
    // than a spinner or a gap. It is what the author wrote, it is readable,
    // and it is replaced a tick later when the epoch bump re-renders.
    return `<span class="katex-pending">${escapeHtml(token.text)}</span>`;
  }
  try {
    return katex.renderToString(token.text, {
      displayMode: token.displayMode,
      throwOnError: false,
      strict: 'ignore',
    });
  } catch {
    return token.text;
  }
}

marked.use({
  extensions: [
    {
      name: 'mathBlock',
      level: 'block',
      // Without a `start`, marked only offers this tokenizer the beginning of
      // a block and lets the paragraph tokenizer swallow everything else — so
      // display math that does not begin its own block was never recognised.
      start(src: string): number | undefined {
        return src.match(/\$\$|\\\[/)?.index;
      },
      tokenizer(src: string): MathToken | undefined {
        // $$...$$ (display)
        const m = src.match(/^\$\$([\s\S]+?)\$\$(?:\n|$)/);
        if (m) return { type: 'mathBlock', raw: m[0], text: m[1].trim(), displayMode: true };
        // \[...\] (display)
        const m2 = src.match(/^\\\[([\s\S]+?)\\\](?:\n|$)/);
        if (m2) return { type: 'mathBlock', raw: m2[0], text: m2[1].trim(), displayMode: true };
        return undefined;
      },
      renderer(token: Tokens.Generic): string {
        return renderKatex(token as MathToken);
      },
    },
    {
      name: 'mathInline',
      level: 'inline',
      /**
       * Where the next inline formula could begin.
       *
       * <p>An inline extension without this is only ever tried at the start of
       * an inline run, because marked's default text tokenizer consumes
       * everything up to the next construct it knows about. The effect was
       * that `$E = mc^2$` rendered at the start of a paragraph and stayed
       * literal in the middle of a sentence — which is where formulas
       * actually appear.
       */
      start(src: string): number | undefined {
        return src.match(/\$|\\\(/)?.index;
      },
      tokenizer(src: string): MathToken | undefined {
        // $...$ (inline) — reject if the content starts or ends with
        // whitespace to avoid false positives like "$ 5 off".
        const m = src.match(/^\$([^$\n]+?)\$/);
        if (m && !m[1].startsWith(' ') && !m[1].endsWith(' ')) {
          // Second guard, and it only became necessary with `start` above:
          // now that the tokenizer is offered every `$` in a paragraph, a
          // price range like "$5-$10" matches with the content "5-". Refusing
          // a closing `$` that is glued to a digit rules that out, and costs
          // nothing real — a formula immediately followed by a digit with no
          // space is not something anyone writes.
          if (!/^\d/.test(src.slice(m[0].length))) {
            return { type: 'mathInline', raw: m[0], text: m[1].trim(), displayMode: false };
          }
        }
        // \(...\) (inline)
        const m2 = src.match(/^\\\(([\s\S]+?)\\\)/);
        if (m2) return { type: 'mathInline', raw: m2[0], text: m2[1].trim(), displayMode: false };
        return undefined;
      },
      renderer(token: Tokens.Generic): string {
        return renderKatex(token as MathToken);
      },
    },
  ],
});

/**
 * Walks the token tree and rewrites relative-style hrefs on
 * `link`/`image` tokens via {@link rewriteHrefIfRelative}. Normalising
 * at the token layer means the {@link isVanceLinkParagraph} /
 * {@link isVanceMediaList} checks see the same `vance:` URI as the
 * link renderer below, so a paragraph that's just
 * `[Doc](documents/foo.md)` still routes to {@link EmbeddedKindBox}.
 */
function normalizeRelativeHrefs(tokens: Tokens.Generic[]): void {
  for (const t of tokens) {
    if (t.type === 'link' || t.type === 'image') {
      const lt = t as Tokens.Link | Tokens.Image;
      lt.href = rewriteHrefIfRelative(lt.href);
    }
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
    const anyT = t as any;
    if (Array.isArray(anyT.tokens)) normalizeRelativeHrefs(anyT.tokens as Tokens.Generic[]);
    if (Array.isArray(anyT.items)) {
      for (const item of anyT.items) {
        if (item && Array.isArray(item.tokens)) {
          normalizeRelativeHrefs(item.tokens as Tokens.Generic[]);
        }
      }
    }
    if (Array.isArray(anyT.header)) {
      for (const cell of anyT.header) {
        if (cell && Array.isArray(cell.tokens)) {
          normalizeRelativeHrefs(cell.tokens as Tokens.Generic[]);
        }
      }
    }
    if (Array.isArray(anyT.rows)) {
      for (const row of anyT.rows) {
        if (!Array.isArray(row)) continue;
        for (const cell of row) {
          if (cell && Array.isArray(cell.tokens)) {
            normalizeRelativeHrefs(cell.tokens as Tokens.Generic[]);
          }
        }
      }
    }
  }
}

// The allow-list lives in `sanitizeHtml.ts` — one copy, shared with the
// `html` widget's renderer.


function renderHtmlForTokens(tokens: Tokens.Generic[]): string {
  if (tokens.length === 0) return '';
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const list = tokens as any;
  if (!list.links) list.links = {};
  const raw = marked.parser(list) as string;
  return sanitize(raw);
}

function flushHtmlBuffer(buffer: Tokens.Generic[], out: VNode[]): void {
  if (buffer.length === 0) return;
  const html = renderHtmlForTokens(buffer);
  buffer.length = 0;
  if (!html) return;
  out.push(h('div', { class: 'markdown-view__chunk', innerHTML: html }));
}

function isInlineFenceToken(token: Tokens.Generic): boolean {
  if (token.type !== 'code') return false;
  const codeTok = token as Tokens.Code;
  return !!codeTok.lang && codeTok.lang.trim().length > 0;
}

function isVanceLinkParagraph(token: Tokens.Generic): boolean {
  if (token.type !== 'paragraph') return false;
  const para = token as Tokens.Paragraph;
  const inner = para.tokens ?? [];
  const significant = inner.filter(
    (t) => t.type !== 'text' || ((t as Tokens.Text).text ?? '').trim().length > 0,
  );
  if (significant.length === 0) return false;
  if (significant.length === 1) {
    const t = significant[0];
    return (
      (t.type === 'link' || t.type === 'image') &&
      isVanceUri((t as Tokens.Link | Tokens.Image).href)
    );
  }
  return false;
}

/**
 * Find a single {@code vance:}-href image / link inside a list-item's
 * token tree. Returns the token if the item collapses to exactly one
 * vance-URI media reference (with only whitespace alongside it);
 * otherwise {@code null}. Mixed items (text + image) fall through to
 * normal Markdown rendering — those still produce a broken
 * {@code <img src="vance:…">} but are rare in practice.
 */
function findSoleVanceMediaInListItem(
  item: Tokens.Generic,
): Tokens.Link | Tokens.Image | null {
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const itemTokens = (item as any).tokens as Tokens.Generic[] | undefined;
  if (!itemTokens) return null;
  // Each list item typically wraps its inline content in a single
  // `text` token whose nested `tokens` carry the real Markdown
  // inlines (link / image / em / strong / …). Drill one level when
  // that's the shape, otherwise scan the item-tokens directly.
  let inlineTokens: Tokens.Generic[] = itemTokens;
  if (itemTokens.length === 1 && itemTokens[0].type === 'text') {
    const inner = (itemTokens[0] as Tokens.Text).tokens;
    if (inner) inlineTokens = inner as Tokens.Generic[];
  }
  let media: Tokens.Link | Tokens.Image | null = null;
  for (const t of inlineTokens) {
    if (t.type === 'text') {
      const txt = ((t as Tokens.Text).text ?? '').trim();
      if (txt.length > 0) return null;
      continue;
    }
    if (
      (t.type === 'link' || t.type === 'image') &&
      isVanceUri((t as Tokens.Link | Tokens.Image).href)
    ) {
      if (media) return null;
      media = t as Tokens.Link | Tokens.Image;
      continue;
    }
    // Any other inline kind (em, strong, codespan, …) breaks the
    // "sole media" rule.
    return null;
  }
  return media;
}

/**
 * Does this list contain at least one item whose only meaningful
 * content is a {@code vance:}-URI link / image? Used to route the
 * whole list through the embedded-channel renderer so the
 * {@code <img src="vance:…">} (which the browser can't load) never
 * gets emitted.
 */
function isVanceMediaList(token: Tokens.Generic): boolean {
  if (token.type !== 'list') return false;
  // eslint-disable-next-line @typescript-eslint/no-explicit-any
  const items = (token as any).items as Tokens.Generic[] | undefined;
  if (!items || items.length === 0) return false;
  for (const item of items) {
    if (findSoleVanceMediaInListItem(item)) return true;
  }
  return false;
}

function tokensToText(tokens: Tokens.Generic[]): string {
  return tokens.map((t) => (t as Tokens.Text).text ?? '').join('');
}

/**
 * Walks the token subtree of {@code token} and returns one
 * {@link EmbedRef} per *media-kinded* {@code vance:}-link found
 * inline. "Media-kinded" means the parsed {@code kindHint} (from
 * explicit {@code ?kind=} or path-extension inference) is in
 * {@link PREVIEW_MEDIA_KINDS} — image, svg, audio, video, pdf.
 *
 * Used to append {@link EmbeddedKindBox} preview cards underneath a
 * paragraph that contains a vance: media link mixed with other text
 * (e.g. "Hier ist der Report: [foo.pdf](vance:/…)"). The inline
 * anchor stays as-is so the user can still click it as a link; the
 * card below renders the actual preview / button. Mirrors the
 * external-URL pattern in {@link extractExternalUrls}.
 *
 * Skips:
 * - sole-vance-link paragraphs (handled higher up via
 *   {@link isVanceLinkParagraph})
 * - vance: links to non-media kinds (markdown, mindmap, …) — those
 *   read fine inline
 * - duplicates within the same block
 */
function extractVanceMediaRefs(token: Tokens.Generic, referrerDir: string): EmbedRef[] {
  const refs: EmbedRef[] = [];
  const seen = new Set<string>();
  const CAP = 3;


  const walk = (ts: Tokens.Generic[] | undefined): void => {
    if (!ts || refs.length >= CAP) return;
    for (const t of ts) {
      if (refs.length >= CAP) return;
      if ((t.type === 'link' || t.type === 'image')) {
        const lt = t as Tokens.Link | Tokens.Image;
        if (isVanceUri(lt.href) && !seen.has(lt.href)) {
          const isImage = t.type === 'image';
          const text = isImage
            ? ((lt as Tokens.Image).text ?? '')
            : tokensToText((lt as Tokens.Link).tokens ?? []);
          try {
            const embedRef = parseVanceUri(lt.href, { text, imageStyle: isImage, referrerDir });
            if (embedRef.kindHint && PREVIEW_MEDIA_KINDS.has(embedRef.kindHint)) {
              seen.add(lt.href);
              refs.push(embedRef);
            }
          } catch {
            // bad URI — leave the inline anchor in place, no preview
          }
        }
      }
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const anyT = t as any;
      if (anyT.tokens) walk(anyT.tokens as Tokens.Generic[]);
      if (Array.isArray(anyT.items)) {
        for (const item of anyT.items) {
          if (item && item.tokens) walk(item.tokens as Tokens.Generic[]);
        }
      }
      if (Array.isArray(anyT.header)) {
        for (const cell of anyT.header) {
          if (cell && cell.tokens) walk(cell.tokens as Tokens.Generic[]);
        }
      }
      if (Array.isArray(anyT.rows)) {
        for (const row of anyT.rows) {
          if (!Array.isArray(row)) continue;
          for (const cell of row) {
            if (cell && cell.tokens) walk(cell.tokens as Tokens.Generic[]);
          }
        }
      }
    }
  };
  walk([token]);
  return refs;
}

function vnodesForTokens(tokens: Tokens.Generic[], referrerDir: string): VNode[] {
  const out: VNode[] = [];
  const buffer: Tokens.Generic[] = [];

  for (const token of tokens) {
    if (isInlineFenceToken(token)) {
      const codeTok = token as Tokens.Code;
      const parsed = parseFenceLang(codeTok.lang ?? '');
      if (parsed.kind && hasRenderer(parsed.kind)) {
        flushHtmlBuffer(buffer, out);
        out.push(
          h(InlineKindBox, {
            kind: parsed.kind,
            content: codeTok.text ?? '',
            meta: parsed.meta,
          }),
        );
        continue;
      }
      // Unknown kind / no registered renderer → keep as standard
      // Markdown code block (lang-class on <pre><code>).
      buffer.push(token);
      continue;
    }
    if (isVanceLinkParagraph(token)) {
      const para = token as Tokens.Paragraph;
      const linkTok = para.tokens?.find(
        (t) =>
          (t.type === 'link' || t.type === 'image') &&
          isVanceUri((t as Tokens.Link | Tokens.Image).href),
      ) as Tokens.Link | Tokens.Image | undefined;
      if (linkTok) {
        const isImage = linkTok.type === 'image';
        const text = isImage
          ? ((linkTok as Tokens.Image).text ?? '')
          : tokensToText((linkTok as Tokens.Link).tokens ?? []);
        try {
          const embedRef = parseVanceUri((linkTok as Tokens.Link).href, {
            text,
            imageStyle: isImage,
            referrerDir,
          });
          flushHtmlBuffer(buffer, out);
          out.push(h(EmbeddedKindBox, { embedRef }));
          continue;
        } catch (e) {
          console.warn('MarkdownView: failed to parse vance: URI', e);
        }
      }
      buffer.push(token);
      continue;
    }
    // Lists of vance:-URI media (typical LLM output for image galleries):
    //   - ![alt1](vance:/a.jpg?kind=image)
    //   - ![alt2](vance:/b.jpg?kind=image)
    // Marked would render these as <ul><li><img src="vance:..."></li>…</ul>,
    // and the browser refuses the unknown scheme — broken images. Route
    // each "sole-media" item through EmbeddedKindBox instead; mixed
    // items (text + image) stay in the normal Markdown stream and
    // accept the broken-image artifact as a known limitation.
    if (isVanceMediaList(token)) {
      // eslint-disable-next-line @typescript-eslint/no-explicit-any
      const items = (token as any).items as Tokens.Generic[];
      flushHtmlBuffer(buffer, out);
      const leftover: Tokens.Generic[] = [];
      for (const item of items) {
        const media = findSoleVanceMediaInListItem(item);
        if (!media) {
          leftover.push(item);
          continue;
        }
        if (leftover.length > 0) {
          // eslint-disable-next-line @typescript-eslint/no-explicit-any
          flushHtmlBuffer([{ ...(token as any), items: leftover } as Tokens.Generic], out);
          leftover.length = 0;
        }
        const isImage = media.type === 'image';
        const text = isImage
          ? ((media as Tokens.Image).text ?? '')
          : tokensToText((media as Tokens.Link).tokens ?? []);
        try {
          const embedRef = parseVanceUri((media as Tokens.Link).href, {
            text,
            imageStyle: isImage,
            referrerDir,
          });
          out.push(h(EmbeddedKindBox, { embedRef }));
        } catch (e) {
          console.warn('MarkdownView: failed to parse vance: URI', e);
        }
      }
      if (leftover.length > 0) {
        // eslint-disable-next-line @typescript-eslint/no-explicit-any
        flushHtmlBuffer([{ ...(token as any), items: leftover } as Tokens.Generic], out);
      }
      continue;
    }
    // Inline `vance:` media links mixed with text in the same
    // paragraph — render the paragraph as normal Markdown (anchor
    // stays clickable, user keeps the textual context) AND append
    // an EmbeddedKindBox card per media link underneath so the
    // image preview / PDF button / audio + video player still shows
    // up. Sole-vance-link paragraphs are already handled by the
    // {@link isVanceLinkParagraph} branch above and skip this path.
    const vanceMedia = extractVanceMediaRefs(token, referrerDir);
    if (vanceMedia.length > 0) {
      flushHtmlBuffer(buffer, out);
      buffer.push(token);
      flushHtmlBuffer(buffer, out);
      for (const embedRef of vanceMedia) {
        out.push(h(EmbeddedKindBox, { embedRef, key: `vm:${embedRef.raw}` }));
      }
      continue;
    }
    buffer.push(token);
  }
  flushHtmlBuffer(buffer, out);
  return out;
}

export default defineComponent({
  name: 'MarkdownView',
  props: {
    /** Raw Markdown source. {@code null}/blank renders empty. */
    source: {
      type: [String, null] as unknown as PropType<string | null>,
      default: null,
    },
    /**
     * Compact one-line rendering (no block elements). Skips the
     * token walker — chat-bubble / list-row previews shouldn't grow
     * fence canvases.
     */
    inline: { type: Boolean, default: false },
  },
  setup(props) {
    const documentRefStore = useDocumentRefStore();
    const vanceLinkHandler = inject(VANCE_LINK_HANDLER_KEY, null);
    // Which document this Markdown belongs to — the base for relative
    // references. Empty on surfaces whose text belongs to no document
    // (chat, inbox, search hits), which is the project root.
    const referrerPath = useDocumentReferrer();
    const referrerDir = computed(() => referrerDirOf(referrerPath.value));

    const inlineHtml = computed<string>(() => {
      // Depend on the KaTeX epoch so the pending-source placeholders emitted
      // by renderKatex() are replaced once the engine arrives. Bumped at most
      // once per page, so this costs one extra render and never a loop.
      void katexEpoch.value;
      const src = props.source ?? '';
      if (!src) return '';
      // Inline mode (chat-bubble one-liners, picker previews) skips the
      // frontmatter entirely — the meta strip would dominate a 1-line
      // preview. Drop the leading block before handing to marked.
      const { body } = extractFrontmatter(src);
      if (!body) return '';
      const raw = marked.parseInline(body) as string;
      return sanitize(raw);
    });

    const blockNodes = computed<VNode[]>(() => {
      void katexEpoch.value; // see inlineHtml
      const src = props.source ?? '';
      if (!src) return [];
      const { entries, body } = extractFrontmatter(src);
      const nodes: VNode[] = [];
      const fm = renderFrontmatterVNode(entries);
      if (fm) nodes.push(fm);
      if (body) {
        const tokens = marked.lexer(body);
        normalizeRelativeHrefs(tokens as Tokens.Generic[]);
        nodes.push(...vnodesForTokens(tokens as Tokens.Generic[], referrerDir.value));
      }
      return nodes;
    });

    // Click delegation for inline `vance:` links inside the rendered
    // Markdown. The browser doesn't know the scheme — left to itself
    // it would either no-op (modern browsers) or try a protocol
    // handler that doesn't exist. We resolve through the document
    // store to get a concrete documentId, then jump to the documents
    // editor with deep-link params.
    //
    // Whole-paragraph vance: links go through {@code EmbeddedKindBox}
    // higher up (inline preview, no <a> to click) — this path is for
    // links mixed with other inline text or images.
    async function onMarkdownClick(event: MouseEvent): Promise<void> {
      const target = event.target as HTMLElement | null;
      if (!target) return;
      const anchor = target.closest('a[href]') as HTMLAnchorElement | null;
      if (!anchor) return;
      const href = anchor.getAttribute('href') ?? '';
      if (!isVanceUri(href)) return;

      // We're committing to handling this — anything below shouldn't
      // let the browser fall through to its native (broken) handling.
      event.preventDefault();
      const newTab = event.metaKey || event.ctrlKey || event.shiftKey;

      const imageStyle = !!anchor.querySelector('img');
      const text = (anchor.textContent ?? '').trim();
      let embedRef;
      try {
        embedRef = parseVanceUri(href, { text, imageStyle, referrerDir: referrerDir.value });
      } catch (e) {
        console.warn('MarkdownView: invalid vance: URI on click', href, e);
        return;
      }

      // Wizard-suggestion path: links emitted by the wizard render
      // pipeline ({@code FollowUpRenderer}) carry {@code kind=wizard}
      // plus an opaque prefill query. We dispatch a window event the
      // chat editor picks up to switch the side tab and seed the form
      // — see {@code chat/WizardPanel.vue} and {@code chat/ChatView.vue}.
      if (embedRef.kindHint === 'wizard') {
        try {
          const url = new URL(href);
          const segments = url.pathname.split('/').filter(Boolean);
          // Path shape: `/wizards/<name>` (after stripping the scheme).
          const wizardName = segments[segments.length - 1];
          if (!wizardName) {
            console.warn('MarkdownView: wizard vance: URI missing name', href);
            return;
          }
          const prefill: Record<string, string> = {};
          url.searchParams.forEach((value, key) => {
            if (key === 'kind') return; // discriminator, not a form value
            prefill[key] = value;
          });
          window.dispatchEvent(
            new CustomEvent('vance-open-wizard', {
              detail: { name: decodeURIComponent(wizardName), prefill },
            }),
          );
        } catch (e) {
          console.warn('MarkdownView: failed to parse wizard vance: URI', href, e);
        }
        return;
      }
      let doc;
      try {
        doc = await documentRefStore.resolve(embedRef);
      } catch (e) {
        console.warn('MarkdownView: failed to resolve vance: URI', href, e);
        return;
      }
      const projectId = embedRef.project ?? documentRefStore.currentProject;
      const documentId = doc.id ?? '';
      if (!projectId || !documentId) {
        console.warn('MarkdownView: resolved vance: URI is missing projectId/id', href);
        return;
      }
      // Plain-click interception — Cortex (or another host) can take
      // ownership and open the doc in-place. Cmd/Ctrl/Shift-click is
      // always treated as "I really want a new browser tab" and goes
      // through the default path below so the host can't trap the
      // user. The handler returns truthy to claim the click.
      if (vanceLinkHandler && !newTab) {
        try {
          const handled = await vanceLinkHandler({
            documentId,
            projectId,
            embedRef,
            newTab,
          });
          if (handled) return;
        } catch (e) {
          console.warn('MarkdownView: vance link handler threw', e);
          // Fall through to default navigation rather than swallow.
        }
      }

      const url = `/cortex?project=${encodeURIComponent(projectId)}`
        + `&doc=${encodeURIComponent(documentId)}`;
      // Hosts that provide a {@link VanceLinkHandler} (Cortex) keep
      // their existing behaviour even when the handler decided not to
      // claim this click — the page already gives the user a tab-aware
      // surface, so opening a doc in a new browser tab from there would
      // be surprising. Everywhere else (chat, inbox, …) honour the
      // user-level `webui.document.openInNewTab` preference (default
      // true) so a `vance:`-link click doesn't blow away the current
      // page.
      const preferNewTab = !vanceLinkHandler && getOpenDocumentsInNewTab();
      if (newTab || preferNewTab) {
        window.open(url, '_blank', 'noopener');
      } else {
        // navigateTo, not location.href: a `vance:` link that resolves into
        // Cortex is a route inside the shell. For anything else — an external
        // URL, a standalone page — it falls back to a real navigation on its
        // own, so this stays one call.
        navigateTo(url);
      }
    }

    return () => {
      if (props.inline) {
        return h('div', {
          class: ['markdown-view', 'markdown-view--inline'],
          innerHTML: inlineHtml.value,
          onClick: onMarkdownClick,
        });
      }
      return h(
        'div',
        { class: 'markdown-view', onClick: onMarkdownClick },
        blockNodes.value,
      );
    };
  },
});
</script>

<style scoped>
.markdown-view {
  font-size: 0.95rem;
  line-height: 1.55;
  word-break: break-word;
}

/* A formula in the moment before the KaTeX chunk arrives. Monospace and
   slightly dimmed, so it reads as "this is source, and it is not finished"
   rather than as prose the author wrote badly. Deliberately not a spinner or
   a skeleton: the text IS the content, just unrendered, and it is usually
   replaced within a frame or two — a placeholder that flashes would be more
   noticeable than the thing it hides. */
.markdown-view :deep(.katex-pending) {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 0.9em;
  opacity: 0.65;
}

.markdown-view :deep(h1),
.markdown-view :deep(h2),
.markdown-view :deep(h3) {
  font-weight: 600;
  margin: 0.75em 0 0.4em;
  line-height: 1.25;
}
.markdown-view :deep(h1) { font-size: 1.4rem; }
.markdown-view :deep(h2) { font-size: 1.2rem; }
.markdown-view :deep(h3) { font-size: 1.05rem; }
.markdown-view :deep(h4),
.markdown-view :deep(h5),
.markdown-view :deep(h6) {
  font-weight: 600;
  margin: 0.6em 0 0.3em;
}

.markdown-view :deep(p)  { margin: 0.5em 0; }
/* Tailwind's preflight strips list-style off ul/ol — explicitly
 * restore so bullets / numbers come back in rendered Markdown. */
.markdown-view :deep(ul),
.markdown-view :deep(ol) { margin: 0.5em 0 0.5em 1.4em; padding-left: 0; }
.markdown-view :deep(ul) { list-style: disc outside; }
.markdown-view :deep(ol) { list-style: decimal outside; }
.markdown-view :deep(ul ul) { list-style: circle outside; }
.markdown-view :deep(ul ul ul) { list-style: square outside; }
.markdown-view :deep(li) { margin: 0.15em 0; }
.markdown-view :deep(blockquote) {
  border-left: 3px solid color-mix(in oklab, var(--color-base-content) 25%, transparent);
  padding-left: 0.75em;
  margin: 0.6em 0;
  opacity: 0.8;
}

.markdown-view :deep(code) {
  background: color-mix(in oklab, var(--color-base-content) 8%, transparent);
  padding: 0.05em 0.3em;
  border-radius: 0.25rem;
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 0.85em;
}
.markdown-view :deep(pre) {
  background: color-mix(in oklab, var(--color-base-content) 6%, transparent);
  padding: 0.75em 1em;
  border-radius: 0.5rem;
  overflow-x: auto;
  margin: 0.6em 0;
}
.markdown-view :deep(pre code) {
  background: transparent;
  padding: 0;
  font-size: 0.85em;
}

.markdown-view :deep(a) {
  color: var(--color-primary);
  text-decoration: underline;
}
.markdown-view :deep(a:hover) { opacity: 0.85; }

.markdown-view :deep(table) {
  border-collapse: collapse;
  margin: 0.6em 0;
}
.markdown-view :deep(th),
.markdown-view :deep(td) {
  border: 1px solid color-mix(in oklab, var(--color-base-content) 20%, transparent);
  padding: 0.3em 0.6em;
  text-align: left;
}
.markdown-view :deep(th) {
  background: color-mix(in oklab, var(--color-base-content) 5%, transparent);
  font-weight: 600;
}

.markdown-view :deep(hr) {
  border: 0;
  border-top: 1px solid color-mix(in oklab, var(--color-base-content) 18%, transparent);
  margin: 1em 0;
}

.markdown-view :deep(img) {
  max-width: 100%;
  height: auto;
  border-radius: 0.375rem;
}

.markdown-view__chunk:not(:first-child) {
  margin-top: 0.25rem;
}

/* YAML frontmatter strip: technical, muted, monospace — sits at the
 * top of a rendered document to surface metadata (sessionId, project,
 * exported, …) without competing with the real content. The block
 * itself stays compact; the dashed bottom border separates it from
 * the first real heading or paragraph. */
.markdown-view__frontmatter {
  display: flex;
  flex-wrap: wrap;
  gap: 0.25rem 0.9rem;
  margin: 0 0 0.75rem;
  padding: 0.35rem 0.6rem;
  border: 1px dashed color-mix(in oklab, var(--color-base-content) 18%, transparent);
  border-radius: 0.3rem;
  background: color-mix(in oklab, var(--color-base-content) 3%, transparent);
  font-family: ui-monospace, SFMono-Regular, Menlo, Monaco, Consolas, monospace;
  font-size: 0.75rem;
  line-height: 1.35;
  color: color-mix(in oklab, var(--color-base-content) 65%, transparent);
}
.markdown-view__fm-row {
  display: inline-flex;
  align-items: baseline;
  gap: 0.3rem;
  white-space: nowrap;
  max-width: 100%;
  overflow: hidden;
  text-overflow: ellipsis;
}
.markdown-view__fm-key {
  color: color-mix(in oklab, var(--color-base-content) 45%, transparent);
  letter-spacing: 0.01em;
}
.markdown-view__fm-val {
  color: color-mix(in oklab, var(--color-base-content) 78%, transparent);
  word-break: break-all;
}

.markdown-view--inline :deep(p),
.markdown-view--inline :deep(ul),
.markdown-view--inline :deep(ol) {
  display: inline;
  margin: 0;
}
</style>
