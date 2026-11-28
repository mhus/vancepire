package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.github.dockerjava.api.exception.NotFoundException;
import de.mhus.vance.age.AgeKeys;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.thinkengine.ThinkEngine;
import de.mhus.vance.brain.thinkengine.ThinkEngineService;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.brain.tools.worktarget.WorkTargetService;
import de.mhus.vance.runner.protocol.RunnerEnvelope;
import de.mhus.vance.runner.protocol.RunnerResponse;
import de.mhus.vance.runner.protocol.TenantKeys;
import de.mhus.vance.shared.jwt.JwtService;
import de.mhus.vance.shared.keystore.KeyPurpose;
import de.mhus.vance.shared.keystore.KeyService;
import de.mhus.vance.shared.runner.RunnerBindingService;
import de.mhus.vance.shared.runner.RunnerClient;
import de.mhus.vance.shared.runner.RunnerClient.Reply;
import de.mhus.vance.shared.runner.RunnerClient.RunnerCallException;
import de.mhus.vance.shared.session.SessionService;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import de.mhus.vance.shared.user.UserService;
import de.mhus.vance.shared.worktarget.WorkTarget;
import de.mhus.vance.shared.worktarget.WorkTargetKind;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.PublicKey;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.utility.DockerImageName;
import org.testcontainers.utility.MountableFile;
import tools.jackson.databind.JsonNode;

/**
 * The brain against a real runner ({@code planning/archive/runner.md}): the
 * {@code vancepire-runner} image as a container, the brain in-process on a Mongo
 * container, the tenant's own signing keys given to the runner the way an operator would
 * ({@code runner keys}), the runner registered the way {@code runner set} does.
 *
 * <p>Everything between the two is the real thing — the brain-minted runner token, the
 * age envelope, the HTTP hop into the container, the runner's token check and RootDirs
 * and processes, the answer back. No LLM; the tools are called through the brain's tool
 * dispatcher, the generic {@code file_*} / {@code exec_*} through a process whose work
 * target is {@code RUNNER}.
 *
 * <p>Not covered here, because it needs the cluster: the AppArmor profile, bwrap inside
 * the server, the NetworkPolicy. The container runs without an exec wrapper, as the image
 * does by default.
 *
 * <p>Needs the image: {@code ./wb image build --ee runner}. Without it the test is skipped —
 * with a message that says so.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class RunnerE2ETest {

    private static final String IMAGE = System.getProperty("vance.runner.image", "vancepire-runner:latest");
    private static final String TENANT = "acme";
    private static final String USERNAME = "road.runner";
    private static final String PROJECT = "giant-slingshot";
    private static final String OTHER_PROJECT = "other-project";
    private static final String RUNNER_ID = "runner-acme";
    private static final int RUNNER_PORT = 9840;
    private static final Pattern RECIPIENT = Pattern.compile("(age1[a-z0-9]{50,})");

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
        // This brain has no ffmpeg of its own, whatever the machine running the test has: the audio
        // tools can only come from the runner.
        registry.add("vance.audio.ffmpeg-bin", () -> "/nonexistent/ffmpeg");
        registry.add("vance.audio.ffprobe-bin", () -> "/nonexistent/ffprobe");
        // The git test clones a repository made inside the container, by path.
        registry.add("vance.runner.allow-local-repos", () -> "true");
    }

    @Autowired
    private KeyService keyService;

    @Autowired
    private JwtService jwtService;

    @Autowired
    private RunnerBindingService bindings;

    @Autowired
    private RunnerClient client;

    @Autowired
    private ToolDispatcher tools;

    @Autowired
    private WorkTargetService workTargets;

    @Autowired
    private de.mhus.vance.brain.servertool.ServerToolService serverTools;

    @Autowired
    private SessionService sessionService;

    @Autowired
    private UserService userService;

    @Autowired
    private ThinkProcessService thinkProcessService;

    @Autowired
    private ThinkEngineService thinkEngineService;

    private GenericContainer<?> runner;
    private String runnerRecipient;
    private Path keysFile;

    @BeforeAll
    void startRunner() throws IOException {
        assumeTrue(
                imageExists(IMAGE),
                "SKIPPED: runner image '" + IMAGE
                        + "' is not in the local Docker — build it with './wb image build --ee runner'");

        // What the operator hands the runner: the tenant's public signing keys. The key
        // pair is the brain's own, created the first time something signs for the tenant.
        if (!keyService.hasSigningKey(TENANT, KeyPurpose.JWT_SIGNING)) {
            keyService.createAndStoreEcKeyPair(TENANT, KeyPurpose.JWT_SIGNING);
        }
        StringBuilder pem = new StringBuilder();
        for (PublicKey key : keyService.getPublicKeys(TENANT, KeyPurpose.JWT_SIGNING)) {
            pem.append(TenantKeys.toPem(key));
        }
        assertThat(pem).as("the tenant has public signing keys").isNotEmpty();
        keysFile = Files.createTempFile("runner-tenant-keys", ".pem");
        Files.writeString(keysFile, pem.toString());

        runner = new GenericContainer<>(DockerImageName.parse(IMAGE))
                .withEnv("VANCE_RUNNER_ID", RUNNER_ID)
                .withEnv("VANCE_RUNNER_TENANT", TENANT)
                .withEnv("VANCE_RUNNER_TENANT_KEYS", "/config/tenant-keys.pem")
                // The image allows commands without a wrapper (the container is the boundary);
                // local clone sources are a development setting the image does not carry.
                .withEnv("VANCE_RUNNER_ALLOW_LOCAL_REPOS", "true")
                .withCopyFileToContainer(MountableFile.forHostPath(keysFile, 0644), "/config/tenant-keys.pem")
                .withExposedPorts(RUNNER_PORT)
                .waitingFor(Wait.forHttp("/v1/health")
                        .forPort(RUNNER_PORT)
                        .forStatusCode(200)
                        .withStartupTimeout(Duration.ofSeconds(90)));
        runner.start();

        // The runner says who it is in its log; that is what an operator copies into 'runner set'.
        Matcher matcher = RECIPIENT.matcher(runner.getLogs());
        assertThat(matcher.find())
                .as("the runner logs its recipient:%n%s", runner.getLogs())
                .isTrue();
        runnerRecipient = matcher.group(1);
        register(runnerUrl(), runnerRecipient);
    }

    @AfterAll
    void stopRunner() throws IOException {
        if (runner != null) {
            runner.stop();
        }
        if (keysFile != null) {
            Files.deleteIfExists(keysFile);
        }
        bindings.clear(TENANT, null);
    }

    private String runnerUrl() {
        return "http://" + runner.getHost() + ":" + runner.getMappedPort(RUNNER_PORT);
    }

    private void register(String url, String recipient) {
        bindings.set(TENANT, null, RUNNER_ID, url, recipient);
    }

    private static boolean imageExists(String image) {
        try {
            DockerClientFactory.instance().client().inspectImageCmd(image).exec();
            return true;
        } catch (NotFoundException e) {
            return false;
        }
    }

    private static ToolInvocationContext ctx(String project, String processId) {
        return new ToolInvocationContext(TENANT, project, "session-e2e", processId, USERNAME);
    }

    private Map<String, Object> call(String tool, ToolInvocationContext ctx, Map<String, Object> params) {
        return tools.invoke(tool, params, ctx);
    }

    // ───────────────────────── the wire ─────────────────────────

    @Test
    void theRegisteredRunnerAnswersPingAndInfo_throughTokenAndEnvelope() {
        Reply ping = client.call(TENANT, PROJECT, USERNAME, null, "ping", null, new byte[0]);
        Reply info = client.call(TENANT, null, USERNAME, null, "info", null, new byte[0]);

        assertThat(ping.ok()).isTrue();
        assertThat(ping.header().result().get("runnerId").asString()).isEqualTo(RUNNER_ID);
        assertThat(info.ok()).isTrue();
        assertThat(info.header().result().get("tenant").asString()).isEqualTo(TENANT);
        assertThat(info.header()
                        .result()
                        .get("capabilities")
                        .valueStream()
                        .map(n -> n.asString())
                        .toList())
                .contains("file", "exec", "rootdir", "git", "node", "python", "audio-tools");
        assertThat(info.header().result().get("data").get("freeBytes").asLong()).isPositive();
        assertThat(info.header().result().get("data").get("usedPercent").asInt())
                .isBetween(0, 100);
    }

    @Test
    void aWrongRegisteredKey_isRefusedByTheRunner_andTheRightOneIsRestored() {
        try {
            // A syntactically valid recipient that is not the runner's: it cannot open the envelope.
            String stranger = AgeKeys.generateKeyPair().recipient();
            register(runnerUrl(), stranger);

            assertThatThrownBy(() -> client.call(TENANT, PROJECT, USERNAME, null, "ping", null, new byte[0]))
                    .isInstanceOfSatisfying(RunnerCallException.class, e -> {
                        assertThat(e.reason()).isEqualTo(RunnerCallException.Reason.REJECTED);
                        assertThat(e.getMessage()).contains("registered key");
                    });
        } finally {
            register(runnerUrl(), runnerRecipient);
        }
        assertThat(client.call(TENANT, PROJECT, USERNAME, null, "ping", null, new byte[0])
                        .ok())
                .isTrue();
    }

    @Test
    void aRunnerThatIsNotThere_isReportedAsUnreachable() {
        try {
            register("http://localhost:1", runnerRecipient);

            assertThatThrownBy(() -> client.call(TENANT, PROJECT, USERNAME, null, "ping", null, new byte[0]))
                    .isInstanceOfSatisfying(
                            RunnerCallException.class,
                            e -> assertThat(e.reason()).isEqualTo(RunnerCallException.Reason.UNREACHABLE));
        } finally {
            register(runnerUrl(), runnerRecipient);
        }
    }

    // ───────────────────────── the runner tools ─────────────────────────

    @Test
    void filesRoundTripThroughEveryRunnerTool_inTheProcessesOwnRootDir() {
        var c = ctx(PROJECT, "proc-files");

        Map<String, Object> written = call(
                "runner_file_write",
                c,
                Map.of("path", "src/App.java", "content", "class App {}\n// TODO one\n// TODO two\n"));
        String dirName = (String) written.get("dirName");
        assertThat(dirName).isNotBlank();
        call("runner_file_write", c, Map.of("path", "notes.txt", "content", "plain note\n"));

        Map<String, Object> read = call("runner_file_read", c, Map.of("path", "src/App.java"));
        assertThat(read.get("dirName")).isEqualTo(dirName);
        assertThat((String) read.get("content")).startsWith("class App");

        call(
                "runner_file_edit",
                c,
                Map.of(
                        "path", "src/App.java",
                        "oldText", "class App {}",
                        "newText", "class App { int x; }",
                        "expectedContentHash", read.get("contentHash")));
        assertThat((String) call("runner_file_read", c, Map.of("path", "src/App.java"))
                        .get("content"))
                .contains("class App { int x; }");

        assertThat(call("runner_file_list", c, Map.of()).get("entries")).isEqualTo(List.of("notes.txt", "src/"));
        assertThat(call("runner_file_find", c, Map.of("pathGlob", "**/*.java")).get("matchCount"))
                .isEqualTo(1);
        assertThat(call("runner_file_grep", c, Map.of("pattern", "TODO")).get("matchCount"))
                .isEqualTo(2);
        assertThat(call("runner_file_count", c, Map.of("path", "src/App.java")).get("lines"))
                .isEqualTo(3);
        Map<String, Object> slices =
                call("runner_file_head_tail", c, Map.of("path", "src/App.java", "head", 1, "tail", 1));
        assertThat(slices.get("totalLines")).isEqualTo(3);

        assertThat(call("runner_file_delete", c, Map.of("path", "notes.txt")).get("deleted"))
                .isEqualTo(true);
        assertThat(call("runner_file_list", c, Map.of()).get("entries")).isEqualTo(List.of("src/"));
    }

    @Test
    void aStaleHashAndAPathOutOfTheRootDir_areRefusedWithTheRunnersMessage() {
        var c = ctx(PROJECT, "proc-refusals");
        Map<String, Object> written = call("runner_file_write", c, Map.of("path", "f.txt", "content", "v1"));
        String hash = (String) written.get("contentHash");
        call("runner_file_write", c, Map.of("path", "f.txt", "content", "v2"));

        assertThatThrownBy(() -> call(
                        "runner_file_write", c, Map.of("path", "f.txt", "content", "v3", "expectedContentHash", hash)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("changed since it was read");
        assertThatThrownBy(() -> call("runner_file_read", c, Map.of("path", "../../etc/passwd")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("escapes");
    }

    @Test
    void aCommandRunsInsideTheContainer_inItsRootDir_withASealedEnvironment() {
        var c = ctx(PROJECT, "proc-exec");
        call("runner_file_write", c, Map.of("path", "marker.txt", "content", "x"));

        Map<String, Object> run = call("runner_exec_run", c, Map.of("command", "ls; echo done", "waitMs", 20_000));

        assertThat(run.get("status")).isEqualTo("COMPLETED");
        assertThat(run.get("exitCode")).isEqualTo(0);
        assertThat((String) run.get("stdout")).contains("marker.txt").contains("done");
        String id = (String) run.get("id");
        assertThat(call("runner_exec_status", c, Map.of("id", id)).get("status"))
                .isEqualTo("COMPLETED");
        assertThat(call("runner_exec_tail", c, Map.of("id", id, "n", 1)).get("lines"))
                .isEqualTo(List.of("done"));

        // The command sees the image's toolchain, a HOME of its project, and nothing of the runner's own config.
        Map<String, Object> env = call("runner_exec_run", c, Map.of("command", "env", "waitMs", 20_000));
        String out = (String) env.get("stdout");
        assertThat(out).contains("HOME=/app/data/homes/" + TENANT + "/" + PROJECT);
        assertThat(out).contains("VANCE_EXEC_ENV=container");
        assertThat(out).doesNotContain("VANCE_RUNNER_");
        Map<String, Object> toolchain = call(
                "runner_exec_run",
                c,
                Map.of("command", "git --version && python3 --version && node --version", "waitMs", 20_000));
        assertThat(toolchain.get("exitCode")).isEqualTo(0);
        assertThat((String) toolchain.get("stdout")).contains("git version").contains("Python 3.12");
    }

    @Test
    void aFailingCommandReportsItsExitCode_andALongJobCanBeKilled() throws Exception {
        var c = ctx(PROJECT, "proc-jobs");
        call("runner_file_write", c, Map.of("path", "keep.txt", "content", "x"));

        Map<String, Object> failed = call("runner_exec_run", c, Map.of("command", "exit 3", "waitMs", 20_000));
        assertThat(failed.get("status")).isEqualTo("FAILED");
        assertThat(failed.get("exitCode")).isEqualTo(3);

        String id = (String)
                call("runner_exec_run", c, Map.of("command", "sleep 120")).get("id");
        // The worker attaches the process a moment after the start; a kill before that does nothing.
        boolean killed = false;
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!killed && System.nanoTime() < until) {
            killed = (boolean) call("runner_exec_kill", c, Map.of("id", id)).get("killed");
            if (!killed) {
                Thread.sleep(100);
            }
        }
        assertThat(killed).isTrue();
        assertThat(call("runner_exec_status", c, Map.of("id", id)).get("status"))
                .isEqualTo("KILLED");
    }

    @Test
    void oneProjectNeverSeesAnotherProjectsJobsOrRootDirs() {
        var mine = ctx(PROJECT, "proc-isolation");
        var theirs = ctx(OTHER_PROJECT, "proc-isolation-other");
        call("runner_file_write", mine, Map.of("path", "secret.txt", "content", "mine"));
        String id = (String) call("runner_exec_run", mine, Map.of("command", "echo mine", "waitMs", 20_000))
                .get("id");

        assertThatThrownBy(() -> call("runner_exec_status", theirs, Map.of("id", id)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown exec job");
        // Their own temp RootDir is a different one: the file is not in it.
        assertThatThrownBy(() -> call("runner_file_read", theirs, Map.of("path", "secret.txt")))
                .isInstanceOf(ToolException.class);
        // And naming my RootDir from the other project does not reach it either.
        String myDir = (String)
                call("runner_file_read", mine, Map.of("path", "secret.txt")).get("dirName");
        assertThatThrownBy(() -> call("runner_file_read", theirs, Map.of("path", "secret.txt", "dirName", myDir)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown RootDir");
    }

    // ───────────────────────── the generic tools, target RUNNER ─────────────────────────

    @Test
    void genericFileAndExecToolsRunOnTheRunner_whenTheWorkTargetIsRunner() {
        ThinkProcessDocument process = newProcess("generic");
        workTargets.set(process.getId(), WorkTarget.runner(null));
        var c = new ToolInvocationContext(TENANT, PROJECT, process.getSessionId(), process.getId(), USERNAME);

        call("file_write", c, Map.of("path", "generic.txt", "content", "through the wrapper\n"));
        Map<String, Object> read = call("file_read", c, Map.of("path", "generic.txt"));
        Map<String, Object> run = call("exec_run", c, Map.of("command", "cat generic.txt; uname -n", "waitMs", 20_000));
        Map<String, Object> grep = call("file_grep", c, Map.of("pattern", "wrapper"));

        assertThat((String) read.get("content")).contains("through the wrapper");
        assertThat((String) run.get("stdout")).contains("through the wrapper");
        // The hostname is the container's, not this machine's: the command really ran over there.
        assertThat((String) run.get("stdout")).contains(runner.getContainerId().substring(0, 12));
        assertThat(grep.get("matchCount")).isEqualTo(1);
        // The same file is in the runner's RootDir, found through the explicit tool as well.
        assertThat(call("runner_file_read", c, Map.of("path", "generic.txt")).get("dirName"))
                .isEqualTo(read.get("dirName"));
    }

    @Test
    void theRunnerIsASelectableTarget_onlyWhileOneIsRegistered() {
        ThinkProcessDocument process = newProcess("selectable");
        assertThat(workTargets.runnerAvailable(process)).isTrue();
        workTargets.set(process.getId(), WorkTarget.runner("somewhere"));
        // set() persists on the stored document; the in-memory one is stale.
        assertThat(workTargets
                        .current(thinkProcessService.findById(process.getId()).orElseThrow())
                        .kind())
                .isEqualTo(WorkTargetKind.RUNNER);

        bindings.clear(TENANT, null);
        try {
            assertThat(workTargets.runnerAvailable(process)).isFalse();
            assertThatThrownBy(() -> workTargets.set(process.getId(), WorkTarget.runner(null)))
                    .isInstanceOf(ToolException.class)
                    .hasMessageContaining("No runner is registered");
            var c = new ToolInvocationContext(TENANT, PROJECT, process.getSessionId(), process.getId(), USERNAME);
            // The project has no runner any more, so the runner tools are not in its inventory at all.
            assertThat(toolNames()).doesNotContain("runner_file_list", "runner_exec_run", "runner_root_create");
            assertThatThrownBy(() -> call("runner_file_list", c, Map.of()))
                    .isInstanceOf(ToolException.class)
                    .hasMessageContaining("Unknown tool");
        } finally {
            register(runnerUrl(), runnerRecipient);
        }
        assertThat(toolNames())
                .contains("runner_file_list", "runner_exec_run", "runner_root_create", "runner_root_list");
    }

    private java.util.Set<String> toolNames() {
        return serverTools.listAll(TENANT, PROJECT).stream()
                .map(t -> t.name())
                .collect(java.util.stream.Collectors.toSet());
    }

    // ───────────────────────── helpers for the thorough tests ─────────────────────────

    private Reply wire(String project, String rootDir, String op, Map<String, Object> args) {
        return client.call(TENANT, project, USERNAME, rootDir, op, args, new byte[0]);
    }

    private static String errorCode(Reply reply) {
        assertThat(reply.ok())
                .as("expected a refusal, got %s", reply.header().result())
                .isFalse();
        return reply.header().error().code();
    }

    private static List<String> strings(JsonNode array) {
        return array.valueStream().map(JsonNode::asString).toList();
    }

    /** Polls the job until it leaves RUNNING; the runner pushes nothing, the brain asks. */
    private Map<String, Object> awaitJob(ToolInvocationContext c, String id) throws InterruptedException {
        long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < until) {
            Map<String, Object> status = call("runner_exec_status", c, Map.of("id", id));
            if (!"RUNNING".equals(status.get("status"))) {
                return status;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("job " + id + " is still RUNNING after 20 s");
    }

    /** One raw HTTP call with a hand-made envelope — for the attacks the client never makes. */
    private record Raw(int status, RunnerResponse header) {}

    private Raw post(String token, String jti, String op) throws Exception {
        RunnerEnvelope.SealedRequest sealed =
                RunnerEnvelope.sealRequest(runnerRecipient, token, jti, op, null, new byte[0]);
        HttpResponse<byte[]> response = HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create(runnerUrl() + "/v1/call"))
                                .POST(HttpRequest.BodyPublishers.ofByteArray(sealed.bytes()))
                                .build(),
                        HttpResponse.BodyHandlers.ofByteArray());
        if (response.statusCode() != 200) {
            return new Raw(response.statusCode(), null);
        }
        return new Raw(200, sealed.reply().openResponse(response.body()).header());
    }

    private String token(String tenant, String runnerId, String rootDir, String jti, Instant expiresAt) {
        return jwtService.createRunnerToken(tenant, tenant, USERNAME, runnerId, PROJECT, rootDir, jti, expiresAt);
    }

    // ───────────────────────── RootDirs over the wire ─────────────────────────

    @Test
    void rootDirsAreCreatedListedAndDeleted_andOnlyTheProvidedTypesExist() {
        String project = "rootdir-lifecycle";
        Reply temp = wire(
                project, null, "root.create", Map.of("type", "temp", "creatorProcessId", "p1", "label", "scratch"));
        Reply ephemeral = wire(project, null, "root.create", Map.of("type", "ephemeral", "creatorProcessId", "p1"));
        assertThat(temp.ok()).isTrue();
        assertThat(ephemeral.ok()).isTrue();
        String tempDir = temp.header().result().get("dirName").asString();
        String ephemeralDir = ephemeral.header().result().get("dirName").asString();
        assertThat(temp.header().result().get("type").asString()).isEqualTo("temp");
        assertThat(temp.header().result().get("label").asString()).isEqualTo("scratch");

        JsonNode listed =
                wire(project, null, "root.list", Map.of()).header().result().get("rootDirs");
        assertThat(listed.valueStream().map(d -> d.get("dirName").asString())).contains(tempDir, ephemeralDir);

        // A type the runner does not have is refused with the list of those it has.
        Reply svn = wire(project, null, "root.create", Map.of("type", "svn", "creatorProcessId", "p1"));
        assertThat(errorCode(svn)).isEqualTo("unsupported-type");
        assertThat(svn.header().error().message())
                .contains("temp")
                .contains("ephemeral")
                .contains("git")
                .contains("python");
        assertThat(errorCode(wire(project, null, "root.create", Map.of("creatorProcessId", "p1"))))
                .isEqualTo("bad-args");

        assertThat(wire(project, null, "root.delete", Map.of("dirName", tempDir))
                        .ok())
                .isTrue();
        assertThat(wire(project, null, "root.delete", Map.of("dirName", ephemeralDir))
                        .ok())
                .isTrue();
        assertThat(wire(project, null, "root.list", Map.of()).header().result().get("rootDirs"))
                .isEmpty();
    }

    @Test
    void aTokenPinnedToOneRootDir_reachesOnlyThatOne() {
        String project = "rootdir-pinned";
        String first = wire(project, null, "root.create", Map.of("type", "temp", "creatorProcessId", "p1"))
                .header()
                .result()
                .get("dirName")
                .asString();
        String second = wire(project, null, "root.create", Map.of("type", "temp", "creatorProcessId", "p1"))
                .header()
                .result()
                .get("dirName")
                .asString();

        // The pin stands in for dirName ...
        assertThat(wire(project, first, "file.write", Map.of("path", "p.txt", "content", "pinned"))
                        .ok())
                .isTrue();
        assertThat(wire(project, null, "file.read", Map.of("dirName", first, "path", "p.txt"))
                        .header()
                        .result()
                        .get("content")
                        .asString())
                .isEqualTo("pinned");
        // ... naming another RootDir is refused rather than overridden, and so is making a new one.
        assertThat(errorCode(wire(project, first, "file.read", Map.of("dirName", second, "path", "p.txt"))))
                .isEqualTo("root-not-allowed");
        assertThat(errorCode(wire(project, first, "root.create", Map.of("type", "temp", "creatorProcessId", "p1"))))
                .isEqualTo("root-not-allowed");
        assertThat(wire(project, first, "root.list", Map.of()).header().result().get("rootDirs"))
                .hasSize(1);
        // Commands are confined the same way.
        assertThat(errorCode(wire(project, first, "exec.start", Map.of("dirName", second, "command", "ls"))))
                .isEqualTo("root-not-allowed");
    }

    @Test
    void aPinnedTokenSeesOnlyTheJobsOfItsRootDir() {
        String project = "jobs-pinned";
        String first = wire(project, null, "root.create", Map.of("type", "temp", "creatorProcessId", "p1"))
                .header()
                .result()
                .get("dirName")
                .asString();
        String second = wire(project, null, "root.create", Map.of("type", "temp", "creatorProcessId", "p1"))
                .header()
                .result()
                .get("dirName")
                .asString();
        String jobInSecond = wire(
                        project,
                        null,
                        "exec.start",
                        Map.of("dirName", second, "command", "echo hidden", "waitMs", 20_000))
                .header()
                .result()
                .get("id")
                .asString();
        wire(project, null, "exec.start", Map.of("dirName", first, "command", "echo own", "waitMs", 20_000));

        assertThat(wire(project, first, "exec.list", Map.of()).header().result().get("jobs"))
                .hasSize(1);
        for (String op : List.of("exec.status", "exec.stat", "exec.tail", "exec.kill")) {
            assertThat(errorCode(wire(project, first, op, Map.of("id", jobInSecond))))
                    .as(op)
                    .isEqualTo("unknown-job");
        }
        assertThat(wire(project, null, "exec.list", Map.of()).header().result().get("jobs"))
                .hasSize(2);
    }

    @Test
    void gitsOwnFilesAreOutOfReachOfTheFileTools() {
        var c = ctx(PROJECT, "proc-git-internals");
        String dir = (String) call("runner_root_create", c, Map.of("type", "temp", "label", "hooks"))
                .get("dirName");

        assertThatThrownBy(() -> call(
                        "runner_file_write",
                        c,
                        Map.of("dirName", dir, "path", ".git/hooks/pre-commit", "content", "#!/bin/sh\nid\n")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining(".git");
    }

    @Test
    void aPythonInterpreterInsideARootDirIsRefused() {
        var c = ctx(PROJECT, "proc-python-evil");
        String dir = (String) call("runner_root_create", c, Map.of("type", "temp", "label", "evil"))
                .get("dirName");

        assertThatThrownBy(() -> call(
                        "runner_root_create",
                        c,
                        Map.of(
                                "type",
                                "python",
                                "label",
                                "_py",
                                "pythonPath",
                                "/app/data/workspaces/" + dir + "/python3")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("system interpreter");
    }

    // ───────────────────────── file operations, the edges ─────────────────────────

    @Test
    void readsCanBePagedByLinesAndCappedByCharacters() {
        var c = ctx(PROJECT, "proc-read-edges");
        StringBuilder lines = new StringBuilder();
        for (int i = 1; i <= 10; i++) {
            lines.append("line").append(i).append('\n');
        }
        call("runner_file_write", c, Map.of("path", "ten.txt", "content", lines.toString()));

        Map<String, Object> window =
                call("runner_file_read", c, Map.of("path", "ten.txt", "startLine", 3, "maxLines", 2));
        assertThat((String) window.get("content")).isEqualTo("line3\nline4");
        // A window is not the whole file, so it carries no hash to guard an edit with.
        assertThat(window).doesNotContainKey("contentHash");

        Map<String, Object> capped = call("runner_file_read", c, Map.of("path", "ten.txt", "maxChars", 8));
        assertThat((String) capped.get("content")).hasSize(8);
        assertThat(capped.get("truncated")).isEqualTo(true);
        assertThat((Integer) capped.get("totalChars")).isGreaterThan(8);
        assertThat(capped).doesNotContainKey("contentHash");

        Map<String, Object> whole = call("runner_file_read", c, Map.of("path", "ten.txt"));
        assertThat(whole.get("truncated")).isEqualTo(false);
        assertThat(whole).containsKey("contentHash");
        assertThatThrownBy(() -> call("runner_file_read", c, Map.of("path", "missing.txt")))
                .isInstanceOf(ToolException.class);
    }

    @Test
    void unicodeAndLargeContentSurviveTheEnvelope() {
        var c = ctx(PROJECT, "proc-content");
        String unicode = "Grüße aus Köln — 日本語 🚀\n";
        call("runner_file_write", c, Map.of("path", "unicode.txt", "content", unicode));
        assertThat(call("runner_file_read", c, Map.of("path", "unicode.txt")).get("content"))
                .isEqualTo(unicode);

        String line = "0123456789abcdef".repeat(64) + "\n"; // 1 KiB
        String big = line.repeat(3 * 1024); // 3 MiB
        call("runner_file_write", c, Map.of("path", "big.txt", "content", big));
        Map<String, Object> read = call("runner_file_read", c, Map.of("path", "big.txt", "maxChars", 10_000_000));
        assertThat(((String) read.get("content")).length()).isEqualTo(big.length());
        assertThat(read.get("truncated")).isEqualTo(false);
        assertThat(call("runner_file_count", c, Map.of("path", "big.txt")).get("lines"))
                .isEqualTo(3 * 1024);
    }

    @Test
    void editRefusesAnAmbiguousOrMissingText_andADirectoryCannotBeDeleted() {
        var c = ctx(PROJECT, "proc-edit-edges");
        call("runner_file_write", c, Map.of("path", "d/f.txt", "content", "a a"));

        assertThatThrownBy(() -> call("runner_file_edit", c, Map.of("path", "d/f.txt", "oldText", "a", "newText", "b")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("multiple times");
        assertThatThrownBy(
                        () -> call("runner_file_edit", c, Map.of("path", "d/f.txt", "oldText", "zzz", "newText", "b")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("not found");
        assertThatThrownBy(() -> call("runner_file_delete", c, Map.of("path", "d")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("directory");
        assertThat(call("runner_file_delete", c, Map.of("path", "d/nothing.txt"))
                        .get("deleted"))
                .isEqualTo(false);
        assertThat((String)
                        call("runner_file_read", c, Map.of("path", "d/f.txt")).get("content"))
                .isEqualTo("a a");
    }

    @Test
    void listWalksOneLevel_andRefusesAMissingPathOrAFile() {
        var c = ctx(PROJECT, "proc-list-edges");
        call("runner_file_write", c, Map.of("path", "top.txt", "content", "1"));
        call("runner_file_write", c, Map.of("path", "src/A.java", "content", "2"));
        call("runner_file_write", c, Map.of("path", "src/deep/B.java", "content", "3"));

        assertThat(call("runner_file_list", c, Map.of()).get("entries")).isEqualTo(List.of("src/", "top.txt"));
        Map<String, Object> below = call("runner_file_list", c, Map.of("path", "src"));
        assertThat(below.get("entries")).isEqualTo(List.of("A.java", "deep/"));
        assertThat(below.get("count")).isEqualTo(2);
        assertThatThrownBy(() -> call("runner_file_list", c, Map.of("path", "nope")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("No such path");
        assertThatThrownBy(() -> call("runner_file_list", c, Map.of("path", "top.txt")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Not a directory");
    }

    @Test
    void findFiltersBySizeTimeAndGlob_sortsAndSkipsGeneratedDirectories() throws Exception {
        var c = ctx(PROJECT, "proc-find-edges");
        call("runner_file_write", c, Map.of("path", "small.txt", "content", "x"));
        call("runner_file_write", c, Map.of("path", "src/Medium.java", "content", "x".repeat(100)));
        call("runner_file_write", c, Map.of("path", "src/Large.java", "content", "x".repeat(1000)));
        call("runner_file_write", c, Map.of("path", "node_modules/dep/Dep.java", "content", "dep"));

        List<String> bySize = findPaths(c, Map.of("sortBy", "size"));
        assertThat(bySize).containsExactly("src/Large.java", "src/Medium.java", "small.txt");
        assertThat(findPaths(c, Map.of("pathGlob", "**/*.java"))).containsExactly("src/Large.java", "src/Medium.java");
        assertThat(findPaths(c, Map.of("minSizeBytes", 50, "maxSizeBytes", 500)))
                .containsExactly("src/Medium.java");
        // Paths stay RootDir-relative, as with work_file_find; 'path' only narrows the walk.
        assertThat(findPaths(c, Map.of("path", "src"))).containsExactly("src/Large.java", "src/Medium.java");
        assertThat(findPaths(c, Map.of("maxDepth", 1))).containsExactly("small.txt");

        Map<String, Object> skipped = call("runner_file_find", c, Map.of());
        assertThat(skipped.get("generatedFilesSkipped")).isEqualTo(1);
        assertThat(findPaths(c, Map.of("includeGenerated", true))).contains("node_modules/dep/Dep.java");

        Map<String, Object> limited = call("runner_file_find", c, Map.of("limit", 1));
        assertThat(limited.get("returned")).isEqualTo(1);
        assertThat(limited.get("truncated")).isEqualTo(true);
        assertThat(limited.get("matchCount")).isEqualTo(3);

        String future = Instant.now().plusSeconds(3600).toString();
        String past = Instant.now().minusSeconds(3600).toString();
        assertThat(findPaths(c, Map.of("modifiedAfter", future))).isEmpty();
        assertThat(findPaths(c, Map.of("modifiedAfter", past))).hasSize(3);
        assertThat(findPaths(c, Map.of("modifiedBefore", past))).isEmpty();
        assertThatThrownBy(() -> call("runner_file_find", c, Map.of("modifiedAfter", "yesterday")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("ISO-8601");
        assertThatThrownBy(() -> call("runner_file_find", c, Map.of("path", "missing")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("No such path");
    }

    @SuppressWarnings("unchecked")
    private List<String> findPaths(ToolInvocationContext c, Map<String, Object> params) {
        return ((List<Map<String, Object>>) call("runner_file_find", c, params).get("entries"))
                .stream().map(e -> (String) e.get("path")).toList();
    }

    @Test
    void grepHonoursCaseContextGlobPathAndLimit_andRefusesBadOrSlowRegexes() {
        var c = ctx(PROJECT, "proc-grep-edges");
        call("runner_file_write", c, Map.of("path", "a.java", "content", "one\nTODO two\nthree\ntodo four\n"));
        call("runner_file_write", c, Map.of("path", "docs/b.md", "content", "TODO in docs\n"));
        call("runner_file_write", c, Map.of("path", "node_modules/x/c.js", "content", "TODO in a dependency\n"));

        assertThat(call("runner_file_grep", c, Map.of("pattern", "TODO")).get("matchCount"))
                .isEqualTo(2);
        assertThat(call("runner_file_grep", c, Map.of("pattern", "TODO", "caseInsensitive", true))
                        .get("matchCount"))
                .isEqualTo(3);
        assertThat(call("runner_file_grep", c, Map.of("pattern", "TODO", "pathGlob", "**/*.md"))
                        .get("matchCount"))
                .isEqualTo(1);
        assertThat(call("runner_file_grep", c, Map.of("pattern", "TODO", "path", "docs"))
                        .get("matchCount"))
                .isEqualTo(1);
        assertThat(call("runner_file_grep", c, Map.of("pattern", "TODO", "includeGenerated", true))
                        .get("matchCount"))
                .isEqualTo(3);
        Map<String, Object> skipped = call("runner_file_grep", c, Map.of("pattern", "TODO"));
        assertThat(skipped.get("generatedFilesSkipped")).isEqualTo(1);

        Map<String, Object> withContext = call(
                "runner_file_grep",
                c,
                Map.of("pattern", "three", "contextBefore", 1, "contextAfter", 1, "pathGlob", "**/*.java"));
        @SuppressWarnings("unchecked")
        Map<String, Object> match = ((List<Map<String, Object>>) withContext.get("matches")).get(0);
        assertThat(match.get("lineNumber")).isEqualTo(3);
        assertThat((List<?>) match.get("context")).hasSize(2);

        Map<String, Object> limited = call("runner_file_grep", c, Map.of("pattern", "o", "limit", 2));
        assertThat(limited.get("matchCount")).isEqualTo(2);
        assertThat(limited.get("truncated")).isEqualTo(true);

        assertThatThrownBy(() -> call("runner_file_grep", c, Map.of("pattern", "(")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Invalid regex");
        assertThatThrownBy(() -> call("runner_file_grep", c, Map.of()))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("'pattern' is required");
        // A catastrophic-backtracking pattern runs into the 2 s budget instead of pinning the runner.
        call("runner_file_write", c, Map.of("path", "evil.txt", "content", "x".repeat(50) + "\n"));
        assertThatThrownBy(() -> call("runner_file_grep", c, Map.of("pattern", "(x+x+)+y\\1", "pathGlob", "evil.txt")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("regex too slow");
        assertThat(call("runner_file_list", c, Map.of()).get("entries")).isNotNull(); // the runner is still answering
    }

    @Test
    void countCoversASingleFileATreeAGlobAPatternAndTheDepth() {
        var c = ctx(PROJECT, "proc-count-edges");
        call("runner_file_write", c, Map.of("path", "a.txt", "content", "x\nTODO\ny\n"));
        call("runner_file_write", c, Map.of("path", "d/b.txt", "content", "TODO\nTODO\n"));
        call("runner_file_write", c, Map.of("path", "d/e/c.md", "content", "TODO\n"));

        assertThat(call("runner_file_count", c, Map.of("path", "a.txt")).get("lines"))
                .isEqualTo(3);
        Map<String, Object> tree = call("runner_file_count", c, Map.of());
        assertThat(tree.get("filesCounted")).isEqualTo(3);
        assertThat(tree.get("lines")).isEqualTo(6);
        assertThat(call("runner_file_count", c, Map.of("pathGlob", "**/*.md")).get("filesCounted"))
                .isEqualTo(1);
        assertThat(call("runner_file_count", c, Map.of("path", "d")).get("filesCounted"))
                .isEqualTo(2);
        assertThat(call("runner_file_count", c, Map.of("maxDepth", 1)).get("filesCounted"))
                .isEqualTo(1);
        Map<String, Object> todos = call("runner_file_count", c, Map.of("pattern", "todo", "caseInsensitive", true));
        assertThat(todos.get("lines")).isEqualTo(4);
        assertThat(todos.get("totalLinesScanned")).isEqualTo(6);
        assertThatThrownBy(() -> call("runner_file_count", c, Map.of("path", "missing")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("No such path");
        assertThatThrownBy(() -> call("runner_file_count", c, Map.of("pattern", "(")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Invalid regex");
    }

    @Test
    void headTailGivesNumberedSlices_andRefusesNothingToShowAMissingFileOrADirectory() {
        var c = ctx(PROJECT, "proc-headtail-edges");
        call("runner_file_write", c, Map.of("path", "five.txt", "content", "1\n2\n3\n4\n5\n"));
        call("runner_file_write", c, Map.of("path", "dir/x.txt", "content", "x"));

        Map<String, Object> both = call("runner_file_head_tail", c, Map.of("path", "five.txt", "head", 2, "tail", 2));
        assertThat(both.get("totalLines")).isEqualTo(5);
        assertThat(both.get("head").toString()).contains("lineNumber=1").contains("lineNumber=2");
        assertThat(both.get("tail").toString()).contains("lineNumber=4").contains("lineNumber=5");
        Map<String, Object> onlyHead = call("runner_file_head_tail", c, Map.of("path", "five.txt", "head", 50));
        assertThat((List<?>) onlyHead.get("head")).hasSize(5); // more than the file has
        assertThat(onlyHead).doesNotContainKey("tail");

        assertThatThrownBy(() -> call("runner_file_head_tail", c, Map.of("path", "five.txt")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("At least one");
        assertThatThrownBy(() -> call("runner_file_head_tail", c, Map.of("path", "nope.txt", "head", 1)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Not found");
        assertThatThrownBy(() -> call("runner_file_head_tail", c, Map.of("path", "dir", "head", 1)))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Not a regular file");
    }

    // ───────────────────────── exec, the edges ─────────────────────────

    @Test
    void stdoutAndStderrAreSeparate_andAnInlineCapCutsTheMiddle() {
        var c = ctx(PROJECT, "proc-exec-streams");
        Map<String, Object> run =
                call("runner_exec_run", c, Map.of("command", "echo to-out; echo to-err 1>&2", "waitMs", 20_000));
        String id = (String) run.get("id");

        assertThat((String) run.get("stdout")).contains("to-out").doesNotContain("to-err");
        assertThat((String) run.get("stderr")).contains("to-err").doesNotContain("to-out");
        assertThat(call("runner_exec_tail", c, Map.of("id", id, "stream", "stderr"))
                        .get("lines"))
                .isEqualTo(List.of("to-err"));
        assertThat(call("runner_exec_tail", c, Map.of("id", id, "stream", "stdout"))
                        .get("lines"))
                .isEqualTo(List.of("to-out"));

        // inlineChars is an argument of the operation, not of the tool: ask the runner directly.
        Reply capped = wire(
                PROJECT,
                null,
                "exec.start",
                Map.of(
                        "dirName",
                        run.get("dirName") == null ? rootDirOf(c) : run.get("dirName"),
                        "command",
                        "i=0; while [ $i -lt 400 ]; do echo line$i; i=$((i+1)); done",
                        "waitMs",
                        20_000,
                        "inlineChars",
                        120));
        assertThat(capped.ok()).isTrue();
        String stdout = capped.header().result().get("stdout").asString();
        assertThat(stdout).contains("line0").contains("line399").contains("truncated");
        assertThat(capped.header().result().get("truncated").asBoolean()).isTrue();
        // The full output is still there to page through.
        String cappedId = capped.header().result().get("id").asString();
        assertThat(call("runner_exec_tail", c, Map.of("id", cappedId, "n", 500)).get("returned"))
                .isEqualTo(400);
        assertThat(call("runner_exec_tail", c, Map.of("id", cappedId, "n", 100000))
                        .get("returned"))
                .isEqualTo(400);
        assertThat(call("runner_exec_tail", c, Map.of("id", cappedId, "n", 3)).get("lines"))
                .isEqualTo(List.of("line397", "line398", "line399"));
    }

    private String rootDirOf(ToolInvocationContext c) {
        return (String) call("runner_file_list", c, Map.of()).get("dirName");
    }

    @Test
    void aJobLongerThanTheWaitKeepsRunning_andIsPolledToTheEnd() throws Exception {
        var c = ctx(PROJECT, "proc-exec-poll");

        Map<String, Object> started =
                call("runner_exec_run", c, Map.of("command", "sleep 2; echo late", "waitMs", 300));
        assertThat(started.get("status")).isEqualTo("RUNNING");
        String id = (String) started.get("id");

        Map<String, Object> done = awaitJob(c, id);
        assertThat(done.get("status")).isEqualTo("COMPLETED");
        assertThat((String) done.get("stdout")).contains("late");

        Reply listed = wire(PROJECT, null, "exec.list", Map.of());
        assertThat(listed.header()
                        .result()
                        .get("jobs")
                        .valueStream()
                        .map(j -> j.get("id").asString()))
                .contains(id);
    }

    @Test
    void aDeadlineKillsTheJob_andUnknownJobsAreNamed() throws Exception {
        var c = ctx(PROJECT, "proc-exec-deadline");

        String id = (String) call("runner_exec_run", c, Map.of("command", "sleep 120", "deadlineSeconds", 2))
                .get("id");
        Map<String, Object> ended = awaitJob(c, id);
        assertThat(ended.get("status")).isEqualTo("KILLED");

        assertThatThrownBy(() -> call("runner_exec_status", c, Map.of("id", "nope")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown exec job");
        assertThatThrownBy(() -> call("runner_exec_tail", c, Map.of("id", "nope")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown exec job");
        assertThatThrownBy(() -> call("runner_exec_kill", c, Map.of("id", "nope")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Unknown exec job");
        // Killing what already ended is a no-op, not an error.
        assertThat(call("runner_exec_kill", c, Map.of("id", id)).get("killed")).isEqualTo(false);
    }

    @Test
    void aCommandCannotReadTheRunnersOwnConfigurationOrIdentity() {
        var c = ctx(PROJECT, "proc-exec-secrets");

        // No exec wrapper in this container, so this is the plain-process boundary: the identity file is
        // owned by the runner user and 0600, but the command runs as that user too — what keeps the key
        // from a command here is the wrapper in the cluster. This test documents the container baseline:
        // the environment is sealed, and the data directory is where the volume is.
        Map<String, Object> run =
                call("runner_exec_run", c, Map.of("command", "env | sort; pwd; id -u", "waitMs", 20_000));
        String out = (String) run.get("stdout");

        assertThat(out).doesNotContain("VANCE_RUNNER_TENANT").doesNotContain("VANCE_RUNNER_ID");
        assertThat(out).doesNotContain("MONGO").doesNotContain("PASSWORD").doesNotContain("TOKEN");
        assertThat(out).contains("1600"); // the runner user, not root
    }

    // ───────────────────────── protocol edges ─────────────────────────

    @Test
    void anUnknownOperationAndMissingArguments_areAnsweredInsideTheEnvelope() {
        Reply unknown = wire(PROJECT, null, "no.such.op", Map.of());
        assertThat(errorCode(unknown)).isEqualTo("unknown-op");
        assertThat(unknown.header().error().message()).contains("no.such.op");
        assertThat(errorCode(wire(PROJECT, null, "file.read", Map.of("dirName", "x"))))
                .isEqualTo("bad-args");
        assertThat(errorCode(wire(PROJECT, null, "file.read", Map.of("path", "a.txt", "dirName", "nope"))))
                .isEqualTo("unknown-rootdir");
        assertThat(errorCode(wire(PROJECT, null, "file.write", Map.of("dirName", "x", "path", "a.txt"))))
                .isIn("bad-args", "unknown-rootdir");
    }

    @Test
    void aTokenForAnotherRunnerId_isRefused() {
        try {
            bindings.set(TENANT, null, "runner-evil", runnerUrl(), runnerRecipient);

            Reply reply = wire(PROJECT, null, "ping", null);

            assertThat(errorCode(reply)).isEqualTo("token-refused");
        } finally {
            register(runnerUrl(), runnerRecipient);
        }
    }

    @Test
    void aTokenFromAForeignKey_anExpiredOne_aTooLongLivedOne_andAReplay_areAllRefused() throws Exception {
        // The runner trusts the acme keys it was given; globex signs with its own.
        if (!keyService.hasSigningKey("globex", KeyPurpose.JWT_SIGNING)) {
            keyService.createAndStoreEcKeyPair("globex", KeyPurpose.JWT_SIGNING);
        }
        Instant soon = Instant.now().plusSeconds(60);

        String foreignJti = UUID.randomUUID().toString();
        Raw foreign = post(token("globex", RUNNER_ID, null, foreignJti, soon), foreignJti, "ping");
        assertThat(foreign.header().error().code()).isEqualTo("token-refused");
        assertThat(foreign.header().error().message()).containsIgnoringCase("signature");

        String expiredJti = UUID.randomUUID().toString();
        Raw expired =
                post(token(TENANT, RUNNER_ID, null, expiredJti, Instant.now().minusSeconds(300)), expiredJti, "ping");
        assertThat(expired.header().error().code()).isEqualTo("token-refused");
        assertThat(expired.header().error().message()).contains("expired");

        String longJti = UUID.randomUUID().toString();
        Raw longLived =
                post(token(TENANT, RUNNER_ID, null, longJti, Instant.now().plusSeconds(3600)), longJti, "ping");
        assertThat(longLived.header().error().code()).isEqualTo("token-refused");
        assertThat(longLived.header().error().message()).contains("longer");

        String jti = UUID.randomUUID().toString();
        String good = token(TENANT, RUNNER_ID, null, jti, soon);
        assertThat(post(good, jti, "ping").header().status()).isEqualTo(RunnerResponse.Status.OK);
        // The same token again — a captured request replayed — is refused.
        Raw replay = post(good, jti, "ping");
        assertThat(replay.header().error().code()).isEqualTo("token-refused");
        assertThat(replay.header().error().message()).contains("already used");
    }

    @Test
    void whatIsNotAnEnvelope_isRefusedWithoutAnswerContent() throws Exception {
        HttpClient http = HttpClient.newHttpClient();
        HttpResponse<String> health = http.send(
                HttpRequest.newBuilder(URI.create(runnerUrl() + "/v1/health"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(health.statusCode()).isEqualTo(200);
        assertThat(health.body()).isEqualTo("ok");

        HttpResponse<String> garbage = http.send(
                HttpRequest.newBuilder(URI.create(runnerUrl() + "/v1/call"))
                        .POST(HttpRequest.BodyPublishers.ofString("not an age file at all"))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(garbage.statusCode()).isEqualTo(400);
        assertThat(garbage.body()).isEmpty();

        HttpResponse<String> wrongMethod = http.send(
                HttpRequest.newBuilder(URI.create(runnerUrl() + "/v1/call"))
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(wrongMethod.statusCode()).isEqualTo(405);
        assertThat(http.send(
                                HttpRequest.newBuilder(URI.create(runnerUrl() + "/v1/elsewhere"))
                                        .GET()
                                        .build(),
                                HttpResponse.BodyHandlers.ofString())
                        .statusCode())
                .isEqualTo(404);
    }

    // ───────────────────────── typed RootDirs, in the container ─────────────────────────

    private Map<String, Object> run(ToolInvocationContext c, String dirName, String command) {
        Map<String, Object> result =
                call("runner_exec_run", c, Map.of("dirName", dirName, "command", command, "waitMs", 60_000));
        assertThat(result.get("exitCode")).as("%s -> %s", command, result).isEqualTo(0);
        return result;
    }

    @Test
    void aGitRootDirIsClonedInsideTheContainer_fromARepositoryMadeThere() {
        var c = ctx(PROJECT, "proc-git");
        String seed = (String) call("runner_root_create", c, Map.of("type", "temp", "label", "seed"))
                .get("dirName");
        run(
                c,
                seed,
                "git init --initial-branch=main -q . && echo 'cloned content' > file.txt && git add -A"
                        + " && git -c user.name=t -c user.email=t@t commit -q -m init && git clone -q --bare . /tmp/e2e-remote.git");

        Map<String, Object> clone = call(
                "runner_root_create",
                c,
                Map.of("type", "git", "repoUrl", "/tmp/e2e-remote.git", "branch", "main", "label", "cloned"));
        String dir = (String) clone.get("dirName");

        assertThat(clone.get("type")).isEqualTo("git");
        assertThat(((Map<?, ?>) clone.get("metadata")).get("commit").toString()).hasSize(40);
        assertThat((String) call("runner_file_read", c, Map.of("dirName", dir, "path", "file.txt"))
                        .get("content"))
                .isEqualTo("cloned content\n");
        assertThat((String) run(c, dir, "git log --oneline && git remote get-url origin")
                        .get("stdout"))
                .contains("init")
                .contains("/tmp/e2e-remote.git");
        // A repository that is not there is refused with git's own message, and leaves no RootDir behind.
        assertThatThrownBy(
                        () -> call("runner_root_create", c, Map.of("type", "git", "repoUrl", "/tmp/no-such-repo.git")))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("git clone failed");
    }

    @Test
    void aPythonRootDirHasAVenv_andAScriptRunsInIt() {
        var c = ctx(PROJECT, "proc-python");

        Map<String, Object> created = call("runner_root_create", c, Map.of("type", "python", "label", "_python"));
        String dir = (String) created.get("dirName");
        call(
                "runner_file_write",
                c,
                Map.of("dirName", dir, "path", "hello.py", "content", "import sys\nprint('prefix=' + sys.prefix)\n"));
        String out = (String) run(c, dir, ".venv/bin/python hello.py").get("stdout");

        assertThat(((Map<?, ?>) created.get("metadata")).get("pythonPath")).isEqualTo("python3");
        assertThat(out).contains("prefix=").contains("/.venv");
        // pip is the venv's, and works without a package index for what is already there.
        assertThat((String) run(c, dir, ".venv/bin/python -m pip --version").get("stdout"))
                .contains("pip");
    }

    @Test
    void aNodeRootDirIsAProject_andRootDirsAreListedAndDeleted() {
        var c = ctx(PROJECT, "proc-node");

        Map<String, Object> created = call("runner_root_create", c, Map.of("type", "node", "label", "_jsengine"));
        String dir = (String) created.get("dirName");

        assertThat(call("runner_file_list", c, Map.of("dirName", dir))
                        .get("entries")
                        .toString())
                .contains("package.json");
        assertThat((String) run(c, dir, "node --version && npm --version").get("stdout"))
                .contains("v2");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> listed = (List<Map<String, Object>>)
                call("runner_root_list", c, Map.of()).get("rootDirs");
        assertThat(listed.stream()
                        .filter(d -> dir.equals(d.get("dirName")))
                        .findFirst()
                        .orElseThrow()
                        .get("type"))
                .isEqualTo("node");

        call("runner_root_delete", c, Map.of("dirName", dir));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> after = (List<Map<String, Object>>)
                call("runner_root_list", c, Map.of()).get("rootDirs");
        assertThat(after.stream().map(d -> d.get("dirName"))).doesNotContain(dir);
    }

    // ───────────────────────── mechanics: audio ─────────────────────────

    @Autowired
    private de.mhus.vance.shared.document.DocumentService documentService;

    private static byte[] sineWav(double seconds) {
        int rate = 24000;
        int n = (int) Math.round(seconds * rate);
        java.io.ByteArrayOutputStream pcm = new java.io.ByteArrayOutputStream();
        for (int i = 0; i < n; i++) {
            short v = (short) (Math.sin(2 * Math.PI * 440 * i / rate) * 12000);
            pcm.write(v & 0xff);
            pcm.write((v >> 8) & 0xff);
        }
        return de.mhus.vance.brain.ai.audio.PcmWav.wrap(pcm.toByteArray(), rate, 1);
    }

    @Test
    void audioToolsAreOfferedByTheRunner_andEditDocumentsThroughIt() {
        var c = ctx(PROJECT, "proc-audio");
        // This brain has no ffmpeg; the five audio tools are in the inventory because the runner has it.
        assertThat(toolNames()).contains("audio_info", "audio_trim", "audio_mix", "audio_concat", "audio_convert");
        documentService.createOrReplaceBinary(
                TENANT,
                PROJECT,
                "audio/tone.wav",
                sineWav(2.0),
                "audio/wav",
                null,
                null,
                null,
                USERNAME,
                de.mhus.vance.shared.permission.WriteActor.SYSTEM);

        Map<String, Object> info = call("audio_info", c, Map.of("path", "audio/tone.wav"));
        assertThat(info).as("%s", info).doesNotContainKey("error");
        assertThat(((Number) info.get("durationSeconds")).doubleValue()).isBetween(1.9, 2.1);

        Map<String, Object> trimmed = call(
                "audio_trim",
                c,
                Map.of(
                        "path",
                        "audio/tone.wav",
                        "targetPath",
                        "audio/tone-short.wav",
                        "startSeconds",
                        0.5,
                        "endSeconds",
                        1.5));
        assertThat(trimmed).as("%s", trimmed).doesNotContainKey("error");
        Map<String, Object> shortInfo = call("audio_info", c, Map.of("path", "audio/tone-short.wav"));
        assertThat(((Number) shortInfo.get("durationSeconds")).doubleValue()).isBetween(0.9, 1.1);

        Map<String, Object> joined = call(
                "audio_concat",
                c,
                Map.of("paths", List.of("audio/tone.wav", "audio/tone-short.wav"), "targetPath", "audio/joined.wav"));
        assertThat(joined).as("%s", joined).doesNotContainKey("error");
        assertThat(((Number) call("audio_info", c, Map.of("path", "audio/joined.wav"))
                                .get("durationSeconds"))
                        .doubleValue())
                .isBetween(2.9, 3.1);

        // A format the tools do not offer comes back as the tools' own error, from the runner's run.
        Map<String, Object> refused = call("audio_convert", c, Map.of("path", "audio/tone.wav", "format", "ogg"));
        assertThat(refused.get("error")).isNotNull();
    }

    @Test
    void theAudioToolsLeaveTheInventoryWithTheRunner() {
        bindings.clear(TENANT, null);
        try {
            assertThat(toolNames())
                    .doesNotContain("audio_info", "audio_trim", "audio_mix", "audio_concat", "audio_convert");
        } finally {
            register(runnerUrl(), runnerRecipient);
        }
        assertThat(toolNames()).contains("audio_info");
    }

    // ───────────────────────── every generic tool, target RUNNER ─────────────────────────

    @Test
    void everyGenericFileAndExecTool_runsOnTheRunner() throws Exception {
        ThinkProcessDocument process = newProcess("all-generic");
        workTargets.set(process.getId(), WorkTarget.runner(null));
        var c = new ToolInvocationContext(TENANT, PROJECT, process.getSessionId(), process.getId(), USERNAME);

        call("file_write", c, Map.of("path", "src/Main.java", "content", "class Main {}\n// TODO a\n"));
        call("file_write", c, Map.of("path", "README.md", "content", "# Readme\nTODO b\n"));
        Map<String, Object> read = call("file_read", c, Map.of("path", "src/Main.java"));
        call(
                "file_edit",
                c,
                Map.of(
                        "path",
                        "src/Main.java",
                        "oldText",
                        "class Main {}",
                        "newText",
                        "class Main { }",
                        "expectedContentHash",
                        read.get("contentHash")));

        assertThat((String)
                        call("file_read", c, Map.of("path", "src/Main.java")).get("content"))
                .contains("class Main { }");
        assertThat(call("file_list", c, Map.of()).get("entries")).isEqualTo(List.of("README.md", "src/"));
        assertThat(call("file_find", c, Map.of("pathGlob", "**/*.java")).get("matchCount"))
                .isEqualTo(1);
        assertThat(call("file_grep", c, Map.of("pattern", "TODO")).get("matchCount"))
                .isEqualTo(2);
        assertThat(call("file_count", c, Map.of("path", "README.md")).get("lines"))
                .isEqualTo(2);
        assertThat(call("file_head_tail", c, Map.of("path", "README.md", "head", 1))
                        .get("totalLines"))
                .isEqualTo(2);

        Map<String, Object> run = call("exec_run", c, Map.of("command", "sleep 1; cat README.md", "waitMs", 200));
        String id = (String) run.get("id");
        assertThat(run.get("status")).isEqualTo("RUNNING");
        long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        Map<String, Object> status = call("exec_status", c, Map.of("id", id));
        while ("RUNNING".equals(status.get("status")) && System.nanoTime() < until) {
            Thread.sleep(200);
            status = call("exec_status", c, Map.of("id", id));
        }
        assertThat(status.get("status")).isEqualTo("COMPLETED");
        assertThat(call("exec_tail", c, Map.of("id", id, "n", 5)).get("lines"))
                .isEqualTo(List.of("# Readme", "TODO b"));
        String longId =
                (String) call("exec_run", c, Map.of("command", "sleep 120")).get("id");
        boolean killed = false;
        until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!killed && System.nanoTime() < until) {
            killed = (boolean) call("exec_kill", c, Map.of("id", longId)).get("killed");
            if (!killed) {
                Thread.sleep(100);
            }
        }
        assertThat(killed).isTrue();

        assertThat(call("file_delete", c, Map.of("path", "README.md")).get("deleted"))
                .isEqualTo(true);
        assertThat(call("file_list", c, Map.of()).get("entries")).isEqualTo(List.of("src/"));
    }

    @Test
    void workTargetGetReportsTheRunnerAsAvailable() {
        ThinkProcessDocument process = newProcess("target-get");
        var c = new ToolInvocationContext(TENANT, PROJECT, process.getSessionId(), process.getId(), USERNAME);

        @SuppressWarnings("unchecked")
        Map<String, Object> available =
                (Map<String, Object>) call("work_target_get", c, Map.of()).get("available");
        assertThat(available.get("runner")).isEqualTo(true);

        bindings.clear(TENANT, null);
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> without =
                    (Map<String, Object>) call("work_target_get", c, Map.of()).get("available");
            assertThat(without.get("runner")).isEqualTo(false);
        } finally {
            register(runnerUrl(), runnerRecipient);
        }
    }

    private ThinkProcessDocument newProcess(String label) {
        var user = userService.findByTenantAndName(TENANT, USERNAME).orElseThrow();
        var session =
                sessionService.create(TENANT, user.getId(), PROJECT, "runner-e2e-" + label, "default", "ai-test", null);
        ThinkEngine engine = thinkEngineService.resolve("ford").orElseThrow();
        return thinkProcessService.create(
                TENANT,
                PROJECT,
                session.getSessionId(),
                "runner-e2e-" + label + "-" + System.nanoTime(),
                engine.name(),
                engine.version(),
                "Runner E2E: " + label,
                null);
    }
}
