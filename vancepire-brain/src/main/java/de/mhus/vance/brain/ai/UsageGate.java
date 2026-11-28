package de.mhus.vance.brain.ai;

import de.mhus.vance.shared.llmusage.CallAttribution;

/**
 * Asked before every wire attempt whether the call may go out at all — the
 * counterpart of {@link UsageSink}, which hears about it afterwards. Narrow
 * for the same reasons: the {@code ai} package must not know why a call is
 * refused, and the decorators have to be testable against a fake.
 *
 * <p>A refusal is an exception, not a return value, because it has to travel
 * through langchain4j's model interface unchanged: the resilience layer reads
 * it as non-retriable.
 */
public interface UsageGate {

    /**
     * Admit one attempt or refuse it.
     *
     * @throws de.mhus.vance.brain.ai.power.LlmPowerOffException when an admin
     *         has switched LLM access off for the tenant or the user
     */
    void admit(CallAttribution attribution, ModelInfo model);

    /** Gate that admits everything — for construction paths outside Spring. */
    UsageGate OPEN = (attribution, model) -> {};
}
