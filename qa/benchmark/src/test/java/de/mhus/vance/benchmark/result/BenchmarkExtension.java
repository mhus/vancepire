package de.mhus.vance.benchmark.result;

import java.lang.reflect.Method;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.extension.AfterAllCallback;
import org.junit.jupiter.api.extension.ExtensionContext;
import org.junit.jupiter.api.extension.ExtensionContext.Namespace;
import org.junit.jupiter.api.extension.InvocationInterceptor;
import org.junit.jupiter.api.extension.ReflectiveInvocationContext;

/**
 * JUnit 5 extension that turns a benchmark class into "always-green":
 *
 * <ul>
 *   <li>Methods annotated with {@link BenchmarkCase} are {@code void}
 *       (JUnit's discovery silently drops {@code @Test} methods with
 *       non-void return types) and report their outcome by calling
 *       {@link #record(BenchmarkResult)} inside the body.
 *       {@code AbstractBenchmark.record(...)} re-exposes the same call.</li>
 *   <li>The {@link InvocationInterceptor} wraps each test invocation,
 *       catches {@link AssertionError} / {@link Exception}, and turns it
 *       into a graded result carrying a single failed {@code
 *       test-completed} stage (or, when the body already recorded one,
 *       that result with the verdict flipped — see
 *       {@link BenchmarkResult#failedWith(String)}). The exception is NOT
 *       re-thrown, so surefire reports the suite green and the next test
 *       runs regardless.</li>
 *   <li>If the body returns without recording a result, the extension
 *       defaults to a "no result recorded — defaulted to pass" entry.</li>
 *   <li>After the class finishes, {@link AfterAllCallback#afterAll} writes
 *       the markdown + json report to {@code qa/benchmark/results/}.</li>
 * </ul>
 *
 * <p>The current-result holder is a {@link ThreadLocal} because JUnit
 * invokes the {@code @Test} method on the same thread the interceptor
 * is wrapping. The interceptor clears the holder before each test and
 * reads it back after the invocation returns.
 */
public final class BenchmarkExtension implements InvocationInterceptor, AfterAllCallback {

    private static final Namespace NS = Namespace.create(BenchmarkExtension.class);
    private static final String COLLECTOR_KEY = "collector";

    private static final ThreadLocal<BenchmarkResult> CURRENT = new ThreadLocal<>();

    /**
     * Called from a benchmark test body to report the outcome of the
     * current test method. The interceptor picks it up after
     * {@link Invocation#proceed()} returns.
     */
    public static void record(BenchmarkResult result) {
        CURRENT.set(result);
    }

    @Override
    public void interceptTestMethod(
            Invocation<Void> invocation,
            ReflectiveInvocationContext<Method> invocationContext,
            ExtensionContext extensionContext)
            throws Throwable {

        Method method = invocationContext.getExecutable();
        BenchmarkCase tag = method.getAnnotation(BenchmarkCase.class);
        if (tag == null) {
            invocation.proceed();
            return;
        }

        CURRENT.remove();
        BenchmarkResult result;
        try {
            invocation.proceed();
            BenchmarkResult recorded = CURRENT.get();
            result = recorded != null ? recorded : BenchmarkResult.pass("no result recorded — defaulted to pass");
        } catch (Throwable t) {
            BenchmarkResult partial = CURRENT.get();
            String thrown = t.getClass().getSimpleName() + ": " + safeMessage(t);
            // Graded on both paths, never BenchmarkResult.fail(...): an
            // empty check list marks a sample v1-binary, and the report
            // keeps one scale per test column and excludes the older
            // generation. A thrown HttpTimeoutException would therefore
            // not read as a failed run — the sample would vanish from the
            // model's row entirely, which is how two lost muse-glimmer
            // samples first showed up as a suspiciously short column.
            //
            // If the test recorded a result before throwing, the throw
            // tells us something went wrong AFTER that — keep its checks
            // as evidence and flip the verdict.
            result = partial != null
                    ? partial.failedWith("then threw " + thrown)
                    : BenchmarkResult.scored(BenchmarkScore.builder()
                            .stage("test-completed", 1.0, false, thrown)
                            .build());
        } finally {
            CURRENT.remove();
        }

        collector(extensionContext)
                .record(extensionContext.getRequiredTestClass().getName(), method.getName(), tag.capability(), result);
        // Deliberately swallow any thrown exception — the verdict is in
        // the collector and surefire stays green.
    }

    @Override
    public void afterAll(ExtensionContext context) {
        BenchmarkRunCollector c = collector(context);
        c.writeReport();
        // After this class' .md/.json hit disk, rebuild the cross-run
        // matrix from ALL JSON reports in the dir. Each surefire fork
        // converges on the same content; the last JVM wins with the
        // most complete picture. Failures of the summary write are
        // swallowed — they must never tank an otherwise green run.
        try {
            SummaryReportBuilder.rebuild(c.resolvedResultsDir());
        } catch (RuntimeException ignored) {
            // best-effort
        }
        // Snapshot brain.log + foot.log to TWO destinations:
        //   1. qa/benchmark/results/<slug>.{brain,foot}.log
        //      — sits next to the per-class .md / .json so a reviewer
        //        can read the workflow right next to the verdict.
        //   2. qa/benchmark/logs/<run-id>/<class>-{brain,foot}.log
        //      — keeps the per-run aggregate alongside console.log for
        //        debugging the orchestration / setup phase.
        // Both writes are best-effort. The source files would be
        // overwritten by the next test class' JVM otherwise.
        try {
            snapshotLogs(context, c);
        } catch (RuntimeException ignored) {
            // best-effort
        }
    }

    private static void snapshotLogs(ExtensionContext context, BenchmarkRunCollector collector) {
        java.nio.file.Path workbenchRoot = locateWorkbenchRoot();
        if (workbenchRoot == null) return;
        java.nio.file.Path src = workbenchRoot.resolve("qa/benchmark/target/ai-test");
        if (!java.nio.file.Files.isDirectory(src)) return;

        java.nio.file.Path brainSrc = src.resolve("brain.log");
        java.nio.file.Path footSrc = src.resolve("foot.log");

        // (1) Sibling to the .md / .json — uses the slug the collector
        //     just wrote. Always attempted as long as a report was
        //     written (collector.lastSlug() not null).
        String slug = collector.lastSlug();
        if (slug != null && !slug.isBlank()) {
            java.nio.file.Path resultsDir = collector.resolvedResultsDir();
            try {
                java.nio.file.Files.createDirectories(resultsDir);
                copyIfPresent(brainSrc, resultsDir.resolve(slug + ".brain.log"));
                copyIfPresent(footSrc, resultsDir.resolve(slug + ".foot.log"));
            } catch (java.io.IOException ignored) {
                // best-effort
            }
        }

        // (2) Per-run logs/ aggregate — only when wb-wrapper stamped a
        //     run-id; under direct `mvn test` we skip the aggregate.
        String runId = System.getenv("VANCE_BENCHMARK_RUN_ID");
        if (runId == null || runId.isBlank()) {
            runId = System.getProperty("vance.benchmark.run-id", "");
        }
        if (!runId.isBlank()) {
            java.nio.file.Path dst = workbenchRoot.resolve("qa/benchmark/logs/" + runId);
            try {
                java.nio.file.Files.createDirectories(dst);
                String klass = simpleClassName(context.getRequiredTestClass().getName());
                copyIfPresent(brainSrc, dst.resolve(klass + "-brain.log"));
                copyIfPresent(footSrc, dst.resolve(klass + "-foot.log"));
            } catch (java.io.IOException ignored) {
                // best-effort
            }
        }
    }

    private static java.nio.file.@Nullable Path locateWorkbenchRoot() {
        java.nio.file.Path candidate = java.nio.file.Path.of("").toAbsolutePath();
        for (int i = 0; i < 8 && candidate != null; i++) {
            if (java.nio.file.Files.isDirectory(candidate.resolve("qa"))
                    && java.nio.file.Files.isRegularFile(candidate.resolve("pnpm-workspace.yaml"))) {
                return candidate;
            }
            candidate = candidate.getParent();
        }
        return null;
    }

    private static void copyIfPresent(java.nio.file.Path src, java.nio.file.Path dst) {
        try {
            if (java.nio.file.Files.isRegularFile(src)) {
                java.nio.file.Files.copy(src, dst, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (java.io.IOException ignored) {
            // best-effort
        }
    }

    private static String simpleClassName(String fqn) {
        int dot = fqn.lastIndexOf('.');
        return dot < 0 ? fqn : fqn.substring(dot + 1);
    }

    private static BenchmarkRunCollector collector(ExtensionContext context) {
        return context.getRoot()
                .getStore(NS)
                .getOrComputeIfAbsent(COLLECTOR_KEY, k -> new BenchmarkRunCollector(), BenchmarkRunCollector.class);
    }

    private static String safeMessage(@Nullable Throwable t) {
        if (t == null) return "";
        String message = t.getMessage() == null ? "" : t.getMessage();
        // The exception detail is the only place a thrown stacktrace
        // survives — the harness swallows the throw to stay
        // always-green. Without the frames an empty-message
        // UnsupportedOperationException (or any bare throw) is
        // undiagnosable from the result JSON alone.
        StringBuilder withFrames = new StringBuilder(message);
        appendFrames(withFrames, t, 15);
        // The real reason is often NESTED — a wrapped driver or
        // spring exception whose cause carries the actual failure
        // (e.g. Mongo 'connection reset' inside an IllegalStateException).
        // Walk the cause chain, each level with its own message and
        // the frames that differ from the wrapper's.
        Throwable cause = t.getCause();
        int depth = 0;
        while (cause != null && depth < 4) {
            withFrames
                    .append("\nCaused by: ")
                    .append(cause.getClass().getName())
                    .append(": ")
                    .append(cause.getMessage() == null ? "" : cause.getMessage());
            appendFrames(withFrames, cause, 8);
            cause = cause.getCause();
            depth++;
        }
        return withFrames.toString();
    }

    private static void appendFrames(StringBuilder out, Throwable t, int max) {
        StackTraceElement[] frames = t.getStackTrace();
        int limit = Math.min(frames.length, max);
        for (int i = 0; i < limit; i++) {
            out.append("\n    at ").append(frames[i]);
        }
        if (frames.length > limit) {
            out.append("\n    ... ").append(frames.length - limit).append(" more");
        }
    }
}
