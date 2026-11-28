package de.mhus.vance.brain.enginemessage;

import de.mhus.vance.brain.thinkengine.ProcessEventEmitter;
import de.mhus.vance.shared.enginemessage.EngineMessageDocument;
import de.mhus.vance.shared.enginemessage.EngineMessageService;
import de.mhus.vance.shared.thinkprocess.PendingMessageDocument;
import de.mhus.vance.shared.thinkprocess.PendingMessageMapper;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Delivers an engine-to-engine message: persists it via
 * {@link EngineMessageService#acceptDelivery} (idempotent) and schedules a lane
 * turn of the target through {@link ProcessEventEmitter#scheduleTurn}.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class EngineMessageRouter {

    private final EngineMessageService engineMessageService;
    private final ThinkProcessService thinkProcessService;
    private final ProcessEventEmitter eventEmitter;

    /**
     * Routes {@code message} to {@code targetProcessId}. Returns
     * {@code true} when the message was durably accepted.
     */
    public boolean dispatch(
            @Nullable String senderProcessId,
            String targetProcessId,
            PendingMessageDocument message) {

        Optional<ThinkProcessDocument> targetOpt = thinkProcessService.findById(targetProcessId);
        if (targetOpt.isEmpty()) {
            log.warn("dispatch: target process not found id='{}'", targetProcessId);
            return false;
        }
        ThinkProcessDocument target = targetOpt.get();

        // One mapping for both routes into EngineMessageDocument. This used to
        // be a private copy here, and the copy is what dropped
        // fromUserDisplayName and activeInbox: both were added to the
        // ThinkProcessService bridge when they were introduced, and a field
        // that stops at this hop simply arrives as null at the engine, with
        // nothing reporting it. See PendingMessageMapper.
        EngineMessageDocument doc = PendingMessageMapper.toEngineMessage(
                message, targetProcessId, target.getTenantId(),
                senderProcessId == null ? "" : senderProcessId);

        engineMessageService.acceptDelivery(doc);
        eventEmitter.scheduleTurn(doc.getTargetProcessId());
        log.debug(
                "dispatch: target={} messageId={} type={}",
                doc.getTargetProcessId(),
                doc.getMessageId(),
                doc.getType());
        return true;
    }
}
