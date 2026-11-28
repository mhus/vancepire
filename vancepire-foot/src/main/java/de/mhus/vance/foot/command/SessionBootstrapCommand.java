package de.mhus.vance.foot.command;

import de.mhus.vance.api.thinkprocess.BootstrappedProcess;
import de.mhus.vance.api.thinkprocess.ProcessSpec;
import de.mhus.vance.api.thinkprocess.SessionBootstrapRequest;
import de.mhus.vance.api.thinkprocess.SessionBootstrapResponse;
import de.mhus.vance.api.ws.ErrorData;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.Profiles;
import de.mhus.vance.foot.config.FootConfig;
import de.mhus.vance.foot.connection.BrainException;
import de.mhus.vance.foot.connection.ConnectionService;
import de.mhus.vance.foot.session.SessionService;
import de.mhus.vance.foot.ui.ChatTerminal;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * {@code /session-bootstrap} — atomic session-or-process setup in one round-trip.
 * Combines {@code session-create}/{@code session-resume} with one or more
 * {@code process-create}s and an optional initial chat message.
 *
 * <h2>Syntax</h2>
 * <pre>
 *   /session-bootstrap &lt;projectId&gt; &lt;recipe&gt;[:name] [more...] [-- &lt;initial message&gt;]
 *   /session-bootstrap @&lt;sessionId&gt; &lt;recipe&gt;[:name] [more...] [-- &lt;initial message&gt;]
 * </pre>
 *
 * <p>Examples:
 * <ul>
 *   <li>{@code /session-bootstrap instant-hole ford} —
 *       new session in instant-hole, spawn the {@code ford} recipe</li>
 *   <li>{@code /session-bootstrap instant-hole ford marvin -- Hallo Bots} —
 *       new session, two processes, initial message steered to the first</li>
 *   <li>{@code /session-bootstrap @sess_xyz analyze:bot1} —
 *       resume session, ensure a {@code bot1} (recipe analyze) exists</li>
 * </ul>
 *
 * <p>The active process is set automatically — to the steered process if an
 * initial message was sent, otherwise to the first created process.
 */
@Component
public class SessionBootstrapCommand implements SlashCommand {

    private final ConnectionService connection;
    private final SessionService sessions;
    private final ChatTerminal terminal;
    private final FootConfig config;

    public SessionBootstrapCommand(
            ConnectionService connection, SessionService sessions, ChatTerminal terminal, FootConfig config) {
        this.connection = connection;
        this.sessions = sessions;
        this.terminal = terminal;
        this.config = config;
    }

    @Override
    public String name() {
        return "session-bootstrap";
    }

    @Override
    public String description() {
        return "Create-or-resume session + ensure processes + optional first message.";
    }

    @Override
    public void execute(List<String> args) throws Exception {
        if (args.isEmpty()) {
            printUsage();
            return;
        }
        int sepIdx = args.indexOf("--");
        List<String> rawHead = sepIdx == -1 ? args : args.subList(0, sepIdx);
        @Nullable
        String initialMessage = sepIdx == -1
                ? null
                : String.join(" ", args.subList(sepIdx + 1, args.size())).trim();
        if (initialMessage != null && initialMessage.isEmpty()) {
            initialMessage = null;
        }

        // Pull the takeover flag out of the head tokens so it isn't parsed as
        // a process spec. On resume (@sessionId) it steals a session held by
        // another live connection of the same user; ignored on create.
        boolean takeoverFlag = rawHead.stream().anyMatch(SessionBootstrapCommand::isTakeoverToken);
        List<String> head = rawHead.stream().filter(t -> !isTakeoverToken(t)).toList();

        if (head.size() < 2) {
            printUsage();
            return;
        }

        String target = head.get(0);
        @Nullable String projectId;
        @Nullable String sessionId;
        if (target.startsWith("@")) {
            sessionId = target.substring(1);
            projectId = null;
            if (sessionId.isEmpty()) {
                terminal.error("Empty session id after '@'.");
                return;
            }
        } else {
            projectId = target;
            sessionId = null;
        }

        List<ProcessSpec> specs = new ArrayList<>();
        for (String token : head.subList(1, head.size())) {
            int colon = token.indexOf(':');
            String recipe = colon < 0 ? token : token.substring(0, colon);
            String processName = colon < 0 ? token : token.substring(colon + 1);
            if (recipe.isEmpty() || processName.isEmpty()) {
                terminal.error("Invalid process spec: '" + token + "' — expected <recipe> or <recipe>:<name>.");
                return;
            }
            specs.add(ProcessSpec.builder().recipe(recipe).name(processName).build());
        }

        // Daemons have no user to confirm with → auto-takeover on resume.
        boolean daemon = Profiles.DAEMON.equals(config.getClient().getProfile());
        boolean takeover = takeoverFlag || daemon;

        SessionBootstrapRequest request = SessionBootstrapRequest.builder()
                .projectId(projectId)
                .sessionId(sessionId)
                .processes(specs)
                .initialMessage(initialMessage)
                .takeover(takeover)
                .build();
        SessionBootstrapResponse response;
        try {
            response = connection.request(
                    MessageType.SESSION_BOOTSTRAP, request, SessionBootstrapResponse.class, Duration.ofSeconds(30));
        } catch (BrainException e) {
            if (e.getErrorCode() == 409
                    && ErrorData.REASON_SESSION_BOUND_ELSEWHERE.equals(e.getReason())
                    && sessionId != null) {
                terminal.error("Session '" + sessionId + "' is open in another connection "
                        + "of yours. Re-run with --takeover to take it over here:");
                terminal.info("    /session-bootstrap @" + sessionId + " … --takeover");
                return;
            }
            throw e;
        }

        sessions.bind(response.getSessionId(), response.getProjectId());
        terminal.info((response.isSessionCreated() ? "Session created: " : "Session resumed: ")
                + response.getSessionId() + " (project=" + response.getProjectId() + ")");
        for (BootstrappedProcess p : response.getProcessesCreated()) {
            terminal.info("  + process created: " + p.getName() + " (engine=" + p.getEngine() + ", status="
                    + p.getStatus() + ")");
        }
        for (BootstrappedProcess p : response.getProcessesSkipped()) {
            terminal.info("  ° process skipped (already exists): " + p.getName() + " (engine=" + p.getEngine() + ")");
        }

        @Nullable String active = response.getSteeredProcessName();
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
    }

    private void printUsage() {
        terminal.error("Usage: /session-bootstrap <projectId>|@<sessionId> <recipe>[:name] "
                + "[more...] [--takeover] [-- <initial message>]");
    }

    private static boolean isTakeoverToken(String arg) {
        return "--takeover".equals(arg) || "-t".equals(arg) || "takeover".equalsIgnoreCase(arg);
    }
}
