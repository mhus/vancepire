package de.mhus.vance.shared.settings;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

/** What an agent may never write when the operator has not configured the list. */
class AgentSettingKeyPolicyTest {

    private final AgentSettingKeyPolicy policy = new AgentSettingKeyPolicy(AgentSettingKeyPolicy.DEFAULT_DENY_KEYS);

    @Test
    void infrastructureFamilies_stayDenied() {
        assertThat(policy.isDenied("ai.provider.openai.apiKey")).isTrue();
        assertThat(policy.isDenied("vault.type")).isTrue();
        assertThat(policy.isDenied("store.token.acme")).isTrue();
        assertThat(policy.isDenied("kit.token.acme")).isTrue();
        assertThat(policy.isDenied("llm.power.tenant")).isTrue();
        assertThat(policy.isDenied("storage.quota.maxBytes")).isTrue();
        assertThat(policy.isDenied("storage.quota.warnPercent")).isTrue();
        assertThat(policy.isDenied("ursa.quota.scheduler.maxActive")).isTrue();
        assertThat(policy.isDenied("ursa.quota.event.maxActive")).isTrue();
        assertThat(policy.isDenied("ursa.quota.hook.maxActive")).isTrue();
    }

    @Test
    void ordinarySettings_remainWritable() {
        assertThat(policy.isDenied("ai.default.model")).isFalse();
        assertThat(policy.isDenied("ai.llm.other")).isFalse();
        assertThat(policy.isDenied("chat.language")).isFalse();
    }
}
