package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.ai.ChatModelService;
import de.mhus.vance.shared.llmusage.LlmUsageDailyDocument;
import de.mhus.vance.shared.settings.SettingService;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.bson.Document;
import org.bson.types.ObjectId;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.mongodb.core.query.Criteria;
import org.springframework.data.mongodb.core.query.Query;

/**
 * The chat model picker end to end (planning/archive/model-picker.md): foot lists the
 * selectable models, switches the running chat process to another model with
 * {@code /model}, and the next real chat turn is answered — and booked — by
 * that model. Then the guard rails: a model outside {@code chat.allowed-models}
 * is refused, and {@code /model clear} returns to the recipe's model.
 *
 * <p>Real model calls on the QA tenant's Cortecs instance. The usage ledger
 * is the witness for "which model answered": it books every call under the
 * concrete provider model, so a switch that only changed the override but
 * not the request would show up as a booking on the old model.
 */
@Tag("llm")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class ModelPickerAiTest extends AbstractAiTest {

    private static final String PROJECT = "instant-hole";
    /** Not the QA tenant's default model (deepseek-v4-pro-0813), so the switch is observable. */
    private static final String PICKED = "cortecs:deepseek-v4-flash-0731";

    private static final String QUESTION = "Reply with the single word: pong";

    @Autowired
    private SettingService settingService;

    private String chatProcessId;

    @AfterEach
    void dropAllowlist() {
        settingService.deleteByPrefix(
                TENANT, SettingService.SCOPE_PROJECT, PROJECT, ChatModelService.ALLOWED_MODELS_KEY);
    }

    @Test
    @Order(1)
    void models_listsSelectableModels_andMarksTheCurrentOne() throws Exception {
        chatProcessId = connectAndCreateSession(PROJECT);

        assertThat(foot.command("/models deepseek").matched()).isTrue();

        List<String> out = foot.tailOutput(80);
        assertThat(out)
                .as("/models output:%n%s", String.join("\n", out))
                .anySatisfy(line -> assertThat(line).contains(PICKED).contains(" /1M"))
                .anySatisfy(line -> assertThat(line).startsWith("* "));
    }

    @Test
    @Order(2)
    void model_switchesTheProcess_andTheNextTurnRunsOnThePickedModel() throws Exception {
        assertThat(foot.command("/model " + PICKED).matched()).isTrue();
        boolean stored = pollUntil(Duration.ofSeconds(10), () -> PICKED.equals(override("model")));
        assertThat(stored)
                .as("override must land on the process — foot output:%n%s", String.join("\n", foot.tailOutput(20)))
                .isTrue();

        FootProcess.InputResult level = foot.input("//thinking low");
        assertThat(level.ok()).as("//thinking: %s", level.error()).isTrue();
        assertThat(override("thinking")).isEqualTo("low");

        // Only this turn's bookings should be in the project's ledger.
        mongo.remove(
                Query.query(
                        Criteria.where("tenantId").is(TENANT).and("projectId").is(PROJECT)),
                LlmUsageDailyDocument.class);

        FootProcess.InputResult turn = foot.chat(QUESTION);
        assertThat(turn.ok()).as("turn on the picked model: %s", turn.error()).isTrue();

        boolean booked = pollUntil(
                Duration.ofSeconds(30), () -> !usage("deepseek-v4-flash").isEmpty());
        assertThat(booked)
                .as("the turn must be booked on the picked model — ledger: %s", usage(""))
                .isTrue();
        assertThat(usage("deepseek-v4-pro"))
                .as("nothing of the turn may run on the recipe's model any more")
                .isEmpty();
    }

    @Test
    @Order(3)
    void model_outsideTheAllowlist_isRefused_andMissingFromTheList() throws Exception {
        settingService.setStringValue(
                TENANT, SettingService.SCOPE_PROJECT, PROJECT, ChatModelService.ALLOWED_MODELS_KEY, "*-pro*");

        assertThat(foot.command("/model " + PICKED).matched()).isTrue();
        boolean refused = pollUntil(
                Duration.ofSeconds(10),
                () -> foot.tailOutput(20).stream()
                        .anyMatch(line -> line.contains("not approved") && line.contains("chat.allowed-models")));
        assertThat(refused)
                .as("refusal must reach the user — foot output:%n%s", String.join("\n", foot.tailOutput(20)))
                .isTrue();

        assertThat(foot.command("/models").matched()).isTrue();
        List<String> out = foot.tailOutput(80);
        int start = lastIndexContaining(out, "model(s) — price");
        assertThat(start).as("/models output:%n%s", String.join("\n", out)).isGreaterThanOrEqualTo(0);
        assertThat(out.subList(start, out.size()))
                .noneSatisfy(line -> assertThat(line).contains("deepseek-v4-flash"))
                .anySatisfy(line -> assertThat(line).contains("deepseek-v4-pro"));
    }

    @Test
    @Order(4)
    void modelClear_returnsToTheRecipeModel() throws Exception {
        assertThat(foot.command("/model clear").matched()).isTrue();
        boolean cleared = pollUntil(Duration.ofSeconds(10), () -> override("model") == null);
        assertThat(cleared).as("override must be removed").isTrue();

        mongo.remove(
                Query.query(
                        Criteria.where("tenantId").is(TENANT).and("projectId").is(PROJECT)),
                LlmUsageDailyDocument.class);
        FootProcess.InputResult turn = foot.chat(QUESTION);
        assertThat(turn.ok()).as("turn after clear: %s", turn.error()).isTrue();

        boolean booked = pollUntil(
                Duration.ofSeconds(30), () -> !usage("deepseek-v4-pro").isEmpty());
        assertThat(booked)
                .as("after clear the turn runs on the recipe's model again — ledger: %s", usage(""))
                .isTrue();
    }

    // ──────────────────── helpers ────────────────────

    private Object override(String key) {
        Document process = findOne("think_processes", Filters.eq("_id", new ObjectId(chatProcessId)));
        assertThat(process).isNotNull();
        Object overrides = process.get("engineParamOverrides");
        return overrides instanceof Map<?, ?> map ? map.get(key) : null;
    }

    /** Chat-turn bookings of the project whose provider model contains {@code model}. */
    private List<String> usage(String model) {
        return findAll("llm_usage_daily", Filters.and(Filters.eq("tenantId", TENANT), Filters.eq("projectId", PROJECT)))
                .stream()
                .filter(d -> "arthur".equals(d.getString("caller")))
                .map(d -> d.getString("providerModel"))
                .filter(m -> m != null && m.contains(model))
                .toList();
    }

    private static int lastIndexContaining(List<String> lines, String needle) {
        for (int i = lines.size() - 1; i >= 0; i--) {
            if (lines.get(i).contains(needle)) {
                return i;
            }
        }
        return -1;
    }
}
