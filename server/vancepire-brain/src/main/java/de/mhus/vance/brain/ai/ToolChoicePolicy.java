package de.mhus.vance.brain.ai;

/**
 * When the action loop demands a tool call ({@code tool_choice: required}) from a model — set per model as
 * {@code toolChoice:} in the model catalog or in {@code model-quirks.yaml}. It is per model because not every
 * endpoint accepts a demanded call.
 */
public enum ToolChoicePolicy {

    /** Never: the provider default, nothing is sent. */
    AUTO,

    /** In every request of the loop. */
    REQUIRED,

    /**
     * Only when a reply was sent back for correction. Then the next reply has to be the action, so only the
     * action tool is offered. On the first request it stays open whether another call is due at all; some hosts
     * repeat a call that already succeeded when one is demanded there.
     */
    CORRECTION
}
