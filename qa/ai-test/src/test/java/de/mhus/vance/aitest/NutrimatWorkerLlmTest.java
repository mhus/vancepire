package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import java.time.Duration;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end: Arthur spawns a Nutrimat nature <b>as a worker</b> — the
 * "Arthur starts Nutrimat instead of Ford" path. The user names the recipe
 * explicitly so the delegation is deterministic; the assertion is the same
 * shape as {@code ArthurFordRecipeTest}: a child process appears with
 * {@code thinkEngine = "nutrimat-janx"} and {@code parentProcessId = arthur},
 * and the worker produces an assistant reply.
 *
 * <p>LLM-driven — requires {@code confidential/init-settings.yaml}. Tag
 * {@code llm}: runs in {@code scripts/qa.sh all} / per-name.
 */
@Tag("llm")
class NutrimatWorkerLlmTest extends AbstractAiTest {

    @Test
    void arthurDelegatesToANutrimatJanxWorker() throws Exception {
        String arthurId = connectAndCreateSession("instant-hole");

        // Naming the recipe explicitly is the reliable way to exercise the
        // Arthur → Nutrimat delegation path — the spawn tool accepts explicit
        // recipe names for every recipe, listed or not.
        FootProcess.InputResult chat = foot.chat("Please delegate this lookup to a worker using recipe nutrimat-janx: "
                + "what year was Java 17 released as LTS? Reply with the year "
                + "and one sentence about whether it is still the latest LTS.");
        assertThat(chat.kind()).isEqualTo("CHAT");

        Document worker = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkEngine", "nutrimat-janx"),
                        Filters.eq("parentProcessId", arthurId)),
                Duration.ofSeconds(180));
        assertThat(worker)
                .as("Arthur should spawn a nutrimat-janx worker within 180s — see "
                        + foot.workdir().resolve("foot.log") + " and target/ai-test/brain.log on failure")
                .isNotNull();

        String workerId = worker.getObjectId("_id").toHexString();
        Document workerReply = pollForOne(
                "chat_messages",
                Filters.and(Filters.eq("thinkProcessId", workerId), Filters.eq("role", "ASSISTANT")),
                Duration.ofSeconds(150));
        assertThat(workerReply)
                .as("the nutrimat-janx worker should answer its turn — the Ford-shaped "
                        + "worker contract (one synchronous reply per steer)")
                .isNotNull();
        assertThat(workerReply.getString("content")).isNotBlank();
    }
}
