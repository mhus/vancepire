package de.mhus.vance.foot.session;

import de.mhus.vance.api.chat.ChatMessageDto;
import de.mhus.vance.api.thinkprocess.ActiveProcessRef;
import de.mhus.vance.api.thinkprocess.BootstrappedProcess;
import de.mhus.vance.api.thinkprocess.ProcessSpec;
import de.mhus.vance.api.thinkprocess.SessionBootstrapRequest;
import de.mhus.vance.api.thinkprocess.SessionBootstrapResponse;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.SessionResumeRequest;
import de.mhus.vance.api.ws.SessionResumeResponse;
import de.mhus.vance.foot.config.FootConfig;
import de.mhus.vance.foot.auth.SessionAnchorStore;
import de.mhus.vance.foot.auth.VancePaths;
import de.mhus.vance.foot.connection.BrainException;
import de.mhus.vance.foot.connection.BrainRestClientService;
import de.mhus.vance.foot.connection.ConnectionService;
import de.mhus.vance.foot.session.RandomSessionNameGenerator;
import de.mhus.vance.foot.ui.BusyIndicator;
import de.mhus.vance.foot.ui.ChatTerminal;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import org.jspecify.annotations.Nullable;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;

/**
 * Sends a {@code session-bootstrap} automatically after the Brain's welcome
 * frame, using the {@link FootConfig.Bootstrap} block from the loaded config.
 * Mirrors {@code vance-cli}'s install-on-welcome behaviour.
 *
 * <h2>Threading</h2>
 * The trigger arrives on the WebSocket-listener thread (via
 * {@code WelcomeHandler}). Calling {@code connection.request} from there
 * would deadlock — the reply must travel through the same listener thread we
 * are blocking. So we hand off to a dedicated single-thread executor.
 *
 * <h2>Skip conditions</h2>
 * <ul>
 *   <li>Config has no processes — nothing to do.</li>
 *   <li>Neither {@code projectId} nor {@code sessionId} set — invalid combo.</li>
 *   <li>System property {@code vance.bootstrap.skip=true} — explicit opt-out
 *       (set by {@code --no-bootstrap}).</li>
 * </ul>
 *
 * <p>Each connect fires at most once. If the user manually
 * {@code /disconnect}s and reconnects, a new welcome triggers a new bootstrap.
 */
@Service
public class AutoBootstrapService {

    public static final String SKIP_PROPERTY = "vance.bootstrap.skip";

    /**
     * Tail length rendered after a session resume so the user sees what
     * happened last. Mirrors the web-UI's "load history on chat-editor
     * mount" UX but caps tighter — the terminal scrollback is precious
     * and a fresh foot session usually only needs the last few turns
     * for context. Backend default cap is 500 (used by the web UI).
     */
    private static final int HISTORY_TAIL_LIMIT = 20;

    private final FootConfig config;
    private final ConnectionService connection;
    private final BrainRestClientService rest;
    private final SessionService sessions;
    private final ChatTerminal terminal;
    private final VancePaths paths;
    private final SessionAnchorStore anchorStore;
    private final RandomSessionNameGenerator nameGenerator;
    private final BusyIndicator busyIndicator;

    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "vance-foot-bootstrap");
        t.setDaemon(true);
        return t;
    });

    private final AtomicBoolean inFlight = new AtomicBoolean(false);

    /**
     * @param connection {@code @Lazy} to break the cycle:
     *   ConnectionService → MessageDispatcher → WelcomeHandler →
     *   AutoBootstrapService → ConnectionService.
     * @param rest {@code @Lazy} for the same reason — REST client also
     *   depends on ConnectionService for the JWT.
     */
    public AutoBootstrapService(FootConfig config,
                                @Lazy ConnectionService connection,
                                @Lazy BrainRestClientService rest,
                                SessionService sessions,
                                ChatTerminal terminal,
                                VancePaths paths,
                                SessionAnchorStore anchorStore,
                                RandomSessionNameGenerator nameGenerator,
                                BusyIndicator busyIndicator) {
        this.config = config;
        this.connection = connection;
        this.rest = rest;
        this.sessions = sessions;
        this.terminal = terminal;
        this.paths = paths;
        this.anchorStore = anchorStore;
        this.nameGenerator = nameGenerator;
        this.busyIndicator = busyIndicator;
    }

    /**
     * Called by {@code WelcomeHandler}. Returns immediately; the actual
     * bootstrap runs on this service's executor.
     */
    public void triggerAfterWelcome() {
        if (Boolean.parseBoolean(System.getProperty(SKIP_PROPERTY, "false"))) {
            terminal.verbose("Auto-bootstrap skipped (--no-bootstrap).");
            return;
        }
        FootConfig.Bootstrap b = config.getBootstrap();
        if (b == null) {
            terminal.verbose("Auto-bootstrap skipped (no vance.bootstrap in config).");
            return;
        }
        if (b.getProjectId() == null && b.getSessionId() == null) {
            terminal.verbose(
                    "Auto-bootstrap skipped (no projectId or sessionId in vance.bootstrap).");
            return;
        }
        // Empty `processes` is fine — the brain auto-spawns the session-chat
        // (Arthur) on its own. Explicit entries here add worker processes
        // alongside the chat orchestrator.
        if (!inFlight.compareAndSet(false, true)) {
            terminal.verbose("Auto-bootstrap already in flight — ignoring duplicate trigger.");
            return;
        }
        executor.submit(() -> {
            try {
                runBootstrap(b);
            } finally {
                inFlight.set(false);
            }
        });
    }

    /**
     * Re-adopts the exact session the client was bound to before an unexpected
     * transport drop. Runs on this service's executor (same hand-off reason as
     * {@link #triggerAfterWelcome()} — we cannot block the welcome/listener
     * thread on a {@code request}). Uses {@code takeover=true} unconditionally:
     * on the brain the session is still bound to the now-dead connection, so a
     * plain resume would be rejected as {@code SESSION_BOUND_ELSEWHERE} and the
     * session left orphaned. This is our own connection reclaiming its own
     * binding, which is exactly what takeover is for.
     */
    public void triggerReconnectResume(ConnectionService.ReconnectTarget target) {
        if (!inFlight.compareAndSet(false, true)) {
            terminal.verbose("Reconnect-resume skipped — bootstrap already in flight.");
            return;
        }
        executor.submit(() -> {
            try {
                runReconnectResume(target);
            } finally {
                inFlight.set(false);
            }
        });
    }

    private void runReconnectResume(ConnectionService.ReconnectTarget target) {
        SessionResumeResponse response;
        try {
            response = connection.request(
                    MessageType.SESSION_RESUME,
                    SessionResumeRequest.builder().sessionId(target.sessionId()).takeover(true).build(),
                    SessionResumeResponse.class,
                    Duration.ofSeconds(10));
        } catch (Exception e) {
            terminal.error("Reconnect could not re-adopt session " + target.sessionId()
                    + ": " + e.getMessage()
                    + " — run /session-resume " + target.sessionId() + " --takeover");
            return;
        }
        sessions.bind(response.getSessionId(), response.getProjectId());
        String clientName = resolveClientName();
        persistSessionAnchor(response.getSessionId(), response.getProjectId(), clientName);
        // Restore the process the user was steering; fall back to the session
        // chat orchestrator the resume reports.
        String active = target.activeProcess() != null && !target.activeProcess().isBlank()
                ? target.activeProcess()
                : response.getChatProcessName();
        if (active != null && !active.isBlank()) {
            sessions.setActiveProcess(active);
        }
        terminal.info("Reconnected → session re-adopted: " + response.getSessionId()
                + " (project=" + response.getProjectId() + ", name=" + clientName + ")");
        resyncBusyState(response);
    }

    /**
     * Rebuilds the busy/spinner state from what the resume reply reported.
     *
     * <p>The engine keeps running while the transport is down, so the
     * {@code engine_turn_start}/{@code _end} pairs the {@link BusyIndicator}
     * counts get cut in half: the bind (which cannot know whether the
     * engine survived) resets the counter, and the matching END arrives on
     * a connection that no longer has the START. The brain has to say which
     * processes are mid-turn — guessing either leaves a dead spinner over a
     * working engine or spins forever over an idle one.
     *
     * <p>It says so in the resume reply rather than in a follow-up
     * {@code process-list}, and the reason is ordering, not the saved
     * round-trip: a turn ending between two separate requests produced an
     * {@code ENGINE_TURN_END} that arrived <em>before</em> the spinner it was
     * supposed to close, leaving one nothing would ever clear. On one
     * connection the reply necessarily precedes the ping.
     */
    private void resyncBusyState(SessionResumeResponse response) {
        List<ActiveProcessRef> active = response.getActiveProcesses();
        if (active == null || active.isEmpty()) {
            return;
        }
        int running = 0;
        for (ActiveProcessRef p : active) {
            if (p.getProcessId() == null) continue;
            // Keyed on the process-id the progress handler uses, so the
            // ENGINE_TURN_END that eventually arrives closes this entry.
            if (busyIndicator.enterKeyed(p.getProcessId(), "reconnect-resync:" + p.getName())) {
                running++;
            }
        }
        if (running > 0) {
            terminal.info("  ° " + running + " process(es) still running — spinner restored");
        }
    }

    private void runBootstrap(FootConfig.Bootstrap b) {
        List<FootConfig.BootstrapProcess> configured = b.getProcesses() == null
                ? List.of() : b.getProcesses();
        List<ProcessSpec> specs = new ArrayList<>(configured.size());
        for (FootConfig.BootstrapProcess p : configured) {
            String recipe = p.getRecipe() == null || p.getRecipe().isBlank()
                    ? null : p.getRecipe();
            String defaultName = recipe != null ? recipe : "process";
            specs.add(ProcessSpec.builder()
                    .recipe(recipe)
                    .name(p.getName() == null || p.getName().isBlank()
                            ? defaultName : p.getName())
                    .title(p.getTitle())
                    .goal(p.getGoal())
                    .params(p.getParams() == null || p.getParams().isEmpty()
                            ? null : p.getParams())
                    .build());
        }
        SessionBootstrapRequest req = SessionBootstrapRequest.builder()
                .projectId(b.getProjectId())
                .sessionId(b.getSessionId())
                .processes(specs)
                .chatRecipe(b.getChatRecipe())
                .initialMessage(b.getInitialMessage())
                .build();

        terminal.verbose("Auto-bootstrap firing — "
                + (b.getSessionId() != null ? "resume " + b.getSessionId() : "create in " + b.getProjectId())
                + ", " + specs.size() + " process(es)"
                + (b.getInitialMessage() == null ? "" : ", with initial message"));

        SessionBootstrapResponse response;
        try {
            response = sendBootstrap(req);
        } catch (BrainException e) {
            terminal.error("Auto-bootstrap failed: " + e.getMessage());
            return;
        } catch (Exception e) {
            terminal.error("Auto-bootstrap failed: " + e.getMessage());
            return;
        }

        sessions.bind(response.getSessionId(), response.getProjectId());
        String clientName = resolveClientName();
        persistSessionAnchor(response.getSessionId(), response.getProjectId(), clientName);
        terminal.info((response.isSessionCreated() ? "Bootstrap → session created: " : "Bootstrap → session resumed: ")
                + response.getSessionId() + " (project=" + response.getProjectId()
                + ", name=" + clientName + ")");
        if (response.getChatProcessName() != null) {
            terminal.info("  ° session chat: " + response.getChatProcessName()
                    + " (engine=" + response.getChatEngine() + ")");
        }
        for (BootstrappedProcess p : response.getProcessesCreated()) {
            terminal.info("  + process created: " + p.getName()
                    + " (engine=" + p.getEngine() + ", status=" + p.getStatus() + ")");
        }
        for (BootstrappedProcess p : response.getProcessesSkipped()) {
            terminal.info("  ° process skipped (already exists): " + p.getName()
                    + " (engine=" + p.getEngine() + ")");
        }

        // Active-process priority:
        //   1. explicit initialMessage target — the user is mid-conversation with it
        //   2. session-chat orchestrator (Arthur) — typing chats with the orchestrator
        //   3. first explicit worker the user listed
        //   4. first skipped (resume case) — keeps idempotent re-bootstrap stable
        @Nullable String active = response.getSteeredProcessName();
        if (active == null && response.getChatProcessName() != null) {
            active = response.getChatProcessName();
        }
        if (active == null && !response.getProcessesCreated().isEmpty()) {
            active = response.getProcessesCreated().get(0).getName();
        } else if (active == null && !response.getProcessesSkipped().isEmpty()) {
            active = response.getProcessesSkipped().get(0).getName();
        }
        if (active != null) {
            sessions.setActiveProcess(active);
            terminal.info("Active process: " + active);
        }
        if (response.getSteeredProcessName() != null) {
            terminal.info("→ initial message steered to " + response.getSteeredProcessName());
        }

        // After a resume, show the tail of the persisted chat history so
        // the user knows where the conversation left off. Skipped for
        // freshly-created sessions (nothing to replay) and when an
        // initial-message was steered (the upcoming reply will provide
        // its own context). Matches the web-UI behaviour of loading
        // history on chat-editor mount, just with a tighter cap.
        if (!response.isSessionCreated() && response.getSteeredProcessName() == null) {
            renderRecentHistory(response.getSessionId(), response.getChatProcessName());
        }
    }

    /**
     * Resolves the human-readable client name for this run: the explicit
     * {@code --name} / {@code vance.client.name} value when set, otherwise
     * a freshly generated random two-word name. The same resolved value
     * is used for the startup announcement and the persisted anchor entry
     * so both stay consistent within one bootstrap (a separate
     * {@code nameGenerator.generate()} call would yield a different name).
     */
    private String resolveClientName() {
        String clientName = config.getClient().getName();
        if (clientName == null || clientName.isBlank()) {
            clientName = nameGenerator.generate();
        }
        return clientName;
    }

    /**
     * Records the session we just bootstrapped into as this directory's
     * session anchor ({@code .vancepire/session.yaml}), so a later
     * {@code -c} / {@code --continue} resumes exactly it. The entry is
     * upserted into the session history (newest first, max 20 entries) —
     * concurrent terminal windows in the same directory no longer
     * overwrite each other. Best-effort — a write failure is logged
     * verbose and swallowed; it must never break an otherwise-successful
     * bootstrap.
     */
    private void persistSessionAnchor(String sessionId, @Nullable String projectId, String clientName) {
        try {
            anchorStore.upsertSession(paths.activeDir(), sessionId, projectId, clientName);
            terminal.verbose("Session anchor updated → " + anchorStore.file(paths.activeDir()));
        } catch (RuntimeException e) {
            terminal.verbose("Could not write session anchor: " + e.getMessage());
        }
    }

    /**
     * Pulls the last {@value #HISTORY_TAIL_LIMIT} messages of {@code sessionId}'s
     * chat-process via REST and renders them through the same markdown path
     * as live {@code chat-message-appended} notifications. Failure is logged
     * verbose and swallowed — the bootstrap already succeeded, missing history
     * shouldn't break the chat session.
     */
    private void renderRecentHistory(String sessionId, @Nullable String chatProcessName) {
        List<ChatMessageDto> messages;
        try {
            messages = rest.chatHistory(sessionId, HISTORY_TAIL_LIMIT);
        } catch (Exception e) {
            terminal.verbose("History fetch failed for " + sessionId + ": " + e.getMessage());
            return;
        }
        if (messages.isEmpty()) return;
        terminal.info("─── Recent history (" + messages.size() + " message"
                + (messages.size() == 1 ? "" : "s") + ") ───");
        String fallbackName = chatProcessName != null ? chatProcessName : "session";
        for (ChatMessageDto m : messages) {
            String role = m.getRole() == null ? "?" : m.getRole().name().toLowerCase();
            String header = "[" + fallbackName + " · " + role + "] ";
            String content = m.getContent() == null ? "" : m.getContent();
            terminal.chatMarkdown(header, content);
        }
        terminal.info("─── End of history ───");
    }

    /**
     * Manual trigger used by the {@code --resume} flow after the user
     * picks a session. Bypasses {@link #SKIP_PROPERTY} (which the resume
     * flow sets to suppress the welcome-handler trigger) and otherwise
     * runs the same bootstrap path with the current config values —
     * so set {@code config.getBootstrap().setSessionId(...)} and
     * {@code .setProjectId(...)} before calling.
     */
    public void triggerNow() {
        FootConfig.Bootstrap b = config.getBootstrap();
        if (b == null) {
            terminal.error("triggerNow: no vance.bootstrap config available.");
            return;
        }
        if (b.getProjectId() == null && b.getSessionId() == null) {
            terminal.error("triggerNow: no projectId/sessionId set in bootstrap.");
            return;
        }
        if (!inFlight.compareAndSet(false, true)) {
            terminal.verbose("triggerNow: bootstrap already in flight — ignoring.");
            return;
        }
        executor.submit(() -> {
            try {
                runBootstrap(b);
            } finally {
                inFlight.set(false);
            }
        });
    }

    /**
     * Sends the bootstrap envelope with a one-shot retry on transient
     * connection-dropped errors. Bootstrap is idempotent on the brain side
     * (resume vs. create is decided by sessionId/projectId, and process
     * specs are name-keyed), so re-sending after a mid-send WS recycle is
     * safe.
     *
     * <p>Race we recover from: the welcome-frame trigger runs on a separate
     * executor; between {@code ConnectionService.isOpen()} and the actual
     * {@code WebSocket.send} call the WS can be recycled by the brain (e.g.
     * tenant-authority sweep, lingering close from a previous connect).
     * {@link ConnectionService#request} surfaces this as
     * {@link IllegalStateException} — we wait briefly for the next welcome
     * to bring the connection back to {@code OPEN} and retry once.
     */
    private SessionBootstrapResponse sendBootstrap(SessionBootstrapRequest req) throws Exception {
        try {
            return connection.request(
                    MessageType.SESSION_BOOTSTRAP, req,
                    SessionBootstrapResponse.class,
                    Duration.ofSeconds(30));
        } catch (IllegalStateException e) {
            terminal.verbose("Auto-bootstrap: transient send failure ("
                    + e.getMessage() + ") — waiting briefly for reconnect, then retrying once.");
            if (!waitForOpen(Duration.ofSeconds(2))) {
                throw new IllegalStateException(
                        "Connection did not recover within 2s — use /bootstrap after reconnecting.", e);
            }
            return connection.request(
                    MessageType.SESSION_BOOTSTRAP, req,
                    SessionBootstrapResponse.class,
                    Duration.ofSeconds(30));
        }
    }

    /**
     * Polls {@link ConnectionService#isOpen()} every 100 ms up to {@code timeout}.
     * Returns true once the connection is open again, false on timeout.
     */
    private boolean waitForOpen(Duration timeout) throws InterruptedException {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (connection.isOpen()) {
                return true;
            }
            Thread.sleep(100);
        }
        return connection.isOpen();
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }
}
