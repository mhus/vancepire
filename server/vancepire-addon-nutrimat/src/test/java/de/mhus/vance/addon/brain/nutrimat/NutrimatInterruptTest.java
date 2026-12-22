package de.mhus.vance.addon.brain.nutrimat;

import static de.mhus.vance.addon.brain.nutrimat.NutrimatLoopHarness.toolCall;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Constructor;
import java.util.Arrays;
import java.util.List;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

/**
 * The interrupt is part of the outer contract: every nature, endless or not,
 * stops before its next model call once the halt flag is up. The natures are
 * found on the classpath, so a new one is covered without touching this test.
 */
class NutrimatInterruptTest {

    static List<Class<?>> natures() {
        var scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(AbstractNutrimat.class));
        return scanner.findCandidateComponents(AbstractNutrimat.class.getPackageName()).stream()
                .<Class<?>>map(definition -> load(definition.getBeanClassName()))
                // Test doubles of other tests are nested or anonymous classes.
                .filter(type -> type.getEnclosingClass() == null)
                .toList();
    }

    @Test
    void theScanFindsTheNatures() {
        assertThat(natures()).hasSizeGreaterThanOrEqualTo(15);
    }

    @ParameterizedTest
    @MethodSource("natures")
    void haltDuringACall_stopsBeforeTheNextOne(Class<?> type) throws Exception {
        NutrimatLoopHarness h = new NutrimatLoopHarness();
        h.script(toolCall("{\"n\":1}", "working"));
        when(h.thinkProcessService.isHaltRequested("p1")).thenAnswer(inv -> h.calls() > 0);
        AbstractNutrimat nature = create(type, h);

        assertThatThrownBy(() -> nature.runLoop(h.process, h.ctx, h.inputs(), new AbstractNutrimat.LoopStats()))
                .isInstanceOfSatisfying(
                        NutrimatInterruptedException.class,
                        e -> assertThat(e.forcePause()).isTrue());
        assertThat(h.calls()).isEqualTo(1);
        verify(h.thinkProcessService).clearHalt("p1");
    }

    /** The harness' collaborators where it has one, a plain mock for everything else. */
    private static AbstractNutrimat create(Class<?> type, NutrimatLoopHarness h) throws Exception {
        Constructor<?> constructor = type.getConstructors()[0];
        Object[] arguments = Arrays.stream(constructor.getParameterTypes())
                .map(parameter -> Stream.of(
                                h.thinkProcessService,
                                h.objectMapper,
                                h.streamingProperties,
                                h.llmCallTracker,
                                h.turnContextHandlers,
                                h.notifications)
                        .filter(parameter::isInstance)
                        .findFirst()
                        .map(Object.class::cast)
                        .orElseGet(() -> mock(parameter)))
                .toArray();
        return (AbstractNutrimat) constructor.newInstance(arguments);
    }

    private static Class<?> load(String name) {
        try {
            return Class.forName(name);
        } catch (ClassNotFoundException e) {
            throw new IllegalStateException(e);
        }
    }
}
