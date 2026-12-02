package de.mhus.vance.brain.tools.mcp;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.instance.ProcessInstance;
import de.mhus.vance.shared.lease.LeaseHolderInfo;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;

/**
 * Who ends an MCP session when its lease is revoked: the pool when it
 * still holds the session under that token, the reaper server (remote
 * DELETE) when the holder server is gone and the session is not process-bound,
 * nobody otherwise.
 */
class McpLeaseHandlerTest {

    private static final String SELF = "server-self";

    private McpToolPackFactory factory;
    private McpLeaseHandler handler;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        factory = mock(McpToolPackFactory.class);
        ObjectProvider<McpToolPackFactory> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(factory);
        ProcessInstance instance = mock(ProcessInstance.class);
        when(instance.id()).thenReturn(SELF);
        handler = new McpLeaseHandler(provider, instance);
    }

    private static LeaseHolderInfo info(String instanceId, boolean instanceBound) {
        return new LeaseHolderInfo(
                "rl-1",
                McpLeaseHandler.TYPE,
                "browser",
                "doc-1|acme|alice",
                "acme",
                "proj",
                "alice",
                instanceId,
                instanceBound,
                Map.of("sessionId", "sess-1", "tool", "browser"));
    }

    @Test
    void sessionInThisPool_isClosed_noRemoteDelete() {
        when(factory.revokeConnection("doc-1|acme|alice", "rl-1")).thenReturn(true);

        handler.onRevoked(info("server-gone", false));

        verify(factory, never()).terminateRemoteSession(any());
    }

    @Test
    void deadForeignHolder_httpSession_isTerminatedRemotely() {
        LeaseHolderInfo info = info("server-gone", false);

        handler.onRevoked(info);

        verify(factory).terminateRemoteSession(info);
    }

    @Test
    void deadForeignHolder_podBoundSession_diedWithTheServer() {
        handler.onRevoked(info("server-gone", true));

        verify(factory, never()).terminateRemoteSession(any());
    }

    @Test
    void ownServer_sessionAlreadyReplaced_staleRevocationClosesNothing() {
        // The pool holds the key under a newer lease: revokeConnection says
        // no; the old session closed with its connection — nothing remote.
        handler.onRevoked(info(SELF, false));

        verify(factory, never()).terminateRemoteSession(any());
    }
}
