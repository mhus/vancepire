package de.mhus.vance.brain.ursahooks;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.action.TriggerAction;
import de.mhus.vance.api.action.TriggerKind;
import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.api.ursahooks.UrsaHookSource;
import de.mhus.vance.brain.action.ActionExecutorRegistry;
import de.mhus.vance.brain.action.ActionResult;
import de.mhus.vance.brain.action.TriggerContext;
import de.mhus.vance.brain.project.ProjectActivityTracker;
import de.mhus.vance.brain.ursa.UrsaQuotaService;
import de.mhus.vance.brain.ursa.UrsaRateLimiter;
import de.mhus.vance.brain.ursa.UrsaSkipNotices;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A hook that is over its limit is skipped before it runs, and the skip shows up in the activity feed. */
class UrsaHookDispatcherLimitsTest {

    private final UrsaHookRegistry registry = mock(UrsaHookRegistry.class);
    private final ActionExecutorRegistry actions = mock(ActionExecutorRegistry.class);
    private final MegadodoService megadodo = mock(MegadodoService.class);
    private UrsaHookDispatcher dispatcher;

    private static UrsaHookDef hook(Integer rate) {
        return new UrsaHookDef(
                "h",
                UrsaHookEventName.PROCESS_COMPLETED,
                UrsaHookSource.PROJECT,
                true,
                null,
                Duration.ofSeconds(5),
                rate, /*maxConcurrent*/
                0,
                null,
                "script: x\n",
                "mike",
                false,
                new TriggerAction.Workflow("wf", null, null),
                /*createdAt*/ null);
    }

    private void start(UrsaHookDef def, int defaultRate) {
        when(registry.hooksFor("t", "p", UrsaHookEventName.PROCESS_COMPLETED)).thenReturn(List.of(def));
        when(actions.execute(any(), any(TriggerContext.class), eq(TriggerKind.HOOK)))
                .thenReturn(ActionResult.success(null));
        UrsaHookLimits limits = new UrsaHookLimits(new UrsaRateLimiter(), defaultRate, 0, new UrsaSkipNotices());
        dispatcher = new UrsaHookDispatcher(
                registry,
                actions,
                mock(SessionService.class),
                megadodo,
                mock(ProjectActivityTracker.class),
                limits,
                new UrsaQuotaService(mock(SettingService.class)));
    }

    private static UrsaHookFireableEvent event() {
        return UrsaHookFireableEvent.of("t", "p", UrsaHookEventName.PROCESS_COMPLETED, Map.of());
    }

    @AfterEach
    void stop() throws Exception {
        if (dispatcher != null) dispatcher.destroy();
    }

    @Test
    void fireOverTheRateLimitIsSkippedNotRun() {
        start(hook(1), 60);

        dispatcher.dispatch(event());
        dispatcher.dispatch(event());
        dispatcher.dispatch(event());

        verify(actions, timeout(2000).times(1)).execute(any(), any(TriggerContext.class), eq(TriggerKind.HOOK));
        // One notice for the burst of skips, not one per skip.
        verify(megadodo, timeout(2000).times(1)).hookRunSkipped(eq("t"), eq("p"), eq("h"), anyString(), anyString());
    }

    @Test
    void aHookWithinItsLimitRunsEveryTimeAndReportsNothing() {
        start(hook(null), 60);

        dispatcher.dispatch(event());
        dispatcher.dispatch(event());

        verify(actions, timeout(2000).times(2)).execute(any(), any(TriggerContext.class), eq(TriggerKind.HOOK));
        verify(megadodo, never()).hookRunSkipped(anyString(), anyString(), anyString(), anyString(), any());
    }
}
