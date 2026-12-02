package de.mhus.vance.brain.inbox.handlers;

import de.mhus.vance.api.inbox.InboxItemIdRequest;
import de.mhus.vance.api.ws.MessageType;
import de.mhus.vance.api.ws.WebSocketEnvelope;
import de.mhus.vance.brain.inbox.InboxMapper;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.ws.ConnectionContext;
import de.mhus.vance.brain.ws.WebSocketSender;
import de.mhus.vance.brain.ws.WsHandler;
import de.mhus.vance.shared.inbox.MaximegalonDocument;
import de.mhus.vance.shared.inbox.MaximegalonService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import java.io.IOException;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.WebSocketSession;
import tools.jackson.databind.ObjectMapper;

@Component
@RequiredArgsConstructor
public class InboxArchiveHandler implements WsHandler {

    private final ObjectMapper objectMapper;
    private final WebSocketSender sender;
    private final MaximegalonService inboxService;
    private final RequestAuthority authority;

    @Override
    public String type() {
        return MessageType.INBOX_ARCHIVE;
    }

    @Override
    public void handle(ConnectionContext ctx, WebSocketSession wsSession, WebSocketEnvelope envelope)
            throws IOException {
        InboxItemIdRequest request;
        try {
            request = objectMapper.convertValue(envelope.getData(), InboxItemIdRequest.class);
        } catch (IllegalArgumentException e) {
            sender.sendError(wsSession, envelope, 400, "Invalid inbox-archive payload: " + e.getMessage());
            return;
        }
        if (request == null
                || request.getItemId() == null
                || request.getItemId().isBlank()) {
            sender.sendError(wsSession, envelope, 400, "itemId is required");
            return;
        }
        Optional<MaximegalonDocument> existing = inboxService.findById(ctx.getTenantId(), request.getItemId());
        if (existing.isEmpty()) {
            sender.sendError(wsSession, envelope, 404, "Inbox item not found");
            return;
        }
        MaximegalonDocument item = existing.get();
        authority.enforce(
                ctx,
                new Resource.InboxItem(
                        item.getTenantId() == null ? "" : item.getTenantId(),
                        item.getId() == null ? "" : item.getId(),
                        item.getAssignedToUserId() == null ? "" : item.getAssignedToUserId()),
                Action.WRITE);

        Optional<MaximegalonDocument> updated =
                inboxService.archive(ctx.getTenantId(), request.getItemId(), ctx.getUserId());
        if (updated.isEmpty()) {
            sender.sendError(wsSession, envelope, 404, "Inbox item not found");
            return;
        }
        sender.sendReply(wsSession, envelope, MessageType.INBOX_ARCHIVE, InboxMapper.toDto(updated.get()));
    }
}
