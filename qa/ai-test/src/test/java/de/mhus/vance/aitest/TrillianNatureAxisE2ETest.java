package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.api.command.EngineCommandOutcome;
import de.mhus.vance.brain.command.EngineCommand;
import de.mhus.vance.brain.command.EngineCommandDispatcher;
import de.mhus.vance.brain.command.EngineCommandResult;
import de.mhus.vance.brain.trillian.nature.TrillianNature;
import de.mhus.vance.brain.trillian.nature.TrillianNatureMultiHead;
import de.mhus.vance.brain.trillian.nature.TrillianNatureSingleHead;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end for the head axis of the Nature hierarchy: every Nature the
 * running brain knows sits on one side of it, and a bootstrapped Trillian
 * reports its side through {@code //trillian info} — dispatched through
 * the real command path, not the handler alone.
 *
 * <p>LLM-flavored for the same reason as {@link TrillianBootstrapE2ETest}:
 * the bootstrap starts the loop engine (and adam generates its character).
 * Assertions are on the command result, which no model reply can change.
 */
@Tag("llm")
class TrillianNatureAxisE2ETest extends AbstractTrillianE2ETest {

    @Autowired
    private List<TrillianNature> natures;

    @Autowired
    private EngineCommandDispatcher commandDispatcher;

    @Test
    void everyRegisteredNature_sitsOnOneSideOfTheHeadAxis() {
        // A Nature implementing the interface directly, or extending the
        // base without picking a side, would show up here — that is the
        // structure this test holds.
        assertThat(natures).isNotEmpty();
        assertThat(natures).allSatisfy(n -> {
            assertThat(n).isInstanceOfAny(TrillianNatureSingleHead.class, TrillianNatureMultiHead.class);
            assertThat(n.multiHead()).isEqualTo(n instanceof TrillianNatureMultiHead);
        });
    }

    @Test
    void voidTrillian_reportsSingleHeadedInInfo() {
        assertInfoReportsSingleHead(bootstrap("trillian-e2e-axis-void", "trillian-void"), "void");
    }

    @Test
    void adamTrillian_reportsSingleHeadedInInfo() {
        assertInfoReportsSingleHead(bootstrap("trillian-e2e-axis-adam", "trillian-adam"), "adam");
    }

    @Test
    void colinTrillian_reportsMultiHeadedInInfo() {
        Pair pair = bootstrap("trillian-e2e-axis-colin", "trillian-colin");

        EngineCommandResult result = commandDispatcher.dispatch(
                thinkProcessService.findById(pair.controlProcess().getId()).orElseThrow(),
                new EngineCommand("trillian", Map.of("text", "info")));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.OK);
        @SuppressWarnings("unchecked")
        Map<String, Object> control = (Map<String, Object>) ((Map<String, Object>) result.value()).get("control");
        assertThat(control).containsEntry("nature", "colin").containsEntry("heads", "multi");
    }

    private void assertInfoReportsSingleHead(Pair pair, String nature) {
        EngineCommandResult result = commandDispatcher.dispatch(
                thinkProcessService.findById(pair.controlProcess().getId()).orElseThrow(),
                new EngineCommand("trillian", Map.of("text", "info")));

        assertThat(result.outcome()).isEqualTo(EngineCommandOutcome.OK);
        assertThat(result.message()).contains(pair.account()).contains("single-headed");
        @SuppressWarnings("unchecked")
        Map<String, Object> control = (Map<String, Object>) ((Map<String, Object>) result.value()).get("control");
        assertThat(control).containsEntry("nature", nature).containsEntry("heads", "single");
    }
}
