package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.shared.magrathea.MagratheaWorkflowLoader;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;

/**
 * Shared "the run actually observed something" assertions for the
 * Slartibartfast empirical tests (NullableScan, GrpcResearch,
 * AmbiguousGoal, Recursive). These tests are deliberately
 * outcome-tolerant — DONE / FAILED / ESCALATED / STOPPED are all
 * valid empirical results. But the test still has to fail when the
 * state is hollow: empty iterations, no LLM calls recorded, missing
 * recipe artefact on DONE. Otherwise "grün aber leer" sneaks in.
 *
 * <p>None of these helpers pin a specific outcome — they pin
 * <em>aliveness</em>. Use them at the end of every empirical Slart
 * test alongside the existing status-in-set assertion.
 */
final class SlartibartfastAssertions {

    private SlartibartfastAssertions() {}

    /**
     * Asserts the architectState carries proof that the engine
     * actually executed phases. Specifically:
     * <ul>
     *   <li>{@code iterations} is a non-empty list — at least one
     *       phase iteration was attempted;</li>
     *   <li>{@code llmCallRecords} is a non-empty list — at least
     *       one real LLM round-trip was made (auditLlmCalls is on
     *       by default).</li>
     * </ul>
     * <p>If either is empty the engine never moved past start(),
     * which makes any "status=DONE" claim suspect.
     */
    static void assertEngineExecuted(Map<String, Object> state) {
        Object iters = state.get("iterations");
        assertThat(iters)
                .as("architectState.iterations must be present — proof " + "the engine ran phases")
                .isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> iterList = (List<Map<String, Object>>) iters;
        assertThat(iterList)
                .as("at least one phase iteration must be recorded — "
                        + "empty iterations means the engine never moved "
                        + "past start()")
                .isNotEmpty();

        Object calls = state.get("llmCallRecords");
        assertThat(calls)
                .as("architectState.llmCallRecords must be present — " + "auditLlmCalls is enabled by default")
                .isInstanceOf(List.class);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> callList = (List<Map<String, Object>>) calls;
        assertThat(callList)
                .as("at least one LLM call must be recorded — empty "
                        + "llmCallRecords with status=DONE would mean "
                        + "the engine reached terminal without thinking")
                .isNotEmpty();
    }

    /**
     * Outcome-conditional content check. Different terminal statuses
     * carry different evidence:
     * <ul>
     *   <li><b>DONE</b> — {@code persistedRecipePath} non-blank AND
     *       {@code proposedRecipe.yaml} ≥ 200 chars. Without those
     *       the run claims success but produced no artefact.</li>
     *   <li><b>FAILED</b> / <b>ESCALATED</b> — {@code failureReason}
     *       non-blank. A failure without a reason is silent failure.</li>
     *   <li><b>STOPPED</b> — accepted as-is (external stop).</li>
     * </ul>
     */
    @SuppressWarnings("unchecked")
    static void assertOutcomeEvidence(Map<String, Object> state) {
        String status = (String) state.get("status");
        switch (status == null ? "" : status) {
            case "DONE" -> {
                Object path = state.get("persistedRecipePath");
                assertThat(path)
                        .as("DONE outcome must have persistedRecipePath set "
                                + "— that's the artefact path the run "
                                + "produced")
                        .isNotNull();
                assertThat((String) path)
                        .as("persistedRecipePath must be non-blank")
                        .isNotBlank();
                Object recipe = state.get("proposedRecipe");
                assertThat(recipe)
                        .as("DONE outcome must include proposedRecipe with " + "the generated content")
                        .isInstanceOf(Map.class);
                Map<String, Object> recipeMap = (Map<String, Object>) recipe;
                Object yaml = recipeMap.get("yaml");
                assertThat(yaml)
                        .as("proposedRecipe.yaml must carry the recipe text")
                        .isInstanceOf(String.class);
                String yamlText = (String) yaml;
                assertThat(yamlText.length())
                        .as(
                                "recipe yaml must be ≥ 200 chars to count as a " + "real artefact (got %d)",
                                yamlText.length())
                        .isGreaterThanOrEqualTo(200);
                String schema = (String) state.get("outputSchemaType");
                if ("VOGON_PLAN".equals(schema) || "MAGRATHEA_WORKFLOW".equals(schema)) {
                    // A plan document, not a recipe: one plan grammar, parsed by
                    // the one plan parser (name/engine keys do not apply).
                    var plan = MagratheaWorkflowLoader.parseYaml("slart-plan", yamlText);
                    assertThat(plan.states()).as("plan must declare states").isNotEmpty();
                    assertThat(plan.states())
                            .as("plan startState must be one of its states")
                            .containsKey(plan.startState());
                } else {
                    assertThat(yamlText)
                            .as("recipe yaml should contain at least 'name:' and "
                                    + "'engine:' keys — those are the structural "
                                    + "minimum of a Vance recipe")
                            .contains("name:")
                            .contains("engine:");
                }
            }
            case "FAILED", "ESCALATED" -> {
                Object reason = state.get("failureReason");
                assertThat(reason)
                        .as("%s outcome must have a failureReason — " + "silent failure is the bug pattern", status)
                        .isInstanceOf(String.class);
                assertThat((String) reason)
                        .as("failureReason must be non-blank")
                        .isNotBlank();
            }
            case "STOPPED" -> {
                // External stop — no specific evidence required.
            }
            default -> {
                throw new AssertionError("Unexpected Slart status '" + status + "' — "
                        + "expected one of DONE/FAILED/ESCALATED/STOPPED");
            }
        }
    }

    /**
     * Convenience: run {@link #assertEngineExecuted} + {@link
     * #assertOutcomeEvidence} together. The standard "this empirical
     * test observed something meaningful" guard.
     */
    static void assertSubstantiveRun(Map<String, Object> state) {
        assertEngineExecuted(state);
        assertOutcomeEvidence(state);
    }

    /**
     * Pulls the recipe yaml string off the architectState, or
     * {@code null} when no recipe was proposed (typical for FAILED
     * outcomes). Useful for result-export.
     */
    @SuppressWarnings("unchecked")
    static @Nullable String recipeYaml(Map<String, Object> state) {
        Object recipe = state.get("proposedRecipe");
        if (!(recipe instanceof Map)) return null;
        Object yaml = ((Map<String, Object>) recipe).get("yaml");
        return yaml instanceof String s ? s : null;
    }
}
