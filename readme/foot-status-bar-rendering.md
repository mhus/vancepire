# foot Status-Bar — Bottom-Pinned TUI Rendering

> The pattern foot uses to render a pinned bottom UI block (status,
> input, hints) while chat output naturally flows into the terminal's
> scrollback above. Notes from the May 2026 investigation, plus the
> tradeoffs that drove the chosen design.

## Goal

We want foot's REPL to feel like Claude Code:

- A small UI block stays glued to the bottom of the terminal window.
  The block carries a spinner-status row, a blank divider, an input
  row (`❯  …`), and a hint/info row.
- Chat output scrolls **above** the block. Old messages drop into the
  terminal's normal **scrollback** — the user can scroll up in the
  shell to read history just like with any other CLI.
- The block size grows when the user's input wraps to multiple lines,
  and shrinks again on submit.
- The terminal stays in the **main screen buffer**, not the alternate
  buffer. Alt-screen would wipe the user's pre-launch shell context
  and disable native scrollback — both are non-starters here.

The Lanterna-style "TUI screen" model and the `<Static>` + live-region
trick Ink uses for Claude Code both come up below. The working design
is essentially the Ink trick, ported to Java + JLine.

## The working pattern (Ink-style)

```
[scroll text — written once to stdout, then never touched again]
[scroll text]
[scroll text]
[scroll text]   ← old content scrolls naturally into terminal history
· Pondering… ●○○○○  (5s)                                       ← live row 1: status
                                                               ← live row 2: blank
❯  text the user is typing                                     ← live row 3: input
press 'q' / Esc to quit · Enter to send       session=…        ← live row 4: hints
```

Two layers:

- **Static content** — chat output, system messages, the user's own
  echoed input on submit. Written **straight to `terminal.output()`**
  terminated with `\n`. The terminal scrolls them up naturally when
  it runs out of vertical space. Nothing special, just `print()`.
- **Live region** — the bottom `N` lines. Repainted every animation
  tick + whenever input or state changes. The render cycle is
  *erase upward, then redraw*:

  ```
  ESC[<liveLines-1>A          cursor up to first row of region
  \r ESC[0J                   CR + clear from cursor to end of screen
  <line 1 + \n + line 2 + … + line N>     (no trailing \n)
  ```

  After painting we record `liveLines = sum of on-screen rows the
  region just occupied` (which is **not** the same as the logical
  line count when lines wrap — see below). The next repaint uses
  that count to step the cursor back up.

When new static content needs to land while the live region is on
screen, the sequence is:

```
eraseLive()        // ESC[<n>A + \r + ESC[0J
print line + "\n"  // static content; terminal scrolls it up if at bottom
paintLive()        // redraw the live region below
```

That ordering is what Ink does in `renderInteractiveFrame`. It works
because the live region briefly disappears, the static line writes at
the bottom of the freed area (triggering normal terminal scroll if
needed), and the live region is redrawn fresh underneath.

## Why this works where DECSTBM, alt-screen, and others failed

We arrived at this design after burning a fair amount of time on
approaches that didn't survive contact with IntelliJ's built-in
terminal in raw mode. The hard-won facts:

### 1. **Don't use `Terminal.enterRawMode()`.** Use a softer attribute change.

JLine's `enterRawMode()` is `cfmakeraw`-equivalent. Among many other
things, it turns **OPOST off**. With OPOST off, IntelliJ's built-in
terminal **stops auto-scrolling on LF at the bottom row** — newlines
just clamp the cursor in place, and every subsequent write overwrites
the same line. The "content disappears at the boundary" symptom (a
jump from `[0026]` straight to `[0044]` with everything between lost)
traces directly to this.

Use this instead:

```java
Attributes attrs = terminal.getAttributes();
attrs.setLocalFlag(LocalFlag.ICANON, false);   // char-at-a-time input
attrs.setLocalFlag(LocalFlag.ECHO,  false);    // don't echo typed chars
terminal.setAttributes(attrs);                 // OPOST left ALONE
```

That's the minimum needed for byte-by-byte input handling. OPOST stays
on so the terminal's normal scroll-on-LF behaviour is preserved.

### 2. **`` (Java Unicode escape), never the raw 0x1b byte.**

`Write`-style tools, IDE save formatters, and copy/paste roundtrips
silently strip raw `0x1b` bytes from string literals. The Java source
looks fine in the editor (ESC is zero-width on screen), but the
compiled bytecode has no ESC bytes and the terminal prints `[31m...`
as text instead of interpreting it as ANSI.

Rule: declare ESC once as a constant, using the source-code unicode
escape (6 characters: `\`, `u`, `0`, `0`, `1`, `b`):

```java
private static final String ESC = "";
```

The compiler turns that into byte `0x1b` in the bytecode. The actual
ESC byte never sits in the source file, so it can't be stripped.

Verify after a non-trivial edit:

```bash
grep -c $'\x1b' Path.java                              # must be 0
xxd target/classes/.../Foo.class | grep -c '1b'        # must be > 0
```

If you ever need to put the constant back via tooling, use sed:

```bash
sed -i.bak 's|private static final String ESC = "[^"]*";|private static final String ESC = "\\u001b";|' Path.java
```

### 3. **DECSTBM works, but pinning the block via DECSTBM is the wrong abstraction.**

DECSTBM (scroll region `ESC[1;<bottom>r`) **does** scroll reliably
inside its region — that's a real fact and it does survive raw mode.
But it has two awkward consequences:

- **DECSTBM clamps absolute cursor positioning.** `ESC[<bottom+1>;1H`
  with a region active gets clamped *into* the region. To paint UI on
  rows outside the region (which is exactly the block we want pinned
  at the bottom), you have to release DECSTBM, paint, and re-arm —
  every animator tick. That toggle is visible flicker.
- **The block is then anchored to absolute rows.** You can't get the
  "block follows the launch position, drifts down with content, then
  pins at the bottom" behaviour without tracking the cursor row in a
  Java field and switching modes mid-flight (phase-1 → phase-2). That
  state machine accumulates edge cases (cursor-row queries that may
  return nothing, transition timing, animator vs. emit threading)
  faster than it pays off.

The Ink pattern sidesteps both problems: no DECSTBM, no absolute row
math, no transitions. The cursor stays at the bottom of the live
region and we navigate relative to it. The terminal handles scroll
because we left OPOST alone.

### 4. **Alternate screen buffer is overkill and loses scrollback.**

Ink itself defaults to `alternateScreen: false`. Claude Code's CLI has
the option but doesn't always use it. The alt buffer is necessary for
full-screen TUIs that manage their own scroll buffer (vim, tmux). For
the foot REPL we want the user to be able to scroll up in the shell
and read older messages — that *only* works in the main buffer, with
content emitted as normal stdout writes.

### 5. **Line wrap matters: count `liveLines` in physical rows, not logical lines.**

If the user types a long input, the input row wraps. The live region
is now 5 physical rows even though `buildLiveLines()` returned 4
logical lines. If `liveLines` is the logical count, `eraseLive()`
walks the cursor up too few rows; the top wrapped row escapes
erasure and becomes a permanent ghost in the scrollback (one extra
status line per repaint).

Compute it from the rendered output:

```java
int physicalRows = visible == 0 ? 1 : (visible + width - 1) / width;
```

…summed over all logical lines. `visible` is the **visible-character
count**, i.e. excluding CSI escape sequences:

```java
private static int visibleLength(String s) {
    // strip ESC + … + final-letter for CSI sequences, count the rest
}
```

### 6. **Lone ESC vs. ESC-prefixed meta keys: use `NonBlockingReader.read(timeout)`.**

On macOS terminals, Option+Enter / Alt+Enter / arrow keys etc. all
send ESC as the first byte, followed immediately by another byte.
The Java `InputStream` from `terminal.input()` is unreliable here —
`available()` may return 0 even when a second byte is on the way
because the kernel hasn't flushed the TTY buffer yet.

Use JLine's higher-level `NonBlockingReader`:

```java
NonBlockingReader reader = terminal.reader();
int b = reader.read();          // blocks
if (b == 27) {
    int next = reader.read(80L);   // 80ms timeout
    if (next < 0) {
        /* lone Esc → quit */
    } else if (next == 13 || next == 10) {
        /* Option+Enter → insert newline */
    } else if (next == '[') {
        /* CSI sequence → consume until final letter */
    }
}
```

`NonBlockingReader.read(long)` returns `READ_EXPIRED` (a negative
value) on timeout, which we treat as "no follow-up byte, so the ESC
stands alone".

## Implementation map for foot

When porting this to foot's `StatusBar` (and ChatTerminal, ChatRepl):

| Concern | Approach |
|---------|----------|
| Terminal mode | `ICANON=off`, `ECHO=off`, OPOST untouched. **Not** `enterRawMode()` |
| ESC bytes | Single `ESC = ""` constant in each class that emits ANSI. Verify with `xxd` after edits |
| Static content | `ChatTerminal.println / chat / worker` → `out.write(line + "\n")` while LiveRegion exists ⇒ `eraseLive(); writeStatic(); paintLive()` |
| Live region | New `LiveRegion` class owning `liveLines`, `eraseLive()`, `paintLive()`, a `writeLock` |
| `printAbove` | Replaced by `LiveRegion.emitStatic(line)` which does erase + write + repaint atomically |
| Animator | `ScheduledExecutorService` ticking every 120ms, calls `paintLive` |
| Layout build | `buildLiveLines(width)` returns `String[]`; status + blank + input rows (multi-line aware) + hints |
| Hints row | Width-aware, `space-between` justified — left=hints, right=`session=… · project=… · process=…` |
| Wrap accounting | `paintLive` computes `physicalRows` per emitted line using `visibleLength + width` |
| Input | `NonBlockingReader`, soft-raw mode, ESC + 80ms peek for meta keys, Option+Enter inserts `\n` |
| Multi-line input | `inputText.split("\n", -1)` → first segment prefixed with `❯  `, subsequents with `   ` (3-space continuation) |

## Handing the TTY to Lanterna: two gates, not one

`InterfaceService.runFullscreen` (`/ui-exec`, `/ui-inbox`,
`/ui-documents`, `/demo`, `/support`, session-resume) borrows the
terminal for a Lanterna excursion. The rule is **either JLine or the
fullscreen UI is live — never both**, and that includes output, not just
input.

The trap: `LiveRegion.pause()` tears down our animator + input threads
but deliberately keeps `terminal` non-null (`resume()` needs it). So
`isAttached()` stays `true`, and every async writer — the WS thread
pushing a chat turn through `ChatTerminal.chatMarkdown` /
`StreamingDisplay.streamRaw` — happily ran the normal
`eraseLive(); writeStatic(); paintLive()` cycle *into Lanterna's
alternate screen buffer*. Lanterna repaints deltas only
(`Screen.RefreshType.AUTOMATIC`), so it never learns about the foreign
bytes: the corruption stays on screen until a resize or until the
excursion ends.

Therefore `paused` gates all output, and `LiveRegion` owns the backlog:

| Path | While paused |
|------|--------------|
| `emitStatic(text)` | appended to `DeferredOutput` (bounded 2000 entries, drop-oldest with a counter), nothing written |
| `paintLive()` | no-op — reachable via `refresh()`, `setPromptLabel()`, `setMaskInput()` |
| `clearScreen()` | discards the backlog; the screen isn't ours to clear |
| `ChatTerminal` no-region fallback (`t.writer().println`) | routed to `emitStatic` via `routeThroughRegion() = isAttached() \|\| isPaused()` |
| `streamRaw` chunks | keep assembling in `streamBuffer`; complete lines defer as usual, so no line breaks get mangled |
| `bell()`, OSC window title | pass through — they don't touch the screen grid |

`resume()` flushes the backlog **before** `paintLive()`, so replayed
lines land in the scrollback above the pinned block, headed by a dim
marker (`— 12 lines arrived while the fullscreen UI was open —`, plus
`(N older lines dropped)` when the cap bit) — otherwise the jump in the
scrollback reads like a glitch.

`pause()` sets the flag even when the region isn't attached (status bar
disabled, dumb terminal): `runFullscreen` only needs the JLine terminal,
so the excursion runs in that configuration too and the `ChatTerminal`
fallback would write straight into the borrowed screen.

### The second gate: `handoffDraining` covers the input

`paused` is the **output** gate, and it must reopen the instant the
terminal is ours again. The keyboard is not trustworthy at that same
instant: after a fullscreen hand-off JLine's pump can still publish bytes
asynchronously, even after Lanterna has closed — which is how an orphaned
arrow-key tail (`[A`, `[[B`) ends up printed literally at the prompt.

Using `paused` for both was the bug. Holding it set across the input drain
bottled up every line the brain pushed during that window, with no later
flush to release them. So the two concerns got separate flags:

| Flag | Gates | Reopens |
|------|-------|---------|
| `paused` | all output (`emitStatic`, `paintLive`, `clearScreen`) | in `restartAfterResume`, under `writeLock`, immediately |
| `handoffDraining` | input only — the reader discards residue instead of treating it as typing | when the reader has seen `HANDOFF_QUIET_MS` (25 ms) of quiet, giving up after `HANDOFF_MAX_MS` (250 ms) |

Both are flipped inside **one** `writeLock` hold together with
`flushDeferred()`, because `emitStatic` reads `paused` under the same lock:
a line arriving from the WS thread at that moment either joins the backlog
about to be replayed or lands after it, never in front of it.

`pause()` waits for `handoffDraining` to clear (`awaitHandoffDrained`,
bounded by `HANDOFF_MAX_MS` plus slack) so a second excursion cannot start
while the previous reader is still live — bounded on purpose: a wedged
reader must not deadlock the thread that wants the terminal back.

### `inputGeneration`: retiring a reader that `paused` cannot reach

`paused` cannot decide *which* reader is the live one, and that matters
because a `/ui-*` slash command runs the entire pause → excursion → resume
cycle **on the reader thread**. That thread is therefore still unwinding
while its replacement — started by `resume()` — is already reading. Both
would consume from the same TTY.

So every reader thread is started with the value of an `AtomicInteger`
(`startInputThread` does `inputGeneration.incrementAndGet()`, published
before the thread starts so `pause()`/`detach()` never miss a reader that
already began consuming bytes). The loop condition is
`isCurrentInput(generation) = !paused.get() && inputGeneration.get() == generation`:
a reader retires either because the TTY was handed away *or* because a
newer reader exists.

## Sandbox

`qa/tui-lab/` holds the regression-friendly diagnostic harness. Run
any scene with:

```bash
cd qa/tui-lab
mvn package
java -jar target/tui-lab-1.0.0-SNAPSHOT.jar <scene>
```

Scenes of current interest:

| Scene | Purpose |
|-------|---------|
| `ink-style` | **The working pattern.** Soft-raw + erase-upward + paint, multi-line input, wrap-aware |
| `cup-test` | One-shot CUP smoke check (`ESC[10;5HHELLO`) — confirms basic cursor positioning |
| `ansi-probe` | Sends SGR + cursor sequences over System.out / terminal.writer / terminal.output to diagnose which output path passes ANSI |
| `diag` | Dumps terminal type, class, key capabilities |

Earlier iterations are still registered as scenes for regression
comparison (`drift`, `drift-decstbm`, `floating-block`, `alt-screen*`,
`lanterna-block`). Each one represents a hypothesis that didn't pan
out — keep them as a museum of what *not* to do.

## Practical notes for future debugging

- **After any change, run `reset` in the shell** before re-testing. A
  crashed run can leave DECSTBM clamped, alt-screen active, or the
  terminal in some other weird state. Symptoms then look like code
  bugs but they're stale terminal state.
- **`printf '\033[31mRED\033[0m\n'`** in the shell is the cheapest
  sanity check that ANSI works in the current terminal at all. If
  RED isn't red, the terminal needs `reset` (or a fresh tab).
- **Don't run via `mvn exec:java`.** Maven 3.9.x runs exec:java
  in-process under JANSI, which strips CSI cursor positioning while
  letting SGR (colour) sequences through. Foot's production path is
  `java -jar target/vance-foot.jar` so this never matters in
  production, but it's a trap for the tui-lab during development —
  hence the tui-lab's pom uses `exec:exec` and ships a fat-jar.

## Why we kept the journey artifacts

The repo carries a lot of "failed" scenes in `qa/tui-lab/src/`. They
are kept on purpose: each one is the simplest reproduction of a
specific failure mode (DECSTBM clamping, raw-mode kill-of-scroll,
ESC stripping at source, `CSI s` being interpreted as DECSLRM in
modern xterm, …). Anyone debugging a future terminal-rendering
issue can run them in isolation to confirm what's still true.
