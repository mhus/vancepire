package de.mhus.vance.brain.ai.light;

import java.util.List;
import java.util.Map;
import lombok.Builder;
import lombok.Value;
import org.jspecify.annotations.Nullable;

/**
 * Input to a {@link LightLlmService} call. Built via
 * {@link #builder()}. Pebble vars, schema and maxAttempts are
 * optional — the request still needs a recipe, a user prompt, and
 * a tenant scope at minimum.
 */
@Value
@Builder
public class LightLlmRequest {

    /**
     * Name of the recipe used as config profile. Must be loadable from
     * the recipe cascade and marked {@code internal: true} — otherwise
     * the service rejects the request to prevent accidental reuse of a
     * spawnable recipe.
     */
    String recipeName;

    /**
     * The user-message content. Appended after the recipe's
     * Pebble-rendered {@code promptPrefix} (the system message).
     */
    String userPrompt;

    /**
     * Additional Pebble template variables made available when
     * rendering {@code promptPrefix}. Merged on top of the standard
     * render context — caller-supplied keys win on conflict.
     * {@code null} means "no extra vars".
     */
    @Nullable
    Map<String, Object> pebbleVars;

    /**
     * JSON-Schema-light map describing the expected reply shape.
     * Only consulted by {@link LightLlmService#callForJson}; ignored
     * by {@link LightLlmService#call}. {@code null} means "no schema
     * validation" (callForJson then simply parses to a Map).
     */
    @Nullable
    Map<String, Object> schema;

    /**
     * Override the recipe's {@code params.maxAttempts} or the global
     * default. {@code null} means "use recipe / global default".
     */
    @Nullable
    Integer maxAttempts;

    /**
     * Override the recipe's {@code params.maxTokens} (the output-token cap
     * for this call). {@code null} or {@code <= 0} means "recipe default".
     * Same precedence pattern as {@link #maxAttempts}: the recipe is the
     * config profile, the caller may pin the call shape it knows better —
     * e.g. a bulk engine whose chunk size (and therefore reply size) is
     * per-run configuration.
     */
    @Nullable
    Integer maxTokens;

    /** Required. Tenant scope for setting cascades + API-key lookup. */
    String tenantId;

    /** Optional. Project scope for setting cascades. */
    @Nullable
    String projectId;

    /**
     * Optional. User scope for cascade lookups — most importantly the
     * USER tier of the skill cascade when {@link #skills} is set.
     * {@code null} (system spawns) skips the user tier, same as every
     * other skill consumer.
     */
    @Nullable
    String userId;

    /**
     * Optional. Innermost setting-cascade scope. Light-LLM calls
     * typically run from a tool invoked by a process, so passing the
     * caller's processId lets per-process setting overrides apply.
     */
    @Nullable
    String processId;

    /**
     * Optional. A single image sent with the user message as a real
     * {@code ImageContent} block before the text — the vision path (e.g.
     * scribble OCR transcribing handwriting from a rendered sheet). The
     * recipe's model must carry the VISION capability; the call fails
     * fast otherwise. Only the initial user message carries the image,
     * schema-retry corrections stay text-only.
     */
    @Nullable
    byte[] imageData;

    /** MIME type of {@link #imageData}; required when an image is set. */
    @Nullable
    String imageMime;
    /**
     * Optional. Skill names whose bodies compose into this call's
     * system prompt (planning/archive/skill-activation-levels.md §3.6) — the
     * composition funnel for single-shot calls that have no tool
     * loop and therefore no use for skill_activate advertising. Only
     * the body and INLINE reference docs compose; skills that would
     * contribute nothing (tools-only) or declare ON_DEMAND docs (no
     * manual_read available in a single shot) fail the call fast. The
     * activation mode is irrelevant here — the caller makes a
     * deliberate configuration decision, like a recipe's
     * defaultActiveSkills.
     */
    @Nullable
    List<String> skills;
}
