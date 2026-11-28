package de.mhus.vance.brain.ai;

import static java.util.Collections.emptySet;

import de.mhus.vance.brain.tools.BuiltInToolSource;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.toolpack.Tool;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.Content;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.TextContent;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.request.ChatRequest;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * Post-mortem analysis for chat calls that exhausted their empty-completion
 * budget — the implementation behind {@link EmptyResponseDiagnosticSink}.
 *
 * <h2>The evidence problem</h2>
 * The symptom this class exists for surfaced on a vLLM-hosted model: the
 * provider silently dropped responses that followed a hallucinated tool
 * call. The tool name the model invented never arrives as data — no
 * {@code unknown tool} error, no tool-call request, just an empty body.
 * The only evidence is the request itself: the conversation text may
 * <i>name</i> a tool that is not in the offered {@code tools} array. The
 * candidate diff reconstructs exactly that.
 *
 * <h2>Classification</h2>
 * <ul>
 *   <li><b>Phantom tool call</b> — at least one tool name from the
 *       built-in inventory appears in the conversation text but was not
 *       offered. The {@code origin} says where the name entered the
 *       conversation: {@code prompt} (engine/recipe text taught a tool
 *       the recipe never added to {@code allowedToolsAdd} — a prompt
 *       bug), {@code user} (the user asked for a tool outside this
 *       surface) or {@code context} (history). One WARN Megadodo row.</li>
 *   <li><b>Genuine blank reply</b> — no candidate found. Still one WARN
 *       Megadodo row, so the case is countable.</li>
 * </ul>
 *
 * <h2>Scope of the tool inventory</h2>
 * Candidates are matched against the <b>built-in</b> inventory only — every
 * {@code Tool} bean the server registers, add-ons included. Tool-pack
 * tools (MCP / REST packs, client-side) are deliberately out of scope:
 * their names are not in the server's bean inventory, so a phantom call
 * naming one classifies as a genuine blank reply — countable, but not
 * actionable by this diff. The same holds for any name that is not a
 * registered tool at all (fully hallucinated names match nothing either).
 */
@Service
@Slf4j
public class EmptyResponseDiagnosticService {

    /** Origin label when the name came from engine/recipe text. */
    static final String ORIGIN_PROMPT = "prompt";
    /** Origin label when the name came from a user message. */
    static final String ORIGIN_USER = "user";
    /** Origin label when the name only appears in history/assistant text. */
    static final String ORIGIN_CONTEXT = "context";

    /**
     * A token that can carry a tool name: letters, digits, underscore.
     * Tool names are lowercase by convention; the collected text is
     * lowercased before matching — users write tool names in any
     * caps form, and a name is a name. Word boundaries (the token
     * char class itself) keep prose substring hits out.
     */
    private static final Pattern TOKEN = Pattern.compile("[a-z0-9_]+");

    /**
     * The known built-in tool names, computed once after boot — the
     * inventory is static. Volatile for the same lazy-init reasons as
     * any cached set: the first empty response may arrive on any
     * engine thread.
     */
    private volatile @Nullable Set<String> builtInNames;

    /**
     * Resolved lazily, not at injection time: the source aggregates
     * every {@link Tool} bean, and those beans sit at the far end of a
     * bean cycle (tools → engines → {@code EngineChatFactory} → this
     * service → tools). An {@link ObjectProvider} breaks the cycle
     * without behaviour change — the first {@link #diagnose} runs long
     * after the context is up.
     */
    private final ObjectProvider<BuiltInToolSource> builtInToolSource;

    private final MegadodoService megadodoService;
    private final EmptyResponseEvidenceStore evidenceStore;

    @Autowired
    public EmptyResponseDiagnosticService(
            ObjectProvider<BuiltInToolSource> builtInToolSource,
            MegadodoService megadodoService,
            EmptyResponseEvidenceStore evidenceStore) {
        this.builtInToolSource = builtInToolSource;
        this.megadodoService = megadodoService;
        this.evidenceStore = evidenceStore;
    }

    EmptyResponseDiagnosticService(
            BuiltInToolSource builtInToolSource,
            MegadodoService megadodoService,
            EmptyResponseEvidenceStore evidenceStore) {
        this(
                new ObjectProvider<BuiltInToolSource>() {
                    @Override
                    public BuiltInToolSource getObject() {
                        return builtInToolSource;
                    }
                },
                megadodoService,
                evidenceStore);
    }

    /**
     * The call site's scope — everything the engine layer knows and the
     * diagnosis needs to file rows under the right
     * entities.
     */
    public record DiagnosticCall(
            String tenantId,
            @Nullable String projectId,
            @Nullable String sessionId,
            @Nullable String processId,
            String engineName) {}

    /**
     * Analyzes one exhausted chain of empty completions and reports it to
     * Megadodo. Never throws — a diagnostic that breaks the call it is
     * reporting on would be worse than no diagnostic.
     */
    public void onEmptyResponseExhausted(DiagnosticCall call, ChatRequest request, String modelLabel, int attempts) {
        try {
            Diagnosis diagnosis = diagnose(request);
            // Raw wire captures from the HTTP layer, drained so each attaches
            // to at most one report. Captures for other models stay put — a
            // drain never takes what is not provably this occurrence's.
            for (EmptyResponseEvidence capture : evidenceStore.drainRecent(modelLabel)) {
                log.warn("Empty model response on '{}' — raw wire capture:\n{}", modelLabel, capture.transcript());
            }
            if (!diagnosis.candidates().isEmpty()) {
                megadodoService.phantomToolCallSuspected(
                        call.tenantId(),
                        call.projectId(),
                        call.processId(),
                        modelLabel,
                        diagnosis.candidates(),
                        diagnosis.origin(),
                        attempts);
            } else {
                megadodoService.emptyModelResponse(
                        call.tenantId(), call.projectId(), call.processId(), modelLabel, attempts);
            }
        } catch (RuntimeException e) {
            log.warn("Empty-response diagnostics failed (reporting skipped): {}", e.getMessage(), e);
        }
    }

    /** One diagnosis outcome — the pure part of the analysis. */
    record Diagnosis(List<String> candidates, String origin, int offeredTools) {}

    /**
     * Computes the candidate diff: built-in tool names that appear in the
     * conversation text but are absent from the offered tools array, plus
     * the origin of the first (highest-priority) candidate found.
     */
    Diagnosis diagnose(ChatRequest request) {
        Set<String> offered = offeredToolNames(request);
        Set<String> systemTokens = new HashSet<>();
        Set<String> userTokens = new HashSet<>();
        Set<String> otherTokens = new HashSet<>();
        for (ChatMessage message : request.messages()) {
            Set<String> target = message instanceof SystemMessage
                    ? systemTokens
                    : message instanceof UserMessage ? userTokens : otherTokens;
            collectTokens(message, target);
        }

        List<String> candidates = new ArrayList<>();
        String origin = null;
        for (String name : builtInNames()) {
            if (offered.contains(name)) {
                continue;
            }
            if (systemTokens.contains(name)) {
                candidates.add(name);
                if (origin == null) {
                    origin = ORIGIN_PROMPT;
                }
            } else if (userTokens.contains(name)) {
                candidates.add(name);
                if (origin == null) {
                    origin = ORIGIN_USER;
                }
            } else if (otherTokens.contains(name)) {
                candidates.add(name);
                if (origin == null) {
                    origin = ORIGIN_CONTEXT;
                }
            }
        }
        // Sorted for stable signatures and readable rows: the inventory
        // iteration above is alphabetical already, but the contract should
        // not depend on the cache's iteration order.
        candidates.sort(String::compareTo);
        return new Diagnosis(candidates, origin != null ? origin : ORIGIN_CONTEXT, offered.size());
    }

    /**
     * Extracts the plain text of one message and collects its lowercase
     * tokens. System-message text, user text contents, assistant text and
     * tool results are the surfaces a tool name can be mentioned on.
     */
    private static void collectTokens(ChatMessage message, Set<String> target) {
        String text = plainText(message);
        if (text == null || text.isEmpty()) {
            return;
        }
        Matcher matcher = TOKEN.matcher(text.toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            target.add(matcher.group());
        }
    }

    /** Plain text of a message across the message types Vance sends. */
    private static @Nullable String plainText(ChatMessage message) {
        if (message instanceof UserMessage user) {
            StringBuilder out = new StringBuilder();
            for (Content content : user.contents()) {
                if (content instanceof TextContent text) {
                    if (out.length() > 0) {
                        out.append('\n');
                    }
                    out.append(text.text());
                }
            }
            return out.length() == 0 ? null : out.toString();
        }
        if (message instanceof SystemMessage system) {
            return system.text();
        }
        if (message instanceof AiMessage ai) {
            return ai.text();
        }
        if (message instanceof ToolExecutionResultMessage toolResult) {
            return toolResult.text();
        }
        return null;
    }

    private static Set<String> offeredToolNames(ChatRequest request) {
        List<ToolSpecification> specs = request.toolSpecifications();
        if (specs == null || specs.isEmpty()) {
            return emptySet();
        }
        Set<String> names = new HashSet<>();
        for (ToolSpecification spec : specs) {
            names.add(spec.name());
        }
        return names;
    }

    private Set<String> builtInNames() {
        Set<String> names = builtInNames;
        if (names == null) {
            Set<String> computed = new TreeSet<>();
            for (var tool : builtInToolSource.getObject().list()) {
                // The token diff collects lowercase [a-z0-9_] tokens, so
                // the names it matches against are normalized the same
                // way. A name that still carries characters outside the
                // token class after lowercasing (dot, hyphen, …) can never
                // appear as a token — warn once instead of leaving the
                // name silently undetectable.
                String normalized = tool.name().toLowerCase(Locale.ROOT);
                if (!TOKEN.matcher(normalized).matches()) {
                    log.warn(
                            "Built-in tool name '{}' cannot be detected by the empty-response token diff "
                                    + "(characters outside [a-z0-9_] after lowercasing) — phantom tool calls "
                                    + "naming it will be reported as a genuine blank reply",
                            tool.name());
                }
                computed.add(normalized);
            }
            names = computed;
            builtInNames = names;
        }
        return names;
    }
}
