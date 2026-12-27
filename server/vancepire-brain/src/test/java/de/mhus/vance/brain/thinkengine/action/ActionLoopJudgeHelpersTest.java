package de.mhus.vance.brain.thinkengine.action;

import static org.assertj.core.api.Assertions.assertThat;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import java.util.List;
import org.junit.jupiter.api.Test;

class ActionLoopJudgeHelpersTest {

    private static final ToolExecutionRequest CALL = ToolExecutionRequest.builder()
            .id("c1")
            .name("web_fetch")
            .arguments("{}")
            .build();

    private final List<ChatMessage> messages = List.of(
            UserMessage.from("old question"),
            UserMessage.from("read the invoice"),
            AiMessage.from(CALL),
            ToolExecutionResultMessage.from(CALL, "404 not found"),
            AiMessage.from("trying the runner"));

    @Test
    void firstCheck_showsTheTurnWithItsResults() {
        String out = ActionLoopJudgeHelpers.transcript(messages, 1, 0, null);

        assertThat(out)
                .contains("old question", "read the invoice", "CALL web_fetch", "RESULT web_fetch: 404 not found")
                .doesNotContain("your last check");
    }

    @Test
    void laterCheck_separatesWhatIsNew() {
        String out = ActionLoopJudgeHelpers.transcript(messages, 1, 4, "fetching");

        assertThat(out.indexOf("404 not found")).isLessThan(out.indexOf("your last check: extend (fetching)"));
        assertThat(out.indexOf("trying the runner")).isGreaterThan(out.indexOf("your last check"));
    }
}
