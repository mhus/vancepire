package de.mhus.vance.brain.ai.anthropic;

import com.anthropic.core.JsonValue;
import com.anthropic.models.messages.MessageCreateParams;
import de.mhus.vance.brain.ai.AiChatOptions;
import de.mhus.vance.brain.ai.CacheBoundary;
import de.mhus.vance.brain.ai.CacheTtl;
import de.mhus.vance.brain.ai.ModelCapability;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.SystemBlockKind;
import de.mhus.vance.brain.ai.ThinkingLevel;
import de.mhus.vance.brain.ai.VanceSystemMessage;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.ImageContent;
import dev.langchain4j.data.message.PdfFileContent;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.request.ChatRequestParameters;
import dev.langchain4j.model.chat.request.json.JsonArraySchema;
import dev.langchain4j.model.chat.request.json.JsonBooleanSchema;
import dev.langchain4j.model.chat.request.json.JsonEnumSchema;
import dev.langchain4j.model.chat.request.json.JsonIntegerSchema;
import dev.langchain4j.model.chat.request.json.JsonNumberSchema;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonSchemaElement;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;

/**
 * Maps a langchain4j {@link ChatRequest} to the JSON body of the
 * Anthropic Messages API as a Java {@link Map}, then applies it to a
 * {@link MessageCreateParams.Builder} via
 * {@link MessageCreateParams.Builder#putAdditionalBodyProperty}.
 *
 * <p>The whole body is built as raw JSON (Maps, Lists, Strings) instead
 * of using the SDK's typed builders for {@code system} / {@code messages}
 * / {@code tools}. Reasons:
 *
 * <ul>
 *   <li><b>cache_control</b> (the whole point of this adapter) needs to
 *       sit on the last system block, the last tool, and optionally on
 *       message blocks — the typed builders for those classes vary
 *       between SDK minor versions, but the JSON shape is stable.</li>
 *   <li><b>Tool sortability</b> — we sort tools alphabetically before
 *       writing them to the JSON, so caching is bit-stable across calls
 *       with the same tool set.</li>
 *   <li><b>Future-proof</b> — new top-level fields (cache_control on
 *       message blocks, extended thinking blocks, etc.) need no SDK
 *       upgrade to flow through.</li>
 * </ul>
 *
 * <p>Top-level params that the SDK validates strictly ({@code model},
 * {@code max_tokens}, {@code temperature}) are still set via the typed
 * builder so the SDK's own bound checks apply.
 */
final class AnthropicRequestMapper {

    /** Reused for parsing tool-call argument JSON strings into Maps —
     *  Anthropic wants the parsed object on the {@code input} field. */
    private static final ObjectMapper JSON = new ObjectMapper();

    private AnthropicRequestMapper() {}

    /**
     * Apply the request to {@code builder}, including cache markers
     * derived from {@code options}. The builder must already have
     * {@code .model(...)} and {@code .maxTokens(...)} set by the caller
     * — this method only writes raw body fields ({@code system},
     * {@code messages}, {@code tools}).
     */
    static void apply(
            MessageCreateParams.Builder builder, ChatRequest request, AiChatOptions options, ModelInfo modelInfo) {
        @Nullable Double temperature = readTemperature(request, options);
        if (temperature != null) {
            // SDK 3.x dropped the typed temperature setter; the Messages API
            // still takes the field, so it travels as a raw body property.
            builder.putAdditionalBodyProperty("temperature", JsonValue.from(temperature));
        }

        Map<String, Object> body = buildBody(request, options, modelInfo);
        for (Map.Entry<String, Object> e : body.entrySet()) {
            if ("messages".equals(e.getKey())) {
                // Typed below: `messages` is a required *typed* field of
                // MessageCreateParams — an additional body property serializes
                // but does not satisfy the required check, so the SDK refuses to
                // build the request at all (`messages` is required, but was not set).
                continue;
            }
            builder.putAdditionalBodyProperty(e.getKey(), JsonValue.from(e.getValue()));
        }
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> messages = (List<Map<String, Object>>) body.get("messages");
        builder.messages(AnthropicMessageParams.messageParams(messages));
    }

    /**
     * Build the JSON body of a Messages-API request as a Map. Returned
     * verbatim to {@link MessageCreateParams.Builder} via
     * {@code putAdditionalBodyProperty}; package-private so unit tests
     * can assert on it directly without instantiating the SDK builder.
     */
    static Map<String, Object> buildBody(ChatRequest request, AiChatOptions options, ModelInfo modelInfo) {
        Map<String, Object> body = new LinkedHashMap<>();
        CacheBoundary boundary = effectiveBoundary(options, modelInfo);
        @Nullable String ttl = ttlString(options.getCacheTtl());

        // ─── System ───────────────────────────────────────────────
        SystemSplit split = buildSystemBlocks(request, boundary, ttl);
        if (!split.system().isEmpty()) {
            body.put("system", split.system());
        }

        // ─── Tools ─────────────────────────────────────────────────
        List<Map<String, Object>> tools = buildTools(request, boundary, ttl);
        if (!tools.isEmpty()) {
            body.put("tools", tools);
        }

        // ─── Thinking ──────────────────────────────────────────────
        @Nullable Map<String, Object> thinking = buildThinking(options.getThinkingLevel());
        if (thinking != null) {
            body.put("thinking", thinking);
        }

        // ─── Sampling params ───────────────────────────────────────
        // top_p / top_k / stop_sequences. Anthropic ignores the wire
        // fields when absent; we only emit when the recipe set them.
        // seed / frequencyPenalty / presencePenalty are silently
        // dropped — Anthropic's Messages API has no equivalent.
        if (options.getTopP() != null) {
            body.put("top_p", options.getTopP());
        }
        if (options.getTopK() != null) {
            body.put("top_k", options.getTopK());
        }
        if (options.getStopSequences() != null && !options.getStopSequences().isEmpty()) {
            body.put("stop_sequences", List.copyOf(options.getStopSequences()));
        }

        // ─── Messages ──────────────────────────────────────────────
        body.put("messages", buildMessages(request, boundary, ttl, split.trailing()));
        return body;
    }

    /**
     * Build Anthropic's {@code thinking} block — {@code null} when
     * {@link ThinkingLevel#OFF} (no extended-thinking, fastest path).
     * Token budgets are tuned to match the analogous tiers on other
     * providers ({@code reasoning_effort} on OpenAI,
     * {@code thinkingLevel} on Gemini): MINIMAL=1024 (Anthropic's
     * documented minimum), LOW=2000, MEDIUM=8000, HIGH=16000.
     *
     * <p>Anthropic uses {@code budget_tokens}; max_tokens on the request
     * must be ≥ budget_tokens, but that's the engine's responsibility —
     * we don't second-guess it here.
     */
    static @Nullable Map<String, Object> buildThinking(ThinkingLevel level) {
        if (level == null || level == ThinkingLevel.OFF) {
            return null;
        }
        int budget =
                switch (level) {
                    case MINIMAL -> 1024;
                    case LOW -> 2000;
                    case MEDIUM -> 8000;
                    case HIGH -> 16000;
                    case OFF -> throw new IllegalStateException("OFF handled above");
                };
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "enabled");
        block.put("budget_tokens", budget);
        return block;
    }

    private static @Nullable Double readTemperature(ChatRequest request, AiChatOptions options) {
        ChatRequestParameters params = request.parameters();
        if (params != null && params.temperature() != null) {
            return params.temperature();
        }
        return options.getTemperature();
    }

    /**
     * Splits the request's {@link SystemMessage}s into Anthropic's top-level
     * {@code system} array (text-block form) and — for
     * {@link CacheBoundary#cachesTail()} — the trailing mid-conversation
     * system messages that carry everything non-static.
     *
     * <p>Per-message kind comes from {@link VanceSystemMessage#kind()};
     * a plain {@link SystemMessage} is treated as
     * {@link SystemBlockKind#STATIC} (safe default — engines that
     * haven't migrated yet keep their old caching behaviour).
     *
     * <ul>
     *   <li>All blocks STATIC → marker on the last block (legacy behaviour).</li>
     *   <li>Static blocks followed by dynamic ones → marker on the last STATIC.
     *       Without a tail breakpoint the dynamic blocks ride along in
     *       {@code system}, outside the cache hash; with one they leave the
     *       array entirely.</li>
     *   <li>All blocks DYNAMIC → no system-side marker. The tools-side
     *       marker (when {@link CacheBoundary#cachesTools()} holds)
     *       still fires independently.</li>
     * </ul>
     *
     * <p>Why the relocation: any edit inside {@code system} invalidates the
     * message cache along with the system cache, which would undo the history
     * breakpoint on every turn. Trailing {@code {role:"system"}} messages sit
     * <i>after</i> that marker, so changing them leaves the cached prefix
     * untouched — Anthropic's documented pattern for mid-conversation
     * instructions. Only models with
     * {@link ModelCapability#MID_CONVERSATION_SYSTEM} accept that form; the
     * boundary is demoted in {@link #effectiveBoundary} before we get here.
     */
    private static SystemSplit buildSystemBlocks(ChatRequest request, CacheBoundary boundary, @Nullable String ttl) {
        record TaggedBlock(String text, SystemBlockKind kind) {}
        List<TaggedBlock> tagged = new ArrayList<>();
        for (ChatMessage m : safeMessages(request)) {
            if (!(m instanceof SystemMessage s)) {
                continue;
            }
            String t = s.text();
            if (t == null || t.isEmpty()) {
                continue;
            }
            SystemBlockKind kind = (s instanceof VanceSystemMessage v) ? v.kind() : SystemBlockKind.STATIC;
            tagged.add(new TaggedBlock(t, kind));
        }
        if (tagged.isEmpty()) {
            return new SystemSplit(List.of(), List.of());
        }
        boolean relocate = boundary.cachesTail();

        // Find the last STATIC block — that's where the marker goes.
        // -1 means "no static block at all" → no system-side marker.
        int markerIndex = -1;
        if (boundary.cachesSystem()) {
            for (int i = tagged.size() - 1; i >= 0; i--) {
                if (tagged.get(i).kind() == SystemBlockKind.STATIC) {
                    markerIndex = i;
                    break;
                }
            }
        }

        List<Map<String, Object>> blocks = new ArrayList<>(tagged.size());
        List<Map<String, Object>> trailing = new ArrayList<>();
        for (int i = 0; i < tagged.size(); i++) {
            TaggedBlock tb = tagged.get(i);
            if (relocate && tb.kind() != SystemBlockKind.STATIC) {
                trailing.add(midConversationSystemMessage(tb.text()));
                continue;
            }
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "text");
            block.put("text", tb.text());
            if (i == markerIndex) {
                block.put("cache_control", cacheControl(ttl));
            }
            blocks.add(block);
        }
        return new SystemSplit(blocks, trailing);
    }

    /**
     * A trailing {@code {role:"system"}} message — Anthropic's documented
     * form for instructions that change mid-conversation without touching the
     * cached prefix.
     */
    private static Map<String, Object> midConversationSystemMessage(String text) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "system");
        msg.put("content", text);
        return msg;
    }

    /**
     * Anthropic's {@code system} array plus the dynamic blocks that ride
     * along after the history marker instead of inside the cached prefix.
     */
    private record SystemSplit(List<Map<String, Object>> system, List<Map<String, Object>> trailing) {}

    private static List<Map<String, Object>> buildTools(
            ChatRequest request, CacheBoundary boundary, @Nullable String ttl) {
        List<ToolSpecification> raw = request.toolSpecifications();
        if (raw == null || raw.isEmpty()) {
            return List.of();
        }
        // Stable order — caching needs bit-identical tool prefix
        // across calls. langchain4j hands us whatever the engine
        // assembled (often Map / Set ordering), which is unsafe.
        List<ToolSpecification> sorted = new ArrayList<>(raw);
        sorted.sort(Comparator.comparing(ToolSpecification::name));

        List<Map<String, Object>> out = new ArrayList<>(sorted.size());
        for (int i = 0; i < sorted.size(); i++) {
            ToolSpecification spec = sorted.get(i);
            Map<String, Object> tool = new LinkedHashMap<>();
            tool.put("name", spec.name());
            if (spec.description() != null) {
                tool.put("description", spec.description());
            }
            tool.put("input_schema", toolInputSchema(spec));
            boolean isLast = i == sorted.size() - 1;
            if (isLast && boundary.cachesTools()) {
                tool.put("cache_control", cacheControl(ttl));
            }
            out.add(tool);
        }
        return out;
    }

    /**
     * Marker on the LAST tool covers every preceding tool definition
     * too, just like the system-block rule.
     */
    private static Map<String, Object> toolInputSchema(ToolSpecification spec) {
        if (spec.parameters() == null) {
            // Anthropic still wants an object schema even for no-param
            // tools. Empty properties is the documented form.
            Map<String, Object> empty = new LinkedHashMap<>();
            empty.put("type", "object");
            empty.put("properties", Map.of());
            return empty;
        }
        return jsonSchema(spec.parameters());
    }

    private static List<Map<String, Object>> buildMessages(
            ChatRequest request, CacheBoundary boundary, @Nullable String ttl, List<Map<String, Object>> trailing) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (ChatMessage m : safeMessages(request)) {
            if (m instanceof SystemMessage) {
                continue; // lifted to top-level "system" or the trailing set
            }
            if (m instanceof UserMessage u) {
                out.add(userMessage(u, boundary, ttl));
            } else if (m instanceof AiMessage a) {
                out.add(aiMessage(a));
            } else if (m instanceof ToolExecutionResultMessage t) {
                out.add(toolResultMessage(t));
            }
            // Other future message types: skipped silently — better
            // than crashing the call when langchain4j adds a kind we
            // don't know yet.
        }
        // History breakpoint: the marker goes on the last content block of
        // the last *conversation* message — the position whose prefix is
        // identical across round-trips, so the next call's walk-back finds
        // this write. The trailing system messages follow after it; they
        // change per turn and must stay outside the cached prefix.
        if (boundary.cachesTail()) {
            placeTailMarker(out, ttl);
        }
        out.addAll(trailing);
        return out;
    }

    /**
     * Plants the history marker on the last content block of the last
     * conversation message. Messages without content are skipped
     * (defensive); when no message carries content, no marker is placed and
     * the effective boundary degrades to system+tools.
     */
    private static void placeTailMarker(List<Map<String, Object>> messages, @Nullable String ttl) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            Map<String, Object> msg = messages.get(i);
            Object content = msg.get("content");
            if (content instanceof List<?> raw && !raw.isEmpty()) {
                List<Map<String, Object>> blocks = new ArrayList<>(raw.size());
                for (Object o : raw) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> block = (Map<String, Object>) o;
                    blocks.add(block);
                }
                blocks.get(blocks.size() - 1).put("cache_control", cacheControl(ttl));
                msg.put("content", blocks);
                return;
            }
            if (content instanceof String s && !s.isEmpty()) {
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "text");
                block.put("text", s);
                block.put("cache_control", cacheControl(ttl));
                msg.put("content", List.of(block));
                return;
            }
        }
    }

    private static Map<String, Object> userMessage(UserMessage u, CacheBoundary boundary, @Nullable String ttl) {
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        List<Content> contents = u.contents();
        if (contents == null || contents.isEmpty()) {
            // Pure-text legacy path (UserMessage.from(String)).
            String text = safeSingleText(u);
            msg.put("content", text == null ? "" : text);
            return msg;
        }
        if (contents.size() == 1 && contents.get(0) instanceof TextContent textOnly) {
            // Single text block — render as plain string for cache-key
            // stability with non-multimodal turns. Not with a history
            // breakpoint: there the last message is marked and switches to
            // block form, and a message that changes shape between "last"
            // and "not last" would move the prefix hash. Tail mode renders
            // the whole conversation in uniform block form.
            if (!boundary.cachesTail()) {
                msg.put("content", textOnly.text() == null ? "" : textOnly.text());
                return msg;
            }
        }
        // Content-block array. Without a tail breakpoint the cache marker
        // lives on the LAST attachment block (image/document) — symmetric to
        // system/tools, the user's static attachments are exactly the kind of
        // prefix worth caching. With one, the tail marker subsumes it.
        msg.put("content", buildUserContentBlocks(contents, boundary, ttl));
        return msg;
    }

    private static List<Map<String, Object>> buildUserContentBlocks(
            List<Content> contents, CacheBoundary boundary, @Nullable String ttl) {
        List<Map<String, Object>> blocks = new ArrayList<>(contents.size());
        int lastAttachmentIdx = -1;
        for (int i = 0; i < contents.size(); i++) {
            Content c = contents.get(i);
            Map<String, Object> block = userContentBlock(c);
            if (block == null) {
                continue;
            }
            if (c instanceof ImageContent || c instanceof PdfFileContent) {
                lastAttachmentIdx = blocks.size();
            }
            blocks.add(block);
        }
        if (boundary != CacheBoundary.NONE && !boundary.cachesTail() && lastAttachmentIdx >= 0) {
            blocks.get(lastAttachmentIdx).put("cache_control", cacheControl(ttl));
        }
        return blocks;
    }

    private static @Nullable Map<String, Object> userContentBlock(Content c) {
        if (c instanceof TextContent t) {
            Map<String, Object> block = new LinkedHashMap<>();
            block.put("type", "text");
            block.put("text", t.text() == null ? "" : t.text());
            return block;
        }
        if (c instanceof ImageContent img) {
            return imageBlock(img);
        }
        if (c instanceof PdfFileContent pdf) {
            return pdfBlock(pdf);
        }
        // Unknown content kind (audio/video) — not supported by the
        // current adapter. Skip silently rather than crashing the call;
        // the engine will see a partial-but-valid request.
        return null;
    }

    private static Map<String, Object> imageBlock(ImageContent img) {
        Map<String, Object> source = new LinkedHashMap<>();
        if (img.image().url() != null) {
            source.put("type", "url");
            source.put("url", img.image().url().toString());
        } else {
            source.put("type", "base64");
            source.put("media_type", img.image().mimeType());
            source.put("data", img.image().base64Data());
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "image");
        block.put("source", source);
        return block;
    }

    private static Map<String, Object> pdfBlock(PdfFileContent pdf) {
        Map<String, Object> source = new LinkedHashMap<>();
        if (pdf.pdfFile().url() != null) {
            source.put("type", "url");
            source.put("url", pdf.pdfFile().url().toString());
        } else {
            source.put("type", "base64");
            source.put(
                    "media_type",
                    pdf.pdfFile().mimeType() == null
                            ? "application/pdf"
                            : pdf.pdfFile().mimeType());
            source.put("data", pdf.pdfFile().base64Data());
        }
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "document");
        block.put("source", source);
        return block;
    }

    private static @Nullable String safeSingleText(UserMessage u) {
        try {
            return u.singleText();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static Map<String, Object> aiMessage(AiMessage a) {
        List<Map<String, Object>> blocks = new ArrayList<>();
        if (a.text() != null && !a.text().isEmpty()) {
            Map<String, Object> textBlock = new LinkedHashMap<>();
            textBlock.put("type", "text");
            textBlock.put("text", a.text());
            blocks.add(textBlock);
        }
        if (a.hasToolExecutionRequests()) {
            for (ToolExecutionRequest req : a.toolExecutionRequests()) {
                Map<String, Object> block = new LinkedHashMap<>();
                block.put("type", "tool_use");
                block.put("id", req.id());
                block.put("name", req.name());
                block.put("input", parseJsonObject(req.arguments()));
                blocks.add(block);
            }
        }
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "assistant");
        msg.put("content", blocks);
        return msg;
    }

    private static Map<String, Object> toolResultMessage(ToolExecutionResultMessage trm) {
        Map<String, Object> block = new LinkedHashMap<>();
        block.put("type", "tool_result");
        block.put("tool_use_id", trm.id());
        block.put("content", trm.text() == null ? "" : trm.text());
        Map<String, Object> msg = new LinkedHashMap<>();
        msg.put("role", "user");
        msg.put("content", List.of(block));
        return msg;
    }

    /**
     * Best-effort JSON-object parse for the {@code input} field of a
     * tool_use block. langchain4j stores arguments as a JSON string;
     * Anthropic expects the parsed object.
     */
    private static Object parseJsonObject(@Nullable String json) {
        if (json == null || json.isBlank()) {
            return Map.of();
        }
        try {
            return JSON.readValue(json, Object.class);
        } catch (RuntimeException e) {
            // Bail to a single-field wrapper rather than crash the call —
            // worst case the model gets a malformed input echoed back.
            Map<String, Object> wrap = new LinkedHashMap<>();
            wrap.put("raw", json);
            return wrap;
        }
    }

    private static List<ChatMessage> safeMessages(ChatRequest request) {
        List<ChatMessage> messages = request.messages();
        return messages == null ? List.of() : messages;
    }

    private static Map<String, Object> cacheControl(@Nullable String ttl) {
        Map<String, Object> cc = new LinkedHashMap<>();
        cc.put("type", "ephemeral");
        if (ttl != null) {
            cc.put("ttl", ttl);
        }
        return cc;
    }

    private static @Nullable String ttlString(@Nullable CacheTtl ttl) {
        if (ttl == null) {
            return null;
        }
        return switch (ttl) {
            case DEFAULT_5MIN -> null; // omit → SDK uses 5min default
            case LONG_1H -> "1h";
        };
    }

    /**
     * The boundary actually applied to this request. Tail caching needs a
     * model that accepts mid-conversation system messages — without that
     * capability the dynamic blocks cannot leave {@code system}, and a
     * history marker over a mutating system tail would write a fresh
     * full-prefix entry every turn (~1.25× instead of 1×). Demoted here, kept
     * where the model allows it.
     */
    private static CacheBoundary effectiveBoundary(AiChatOptions options, ModelInfo modelInfo) {
        CacheBoundary b = options.getCacheBoundary();
        if (b == null) {
            return CacheBoundary.NONE;
        }
        if (b.cachesTail() && !modelInfo.capabilities().contains(ModelCapability.MID_CONVERSATION_SYSTEM)) {
            return b.withoutTail();
        }
        return b;
    }

    // ──────────────────── JsonSchema → Anthropic input_schema ──

    /**
     * Translate a langchain4j {@link JsonSchemaElement} tree to the
     * JSON-Schema Map shape the Anthropic API expects on
     * {@code tools[].input_schema}.
     */
    private static Map<String, Object> jsonSchema(JsonSchemaElement element) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (element instanceof JsonObjectSchema obj) {
            out.put("type", "object");
            Map<String, Object> props = new LinkedHashMap<>();
            if (obj.properties() != null) {
                for (Map.Entry<String, JsonSchemaElement> e : obj.properties().entrySet()) {
                    props.put(e.getKey(), jsonSchema(e.getValue()));
                }
            }
            out.put("properties", props);
            if (obj.required() != null && !obj.required().isEmpty()) {
                out.put("required", new ArrayList<>(obj.required()));
            }
            if (obj.description() != null) {
                out.put("description", obj.description());
            }
        } else if (element instanceof JsonArraySchema arr) {
            out.put("type", "array");
            if (arr.items() != null) {
                out.put("items", jsonSchema(arr.items()));
            }
            if (arr.description() != null) {
                out.put("description", arr.description());
            }
        } else if (element instanceof JsonStringSchema s) {
            out.put("type", "string");
            if (s.description() != null) {
                out.put("description", s.description());
            }
        } else if (element instanceof JsonIntegerSchema i) {
            out.put("type", "integer");
            if (i.description() != null) {
                out.put("description", i.description());
            }
        } else if (element instanceof JsonNumberSchema n) {
            out.put("type", "number");
            if (n.description() != null) {
                out.put("description", n.description());
            }
        } else if (element instanceof JsonBooleanSchema b) {
            out.put("type", "boolean");
            if (b.description() != null) {
                out.put("description", b.description());
            }
        } else if (element instanceof JsonEnumSchema e) {
            out.put("type", "string");
            if (e.enumValues() != null) {
                out.put("enum", new ArrayList<>(e.enumValues()));
            }
            if (e.description() != null) {
                out.put("description", e.description());
            }
        } else {
            // Reference / anyOf / unknown — minimal "object" fallback so
            // the call doesn't crash at the SDK layer.
            out.put("type", "object");
        }
        return out;
    }
}
