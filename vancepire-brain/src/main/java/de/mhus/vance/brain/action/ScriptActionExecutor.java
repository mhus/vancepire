package de.mhus.vance.brain.action;

import de.mhus.vance.api.action.TriggerAction;
import de.mhus.vance.api.action.TriggerKind;
import de.mhus.vance.brain.script.ScriptExecutionException;
import de.mhus.vance.brain.script.ScriptExecutor;
import de.mhus.vance.brain.script.ScriptRequest;
import de.mhus.vance.brain.script.ScriptResult;
import de.mhus.vance.brain.script.ScriptWorkflowRun;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.document.LookupResult;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Execute a {@link TriggerAction.Script} via the shared
 * {@link ScriptExecutor}. Loads the script body from the configured
 * source (the document cascade), runs it, and maps the return value via
 * {@link ScriptOutcomeMapper}.
 *
 * <p>Synchronous — blocks until the script completes or the wall-clock
 * timeout fires.
 *
 * <p>Tool-Surface: this executor passes a minimally-configured
 * {@link ContextToolsApi} with an <em>empty</em> allow-list. That makes
 * the v1 executor effectively trigger-scoped (read-only) regardless of
 * the caller — {@code vance.tools.call(...)} from a script will throw
 * because no tool is in the allow set. Process-scoped script execution
 * with a real tool surface is wired in via the
 * {@code @SpawnTool}/{@code ScopeLevel} pass (Stufe 2f); until then,
 * callers that want tool access still go through their existing
 * {@code SkillScriptTool}/{@code ScriptedToolFactory} paths.
 */
@Component
@Slf4j
public final class ScriptActionExecutor implements ActionExecutor<TriggerAction.Script> {

    /** Default wall-clock for a script run when the action did not specify one. */
    static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final ScriptExecutor scriptExecutor;
    private final DocumentService documentService;
    private final ToolDispatcher toolDispatcher;
    // Resolve a process-scoped script's tool surface from its own process
    // (§3.5.6). Lazy provider for ThinkEngineService breaks the bean cycle
    // ScriptActionExecutor → ThinkEngineService → engine → ActionExecutorRegistry.
    private final @Nullable ThinkProcessService thinkProcessService;
    private final @Nullable ObjectProvider<ThinkEngineService> thinkEngineProvider;

    @org.springframework.beans.factory.annotation.Autowired
    public ScriptActionExecutor(
            ScriptExecutor scriptExecutor,
            DocumentService documentService,
            ToolDispatcher toolDispatcher,
            ThinkProcessService thinkProcessService,
            ObjectProvider<ThinkEngineService> thinkEngineProvider) {
        this.scriptExecutor = scriptExecutor;
        this.documentService = documentService;
        this.toolDispatcher = toolDispatcher;
        this.thinkProcessService = thinkProcessService;
        this.thinkEngineProvider = thinkEngineProvider;
    }

    /** Test ctor — the process-scoped tool surface is unavailable. */
    public ScriptActionExecutor(
            ScriptExecutor scriptExecutor, DocumentService documentService, ToolDispatcher toolDispatcher) {
        this(scriptExecutor, documentService, toolDispatcher, null, null);
    }

    @Override
    public Class<TriggerAction.Script> actionType() {
        return TriggerAction.Script.class;
    }

    @Override
    public ActionResult execute(ActionInvocation<TriggerAction.Script> invocation) {
        return execute(invocation, /*workflowRun*/ null);
    }

    /**
     * Run a script that is a step of a Magrathea run. {@code workflowRun}
     * becomes {@code vance.workflow.current}, so the script can read the
     * run it belongs to — its id, state, params and variables — instead of
     * only what the plan author remembered to substitute into
     * {@code params:}.
     *
     * <p>Deliberately an overload here rather than a field on
     * {@link ActionInvocation}: that record is the generic bundle every
     * action executor receives, and only this one seam — the direct call
     * from {@code ScriptTaskExecutor} — has a run to hand over.
     */
    public ActionResult execute(
            ActionInvocation<TriggerAction.Script> invocation, @Nullable ScriptWorkflowRun workflowRun) {
        TriggerAction.Script action = invocation.action();
        TriggerContext ctx = invocation.context();

        String code =
                switch (action.source()) {
                    case DOCUMENT -> loadFromDocument(ctx.tenantId(), ctx.projectId(), action.path());
                };
        if (code == null) {
            return ScriptOutcomeMapper.scriptNotFound(action.path());
        }
        if (code.isEmpty()) {
            return ActionResult.failure(
                    ActionOutcome.TECHNICAL_ERROR,
                    "script body is empty: " + action.path(),
                    Map.of("error", "empty-script:" + action.path()));
        }

        return runCode(
                code,
                sourceLabel(action),
                ctx,
                timeoutFor(action),
                bindingsFor(action),
                invocation.triggerKind(),
                workflowRun);
    }

    private ActionResult runCode(
            String code,
            String sourceName,
            TriggerContext ctx,
            Duration timeout,
            Map<String, @Nullable Object> bindings,
            TriggerKind triggerKind,
            @Nullable ScriptWorkflowRun workflowRun) {
        ContextToolsApi tools = buildToolsSurface(ctx);

        ScriptResult result;
        try {
            result = scriptExecutor.run(new ScriptRequest(
                            "js",
                            code,
                            sourceName,
                            tools,
                            timeout,
                            bindings,
                            /*recipeName*/ null,
                            triggerKind.isProcessScoped() ? ScopeLevel.PROCESS_SCOPED : ScopeLevel.TRIGGER_SCOPED)
                    .withWorkflowRun(workflowRun));
        } catch (ScriptExecutionException e) {
            log.debug(
                    "ScriptActionExecutor: script '{}' failed: errorClass={} message={}",
                    sourceName,
                    e.errorClass(),
                    e.getMessage());
            return ScriptOutcomeMapper.mapException(e);
        } catch (RuntimeException e) {
            log.warn("ScriptActionExecutor: unexpected RuntimeException running '{}': {}", sourceName, e.toString());
            return ActionResult.failure(
                    ActionOutcome.TECHNICAL_ERROR,
                    "unexpected: " + e.getMessage(),
                    Map.of("error", "unexpected:" + e.getClass().getSimpleName()));
        }

        log.debug(
                "ScriptActionExecutor: script '{}' completed in {}ms",
                sourceName,
                result.duration().toMillis());
        return ScriptOutcomeMapper.mapValue(result.value());
    }

    // ──────────────────── Source loaders ────────────────────

    /** The text of a script document (cascade lookup), or {@code null} when it does not exist. */
    public @Nullable String loadDocument(String tenantId, String projectId, String path) {
        return loadFromDocument(tenantId, projectId, path);
    }

    private @Nullable String loadFromDocument(String tenantId, String projectId, String path) {
        Optional<LookupResult> hit = documentService.lookupCascade(tenantId, projectId, path);
        return hit.map(LookupResult::content).orElse(null);
    }

    // ──────────────────── Helpers ────────────────────

    private ContextToolsApi buildToolsSurface(TriggerContext ctx) {
        // §3.5.6: a process-scoped script sees its process's effective tool
        // surface (engine.allowedTools()/allowedToolsOverride ∩ recipe filter),
        // resolved via the process's own ThinkEngineContext — so
        // vance.tools.call(...) hits the same dispatcher (and WorkTarget
        // routing) the process's engine uses. Falls back to an empty surface
        // for trigger-scoped scripts (no bound process) or if resolution fails.
        String processId = ctx.parentProcessId();
        if (StringUtils.isNotBlank(processId) && thinkProcessService != null && thinkEngineProvider != null) {
            ThinkEngineService engines = thinkEngineProvider.getIfAvailable();
            if (engines != null) {
                try {
                    Optional<ThinkProcessDocument> process = thinkProcessService.findById(processId);
                    if (process.isPresent()) {
                        return engines.newContext(process.get()).tools();
                    }
                    log.debug("ScriptActionExecutor: process '{}' not found — empty tool surface", processId);
                } catch (RuntimeException e) {
                    log.warn(
                            "ScriptActionExecutor: could not resolve tool surface for process '{}': {}"
                                    + " — falling back to empty surface",
                            processId,
                            e.toString());
                }
            }
        }
        ToolInvocationContext inv = new ToolInvocationContext(
                ctx.tenantId(), ctx.projectId(), ctx.parentSessionId(), ctx.parentProcessId(), ctx.resolvedRunAs());
        return new ContextToolsApi(toolDispatcher, inv);
    }

    private static Duration timeoutFor(TriggerAction.Script action) {
        return action.timeoutSeconds() == null ? DEFAULT_TIMEOUT : Duration.ofSeconds(action.timeoutSeconds());
    }

    private static Map<String, @Nullable Object> bindingsFor(TriggerAction.Script action) {
        // The caller's params land as a top-level `args` variable — same
        // convention as the SkillScriptTool, so script authors only learn
        // one binding pattern.
        Map<String, @Nullable Object> bindings = new LinkedHashMap<>();
        bindings.put("args", action.params() == null ? Map.of() : action.params());
        return bindings;
    }

    private static String sourceLabel(TriggerAction.Script action) {
        return "doc:" + action.path();
    }
}
