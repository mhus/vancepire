package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.toolpack.Tool;
import java.lang.reflect.Constructor;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.context.annotation.ClassPathScanningCandidateComponentProvider;
import org.springframework.core.type.filter.AssignableTypeFilter;

/**
 * Every {@code file_*} / {@code exec_*} tool stands for a triple: the wrapper
 * the LLM sees, a {@code client_*} backend on the user's machine
 * ({@code vance-foot}) and a {@code runner_*} backend on the project's runner
 * ({@code vance-brain}). One tool name has to mean one thing, so all three
 * schemas must agree.
 *
 * <p>This is the guard for that. Convention alone does not hold it: the three
 * classes live in two Maven modules with no dependency between them and get
 * extended independently. Each time they drifted, the symptom was a parameter
 * that travelled all the way to a backend that never read it — invisible to
 * the caller, who then re-tried with variations. The 2026-08-11 incident (a
 * {@code file_read maxChars} that did nothing on CLIENT) cost 8 iterations,
 * four spawned diagnostic processes and ~2 EUR of tokens before a human
 * stopped it; the same audit then found {@code path} being ignored by three
 * WORK backends and {@code glob}/{@code lines} params that no backend read at
 * all.
 *
 * <p>It lives in {@code qa/} rather than next to the code because this is the
 * only module that can see both {@code vance-brain} and {@code vance-foot} —
 * {@code vance-foot} is restricted to {@code vance-api} by design. Tagged
 * {@code it}: no LLM, no container, pure schema reflection, runs in the
 * default {@code scripts/qa.sh} lane.
 *
 * <p>Two rules, checked per triple:
 *
 * <ol>
 *   <li><b>Backend symmetry</b> — the two backends declare the same params,
 *       modulo {@code dirName} (WORK-only by design: it names a RootDir, a
 *       concept the CLIENT side does not have, and the dispatcher strips it
 *       before a CLIENT call).</li>
 *   <li><b>Wrapper fidelity</b> — the wrapper declares exactly what the
 *       backends share, plus {@code dirName} where the runner backend takes one.
 *       A param the backends support but the wrapper hides is a capability the
 *       LLM cannot reach; a param the wrapper declares but no backend reads is
 *       a promise nothing keeps.</li>
 * </ol>
 *
 * <p>There is deliberately <b>no exception list</b>. If a future param really
 * only makes sense on one target, the honest encoding is a separate tool, not
 * a wrapper that lies about half its surface.
 */
@Tag("it")
class WorkTargetToolSymmetryTest {

    /**
     * WORK-only by design and therefore exempt from rule 1. Not a loophole:
     * {@code WorkTargetDispatcher} removes it from CLIENT/DAEMON calls and
     * every wrapper documents it as ignored there.
     */
    private static final String WORK_ONLY_PARAM = "dirName";

    private static final List<String> WRAPPERS = List.of(
            "file_read",
            "file_write",
            "file_edit",
            "file_list",
            "file_find",
            "file_grep",
            "file_head_tail",
            "file_count",
            "file_delete",
            "exec_run",
            "exec_status",
            "exec_tail",
            "exec_kill");

    /** Packages holding the three implementation families. */
    private static final List<String> TOOL_PACKAGES = List.of(
            "de.mhus.vance.brain.tools.worktarget",
            "de.mhus.vance.brain.tools.exec",
            "de.mhus.vance.foot.tools.file",
            "de.mhus.vance.foot.tools.exec");

    private static final Map<String, Tool> TOOLS = scanTools();

    @TestFactory
    List<DynamicTest> everyTripleDeclaresTheSameParams() {
        return WRAPPERS.stream()
                .map(name -> DynamicTest.dynamicTest(name, () -> {
                    Tool wrapper = require(name);
                    Tool client = require("client_" + name);
                    Tool work = require("runner_" + name);

                    Set<String> clientParams = params(client);
                    Set<String> declaredWorkParams = params(work);
                    Set<String> workParams = new TreeSet<>(declaredWorkParams);
                    workParams.remove(WORK_ONLY_PARAM);

                    assertThat(workParams)
                            .as(
                                    "runner_%s and client_%s must declare the same params "
                                            + "(dirName excepted) — one tool name, one contract",
                                    name, name)
                            .isEqualTo(clientParams);

                    // dirName belongs in the wrapper exactly where the WORK backend
                    // takes one. The job-id tools (exec_status/_tail/_kill) address a
                    // running process, not a directory, so none of the three has it —
                    // derived from the backends rather than asserted flat, so the rule
                    // needs no per-tool exception.
                    Set<String> expectedWrapper = new TreeSet<>(clientParams);
                    if (declaredWorkParams.contains(WORK_ONLY_PARAM)) {
                        expectedWrapper.add(WORK_ONLY_PARAM);
                    }
                    assertThat(params(wrapper))
                            .as(
                                    "wrapper %s must declare exactly what its backends share "
                                            + "(plus dirName where the runner backend takes one) — "
                                            + "anything less hides a capability, anything more "
                                            + "promises what no backend delivers",
                                    name)
                            .isEqualTo(expectedWrapper);
                }))
                .toList();
    }

    @Test
    void requiredParamsAgreeAcrossTheTriple() {
        Map<String, String> mismatches = new LinkedHashMap<>();
        for (String name : WRAPPERS) {
            Set<String> w = required(require(name));
            Set<String> c = required(require("client_" + name));
            Set<String> k = required(require("runner_" + name));
            if (!w.equals(c) || !w.equals(k)) {
                mismatches.put(name, "wrapper=" + w + " client=" + c + " work=" + k);
            }
        }
        // A param that is mandatory on one target and optional on another means
        // the same call succeeds or fails depending on where the worker runs.
        assertThat(mismatches).as("required-param sets must agree per triple").isEmpty();
    }

    // ──────────────── schema reflection ────────────────

    private static Tool require(String toolName) {
        Tool t = TOOLS.get(toolName);
        assertThat(t).as("tool '%s' must exist on the classpath", toolName).isNotNull();
        return t;
    }

    private static Set<String> params(Tool tool) {
        Map<String, Object> schema = tool.paramsSchema();
        Object props = schema == null ? null : schema.get("properties");
        Set<String> out = new TreeSet<>();
        if (props instanceof Map<?, ?> m) {
            for (Object k : m.keySet()) {
                if (k instanceof String s) out.add(s);
            }
        }
        return out;
    }

    private static Set<String> required(Tool tool) {
        Map<String, Object> schema = tool.paramsSchema();
        Object req = schema == null ? null : schema.get("required");
        Set<String> out = new TreeSet<>();
        if (req instanceof Iterable<?> it) {
            for (Object k : it) {
                if (k instanceof String s) out.add(s);
            }
        }
        return out;
    }

    /**
     * Instantiates every {@link Tool} in the five packages with all-null
     * constructor args and indexes it by {@link Tool#name()}.
     *
     * <p>Scanning rather than a hand-written class list on purpose: a new
     * triple is then covered the moment it is added, which is the whole point
     * of a drift guard. Null args are safe because every one of these tools
     * builds its schema as a static constant — a tool that touches its
     * collaborators in the constructor shows up as a scan failure, not as a
     * silently skipped check.
     */
    private static Map<String, Tool> scanTools() {
        ClassPathScanningCandidateComponentProvider scanner = new ClassPathScanningCandidateComponentProvider(false);
        scanner.addIncludeFilter(new AssignableTypeFilter(Tool.class));
        Map<String, Tool> out = new LinkedHashMap<>();
        List<String> failures = new java.util.ArrayList<>();
        for (String pkg : TOOL_PACKAGES) {
            for (BeanDefinition bd : scanner.findCandidateComponents(pkg)) {
                String className = bd.getBeanClassName();
                if (className == null) continue;
                try {
                    Class<?> c = Class.forName(className);
                    if (c.isInterface() || java.lang.reflect.Modifier.isAbstract(c.getModifiers())) {
                        continue;
                    }
                    Constructor<?> ctor = shortestConstructor(c);
                    ctor.setAccessible(true);
                    Object[] args = new Object[ctor.getParameterCount()];
                    Tool tool = (Tool) ctor.newInstance(args);
                    out.put(tool.name(), tool);
                } catch (ReflectiveOperationException | RuntimeException e) {
                    failures.add(className + ": " + e);
                }
            }
        }
        // Not fatal on its own — only a triple member that failed to load makes
        // a test fail, and then the message needs to say why.
        addRunnerTools(out, failures);
        if (!failures.isEmpty()) {
            System.out.println("[symmetry] tools that could not be instantiated: " + failures);
        }
        return out;
    }

    /**
     * The {@code runner_*} backends are beans of a package-private configuration that need a
     * {@code RunnerWork}; they are built over mocks — only name and schema are read.
     */
    private static void addRunnerTools(Map<String, Tool> out, List<String> failures) {
        try (org.springframework.context.annotation.AnnotationConfigApplicationContext context =
                new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            for (String type : List.of(
                    "de.mhus.vance.brain.tools.runner.RunnerWork",
                    "de.mhus.vance.brain.tools.runner.RunnerJobs",
                    "de.mhus.vance.brain.tools.runner.GitCredentialResolver",
                    "de.mhus.vance.brain.tools.runner.RunnerRepoUrl")) {
                registerMock(context, Class.forName(type));
            }
            context.register(Class.forName("de.mhus.vance.brain.tools.runner.RunnerToolConfiguration"));
            context.refresh();
            context.getBeansOfType(Tool.class).values().forEach(t -> out.put(t.name(), t));
        } catch (ReflectiveOperationException | RuntimeException e) {
            failures.add("RunnerToolConfiguration: " + e);
        }
    }

    private static <T> void registerMock(
            org.springframework.context.annotation.AnnotationConfigApplicationContext context, Class<T> type) {
        context.registerBean(type, () -> org.mockito.Mockito.mock(type));
    }

    private static Constructor<?> shortestConstructor(Class<?> c) {
        Constructor<?>[] all = c.getDeclaredConstructors();
        Constructor<?> best = all[0];
        for (Constructor<?> ctor : all) {
            if (ctor.getParameterCount() < best.getParameterCount()) best = ctor;
        }
        return best;
    }
}
