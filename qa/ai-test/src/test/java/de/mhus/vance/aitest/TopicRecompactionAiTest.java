package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.mongodb.client.model.Filters;
import com.mongodb.client.model.Sorts;
import de.mhus.vance.api.inbox.AnswerOutcome;
import de.mhus.vance.api.inbox.AnswerPayload;
import de.mhus.vance.api.inbox.ResolvedBy;
import de.mhus.vance.api.thinkprocess.TodoItem;
import de.mhus.vance.api.thinkprocess.TodoStatus;
import de.mhus.vance.brain.memory.RecompactionTags;
import de.mhus.vance.brain.thinkengine.plan.PlanModeService;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end validation of {@code planning/archive/topic-recompaction.md}.
 *
 * <p>Drives Arthur through the realistic prefix — two USER turns about
 * topic A, then a plan-mode trigger for sub-topic B. Once Arthur lands
 * on {@code PROPOSE_PLAN} (mode {@code PLANNING}, todos persisted), the
 * test fast-forwards the execution programmatically: marks the todos
 * {@code COMPLETED} and invokes
 * {@link PlanModeService#maybeOfferRecompaction} directly. The hook
 * posts a {@code RECOMPACTION_OFFER} inbox-item; the test then injects
 * an APPROVAL-accept via {@link MaximegalonService#answer}; the
 * {@code RecompactionOfferAnsweredListener} reacts by calling
 * {@code MemoryCompactionService.compactRange} — which uses the LLM
 * for the summary.
 *
 * <p>Asserts on the post-state:
 * <ul>
 *   <li>plan-range chat messages have {@code archivedInMemoryId} set;</li>
 *   <li>a {@code SYSTEM} chat message tagged {@code RECOMPACTION:*}
 *       sits at the end of the range;</li>
 *   <li>a {@code MemoryDocument} of kind {@code ARCHIVED_CHAT} exists
 *       with recompaction metadata.</li>
 * </ul>
 *
 * <p>LLM cost — typically 4 calls: two chitchat turns + the plan
 * proposal + the summariser. Aborts cleanly when no default AI
 * provider key is configured.
 *
 * <p>Run via {@code scripts/qa.sh -Dtest=TopicRecompactionAiTest}.
 */
@Tag("llm")
class TopicRecompactionAiTest extends AbstractAiTest {

    /** Window for Arthur to reach PROPOSE_PLAN over the LLM. */
    private static final Duration PLAN_TIMEOUT = Duration.ofSeconds(300);

    /** Window for the summariser LLM call after Accept. */
    private static final Duration SUMMARY_TIMEOUT = Duration.ofSeconds(180);

    @Autowired private PlanModeService planModeService;
    @Autowired private ThinkProcessService thinkProcessService;
    @Autowired private MaximegalonService inboxItemService;

    @Test
    void planCompletion_acceptOffer_compactsTheRange() throws Exception {
        assumeAiProviderConfigured();

        String arthurId = connectAndCreateSession("instant-hole");

        // ─── Topic A: two USER turns of context ───────────────────────
        // The hook requires ≥ 2 USER turns before the MODE:plan marker
        // (else the plan WAS the conversation and folding it away would
        // empty the chat). Cheap chitchat — the LLM responds, we don't
        // assert on its replies.
        foot.chat("Hi, ich denke über meinen Refactor-Plan für Topic A nach.");
        foot.chat("Genau, Topic A hat schon Architektur-Implikationen. "
                + "Bevor wir das angehen, will ich zuerst eine Sub-Aufgabe "
                + "erledigen.");

        // ─── Topic B trigger: Arthur should plan, with tiny todos ─────
        // Hypothetical hint — Arthur doesn't need workspace tools for
        // a planning-only exercise. Keep the plan small (1–2 todos) so
        // PROPOSE_PLAN lands quickly and the range is bounded.
        foot.chat("Bitte plane jetzt eine triviale Sub-Aufgabe — "
                + "'Erstelle eine Auth-Setup-Checkliste mit 2 Schritten'. "
                + "Du musst nichts implementieren oder ausführen — nur den "
                + "Plan via PROPOSE_PLAN vorschlagen, mit GENAU 2 Todos. "
                + "Falls du keinen Quellcode-Zugriff brauchst, ist das in "
                + "Ordnung — der Plan darf hypothetisch sein.");

        // Wait for Arthur to reach PLANNING with non-empty todos.
        Document inPlanning = pollForOne(
                "think_processes",
                Filters.and(
                        Filters.eq("_id", new ObjectId(arthurId)),
                        Filters.eq("mode", "PLANNING")),
                PLAN_TIMEOUT);
        assertThat(inPlanning)
                .as("Arthur should reach PLANNING mode within %ds — "
                                + "check %s for action history",
                        PLAN_TIMEOUT.toSeconds(),
                        foot.workdir().resolve("foot.log"))
                .isNotNull();
        @SuppressWarnings("unchecked")
        List<Document> todos = inPlanning.getList("todos", Document.class);
        assertThat(todos).as("PROPOSE_PLAN must persist a non-empty TodoList")
                .isNotNull().isNotEmpty();

        // MODE:plan tag must be on the plan chat-message — this is what
        // the recompaction range anchors on. The handler emits the tag
        // via historyTagSink which the engine flushes onto the assistant
        // message that carries the plan text.
        Document planMessage = pollForOne(
                "chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("tags", "MODE:plan")),
                Duration.ofSeconds(30));
        assertThat(planMessage)
                .as("MODE:plan-tagged chat message must exist after PROPOSE_PLAN")
                .isNotNull();

        // ─── Fast-forward the execution ───────────────────────────────
        // The recompaction-offer hook fires from inside handleTodoUpdate
        // when all todos are COMPLETED. We bypass the LLM's TODO_UPDATE
        // loop by marking the todos completed via the service, then
        // invoking the hook directly — equivalent to what the handler
        // would do at the end of the LLM-driven TODO_UPDATE loop.
        ThinkProcessDocument arthur = thinkProcessService.findById(arthurId)
                .orElseThrow();
        Map<String, TodoStatus> completion = new LinkedHashMap<>();
        for (TodoItem t : arthur.getTodos()) {
            completion.put(t.getId(), TodoStatus.COMPLETED);
        }
        thinkProcessService.updateTodoStatuses(arthurId, completion);
        ThinkProcessDocument refreshed = thinkProcessService.findById(arthurId)
                .orElseThrow();
        planModeService.maybeOfferRecompaction(refreshed);

        // ─── Inbox offer must appear ──────────────────────────────────
        Document offerDoc = pollForOne(
                MaximegalonDocument.COLLECTION,
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("originProcessId", arthurId),
                        Filters.eq("tags", RecompactionTags.TAG_INBOX_OFFER)),
                Duration.ofSeconds(15));
        assertThat(offerDoc)
                .as("RECOMPACTION_OFFER inbox-item should appear after the hook fires")
                .isNotNull();
        String offerId = offerDoc.getObjectId("_id").toHexString();

        // Payload sanity — listener reads these back to drive compactRange.
        @SuppressWarnings("unchecked")
        Map<String, Object> payload = (Map<String, Object>) offerDoc.get("payload");
        assertThat(payload)
                .as("offer payload must carry the range coordinates")
                .containsKeys(
                        RecompactionTags.PAYLOAD_RANGE_START_AT,
                        RecompactionTags.PAYLOAD_RANGE_END_AT,
                        RecompactionTags.PAYLOAD_TOPIC_LABEL,
                        RecompactionTags.PAYLOAD_TODO_COUNT);

        // ─── Accept the offer ─────────────────────────────────────────
        Map<String, Object> value = new LinkedHashMap<>();
        value.put("approved", true);
        AnswerPayload approval = AnswerPayload.builder()
                .outcome(AnswerOutcome.DECIDED)
                .value(value)
                .answeredBy("test")
                .build();
        Optional<MaximegalonDocument> answered = inboxItemService.answer(
                TENANT, offerId, approval, ResolvedBy.USER);
        assertThat(answered).as("inbox-item answer should succeed").isPresent();

        // ─── Post-conditions ──────────────────────────────────────────
        // The listener calls compactRange asynchronously off the
        // Spring event — wait for the SYSTEM-marker to land. createdAt
        // is one ms past the last range row.
        Document systemMarker = pollForOne(
                "chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("role", "SYSTEM"),
                        Filters.regex("tags", "^RECOMPACTION:")),
                SUMMARY_TIMEOUT);
        assertThat(systemMarker)
                .as("SYSTEM marker with RECOMPACTION:* tag should appear after Accept "
                        + "— summariser may be slow, waited up to %ds",
                        SUMMARY_TIMEOUT.toSeconds())
                .isNotNull();
        assertThat(systemMarker.getString("content"))
                .as("SYSTEM marker should carry the summary text")
                .isNotBlank();

        // The plan-range messages should have archivedInMemoryId set —
        // they fall out of activeHistory() and the LLM next turn sees
        // only the summary marker plus the Topic-A chitchat.
        List<Document> archived = findAll("chat_messages",
                Filters.and(
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.exists("archivedInMemoryId", true),
                        Filters.ne("archivedInMemoryId", null)));
        assertThat(archived)
                .as("plan-range messages should have archivedInMemoryId set "
                        + "after compactRange")
                .isNotEmpty();

        // Mongo encodes the SYSTEM-marker's createdAt as a BSON Date.
        // The archived rows must all sit BEFORE the marker — chronology
        // is the contract that lets the LLM re-read the timeline.
        java.util.Date markerAt = systemMarker.getDate("createdAt");
        assertThat(markerAt).as("marker createdAt must be persisted").isNotNull();
        for (Document row : archived) {
            java.util.Date at = row.getDate("createdAt");
            if (at != null) {
                assertThat(at)
                        .as("archived row %s must precede the SYSTEM marker", row.getObjectId("_id"))
                        .isBeforeOrEqualTo(markerAt);
            }
        }

        // The memory entry exists, points at the archived ids, and
        // carries the recompaction metadata flag.
        Document memory = findOne("memories",
                Filters.and(
                        Filters.eq("tenantId", TENANT),
                        Filters.eq("thinkProcessId", arthurId),
                        Filters.eq("kind", "ARCHIVED_CHAT"),
                        Filters.eq("metadata.recompaction", true)));
        assertThat(memory)
                .as("ARCHIVED_CHAT memory entry should exist with recompaction metadata")
                .isNotNull();
        @SuppressWarnings("unchecked")
        List<String> sourceRefs = (List<String>) memory.get("sourceRefs");
        assertThat(sourceRefs)
                .as("memory.sourceRefs must reference the archived chat-message ids")
                .isNotEmpty();
    }

    /**
     * JUnit-{@code assumeTrue} that *some* default LLM provider is
     * configured. Plan-Mode + summariser are provider-agnostic — works
     * with Anthropic, Gemini, OpenAI, …. The test only needs a working
     * key for whatever {@code ai.default.provider} points at.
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
