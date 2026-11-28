package de.mhus.vance.brain.ai.power;

import de.mhus.vance.brain.ai.CallOwnerResolver;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.UsageGate;
import de.mhus.vance.shared.llmusage.CallAttribution;
import de.mhus.vance.shared.llmusage.LlmPowerState;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

/**
 * The {@link UsageGate} that enforces the LLM power switches of
 * {@link LlmPowerSwitch}.
 *
 * <h2>No exceptions</h2>
 *
 * Nothing passes a switch that is off: not compaction or triage, not free local
 * models. The switch is an emergency stop.
 *
 * <h2>Who the call is for</h2>
 *
 * The tenant switch needs only the tenant. A user switch needs the user, which
 * only a few callers name directly ({@link CallAttribution#userId()}); calls
 * inside a session or process belong to that session's owner and are resolved
 * from there. That lookup happens only while at least one user of the tenant
 * is switched off, and its answers are remembered for {@link #OWNER_TTL}: the
 * owner of a session does not change during its life, but a user rename
 * rewrites it to the new login, and a remembered old login would no longer
 * match the switch that the rename carried over. A call that has neither user,
 * session nor process (scheduler ticks, hooks, background services) is subject
 * to the tenant switch only.
 *
 * <p>In a multi-user session the owner stands for every participant: a call is
 * refused when the owner is switched off, not when only the participant who
 * sent the message is — the model call does not carry its sender.
 *
 * <p>Beyond chat and embeddings, which reach this gate through the decorator
 * chain, the image, audio and decision services ask {@link #refusal} at their
 * own entry and report a refusal through their own error type.
 */
@Component
public class LlmPowerGate implements UsageGate {

    private final LlmPowerSwitch powerSwitch;
    private final CallOwnerResolver ownerResolver;

    @Autowired
    public LlmPowerGate(LlmPowerSwitch powerSwitch, CallOwnerResolver ownerResolver) {
        this.powerSwitch = powerSwitch;
        this.ownerResolver = ownerResolver;
    }

    @Override
    public void admit(CallAttribution attribution, ModelInfo model) {
        String refusal =
                refusal(attribution.tenantId(), attribution.userId(), attribution.sessionId(), attribution.processId());
        if (refusal != null) {
            throw new LlmPowerOffException(refusal);
        }
    }

    /**
     * Why a call for this tenant and user may not go out, or {@code null} when
     * it may. {@code sessionId} / {@code processId} are only read when
     * {@code userId} is not given and a user switch is off.
     */
    public @Nullable String refusal(
            String tenantId, @Nullable String userId, @Nullable String sessionId, @Nullable String processId) {
        LlmPowerState state = powerSwitch.state(tenantId);
        if (!state.tenantOn()) {
            return "LLM access is switched off for this tenant. A tenant admin can switch it back on"
                    + " (Insights > Power).";
        }
        if (state.usersOff().isEmpty()) {
            return null;
        }
        String user = ownerResolver.userOf(userId, sessionId, processId);
        if (user != null && !state.userOn(user)) {
            return "LLM access is switched off for user '" + user + "'. A tenant admin can switch it back on"
                    + " (Insights > Power).";
        }
        return null;
    }
}
