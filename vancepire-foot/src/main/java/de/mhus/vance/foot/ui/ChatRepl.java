package de.mhus.vance.foot.ui;

import de.mhus.vance.foot.command.AutoAiService;
import de.mhus.vance.foot.command.ChatInputService;
import de.mhus.vance.foot.command.CommandService;
import de.mhus.vance.foot.config.FootConfig;
import de.mhus.vance.foot.ide.IdeSelectionState;
import de.mhus.vance.foot.question.PendingQuestions;
import jakarta.annotation.PreDestroy;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Component;

/**
 * The REPL — default UI surface for {@code foot}. Wires the
 * {@link LiveRegion} (which owns input + render + animation) to the
 * {@link ChatInputService} that routes submissions to the brain.
 *
 * <p>JLine's {@code LineReader} is intentionally <em>not</em> used here.
 * Its raw-mode behaviour (OPOST off) breaks the Ink-style render
 * pattern foot now uses. See
 * {@code readme/foot-status-bar-rendering.md}.
 *
 * <p>History persistence and slash-command completion are wired here:
 * on startup we load the history file into {@link LiveRegion}, on each
 * submit we append to it, and a {@link LiveRegion.LiveCompleter}
 * backed by {@link CommandService} provides Tab + ghost-text
 * candidates.
 */
@Component
public class ChatRepl {

    private final ChatInputService input;
    private final ChatTerminal chatTerminal;
    private final InterfaceService interfaceService;
    private final LiveRegion liveRegion;
    private final FootConfig config;
    private final CommandService commandService;
    private final AutoAiService autoAi;
    private final IdeSelectionState ideSelection;
    private final PendingLinePrompt linePrompt;
    private final PendingQuestions questions;
    private final ThinkingVisibility thinkingVisibility;
    private final ColorResolver colorResolver;
    private final FollowUpSuggestionService followUpService;

    private final AtomicBoolean stopRequested = new AtomicBoolean(false);
    private @Nullable Terminal terminal;
    private @Nullable Path historyFile;

    public ChatRepl(
            ChatInputService input,
            ChatTerminal chatTerminal,
            InterfaceService interfaceService,
            LiveRegion liveRegion,
            FootConfig config,
            @Lazy CommandService commandService,
            AutoAiService autoAi,
            IdeSelectionState ideSelection,
            PendingLinePrompt linePrompt,
            PendingQuestions questions,
            ThinkingVisibility thinkingVisibility,
            ColorResolver colorResolver,
            FollowUpSuggestionService followUpService) {
        this.input = input;
        this.chatTerminal = chatTerminal;
        this.interfaceService = interfaceService;
        this.liveRegion = liveRegion;
        this.config = config;
        this.commandService = commandService;
        this.autoAi = autoAi;
        this.ideSelection = ideSelection;
        this.linePrompt = linePrompt;
        this.questions = questions;
        this.thinkingVisibility = thinkingVisibility;
        this.colorResolver = colorResolver;
        this.followUpService = followUpService;
    }

    public void requestStop() {
        stopRequested.set(true);
        // Also tell LiveRegion to release waitUntilStopped — otherwise
        // /quit just flips our flag and the run loop stays parked in
        // the inner wait.
        liveRegion.requestStop();
    }

    public boolean isStopRequested() {
        return stopRequested.get();
    }

    /**
     * Builds — once — the JLine terminal this REPL runs on, binds
     * {@link ChatTerminal} to it and registers it with
     * {@link InterfaceService}.
     *
     * <p>Split out of {@link #run()} because the startup session pickers
     * ({@code -c} local history, {@code --resume} server list) are Lanterna
     * fullscreen excursions and {@link InterfaceService#runFullscreen} refuses
     * to run without a registered terminal — yet they resolve long before the
     * REPL loop starts. {@code VanceFootCommand} therefore calls this ahead
     * of them; {@link #run()} reuses whatever it produced.
     *
     * @return the terminal (never {@code null} — JLine falls back to a dumb
     *         terminal rather than failing)
     */
    public Terminal ensureTerminal() throws IOException {
        @Nullable Terminal existing = terminal;
        if (existing != null) return existing;
        Terminal t = TerminalBuilder.builder().system(true).dumb(true).build();
        this.terminal = t;
        chatTerminal.attach(t);
        interfaceService.registerJlineTerminal(t);
        return t;
    }

    /**
     * Sets up the terminal, attaches the live region, and blocks until
     * the user quits.
     */
    public void run() throws IOException {
        Terminal t = ensureTerminal();

        historyFile = resolveHistoryFile();
        liveRegion.loadHistory(loadHistoryFromFile(historyFile));
        liveRegion.setCompleter(this::completeSlashCommand);
        liveRegion.setIdleSuggestionProvider(followUpService);
        liveRegion.setSubmitListener(this::onSubmit);
        liveRegion.setInterruptListener(this::onInterrupt);
        liveRegion.setQuitListener(this::requestStop);
        // F4 — toggle auto-AI mode. Same hotkey the Web composer uses.
        // No conflict with readline / Lanterna / common terminals.
        liveRegion.setF4Listener(() -> {
            autoAi.toggle();
            chatTerminal.info(
                    autoAi.isOn()
                            ? "Auto-AI: ON — every message goes to the AI (escape with @no)."
                            : "Auto-AI: OFF — type @ai to address the agent.");
        });
        // Ctrl+T — toggle thinking/reasoning output visibility.
        liveRegion.setCtrlTListener(() -> {
            boolean now = thinkingVisibility.toggle();
            chatTerminal.info(now ? "Thinking output: ON" : "Thinking output: OFF");
        });
        // IDE selection events fire on the bridge WS thread; without a
        // repaint hook the status bar only refreshes on the 10 s idle
        // heartbeat, so the visible file name lags reality.
        ideSelection.setRepaintCallback(liveRegion::refresh);
        liveRegion.attach(t);

        if (liveRegion.isAttached()) {
            chatTerminal.info("Vancepire — type /help for commands, Ctrl-D to exit.");
        } else {
            // Dumb terminals (IntelliJ Run window, CI, piped stdin) leave
            // LiveRegion detached — no key reader runs, so anything the user
            // types reaches stdin but is silently discarded. ChatTerminal
            // still routes its output through plain stdout though, so all
            // brain activity (chat, worker, info, streaming chunks) shows
            // up here as a live mirror. With --rest-api enabled, /debug/chat
            // and /debug/command let the user drive the session through a
            // second window — REST submissions are echoed to stdout too,
            // so this view stays faithful to a real REPL session.
            FootConfig.Rest rest = config.getDebug().getRest();
            if (rest.isEnabled()) {
                chatTerminal.info("Vancepire — dumb terminal: live activity mirror. "
                        + "Send input via http://" + rest.getHost() + ":" + rest.getPort()
                        + "/debug/chat (chat) or /debug/command (slash commands).");
            } else {
                chatTerminal.warn("Vancepire — dumb terminal detected, REPL input disabled. "
                        + "Restart with --rest-api to drive the session via HTTP, "
                        + "or run inside a real PTY (IntelliJ Terminal tool window, iTerm, …).");
            }
        }
        if (historyFile != null) {
            chatTerminal.verbose("input history: " + historyFile);
        }

        try {
            while (!stopRequested.get()) {
                liveRegion.waitUntilStopped();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void onSubmit(String line) {
        // A line prompt (e.g. /login) claims input first — even a blank line
        // (blank = accept default / skip). Its answer is neither written to
        // history nor echoed, so a masked password never leaks to disk or
        // scrollback.
        if (linePrompt.hasActive()) {
            input.submitFromRepl(line == null ? "" : line);
            return;
        }
        if (line == null || line.isBlank()) {
            // An open question set takes a bare Enter as "confirm".
            if (questions.isActive()) {
                input.submitFromRepl("");
            }
            return;
        }
        appendHistoryFile(historyFile, line);
        echoSubmitted(line);
        input.submitFromRepl(line);
    }

    /**
     * Echo what the user just submitted as one or more inverse-video
     * (reverse) static lines, so it's visible above the brain's response
     * in the scrollback. Multi-line submits are emitted line-by-line —
     * SGR doesn't extend across {@code \n}, so wrapping each segment
     * separately is the safe layout.
     */
    private void echoSubmitted(String line) {
        for (String segment : line.split("\n", -1)) {
            liveRegion.emitStatic(ColorResolver.wrap(colorResolver.userEcho(), " ❯ " + segment + " "));
        }
    }

    private void onInterrupt() {
        // ESC pauses in-flight work only; a lone ESC while idle is a
        // no-op. See ChatInputService#requestPauseFromInterrupt.
        input.requestPauseFromInterrupt();
    }

    /**
     * Slash-command completer backed by {@link CommandService}: any word
     * starting with {@code /} matches command names by prefix. Used by
     * both Tab completion and ghost-text autosuggestion in
     * {@link LiveRegion}.
     */
    private List<String> completeSlashCommand(String input, int cursorIdx) {
        if (input == null || input.isEmpty() || !input.startsWith("/")) {
            return List.of();
        }
        // Only suggest on the first word of the line.
        int caret = Math.min(Math.max(cursorIdx, 0), input.length());
        int lineBegin = caret == 0 ? 0 : input.lastIndexOf('\n', caret - 1) + 1;
        String word = input.substring(lineBegin, caret);
        if (word.contains(" ")) return List.of();
        List<String> out = new ArrayList<>();
        for (String cmdName : commandService.names()) {
            String full = "/" + cmdName;
            if (full.startsWith(word)) {
                out.add(full);
            }
        }
        out.sort(String::compareTo);
        return out;
    }

    /**
     * Resolves the history file path or returns {@code null} when
     * persistence is disabled. Defaults to {@code ~/.vancepire/foot-history};
     * an explicit {@code vance.history.file} value overrides, with
     * leading {@code ~/} expanded against {@code user.home}.
     */
    private @Nullable Path resolveHistoryFile() {
        FootConfig.History h = config.getHistory();
        if (!h.isEnabled()) return null;
        String home = System.getProperty("user.home");
        String configured = h.getFile();
        Path path;
        if (configured == null || configured.isBlank()) {
            if (home == null || home.isBlank()) return null;
            path = Path.of(home, ".vancepire", "foot-history");
        } else if (configured.startsWith("~/") && home != null && !home.isBlank()) {
            path = Path.of(home, configured.substring(2));
        } else {
            path = Path.of(configured);
        }
        try {
            Path parent = path.getParent();
            if (parent != null) Files.createDirectories(parent);
        } catch (IOException e) {
            return null;
        }
        return path;
    }

    private static List<String> loadHistoryFromFile(@Nullable Path file) {
        if (file == null || !Files.exists(file)) return List.of();
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (IOException e) {
            return List.of();
        }
    }

    private static void appendHistoryFile(@Nullable Path file, String line) {
        if (file == null || line == null || line.isEmpty() || line.contains("\n")) return;
        try {
            Files.writeString(
                    file,
                    line + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE,
                    StandardOpenOption.APPEND);
        } catch (IOException ignored) {
            // best-effort; running without history is non-fatal
        }
    }

    @PreDestroy
    void shutdown() {
        liveRegion.detach();
        chatTerminal.attach(null);
        interfaceService.clearJlineTerminal();
        Terminal t = terminal;
        if (t != null) {
            try {
                t.close();
            } catch (IOException ignored) {
                // best-effort cleanup on shutdown
            }
        }
    }
}
