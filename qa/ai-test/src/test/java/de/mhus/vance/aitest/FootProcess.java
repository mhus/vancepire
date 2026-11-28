package de.mhus.vance.aitest;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.jspecify.annotations.Nullable;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Manages the vance-foot subprocess for an ai-test. Foot runs in
 * {@code daemon} mode (no REPL) and is driven through its debug REST endpoint.
 *
 * <p>Lifecycle:
 * <ul>
 *   <li>{@link #start(String)} — copies {@code foot-application-aitest.yaml}
 *       from test resources into {@code workdir/application.yaml}, then exec's
 *       {@code java -jar vancepire-foot.jar daemon --no-bootstrap} with
 *       {@code workdir} as the subprocess working directory and
 *       {@code workdir/foot.log} as stdout/stderr sink.</li>
 *   <li>{@link #waitForHealth(Duration)} — polls {@code GET /debug/health}.</li>
 *   <li>{@link #command(String)} — issues {@code POST /debug/command}.</li>
 *   <li>{@link #state()} — issues {@code GET /debug/state}.</li>
 *   <li>{@link #stop()} — sends {@code SIGTERM} (Process.destroy) and waits.</li>
 * </ul>
 *
 * <p>Configuration lookup:
 * <ul>
 *   <li>System property {@code vance.foot.jar} — absolute path to the foot
 *       executable jar (set by surefire from the ai-test pom).</li>
 *   <li>System property {@code vance.aitest.workdir} — absolute path of the
 *       per-run working directory (typically {@code target/ai-test}).</li>
 * </ul>
 */
public final class FootProcess {

    public static final int DEBUG_PORT = 18766;

    private static final String DEBUG_BASE = "http://127.0.0.1:" + DEBUG_PORT;

    /**
     * Default wait for a single {@code input}/{@code chat} turn. 150 s suits
     * a fast model; slower models can raise it with the env var
     * {@code VANCE_AITEST_CHAT_TIMEOUT_S} (seconds) without touching tests.
     */
    private static final Duration DEFAULT_TURN_TIMEOUT = defaultTurnTimeout();

    private static Duration defaultTurnTimeout() {
        String env = System.getenv("VANCE_AITEST_CHAT_TIMEOUT_S");
        if (env != null && !env.isBlank()) {
            try {
                return Duration.ofSeconds(Long.parseLong(env.trim()));
            } catch (NumberFormatException ignored) {
                // fall through to the default
            }
        }
        return Duration.ofSeconds(150);
    }

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();

    private @Nullable Process process;
    private @Nullable Path workdir;

    /** Start the foot with the client sandbox DISABLED (the default for E2E). */
    public synchronized void start(String resourceYamlName) throws IOException {
        start(resourceYamlName, /*disableSandbox*/ true, /*policyResource*/ null);
    }

    /**
     * Start the foot with the client sandbox ENABLED and nothing allowed.
     * Headless mode ({@code --no-ui}) makes an ASK decision auto-deny, so a
     * brain-driven {@code client_exec_run} / {@code client_file_*} with no
     * matching allow rule is a deterministic deny.
     */
    public synchronized void startSandboxed(String resourceYamlName) throws IOException {
        start(resourceYamlName, /*disableSandbox*/ false, /*policyResource*/ null);
    }

    /**
     * Start sandboxed with a per-test policy — the shape a test should use
     * when it legitimately needs host access: deny by default, allow exactly
     * what the test exercises.
     *
     * <p>{@code policyResource} is a classpath YAML in the permissions-file
     * format, installed as the <b>central</b> policy. Central on purpose: a
     * project-local file may only tighten — {@code PermissionConfigLoader}
     * drops local allow rules by design — so an allow-list has nowhere else
     * to live.
     *
     * <pre>
     * permissions:
     *   commands:
     *     allow: ["^python3? ", "^echo "]
     * </pre>
     */
    public synchronized void startSandboxed(String resourceYamlName, String policyResource) throws IOException {
        start(resourceYamlName, /*disableSandbox*/ false, policyResource);
    }

    /**
     * Start sandboxed against a foot config that exists only as a file (generated at run time,
     * e.g. with credentials of a remote deployment) instead of a classpath resource. Same
     * policy rules as {@link #startSandboxed(String, String)}.
     */
    public synchronized void startSandboxedWithConfigFile(Path applicationYaml, String policyResource)
            throws IOException {
        start(applicationYaml, null, /*disableSandbox*/ false, policyResource);
    }

    private synchronized void start(String resourceYamlName, boolean disableSandbox, @Nullable String policyResource)
            throws IOException {
        start(null, resourceYamlName, disableSandbox, policyResource);
    }

    private synchronized void start(
            @Nullable Path configFile,
            @Nullable String resourceYamlName,
            boolean disableSandbox,
            @Nullable String policyResource)
            throws IOException {
        if (process != null && process.isAlive()) {
            return;
        }
        Path jar = resolveFootJar();
        Path wd = resolveWorkdir();
        Files.createDirectories(wd);
        clearLog(wd.resolve("foot.log"));

        // Copy the foot config from test resources into the workdir as
        // application.yaml so the foot subprocess (running in this dir) picks
        // it up automatically — and we also pass --config explicitly so the
        // location is unambiguous in the subprocess logs.
        Path appYaml = wd.resolve("application.yaml");
        if (configFile != null) {
            Files.copy(configFile, appYaml, StandardCopyOption.REPLACE_EXISTING);
        } else {
            copyFromClasspath(resourceYamlName, appYaml);
            // The yamls name the default brain port; follow -Dserver.port.
            String yaml = Files.readString(appYaml).replace("localhost:18080", "localhost:" + AitestPorts.PORT);
            Files.writeString(appYaml, yaml);
        }

        // Test-only logback config that routes ALL output through stdout —
        // combined with redirectErrorStream below this collapses logs,
        // ChatTerminal prints and JVM warnings into one fixed file (foot.log)
        // instead of foot's production split between vancepire.log + stdout.
        Path logback = wd.resolve("foot-logback-aitest.xml");
        copyFromClasspath("foot-logback-aitest.xml", logback);

        java.util.List<String> argv = new java.util.ArrayList<>(java.util.List.of(
                javaBinary(),
                "-Dlogging.config=" + logback.toAbsolutePath(),
                // Isolate the global .vance home to a per-test temp dir so a
                // developer's real ~/.vance/access.yaml can never leak into an
                // E2E run and override the configured test credentials.
                "-Dvance.home=" + wd.resolve("vance-home").toAbsolutePath(),
                "-jar",
                jar.toAbsolutePath().toString(),
                "--rest-api",
                "--no-connect",
                "--no-ui",
                "--no-bootstrap"));
        if (policyResource != null) {
            Path policy = wd.resolve("permissions-aitest.yaml");
            copyFromClasspath(policyResource, policy);
            // Central slot: only the central file may carry allow rules.
            argv.add(2, "-Dvance.permissions.file=" + policy.toAbsolutePath());
        }
        if (disableSandbox) {
            // Sandbox is default-on and headless has no interactive approval,
            // so brain-driven client_exec_run/client_file_* on a fresh test
            // workdir (no permissions.yaml) would all deny. Most E2E runs are
            // controlled with no untrusted input — disable the gate. Tests that
            // exercise the gate itself use startSandboxed() to keep it on.
            argv.add("--no-sandbox");
        }
        argv.add("--config");
        argv.add(appYaml.toAbsolutePath().toString());
        ProcessBuilder pb = new ProcessBuilder(argv)
                .directory(wd.toFile())
                .redirectErrorStream(true)
                .redirectOutput(
                        ProcessBuilder.Redirect.appendTo(wd.resolve("foot.log").toFile()));
        // Drop any inherited debug agent etc. — the subprocess starts with a
        // clean environment beyond PATH/HOME.
        Map<String, String> env = pb.environment();
        env.put("VANCE_AITEST", "1");
        Process p = pb.start();
        this.process = p;
        this.workdir = wd;
    }

    public boolean waitForHealth(Duration timeout) {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (process == null || !process.isAlive()) {
                throw new IllegalStateException("foot subprocess died before /debug/health responded");
            }
            try {
                HttpResponse<String> r = http.send(
                        HttpRequest.newBuilder(URI.create(DEBUG_BASE + "/debug/health"))
                                .timeout(Duration.ofSeconds(2))
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                if (r.statusCode() == 200) {
                    return true;
                }
            } catch (IOException | InterruptedException ignored) {
                // not ready yet
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }

    public Map<String, Object> state() throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create(DEBUG_BASE + "/debug/state"))
                        .timeout(Duration.ofSeconds(5))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IOException("/debug/state returned HTTP " + r.statusCode() + ": " + r.body());
        }
        return json.readValue(r.body(), Map.class);
    }

    public CommandResult command(String line) throws IOException, InterruptedException {
        Map<String, Object> parsed = postLine("/debug/command", line, Duration.ofSeconds(30), null);
        return new CommandResult(
                String.valueOf(parsed.getOrDefault("line", "")), Boolean.TRUE.equals(parsed.get("matched")));
    }

    /**
     * REPL replica — slash → command, anything else → chat. Same code path
     * a human keypress would take, exposed over HTTP for full remote
     * control.
     */
    public InputResult input(String line) throws IOException, InterruptedException {
        return input(line, DEFAULT_TURN_TIMEOUT);
    }

    /**
     * Like {@link #input(String)} but with an explicit timeout — for
     * prompts that trigger long-running orchestrator tools (script-
     * bound skills that spawn multiple sub-workers, etc.). The
     * default 150 s is enough for a single LLM turn; multi-step
     * orchestrators routinely exceed it.
     */
    public InputResult input(String line, Duration timeout) throws IOException, InterruptedException {
        Map<String, Object> parsed = postLine("/debug/input", line, timeout, null);
        return InputResult.from(parsed);
    }

    /**
     * Send {@code line} as chat content unconditionally — bypasses slash
     * routing. Targets {@code POST /debug/chat}.
     */
    public InputResult chat(String line) throws IOException, InterruptedException {
        Map<String, Object> parsed = postLine("/debug/chat", line, DEFAULT_TURN_TIMEOUT, null);
        return InputResult.from(parsed);
    }

    /**
     * Chat send that answers at the persist-bound steer ack instead of
     * waiting for the engine turn — the interactive REPL's behaviour since
     * the active message queue ({@code planning/archive/active-message-queue.md} §2).
     * The message may sit in the process's pending queue until the engine
     * picks it up at its next loop boundary; assert on {@code engine_messages}
     * and the assistant reply rather than on this call's return.
     */
    public InputResult chatNoWait(String line) throws IOException, InterruptedException {
        Map<String, Object> parsed = postLine("/debug/chat", line, Duration.ofSeconds(30), null, false, false);
        return InputResult.from(parsed);
    }

    /**
     * Like {@link #chat(String)} but passes {@code timeoutMs} through to
     * foot's chat handler. The HTTP wait is timeout+15s slack so the
     * server has room to return a clean timeout payload before the
     * client gives up. Use this for benchmark suites driving slow local
     * models where the bundled 120s default is too short.
     */
    public InputResult chat(String line, Duration timeout) throws IOException, InterruptedException {
        return chat(line, timeout, false);
    }

    /**
     * Voice-aware variant of {@link #chat(String, Duration)} — sets the
     * {@code voiceMode} field on the outbound {@code /debug/chat}
     * payload. The foot forwards it onto the {@code ProcessSteerRequest}
     * so the brain renders the engine prompt with the voice-block
     * active. Used by {@code VoiceStyleBenchmark} to assert TTS-friendly
     * output without running an actual TTS pipeline. See
     * {@code specification/public/voice-mode.md}.
     */
    public InputResult chat(String line, Duration timeout, boolean voiceMode) throws IOException, InterruptedException {
        Duration httpWait = timeout.plus(Duration.ofSeconds(15));
        Map<String, Object> parsed = postLine("/debug/chat", line, httpWait, timeout.toMillis(), voiceMode, true);
        return InputResult.from(parsed);
    }

    private Map<String, Object> postLine(String path, String line, Duration httpTimeout, @Nullable Long timeoutMs)
            throws IOException, InterruptedException {
        return postLine(path, line, httpTimeout, timeoutMs, false, true);
    }

    private Map<String, Object> postLine(
            String path,
            String line,
            Duration httpTimeout,
            @Nullable Long timeoutMs,
            boolean voiceMode,
            boolean waitForTurn)
            throws IOException, InterruptedException {
        Map<String, Object> bodyMap = new java.util.LinkedHashMap<>();
        bodyMap.put("line", line);
        if (timeoutMs != null) {
            bodyMap.put("timeoutMs", timeoutMs);
        }
        if (voiceMode) {
            bodyMap.put("voiceMode", true);
        }
        if (!waitForTurn) {
            bodyMap.put("waitForTurn", false);
        }
        String body = json.writeValueAsString(bodyMap);
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create(DEBUG_BASE + path))
                        .timeout(httpTimeout)
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .header("Content-Type", "application/json")
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IOException(path + " returned HTTP " + r.statusCode() + ": " + r.body());
        }
        return json.readValue(r.body(), Map.class);
    }

    public List<String> tailOutput(int limit) throws IOException, InterruptedException {
        HttpResponse<String> r = http.send(
                HttpRequest.newBuilder(URI.create(DEBUG_BASE + "/debug/output?limit=" + limit))
                        .timeout(Duration.ofSeconds(5))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        if (r.statusCode() != 200) {
            throw new IOException("/debug/output returned HTTP " + r.statusCode() + ": " + r.body());
        }
        List<Map<String, Object>> lines = json.readValue(r.body(), List.class);
        return lines.stream()
                .map(m -> String.valueOf(m.getOrDefault("text", "")))
                .toList();
    }

    public synchronized void stop() {
        Process p = process;
        if (p == null) {
            return;
        }
        if (p.isAlive()) {
            p.destroy();
            try {
                if (!p.waitFor(10, java.util.concurrent.TimeUnit.SECONDS)) {
                    p.destroyForcibly();
                    p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                p.destroyForcibly();
            }
        }
        process = null;
    }

    public Path workdir() {
        Path wd = workdir;
        if (wd == null) {
            throw new IllegalStateException("FootProcess not started");
        }
        return wd;
    }

    private static Path resolveFootJar() {
        String configured = System.getProperty("vance.foot.jar");
        if (configured == null || configured.isBlank()) {
            throw new IllegalStateException(
                    "System property 'vance.foot.jar' is not set — surefire should pass it from the pom.");
        }
        Path jar = Path.of(configured);
        if (!Files.isRegularFile(jar)) {
            throw new IllegalStateException(
                    "vance-foot jar not found at " + jar + " — run `mvn -pl vance-foot package` first.");
        }
        return jar;
    }

    private static Path resolveWorkdir() {
        String configured = System.getProperty("vance.aitest.workdir");
        if (configured == null || configured.isBlank()) {
            return Path.of("target", "ai-test").toAbsolutePath();
        }
        return Path.of(configured).toAbsolutePath();
    }

    private static String javaBinary() {
        String home = System.getProperty("java.home");
        if (home == null || home.isBlank()) {
            return "java";
        }
        Path bin = Path.of(home, "bin", "java");
        return Files.isExecutable(bin) ? bin.toString() : "java";
    }

    private void copyFromClasspath(String resourceName, Path destination) throws IOException {
        try (var in = FootProcess.class.getClassLoader().getResourceAsStream(resourceName)) {
            if (in == null) {
                throw new IOException("Test resource not found on classpath: " + resourceName);
            }
            Files.copy(in, destination, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private void clearLog(Path logFile) throws IOException {
        // The harness writes one fixed log file per process — truncate at the
        // start of every run so it always reflects the current attempt.
        if (Files.exists(logFile)) {
            Files.delete(logFile);
        }
    }

    public record CommandResult(String line, boolean matched) {}

    /** Result of a {@code /debug/input} or {@code /debug/chat} call. */
    public record InputResult(
            String kind, String line, boolean ok, @Nullable String error) {
        static InputResult from(Map<String, Object> body) {
            Object errObj = body.get("error");
            return new InputResult(
                    String.valueOf(body.getOrDefault("kind", "")),
                    String.valueOf(body.getOrDefault("line", "")),
                    Boolean.TRUE.equals(body.get("ok")),
                    errObj == null ? null : errObj.toString());
        }
    }
}
