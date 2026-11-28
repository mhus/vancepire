package de.mhus.vance.brain.script;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.util.unit.DataSize;

/**
 * Spring-binding for {@code vance.script.*} application properties.
 * See {@code specification/public/script-engine.md} §3.5.7 for the canonical
 * key list + defaults.
 *
 * <p>Per-tenant overrides go through the {@code SettingService}
 * cascade with the same keys ({@code vance.script.timeout.default}
 * etc.). This properties bag is the JVM-wide floor when no
 * tenant-setting exists.
 */
@ConfigurationProperties(prefix = "vance.script")
public class ScriptEngineProperties {

    private TimeoutLimits timeout = new TimeoutLimits();
    private StatementLimits statements = new StatementLimits();
    private ResultLimits result = new ResultLimits();
    private Capabilities capabilities = new Capabilities();
    private Require require = new Require();
    private Limits limits = new Limits();

    public TimeoutLimits getTimeout() {
        return timeout;
    }

    public void setTimeout(TimeoutLimits timeout) {
        this.timeout = timeout;
    }

    public StatementLimits getStatements() {
        return statements;
    }

    public void setStatements(StatementLimits statements) {
        this.statements = statements;
    }

    public ResultLimits getResult() {
        return result;
    }

    public void setResult(ResultLimits result) {
        this.result = result;
    }

    public Capabilities getCapabilities() {
        return capabilities;
    }

    public void setCapabilities(Capabilities capabilities) {
        this.capabilities = capabilities;
    }

    public Require getRequire() {
        return require;
    }

    public void setRequire(Require require) {
        this.require = require;
    }

    public Limits getLimits() {
        return limits;
    }

    public void setLimits(Limits limits) {
        this.limits = limits;
    }

    public static class TimeoutLimits {
        /** Default wall-clock for a script run when neither header
         *  nor caller specifies one. */
        private Duration defaultValue = Duration.ofSeconds(30);
        /** Hard floor — header values below this get clamped up. */
        private Duration min = Duration.ofSeconds(1);
        /** Hard cap — header values above this get clamped down +
         *  warn-log. */
        private Duration max = Duration.ofHours(1);

        public Duration getDefault() {
            return defaultValue;
        }

        public void setDefault(Duration v) {
            this.defaultValue = v;
        }

        public Duration getMin() {
            return min;
        }

        public void setMin(Duration v) {
            this.min = v;
        }

        public Duration getMax() {
            return max;
        }

        public void setMax(Duration v) {
            this.max = v;
        }
    }

    public static class StatementLimits {
        private long defaultValue = 1_000_000L;
        private long min = 1_000L;
        private long max = 100_000_000L;

        public long getDefault() {
            return defaultValue;
        }

        public void setDefault(long v) {
            this.defaultValue = v;
        }

        public long getMin() {
            return min;
        }

        public void setMin(long v) {
            this.min = v;
        }

        public long getMax() {
            return max;
        }

        public void setMax(long v) {
            this.max = v;
        }
    }

    /**
     * Bounds the size of the value a script returns while it is being
     * marshalled back into Java ({@code GraaljsScriptExecutor.mapValue}).
     * A statement limit caps CPU but not the size of the return graph:
     * a script that returns a giant array or a self-referential object
     * would otherwise OOM (huge array) or StackOverflow (cycle) the
     * shared Brain JVM during result extraction. {@code maxNodes} caps
     * the total array-elements + object-members materialised; the
     * header tag {@code @maxResultNodes} overrides the default within
     * {@code [min, max]}. {@code maxDepth} bounds the recursion depth,
     * which also stops a cyclic return value before it overflows the
     * stack.
     *
     * <p>Memory allocated <em>during</em> execution is bounded separately
     * by {@link Limits}.
     */
    public static class ResultLimits {
        private long defaultValue = 1_000_000L;
        private long min = 1_000L;
        private long max = 100_000_000L;
        private int maxDepth = 64;

        public long getDefault() {
            return defaultValue;
        }

        public void setDefault(long v) {
            this.defaultValue = v;
        }

        public long getMin() {
            return min;
        }

        public void setMin(long v) {
            this.min = v;
        }

        public long getMax() {
            return max;
        }

        public void setMax(long v) {
            this.max = v;
        }

        public int getMaxDepth() {
            return maxDepth;
        }

        public void setMaxDepth(int v) {
            this.maxDepth = v;
        }
    }

    /**
     * Toggles the GraalJS CommonJS-require pathway. Disabled by
     * default — scripts run with {@code IOAccess.NONE} and
     * {@code require()} is undefined, identical to legacy v0
     * behaviour. When enabled, a script with a {@code @workspaceRoot}
     * header tag can {@code require()} packages from the corresponding
     * Node RootDir's {@code node_modules} folder, via a sandboxed
     * read-only FileSystem that denies access to anything else.
     *
     * <p>Even with {@code enabled=true}, a script without
     * {@code @workspaceRoot} uses the legacy IOAccess.NONE pathway —
     * there is no implicit workspace binding.
     */
    public static class Require {
        /** Master switch. Default false — feature is opt-in. */
        private boolean enabled = false;

        /** Default workspace label that resolves to a Node RootDir
         *  when a script omits {@code @workspaceRoot} but the require
         *  pathway is otherwise active. Default {@code "_jsengine"}
         *  matches {@link de.mhus.vance.exec.NodeHandler#DEFAULT_LABEL}. */
        private String defaultLabel = "_jsengine";

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean v) {
            this.enabled = v;
        }

        public String getDefaultLabel() {
            return defaultLabel;
        }

        public void setDefaultLabel(String v) {
            this.defaultLabel = v;
        }
    }

    /**
     * Per-context sandbox limits for memory and CPU while the script runs
     * ({@code planning/multi-tenant-isolation.md} §3.1). Operator config
     * only — a script header ({@code @maxHeapMemory}, {@code @maxCpuTime})
     * may narrow them, never widen.
     *
     * <ul>
     *   <li>{@code maxHeapMemory} → {@code sandbox.MaxHeapMemory}. Checked
     *       periodically by the runtime, so a short allocation burst can
     *       overshoot before the context is cancelled. Supported on Oracle
     *       GraalVM only; on other JDKs the option is rejected and the
     *       executor runs without it ({@link ScriptSandboxLimits}).</li>
     *   <li>{@code maxCpuTime} → {@code sandbox.MaxCPUTime}. Counts CPU, not
     *       waiting on tool calls — the wall-clock timeout covers that.</li>
     *   <li>{@code maxStringLength} → {@code js.string-length-limit}. Stops
     *       a single huge string allocation before the periodic heap check
     *       could see it.</li>
     * </ul>
     */
    public static class Limits {
        private DataSize maxHeapMemory = DataSize.ofMegabytes(256);
        private Duration maxCpuTime = Duration.ofSeconds(60);
        private int maxStringLength = 32 * 1024 * 1024;

        public DataSize getMaxHeapMemory() {
            return maxHeapMemory;
        }

        public void setMaxHeapMemory(DataSize v) {
            this.maxHeapMemory = v;
        }

        public Duration getMaxCpuTime() {
            return maxCpuTime;
        }

        public void setMaxCpuTime(Duration v) {
            this.maxCpuTime = v;
        }

        public int getMaxStringLength() {
            return maxStringLength;
        }

        public void setMaxStringLength(int v) {
            this.maxStringLength = v;
        }
    }

    public static class Capabilities {
        /** When {@code true}, {@code @requiresTools} is checked
         *  pre-eval; declared-but-not-allowed entries raise
         *  MISSING_CAPABILITY before the script runs. When
         *  {@code false}, the check defers to runtime — the
         *  individual tool call fails with a regular ToolException
         *  if the tool isn't in scope. */
        private boolean enforceRequires = true;

        public boolean isEnforceRequires() {
            return enforceRequires;
        }

        public void setEnforceRequires(boolean v) {
            this.enforceRequires = v;
        }
    }
}
