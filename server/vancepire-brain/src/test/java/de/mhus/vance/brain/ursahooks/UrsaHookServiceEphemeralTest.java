package de.mhus.vance.brain.ursahooks;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.brain.ursa.UrsaQuotaService;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.project.ProjectService;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** An EPHEMERAL project runs no hooks, however it comes up or is refreshed. */
class UrsaHookServiceEphemeralTest {

    private final UrsaHookLoader loader = mock(UrsaHookLoader.class);
    private final UrsaHookRegistry registry = mock(UrsaHookRegistry.class);
    private final ProjectService projects = mock(ProjectService.class);
    private final UrsaHookService service = new UrsaHookService(
            loader,
            registry,
            mock(UrsaHookYamlParser.class),
            mock(DocumentService.class),
            mock(MaximegalonService.class),
            mock(UrsaQuotaService.class),
            projects);

    @Test
    void bootstrapOfAnEphemeralProjectRegistersNothing() {
        when(projects.isEphemeral("acme", "hub")).thenReturn(true);

        assertThat(service.bootstrapProject("acme", "hub")).isZero();

        verify(registry).clear("acme", "hub");
        verify(registry, never()).replace(anyString(), anyString(), any());
        verifyNoInteractions(loader);
    }

    @Test
    void refreshOneOfAnEphemeralProjectRegistersNothing() {
        when(projects.isEphemeral("acme", "hub")).thenReturn(true);

        assertThat(service.refreshOne("acme", "hub", UrsaHookEventName.values()[0], "h"))
                .isFalse();

        verifyNoInteractions(loader);
        verify(registry, never()).replaceEvent(anyString(), anyString(), any(), any());
    }

    @Test
    void bootstrapOfAnOrdinaryProjectStillRegisters() {
        when(loader.groupByEvent("acme", "p")).thenReturn(Map.of());

        assertThat(service.bootstrapProject("acme", "p")).isZero();

        verify(registry).replace("acme", "p", Map.of());
    }
}
