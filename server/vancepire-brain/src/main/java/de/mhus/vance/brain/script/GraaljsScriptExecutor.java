package de.mhus.vance.brain.script;

import de.mhus.vance.brain.action.ScopeLevel;
import de.mhus.vance.brain.action.SpawnToolRegistry;
import de.mhus.vance.brain.ai.light.LightLlmService;
import de.mhus.vance.brain.tools.ContextToolsApi;
import de.mhus.vance.brain.vault.SecretMasker;
import de.mhus.vance.exec.NodeHandler;
import de.mhus.vance.exec.NpmPackageSpec;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.core.SecretResolver;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import lombok.extern.slf4j.Slf4j;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Engine;
import org.graalvm.polyglot.EnvironmentAccess;
import org.graalvm.polyglot.HostAccess;
import org.graalvm.polyglot.PolyglotException;
import org.graalvm.polyglot.ResourceLimits;
import org.graalvm.polyglot.Source;
import org.graalvm.polyglot.Value;
import org.graalvm.polyglot.io.FileSystem;
import org.graalvm.polyglot.io.IOAccess;
import org.graalvm.polyglot.proxy.ProxyExecutable;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

/**
 * GraalJS-backed implementation of {@link ScriptExecutor}.
 *
 * <p>Concurrency model: one shared {@link Engine} bean at the Spring
 * level (cheap to share, expensive to build); a fresh {@link Context}
 * per {@link #run} call. The watchdog runs the eval on a dedicated
 * single-thread executor so the wall-clock timeout can interrupt via
 * {@code ctx.close(true)} from the calling thread.
 */
@Service
@Slf4j
public class GraaljsScriptExecutor implements ScriptExecutor {

    /** Cap of the per-run console capture (tail bytes). */
    private static final int CONSOLE_CAPTURE_BYTES = 64 * 1024;

    private static final long DEFAULT_STATEMENT_LIMIT = 1_000_000L;
    /** Default wall-clock when no other source (header, caller,
     *  settings) specifies one. Matches the legacy hard-coded value. */
    private static final Duration DEFAULT_TIMEOUT = Duration.ofSeconds(30);

    private final Engine engine;
    private final HostAccess hostAccess;
    private final ScriptEngineProperties props;
    /** Heap / CPU / string-length limits per context; heap support probed once. */
    private final ScriptSandboxLimits sandboxLimits;

    private final @Nullable ScriptLibraryProvisioner libraryProvisioner;
    private final @Nullable SpawnToolRegistry spawnToolRegistry;
    private final @Nullable DocumentService documentService;
    private final @Nullable LightLlmService lightLlmService;
    private final @Nullable SettingService settingService;
    /** Resolves the real subject (user + teams) for {@code vance.documents.*}
     *  writes so they carry {@code WriteReason.USER} and the permission check
     *  applies the normal role check. Null in test builds → teamless fallback. */
    private final de.mhus.vance.brain.permission.@Nullable SecurityContextFactory securityContextFactory;

    /**
     * Optional — enables {@code vance.secret(...)} in scripts. Field-injected
     * ({@code required=false}) so the executor's constructor telescoping (used by
     * the unit-test stubs) stays untouched; the Spring bean gets the resolver, the
     * test-constructed instances leave it null and the capability is withheld.
     */
    @Autowired(required = false)
    private @Nullable SecretResolver secretResolver;

    /**
     * Optional — backs {@code vance.workflow.status(...)}. Absent when
     * Magrathea is disabled ({@code vance.services.magrathea}), in which
     * case the surface refuses with a named error rather than silently
     * answering null. Field-injected for the same reason as
     * {@link #secretResolver}: the constructor telescoping stays as it is.
     */
    @Autowired(required = false)
    private de.mhus.vance.shared.magrathea.@Nullable MagratheaStateProjector workflowProjector;

    /**
     * Optional — backs {@code vance.zem} (decisions). Field-injected for the
     * same reason as {@link #secretResolver}; test-constructed executors leave
     * it null and {@code vance.zem} is withheld.
     */
    @Autowired(required = false)
    private de.mhus.vance.brain.zem.@Nullable ZemService zemService;

    @Autowired
    public GraaljsScriptExecutor(
            Engine engine,
            HostAccess hostAccess,
            ScriptEngineProperties props,
            @Autowired(required = false) @Nullable ScriptLibraryProvisioner libraryProvisioner,
            @Autowired(required = false) @Nullable SpawnToolRegistry spawnToolRegistry,
            @Autowired(required = false) @Nullable DocumentService documentService,
            @Autowired(required = false) @Nullable LightLlmService lightLlmService,
            @Autowired(required = false) @Nullable SettingService settingService,
            @Autowired(required = false)
                    de.mhus.vance.brain.permission.@Nullable SecurityContextFactory securityContextFactory) {
        this.engine = engine;
        this.hostAccess = hostAccess;
        this.props = props;
        this.sandboxLimits = ScriptSandboxLimits.detect(engine, hostAccess, props);
        this.libraryProvisioner = libraryProvisioner;
        this.spawnToolRegistry = spawnToolRegistry;
        this.documentService = documentService;
        this.lightLlmService = lightLlmService;
        this.settingService = settingService;
        this.securityContextFactory = securityContextFactory;
    }

    /** Eight-arg backwards-compat constructor — pre-SecurityContextFactory.
     *  {@code vance.documents.*} writes fall back to a teamless subject. */
    public GraaljsScriptExecutor(
            Engine engine,
            HostAccess hostAccess,
            ScriptEngineProperties props,
            @Nullable ScriptLibraryProvisioner libraryProvisioner,
            @Nullable SpawnToolRegistry spawnToolRegistry,
            @Nullable DocumentService documentService,
            @Nullable LightLlmService lightLlmService,
            @Nullable SettingService settingService) {
        this(
                engine,
                hostAccess,
                props,
                libraryProvisioner,
                spawnToolRegistry,
                documentService,
                lightLlmService,
                settingService,
                null);
    }

    /** Seven-arg backwards-compat constructor — pre-SettingService.
     *  {@code vance.settings} stays null. */
    public GraaljsScriptExecutor(
            Engine engine,
            HostAccess hostAccess,
            ScriptEngineProperties props,
            @Nullable ScriptLibraryProvisioner libraryProvisioner,
            @Nullable SpawnToolRegistry spawnToolRegistry,
            @Nullable DocumentService documentService,
            @Nullable LightLlmService lightLlmService) {
        this(engine, hostAccess, props, libraryProvisioner, spawnToolRegistry, documentService, lightLlmService, null);
    }

    /** Six-arg backwards-compat constructor — pre-LightLlmService.
     *  {@code vance.llm} stays null. */
    public GraaljsScriptExecutor(
            Engine engine,
            HostAccess hostAccess,
            ScriptEngineProperties props,
            @Nullable ScriptLibraryProvisioner libraryProvisioner,
            @Nullable SpawnToolRegistry spawnToolRegistry,
            @Nullable DocumentService documentService) {
        this(engine, hostAccess, props, libraryProvisioner, spawnToolRegistry, documentService, null, null);
    }

    /** Five-arg backwards-compat constructor — pre-DocumentService.
     *  Document-API is unavailable; {@code vance.documents} stays null. */
    public GraaljsScriptExecutor(
            Engine engine,
            HostAccess hostAccess,
            ScriptEngineProperties props,
            @Nullable ScriptLibraryProvisioner libraryProvisioner,
            @Nullable SpawnToolRegistry spawnToolRegistry) {
        this(engine, hostAccess, props, libraryProvisioner, spawnToolRegistry, null, null);
    }

    /** Four-arg backwards-compat constructor — pre-spawn-registry. Used by
     *  tests that pre-date the {@link SpawnToolRegistry} introduction;
     *  trigger-scoped sandbox falls back to an empty deny-set. */
    public GraaljsScriptExecutor(
            Engine engine,
            HostAccess hostAccess,
            ScriptEngineProperties props,
            @Nullable ScriptLibraryProvisioner libraryProvisioner) {
        this(engine, hostAccess, props, libraryProvisioner, null, null);
    }

    /** Three-arg constructor for tests that don't need the require
     *  pathway (libraryProvisioner=null). */
    public GraaljsScriptExecutor(Engine engine, HostAccess hostAccess, ScriptEngineProperties props) {
        this(engine, hostAccess, props, null, null, null);
    }

    /** Two-arg backwards-compat constructor — auto-builds a HostAccess
     *  matching the production one. Used by tests that pre-date the
     *  HostAccess-injection refactor. */
    public GraaljsScriptExecutor(Engine engine, ScriptEngineProperties props) {
        this(engine, defaultHostAccess(), props, null, null, null);
    }

    /** Three-arg backwards-compat constructor matching the old
     *  pre-HostAccess-injection signature {@code (Engine, Props, WS)} —
     *  kept so existing tests like
     *  {@code GraaljsScriptExecutorRequireTest} don't need to change.
     *  Auto-builds a HostAccess. */
    public GraaljsScriptExecutor(
            Engine engine, ScriptEngineProperties props, @Nullable ScriptLibraryProvisioner libraryProvisioner) {
        this(engine, defaultHostAccess(), props, libraryProvisioner, null, null);
    }

    /** Legacy single-arg ctor — matches the original public contract.
     *  Used by {@code GraaljsScriptExecutorBindingsTest},
     *  {@code ScriptHarness}, and any harness that builds its own
     *  Engine and doesn't need to share HostAccess across services. */
    public GraaljsScriptExecutor(Engine engine) {
        this(engine, defaultHostAccess(), new ScriptEngineProperties(), null, null, null);
    }

    private static HostAccess defaultHostAccess() {
        return HostAccess.newBuilder()
                .allowAccessAnnotatedBy(HostAccess.Export.class)
                .allowImplementationsAnnotatedBy(HostAccess.Implementable.class)
                .allowMapAccess(true)
                .allowListAccess(true)
                .allowArrayAccess(true)
                .allowIterableAccess(true)
                .allowIteratorAccess(true)
                .build();
    }

    @Override
    public ScriptResult run(ScriptRequest request) {
        Instant start = Instant.now();
        String sourceName = request.sourceName() == null ? "<run>" : request.sourceName();

        // ── Phase 1: parse the optional first-block JSDoc header.
        // INVALID_HEADER bubbles up — caller fails-fast before
        // we even build a Context.
        ScriptHeader header = ScriptHeaderParser.parse(request.code(), sourceName);

        // ── Phase 2: effective resource limits.
        // Order of precedence: header > caller-supplied (request)
        // > settings.default > code-default. Each is clamped to
        // [settings.min, settings.max].
        Duration effectiveTimeout = clampDuration(
                header.timeout() != null ? header.timeout() : request.timeout(),
                props.getTimeout(),
                sourceName,
                "@timeout");
        long effectiveStatements = clampStatements(
                header.statementLimit() != null
                        ? header.statementLimit()
                        : props.getStatements().getDefault(),
                props.getStatements(),
                sourceName);
        long effectiveMaxResultNodes = clampResultNodes(
                header.maxResultNodes() != null
                        ? header.maxResultNodes()
                        : props.getResult().getDefault(),
                props.getResult(),
                sourceName);
        int resultMaxDepth = props.getResult().getMaxDepth();

        // ── Phase 3: capability check — @requiresTools must all be in
        // the effective allow-set, otherwise fail-fast before eval.
        if (props.getCapabilities().isEnforceRequires()
                && !header.requiresTools().isEmpty()) {
            enforceRequiresTools(header, request.tools(), sourceName);
        }
        // ── Phase 4: optional @allowTools narrows the effective tool
        // set (header can only restrict, never expand). The intersection
        // is computed in ContextToolsApi when buildVanceApi is called.
        ContextToolsApi effectiveTools = narrowAllowedTools(request.tools(), header.allowTools());

        Set<String> deniedToolNames = request.scopeLevel() == ScopeLevel.TRIGGER_SCOPED && spawnToolRegistry != null
                ? spawnToolRegistry.spawnToolNames()
                : Set.of();
        // vance.params is sourced from the conventional `args` binding:
        // Hactar's ExecutingPhase wraps scriptParams as `args` for the
        // legacy top-level-variable contract; we additionally expose the
        // same map under the namespaced `vance.params.*` surface that
        // Slart-generated scripts and skill scripts reach for.
        @SuppressWarnings("unchecked")
        Map<String, Object> paramsForApi =
                request.bindings().get("args") instanceof Map<?, ?> argsMap ? (Map<String, Object>) argsMap : Map.of();
        VanceScriptApi api = new VanceScriptApi(
                effectiveTools,
                request.recipeName(),
                deniedToolNames,
                documentService,
                request.progressEmitter(),
                request.notificationEmitter(),
                paramsForApi,
                lightLlmService,
                settingService,
                request.documentBasePath(),
                securityContextFactory,
                secretResolver,
                request.guardApi(),
                new ScriptWorkflowHost(workflowProjector, request.workflowRun()),
                zemService,
                request.callPolicy());
        // Resource bounds:
        //   - statementLimit bounds the *number* of statements executed,
        //   - the wall-clock watchdog below (ctx.close(true) on timeout) bounds
        //     total *runtime*, including time spent waiting on tool calls,
        //   - sandboxLimits adds sandbox.MaxCPUTime (CPU spent in the script),
        //     sandbox.MaxHeapMemory (memory retained by the context) and
        //     js.string-length-limit. These run under the default TRUSTED
        //     policy with this HostAccess — no stricter policy is needed.
        // RESIDUAL: the heap limit is checked periodically, so a short burst can
        // overshoot before the context is cancelled; and it exists only on the
        // Oracle GraalVM runtime (ScriptSandboxLimits detects that).
        Map<String, String> sandboxOptions = sandboxLimits.contextOptions(header, sourceName);
        ResourceLimits limits = ResourceLimits.newBuilder()
                .statementLimit(effectiveStatements, null)
                .build();

        // ── Phase 5: optional CommonJS-require pathway. When the
        // script declares @workspaceRoot AND vance.script.require.enabled
        // is true, resolve the Node RootDir, pre-check @requires
        // packages, and configure the Context with a sandboxed
        // FileSystem that only allows reads under <root>/node_modules/.
        // Else: legacy IOAccess.NONE — require() is undefined.
        // Installing missing @requires packages takes wall-clock time from
        // the run's budget, so a slow npm cannot stretch the timeout.
        Instant requireStart = Instant.now();
        @Nullable Path requireRoot = resolveRequireRoot(request, header, sourceName);
        if (requireRoot != null) {
            enforceRequires(requireRoot, header.requires(), sourceName);
            effectiveTimeout = remainingAfterProvisioning(
                    effectiveTimeout, Duration.between(requireStart, Instant.now()), sourceName);
        }

        // Console capture — without explicit out/err streams GraalJS
        // routes console.log to the JVM stdout (the container log),
        // invisible to every caller surface (Hactar's identity, run
        // panel, forensics). One shared capped buffer keeps out and err
        // in chronological order; the tail is attached to the result
        // (and to the exception when the script dies).
        //
        // Secret sink FIRST (Review-16 H1): the capture feeds LLM-facing
        // surfaces (Hactar's prompt status block, the terminal wakeup
        // note, the run panel) — the live line tap and every tail
        // attachment pass through SecretMasker with the same pulled-
        // secrets set that masks the string return value. A script that
        // logs a pulled secret must not leak it into the prompt.
        Set<String> pulledSecrets = ConcurrentHashMap.newKeySet();
        java.util.function.@Nullable Consumer<String> rawConsoleTap = request.consoleLineConsumer();
        java.util.function.@Nullable Consumer<String> consoleTap =
                rawConsoleTap == null ? null : line -> rawConsoleTap.accept(SecretMasker.mask(line, pulledSecrets));
        ConsoleCapture console = new ConsoleCapture(CONSOLE_CAPTURE_BYTES, consoleTap);

        Context.Builder ctxBuilder = Context.newBuilder("js")
                .engine(engine)
                .allowHostAccess(hostAccess)
                .allowAllAccess(false)
                .allowCreateThread(false)
                .allowNativeAccess(false)
                .allowHostClassLoading(false)
                .allowHostClassLookup(name -> false)
                .allowEnvironmentAccess(EnvironmentAccess.NONE)
                .out(console)
                .err(console)
                .resourceLimits(limits)
                .options(sandboxOptions);

        if (requireRoot == null) {
            ctxBuilder
                    .allowIO(IOAccess.NONE)
                    // top-level-await is an experimental flag in GraalJS;
                    // the gate has to be open to enable it. We don't
                    // turn anything else on.
                    .allowExperimentalOptions(true);
        } else {
            ctxBuilder
                    .allowIO(buildSandboxedIo(requireRoot))
                    .allowExperimentalOptions(true)
                    .option("js.commonjs-require", "true")
                    .option("js.commonjs-require-cwd", requireRoot.toString());
        }
        // Top-level-await — lets the LLM write the natural
        //   const result = await vance.tools.call("…", …)
        // pattern straight on the top level, instead of having to wrap
        // it in `(async () => { … })()`. The wrap also worked once we
        // started resolving the returned Promise (see resolveResult
        // below), but tripping over a SyntaxError on the first attempt
        // and recovering on the second wasted a full LLM round-trip.
        ctxBuilder.option("js.top-level-await", "true");

        // Building a context that carries the CPU limit already reads the calling
        // thread's CPU time, which a virtual thread does not have (PlatformThread).
        Context ctx = PlatformThread.get(ctxBuilder::build);

        ExecutorService watchdog = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "vance-script-eval");
            t.setDaemon(true);
            return t;
        });

        // Secret values the script pulls via vance.secret(...) land in the
        // sink declared above — InheritableThreadLocal → the watchdog
        // child thread inherits it at creation.
        VanceScriptApi.setActiveSecretTee(pulledSecrets);

        // Default `vance.log.*` tee: without one, the structured script
        // logger writes to SLF4J only — invisible to every caller surface
        // (the same gap the console capture closes for console.*). When the
        // caller already installed its own tee (Script Cortex), leave it
        // alone and remember to NOT clear it in the finally block.
        boolean installedLogTee = false;
        if (VanceScriptApi.activeLogTee() == null) {
            VanceScriptApi.setActiveLogTee((stream, line) -> {
                byte[] frame = ("[" + stream + "] " + line + "\n").getBytes(StandardCharsets.UTF_8);
                console.write(frame, 0, frame.length);
            });
            installedLogTee = true;
        }
        try {
            Source source = Source.newBuilder("js", request.code(), sourceName).buildLiteral();

            // Binding the globals enters the context just like eval does, so it
            // happens on the same platform thread (see PlatformThread): the caller
            // is usually a virtual thread, which the sandbox CPU limit cannot track.
            Future<@Nullable Object> future = watchdog.submit(() -> {
                ctx.getBindings("js").putMember("vance", api);
                // Tool-supplied bindings become top-level variables in the
                // script's global scope. ScriptRequest validates that
                // 'vance' is not reused as a binding name.
                for (Map.Entry<String, @Nullable Object> entry :
                        request.bindings().entrySet()) {
                    ctx.getBindings("js").putMember(entry.getKey(), entry.getValue());
                }
                return resolveResult(ctx.eval(source), effectiveMaxResultNodes, resultMaxDepth);
            });
            try {
                Object value = future.get(effectiveTimeout.toMillis(), TimeUnit.MILLISECONDS);
                if (value instanceof String s) {
                    // Mask pulled secret values out of a string return (the
                    // LLM-facing output). Object-graph returns are not deep-masked.
                    value = SecretMasker.mask(s, pulledSecrets);
                }
                return new ScriptResult(
                        value, Duration.between(start, Instant.now()), maskedTail(console, pulledSecrets));
            } catch (TimeoutException e) {
                future.cancel(true);
                PlatformThread.run(() -> ctx.close(true));
                throw new ScriptExecutionException(
                        ScriptExecutionException.ErrorClass.TIMEOUT,
                        "Script timed out after " + effectiveTimeout.toMillis() + "ms",
                        e,
                        maskedTail(console, pulledSecrets));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                future.cancel(true);
                PlatformThread.run(() -> ctx.close(true));
                throw new ScriptExecutionException(
                        ScriptExecutionException.ErrorClass.CANCELLED,
                        "Script execution interrupted",
                        e,
                        maskedTail(console, pulledSecrets));
            } catch (ExecutionException e) {
                throw mapEvalFailure(e.getCause() == null ? e : e.getCause())
                        .withConsoleOutput(maskedTail(console, pulledSecrets));
            }
        } finally {
            if (installedLogTee) {
                VanceScriptApi.clearActiveLogTee();
            }
            VanceScriptApi.clearActiveSecretTee();
            watchdog.shutdownNow();
            try {
                PlatformThread.run(ctx::close);
            } catch (Exception e) {
                log.debug("ctx.close() raised after run: {}", e.toString());
            }
        }
    }

    /**
     * The console tail, masked with the run's pulled secret values (Review-
     * 16 H1): the capture feeds LLM-facing surfaces (Hactar's prompt status
     * block, the terminal wakeup note, the run panel) — the same trust
     * boundary the string return value passes through. Masking happens at
     * the attachment points (not at capture time) because the pulled-
     * secrets set grows while the script runs.
     */
    private static String maskedTail(ConsoleCapture console, Set<String> pulledSecrets) {
        return SecretMasker.mask(console.tail(), pulledSecrets);
    }

    /**
     * Clamps a duration to {@code [props.min, props.max]}. Warn-log
     * on clamp so authors notice they overshot the cap; the request
     * still proceeds with the clamped value.
     */
    private static Duration clampDuration(
            @Nullable Duration requested,
            ScriptEngineProperties.TimeoutLimits props,
            String sourceName,
            String tagName) {
        Duration value = requested == null ? props.getDefault() : requested;
        if (value.compareTo(props.getMax()) > 0) {
            log.warn(
                    "Script [{}] {} value {} exceeds vance.script.timeout.max " + "({}), clamping",
                    sourceName,
                    tagName,
                    value,
                    props.getMax());
            value = props.getMax();
        }
        if (value.compareTo(props.getMin()) < 0) {
            log.warn(
                    "Script [{}] {} value {} below vance.script.timeout.min " + "({}), clamping up",
                    sourceName,
                    tagName,
                    value,
                    props.getMin());
            value = props.getMin();
        }
        return value;
    }

    private static long clampStatements(
            long requested, ScriptEngineProperties.StatementLimits props, String sourceName) {
        long value = requested;
        if (value > props.getMax()) {
            log.warn(
                    "Script [{}] @statements {} exceeds " + "vance.script.statements.max ({}), clamping",
                    sourceName,
                    value,
                    props.getMax());
            value = props.getMax();
        }
        if (value < props.getMin()) {
            log.warn(
                    "Script [{}] @statements {} below " + "vance.script.statements.min ({}), clamping up",
                    sourceName,
                    value,
                    props.getMin());
            value = props.getMin();
        }
        return value;
    }

    private static long clampResultNodes(long requested, ScriptEngineProperties.ResultLimits props, String sourceName) {
        long value = requested;
        if (value > props.getMax()) {
            log.warn(
                    "Script [{}] @maxResultNodes {} exceeds " + "vance.script.result.max ({}), clamping",
                    sourceName,
                    value,
                    props.getMax());
            value = props.getMax();
        }
        if (value < props.getMin()) {
            log.warn(
                    "Script [{}] @maxResultNodes {} below " + "vance.script.result.min ({}), clamping up",
                    sourceName,
                    value,
                    props.getMin());
            value = props.getMin();
        }
        return value;
    }

    /**
     * Pre-eval check: every name in {@code header.requiresTools} must
     * appear in the caller's effective allow-set. Otherwise raise
     * {@link ScriptExecutionException.ErrorClass#MISSING_CAPABILITY}
     * with a precise list of the missing tools.
     *
     * <p>{@link ContextToolsApi} doesn't expose the allow-set directly
     * but {@link ContextToolsApi#isAllowed(String)} does — we probe
     * per name. Cheap: tool names are short, requires-lists are tiny
     * in practice.
     */
    private static void enforceRequiresTools(ScriptHeader header, ContextToolsApi tools, String sourceName) {
        Set<String> missing = new LinkedHashSet<>();
        for (String required : header.requiresTools()) {
            if (!tools.isAllowed(required)) {
                missing.add(required);
            }
        }
        if (!missing.isEmpty()) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.MISSING_CAPABILITY,
                    "[" + sourceName + "] @requiresTools includes tools "
                            + "not in the caller's allow-set: " + missing
                            + ". Either widen the recipe / skill allow-list "
                            + "or drop the requires-declaration if the tool "
                            + "is not actually needed.");
        }
    }

    /**
     * If the header declared {@code @allowTools}, narrow the bound
     * {@link ContextToolsApi} to the intersection of (caller's allow,
     * header's allow). A header can only restrict — it can never
     * widen the caller's scope.
     */
    private static ContextToolsApi narrowAllowedTools(ContextToolsApi caller, Set<String> headerAllow) {
        if (headerAllow == null || headerAllow.isEmpty()) {
            return caller;
        }
        return caller.narrowTo(headerAllow);
    }

    /**
     * Resolves the absolute Node workspace path the script's
     * {@code require()} calls will be rooted at, or {@code null} when
     * the require pathway is not active. Three conditions must hold:
     *
     * <ol>
     *   <li>{@code vance.script.require.enabled=true}</li>
     *   <li>The script has a {@code @workspaceRoot} header tag (or
     *       the script declared {@code @requires} — implicit
     *       binding to the default label)</li>
     *   <li>A {@link ScriptLibraryProvisioner} is wired in</li>
     * </ol>
     *
     * <p>Failure modes raise {@link ScriptExecutionException} with
     * {@code MISSING_CAPABILITY} so the caller fails-fast before
     * the Context is even built.
     */
    private @Nullable Path resolveRequireRoot(ScriptRequest request, ScriptHeader header, String sourceName) {
        boolean needsRequire =
                header.workspaceRoot() != null || !header.requires().isEmpty();
        if (!needsRequire) return null;

        if (!props.getRequire().isEnabled()) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.MISSING_CAPABILITY,
                    "[" + sourceName + "] script uses @workspaceRoot/@requires "
                            + "but vance.script.require.enabled=false on this brain");
        }
        if (libraryProvisioner == null) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.MISSING_CAPABILITY,
                    "[" + sourceName + "] script uses @workspaceRoot/@requires "
                            + "but no script library store is available in this "
                            + "executor (test fixture using a short constructor?)");
        }

        String tenantId = request.tools().scope().tenantId();
        String projectId = request.tools().scope().projectId();
        if (tenantId == null || tenantId.isBlank() || projectId == null || projectId.isBlank()) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.MISSING_CAPABILITY,
                    "[" + sourceName + "] @workspaceRoot/@requires require a "
                            + "tenant- and project-scoped invocation context");
        }

        String label = header.workspaceRoot();
        if (label == null) label = props.getRequire().getDefaultLabel();

        try {
            return libraryProvisioner.ensure(request.tools().scope(), label, header.requires());
        } catch (ToolException e) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.MISSING_CAPABILITY,
                    "[" + sourceName + "] @requires could not be installed into '" + label + "': " + e.getMessage(),
                    e);
        }
    }

    /**
     * Pre-eval capability check for {@code @requires}. Every declared
     * package must have a {@code <root>/node_modules/<pkg>/package.json}
     * entry; otherwise we fail-fast with MISSING_CAPABILITY so the
     * caller doesn't waste an LLM/eval cycle on a script that's
     * destined to throw {@code ReferenceError: require is not defined}
     * or {@code MODULE_NOT_FOUND} at runtime.
     */
    private static void enforceRequires(Path root, Set<String> requires, String sourceName) {
        if (requires == null || requires.isEmpty()) return;
        Path nodeModules = root.resolve(NodeHandler.NODE_MODULES_DIR);
        if (!Files.isDirectory(nodeModules)) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.MISSING_CAPABILITY,
                    "[" + sourceName + "] @requires declared but "
                            + nodeModules + " does not exist — "
                            + "run node_install first");
        }
        for (String raw : requires) {
            // The header parser already validated the spec; the name is the folder.
            String pkg = NpmPackageSpec.parse(raw).name();
            if (!NodeHandler.isInstalled(root, pkg)) {
                throw new ScriptExecutionException(
                        ScriptExecutionException.ErrorClass.MISSING_CAPABILITY,
                        "[" + sourceName + "] @requires '" + pkg + "' not installed under " + nodeModules);
            }
        }
    }

    /**
     * Wall-clock budget left after installing {@code @requires} packages. An
     * install that used up the whole budget fails the run as TIMEOUT before eval.
     */
    private static Duration remainingAfterProvisioning(Duration timeout, Duration spent, String sourceName) {
        Duration remaining = timeout.minus(spent);
        if (remaining.isNegative() || remaining.isZero()) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.TIMEOUT,
                    "[" + sourceName + "] installing @requires took " + spent.toMillis() + "ms of the "
                            + timeout.toMillis() + "ms budget — nothing left to run the script");
        }
        return remaining;
    }

    /**
     * Builds an {@link IOAccess} that only permits reads under
     * {@code workspaceRoot}. Everything else is hard-denied through
     * {@link FileSystem#newDenyIOFileSystem()}. The read-only
     * delegate is a default filesystem wrapped via
     * {@link FileSystem#newReadOnlyFileSystem(FileSystem)} so write
     * opens raise SecurityException even if Graal's require
     * implementation tried to open a file for write.
     */
    private static IOAccess buildSandboxedIo(Path workspaceRoot) {
        FileSystem readOnly = FileSystem.newReadOnlyFileSystem(FileSystem.newDefaultFileSystem());
        FileSystem deny = FileSystem.newDenyIOFileSystem();
        // Only the installed packages are readable — not the rest of the
        // RootDir (package.json, lockfile, anything else written there).
        // The RootDir folder itself stays reachable because GraalJS checks
        // access to its CommonJS root (js.commonjs-require-cwd); files
        // directly in it are not.
        Path absRoot = workspaceRoot.toAbsolutePath().normalize();
        Path nodeModules = absRoot.resolve(NodeHandler.NODE_MODULES_DIR);
        FileSystem composite = FileSystem.newCompositeFileSystem(
                deny,
                FileSystem.Selector.of(readOnly, path -> isSameDir(path, absRoot) || isUnderRoot(path, nodeModules)));
        return IOAccess.newBuilder().fileSystem(composite).build();
    }

    private static boolean isSameDir(@Nullable Path path, Path dir) {
        if (path == null) return false;
        return stripPrivatePrefix(path.toAbsolutePath().normalize().toString())
                .equals(stripPrivatePrefix(dir.toString()));
    }

    /**
     * Whether {@code path} lives under {@code root}. {@link Path#startsWith}
     * alone is insufficient on macOS, where {@code /var/folders} is a
     * symlink to {@code /private/var/folders} — GraalJS's resolver hands
     * us the canonical (private-prefixed) variant while the root we
     * computed from the workspace handle has the un-prefixed one. We
     * strip {@code /private} from either side before the suffix match
     * so the same workspace tree resolves identically regardless of
     * which form Graal walked in.
     */
    static boolean isUnderRoot(@Nullable Path path, Path absRoot) {
        if (path == null) return false;
        Path normalized = path.toAbsolutePath().normalize();
        if (normalized.startsWith(absRoot)) return true;
        String pathStr = stripPrivatePrefix(normalized.toString());
        String rootStr = stripPrivatePrefix(absRoot.toString());
        return pathStr.equals(rootStr) || pathStr.startsWith(rootStr + java.io.File.separator);
    }

    private static String stripPrivatePrefix(String s) {
        return s.startsWith("/private/") ? s.substring("/private".length()) : s;
    }

    private static ScriptExecutionException mapEvalFailure(Throwable cause) {
        // settlePromise throws a classified ScriptExecutionException itself
        // when a Promise rejects; preserve its classification instead of
        // re-wrapping as HOST_EXCEPTION via the generic branch below.
        if (cause instanceof ScriptExecutionException already) {
            return already;
        }
        if (cause instanceof PolyglotException pe) {
            if (pe.isResourceExhausted()) {
                return new ScriptExecutionException(
                        ScriptExecutionException.ErrorClass.RESOURCE_EXHAUSTED,
                        "Script exceeded resource limit: " + pe.getMessage(),
                        pe);
            }
            if (pe.isCancelled()) {
                return new ScriptExecutionException(
                        ScriptExecutionException.ErrorClass.CANCELLED, "Script cancelled: " + pe.getMessage(), pe);
            }
            if (pe.isHostException()) {
                return new ScriptExecutionException(
                        ScriptExecutionException.ErrorClass.HOST_EXCEPTION, "Host call failed: " + pe.getMessage(), pe);
            }
            return new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.GUEST_EXCEPTION, "Script raised: " + pe.getMessage(), pe);
        }
        return new ScriptExecutionException(
                ScriptExecutionException.ErrorClass.HOST_EXCEPTION,
                "Script execution failed: " + cause.getMessage(),
                cause);
    }

    /**
     * Resolve a top-level eval result. If it's a Promise (the LLM
     * wrapped its body in {@code (async () => { … })()}, or top-level-
     * await produced a Promise), block on the settled value and map
     * <em>that</em> via {@link ScriptValueMarshaller}; otherwise map
     * straight through.
     *
     * <p>GraalJS drains its microtask queue at the host/guest boundary
     * (i.e. inside {@code promise.invokeMember("then", …)}), so any
     * Promise that resolves purely through synchronous code — which
     * is everything our scripts do, since {@code vance.tools.call} is
     * a synchronous Java bridge — fires its callbacks before the
     * {@code invokeMember} call returns. If the promise still hasn't
     * settled when we look (no external I/O event loop here), we
     * surface a {@link ScriptExecutionException} so the caller doesn't
     * silently get an unsettled-Promise stub.
     *
     * <p>Without this we'd map the Promise object itself: it reports
     * {@code hasMembers()=true} but exposes no enumerable keys, so
     * the script result quietly becomes the empty map {@code {}}. The
     * LLM then takes that as "all good", confirms the operation to
     * the user, and nothing actually happened — observed exactly that
     * with Eddie's "mark all unread as read" script.
     */
    @Nullable
    private static Object resolveResult(Value value, long maxNodes, int maxDepth) {
        Value settled = settlePromise(value);
        return ScriptValueMarshaller.toPlainJava(settled, maxNodes, maxDepth);
    }

    /**
     * Walks promise chains down to a non-Promise {@link Value}.
     * Heuristic for "is this a Promise?": GraalJS Promise objects
     * accept {@code .then(onFulfilled, onRejected)} invocation. That's
     * also true for any user-built thenable — which is fine, the
     * contract is the same.
     *
     * <p>Throws {@link ScriptExecutionException#ErrorClass#GUEST_EXCEPTION}
     * on rejection (so the LLM sees the rejection reason like any
     * other error) and on still-pending-after-drain (which would
     * indicate the script kicked off external async work we don't
     * support here).
     */
    private static Value settlePromise(Value value) {
        if (value == null || value.isNull() || !value.canInvokeMember("then")) {
            return value;
        }
        Value[] fulfilled = {null};
        Value[] rejected = {null};
        boolean[] done = {false};
        ProxyExecutable onFulfilled = args -> {
            fulfilled[0] = args.length > 0 ? args[0] : null;
            done[0] = true;
            return null;
        };
        ProxyExecutable onRejected = args -> {
            rejected[0] = args.length > 0 ? args[0] : null;
            done[0] = true;
            return null;
        };
        value.invokeMember("then", onFulfilled, onRejected);
        if (!done[0]) {
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.GUEST_EXCEPTION,
                    "Promise returned by script is still pending after the "
                            + "microtask queue drained. Vancepire's JS sandbox has no "
                            + "external event loop — only synchronous tool calls "
                            + "are supported. Did the script start a real async "
                            + "operation (setTimeout, fetch, …)?");
        }
        if (rejected[0] != null) {
            String message = rejected[0].isString() ? rejected[0].asString() : rejected[0].toString();
            throw new ScriptExecutionException(
                    ScriptExecutionException.ErrorClass.GUEST_EXCEPTION, "Promise rejected: " + message);
        }
        // Recurse: an async function that returns another Promise
        // chains down. The marshaller would otherwise see Promise<Promise<X>>.
        return settlePromise(fulfilled[0]);
    }
}
