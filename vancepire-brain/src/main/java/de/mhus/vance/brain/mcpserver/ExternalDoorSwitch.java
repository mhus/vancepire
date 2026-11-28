package de.mhus.vance.brain.mcpserver;

import de.mhus.vance.shared.settings.OperatorSwitch;
import lombok.RequiredArgsConstructor;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;

/**
 * Operator kill switch for the three external MCP doors. A door is open unless
 * the {@code _tenant} project carries the protected setting {@code vancetope.mcp.<door>.enabled}
 * = {@code false}. The {@code vancetope.*} namespace is writable only through the admin shell
 * ({@code force} family), so neither a tenant admin nor a user can reopen a door the operator closed.
 *
 * <p>Only the door itself is gated — the tenant's access configuration
 * ({@code mcp-access.yaml}, exposure) stays a separate, finer layer behind it. The read and its
 * TTL cache are {@link OperatorSwitch}.
 */
@Component
@RequiredArgsConstructor
public class ExternalDoorSwitch {

    /** The external doors, each with its own setting key. */
    public enum Door {
        /** {@code /mcp} — the full tool catalogue. */
        BRAIN("vancetope.mcp.brain.enabled"),
        /** {@code /agents} — the Trillian agents door. */
        AGENTS("vancetope.mcp.agents.enabled"),
        /** {@code /mcp/{project}} — the regulated project surface. */
        PROJECT("vancetope.mcp.project.enabled");

        private final String key;

        Door(String key) {
            this.key = key;
        }

        public String key() {
            return key;
        }
    }

    private final OperatorSwitch operatorSwitch;

    /** Whether {@code door} is open for {@code tenant}. */
    public boolean isOpen(String tenant, Door door) {
        return operatorSwitch.isOpen(tenant, door.key());
    }

    /** A {@code 403} when the door is closed for the tenant, else {@code null}. */
    public @Nullable ResponseEntity<?> refusal(String tenant, Door door) {
        if (isOpen(tenant, door)) {
            return null;
        }
        return ResponseEntity.status(HttpStatus.FORBIDDEN)
                .contentType(MediaType.TEXT_PLAIN)
                .body("access denied: this door is disabled for the tenant by the operator\n");
    }
}
