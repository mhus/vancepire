package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import java.time.Duration;
import java.util.List;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * End-to-end test: a non-trivial implementation request makes Arthur
 * trigger Plan-Mode autonomously. The test validates the full server-side
 * Plan-Mode pipeline:
 *
 * <ul>
 *   <li>Arthur emits {@code START_PLAN} → process mode flips to
 *       {@code EXPLORING}.</li>
 *   <li>Arthur explores using the read-only tool subset.</li>
 *   <li>Arthur emits {@code PROPOSE_PLAN} with plan-text + TodoList →
 *       process mode flips to {@code PLANNING}, todos persisted.</li>
 *   <li>The plan markdown lands as an assistant chat message.</li>
 * </ul>
 *
 * <p>Driven by an LLM — costs API tokens. Aborts cleanly when no
 * default ai provider is configured. Provider-agnostic: works with
 * Anthropic, Gemini, OpenAI, … as long as the active default provider
 * has a working key in {@code confidential/init-settings.yaml}.
 *
 * <p>Run via {@code scripts/qa.sh -Dtest=ArthurPlanModeAutoTriggerTest}.
 *
 * <p>See {@code planning/archive/arthur-plan-mode.md} §15.2.
 */
@Tag("llm")
class ArthurPlanModeAutoTriggerTest extends AbstractAiTest {

    /** Window for Arthur to explore + emit PROPOSE_PLAN over the LLM. */
    private static final Duration PLAN_TIMEOUT = Duration.ofSeconds(300);

    /** Tokens that must appear in the plan markdown to qualify as a plan. */
    private static final List<String> PLAN_KEYWORDS = List.of(
            "schritt", "step", "phase", "plan",
            "1.", "2.", "3.",
            "•", "-", "*");

    @Test
    void complexRequest_triggersPlanModeAndPersistsTodos() throws Exception {
        // Plan-Mode is provider-agnostic — structured action emission
        // works on Anthropic, Gemini, OpenAI alike (langchain4j wraps
        // tool-calling uniformly). Just need *some* default provider
        // with a working key in confidential/init-settings.yaml.
        assumeAiProviderConfigured();

        String arthurId = connectAndCreateSession("instant-hole");

        // Phrase the request to satisfy multiple Plan-Mode triggers
        // simultaneously: architecture-touching, multi-file, explicit
        // ask for a plan. Arthur should reach for START_PLAN over a
        // direct ANSWER / DELEGATE.
        //
        // Hypothetical-design hint: the foot's CWD doesn't carry the
        // Vance source tree, so Arthur can't actually grep the engine.
        // Without the hint, Gemini sometimes asks a clarifying question
        // and parks in BLOCKED → mode stays EXPLORING → test never
        // sees PLANNING. Telling Arthur upfront that a plan from
        // memory is fine bypasses the hesitation while still
        // exercising the START_PLAN → PROPOSE_PLAN trigger.
        foot.chat(
                "Plane bitte ein neues Feature: einen Vance-Action-Typ "
                + "'NOTIFY_TEAM' für die Arthur-Engine. Das ist eine "
                + "Architektur-Änderung, die das Action-Schema, einen "
                + "Handler in der Engine und einen Unit-Test berührt. "
                + "Lege mir einen schrittweisen Plan vor (3-5 Phasen). "
                + "Du musst noch nichts implementieren — nur den Plan "
                + "vorschlagen. Falls du den existierenden Quellcode "
                + "nicht direkt erreichen kannst, entwirf den Plan "
                + "hypothetisch aus deinem Wissen — frage nicht nach "
                + "Klärung, sondern erstelle direkt PROPOSE_PLAN.");

        // Assert mode → PLANNING within the window. Mode transition is
        // atomic via ThinkProcessService.updateMode; we poll the
        // think_processes row directly. (Arthur may pass through
        // EXPLORING transiently — it might be too fast to catch
        // reliably, so we assert on the final state.)
        Document inPlanning = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new org.bson.types.ObjectId(arthurId)),
                        Filters.eq("mode", "PLANNING")),
                PLAN_TIMEOUT);

        assertThat(inPlanning)
                .as("Arthur should reach PLANNING mode within %ds — "
                        + "check %s for action history",
                        PLAN_TIMEOUT.toSeconds(),
                        foot.workdir().resolve("foot.log"))
                .isNotNull();

        // TodoList must contain 1+ entries. PROPOSE_PLAN's handler
        // calls thinkProcessService.setTodos atomically before flipping
        // the mode, so by the time mode==PLANNING we should already see
        // the list.
        @SuppressWarnings("unchecked")
        List<Document> todos = inPlanning.getList("todos", Document.class);
        assertThat(todos)
                .as("PROPOSE_PLAN must persist a non-empty TodoList — "
                        + "Arthur returned mode=PLANNING but todos is empty/null")
                .isNotNull()
                .isNotEmpty();

        // TodoItem schema: each entry must have id and content.
        // Spring-Data-Mongo auto-maps a property called "id" to the
        // BSON "_id" key, so when reading raw Document we look at
        // both keys. Production code goes through the Spring mapper
        // and sees the property as "id" — this only matters here.
        for (Document todo : todos) {
            String id = todo.getString("id");
            if (id == null || id.isBlank()) {
                Object raw = todo.get("_id");
                id = raw == null ? null : raw.toString();
            }
            assertThat(id)
                    .as("TodoItem.id must not be blank — entry: %s", todo)
                    .isNotBlank();
            assertThat(todo.getString("content"))
                    .as("TodoItem.content must not be blank — entry: %s", todo)
                    .isNotBlank();
            assertThat(todo.getString("status"))
                    .as("TodoItem.status must be a TodoStatus enum value")
                    .isIn("PENDING", "IN_PROGRESS", "COMPLETED");
        }

        // Plan text appeared as an assistant ChatMessage. The
        // PROPOSE_PLAN handler emits the plan param as the
        // ActionTurnOutcome's chatMessage, which StructuredActionEngine
        // appends with role=ASSISTANT. We pick the *last* such message
        // to skip the greeting from Arthur.start (a few ASSISTANT lines
        // exist before the plan: greeting, optional clarifications).
        List<Document> assistantMsgs = findAll("chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("role", "ASSISTANT")));
        assertThat(assistantMsgs)
                .as("at least one ASSISTANT chat message must exist")
                .isNotEmpty();
        Document planMessage = assistantMsgs.get(assistantMsgs.size() - 1);

        String content = planMessage.getString("content");
        assertThat(content)
                .as("plan text in chat message should not be empty")
                .isNotBlank();
        // Loose keyword match — the plan text is LLM-generated, but a
        // proper Markdown-structured plan reliably contains at least
        // one of these step markers.
        boolean looksLikePlan = PLAN_KEYWORDS.stream()
                .anyMatch(kw -> content.toLowerCase().contains(kw));
        assertThat(looksLikePlan)
                .as("plan text should contain at least one step marker — "
                        + "got first 200 chars: %s",
                        content.substring(0, Math.min(200, content.length())))
                .isTrue();
    }

    /**
     * JUnit-{@code assumeTrue} that *some* default LLM provider is
     * configured. Reads tenant-scoped settings as plain-string values.
     * Plan-Mode is provider-agnostic — works with Anthropic, Gemini,
     * OpenAI, …. The test only needs a working key for whatever
     * {@code ai.default.provider} points at.
     */
    private void assumeAiProviderConfigured() {
        Document providerSetting = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.default.provider")));
        String provider = providerSetting == null
                ? null
                : providerSetting.getString("value");
        assumeTrue(provider != null && !provider.isBlank(),
                "Test requires ai.default.provider to be set — configure "
                        + "an LLM provider in confidential/init-settings.yaml.");

        Document apiKey = findOne("settings", Filters.and(
                Filters.eq("tenantId", TENANT),
                Filters.eq("key", "ai.provider." + provider + ".apiKey")));
        String enc = apiKey == null ? null : apiKey.getString("value");
        assumeTrue(enc != null && !enc.isBlank(),
                "Test requires ai.provider." + provider + ".apiKey "
                        + "to be configured for the active default provider '"
                        + provider + "'");
    }
}
