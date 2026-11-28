package de.mhus.vance.api.chat;

import com.fasterxml.jackson.annotation.JsonInclude;
import de.mhus.vance.api.annotations.GenerateTypeScript;
import java.time.Instant;
import java.util.Map;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import org.jspecify.annotations.Nullable;

/**
 * Payload of the {@code chat-message-appended} server notification.
 *
 * <p>Fires every time a {@code ChatMessageDocument} is persisted for a
 * process the connected client owns. The client renders the message in its
 * UI — user echoes, assistant replies, system notes all arrive through
 * this same channel.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("chat")
public class ChatMessageAppendedData {

    private String chatMessageId;

    private String thinkProcessId;

    private String processName;

    private ChatRole role;

    private String content;

    /**
     * The model's reasoning ("thinking") text for ASSISTANT messages —
     * mirrors {@link ChatMessageDto#getThinking()}. {@code null} unless
     * the model emitted reasoning markup that was stripped from
     * {@link #content}. Clients render it as a collapsible "thoughts"
     * section under the reply.
     */
    private @Nullable String thinking;

    private @Nullable Instant createdAt;

    /**
     * Optional structured metadata mirroring
     * {@link ChatMessageDto#getMeta()}.
     */
    private @Nullable Map<String, Object> meta;

    /**
     * User-id of the sender for USER-role messages — mirrors
     * {@link ChatMessageDto#getSenderUserId()}. See
     * {@code planning/archive/multi-user-sessions.md} §3.5.
     */
    private @Nullable String senderUserId;

    /**
     * Display-name of the sender at write time — mirrors
     * {@link ChatMessageDto#getSenderDisplayName()}.
     */
    private @Nullable String senderDisplayName;

    /**
     * {@code true} when this USER turn explicitly addressed the agent
     * or the session was not in collaboration-mode. Default keeps the
     * existing wake-on-every-message behaviour intact.
     */
    @Builder.Default
    private boolean addressedToAgent = true;
}
