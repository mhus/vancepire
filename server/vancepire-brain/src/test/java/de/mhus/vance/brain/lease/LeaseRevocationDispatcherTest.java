package de.mhus.vance.brain.lease;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.instance.ProcessInstance;
import de.mhus.vance.shared.lease.LeaseHolderInfo;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

/**
 * Which reaped holders reach their handler: every holder, except one whose resource was bound to a
 * server process that is gone.
 */
class LeaseRevocationDispatcherTest {

    private static final String SELF = "process-self";

    private LeaseHandlerRegistry registry;
    private LeaseRevocationDispatcher dispatcher;

    @BeforeEach
    void setUp() {
        registry = mock(LeaseHandlerRegistry.class);
        ProcessInstance instance = mock(ProcessInstance.class);
        when(instance.id()).thenReturn(SELF);
        dispatcher = new LeaseRevocationDispatcher(registry, instance);
    }

    private static LeaseHolderInfo holder(String instanceId, boolean instanceBound) {
        return new LeaseHolderInfo(
                "rl-1",
                "test",
                "tex2pdf",
                "ref",
                "acme",
                null,
                null,
                instanceId,
                instanceBound,
                Map.of("jobId", "j-42"));
    }

    private LeaseHolderInfo capturedDispatch() {
        ArgumentCaptor<LeaseHolderInfo> captor = ArgumentCaptor.forClass(LeaseHolderInfo.class);
        verify(registry).dispatch(captor.capture());
        return captor.getValue();
    }

    @Test
    void dispatch_ownBoundHolder_runsTheHandler() {
        dispatcher.dispatch(List.of(holder(SELF, true)));

        assertThat(capturedDispatch().token()).isEqualTo("rl-1");
    }

    @Test
    void dispatch_boundResourceOfAGoneProcess_diedWithIt() {
        dispatcher.dispatch(List.of(holder("process-gone", true)));

        verify(registry, never()).dispatch(any());
    }

    @Test
    void dispatch_unboundResourceOfAGoneProcess_isCleanedUpWithItsPayload() {
        dispatcher.dispatch(List.of(holder("process-gone", false)));

        LeaseHolderInfo info = capturedDispatch();
        assertThat(info.token()).isEqualTo("rl-1");
        assertThat(info.payload()).containsEntry("jobId", "j-42");
    }

    @Test
    void onReaped_lazyReapPath_dispatchesOffTheCallingThread() {
        dispatcher.onReaped(List.of(holder(SELF, false)));

        verify(registry, org.mockito.Mockito.timeout(2_000)).dispatch(any());
    }
}
