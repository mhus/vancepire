package de.mhus.vance.benchmark.judge;

import de.mhus.vance.api.chat.ChatRole;
import de.mhus.vance.shared.chat.ChatMessageDocument;
import de.mhus.vance.shared.chat.ChatMessageService;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.llmtrace.LlmTraceDirection;
import de.mhus.vance.shared.llmtrace.LlmTraceDocument;
import de.mhus.vance.shared.llmtrace.LlmTraceService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.data.domain.Page;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Verifies that the brain produced the expected artefacts after a benchmark
 * prompt. Reads through the standard services rather than poking Mongo
 * directly so the check stays in sync with the application's view of the
 * world (DTO mapping, kind detection, tool-call recording, …).
 *
 * <p>Returns small typed observations — the test class turns those into a
 * {@link de.mhus.vance.benchmark.result.BenchmarkResult}.
 */
public final class StructuralJudge {

    /** Parses structured-action tool-call arguments; stateless so a shared instance suffices. */
    private static final JsonMapper JSON_MAPPER = JsonMapper.builder().build();

    private final DocumentService documentService;
    private final SettingService settingService;
    private final LlmTraceService llmTraceService;
    private final ThinkProcessService thinkProcessService;
    private final ChatMessageService chatMessageService;

    public StructuralJudge(
            DocumentService documentService,
            SettingService settingService,
            LlmTraceService llmTraceService,
            ThinkProcessService thinkProcessService,
            ChatMessageService chatMessageService) {
        this.documentService = documentService;
        this.settingService = settingService;
        this.llmTraceService = llmTraceService;
        this.thinkProcessService = thinkProcessService;
        this.chatMessageService = chatMessageService;
    }

    // ─── Document-side checks ───────────────────────────────────────────

    /**
     * Finds the most-recently-created document in {@code (tenant, project)}
     * whose {@code kind} matches {@code expectedKind} (case-insensitive,
     * {@code null} treated as "any"). Returns {@code null} when no such
     * document exists.
     */
    public @Nullable DocumentDocument findLatestDocument(
            String tenantId, String projectId, @Nullable String expectedKind) {
        List<DocumentDocument> all = documentService.listByProject(tenantId, projectId);
        return all.stream()
                .filter(d -> matchesKind(d, expectedKind))
                .max((a, b) -> safeCompare(a.getCreatedAt(), b.getCreatedAt()))
                .orElse(null);
    }

    /**
     * Looks up a single document by its {@code path} field within
     * {@code (tenant, project)}. Returns {@code null} if no such document
     * exists. Use this when the benchmark prompt pins a specific target
     * path — avoids order-dependent state-bleed across tests that share a
     * seed project.
     */
    public @Nullable DocumentDocument findDocumentByPath(String tenantId, String projectId, String path) {
        return documentService.findByPath(tenantId, projectId, path).orElse(null);
    }

    public List<String> listKinds(String tenantId, String projectId) {
        return documentService.listKinds(tenantId, projectId);
    }

    /**
     * Every document path in the project, for diagnosing a failed
     * path-poll. "kinds in project" alone cannot distinguish "the model
     * wrote nothing" from "the model wrote it somewhere else" — and that
     * is exactly the ambiguity a missing-document failure leaves open.
     */
    public List<String> listPaths(String tenantId, String projectId) {
        return documentService.listByProject(tenantId, projectId).stream()
                .map(DocumentDocument::getPath)
                .sorted()
                .toList();
    }

    public Optional<String> readContent(DocumentDocument doc) {
        try {
            return Optional.ofNullable(documentService.readContent(doc));
        } catch (RuntimeException e) {
            return Optional.empty();
        }
    }

    /**
     * True if {@code body} contains any of the expected fence/marker
     * substrings (case-insensitive). Used to validate that a document
     * actually carries the kind-typical structural shape (e.g. a
     * {@code ```mermaid} fence inside a {@code kind: diagram} doc).
     */
    public boolean bodyContainsAny(String body, String... markers) {
        if (body == null) return false;
        String lower = body.toLowerCase();
        for (String m : markers) {
            if (lower.contains(m.toLowerCase())) {
                return true;
            }
        }
        return false;
    }

    // ─── Tool-use checks (LLM trace) ────────────────────────────────────

    /**
     * True iff any process in the tree rooted at {@code rootProcessId}
     * recorded a TOOL_CALL with {@code toolName}. The traversal goes
     * through {@link ThinkProcessService#findDescendantIds} so worker-
     * spawned tool calls count.
     */
    public boolean wasToolCalled(String tenantId, String rootProcessId, String toolName) {
        return findToolCall(tenantId, rootProcessId, toolName).isPresent();
    }

    /**
     * Returns the verbatim TOOL_CALL content (the JSON arguments the
     * LLM passed to the tool) for the first match in the process tree,
     * or {@link Optional#empty()} if the tool was not called.
     */
    public Optional<String> findToolCall(String tenantId, String rootProcessId, String toolName) {
        return findTrace(tenantId, rootProcessId, LlmTraceDirection.TOOL_CALL, toolName)
                .map(LlmTraceDocument::getContent);
    }

    /**
     * Returns the verbatim TOOL_RESULT content (the tool's reply to
     * the LLM) for the first match in the process tree. Use this to
     * check that {@code execute_javascript} returned a value containing
     * the expected answer substring.
     */
    public Optional<String> findToolResult(String tenantId, String rootProcessId, String toolName) {
        return findTrace(tenantId, rootProcessId, LlmTraceDirection.TOOL_RESULT, toolName)
                .map(LlmTraceDocument::getContent);
    }

    /**
     * Returns the concatenated content of all OUTPUT-direction traces in
     * the process tree. Useful when the benchmark needs to grep the
     * model's free-text reply (e.g. a bare-JSON LEARN action or an
     * anti-hallucination correction phrase) — those don't show up as
     * TOOL_CALLs, only as the assistant's text.
     */
    public String collectAssistantOutputs(String tenantId, String rootProcessId) {
        StringBuilder out = new StringBuilder();
        Set<String> ids = thinkProcessService.findDescendantIds(rootProcessId);
        for (String processId : ids) {
            int page = 0;
            while (true) {
                Page<LlmTraceDocument> p = llmTraceService.listByProcess(tenantId, processId, page, 200);
                for (LlmTraceDocument doc : p.getContent()) {
                    if (doc.getDirection() == LlmTraceDirection.OUTPUT) {
                        if (out.length() > 0) out.append("\n---\n");
                        out.append(doc.getContent() == null ? "" : doc.getContent());
                    }
                }
                if (!p.hasNext()) break;
                page++;
            }
        }
        return out.toString();
    }

    /**
     * True iff ANY tool whose wire-name begins with {@code familyPrefix +
     * "_"} was called in the process tree. Used by the tool-family
     * benchmark — caller doesn't pre-enumerate the tools, the check just
     * asks "did the model pick anything in this family?".
     */
    public boolean wasAnyToolCalledInFamily(String tenantId, String rootProcessId, String familyPrefix) {
        String needle = familyPrefix + "_";
        Set<String> ids = thinkProcessService.findDescendantIds(rootProcessId);
        for (String processId : ids) {
            int page = 0;
            while (true) {
                Page<LlmTraceDocument> p = llmTraceService.listByProcess(tenantId, processId, page, 200);
                for (LlmTraceDocument doc : p.getContent()) {
                    if (doc.getDirection() == LlmTraceDirection.TOOL_CALL) {
                        String t = doc.getToolName();
                        if (t != null && t.startsWith(needle)) return true;
                    }
                }
                if (!p.hasNext()) break;
                page++;
            }
        }
        return false;
    }

    /**
     * True iff any {@code arthur_action} or {@code eddie_action}
     * tool-call in the process tree carries a {@code type} field
     * equal to {@code actionType} (case-sensitive). Used by
     * structured-action-aware benchmarks (e.g. HowDoIReflexBenchmark
     * accepting {@code type=DISCOVER} alongside the read-only
     * {@code how_do_i} tool-call).
     *
     * <p>Match parses the call JSON and compares the {@code type}
     * field — models emit the arguments in their own style, and the
     * GLM-5.3-verda benchmark run (2026-09-12) proved a substring
     * needle is whitespace-brittle: {@code "type": "DISCOVER"}
     * (space after the colon, keys sorted alphabetically) scored as
     * "no discovery" while the engine had executed the action. A
     * substring fallback stays for content that is not valid JSON.
     */
    public boolean wasStructuredActionType(String tenantId, String rootProcessId, String actionType) {
        Set<String> ids = thinkProcessService.findDescendantIds(rootProcessId);
        for (String processId : ids) {
            int page = 0;
            while (true) {
                Page<LlmTraceDocument> p = llmTraceService.listByProcess(tenantId, processId, page, 200);
                for (LlmTraceDocument doc : p.getContent()) {
                    if (doc.getDirection() != LlmTraceDirection.TOOL_CALL) continue;
                    String name = doc.getToolName();
                    if (name == null) continue;
                    if (!name.endsWith("_action")) continue;
                    String content = doc.getContent();
                    if (content != null && actionTypeMatches(content, actionType)) {
                        return true;
                    }
                }
                if (!p.hasNext()) break;
                page++;
            }
        }
        return false;
    }

    /**
     * Compares the {@code type} field of a structured-action call's
     * arguments against {@code actionType}. Parses the JSON first —
     * models emit the arguments in their own style (compact, spaced,
     * keys sorted), and only a parsed comparison is style-agnostic.
     * Falls back to the compact substring needle when the content is
     * not parseable JSON.
     */
    private static boolean actionTypeMatches(String content, String actionType) {
        try {
            JsonNode node = JSON_MAPPER.readTree(content);
            if (node.isObject()) {
                JsonNode type = node.get("type");
                if (type != null && type.isTextual()) {
                    return actionType.equals(type.asText());
                }
            }
        } catch (JacksonException ignored) {
            // Not parseable JSON — fall through to the substring check.
        }
        return content.contains("\"type\":\"" + actionType + "\"");
    }

    /**
     * Returns the set of all tool wire-names that were actually called in
     * the process tree. Useful for diagnostic reporting when a benchmark
     * expects a certain tool family but the model called something else.
     */
    public java.util.Set<String> listCalledTools(String tenantId, String rootProcessId) {
        java.util.Set<String> out = new java.util.HashSet<>();
        Set<String> ids = thinkProcessService.findDescendantIds(rootProcessId);
        for (String processId : ids) {
            int page = 0;
            while (true) {
                Page<LlmTraceDocument> p = llmTraceService.listByProcess(tenantId, processId, page, 200);
                for (LlmTraceDocument doc : p.getContent()) {
                    if (doc.getDirection() == LlmTraceDirection.TOOL_CALL && doc.getToolName() != null) {
                        out.add(doc.getToolName());
                    }
                }
                if (!p.hasNext()) break;
                page++;
            }
        }
        return out;
    }

    private Optional<LlmTraceDocument> findTrace(
            String tenantId, String rootProcessId, LlmTraceDirection direction, String toolName) {
        Set<String> ids = thinkProcessService.findDescendantIds(rootProcessId);
        for (String processId : ids) {
            int page = 0;
            while (true) {
                Page<LlmTraceDocument> p = llmTraceService.listByProcess(tenantId, processId, page, 200);
                for (LlmTraceDocument doc : p.getContent()) {
                    if (doc.getDirection() == direction && toolName.equalsIgnoreCase(doc.getToolName())) {
                        return Optional.of(doc);
                    }
                }
                if (!p.hasNext()) break;
                page++;
            }
        }
        return Optional.empty();
    }

    /**
     * Returns the concatenated, user-visible ASSISTANT chat content for
     * the given chat-process. This is the right source for inline-render
     * benchmarks: the raw LLM OUTPUT trace carries the {@code arthur_action}
     * tool-call JSON envelope, while what the user actually sees is the
     * {@code message} field of that action — extracted and persisted by
     * Arthur into {@code chat_messages} (role=ASSISTANT) via
     * {@link ChatMessageService#append}.
     *
     * <p>Messages are concatenated in chronological order, separated by a
     * delimiter so a downstream substring search treats the whole reply
     * stream as one body — multi-turn replies (rare but possible) still
     * match a fence rendered in any of them.
     */
    public String collectAssistantChatContent(String tenantId, String chatProcessId) {
        ThinkProcessDocument process =
                thinkProcessService.findById(chatProcessId).orElse(null);
        if (process == null) return "";
        String sessionId = process.getSessionId();
        if (sessionId == null || sessionId.isBlank()) return "";
        List<ChatMessageDocument> history = chatMessageService.history(tenantId, sessionId, chatProcessId);
        StringBuilder out = new StringBuilder();
        for (ChatMessageDocument m : history) {
            if (m.getRole() != ChatRole.ASSISTANT) continue;
            String content = m.getContent();
            if (content == null || content.isBlank()) continue;
            if (out.length() > 0) out.append("\n---\n");
            out.append(content);
        }
        return out.toString();
    }

    // ─── Settings ───────────────────────────────────────────────────────

    /** Setting cascade read with the same fall-through semantics as the runtime. */
    public @Nullable String getSetting(
            String tenantId, @Nullable String projectId, @Nullable String thinkProcessId, String key) {
        return settingService.getStringValueCascade(tenantId, projectId, thinkProcessId, key);
    }

    private static boolean matchesKind(DocumentDocument doc, @Nullable String expectedKind) {
        if (expectedKind == null) {
            return true;
        }
        String actual = doc.getKind();
        return actual != null && actual.equalsIgnoreCase(expectedKind);
    }

    private static <T extends Comparable<T>> int safeCompare(@Nullable T a, @Nullable T b) {
        if (a == null && b == null) return 0;
        if (a == null) return -1;
        if (b == null) return 1;
        return a.compareTo(b);
    }
}
