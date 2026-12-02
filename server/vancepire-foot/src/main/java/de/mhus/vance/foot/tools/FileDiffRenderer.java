package de.mhus.vance.foot.tools;

import de.mhus.vance.foot.config.FootConfig;
import de.mhus.vance.foot.ui.ChatTerminal;
import de.mhus.vance.foot.ui.SourceLanguage;
import de.mhus.vance.foot.ui.SourceSyntaxHighlighter;
import de.mhus.vance.foot.ui.StyleParser;
import de.mhus.vance.foot.ui.TerminalSanitizer;
import de.mhus.vance.foot.ui.Verbosity;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.jline.utils.AttributedString;
import org.jline.utils.AttributedStringBuilder;
import org.jline.utils.AttributedStyle;
import org.jspecify.annotations.Nullable;

/**
 * Coloured unified-style line diff for {@code client_file_write} /
 * {@code client_file_edit} output. Computes an LCS-based line diff,
 * groups changes into hunks with N lines of context, and emits one
 * {@link org.jline.utils.AttributedString} per visible line:
 *
 * <ul>
 *   <li>added lines: {@code "+ "} prefix, "add" style (default green bg)</li>
 *   <li>removed lines: {@code "- "} prefix, "remove" style (default red bg)</li>
 *   <li>context lines: two leading spaces, "context" style</li>
 *   <li>hunk separator / file-edge markers: {@code ...}, "marker" style
 *       (default black bg)</li>
 * </ul>
 *
 * <p>A hard line cap ({@link FootConfig.ToolOutput#getDiffMaxLines})
 * stops the output if a full-file rewrite would otherwise scroll a
 * terminal off-screen; a trailing marker tells the user it was cut.
 *
 * <p>This is not the package-private helper of a single renderer — it
 * is reusable by anything that wants to display a coloured diff. The
 * one current caller is {@link ClientToolPrettyRenderer}.
 */
public final class FileDiffRenderer {

    /**
     * JLine's package-private {@code AttributedStyle.FG_COLOR} — the 24 bits
     * holding the foreground colour value ({@code 0xFFFFFF << 15}).
     */
    private static final long FG_COLOR = 0xFFFFFFL << 15;
    /**
     * JLine's package-private {@code F_FOREGROUND_IND | F_FOREGROUND_RGB} —
     * the flags saying whether {@link #FG_COLOR} is a palette index or a
     * 24-bit RGB triple. Zero means "no foreground set at all".
     */
    private static final long F_FOREGROUND = 0x100L | 0x200L;

    private final ChatTerminal terminal;
    private final @Nullable AttributedStyle addStyle;
    private final @Nullable AttributedStyle removeStyle;
    private final @Nullable AttributedStyle contextStyle;
    private final @Nullable AttributedStyle markerStyle;
    private final SourceSyntaxHighlighter syntaxHighlighter;
    private final int contextLines;
    private final int maxLines;

    public FileDiffRenderer(ChatTerminal terminal, FootConfig.ToolOutput cfg, FootConfig.SyntaxHighlight syntaxCfg) {
        this.terminal = terminal;
        this.addStyle = StyleParser.parse(cfg.getDiffAdd());
        this.removeStyle = StyleParser.parse(cfg.getDiffRemove());
        this.contextStyle = StyleParser.parse(cfg.getDiffContext());
        this.markerStyle = StyleParser.parse(cfg.getDiffMarker());
        this.syntaxHighlighter = new SourceSyntaxHighlighter(syntaxCfg);
        this.contextLines = Math.max(0, cfg.getDiffContextLines());
        this.maxLines = Math.max(1, cfg.getDiffMaxLines());
    }

    /**
     * Render the diff between {@code oldContent} and {@code newContent}
     * to the chat terminal. Either argument may be {@code null} (treated
     * as empty — useful for "new file" or "file deleted"). Emits nothing
     * when the contents are equal.
     */
    public void render(@Nullable String oldContent, @Nullable String newContent, @Nullable SourceLanguage language) {
        List<String> oldLines = splitLines(oldContent == null ? "" : oldContent);
        List<String> newLines = splitLines(newContent == null ? "" : newContent);
        List<DiffOp> ops = computeDiff(oldLines, newLines);
        if (ops.stream().noneMatch(o -> o.type != OpType.CONTEXT)) return;
        List<Hunk> hunks = groupHunks(ops, contextLines);
        emit(ops, hunks, language);
    }

    // ---------------------------------------------------------------------
    // Diff algorithm — LCS, classic O(n*m) table. Fine for the typical
    // file sizes a foot user edits (<<10k lines); for huge rewrites the
    // diffMaxLines cap kicks in on emit, not here.
    // ---------------------------------------------------------------------

    enum OpType {
        CONTEXT,
        ADD,
        REMOVE
    }

    static final class DiffOp {
        final OpType type;
        final String line;

        DiffOp(OpType type, String line) {
            this.type = type;
            this.line = line;
        }
    }

    static final class Hunk {
        final int startOp;
        final int endOp;

        Hunk(int startOp, int endOp) {
            this.startOp = startOp;
            this.endOp = endOp;
        }
    }

    static List<DiffOp> computeDiff(List<String> a, List<String> b) {
        int n = a.size();
        int m = b.size();
        int[][] lcs = new int[n + 1][m + 1];
        for (int i = 0; i < n; i++) {
            for (int j = 0; j < m; j++) {
                if (a.get(i).equals(b.get(j))) {
                    lcs[i + 1][j + 1] = lcs[i][j] + 1;
                } else {
                    lcs[i + 1][j + 1] = Math.max(lcs[i + 1][j], lcs[i][j + 1]);
                }
            }
        }
        List<DiffOp> ops = new ArrayList<>();
        int i = n;
        int j = m;
        while (i > 0 || j > 0) {
            if (i > 0 && j > 0 && a.get(i - 1).equals(b.get(j - 1))) {
                ops.add(new DiffOp(OpType.CONTEXT, a.get(i - 1)));
                i--;
                j--;
            } else if (j > 0 && (i == 0 || lcs[i][j - 1] >= lcs[i - 1][j])) {
                ops.add(new DiffOp(OpType.ADD, b.get(j - 1)));
                j--;
            } else {
                ops.add(new DiffOp(OpType.REMOVE, a.get(i - 1)));
                i--;
            }
        }
        Collections.reverse(ops);
        return ops;
    }

    /**
     * Groups change ops into hunks: each hunk spans from {@code ctx}
     * lines before its first change to {@code ctx} lines after its last
     * change. Adjacent hunks merge when the gap between them is shorter
     * than the combined context (i.e. their context windows would
     * overlap) — produces the same hunk layout as {@code diff -U}.
     */
    static List<Hunk> groupHunks(List<DiffOp> ops, int ctx) {
        List<Integer> changes = new ArrayList<>();
        for (int i = 0; i < ops.size(); i++) {
            if (ops.get(i).type != OpType.CONTEXT) changes.add(i);
        }
        if (changes.isEmpty()) return List.of();
        List<Hunk> hunks = new ArrayList<>();
        int curStart = Math.max(0, changes.get(0) - ctx);
        int curEnd = Math.min(ops.size(), changes.get(0) + 1 + ctx);
        for (int idx = 1; idx < changes.size(); idx++) {
            int c = changes.get(idx);
            if (c - ctx <= curEnd) {
                curEnd = Math.min(ops.size(), c + 1 + ctx);
            } else {
                hunks.add(new Hunk(curStart, curEnd));
                curStart = Math.max(0, c - ctx);
                curEnd = Math.min(ops.size(), c + 1 + ctx);
            }
        }
        hunks.add(new Hunk(curStart, curEnd));
        return hunks;
    }

    private void emit(List<DiffOp> ops, List<Hunk> hunks, @Nullable SourceLanguage language) {
        int emitted = 0;
        SourceSyntaxHighlighter.State oldState = new SourceSyntaxHighlighter.State();
        SourceSyntaxHighlighter.State newState = new SourceSyntaxHighlighter.State();
        int[] lineNums = computeLineNumbers(ops);
        for (int h = 0; h < hunks.size(); h++) {
            Hunk hunk = hunks.get(h);
            // Marker before the hunk when there's hidden content above:
            // either the first hunk doesn't start at 0, or it's a
            // between-hunks gap.
            if (hunk.startOp > 0) {
                if (emitMarker()) emitted++;
                if (emitted >= maxLines) {
                    emitTruncationMarker();
                    return;
                }
            }
            for (int i = hunk.startOp; i < hunk.endOp; i++) {
                emitOp(ops.get(i), lineNums[i], language, oldState, newState);
                emitted++;
                if (emitted >= maxLines && i < hunk.endOp - 1) {
                    emitTruncationMarker();
                    return;
                }
            }
            // Trailing edge marker only after the last hunk and only if
            // unshown content remains.
            if (h == hunks.size() - 1 && hunk.endOp < ops.size()) {
                if (emitMarker()) emitted++;
            }
        }
    }

    /**
     * Per-op displayed line number: ADD/CONTEXT use the new-file index,
     * REMOVE uses the old-file index. Both counters advance as we walk
     * ops in order so gaps between hunks stay accounted for.
     */
    static int[] computeLineNumbers(List<DiffOp> ops) {
        int[] out = new int[ops.size()];
        int oldLine = 1;
        int newLine = 1;
        for (int i = 0; i < ops.size(); i++) {
            DiffOp op = ops.get(i);
            switch (op.type) {
                case ADD -> {
                    out[i] = newLine;
                    newLine++;
                }
                case REMOVE -> {
                    out[i] = oldLine;
                    oldLine++;
                }
                case CONTEXT -> {
                    out[i] = newLine;
                    oldLine++;
                    newLine++;
                }
            }
        }
        return out;
    }

    private void emitOp(
            DiffOp op,
            int lineNum,
            @Nullable SourceLanguage language,
            SourceSyntaxHighlighter.State oldState,
            SourceSyntaxHighlighter.State newState) {
        AttributedStringBuilder sb = new AttributedStringBuilder();
        String num = formatLineNum(lineNum);
        // File content is server-/LLM-supplied — strip terminal control
        // chars so a diffed line cannot inject ANSI (code-review F3).
        String content = TerminalSanitizer.sanitizeContent(op.line);
        AttributedStyle rowStyle =
                switch (op.type) {
                    case ADD -> addStyle;
                    case REMOVE -> removeStyle;
                    case CONTEXT -> contextStyle;
                };
        if (rowStyle != null) sb.style(rowStyle);
        String prefix =
                switch (op.type) {
                    case ADD -> " + ";
                    case REMOVE -> " - ";
                    case CONTEXT -> "   ";
                };
        sb.append(num).append(prefix);
        if (language == null) {
            sb.append(content);
        } else {
            SourceSyntaxHighlighter.State state = op.type == OpType.REMOVE ? oldState : newState;
            AttributedString highlighted = syntaxHighlighter.highlight(content, language, state);
            for (int i = 0; i < highlighted.length(); i++) {
                AttributedStyle token = highlighted.styleAt(i);
                AttributedStyle merged = rowStyle == null ? token : mergeForeground(rowStyle, token);
                sb.style(merged).append(highlighted.charAt(i));
            }
        }
        terminal.printlnStyled(Verbosity.INFO, sb.toAttributedString());
    }

    /**
     * Overlays the syntax highlighter's foreground colour onto a diff row
     * style, keeping that row's background and attributes.
     *
     * <p>A JLine foreground is two things: the colour value
     * ({@link #FG_COLOR}) and the flag saying how to read it
     * ({@link #F_FOREGROUND}). Both have to travel together. Copying the
     * value alone turned every {@code fg:#rrggbb} token into a palette index,
     * and — worse — for the characters the lexer does <em>not</em> tokenise
     * (identifiers, punctuation) it cleared the row's colour bits while
     * leaving the row's "indexed foreground" flag standing — colour index 0,
     * i.e. black, which on a dark terminal made most of the diff context
     * invisible instead of the configured {@code fg:bright-black}. So: a
     * token without a foreground leaves {@code base} untouched, a token with
     * one replaces value and flag.
     */
    static AttributedStyle mergeForeground(AttributedStyle base, AttributedStyle foreground) {
        long flags = foreground.getStyle() & F_FOREGROUND;
        if (flags == 0) {
            return base;
        }
        return new AttributedStyle(
                (base.getStyle() & ~(FG_COLOR | F_FOREGROUND)) | (foreground.getStyle() & FG_COLOR) | flags,
                (base.getMask() & ~F_FOREGROUND) | flags);
    }

    private static String formatLineNum(int n) {
        String s = Integer.toString(n);
        if (s.length() >= 4) return s;
        return " ".repeat(4 - s.length()) + s;
    }

    private boolean emitMarker() {
        AttributedStringBuilder sb = new AttributedStringBuilder();
        if (markerStyle != null) sb.style(markerStyle);
        sb.append("...");
        terminal.printlnStyled(Verbosity.INFO, sb.toAttributedString());
        return true;
    }

    private void emitTruncationMarker() {
        AttributedStringBuilder sb = new AttributedStringBuilder();
        if (markerStyle != null) sb.style(markerStyle);
        sb.append("... (diff truncated at ").append(String.valueOf(maxLines)).append(" lines)");
        terminal.printlnStyled(Verbosity.INFO, sb.toAttributedString());
    }

    /**
     * Splits on \n; a trailing newline does NOT produce an extra empty
     * "line" entry. This matches "how a user thinks about lines" — a
     * file ending in \n has the same line count as one that doesn't.
     */
    static List<String> splitLines(String s) {
        if (s.isEmpty()) return List.of();
        List<String> out = new ArrayList<>();
        int start = 0;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            if (c == '\n') {
                int end = (i > 0 && s.charAt(i - 1) == '\r') ? i - 1 : i;
                out.add(s.substring(start, end));
                start = i + 1;
            }
        }
        if (start < s.length()) out.add(s.substring(start));
        return out;
    }
}
