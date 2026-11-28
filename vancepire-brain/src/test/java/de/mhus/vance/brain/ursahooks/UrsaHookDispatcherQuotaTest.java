package de.mhus.vance.brain.ursahooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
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
import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** A project with more active hooks than its quota runs the oldest ones; the rest are skipped, not changed. */
class UrsaHookDispatcherQuotaTest {

    private final UrsaHookRegistry registry = mock(UrsaHookRegistry.class);
    private final ActionExecutorRegistry actions = mock(ActionExecutorRegistry.class);
    private final MegadodoService megadodo = mock(MegadodoService.class);
    private final SettingService settings = mock(SettingService.class);
    private UrsaHookDispatcher dispatcher;

    private static UrsaHookDef hook(String name, UrsaHookSource source, boolean enabled, String createdAt) {
        return new UrsaHookDef(
                name,
                UrsaHookEventName.PROCESS_COMPLETED,
                source,
                enabled,
                null,
                Duration.ofSeconds(5), /*rate*/
                0, /*concurrent*/
                0,
                null,
                "workflow: wf\n",
                "mike",
                false,
                new TriggerAction.Workflow("wf-" + name, null, null),
                createdAt == null ? null : Instant.parse(createdAt));
    }

    private void start(int hookQuota, UrsaHookDef... defs) {
        when(settings.getIntValue(
                        eq("t"),
                        eq(SettingService.SCOPE_PROJECT),
                        eq("_tenant"),
                        eq("ursa.quota.hook.maxActive"),
                        anyInt()))
                .thenReturn(hookQuota);
        when(registry.hooksFor("t", "p", UrsaHookEventName.PROCESS_COMPLETED)).thenReturn(List.of(defs));
        when(registry.allFor("t", "p")).thenReturn(List.of(defs));
        when(actions.execute(any(), any(TriggerContext.class), eq(TriggerKind.HOOK)))
                .thenReturn(ActionResult.success(null));
        UrsaHookLimits limits = new UrsaHookLimits(new UrsaRateLimiter(), 0, 0, new UrsaSkipNotices());
        dispatcher = new UrsaHookDispatcher(
                registry,
                actions,
                mock(SessionService.class),
                megadodo,
                mock(ProjectActivityTracker.class),
                limits,
                new UrsaQuotaService(settings));
    }

    private static UrsaHookFireableEvent event() {
        return UrsaHookFireableEvent.of("t", "p", UrsaHookEventName.PROCESS_COMPLETED, Map.of());
    }

    @AfterEach
    void stop() throws Exception {
        if (dispatcher != null) dispatcher.destroy();
    }

    @Test
    void theNewestHookOverTheQuotaIsSkippedAndTheOldestRuns() {
        start(
                1,
                hook("old", UrsaHookSource.PROJECT, true, "2026-01-01T00:00:00Z"),
                hook("new", UrsaHookSource.PROJECT, true, "2026-06-01T00:00:00Z"));

        dispatcher.dispatch(event());

        verify(actions, timeout(2000).times(1))
                .execute(
                        argThat(a -> a instanceof TriggerAction.Workflow w
                                && w.workflow().equals("wf-old")),
                        any(TriggerContext.class),
                        eq(TriggerKind.HOOK));
        verify(actions, never())
                .execute(
                        argThat(a -> a instanceof TriggerAction.Workflow w
                                && w.workflow().equals("wf-new")),
                        any(TriggerContext.class),
                        eq(TriggerKind.HOOK));
        verify(megadodo, timeout(2000))
                .hookRunSkipped(
                        eq("t"), eq("p"), eq("new"), anyString(), argThat(c -> c != null && c.contains("quota of 1")));
    }

    @Test
    void hooksInheritedFromTheTenantAreNeverOverTheQuota() {
        start(
                1,
                hook("mine", UrsaHookSource.PROJECT, true, "2026-01-01T00:00:00Z"),
                hook("tenant-wide", UrsaHookSource.VANCE, true, "2026-06-01T00:00:00Z"));

        dispatcher.dispatch(event());

        verify(actions, timeout(2000).times(2)).execute(any(), any(TriggerContext.class), eq(TriggerKind.HOOK));
        verify(megadodo, never()).hookRunSkipped(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void disabledHooksDoNotCountTowardTheQuota() {
        start(
                1,
                hook("off", UrsaHookSource.PROJECT, false, "2026-01-01T00:00:00Z"),
                hook("on", UrsaHookSource.PROJECT, true, "2026-06-01T00:00:00Z"));

        dispatcher.dispatch(event());

        verify(actions, timeout(2000).times(1)).execute(any(), any(TriggerContext.class), eq(TriggerKind.HOOK));
        verify(megadodo, never()).hookRunSkipped(anyString(), anyString(), anyString(), anyString(), any());
    }

    @Test
    void withoutAQuotaEveryHookRuns() {
        start(
                0,
                hook("a", UrsaHookSource.PROJECT, true, "2026-01-01T00:00:00Z"),
                hook("b", UrsaHookSource.PROJECT, true, "2026-06-01T00:00:00Z"));

        dispatcher.dispatch(event());

        verify(actions, timeout(2000).times(2)).execute(any(), any(TriggerContext.class), eq(TriggerKind.HOOK));
    }

    @Test
    void quotaCandidatesAreTheProjectsOwnEnabledHooksWithTheirCreationTime() {
        List<UrsaQuotaService.Candidate> candidates = UrsaHookDispatcher.quotaCandidates(List.of(
                hook("a", UrsaHookSource.PROJECT, true, "2026-01-01T00:00:00Z"),
                hook("off", UrsaHookSource.PROJECT, false, null),
                hook("inherited", UrsaHookSource.VANCE, true, null)));

        assertThat(candidates).hasSize(1);
        assertThat(candidates.get(0).key()).contains("a");
        assertThat(candidates.get(0).createdAt()).isEqualTo(Instant.parse("2026-01-01T00:00:00Z"));
    }
}
