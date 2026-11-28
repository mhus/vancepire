package de.mhus.vance.brain.bootstrap;

import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.shared.enginemessage.EngineMessageService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import jakarta.annotation.PostConstruct;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Boot-time recovery for the {@code engine_messages} collection: every think-process with
 * delivered-but-not-drained messages gets a lane turn, so the engine catches up on inbox traffic
 * that arrived right before the previous process stopped.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EngineMessageReplayer {

    private final EngineMessageService engineMessageService;
    private final ThinkProcessService thinkProcessService;
    private final ProcessEventEmitter eventEmitter;

    @PostConstruct
    void replay() {
        replayInbox();
    }

    /**
     * Inbox-drain pass — visible for tests that need to trigger a replay outside of the boot
     * lifecycle. Idempotent: messages already drained stay drained, fresh inbox entries get a lane
     * wakeup. Safe to call any number of times.
     */
    public void replayInbox() {
        Set<String> pendingTargets = engineMessageService.findPendingTargetProcessIds();
        if (pendingTargets.isEmpty()) {
            log.info("EngineMessageReplayer: no pending inbox to drain");
            return;
        }
        int triggered = 0;
        int skippedMissing = 0;
        for (String processId : pendingTargets) {
            if (thinkProcessService.findById(processId).isEmpty()) {
                skippedMissing++;
                continue;
            }
            eventEmitter.scheduleTurn(processId);
            triggered++;
        }
        log.info(
                "EngineMessageReplayer: {} target(s) with pending inbox — {} lane wakeup(s) scheduled, "
                        + "{} skipped (process gone)",
                pendingTargets.size(),
                triggered,
                skippedMissing);
    }
}
