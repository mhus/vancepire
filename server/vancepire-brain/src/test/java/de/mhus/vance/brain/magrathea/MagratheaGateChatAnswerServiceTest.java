package de.mhus.vance.brain.magrathea;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.MaximegalonStatus;
import de.mhus.vance.api.inbox.MaximegalonType;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.api.magrathea.MagratheaTaskRunStatus;
import de.mhus.vance.api.magrathea.MagratheaTaskStatus;
import de.mhus.vance.api.magrathea.MagratheaTaskType;
import de.mhus.vance.brain.permission.SecurityContextFactory;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.magrathea.MagratheaTaskDocument;
import de.mhus.vance.shared.magrathea.MagratheaTaskService;
import de.mhus.vance.shared.permission.PermissionService;
import de.mhus.vance.shared.permission.SecurityContext;
import de.mhus.vance.shared.session.SessionService;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class MagratheaGateChatAnswerServiceTest {

    private final MagratheaTaskService taskService = mock(MagratheaTaskService.class);
    private final MaximegalonService inboxItemService = mock(MaximegalonService.class);
    private final SecurityContextFactory securityContexts = mock(SecurityContextFactory.class);
    private final PermissionService permissionService = mock(PermissionService.class);

    private final MagratheaGateChatAnswerService service =
            new MagratheaGateChatAnswerService(taskService, inboxItemService, securityContexts, permissionService);

    @BeforeEach
    void allowByDefault() {
        when(securityContexts.forToolSubject(any(), any()))
                .thenAnswer(inv -> SecurityContext.user(inv.getArgument(1), inv.getArgument(0), List.of()));
        when(permissionService.check(any(), any(), any())).thenReturn(true);
    }

    private static MagratheaTaskDocument waitingTask() {
        return MagratheaTaskDocument.builder()
                .id("task-1")
                .tenantId("t")
                .projectId("p")
                .workflowRunId("run-1")
                .stateName("ask")
                .taskType(MagratheaTaskType.GATE_TASK)
                .status(MagratheaTaskStatus.CLAIMED)
                .runStatus(MagratheaTaskRunStatus.WAITING_INBOX)
                .inboxItemId("item-1")
                .build();
    }

    private static MaximegalonDocument pendingItem(MaximegalonType type, Map<String, Object> payload) {
        return MaximegalonDocument.builder()
                .id("item-1")
                .tenantId("t")
                .type(type)
                .status(MaximegalonStatus.PENDING)
                .title("ok?")
                .payload(payload)
                .build();
    }

    @Test
    void tryAnswer_readableApproval_writesTheInboxAnswer() {
        when(taskService.findByRun("run-1")).thenReturn(List.of(waitingTask()));
        when(inboxItemService.findById("t", "item-1"))
                .thenReturn(Optional.of(pendingItem(MaximegalonType.APPROVAL, Map.of())));

        boolean answered = service.tryAnswer("t", "run-1", "ja", "alice");

        assertThat(answered).isTrue();
        ArgumentCaptor<AnswerPayload> captor = ArgumentCaptor.forClass(AnswerPayload.class);
        verify(inboxItemService).answer(eq("t"), eq("item-1"), captor.capture(), eq(ResolvedBy.USER));
        assertThat(captor.getValue().getValue()).containsEntry("approved", true);
    }

    @Test
    void tryAnswer_unreadableText_leavesTheGateOpen() {
        when(taskService.findByRun("run-1")).thenReturn(List.of(waitingTask()));
        when(inboxItemService.findById("t", "item-1"))
                .thenReturn(Optional.of(pendingItem(MaximegalonType.APPROVAL, Map.of())));

        boolean answered = service.tryAnswer("t", "run-1", "what would that change?", "alice");

        assertThat(answered).isFalse();
        verify(inboxItemService, never()).answer(any(), any(), any(), any());
    }

    @Test
    void tryAnswer_noWaitingGate_isANoOp() {
        when(taskService.findByRun("run-1")).thenReturn(List.of());

        assertThat(service.tryAnswer("t", "run-1", "ja", "alice")).isFalse();
        verify(inboxItemService, never()).answer(any(), any(), any(), any());
    }

    @Test
    void tryAnswer_taskWaitingOnSomethingElse_isIgnored() {
        MagratheaTaskDocument onAnAgent = MagratheaTaskDocument.builder()
                .id("task-2")
                .tenantId("t")
                .projectId("p")
                .workflowRunId("run-1")
                .stateName("work")
                .taskType(MagratheaTaskType.AGENT_TASK)
                .status(MagratheaTaskStatus.CLAIMED)
                .runStatus(MagratheaTaskRunStatus.WAITING_SUBPROCESS)
                .build();
        when(taskService.findByRun("run-1")).thenReturn(List.of(onAnAgent));

        assertThat(service.tryAnswer("t", "run-1", "ja", "alice")).isFalse();
    }

    @Test
    void tryAnswer_itemAlreadyAnswered_isIgnored() {
        // Someone used the form a moment earlier; there is nothing open.
        when(taskService.findByRun("run-1")).thenReturn(List.of(waitingTask()));
        MaximegalonDocument answered = pendingItem(MaximegalonType.APPROVAL, Map.of());
        answered.setStatus(MaximegalonStatus.ANSWERED);
        when(inboxItemService.findById("t", "item-1")).thenReturn(Optional.of(answered));

        assertThat(service.tryAnswer("t", "run-1", "ja", "alice")).isFalse();
        verify(inboxItemService, never()).answer(any(), any(), any(), any());
    }

    @Test
    void tryAnswer_speakerMayNotAnswerThatItem_leavesTheGateOpen() {
        when(taskService.findByRun("run-1")).thenReturn(List.of(waitingTask()));
        MaximegalonDocument item = pendingItem(MaximegalonType.APPROVAL, Map.of());
        item.setAssignedToUserId("marvin");
        when(inboxItemService.findById("t", "item-1")).thenReturn(Optional.of(item));
        when(permissionService.check(any(), any(), any())).thenReturn(false);

        assertThat(service.tryAnswer("t", "run-1", "ja", "trillian")).isFalse();
        verify(inboxItemService, never()).answer(any(), any(), any(), any());
    }

    @Test
    void tryAnswer_systemSpeaker_isRefusedWithoutAsking() {
        when(taskService.findByRun("run-1")).thenReturn(List.of(waitingTask()));
        when(inboxItemService.findById("t", "item-1"))
                .thenReturn(Optional.of(pendingItem(MaximegalonType.APPROVAL, Map.of())));

        assertThat(service.tryAnswer("t", "run-1", "ja", SessionService.SYSTEM_OWNER))
                .isFalse();
        verify(permissionService, never()).check(any(), any(), any());
        verify(inboxItemService, never()).answer(any(), any(), any(), any());
    }

    @Test
    void tryAnswer_decisionUsesTheDeclaredOptions() {
        when(taskService.findByRun("run-1")).thenReturn(List.of(waitingTask()));
        when(inboxItemService.findById("t", "item-1"))
                .thenReturn(Optional.of(
                        pendingItem(MaximegalonType.DECISION, Map.of("options", List.of("retry", "abort")))));

        assertThat(service.tryAnswer("t", "run-1", "abort", "alice")).isTrue();

        ArgumentCaptor<AnswerPayload> captor = ArgumentCaptor.forClass(AnswerPayload.class);
        verify(inboxItemService).answer(any(), any(), captor.capture(), any());
        assertThat(captor.getValue().getValue()).containsEntry("chosen", "abort");
    }
}
