package de.mhus.vance.brain.mcpserver;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class McpCallerFilterTest {

    private static final McpCaller ACCOUNT = McpCaller.account("alice");
    private static final McpCaller TOKEN = McpCaller.integration("alice", "tok-1");
    private static final McpCaller BOB = McpCaller.account("bob");

    @Test
    void any_matchesEveryone() {
        assertThat(McpCallerFilter.ANY.matches(ACCOUNT)).isTrue();
        assertThat(McpCallerFilter.ANY.matches(TOKEN)).isTrue();
        assertThat(McpCallerFilter.ANY.matches(BOB)).isTrue();
    }

    // ──────────────── parse: a written filter that reads as nothing is an error ────────────────

    @Test
    void parse_absentUsers_meansAnyAccount() {
        McpCallerFilter f = McpCallerFilter.parse(spec(), "e");
        assertThat(f.users()).isEmpty();
        assertThat(f.matches(BOB)).isTrue();
    }

    @Test
    void parse_explicitlyEmptyUsers_meansAnyAccount() {
        McpCallerFilter f = McpCallerFilter.parse(spec("users", List.of()), "e");
        assertThat(f.users()).isEmpty();
    }

    @Test
    void parse_usersWithoutValue_meansAnyAccount() {
        McpCallerFilter f = McpCallerFilter.parse(spec("users", null), "e");
        assertThat(f.users()).isEmpty();
    }

    @Test
    void parse_usersOfOnlyInvalidEntries_failsClosed() {
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("users", Arrays.asList((Object) null)), "e"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("users");
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("users", List.of("", "  ")), "e"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("users", List.of(42, true)), "e"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void parse_usersWithSomeInvalidEntries_keepsTheValidOnes() {
        McpCallerFilter f = McpCallerFilter.parse(spec("users", Arrays.asList("alice", null, 42, "")), "e");
        assertThat(f.users()).containsExactly("alice");
        assertThat(f.matches(BOB)).isFalse();
    }

    @Test
    void parse_blankSingleUser_failsClosed() {
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("users", " "), "e"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void parse_singleUserString_isAccepted() {
        assertThat(McpCallerFilter.parse(spec("users", "alice"), "e").users()).containsExactly("alice");
    }

    @Test
    void parse_invalidToken_failsClosed() {
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("token", ""), "e"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("token");
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("token", null), "e"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("token", 123), "e"))
                .isInstanceOf(IllegalStateException.class);
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("token", new ArrayList<>(List.of("tok-1"))), "e"))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void parse_validToken_pinsTheEntry() {
        McpCallerFilter f = McpCallerFilter.parse(spec("token", " tok-1 "), "e");
        assertThat(f.token()).isEqualTo("tok-1");
        assertThat(f.matches(TOKEN)).isTrue();
        assertThat(f.matches(ACCOUNT)).isFalse();
    }

    @Test
    void parse_oauthRestriction_failsClosed() {
        // There are no OAuth logins; ignoring the line would widen the entry.
        assertThatThrownBy(() -> McpCallerFilter.parse(spec("oauth", true), "e"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("oauth");
    }

    private static Map<String, Object> spec(Object... keyValues) {
        Map<String, Object> map = new HashMap<>();
        for (int i = 0; i < keyValues.length; i += 2) {
            map.put((String) keyValues[i], keyValues[i + 1]);
        }
        return map;
    }
}
