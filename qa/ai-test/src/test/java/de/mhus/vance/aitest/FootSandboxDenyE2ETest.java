package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.mongodb.client.model.Filters;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.tools.ToolDispatcher;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.time.Duration;
import java.util.Map;
import org.bson.Document;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Deterministic (no-LLM) probe for the foot sandbox deny path
 * ({@code specification/public/foot-sandbox.md}): a brain-driven
 * {@code client_exec_run} / {@code client_file_*} that has no matching allow
 * rule must be DENIED, not run. With the sandbox ON and the foot headless
 * ({@code --no-ui}), an ASK decision auto-denies — so an arbitrary command
 * against a fresh workdir (no {@code permissions.yaml}) is a deterministic deny.
 *
 * <p>Unlike every other foot-based ai-test, this one starts the foot via
 * {@link FootProcess#startSandboxed} (keeps the gate live) instead of the
 * default {@code --no-sandbox}. The foot-unit {@code ClientSecurityServiceTest}
 * proves the local verdict; this proves the full brain→foot round-trip:
 * {@code ToolDispatcher → CLIENT_TOOL_INVOKE → foot deny → CLIENT_TOOL_RESULT.error
 * → ClientToolFailureException → ToolException}.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class FootSandboxDenyE2ETest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "instant-hole";
    private static final String CHAT_PROCESS_NAME = "chat";

    private final FootProcess foot = new FootProcess();

    @Autowired private ToolDispatcher toolDispatcher;
    @Autowired private MongoTemplate mongo;

    private ToolInvocationContext ctx;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void startFootAndBind() throws Exception {
        foot.startSandboxed("foot-application-aitest.yaml");
        assertThat(foot.waitForHealth(Duration.ofSeconds(60)))
                .as("sandboxed foot should expose /debug/health within 60s")
                .isTrue();

        assertThat(foot.command("/connect").matched()).isTrue();
        assertThat(pollUntil(Duration.ofSeconds(30),
                () -> Boolean.TRUE.equals(foot.state().get("connectionOpen")))).isTrue();
        assertThat(foot.command("/session-create " + PROJECT).matched()).isTrue();

        Document chat = pollForChat();
        assertThat(chat).as("chat-process should appear after /session-create").isNotNull();
        ctx = new ToolInvocationContext(
                TENANT, PROJECT, chat.getString("sessionId"),
                chat.getObjectId("_id").toHexString(), /*userId*/ null);
    }

    @AfterAll
    void stopFoot() {
        foot.stop();
    }

    @Test
    void clientExecRun_withNoAllowRule_isDeniedBySandbox() {
        assertThatThrownBy(() -> toolDispatcher.invoke(
                "client_exec_run", Map.of("command", "echo hello-sandbox"), ctx))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Sandbox:");
    }

    @Test
    void clientFileRead_withNoAllowRule_isDeniedBySandbox() {
        assertThatThrownBy(() -> toolDispatcher.invoke(
                "client_file_read", Map.of("path", "some-file.txt"), ctx))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("Sandbox:");
    }

    // ── helpers (own lifecycle — this test does not extend AbstractAiTest so
    //    it can start the foot sandboxed) ──

    private Document pollForChat() throws InterruptedException {
        long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
        while (System.nanoTime() < deadline) {
            Document d = mongo.getCollection("think_processes").find(Filters.and(
                    Filters.eq("tenantId", TENANT),
                    Filters.eq("name", CHAT_PROCESS_NAME))).first();
            if (d != null) return d;
            Thread.sleep(500);
        }
        return null;
    }

    private interface BoolSupplier {
        boolean getAsBoolean() throws Exception;
    }

    private static boolean pollUntil(Duration timeout, BoolSupplier check) throws Exception {
        long deadline = System.nanoTime() + timeout.toNanos();
        while (System.nanoTime() < deadline) {
            if (check.getAsBoolean()) return true;
            Thread.sleep(200);
        }
        return false;
    }
}
