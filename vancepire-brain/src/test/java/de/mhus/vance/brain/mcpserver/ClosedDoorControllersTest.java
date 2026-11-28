package de.mhus.vance.brain.mcpserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.settings.OperatorSwitch;
import de.mhus.vance.shared.settings.SettingService;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;

/**
 * A door the operator closed ({@code vancetope.mcp.<door>.enabled=false} in the
 * {@code _tenant} project) answers {@code 403} before the permission check or
 * any dispatch happens.
 */
class ClosedDoorControllersTest {

    private static final String TENANT = "acme";
    private static final String FRAME = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\"}";

    private RequestAuthority authority;
    private HttpServletRequest request;
    private SettingService settings;
    private ExternalDoorSwitch doorSwitch;

    @BeforeEach
    void setUp() {
        authority = mock(RequestAuthority.class);
        request = mock(HttpServletRequest.class);
        settings = mock(SettingService.class);
        doorSwitch = new ExternalDoorSwitch(new OperatorSwitch(settings));
    }

    private void close(ExternalDoorSwitch.Door door) {
        when(settings.forceGetStringValue(
                        eq(TENANT),
                        eq(SettingService.SCOPE_PROJECT),
                        eq(HomeBootstrapService.TENANT_PROJECT_NAME),
                        eq(door.key())))
                .thenReturn("false");
    }

    @Test
    void closedBrainDoor_isRefused() {
        close(ExternalDoorSwitch.Door.BRAIN);
        McpServerService service = mock(McpServerService.class);
        McpServerController controller =
                new McpServerController(service, authority, mock(McpGlobalAccessService.class), doorSwitch);

        ResponseEntity<?> response = controller.rpc(TENANT, null, FRAME, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(authority, service);
    }

    @Test
    void closedAgentsDoor_isRefused() {
        close(ExternalDoorSwitch.Door.AGENTS);
        TrillianAgentsService service = mock(TrillianAgentsService.class);
        TrillianAgentsController controller = new TrillianAgentsController(service, authority, doorSwitch);

        ResponseEntity<?> response = controller.rpc(TENANT, FRAME, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(authority, service);
    }

    @Test
    void closedProjectDoor_isRefused() {
        close(ExternalDoorSwitch.Door.PROJECT);
        McpProjectService service = mock(McpProjectService.class);
        McpProjectController controller = new McpProjectController(service, authority, doorSwitch);

        ResponseEntity<?> response = controller.rpc(TENANT, "docs", FRAME, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN);
        verifyNoInteractions(authority, service);
    }

    @Test
    void closingOneDoor_leavesTheOthersOpen() {
        close(ExternalDoorSwitch.Door.AGENTS);
        McpProjectService service = mock(McpProjectService.class);
        when(service.handle(any(), any(), any(), any()))
                .thenReturn(McpProtocol.Outcome.body(java.util.Map.of("jsonrpc", "2.0")));
        McpProjectController controller = new McpProjectController(service, authority, doorSwitch);

        ResponseEntity<?> response = controller.rpc(TENANT, "docs", FRAME, request);

        assertThat(response.getStatusCode()).isEqualTo(HttpStatus.OK);
    }
}
