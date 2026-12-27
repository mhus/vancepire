package de.mhus.vance.brain.thinkengine;

import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;

/**
 * Active message queue: an LLM loop reads the inbox before each model call, not only when the
 * next turn starts. What arrived joins the running turn — nothing ends it early except Stop /
 * Pause. See {@code specification/public/think-engines.md}.
 */
public final class MidTurnPickup {

    /** Recipe param that switches the pickup off for a process. */
    public static final String PARAM = "midTurnPickup";

    private MidTurnPickup() {}

    /** On unless the process' params say otherwise. */
    public static boolean enabled(ThinkProcessDocument process) {
        Object value = process.getEngineParams() == null
                ? null
                : process.getEngineParams().get(PARAM);
        return value == null || Boolean.parseBoolean(String.valueOf(value));
    }
}
