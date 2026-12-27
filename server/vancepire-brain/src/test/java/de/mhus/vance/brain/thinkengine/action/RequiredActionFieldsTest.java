package de.mhus.vance.brain.thinkengine.action;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.arthur.ArthurActionSchema;
import de.mhus.vance.brain.eddie.EddieActionSchema;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class RequiredActionFieldsTest {

    @Test
    void aTextInTheWrongField_doesNotCount() {
        // observed with deepseek-v4-pro: the task of a DELEGATE in 'content'
        String hint = RequiredActionFields.missing(
                action("DELEGATE", Map.of("content", "write two sentences")), ArthurActionSchema.REQUIRED_FIELDS);

        assertThat(hint).contains("DELEGATE").contains("'prompt'");
    }

    @Test
    void aBlankStandIn_isMissing_andOnlyTheAbsentFieldIsNamed() {
        String hint = RequiredActionFields.missing(
                action("LEARN", Map.of("scope", "fact", "content", "  ")), EddieActionSchema.REQUIRED_FIELDS);

        assertThat(hint).contains("'content'").doesNotContain("'scope'");
    }

    @Test
    void anEmptyList_isMissing() {
        assertThat(RequiredActionFields.missing(
                        action("PROPOSE_PLAN", Map.of("plan", "1. do it", "todos", List.of())),
                        ArthurActionSchema.REQUIRED_FIELDS))
                .contains("'todos'");
    }

    @Test
    void aCompleteAction_andOneWithAFallbackForItsText_pass() {
        assertThat(RequiredActionFields.missing(
                        action("DELEGATE", Map.of("prompt", "write")), ArthurActionSchema.REQUIRED_FIELDS))
                .isNull();
        assertThat(RequiredActionFields.missing(action("ANSWER", Map.of()), ArthurActionSchema.REQUIRED_FIELDS))
                .isNull();
    }

    private static EngineAction action(String type, Map<String, Object> params) {
        return new EngineAction(type, "because", params);
    }
}
