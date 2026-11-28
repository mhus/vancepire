# Web-Chat Input History — ArrowUp Overlay

> Terminal-style input history for the chat composer (`ChatComposer.vue`),
> mirroring what foot and every shell offer: press ArrowUp to browse what
> you already sent and re-insert it into the prompt. Implemented
> September 2026.

## Behavior

- **Open**: ArrowUp with the caret in the composer's **first text line**
  (there is nothing above it, so the key is free) opens an overlay above
  the input card. Newest entry sits at the **bottom**, nearest to the input;
  the newest one is pre-selected.
- **Browse**: ArrowUp moves to older entries, ArrowDown to newer ones.
  ArrowDown past the newest entry closes the overlay again (symmetric to
  opening).
- **Insert**: plain Enter writes the selected entry into the prompt — it
  does **not** send. The caret lands at the end so the user can edit
  before submitting. Mouse click on an entry does the same.
- **Close**: ESC, ArrowDown past the newest entry, any pointerdown outside
  the overlay, or **any other key** — the overlay never blocks typing or
  sending; a non-navigation key just closes it and does its normal thing.
- Modifier combos (Shift+Enter, Ctrl+Enter in multiline mode) are never
  captured by the overlay; they fall through to their regular meaning.

## What gets recorded

- The user's **raw, trimmed text** at `send()` time, before auto-AI
  rewriting — the history is what was typed, not what went onto the wire.
  Slash commands (`/aa`, `/hub`, `//verb` …) are recorded too, exactly
  like shell history records failed/aliased commands.
- Attachment-only sends (empty text) never enter the history.
- Immediate repeats are not duplicated (the old occurrence is dropped and
  re-appended); non-consecutive repeats are kept, like shell history.
- Failed sends are kept — re-picking a failed prompt with ArrowUp is the
  retry path.
- Cap: 100 entries (`MAX_HISTORY_ENTRIES`); the oldest fall off.

## Persistence

- Per chat under `localStorage` key `vance.chat.composerHistory:<draftKey>`
  — same key scheme as the composer draft, but in `localStorage` because a
  history should outlive tab restarts. Without a `draftKey` the history is
  in-memory only.

## Code layout

| Piece | Where |
|---|---|
| Pure logic (push/dedupe/cap, first-line caret check) | `client/packages/vance-face/src/chat/composerHistory.ts` (+ vitest) |
| Overlay state, persistence, keydown wiring | `ChatComposer.vue` — "Input history" section + `onComposerKeydown` |
| Overlay markup | `ChatComposer.vue` template — anchored to the composer card like the compact tools popup (`bottom-full mb-2`) |
| `VTextarea` field exposure | `VTextarea` now `defineExpose`s `fieldRef` so hosts can reach `selectionStart` |
| i18n | `chat.historyTitle` / `chat.historyHint` (de + en) |
