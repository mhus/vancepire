package de.mhus.vance.brain.mcpserver;

import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

class McpGlobalAccessConfigTest {

    @Test
    void defaultOtherThanDeny_failsTheParse() {
        assertThatThrownBy(() -> McpGlobalAccessConfig.parse("default: allow\naccess: []\n"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void blankToken_failsTheParse() {
        assertThatThrownBy(() -> McpGlobalAccessConfig.parse("""
                access:
                  - name: ci
                    token: ""
                """))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
    }
}
