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
 * Snapshot of a single persisted chat message for the chat-history REST
 * endpoint ({@code GET /brain/{tenant}/sessions/{id}/messages}).
 *
 * <p>Distinct from {@link ChatMessageAppendedData}, which is the push
 * notification fired when a message is persisted: this DTO is the pull
 * result for loading history on chat-editor mount.
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
@JsonInclude(JsonInclude.Include.NON_NULL)
@GenerateTypeScript("chat")
public class ChatMessageDto {

    private String messageId;

    private String thinkProcessId;

    /**
     * Name of the producing think-process — the same value the live
     * {@code chat-message-appended} frame carries. Lets a client tell a
     * worker's note apart from the session's own chat turn after a history
     * reload, not only while streaming.
     *
     * <p>{@code null} when the process row is gone (history outlives a
     * deleted process).
     */
    private @Nullable String processName;

    private ChatRole role;

    private String content;

    /**
     * The model's reasoning ("thinking") text for ASSISTANT messages —
     * the {@code <think>…</think>} / Harmony-{@code analysis} markup that
     * was stripped from {@link #content} but captured per turn so the
     * user can review the model's train of thought. {@code null} for
     * models without reasoning markup, for non-ASSISTANT roles, and for
     * legacy rows persisted before this field existed. Clients render it
     * as a collapsible "thoughts" section under the reply.
     */
    private @Nullable String thinking;

    private @Nullable Instant createdAt;

    /**
     * Optional structured metadata that travels alongside the
     * message content — typed side-channels such as {@code actionType},
     * {@code kind} or {@code questionsAnswered}. Questions to the user
     * are not meta: they travel in {@link #content} as a
     * {@code questions} fence (spec doc-kind-questions).
     */
    private @Nullable Map<String, Object> meta;

    /**
     * User-id of the sender for USER-role messages — see
     * {@code planning/archive/multi-user-sessions.md} §3.5.
     *
     * <p>{@code null} for non-USER roles (ASSISTANT, SYSTEM) and for
     * legacy rows persisted before the multi-user fields existed.
     * Clients fall back to {@code session.userId} when {@code null}.
     */
    private @Nullable String senderUserId;

    /**
     * Display-name of the sender captured at write time — used by the
     * chat-UI to render speaker labels and color-coding without an
     * extra user lookup per turn. {@code null} for non-USER roles and
     * for legacy rows.
     */
    private @Nullable String senderDisplayName;

    /**
     * {@code true} when this USER turn explicitly addressed the agent
     * (mention) or the session was not in collaboration-mode at receive
     * time. {@code false} marks a background turn — persisted for
     * context but did not wake the agent.
     *
     * <p>Default {@code true} keeps backward compatibility: legacy 1:1
     * turns and every ASSISTANT/SYSTEM turn are always "addressed".
     */
    @Builder.Default
    private boolean addressedToAgent = true;
}
