/**
 * Central owner of the Cortex URL query contract.
 *
 * Cortex keeps its entire per-view state in the URL so it survives hard
 * navigations (chat ↔ chatless), browser history (back/forward), a plain
 * refresh (F5) and bookmarking — and stays fully independent per browser
 * tab. There is deliberately NO hidden storage (an earlier sessionStorage
 * approach was dropped because it lost state across mode switches and
 * produced restore/echo races): the URL *is* the state.
 *
 * Params owned here:
 *  - `open` — comma-separated open-tab document ids, in tab order.
 *  - `doc`  — the currently visible (active) tab. Always a member of `open`.
 *  - `bind` — chat-bind mode (`pinned` / `off`; omitted when the `auto` default).
 *  - `pin`  — the pinned document id (only with `bind=pinned`, must be in `open`).
 *  - `at`   — `0` when auto-target is off (omitted for the `true` default).
 *             Mirror of the localStorage-backed user preference
 *             (`vance:cortex:auto-target`); localStorage is the source of
 *             truth, the URL only carries it for shared/bookmarked links.
 *  - `sg`   — `0` when follow-up suggestions are off (omitted for the
 *             `true` default). Same mirror semantics as `at`
 *             (`vance:cortex:suggestions`).
 *
 * Boot context (`project`, `sessionId`) is preserved verbatim. The one-shot
 * handoff params (`create`, `path`) are ALWAYS stripped by {@link writeCortexView}
 * so a rebuilt URL can never re-trigger the create-document modal.
 */

export type CortexBindMode = 'auto' | 'pinned' | 'off';

export interface CortexView {
  open: string[];
  doc: string | null;
  bind: CortexBindMode;
  pinned: string | null;
  autoTarget: boolean;
  suggestions: boolean;
}

const OPEN_PARAM = 'open';
const DOC_PARAM = 'doc';
const BIND_PARAM = 'bind';
const PIN_PARAM = 'pin';
const AUTOTARGET_PARAM = 'at';
const SUGGESTIONS_PARAM = 'sg';

/** One-shot handoff params that must never survive a URL rebuild. */
const TRANSIENT_PARAMS = ['create', 'path'] as const;

/** Defensive cap so a pathological open-set can't blow the URL length. */
const MAX_OPEN = 40;

/** Split a comma list into a deduped, trimmed, capped id array. */
function parseIdList(raw: string | null): string[] {
  if (!raw) return [];
  const seen = new Set<string>();
  const out: string[] = [];
  for (const part of raw.split(',')) {
    const id = part.trim();
    if (!id || seen.has(id)) continue;
    seen.add(id);
    out.push(id);
    if (out.length >= MAX_OPEN) break;
  }
  return out;
}

/**
 * Read the current Cortex view from a query string. Normalises the
 * {@code open}/{@code doc} contract: a lone {@code ?doc=} (deep-link or
 * legacy bookmark) with no {@code ?open=} is treated as a single open tab,
 * and {@code doc} is forced to be a member of {@code open} (falling back to
 * the first open tab).
 */
export function readCortexView(search: string = window.location.search): CortexView {
  const p = new URLSearchParams(search);

  const open = parseIdList(p.get(OPEN_PARAM));
  let doc = p.get(DOC_PARAM);
  if (doc && !open.includes(doc)) open.unshift(doc);
  if ((!doc || !open.includes(doc)) && open.length > 0) doc = open[0];
  if (open.length === 0) doc = null;

  const bindRaw = p.get(BIND_PARAM);
  const bind: CortexBindMode = bindRaw === 'pinned' || bindRaw === 'off' ? bindRaw : 'auto';

  let pinned = bind === 'pinned' ? p.get(PIN_PARAM) : null;
  if (pinned && !open.includes(pinned)) pinned = null;

  const autoTarget = p.get(AUTOTARGET_PARAM) !== '0';
  const suggestions = p.get(SUGGESTIONS_PARAM) !== '0';
  return {
    open: open.slice(0, MAX_OPEN),
    doc,
    bind,
    pinned,
    autoTarget,
    suggestions,
  };
}

/**
 * Serialise a view onto an existing query string, preserving unrelated
 * params (`project`, `sessionId`, …) and always dropping the transient
 * handoff params. Defaults (`bind=auto`, `at=true`, `sg=true`) are omitted to keep the
 * URL clean. Returns the query string WITHOUT a leading `?`.
 */
export function writeCortexView(base: string, view: CortexView): string {
  const p = new URLSearchParams(base);
  for (const t of TRANSIENT_PARAMS) p.delete(t);

  const open = parseIdList(view.open.join(','));
  if (open.length > 0) p.set(OPEN_PARAM, open.join(',')); else p.delete(OPEN_PARAM);

  const doc = view.doc && open.includes(view.doc) ? view.doc : (open[0] ?? null);
  if (doc) p.set(DOC_PARAM, doc); else p.delete(DOC_PARAM);

  if (view.bind !== 'auto') p.set(BIND_PARAM, view.bind); else p.delete(BIND_PARAM);
  if (view.bind === 'pinned' && view.pinned && open.includes(view.pinned)) {
    p.set(PIN_PARAM, view.pinned);
  } else {
    p.delete(PIN_PARAM);
  }

  if (!view.autoTarget) p.set(AUTOTARGET_PARAM, '0'); else p.delete(AUTOTARGET_PARAM);
  if (!view.suggestions) p.set(SUGGESTIONS_PARAM, '0'); else p.delete(SUGGESTIONS_PARAM);

  return p.toString();
}
