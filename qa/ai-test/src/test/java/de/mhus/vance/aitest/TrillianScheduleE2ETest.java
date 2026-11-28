package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.trillian.TrillianHeartbeatTick;
import de.mhus.vance.brain.trillian.TrillianScheduleStore;
import de.mhus.vance.brain.trillian.TrillianWakeupService;
import de.mhus.vance.brain.trillian.tools.ScheduleAddTool;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.time.Instant;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

/**
 * End-to-end for A4: an appointment on the Trillian's own schedule comes
 * up as a {@code [schedule_due]} self-check finding — Java decides that it
 * is due, the loop's model decides what to do about it. The wake claim
 * fires exactly once and the one-shot does not accumulate (D10).
 */
@Tag("llm")
class TrillianScheduleE2ETest extends AbstractTrillianE2ETest {

    @Autowired
    private ScheduleAddTool scheduleAddTool;

    @Autowired
    private TrillianScheduleStore scheduleStore;

    @Autowired
    private TrillianHeartbeatTick heartbeatTick;

    @Autowired
    private TrillianWakeupService wakeupService;

    @Test
    void dueSchedule_reachesTheLoopAsSelfCheckFinding() throws Exception {
        Pair pair = bootstrap("trillian-e2e-sched", "trillian-void");
        ToolInvocationContext ctx =
                new ToolInvocationContext(TENANT, pair.home(), pair.loopSessionId(), pair.loopId(), pair.account());

        // The loop files its own appointments — durable, in its home.
        Map<String, Object> added = scheduleAddTool.invoke(
                Map.of(
                        "name", "standup",
                        "label", "Standup",
                        "payload", "Ask the team for their status.",
                        "due", Instant.now().minusSeconds(30).toString()),
                ctx);
        assertThat(String.valueOf(added)).contains("standup");

        // Wait for the loop to settle (IDLE). The self-check ladder is NOT
        // made due: an appointment fires on the scan grid, independent of
        // the loop's next look around (plan §4.4).
        assertThat(pollUntil(
                        Duration.ofSeconds(180),
                        () -> thinkProcessService
                                        .findById(pair.loopId())
                                        .orElseThrow()
                                        .getStatus()
                                == de.mhus.vance.api.thinkprocess.ThinkProcessStatus.IDLE))
                .as("the loop should go idle after its start")
                .isTrue();
        ThinkProcessDocument idle = thinkProcessService.findById(pair.loopId()).orElseThrow();
        assertThat(wakeupService.isDue(idle, Instant.now()))
                .as("the ladder is not due — only the appointment is")
                .isFalse();
        assertThat(wakeupService.isScheduleDue(idle, Instant.now()))
                .as("schedule_add marks the loop with its earliest appointment")
                .isTrue();

        heartbeatTick.tick();

        // The wake crossed a server boundary once: one self-check message,
        // carrying the schedule as a finding.
        Document wake = pollForOne(
                "engine_messages",
                Filters.and(Filters.eq("targetProcessId", pair.loopId()), Filters.eq("command", "trillian_self_check")),
                Duration.ofSeconds(30));
        assertThat(wake).isNotNull();
        assertThat(String.valueOf(wake.get("payload"))).contains("schedule_due").contains("standup");

        // D10: the one-shot fired once and is done — no accumulation.
        TrillianScheduleStore.Schedule schedule =
                scheduleStore.find(TENANT, pair.home(), "standup").orElseThrow();
        assertThat(schedule.enabled()).isFalse();

        // And it does not fire again on the next scan.
        heartbeatTick.tick();
        assertThat(findAll(
                        "engine_messages",
                        Filters.and(
                                Filters.eq("targetProcessId", pair.loopId()),
                                Filters.eq("command", "trillian_self_check"))))
                .hasSize(1);
    }

    @Test
    void scheduleNames_withASlash_areRefused() {
        Pair pair = bootstrap("trillian-e2e-sched-name", "trillian-void");
        ToolInvocationContext ctx =
                new ToolInvocationContext(TENANT, pair.home(), pair.loopSessionId(), pair.loopId(), pair.account());

        assertThatThrownBy(() ->
                        scheduleAddTool.invoke(Map.of("name", "work/standup", "payload", "x", "every", "1h"), ctx))
                .isInstanceOf(de.mhus.vance.toolpack.ToolException.class)
                .hasMessageContaining("invalid");
    }
}
