# Cortex Quick-Open — File → Open… (⌘O / ⌘P)

> The editor-style document picker in the Cortex File menu: one search field
> over the whole project, arrow keys to move, Enter to open. Implemented
> October 2026; spec section `specification/public/cortex.md` §10a.

## Surface

- **Open**: File → "Open…", or **⌘O** — with **⌘P** as an alias, the
  muscle-memory shortcut every editor answers to.
- **Search**: `GET documents/search`, the same route the link picker uses —
  project-wide recursive match on path and title, `_vance` included, only
  `.trash` excluded. Nothing here is a new backend surface.
- **Results**: capped at 100 rows (the server clamps to 200) so the list stays
  scrollable instead of growing a second page nobody asked for. The server
  shows a total count so "more matches exist" stays visible.

## Keyboard contract

The quick-open pattern every editor uses, and the reason this is a modal
rather than another tree interaction:

- **focus never leaves the search field** — the highlighted row is a visual
  selection, not a focused element;
- **↑/↓** move the selection (wrapping), **Enter** opens it, **Esc** closes
  the dialog — the last one for free: `VModal` is a native `<dialog>`, whose
  `cancel` event already syncs the open state;
- the **first result is selected after every search**, so a unique hit like an
  exact path paste is open-and-done with a bare Enter.

The modal can mount already open (host gate lifted late, or a test) — the
watch that initialises a fresh open is `immediate`, closing the same gap
`VModal` closes with its own on-mounted special case.

## Stale-response handling

Searches are debounced (200 ms, same as the link picker). Stale responses are
discarded **by sequence number, not by a guard flag**: a slow earlier answer
can still land after a faster later one, and `loading` must clear exactly
when the newest request finishes — a boolean would say so twice or never, the
sequence comparison says so once.

## Related

- Scroll-into-view uses function refs keyed on the render index — the same
  index the selection uses; Vue calls them with `null` on unmount, so the
  map self-cleans.
- The dialog height is bounded: `VModal` grew a `height` prop for it (the
  fixed-height quick-open dialog where the list scrolls, not the page).
- Spec: `specification/public/cortex.md` §10a.
