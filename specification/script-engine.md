# Vancetope — Script Engine

> A **script engine** is the JVM-internal runtime for inline code that tools, engines or recipes execute. v1 provides **GraalJS as a library** (JavaScript), encapsulated behind central `ScriptExecutor` services with their own host API, sandbox policy and resource limits. There are **two** independent implementations — one in the brain server and one in the Foot client — with different host APIs, because the available tooling differs per side. Other languages (GraalPy) are explicitly not part of v1.
>
> See also: [server-tools](server-tools.md) | [think-engines](think-engines.md) | [llm-resource-management](llm-resource-management.md) | [mcp-tool-routing](mcp-tool-routing.md)

---

## 1. Terms and delimitation

| Term | What it is |
|---|---|
| **Script engine** | Polyglot runtime (`org.graalvm.polyglot.Engine`). Singleton per JVM, expensive to build, thread-safe. |
| **Script context** | Per-run built `org.graalvm.polyglot.Context`. Carries sandbox policy, resource limits, host bindings. Closed after every run. |
| **Host API** | Java object injected into the context through which scripts get controlled access to brain or Foot functions. The surface differs per side. |
| **Script source** | The executed code string. v1: JavaScript only. Persistence is the caller's business (tool definition, document, recipe). |
| **ScriptExecutor (brain)** | Spring bean in `vance-brain`. Sole entry point for **server-side** script runs. Host API: `vance.*` (tools, process spawn, context, log). |
| **ClientScriptExecutor (Foot)** | Spring bean in `vance-foot`. Sole entry point for **client-side** script runs, triggered by the brain via remote tool call. Host API: `client.*` (local client tooling only). |

### 1.1 Two engines, two surfaces

The two executors already exist today as `JsEngine` (`vance-brain/.../tools/js/JsEngine.java`) and `ClientJsEngine` (`vance-foot/.../tools/js/ClientJsEngine.java`). Both are lifted onto the new setup within this spec. They share the GraalJS library and the sandbox/limits convention, but **not** the host API:

| Aspect | Brain (`ScriptExecutor`) | Foot (`ClientScriptExecutor`) |
|---|---|---|
| Host API namespace | `vance.*` | `client.*` |
| Tool surface | Server tool cascade (`vance.tools.call`) — can also address **client tools** via the tool dispatcher, because the brain knows the routing | Only **locally registered client tools** (e.g. `client_exec_run`, file tools). **Never** server tools, because the Foot knows none. |
| Process surface | `vance.process.spawn`, `vance.process.sendEvent` | — (the client knows no think processes) |
| Context info | Tenant/project/session/process | Foot identity (foot-id, optional session hint), no process id |
| Module loading | v1: off, **v2 open** (server environment in the Docker image is controllable — module paths, whitelist or similar conceivable) | v1+v2: **permanently off** (user machine, no defined module path) |
| Call trigger | Engine/recipe/tool call in the brain | Remote tool call from the brain via WebSocket (see [mcp-tool-routing](mcp-tool-routing.md)) |
| Code isolation | Fresh context per run | Fresh context per run |

The separation is **hard**: no common Maven module, no common interface. The spec defines conventions that apply to both sides; the code is independent per module (per the CLAUDE.md rule: `vance-foot` must not depend on `vance-shared`/`vance-brain`, and `vance-api` must carry no polyglot deps).

**Delimitation from built-in tools:** tools like `web_search` are pure Java code with a tool interface — no script engine. The script engine is used only where caller code is to be executed (brain: `JavaScriptTool` for LLM-driven computations; Foot: `ClientJavaScriptTool` for local scripts that the brain triggers remotely).

**No `ScriptEngineManager` bridge (JSR-223).** The engine is instantiated directly via the polyglot API. The behavior is thereby independent of which engines are reported as services on the JDK classpath. This applies to brain **and** Foot.

---

## 2. Engine setup

### 2.1 Dependency

GraalJS as a Maven library. Maintained centrally in the workbench parent POM (`repos/vance/server/pom.xml`) in `dependencyManagement`:

```xml
<dependency>
  <groupId>org.graalvm.polyglot</groupId>
  <artifactId>polyglot</artifactId>
</dependency>
<dependency>
  <groupId>org.graalvm.polyglot</groupId>
  <artifactId>js-community</artifactId>
  <type>pom</type>
  <scope>runtime</scope>
</dependency>
```

`vance-brain` **and** `vance-foot` pull the deps; `vance-api`/`vance-shared` **do not**. Versions come from the property `graaljs.version` in the parent POM — brain and Foot must not let the version diverge.

**No** Rhino, **no** Nashorn, **no** `js-scriptengine` (JSR-223 adapter). On both sides. The current probe-and-fallback paths (`tryGraal()` / `tryRhino()`) in `JsEngine` and `ClientJsEngine` are dropped without replacement — the library is there or the build is broken.

### 2.2 Engine singleton

```java
@Configuration
public class ScriptEngineConfig {
    @Bean(destroyMethod = "close")
    public Engine scriptEngine() {
        return Engine.newBuilder("js")
            .option("engine.WarnInterpreterOnly", "false") // runs on stock OpenJDK without Graal JIT
            .build();
    }
}
```

**One** `Engine` instance per JVM. Engines are expensive (compiler setup), contexts are cheap — so share the engine, new context per run. Brain JVM and Foot JVM each have their own `Engine` bean (own Spring context, own `@Configuration` class per module) — the JVMs run separately after all.

### 2.3 Runtime assumptions

- Production runs on **Oracle GraalVM JDK 25** (`deployment/docker/brain/Dockerfile`) — with JIT and with the heap limit from §3.5.8.
- Also runs on stock OpenJDK 25 (e.g. Temurin in CI) — then **interpreted mode**, significantly slower, and **without** a heap limit (the runtime does not know it, §3.5.8). Scripts are not a hot path.
- Potentially runs under `native-image` — an explicit goal, but no CI gate in v1. If native-image ever becomes mandatory, the reflection hints for the host API are to be shipped in `META-INF/native-image/`.

---

## 3. Sandbox / HostAccess / resource limits

### 3.1 HostAccess policy

```java
HostAccess hostAccess = HostAccess.newBuilder()
    .allowAccessAnnotatedBy(HostAccess.Export.class)   // only @Export methods visible
    .allowImplementationsAnnotatedBy(HostAccess.Implementable.class)
    .allowMapAccess(true)
    .allowListAccess(true)
    .allowArrayAccess(true)
    .allowIterableAccess(true)
    .allowIteratorAccess(true)
    .denyAccess(Class.class)   // no reflection via JS
    .denyAccess(System.class)
    .build();
```

**Allow list, not allow-all.** Only methods with `@HostAccess.Export` are callable from JS. Thereby the `vance.*` surface is the only official bridge.

### 3.2 Context builder

```java
Context ctx = Context.newBuilder("js")
    .engine(scriptEngine)
    .hostAccess(hostAccess)
    .allowAllAccess(false)
    .allowIO(IOAccess.NONE)
    .allowCreateThread(false)
    .allowNativeAccess(false)
    .allowHostClassLoading(false)
    .allowHostClassLookup(name -> false)
    .allowExperimentalOptions(false)
    .allowEnvironmentAccess(EnvironmentAccess.NONE)
    .resourceLimits(resourceLimits)
    .build();
```

All dangerous features explicitly off. If a future use case needs an extension (e.g. `IOAccess` for read-only access to a workspace path), the policy is extended in `ScriptExecutor` in *one* place — not per caller.

### 3.3 Resource limits

```java
ResourceLimits limits = ResourceLimits.newBuilder()
    .statementLimit(STATEMENT_LIMIT, null)   // CPU brake, default e.g. 1_000_000
    .build();
```

Additionally a hard wall-clock timeout by an external watchdog: the call in an `ExecutorService.submit(...)` with `future.get(timeout)`; on timeout `ctx.close(true)` (cancel running).

Heap, CPU time and string length limit per context: §3.5.8.

### 3.4 Lifecycle per run

1. `ScriptExecutor` builds a fresh `Context`
2. `vance` host object injected via `ctx.getBindings("js").putMember("vance", api)`
3. `Source` from the user code (`Source.newBuilder("js", code, "<run>").build()`)
4. `ctx.eval(source)` in the watchdog future
5. `ctx.close()` in the `finally` block

No context pooling, no reuse. Everything new per run — prevents cross-run leaks (`globalThis` mutations, compromised prototypes, etc.).

**Host surface check in the minimal gate (since 2026-10):** `HactarService.validate` additionally scans deterministically all `vance.*` member accesses against the real host surface (reflection on the `@HostAccess.Export` fields/methods of `VanceScriptApi` — cannot drift). Unknown members: **ERROR** for call syntax (`vance.bogus(…)` — exactly the point at which it dies at runtime), **WARN** for bare reads. Comments are roughly stripped beforehand (`//` only without a leading `:`, so that URLs in strings survive). Without the check, hallucinations like `vance.sleep(...)` died only in EXECUTING (`TypeError: Unknown identifier`) — although Slart authored and deep-validate ran (live finding 4): the LLM does not reliably know the exact host surface, syntax+header+allowlist cannot see member accesses. The check sits in the minimal gate → Slart authoring (draft validation with a recovery round) and Hactar LOADING (fail-fast before the first statement) see the same issues.

**Console live tap (since 2026-10):** `ScriptRequest` carries an optional `consoleLineConsumer` — every completed line (`\n`-terminated) is passed through on writing (callback errors are swallowed: a live consumer must never kill the run). The default is null (no tap) — all historical call sites use the 13-arg compat constructor. Consumer: Hactar's `HactarConsoleLog` (line ring, 100 lines, kick resets) — the live half of console visibility: the persisted `consoleTail` exists only at the terminal, mid-run the ring is the only current source.

**`vance.sleep(ms)` (since 2026-10):** the sandbox lacks any wait primitive — no `setTimeout` (no event loop, top level runs to the end), a busy wait burns the statement limit. `vance.sleep(ms)` sleeps the eval thread and is deliberately interruptible: a runner stop (`hactar_stop`, timeout watchdog) interrupts, the executor maps to CANCELLED. Negative/zero returns immediately.

**Console capture (since 2026-10):** the context runs with explicit `out`/`err` streams onto a capped in-memory buffer (`ConsoleCapture`, tail buffer 64 KB, oldest-half drop on overflow; `out` and `err` share one buffer — chronological order is preserved). Without the streams `console.log`/`console.error` would go to the JVM stdout (container log), invisible to every caller surface. The tail travels on the `ScriptResult` (`consoleOutput`) and on the `ScriptExecutionException` (`consoleOutput()`) — Hactar's identity shows it in the terminal note, status block and `//hactar`; the persist cap on the Hactar state is 8 KB. Pre-eval errors (header parsing, capability check) happen before the context is built and therefore carry no console output. Additionally the executor installs a **default log tee** for `vance.log.*`: without the tee the structured script logger runs only on SLF4J — the same finding as with `console.*`. The tee writes `[<stream>] <line>` into the same capture (mixed in chronologically); an already active caller tee (Script Cortex) is not touched and not cleared in the executor's finally.

### 3.5 Script header — per-script overrides

Every script source may carry at its beginning a **JSDoc block comment** in which the author declares the runtime parameters of their script. The `ScriptHeaderParser` reads **exactly one** block — the first — and ignores everything after it. Thereby the knowledge "this script needs 10 minutes and calls `doc_write`" lives with the code, instead of being collected from separate front matter sources.

```js
/**
 * Chapter-loop orchestrator for school-essay-script-loop-kit.
 *
 * @description School-essay chapter-loop orchestrator
 * @version     1.2.0
 * @timeout     30m
 * @statements  500k
 * @requiresTools  process_spawn, doc_write
 * @allowTools     process_spawn, doc_write, doc_read
 */
(function () {
    // …
})();
```

#### 3.5.1 Tag allowlist v1

| Tag | Value | Effect |
|---|---|---|
| `@timeout` | Duration (`30s`, `10m`, `1h`, bare number = sec) | Wall-clock timeout for this run. Clamped against `vance.script.timeout.max`. |
| `@statements` | Count (`100k`, `5M`, `1_000_000`) | GraalJS `ResourceLimits.statementLimit`. Clamped against `vance.script.statements.max`. |
| `@maxResultNodes` | Count (`100k`, `5M`, `1_000_000`) | Upper bound for the number of array elements + object members that are materialized from the script's return value. Protects against OOM from a huge return array during result marshalling; `ScriptExecutionException(RESOURCE_EXHAUSTED)` on exceeding. Clamped against `vance.script.result.max`. The associated recursion depth (`vance.script.result.maxDepth`, default 64) additionally catches cyclic return values (`a.self=a`) before the stack overflows. |
| `@maxHeapMemory` | Size (`64MB`, `512KB`, `1GB`, bare number = bytes) | Heap limit of this run (`sandbox.MaxHeapMemory`). May only **undercut** `vance.script.limits.max-heap-memory`; a higher value is clamped to the limit + warn log. |
| `@maxCpuTime` | Duration (like `@timeout`) | CPU time limit of this run (`sandbox.MaxCPUTime`). May only **undercut** `vance.script.limits.max-cpu-time`; higher → clamped + warn log. |
| `@allowTools` | Comma- or whitespace-separated tool names | Whitelist for `vance.tools.call`. The executor intersects this with the `effectiveAllowedTools` of the calling process — the narrower list wins. |
| `@requiresTools` | Comma- or whitespace-separated tool names | Pre-flight check: all tools declared here must be in the effective allow set, otherwise `ScriptExecutionException(MISSING_CAPABILITY)` **before** eval. |
| `@description` | Free text to end of line | Cortex editor list, audit. |
| `@version` | Semver string | Cortex diff display, audit. |

**`@server` is no parser tag.** The Cortex toolbar decides based on a valueless `@server` line in the header whether it offers "▶ Run JS" and "✨ Update" at all ([cortex.md](cortex.md) §5.1) — since frontend JS also lies in the same editor, the extension is no longer evidence for that. The `ScriptHeaderParser` does **not** know the tag and `scripts/execute` does not check it: enforcing it here would break every existing script (guards, kit scripts, `hactar_run`, scheduler do not carry it). Because `TAG_PATTERN` requires a value, the valueless line silently falls through — no unknown-tag warning. Whoever adds the tag here must clarify both at the same time: optional values in the parser **and** the migration of existing scripts.

Deliberately **not** in v1: `@require`/`@import` (external libs — sandbox hole), `@fixture` (dry-run input for Deep Thought, comes with the engine), `@maxSpawnDepth`/`@deterministic`/`@author`/`@retries` (all v2+). Phase 4 (`specification/skills.md` §13.4) has the roadmap slot for it.

#### 3.5.2 Parser rules

- **First block wins.** Only the first `/** … */` block above the first executable statement is read. Several header blocks = warn log + use only the first; later blocks are regular documentation.
- **Tag format:** `^\s*\*?\s*@(\w+)\s+(.+?)\s*$` per line. A leading `*` (JSDoc continuation) is removed before the match.
- **Unknown tags:** warn log with `tag, value, scriptName`. No exception — the author learns from the warning, the script continues running with defaults.
- **Malformed value:** (`@timeout abc`, `@statements -1`) → `ScriptExecutionException(INVALID_HEADER, "tag=… value=… reason=…")` **before** eval.
- **Same tag multiple times:** last value wins + warn log. Avoids silent inconsistencies.

#### 3.5.3 Duration format

- Bare number: seconds — `300` = 5 min
- Suffix `s`/`m`/`h` — `30s`, `10m`, `1h`
- Underscore thousands separator allowed: `100_000`, `1_000_000`
- Suffix `k`/`M` for statement counts (not durations) — `500k` = 500_000, `1M` = 1_000_000

#### 3.5.4 List format

Tool lists (`@allowTools`, `@requiresTools`) are comma- OR whitespace-separated. Both parse to the same `Set<String>`. Duplicate entries are deduplicated. Empty string → empty list.

#### 3.5.5 Effective limits — clamping rule

Per limit (`timeout`, `statementLimit`):

```
effective = clamp(
    header  ?? caller-supplied  ?? settings.default  ?? code-default,
    settings.min,
    settings.max
)
```

A header value above `settings.max` is clamped to `settings.max` + warn log with original and clamped value. A header value below `settings.min` is clamped likewise. The caller (e.g. `SkillScriptTool`) passes on the caller-supplied value; that is ONLY the fallback if the header says nothing.

#### 3.5.6 Effective tool allow list

`effectiveAllow = process.allowedTools ∩ (header.allowTools ?? process.allowedTools)`

A header can only **restrict**, not extend. The `ContextToolsApi` that goes to the script sees the intersected list. Tool calls on non-allowed names throw `ToolException("not allowed: <name>")` as usual. An empty `allowedTools` means **unrestricted**, not "nothing allowed".

Across this lies the **scope level** of the run: in `TRIGGER_SCOPED` runs (scheduler, hook, event) all `@SpawnTool`-marked tools — `process_spawn`, `workflow_start`, the `scheduler_*`/`event_*`/`hook_*` families — are rejected regardless of the allow set. Complete list and rationale in `trigger-actions.md` §8.

#### 3.5.7 application.yaml configuration

```yaml
vance:
  script:
    timeout:
      default: 30s          # if neither header nor caller param says anything
      min:     1s
      max:     1h           # hard cap, a header value above it is clamped
    statements:
      default: 1_000_000
      min:     1000
      max:     100_000_000
    result:                   # result marshalling limits (return value)
      default: 1_000_000      # node cap (array elements + object members), @maxResultNodes default
      min:     1000
      max:     100_000_000    # hard cap, a header value above it is clamped
      maxDepth: 64            # recursion depth during marshalling; catches cyclic return values
    capabilities:
      enforceRequires: true # @requiresTools check on load — if false,
                            # defer to runtime ToolException
    limits:                   # sandbox limits during execution (§3.5.8)
      max-heap-memory: 256MB  # sandbox.MaxHeapMemory; @maxHeapMemory may only narrow
      max-cpu-time: 60s       # sandbox.MaxCPUTime; @maxCpuTime may only narrow
      max-string-length: 33554432  # js.string-length-limit (characters)
```

Settings are overridable per tenant via `SettingService` under the keys `vance.script.timeout.default`, `vance.script.timeout.max`, `vance.script.statements.default`, `vance.script.statements.max`, `vance.script.result.default`, `vance.script.result.max`, `vance.script.result.maxDepth`. So a tenant admin can set tight caps without recompiling.

The `result` limits brake only the **result marshalling**. Memory and CPU **during execution** are bounded by §3.5.8.

#### 3.5.8 Sandbox limits during execution

`vance.script.limits.*` is pure **operator config** (no tenant setting): a tenant must not raise the limits. The script header can only narrow (`@maxHeapMemory`, `@maxCpuTime`).

| Property | GraalJS option | Effect |
|---|---|---|
| `max-heap-memory` (256 MB) | `sandbox.MaxHeapMemory` | Memory that the context holds. Exceeding → the context is aborted, `ScriptExecutionException(RESOURCE_EXHAUSTED)`. |
| `max-cpu-time` (60 s) | `sandbox.MaxCPUTime` | Consumed CPU time. Waiting on tool calls does not count — the wall-clock `timeout` covers that. → `RESOURCE_EXHAUSTED`. |
| `max-string-length` (32 Mi characters) | `js.string-length-limit` | Largest string. Catches a single huge allocation before the heap check sees it. → `RangeError: Invalid string length` in the script. |

- The options run under the standard policy `TRUSTED` with the shared engine and its own `HostAccess`. A stricter sandbox policy is not needed for that.
- **The heap limit exists only on the Oracle GraalVM runtime** (production, `deployment/docker/brain/Dockerfile`). On other JDKs (e.g. Temurin in CI) GraalJS rejects the option when building the context. `ScriptSandboxLimits` checks that once when creating the executor and then omits the option (warn log), instead of letting every run fail. CPU and string limit work on both.
- **The heap check runs periodically:** a short allocation burst can exceed the limit before the context is aborted. It is a cap on sustained consumption, not a hard stop per allocation. A hard separation from the brain heap would only come with the policy `ISOLATED` (deliberately not implemented, `planning/multi-tenant-isolation.md` §3.5).
- **Self-test at start:** `ScriptSandboxSelfTest` runs probe scripts against the engine after `ApplicationReadyEvent` and logs whether heap and CPU limits actually take effect (`Script sandbox self-test passed` or `FAILED`).

#### 3.5.9 Error classes

Add to `ScriptExecutionException.ErrorClass`:

- `INVALID_HEADER` — the parser found a malformed tag value. The message names tag + value + reason.
- `MISSING_CAPABILITY` — `@requiresTools` declares tools that are not in the effective allow set. The message lists the missing names. Throws **before** eval, no token consumption for a script that cannot run anyway.

`HOST_EXCEPTION` / `GUEST_EXCEPTION` / `RESOURCE_EXHAUSTED` / `TIMEOUT` / `CANCELLED` stay unchanged.

#### 3.5.10 What happens without a header

The header is **optional**. A script without a header gets the whole default chain: caller param > settings default > code default. Existing callers (`JavaScriptTool`, `SkillScriptTool`, `ScriptedToolFactory`, `ScriptActionExecutor` — which also runs Ursahook scripts) need not change anything.

### 3.6 Node libraries (`require`)

Opt-in via `vance.script.require.enabled` (default `false`). A script that carries `@workspaceRoot` or `@requires` gets `require()` from a node RootDir of the project (default label `_jsengine`); without these tags it stays at `IOAccess.NONE`.

- **Only `<RootDir>/node_modules/` is readable** — read-only, symlinks out of the tree are rejected. The RootDir directory itself is reachable (GraalJS checks its CommonJS root), files directly in it (`package.json`, lockfile, anything else) are not.
- **`@requires`** lists registry packages: `name` or `name@range` (`lodash@^4`, `@scope/pkg`), comma- or whitespace-separated, without spaces in a range. Anything that npm would read as a path, URL, git source, alias or option (`file:…`, `./x`, `git+ssh://…`, `https://…`, `x@npm:y`, `--…`) is an `INVALID_HEADER` (`NpmPackageSpec`).
- **Post-installation:** if a `@requires` package is missing from `node_modules`, `ScriptLibraryProvisioner` installs it before the run — RootDir created if needed, serialized per RootDir. An existing package counts as fulfilled, the version is not checked against the range. The installation time is deducted from the wall-clock `timeout`; if it is used up → `TIMEOUT`. If the installation fails → `MISSING_CAPABILITY`. This way the storage comes back after a pod switch without an agent (`planning/multi-tenant-isolation.md` §4.6).
- **npm call** (`ScriptLibraryProvisioner`, script libraries for `@requires`): only registry specs, spec behind `--`, `--ignore-scripts`, registry on the command line (`vance.script.libraries.registry`), npm binary only from the configuration (`vance.script.libraries.*`) — never from RootDir metadata. An installation over the size limit is rolled back. (The runner has the same rules for `node` RootDirs on its side.)

---

## 4. Host API

The surface differs per side (see §1.1). Both follow the same principles: **Java POJO** with `@HostAccess.Export` methods, identity-carrying fields come from the `ExecutionContext` (set by the caller), **not from script parameters**. Thereby a script cannot leave its scope.

### 4a. Brain — `vance.*`

```js
// Tools — calls the same tool dispatcher as LLM tool calls
const result = vance.tools.call("web_search", { query: "graaljs sandboxing" });

// Tool discovery — what may this script call? (effective allow list
// of the bound process minus trigger-scoped denials)
vance.tools.list();            // string[] — sorted tool names
vance.tools.has("file_write"); // boolean — single check

// File adapter — ergonomic, capability-checked wrappers over the
// file_* WorkTarget tools (dispatch to the active WorkTarget of the process).
if (vance.files.isEnabled()) {          // = tools.has("file_read")
  const text = vance.files.read("data.csv");  // → content string (null if missing)
  const full = vance.files.readRaw("data.csv"); // → full file_read result map
  vance.files.write("out.csv", sorted);       // → file_write
  vance.files.list("sub");                    // → file_list
}
// read/write/list throw ScriptHostException if isEnabled() is false —
// no silent no-op. vance.files does NOT bypass the restriction: if the
// file_* tools are missing in the process's allow set, the adapter stays disabled.

// Process spawn — thin wrapper over tools.call("process_spawn", ...)
const handle = vance.process.spawn({ recipe: "analyze", task: "..." });

// Magrathea — start is a wrapper over tools.call("workflow_start", …),
// `name` goes through the _vance/workflows/ cascade, `path` starts exactly
// this document in its own project (workflows.md §8.8).
const run = vance.workflow.start({
  path: "workflows/helloworld.yaml", params: { ticket: "T-42" }
});
vance.workflow.status(run.workflowRunId);  // snapshot from the journal
                                           // projection, null if unknown
vance.workflow.current;                    // the own run — only in
                                           // script_task, otherwise null. Read-only.
// Note: sendEvent is not in the API in v1 — there is currently no suitable
// tool for it. Whoever wants to send events to sibling processes calls
// the respective tool directly via vance.tools.call(...).

// Read-only scope info
vance.context.tenantId;     // String
vance.context.projectId;    // String
vance.context.sessionId;    // String, possibly null
vance.context.processId;    // String — the process that triggered the run

// Structured logging — lands in the process log, not in stdout
vance.log.info("step done", { count: 3 });
```

`vance` is a Java POJO `VanceScriptApi` in `vance-brain`.

**What the brain API does NOT do (v1)**

- No direct Mongo access (no `vance.mongo`, no `*Repository` bindings).
- No service bean access (no Spring bean lookups via script).
- No filesystem (the `vance.fs` subsystem is a v2 topic, once workspace tools are final).
- No HTTP surface beyond what tools can do anyway.
- No WebSocket sending from the script.

If a script needs functionality that does not exist in this surface: **build a tool** (built-in or server tool), do not extend the surface. The gate is deliberately narrow.

The exception is narrowly defined and to be justified each time: a surface gets only something that should **not** be a tool. `vance.settings`/`vance.secret` read values that an LLM must not see; `vance.workflow.status` delivers a run snapshot that an agent, according to the `plans` manual, explicitly should *not* poll — a tool would be exactly the invitation to do so. Everything an LLM should also be allowed to do remains a tool and is at most wrapped by the surface (`vance.process.spawn`, `vance.workflow.start`, `vance.files.*`); thereby allow set, quotas and the trigger-scoped spawn block apply unchanged.

**Permission/quota path**

`vance.tools.call(...)` delegates to the same `ToolDispatcher` that the LLM tool loop uses. Thereby automatically apply:

- Tool resolution through the server tool cascade (project → `_tenant` → built-in)
- `enabled`/`primary` flags
- Recipe restrictions (`allowedTools…` list of the parent process)
- Quota buckets from [llm-resource-management](llm-resource-management.md)
- Tenant isolation
- **Client tool routing** via WebSocket (see [mcp-tool-routing](mcp-tool-routing.md)) — the script does not have to know whether a tool runs locally in the brain or remotely in the Foot

A script can thus do **nothing** that the executing process could not also do in the LLM tool loop.

### 4b. Foot — `client.*`

```js
// Locally registered client tools — what the Foot reported to the brain at bootstrap
const out = client.tools.call("client_exec_run", { command: "ls", cwd: "/tmp" });
client.tools.call("client_file_read", { path: "/tmp/foo.txt" });

// Read-only Foot identity
client.context.footId;       // String — who this Foot is
client.context.sessionId;    // String, possibly null — session hint from the brain call
client.context.requestId;    // String — unique ID of the remote call, for logging correlation

// Logging — lands in the Foot log and is mirrored via WebSocket back to the brain process
client.log.info("script step", { handled: 7 });
```

`client` is a Java POJO `ClientScriptApi` in `vance-foot`.

**Surface restriction — hard:**

- **Only local client tools** are visible. The `ClientToolService` in the Foot knows its own tools (`client_exec_run`, `client_file_*`, `client_javascript`, …). This list is the only source for `client.tools.call`.
- **No** server tools, **no** process surface, **no** recipes. The Foot simply does not know these concepts and should not "invent" them through script code.
- The script runs in the context of a brain-triggered remote tool call. `client.context.requestId` is the key with which the brain assigns the result to the original tool call.

**What the Foot API does NOT do (v1+v2):**

- No direct WebSocket access (no `client.brain.send(...)`). Communication runs exclusively via tool calls and tool result.
- No module loading. On user machines there is no reliable module path — the surface permanently stays a flat source.
- No direct service bean access in the Foot.

### 4c. Error mapping (both sides)

- Java exception in a host method → JS `Error` with `name` = Java class simple name, `message` = `getMessage()`. The stack trace is **not** exposed in JS.
- JS exception (uncaught) → the executor catches `PolyglotException`, wraps it in `ScriptExecutionException` with `errorClass` (`HOST_EXCEPTION`, `GUEST_EXCEPTION`, `RESOURCE_EXHAUSTED`, `TIMEOUT`, `CANCELLED`).
- The caller (`JavaScriptTool` in the brain or `ClientJavaScriptTool` in the Foot) decides how to pass the exception on to the LLM or to the tool result.

---

## 5. Call site

Two independent services — no common interface, because `vance-foot` must not depend on `vance-brain`/`vance-shared` and `vance-api` must carry no polyglot dep. The contracts are **structurally parallel**, but explained separately:

### 5a. Brain — `ScriptExecutor`

```java
public interface ScriptExecutor {
    ScriptResult run(ScriptRequest request);
}

public record ScriptRequest(
    String language,            // "js" — others are rejected in v1
    String code,
    @Nullable String sourceName, // for stack traces, default "<run>"
    ExecutionContext executionContext,
    Duration timeout            // default from settings
) {}

public record ScriptResult(
    @Nullable Object value,     // null if the script delivers no value
    Duration duration,
    long statementsExecuted     // from ResourceLimits, if available
) {}
```

- Lives in `vance-brain` under `de.mhus.vance.brain.script` (make the final path concrete on implementation). Replaces `JsEngine`.
- **Sole entry point** in the brain. Nobody except `ScriptExecutor` builds `Context`/`Engine` objects.
- `ExecutionContext` carries tenant/project/session/process plus quota bucket. Mandatory parameter — no default construction without scope.
- Settings for limits (statement limit, default timeout) via [settings-system](settings-system.md), scope cascade. Defaults in code.
- `language != "js"` → `IllegalArgumentException`. Jump point for a later GraalPy extension; deliberately restrictive in v1.

### 5b. Foot — `ClientScriptExecutor`

```java
public interface ClientScriptExecutor {
    ClientScriptResult run(ClientScriptRequest request);
}

public record ClientScriptRequest(
    String language,            // "js"
    String code,
    @Nullable String sourceName,
    ClientExecutionContext executionContext,  // footId, optional sessionId, requestId
    Duration timeout
) {}

public record ClientScriptResult(
    @Nullable Object value,
    Duration duration,
    long statementsExecuted
) {}
```

- Lives in `vance-foot` under `de.mhus.vance.foot.script`. Replaces `ClientJsEngine`.
- **Sole entry point** in the Foot.
- `ClientExecutionContext` carries only Foot-relevant fields — no tenant, no project, no quota bucket. These concepts belong to the brain.
- The executor is called exclusively by the `ClientJavaScriptTool`, which in turn is triggered by the brain via WebSocket tool routing (see [mcp-tool-routing](mcp-tool-routing.md)).
- `language != "js"` → `IllegalArgumentException`.

**Note on code duplication:** the two records and service classes are structurally similar, but deliberately separate. A common module would violate the dependency rules from CLAUDE.md. The duplication is manageable (~50 lines) and stable — changes to brain-specific concepts (quotas, scope) do **not** pull the Foot along.

### 5c. Script source: inline string vs. file

The primary input is **always** a string (`ScriptRequest.code`). Thereby the sandbox stays tight (`IOAccess` need not be opened) and the caller identity for "who may read which file" stays in the Java code, not in the polyglot context.

**Brain convenience.** The brain `ScriptExecutor` gets a second method for file loading:

```java
default ScriptResult runFile(Path path, ExecutionContext ctx, Duration timeout) {
    String code = Files.readString(path, StandardCharsets.UTF_8);
    return run(new ScriptRequest("js", code, path.toString(), ctx, timeout));
}
```

- Pure convenience: reads the file with JVM rights and delegates to `run(...)`.
- `sourceName = path.toString()` → stack traces carry the real path.
- No new code path, no second eval variant. In particular **no** GraalJS `Source`-from-`File` branch — the polyglot context sees only strings.
- The caller is responsible for the path being allowed to be read (e.g. only from a whitelist directory in the Docker image, once §8 v2 opens that). The method does not validate.

**Source caching** is explicitly out of scope. If the same script runs repeatedly and parsing latency is measured, we will later build a `CompiledScript` concept of its own — but only when a concrete use case demands it.

**Foot.** `ClientScriptExecutor` gets **no** file variant. Foot scripts come exclusively as a string from the remote tool call from the brain — there is no trustworthy Foot path. If a Foot script wants to read files, that goes via a client tool (`client_file_read`), not via the script loader.

---

## 6. Tools on the executors

### 6a. Brain — `JavaScriptTool`

Existing build (`vance-brain/.../tools/js/JavaScriptTool.java`), is moved onto the `ScriptExecutor`.

- Tool schema unchanged: `{ "code": "...", "timeoutMs": 5000 }` (or analogous).
- The tool implementation now only calls `scriptExecutor.run(...)` with the current `ExecutionContext`.
- No `ScriptEngine`/polyglot code of its own in the tool any more, no `JsEngine` singleton any more.
- The tool result contains `value` (made JSON-serializable — complex objects via the `JSON.stringify` convention in the script or mapper in the tool) and error info.

### 6b. Foot — `ClientJavaScriptTool`

New (or refactor of the former Foot-side JS tool path, which today uses `ClientJsEngine`).

- Registered via `ClientToolService` and reported to the brain at bootstrap (tool inventory sync, see [mcp-tool-routing](mcp-tool-routing.md)).
- Tool schema analogous to brain: `{ "code": "...", "timeoutMs": 5000 }`.
- The implementation calls `clientScriptExecutor.run(...)` with the `ClientExecutionContext` from the remote call.
- The tool result is passed back via the WebSocket tool answer to the brain — the brain maps it into the `vance.tools.call` result path or the LLM tool loop.
- No polyglot code of its own, no `ClientJsEngine` singleton any more.

### 6c. Cleanup

`JsEngine` and `ClientJsEngine` as classes are **deleted** with the implementation of this spec. They have no reason to exist any more next to the executors — simultaneous co-existence is explicitly not intended.

---

## 7. Unit tests

Mandatory tests that land together with the implementation. **Both sides** get their test suite — brain tests in `vance-brain/src/test/java/de/mhus/vance/brain/script/`, Foot tests in `vance-foot/src/test/java/de/mhus/vance/foot/script/`. The structures 7.1–7.7 apply to **both** suites; Foot-specific deviations are added in §7.8.

### 7.1 Executor test (happy paths)

- `run_returnsPrimitiveValue` — `42;` yields `ScriptResult.value == 42` (value of the last expression; a top-level `return` would be a SyntaxError).
- `run_returnsString` — string roundtrip.
- `run_returnsNullForVoidScript` — script without a return value.
- `run_executesMultipleStatements` — variables, loops, normal JS.
- `run_durationIsMeasured` — `duration > Duration.ZERO`.

### 7.2 Sandbox tests (must-fail)

- `run_deniesJavaTypeAccess` — `Java.type('java.lang.System')` throws `PolyglotException` (no `Java` builtin visible).
- `run_deniesFileIo` — an attempt at `java.io.File` access fails.
- `run_deniesThreadCreation` — `new Thread(...)` or worker constructs are blocked.
- `run_deniesProcessExec` — `Java.type('java.lang.Runtime').getRuntime().exec(...)` throws.
- `run_deniesReflection` — access to the `Class` object of a host object fails.
- `run_deniesEnvAccess` — `process.env`-like accesses are not there or return empty.

### 7.3 Resource limit tests

- `run_aborts_onStatementLimitExceeded` — `while(true){}` leads to `ScriptExecutionException(RESOURCE_EXHAUSTED)` within the expected time window.
- `run_aborts_onWallClockTimeout` — a script with a long polyglot operation behind `timeout=200ms` is aborted via `ctx.close(true)`.
- `run_doesNotLeakContext_onTimeout` — after a timeout there are no open `Context` references any more (smoke check via engine state, if an API is available; otherwise mock verification on `close`).

### 7.4 Host API tests

Brain (`vance.*`):

- `vanceContext_isReadable` — `vance.context.tenantId` delivers the value from `ExecutionContext`.
- `vanceContext_isReadOnly` — assignment `vance.context.tenantId = 'x'` throws (or is a no-op, depending on GraalJS strict mode — the test pins the desired behavior).
- `vanceTools_call_dispatchesToToolDispatcher` — mock dispatcher; verifies that the tool call was passed on with the correct `ExecutionContext`, **never** with script-passed tenant/project values.
- `vanceTools_call_returnsToolResult` — roundtrip of a `Map<String,Object>` answer as a JS object.
- `vanceTools_call_unknownTool_throwsInJs` — a missing tool is turned into a JS `Error`, catches with `try/catch`.
- `vanceTools_call_respectsRecipeRestrictions` — a tool that is blocked in the recipe filter throws also via script (mock dispatcher reports block).
- `vanceProcess_spawn_dispatchesToProcessService` — analogous mock setup for `process.spawn`.
- `vanceLog_info_writesToProcessLogger` — mock logger receives an entry with the correct process context.

Foot (`client.*`):

- `clientContext_isReadable` — `client.context.footId` delivers the value from `ClientExecutionContext`.
- `clientContext_isReadOnly` — assignment fails or changes nothing.
- `clientTools_call_dispatchesToClientToolService` — mock; verifies that the tool is called via the `ClientToolService` (not via a brain path).
- `clientTools_call_unknownTool_throwsInJs` — a tool that is not in the local inventory throws.
- `clientTools_call_doesNotExposeServerTools` — test that no "vance" namespace exists in the Foot context (`typeof vance === 'undefined'`).
- `clientLog_info_writesToFootLoggerWithRequestId` — logger mock receives the `requestId` of the remote call.

### 7.5 Cross-run isolation

- `run_doesNotShareGlobalsBetweenRuns` — the first run sets `globalThis.foo = 1`, the second run sees `typeof globalThis.foo === 'undefined'`.
- `run_doesNotShareHostBindingsBetweenRuns` — the first run tries to overwrite `vance`, the second run has the original `vance`.

### 7.6 Error mapping

- `run_javaException_inHostMethod_isMappedToJsError` — a mock tool throws `RuntimeException`, JS sees `Error` with the expected `message`, **no** stack trace.
- `run_uncaughtJsError_isWrapped` — `throw new Error("boom")` becomes `ScriptExecutionException(GUEST_EXCEPTION)`.

### 7.7 What is not tested

Performance benchmarks, heap leak stress, native-image compatibility — deliberately out of scope for the v1 test suite. A native-image smoke test will, if at all, be set up separately as a CI gate.

Tests may reuse the `Engine` singleton from the Spring context (test class with `@SpringBootTest` or an explicitly built engine in `@BeforeAll`). One fresh `Executor.run` call per test method (just like in production).

### 7.8 Foot-specific tests

In addition to §7.1–§7.7:

- `clientExecutor_rejectsServerToolNames` — calling `client.tools.call("web_search", …)` (a known server tool) fails, because the Foot does not know this tool locally. Prevents anyone from "accidentally" expecting server surface in client scripts.
- `clientExecutor_doesNotPersistAcrossRequests` — two consecutive remote calls with different `requestId`s see a fresh context (analogous to §7.5, but explicitly for the remote call path).

---

## 8. Deliberately NOT in v1

- **GraalPy** — separate spec, as soon as a concrete Python-only tool need exists. The surface (`vance.*` / `client.*`) would then be identical across languages.
- **Module loading in the Foot** — the brain loads npm packages via §3.6 (opt-in); the Foot does **not** get that — on user machines there is no reliable path. ESM `import` from the filesystem does not exist in the brain either.
- **Persistent script sessions** — no resume of a context across runs. Whoever needs state persists it explicitly via tools/documents.
- **Streaming output** from the script — the return value is a single result. Logging via `vance.log` / `client.log` is a side effect.
- **Sandbox policy `CONSTRAINED`/`ISOLATED`** — the limits from §3.5.8 run under `TRUSTED`; an isolate heap of its own is deliberately not implemented (`planning/multi-tenant-isolation.md` §3.5).
- **Direct Mongo/service bean access** — only via the `vance.*`/`client.*` gate.
- **JSR-223 bridge** — no `ScriptEngineManager` path.
- **Shared script module between brain and Foot** — deliberately kept separate (see §5).

---

## 9. References

- [server-tools](server-tools.md) — tool cascade that `vance.tools.call` docks onto
- [mcp-tool-routing](mcp-tool-routing.md) — brain-to-Foot tool routing that carries the `ClientJavaScriptTool` path
- [think-engines](think-engines.md) — engine lifecycle in which scripts run indirectly
- [llm-resource-management](llm-resource-management.md) — quota buckets to which the brain script call attaches
- [settings-system](settings-system.md) — defaults for statement limit / timeout
- GraalJS polyglot API: `org.graalvm.polyglot.Context`, `Engine`, `HostAccess`, `ResourceLimits`, `IOAccess`
