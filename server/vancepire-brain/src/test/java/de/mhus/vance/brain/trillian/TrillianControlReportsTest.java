package de.mhus.vance.brain.trillian;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class TrillianControlReportsTest {

    private final ThinkProcessService processes = mock(ThinkProcessService.class);
    private final TrillianInternalApi api = mock(TrillianInternalApi.class);
    private final TrillianControlReports reports = new TrillianControlReports(processes, api);
    private final ThinkProcessDocument loop = new ThinkProcessDocument();

    @BeforeEach
    void setUp() {
        loop.setId("loop");
        loop.setEngineParams(new LinkedHashMap<>(Map.of(TrillianControlReports.PARAM_ENABLED, true)));
        when(processes.findById("loop")).thenReturn(Optional.of(loop));
        lenient().when(api.report(anyString(), anyString())).thenReturn(Optional.of("event"));
        // Behaves like the store: entries of the state map.
        lenient()
                .when(processes.setEngineParamEntry(anyString(), anyString(), anyString(), any()))
                .thenAnswer(call -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> state = (Map<String, Object>)
                            loop.getEngineParams().computeIfAbsent(call.getArgument(1), k -> new LinkedHashMap<>());
                    Object value = call.getArgument(3);
                    if (value == null) state.remove(call.<String>getArgument(2));
                    else state.put(call.getArgument(2), value);
                    return true;
                });
    }

    @Test
    void aResultStillGoesOutAfterAProblem() {
        assertThat(reports.report("loop", "cannot read the project")).isNull();
        assertThat(reports.report("loop", "two open points")).isNull();
    }

    @Test
    void stopsARunawayRoundAndStartsAgainWithTheNext() {
        for (int i = 0; i < TrillianControlReports.MAX_PER_ROUND; i++) {
            assertThat(reports.report("loop", "report " + i)).isNull();
        }
        assertThat(reports.report("loop", "one more")).contains("this round");

        reports.newRound(loop);

        assertThat(reports.report("loop", "one more")).isNull();
    }

    @Test
    void doesNotRepeatTheSameReport() {
        reports.report("loop", "Two open  points");
        reports.newRound(loop);

        assertThat(reports.report("loop", "two open points")).contains("already has");
        verify(api, never()).report("loop", "two open points");
    }

    @Test
    void sendsNothingWhenTheRecipeDoesNotAllowIt() {
        loop.getEngineParams().remove(TrillianControlReports.PARAM_ENABLED);

        assertThat(reports.report("loop", "x")).contains("switched off");
        verifyNoInteractions(api);
    }

    @Test
    void anUndeliveredReportMayBeTriedAgain() {
        when(api.report("loop", "x")).thenReturn(Optional.empty(), Optional.of("event"));

        assertThat(reports.report("loop", "x")).contains("could not be delivered");
        assertThat(reports.report("loop", "x")).isNull();
    }
}
