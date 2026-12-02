package de.mhus.vance.brain.prompt;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.thinkprocess.BoundDocSelection;
import de.mhus.vance.brain.chat.CollabContextResolver;
import de.mhus.vance.brain.thinkengine.SteerMessage;
import de.mhus.vance.brain.tools.client.CortexBoundDocumentResolver;
import de.mhus.vance.brain.tools.client.CortexPromptResolver;
import de.mhus.vance.brain.tools.client.CortexTurnSelectionHolder;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import java.time.Instant;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The per-turn client context an engine must not lose: extracted once, here,
 * and the tests that matter are about what survives the extraction.
 */
class ClientTurnContextResolverTest {

    private static final String PROC = "proc-1";

    private CortexBoundDocumentResolver boundDocs;
    private CortexTurnSelectionHolder selections;
    private ClientTurnContextResolver resolver;

    @BeforeEach
    void setUp() {
        boundDocs = mock(CortexBoundDocumentResolver.class);
        selections = new CortexTurnSelectionHolder();
        CortexPromptResolver cortex = mock(CortexPromptResolver.class);
        when(cortex.resolve(any())).thenReturn(new CortexPromptResolver.CortexContext(false));
        CollabContextResolver collab = mock(CollabContextResolver.class);
        when(collab.resolve(any(), any())).thenReturn(CollabContextResolver.CollabContext.INACTIVE);
        resolver = new ClientTurnContextResolver(cortex, boundDocs, selections, collab);
    }

    @Test
    void batchWithoutUserInput_claimsNothing() {
        // An autonomous wake or a tool result: nobody is looking at
        // anything, and carrying the previous turn's document forward would
        // point the agent at something the reader may have closed.
        ClientTurnContextResolver.ClientTurnContext ctx = resolver.resolve(
                process(), List.of(new SteerMessage.ExternalCommand(Instant.now(), null, "ping", null)));

        assertThat(ctx.boundDocPath()).isNull();
        assertThat(ctx.voiceMode()).isFalse();
    }

    @Test
    void boundDocumentAndSelection_reachContextAndSelectionHolder() {
        when(boundDocs.resolvePath(any(), any(), any())).thenReturn("apps/bistromath1/main.js");

        ClientTurnContextResolver.ClientTurnContext ctx =
                resolver.resolve(process(), List.of(input("doc-7", new BoundDocSelection(10, 20))));

        assertThat(ctx.applyTo(PromptContextBuilder.create()).build())
                .containsEntry("cortexBoundDocPath", "apps/bistromath1/main.js")
                .containsEntry("cortexBoundDocSelection", "10:20");
        assertThat(selections.get(PROC)).isEqualTo(new CortexTurnSelectionHolder.Selection("doc-7", 10, 20));
    }

    @Test
    void turnWithoutSelection_clearsTheStaleOne() {
        // The stash outlives the turn that filled it, so a later turn
        // with no selection has to clear it — otherwise the no-arg
        // doc_get_selection() answers with a range nobody highlighted.
        selections.set(PROC, new CortexTurnSelectionHolder.Selection("doc-old", 1, 2));

        resolver.resolve(process(), List.of(input("doc-7", null)));

        assertThat(selections.get(PROC)).isNull();
    }

    private static ThinkProcessDocument process() {
        ThinkProcessDocument p = new ThinkProcessDocument();
        p.setId(PROC);
        p.setTenantId("acme");
        p.setProjectId("test1");
        p.setSessionId("sess-1");
        return p;
    }

    private static SteerMessage.UserChatInput input(String boundDocumentId, BoundDocSelection selection) {
        return new SteerMessage.UserChatInput(
                Instant.parse("2026-08-25T11:58:13Z"),
                null,
                "road.runner",
                "Road Runner",
                "fix it",
                List.of(),
                false,
                boundDocumentId,
                selection);
    }
}
