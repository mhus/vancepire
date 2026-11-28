package de.mhus.vance.aitest;

import de.mhus.vance.brain.session.SessionChatBootstrapper;
import de.mhus.vance.brain.session.SessionLifecycleService;
import de.mhus.vance.brain.trillian.TrillianSessionBootstrapper;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import java.util.List;
import org.bson.Document;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Shared scaffolding for the Trillian end-to-end tests: boots a
 * Trillian-Control session from a recipe through the real
 * {@link SessionChatBootstrapper} → {@link TrillianSessionBootstrapper}
 * path and exposes the pair the bootstrap wires (account, home, loop
 * session, loop process).
 *
 * <p>Everything here is the same code the foot's {@code /session-create}
 * runs — the tests skip only the foot transport, not the brain logic.
 */
abstract class AbstractTrillianE2ETest extends AbstractAiTest {

    protected static final String USER = "mara";

    @Autowired
    protected ProjectService projectService;

    @Autowired
    protected SessionService sessionService;

    @Autowired
    protected ThinkProcessService thinkProcessService;

    @Autowired
    protected SessionChatBootstrapper sessionChatBootstrapper;

    @Autowired
    protected TrillianSessionBootstrapper trillianSessionBootstrapper;

    @Autowired
    protected SessionLifecycleService sessionLifecycleService;

    @Autowired
    protected UserService userService;

    /** The wired pair plus the names the bootstrap minted. */
    protected record Pair(
            String account,
            String home,
            SessionDocument control,
            ThinkProcessDocument controlProcess,
            String loopSessionId,
            String loopId) {}

    /**
     * Creates a project, a control session in it, and lets the real
     * bootstrap mint the account, the home and the user-loop pair.
     */
    protected Pair bootstrap(String projectName, String recipe) {
        ProjectDocument project = projectService.create(TENANT, projectName, null, null, null);
        SessionDocument control = sessionService.create(
                TENANT, USER, project.getName(), "Trillian E2E", "default", "e2e", "e2e-" + projectName);
        ThinkProcessDocument controlProcess =
                sessionChatBootstrapper.ensureChatProcess(control, null, recipe).orElseThrow();
        controlProcess = thinkProcessService.findById(controlProcess.getId()).orElseThrow();
        String account = param(controlProcess, TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME);
        String loopSessionId = param(controlProcess, TrillianSessionBootstrapper.PARAM_PEER_SESSION_ID);
        String loopId = param(controlProcess, TrillianSessionBootstrapper.PARAM_PEER_PROCESS_ID);
        return new Pair(
                account, HomeBootstrapService.hubProjectName(account), control, controlProcess, loopSessionId, loopId);
    }

    protected static String param(ThinkProcessDocument process, String key) {
        Object v = process.getEngineParams() == null
                ? null
                : process.getEngineParams().get(key);
        return v == null ? null : v.toString();
    }

    protected long chatCount(String sessionId) {
        return mongo.getCollection("chat_messages")
                .countDocuments(com.mongodb.client.model.Filters.eq("sessionId", sessionId));
    }

    protected List<Document> chatLines(String sessionId) {
        return findAll("chat_messages", com.mongodb.client.model.Filters.eq("sessionId", sessionId));
    }
}
