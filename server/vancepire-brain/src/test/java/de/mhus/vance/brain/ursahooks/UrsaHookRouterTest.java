package de.mhus.vance.brain.ursahooks;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.ursahooks.UrsaHookEventName;
import de.mhus.vance.brain.project.ProjectActivationRegistry;
import de.mhus.vance.brain.project.ProjectLifecycleService;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Where a hook event goes. The cases that matter: an event of a project that is not loaded must not
 * be lost when hooks exist for it, and a project must not be started when nothing listens.
 */
class UrsaHookRouterTest {

    private static final UrsaHookFireableEvent EVENT =
            UrsaHookFireableEvent.of("acme", "p1", UrsaHookEventName.PROCESS_COMPLETED, Map.of("processId", "x"));

    private final UrsaHookRegistry registry = mock(UrsaHookRegistry.class);
    private final UrsaHookDispatcher dispatcher = mock(UrsaHookDispatcher.class);
    private final UrsaHookLoader loader = mock(UrsaHookLoader.class);
    private final ProjectActivationRegistry activation = mock(ProjectActivationRegistry.class);
    private final ProjectLifecycleService lifecycle = mock(ProjectLifecycleService.class);
    private final UrsaHookDef enabledHook = hook(true);
    private final UrsaHookDef disabledHook = hook(false);

    private final UrsaHookRouter router =
            new UrsaHookRouter(registry, dispatcher, loader, activation, provider(lifecycle));

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T bean) {
        ObjectProvider<T> p = mock(ObjectProvider.class);
        when(p.getIfAvailable()).thenReturn(bean);
        return p;
    }

    private static UrsaHookDef hook(boolean enabled) {
        UrsaHookDef def = mock(UrsaHookDef.class);
        when(def.enabled()).thenReturn(enabled);
        return def;
    }

    private void documented(UrsaHookDef... hooks) {
        when(loader.listForEvent("acme", "p1", UrsaHookEventName.PROCESS_COMPLETED))
                .thenReturn(List.of(hooks));
    }

    @Test
    void registeredHooksFireDirectly() {
        when(registry.hooksFor("acme", "p1", UrsaHookEventName.PROCESS_COMPLETED))
                .thenReturn(List.of(enabledHook));

        router.route(EVENT);

        verify(dispatcher).dispatch(EVENT);
        verify(lifecycle, never()).bringIfWanted(any(), any());
    }

    @Test
    void aLoadedProjectWithoutHooksIsLeftAlone() {
        when(activation.isActive("acme", "p1")).thenReturn(true);

        router.route(EVENT);

        verify(dispatcher, never()).dispatch(any());
        verify(loader, never()).listForEvent(any(), any(), any());
    }

    @Test
    void theTenantProjectIsNeverRouted() {
        router.route(UrsaHookFireableEvent.of("acme", "_tenant", UrsaHookEventName.PROCESS_COMPLETED, Map.of()));

        verify(loader, never()).listForEvent(any(), any(), any());
    }

    @Test
    void aStoppedProjectWithAHookIsBroughtUpOffThreadAndDispatched() {
        documented(enabledHook);
        when(lifecycle.bringIfWanted("acme", "p1")).thenReturn(true);

        router.route(EVENT);

        verify(dispatcher, timeout(3000)).dispatch(EVENT);
    }

    @Test
    void noHookDocumentMeansNoStart() {
        documented();

        router.routeToStopped(EVENT);

        verify(lifecycle, never()).bringIfWanted(any(), any());
    }

    @Test
    void onlyDisabledHooksMeanNoStart() {
        documented(disabledHook);

        router.routeToStopped(EVENT);

        verify(lifecycle, never()).bringIfWanted(any(), any());
    }

    @Test
    void aProjectThatMayNotBeStartedDropsTheEvent() {
        documented(enabledHook);

        router.routeToStopped(EVENT);

        verify(dispatcher, never()).dispatch(any());
    }

    @Test
    void aFailingStartNeverThrowsIntoTheCaller() {
        documented(enabledHook);
        when(lifecycle.bringIfWanted("acme", "p1")).thenThrow(new IllegalStateException("down"));

        router.routeToStopped(EVENT);

        verify(dispatcher, never()).dispatch(any());
    }
}
