package de.mhus.vance.brain.trillian;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.command.EngineCommandOutcome;
import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.command.EngineCommand;
import de.mhus.vance.brain.command.EngineCommandResult;
import de.mhus.vance.brain.trillian.nature.TrillianNatureVoid;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class TrillianCommandHandlerTest {

    private static final String TENANT = "acme";
    private static final String ACCOUNT = "_trillian-04506";

    @Mock
    TrillianInternalApi api;

    @Mock
    org.springframework.beans.factory.ObjectProvider<TrillianSessionBootstrapper> sessionBootstrapper;

    @Mock
    de.mhus.vance.shared.thinkprocess.ThinkProcessService thinkProcessService;

    @Mock
    de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry natureRegistry;

    @Mock
    TrillianActivationGate activationGate;

    @Mock
    de.mhus.vance.shared.settings.SettingService settingService;

    @InjectMocks
    TrillianCommandHandler handler;

    @BeforeEach
    void setUp() {
        when(api.findPeer("control-proc")).thenReturn(Optional.of(peer(ThinkProcessStatus.IDLE)));
        when(api.snapshotPeerState(any())).thenAnswer(inv -> {
            ThinkProcessDocument p = inv.getArgument(0);
            return new TrillianInternalApi.PeerStateSnapshot(p.getId(), p.getName(), p.getStatus(), 3L);
        });
        when(api.listTaskWorkers(any())).thenReturn(List.of());
        when(natureRegistry.resolve(any())).thenReturn(new TrillianNatureVoid(thinkProcessService));
    }

    @Test
    void info_reportsTheHeadAxisOfTheResolvedNature() {
        EngineCommandResult result = handler.handle(control(), command("info"));

        // The control carries an id the registry does not know ("0"); what
        // is shown is the axis of the Nature that actually runs.
        assertThat(control(result)).containsEntry("heads", "single");
        assertThat(result.message()).contains("single-headed");
    }

    @Test
    void disable_writesFalseIntoTheTrilliansOwnHub() {
        EngineCommandResult result = handler.handle(wiredControl(), command("disable"));

        verify(settingService).setBooleanValue(TENANT, "project", "_user_" + ACCOUNT, "trillian.enabled", false);
        assertThat(result.message()).contains("trillian.enabled = false").contains("//trillian stop");
    }

    @Test
    void enable_removesTheHubEntryInsteadOfOverridingOuterScopes() {
        EngineCommandResult result = handler.handle(wiredControl(), command("enable"));

        verify(settingService).delete(TENANT, "project", "_user_" + ACCOUNT, "trillian.enabled");
        verify(settingService, never()).setBooleanValue(any(), any(), any(), any(), anyBoolean());
        assertThat(result.message()).contains("still switched off");
    }

    @Test
    void enabled_onlyReads() {
        when(activationGate.loopsEnabled(eq(TENANT), eq(ACCOUNT), any())).thenReturn(true);

        EngineCommandResult result = handler.handle(wiredControl(), command("enabled"));

        assertThat(result.message()).isEqualTo("trillian.enabled = true.");
        verifyNoInteractions(settingService);
    }

    @Test
    void handlerDoesNotUseTheAddressedLane() {
        // Everything it does targets the peer. Queueing behind Control's
        // turn would make info useless during a hang and stop useless
        // against the thing it should interrupt.
        assertThat(handler.runsOnLane()).isFalse();
    }

    @Test
    void bareCommand_defaultsToInfo() {
        EngineCommandResult result = handler.handle(control(), command(""));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.OK);
        assertThat(value(result)).containsKeys("control", "worker", "workers");
    }

    @Test
    void info_reportsTheGeneratedAccountName() {
        EngineCommandResult result = handler.handle(control(), command("info"));

        // The name is generated per session and appeared only in the log —
        // needing it is exactly why this command exists.
        assertThat(worker(result)).containsEntry("account", ACCOUNT);
    }

    @Test
    void info_reportsWorkerStatusAndInboxDepth() {
        EngineCommandResult result = handler.handle(control(), command("info"));

        assertThat(worker(result)).containsEntry("status", "IDLE").containsEntry("pendingInbox", 3L);
        assertThat(result.message()).contains(ACCOUNT).contains("inbox 3");
    }

    @Test
    void info_listsSpawnedWorkersWithTheirTargetProject() {
        when(api.listTaskWorkers(any()))
                .thenReturn(List.of(taskWorkerSnapshot("count-md", "test1", ThinkProcessStatus.RUNNING)));

        EngineCommandResult result = handler.handle(control(), command("info"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> workers =
                (List<Map<String, Object>>) value(result).get("workers");
        // The loop itself is not a task worker; the target project is what
        // makes a cross-project spawn visible at a glance.
        assertThat(workers).hasSize(1);
        assertThat(workers.get(0))
                .containsEntry("name", "count-md")
                .containsEntry("projectId", "test1")
                .containsEntry("status", "RUNNING");
    }

    @Test
    void info_rendersTheTaskWorkersTheApiReports() {
        when(api.listTaskWorkers(any()))
                .thenReturn(List.of(taskWorkerSnapshot("live-one", "test1", ThinkProcessStatus.RUNNING)));

        EngineCommandResult result = handler.handle(control(), command("info"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> workers =
                (List<Map<String, Object>>) value(result).get("workers");
        // Which processes count as task workers is TrillianInternalApi's
        // contract (the loop itself and closed ones are filtered there);
        // the command renders what it gets.
        assertThat(workers)
                .singleElement()
                .satisfies(w -> assertThat(w)
                        .containsEntry("name", "live-one")
                        .containsEntry("engine", "frankie")
                        .containsKey("age"));
    }

    @Test
    void stop_pausesThroughTheSharedApi() {
        when(api.pausePeer(any())).thenReturn(ThinkProcessStatus.PAUSED);

        EngineCommandResult result = handler.handle(control(), command("stop"));

        // Same call the user_stop tool makes — one implementation, two
        // entrances.
        verify(api).pausePeer(any());
        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.OK);
        assertThat(result.message()).contains("PAUSED");
    }

    @Test
    void stop_saysThatSpawnedWorkersKeepRunning() {
        when(api.pausePeer(any())).thenReturn(ThinkProcessStatus.PAUSED);

        EngineCommandResult result = handler.handle(control(), command("stop"));

        // Pausing the loop does not reach into workers already running —
        // silently implying otherwise would be the worse failure.
        assertThat(result.message()).contains("keep running");
    }

    @Test
    void continueCommand_resumesThroughTheSharedApi() {
        when(api.resumePeer(any())).thenReturn(ThinkProcessStatus.IDLE);

        assertThat(handler.handle(control(), command("continue")).outcome()).isEqualTo(EngineCommandOutcome.OK);
        verify(api).resumePeer(any());
    }

    @Test
    void resumeIsAnAliasForContinue() {
        when(api.resumePeer(any())).thenReturn(ThinkProcessStatus.IDLE);

        handler.handle(control(), command("resume"));

        verify(api).resumePeer(any());
    }

    // ──── attr ──────────────────────────────────────────────────────────

    @Test
    void attr_listsWhatTheWorkerCarries() {
        EngineCommandResult result = handler.handle(control(), command("attr"));

        @SuppressWarnings("unchecked")
        Map<String, Object> attrs = (Map<String, Object>) value(result).get("attributes");
        assertThat(attrs).containsEntry("persona", "dry Swabian");
        assertThat(result.message()).contains("persona");
    }

    @Test
    void attr_setTakesTheRestOfTheLineAsValue() {
        when(api.setPeerAttribute(any(), any(), any())).thenReturn(true);

        handler.handle(control(), command("attr set persona a dry Swabian who mumbles"));

        // No quoting for a value that is a sentence — the common case.
        verify(api).setPeerAttribute("control-proc", "persona", "a dry Swabian who mumbles");
    }

    @Test
    void attr_setGoesThroughTheSameApiAsTheTool() {
        when(api.setPeerAttribute(any(), any(), any())).thenReturn(true);

        assertThat(handler.handle(control(), command("attr set lang de")).outcome())
                .isEqualTo(EngineCommandOutcome.OK);
        // user_attr_set writes the same map through the same call, so a
        // value set by hand is indistinguishable from one Control set.
        verify(api).setPeerAttribute("control-proc", "lang", "de");
    }

    @Test
    void attr_setWithoutValue_explainsUsage() {
        EngineCommandResult result = handler.handle(control(), command("attr set persona"));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.ERROR);
        assertThat(result.message()).contains("attr set <name> <value>");
        verify(api, never()).setPeerAttribute(any(), any(), any());
    }

    @Test
    void attr_deleteReportsWhetherAnythingWasThere() {
        when(api.removePeerAttribute("control-proc", "gone")).thenReturn(false);
        when(api.removePeerAttribute("control-proc", "persona")).thenReturn(true);

        assertThat(handler.handle(control(), command("attr del gone")).message())
                .contains("was not set");
        assertThat(handler.handle(control(), command("attr del persona")).message())
                .contains("Removed");
    }

    @Test
    void attr_clearReportsTheCount() {
        when(api.clearPeerAttributes("control-proc")).thenReturn(3);

        assertThat(handler.handle(control(), command("attr clear")).message()).contains("3");
    }

    @Test
    void attr_unknownSubcommand_listsWhatExists() {
        EngineCommandResult result = handler.handle(control(), command("attr frobnicate"));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.ERROR);
        assertThat(result.message()).contains("set").contains("del").contains("clear");
    }

    // ──── queue ─────────────────────────────────────────────────────────

    @Test
    void queue_listsWhatIsWaitingWithItsKind() {
        when(api.listPending("worker-proc"))
                .thenReturn(List.of(request("t-1", "count the markdown docs"), done("t-0")));

        EngineCommandResult result = handler.handle(control(), command("queue"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows =
                (List<Map<String, Object>>) value(result).get("pending");
        assertThat(rows).hasSize(2);
        assertThat(rows.get(0))
                .containsEntry("kind", "task_request")
                .containsEntry("taskId", "t-1")
                .containsEntry("description", "count the markdown docs");
        assertThat(rows.get(1)).containsEntry("kind", "task_done");
    }

    @Test
    void queue_separatesWaitingTasksFromOtherMessages() {
        when(api.listPending("worker-proc")).thenReturn(List.of(request("t-1", "a"), request("t-2", "b"), done("t-0")));

        EngineCommandResult result = handler.handle(control(), command("queue"));

        // A depth of 3 says nothing about whether anything is still to be
        // started — this does.
        assertThat(result.message()).contains("2 waiting task(s)").contains("1 other");
    }

    @Test
    void queue_abbreviatesLongDescriptions() {
        when(api.listPending("worker-proc")).thenReturn(List.of(request("t-1", "x".repeat(200))));

        EngineCommandResult result = handler.handle(control(), command("queue"));

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> rows =
                (List<Map<String, Object>>) value(result).get("pending");
        assertThat((String) rows.get(0).get("description")).hasSizeLessThan(85).endsWith("...");
    }

    // ──── task ──────────────────────────────────────────────────────────

    @Test
    void task_queuesThroughTheSharedApi() {
        when(api.enqueueTask(any(), any(), any())).thenReturn(Optional.of("t-9"));

        EngineCommandResult result = handler.handle(control(), command("task count all markdown docs"));

        // Same call task_enqueue makes, so a hand-raised task is
        // indistinguishable from one Control raised.
        verify(api).enqueueTask(eq("control-proc"), any(), eq("count all markdown docs"));
        assertThat(result.message()).contains("t-9");
    }

    @Test
    void task_withoutDescription_explainsUsage() {
        EngineCommandResult result = handler.handle(control(), command("task"));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.ERROR);
        assertThat(result.message()).contains("//trillian task <description>");
        verify(api, never()).enqueueTask(any(), any(), any());
    }

    @Test
    void task_dispatchFailure_isReported() {
        when(api.enqueueTask(any(), any(), any())).thenReturn(Optional.empty());

        assertThat(handler.handle(control(), command("task do a thing")).outcome())
                .isEqualTo(EngineCommandOutcome.ERROR);
    }

    // ──── clear ─────────────────────────────────────────────────────────

    @Test
    void clear_dropsWaitingTasksButKeepsResults() {
        when(api.clearPending("worker-proc", true)).thenReturn(new TrillianInternalApi.ClearResult(2, 2, 0));

        EngineCommandResult result = handler.handle(control(), command("clear"));

        // Dropping a task_done would lose work that already happened —
        // the loop never learns the outcome and the task stays open.
        verify(api).clearPending("worker-proc", true);
        assertThat(result.message()).contains("2 waiting task(s)").contains("left in place");
    }

    @Test
    void clearAll_dropsEverythingAndSaysSo() {
        when(api.clearPending("worker-proc", false)).thenReturn(new TrillianInternalApi.ClearResult(3, 2, 1));

        EngineCommandResult result = handler.handle(control(), command("clear all"));

        verify(api).clearPending("worker-proc", false);
        assertThat(result.message()).contains("results included");
        assertThat(value(result)).containsEntry("other", 1);
    }

    @Test
    void withoutAPairedWorker_everySubcommandRefuses() {
        when(api.findPeer("control-proc")).thenReturn(Optional.empty());

        EngineCommandResult result = handler.handle(control(), command("stop"));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.ERROR);
        verify(api, never()).pausePeer(any());
    }

    @Test
    void aGatedLoop_saysWhyThereIsNoWorkingSide() {
        // The pair is a Trillian-Control whose loop a gate held back — not a
        // session without Trillian.
        when(api.findPeer("control-proc")).thenReturn(Optional.empty());
        ThinkProcessDocument gated = control();
        gated.setThinkEngine(TrillianSessionBootstrapper.CONTROL_ENGINE_NAME);
        gated.setEngineParamOverrides(new java.util.LinkedHashMap<>(
                java.util.Map.of(TrillianSessionBootstrapper.PARAM_GATE_DENIED, "model 'x:y' is not approved")));
        when(thinkProcessService.findById("control-proc")).thenReturn(Optional.of(gated));

        EngineCommandResult result = handler.handle(gated, command("info"));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.ERROR);
        assertThat(result.message()).contains("not approved");
    }

    @Test
    void unknownSubcommand_listsWhatExists() {
        EngineCommandResult result = handler.handle(control(), command("explode"));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.ERROR);
        assertThat(result.message()).contains("info").contains("stop").contains("clear");
        verify(api, never()).pausePeer(any());
    }

    @Test
    void pauseFailure_isReportedNotThrown() {
        when(api.pausePeer(any())).thenThrow(new IllegalStateException("lane wedged"));

        EngineCommandResult result = handler.handle(control(), command("stop"));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.ERROR);
        assertThat(result.message()).contains("lane wedged");
    }

    // ──── helpers ───────────────────────────────────────────────────────

    private static TrillianInternalApi.PendingEntry request(String taskId, String description) {
        return new TrillianInternalApi.PendingEntry(
                "m-" + taskId, TrillianInternalApi.TASK_EVENT_REQUEST, taskId, description, java.time.Instant.now());
    }

    private static TrillianInternalApi.PendingEntry done(String taskId) {
        return new TrillianInternalApi.PendingEntry(
                "m-" + taskId, TrillianInternalApi.TASK_EVENT_DONE, taskId, "finished", java.time.Instant.now());
    }

    private static <T> T eq(T value) {
        return org.mockito.ArgumentMatchers.eq(value);
    }

    private static EngineCommand command(String text) {
        return new EngineCommand("trillian", Map.of("text", text));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> value(EngineCommandResult result) {
        return (Map<String, Object>) result.value();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> control(EngineCommandResult result) {
        return (Map<String, Object>) value(result).get("control");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> worker(EngineCommandResult result) {
        return (Map<String, Object>) value(result).get("worker");
    }

    private static ThinkProcessDocument control() {
        ThinkProcessDocument doc = new ThinkProcessDocument();
        doc.setId("control-proc");
        doc.setTenantId(TENANT);
        doc.setSessionId("sess-control");
        doc.setProjectId("trillian-test");
        doc.setStatus(ThinkProcessStatus.IDLE);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(TrillianSessionBootstrapper.PARAM_NATURE, "0");
        doc.setEngineParams(params);
        return doc;
    }

    private static ThinkProcessDocument wiredControl() {
        ThinkProcessDocument control = control();
        control.setThinkEngine(TrillianSessionBootstrapper.CONTROL_ENGINE_NAME);
        Map<String, Object> params = new java.util.LinkedHashMap<>();
        if (control.getEngineParams() != null) params.putAll(control.getEngineParams());
        params.put(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME, ACCOUNT);
        control.setEngineParams(params);
        return control;
    }

    private static ThinkProcessDocument peer(ThinkProcessStatus status) {
        ThinkProcessDocument doc = new ThinkProcessDocument();
        doc.setId("worker-proc");
        doc.setName("trillian-user-loop");
        doc.setTenantId(TENANT);
        doc.setSessionId("sess-worker");
        doc.setProjectId("trillian-test");
        doc.setStatus(status);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put(TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME, ACCOUNT);
        params.put(TrillianInternalApi.PARAM_ATTRIBUTES, new LinkedHashMap<>(Map.of("persona", "dry Swabian")));
        doc.setEngineParams(params);
        return doc;
    }

    private static TrillianInternalApi.TaskWorkerSnapshot taskWorkerSnapshot(
            String name, String projectId, ThinkProcessStatus status) {
        return new TrillianInternalApi.TaskWorkerSnapshot(
                name, "w-" + name, projectId, status, "frankie", java.time.Instant.now());
    }
}
