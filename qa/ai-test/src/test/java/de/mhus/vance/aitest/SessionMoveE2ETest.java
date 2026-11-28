package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.api.thinkprocess.PromptMode;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.session.SessionMoveService;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.memory.MemoryDocument;
import de.mhus.vance.shared.memory.MemoryKind;
import de.mhus.vance.shared.memory.MemoryService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.session.SessionDocument;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.sessiongroup.SessionGroupDocument;
import de.mhus.vance.shared.sessiongroup.SessionGroupService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end coverage for {@link SessionMoveService} against the real shared
 * persistence layer (Mongo testcontainer, no LLM): a session with a chat
 * process, a session-scoped memory and a group membership is moved into
 * another project, and the retarget + (deliberately lossy) cleanup is
 * verified. Plus the guard rejections. See {@code planning/archive/session-move.md}.
 */
@Tag("it")
class SessionMoveE2ETest extends AbstractAiTest {

    private static final String USER = "wile.coyote";
    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired private SessionMoveService moveService;
    @Autowired private SessionService sessionService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private ChatMessageService chatMessageService;
    @Autowired private MemoryService memoryService;
    @Autowired private SessionGroupService sessionGroupService;
    @Autowired private ProjectService projectService;

    @Test
    void move_retargetsSessionAndProcesses_dropsMemory_clearsGroup() {
        Fixture f = fixture();

        SessionMoveService.MoveResult r = moveService.move(TENANT, f.sessionId, f.toProject);

        assertThat(r.fromProjectId()).isEqualTo(f.fromProject);
        assertThat(r.toProjectId()).isEqualTo(f.toProject);
        assertThat(r.processesRetargeted()).isEqualTo(1);
        // Only the ephemeral ARCHIVED_CHAT is dropped; the INSIGHT survives.
        assertThat(r.memoriesDeleted()).isEqualTo(1);
        assertThat(r.groupsCleared()).isEqualTo(1);

        // Session + its process now live in the target project.
        assertThat(sessionService.findBySessionId(f.sessionId).orElseThrow().getProjectId())
                .isEqualTo(f.toProject);
        assertThat(thinkProcessService.findById(f.procId).orElseThrow().getProjectId())
                .isEqualTo(f.toProject);

        // Chat history is untouched (no projectId on chat messages).
        assertThat(chatMessageService.history(TENANT, f.sessionId, f.procId))
                .extracting(ChatMessageDocument::getContent)
                .containsExactly("hello");

        // Ephemeral working memory is dropped, but the knowledge-graph INSIGHT
        // is preserved (it must not dangle relations); group membership cleared.
        assertThat(memoryService.listBySession(TENANT, f.sessionId))
                .extracting(MemoryDocument::getKind)
                .containsExactly(MemoryKind.INSIGHT);
        List<SessionGroupDocument> groups = sessionGroupService.list(TENANT, f.fromProject, USER);
        assertThat(groups).hasSize(1);
        assertThat(groups.get(0).getSessionIds()).doesNotContain(f.sessionId);
    }

    @Test
    void move_runningProcess_throwsBusy_andLeavesSessionInSource() {
        Fixture f = fixture();
        thinkProcessService.updateStatus(f.procId, ThinkProcessStatus.RUNNING);

        assertThatThrownBy(() -> moveService.move(TENANT, f.sessionId, f.toProject))
                .isInstanceOf(SessionMoveService.SessionBusyException.class);

        assertThat(sessionService.findBySessionId(f.sessionId).orElseThrow().getProjectId())
                .isEqualTo(f.fromProject);
    }

    @Test
    void move_sameProject_throwsSameProject() {
        Fixture f = fixture();

        assertThatThrownBy(() -> moveService.move(TENANT, f.sessionId, f.fromProject))
                .isInstanceOf(SessionMoveService.SameProjectException.class);
    }

    @Test
    void move_targetProjectMissing_throwsTargetNotFound() {
        Fixture f = fixture();

        assertThatThrownBy(() -> moveService.move(TENANT, f.sessionId, "no-such-project-" + SEQ.get()))
                .isInstanceOf(SessionMoveService.TargetProjectNotFoundException.class);
    }

    // ── fixture ──────────────────────────────────────────────────────────

    private record Fixture(
            String fromProject, String toProject, String sessionId, String procId) {}

    /**
     * A fresh source + target project, a bootstrapped session in the source
     * with one chat message, one session-scoped memory and one group it
     * belongs to. Unique names per call so tests don't collide.
     */
    private Fixture fixture() {
        int n = SEQ.incrementAndGet();
        String from = "move-src-" + n + "-" + System.currentTimeMillis();
        String to = "move-dst-" + n + "-" + System.currentTimeMillis();
        projectService.create(TENANT, from, "From", null, null);
        projectService.create(TENANT, to, "To", null, null);

        SessionDocument s = sessionService.create(
                TENANT, USER, from, "Wile", "web", "", "test", false);
        String sid = s.getSessionId();
        ThinkProcessDocument proc = thinkProcessService.create(
                TENANT, from, sid, CHAT_PROCESS_NAME, "arthur", null, null, null,
                null, null, "arthur", null, PromptMode.APPEND, null);
        sessionService.setChatProcessId(sid, proc.getId());
        sessionService.markBootstrapped(sid);

        chatMessageService.append(ChatMessageDocument.builder()
                .tenantId(TENANT).sessionId(sid).thinkProcessId(proc.getId())
                .role(ChatRole.USER).content("hello").build());

        memoryService.save(MemoryDocument.builder()
                .tenantId(TENANT).projectId(from).sessionId(sid)
                .thinkProcessId(proc.getId()).kind(MemoryKind.ARCHIVED_CHAT)
                .content("session memory").build());
        // A knowledge-graph INSIGHT that carries the sessionId — must survive
        // the move/delete cleanup (see planning/archive/session-move.md §8 fix).
        memoryService.save(MemoryDocument.builder()
                .tenantId(TENANT).projectId(from).sessionId(sid)
                .thinkProcessId(proc.getId()).kind(MemoryKind.INSIGHT)
                .content("promoted insight").build());

        sessionGroupService.create(TENANT, from, USER, "grp-" + n, "Group");
        sessionGroupService.assign(TENANT, from, USER, sid, "grp-" + n);

        return new Fixture(from, to, sid, proc.getId());
    }
}
