package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.command.EngineCommandHandler;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * Boot regression for the Nutrimat addon: the plain act of starting the Spring
 * context with the addon on the classpath is most of the assertion — a bean
 * cycle (engine beans → skill machinery → command dispatcher → the nutrimat
 * command handler → engine beans) fails the context, and this test with it.
 * That exact cycle shipped once because the plain build boots no context.
 *
 * <p>Tagged {@code it} on purpose: nothing here calls a model.
 */
@Tag("it")
class NutrimatBootE2ETest extends AbstractAiTest {

    @Autowired
    ThinkEngineService thinkEngineService;

    @Autowired
    List<EngineCommandHandler> commandHandlers;

    @Test
    void nutrimatEnginesAndTheCommandHandlerAreRegistered() {
        for (String name : List.of(
                "nutrimat-janx",
                "nutrimat-redbull",
                "nutrimat-clubmate",
                "nutrimat-absint",
                "nutrimat-salitos",
                "nutrimat-doppio")) {
            assertThat(thinkEngineService.resolve(name))
                    .as("engine %s should be registered at boot", name)
                    .isPresent();
        }
        assertThat(commandHandlers.stream().map(EngineCommandHandler::verb))
                .as("the //nutrimat command handler should be registered")
                .contains("nutrimat");
    }
}
