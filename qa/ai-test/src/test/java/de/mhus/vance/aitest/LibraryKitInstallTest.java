package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import de.mhus.vance.api.settings.SettingType;
import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.shared.kit.KitTree;
import de.mhus.vance.shared.kit.KitTreeHash;
import de.mhus.vance.shared.net.SsrfGuard;
import de.mhus.vance.shared.settings.SettingService;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.Signature;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * Installing a kit that came from a library — the brain's half of the
 * store chain.
 *
 * <p>The delivery side (a kit library) is not part of this repository. This test
 * starts from a signed artefact and proves what the brain then does with
 * it — fetch it with the token from <b>settings</b>, verify the signature
 * against the configured public key, check the licence against the
 * <b>linked store account</b>, and install it.
 *
 * <p>The library is a stub rather than the real delivery service. Two
 * processes plus a third database would test the same seam twice, and the
 * one thing that must not drift — how the signed payload is built — is
 * taken from {@link KitTreeHash} here exactly as the real signer takes it.
 *
 * <p>The token is checked by the stub. That is the assertion that
 * {@code KitStoreCredentials} really read it out of the settings cascade
 * rather than the request: nothing in the install call carries one.
 *
 * <p>Spec: {@code planning/kit-store.md} §3 S2/S3, §8.
 */
@SpringBootTest(classes = VanceBrainApplication.class, webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class LibraryKitInstallTest {

    private static final String TENANT = "acme";
    private static final String USERNAME = "wile.coyote";
    private static final String PASSWORD = "acme-rocket";
    private static final String PROJECT_ID = "giant-slingshot";
    private static final String BASE_URL = AitestPorts.HTTP + "";

    private static final String SOURCE_ID = "test-library";
    /** The id the stub signs under and the tenant's key ring trusts. */
    private static final String KEY_ID = "acme-2026";

    private static final String LINK_TOKEN = "vst_the-token-from-settings";
    private static final String OUR_ACCOUNT = "acc_ours00000";
    private static final String OTHER_ACCOUNT = "acc_somebodyelse";

    @Autowired
    private SettingService settings;

    private final ObjectMapper json = JsonMapper.builder().build();
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static HttpServer library;
    private static int libraryPort;
    private static KeyPair vendorKey;
    /** {@code vendor/kitId} → the zip the stub hands over for it. */
    private static final Map<String, byte[]> ARCHIVES = new LinkedHashMap<>();

    private BrainAuthClient auth;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @BeforeAll
    void setUp() throws Exception {
        // The fake server listens on loopback, which the egress guard refuses by
        // default. Opened for this class only: other tests assert that it holds.
        SsrfGuard.setAllowPrivate(true);
        vendorKey = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();

        // One kit for us, one licensed to somebody else. Both correctly
        // signed — the difference the licence gate has to see is who they
        // are for, not whether they are genuine.
        ARCHIVES.put("acme/starter", signedKit("starter", OUR_ACCOUNT, "pur_ours"));
        ARCHIVES.put("acme/foreign", signedKit("foreign", OTHER_ACCOUNT, "pur_theirs"));
        startLibrary();

        auth = new BrainAuthClient(BASE_URL, TENANT, USERNAME, PASSWORD);
        auth.mint();

        writeKitSources();
        // Where an Apple ID sits on a Mac: on the account that signed in.
        settings.setEncryptedSecret(
                TENANT,
                SettingService.SCOPE_PROJECT,
                "_user_" + USERNAME,
                "store.token." + SOURCE_ID,
                LINK_TOKEN,
                SettingType.PASSWORD);
        settings.setStringValue(
                TENANT, SettingService.SCOPE_PROJECT, "_user_" + USERNAME, "store.account." + SOURCE_ID, OUR_ACCOUNT);
    }

    @AfterAll
    void tearDown() {
        if (library != null) library.stop(0);
        SsrfGuard.setAllowPrivate(false);
    }

    @Test
    void aLibraryKitIsFetchedWithTheStoredToken_verifiedAndInstalled() throws Exception {
        HttpResponse<String> response = install("acme/starter");
        assertThat(response.statusCode())
                .describedAs("install failed: %s", response.body())
                .isEqualTo(200);

        JsonNode result = json.readTree(response.body());
        assertThat(result.get("kitName").asString()).isEqualTo("starter");

        JsonNode record = onlyInstalledRecord();
        assertThat(record.get("signatureStatus").asString())
                .describedAs("the configured public key must have been used")
                .isEqualTo("VERIFIED");
        assertThat(record.get("origin").get("commit").asString())
                .describedAs("a library install records the version, not a commit")
                .isEqualTo("library:1.0.0");
        assertThat(record.get("origin").get("url").asString()).isEqualTo("http://localhost:" + libraryPort);

        assertThat(documentPaths())
                .describedAs("the kit's document must have landed in the project")
                .contains("starter.md");
    }

    @Test
    void aKitLicensedToAnotherAccount_isRefused() throws Exception {
        // Genuine and permitted are different questions. This one is
        // correctly signed by the same vendor and still not ours — which is
        // exactly what the signature alone cannot tell.
        HttpResponse<String> response = install("acme/foreign");

        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(documentPaths())
                .describedAs("a refused install must leave nothing behind")
                .doesNotContain("foreign.md");
        assertThat(onlyInstalledRecord().get("kit").get("name").asString())
                .describedAs("only the kit that passed the gate is on record")
                .isEqualTo("starter");

        // Asserted on the status, not on the wording, because the wording
        // does not currently reach the client: KitLicenseGate's message —
        // which names both accounts and is the entire value of the refusal —
        // is logged and then dropped from the response body, even though
        // the brain configures server.error.include-message=always. Worth
        // chasing separately; pinning the empty body here would pin the bug.
    }

    // ──────────────────── the brain, driven over REST ────────────────────

    private HttpResponse<String> install(String path) throws Exception {
        // No token in the body. If the install works, KitStoreCredentials
        // fetched it from the settings cascade — the stub refuses anything
        // else.
        String body = json.writeValueAsString(Map.of(
                "projectId",
                PROJECT_ID,
                "source",
                Map.of("url", "http://localhost:" + libraryPort, "path", path),
                "mode",
                "INSTALL"));
        return http.send(
                HttpRequest.newBuilder(
                                URI.create(BASE_URL + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID + "/install"))
                        .header("Authorization", "Bearer " + auth.token())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode onlyInstalledRecord() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(
                                URI.create(BASE_URL + "/brain/" + TENANT + "/admin/kits/" + PROJECT_ID + "/status"))
                        .header("Authorization", "Bearer " + auth.token())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode records = json.readTree(response.body());
        assertThat(records.size()).isEqualTo(1);
        return records.get(0);
    }

    private java.util.List<String> documentPaths() throws Exception {
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(
                                BASE_URL + "/brain/" + TENANT + "/documents?projectId=" + PROJECT_ID + "&size=500"))
                        .header("Authorization", "Bearer " + auth.token())
                        .GET()
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        JsonNode body = json.readTree(response.body());
        JsonNode items = body.has("items") ? body.get("items") : body;
        java.util.List<String> paths = new java.util.ArrayList<>();
        items.forEach(item -> paths.add(item.get("path").asString()));
        return paths;
    }

    /**
     * Point the tenant at the stub, with signature enforcement on.
     *
     * <p>{@code required} is the whole point: with {@code off} nobody
     * looks, and the record would say {@code UNSIGNED} for a kit that is
     * perfectly signed.
     */
    private void writeKitSources() throws Exception {
        String yaml = """
                sources:
                  - id: %s
                    type: library
                    url: http://localhost:%d
                    signature: required
                    publicKeys:
                      %s: |
                %s
                """.formatted(SOURCE_ID, libraryPort, KEY_ID, indent(publicKeyPem()));
        String body = json.writeValueAsString(Map.of("path", "_vance/config/kit-sources.yaml", "inlineText", yaml));
        HttpResponse<String> response = http.send(
                HttpRequest.newBuilder(URI.create(BASE_URL + "/brain/" + TENANT + "/documents?projectId=_tenant"))
                        .header("Authorization", "Bearer " + auth.token())
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode())
                .describedAs("could not write kit-sources.yaml: %s", response.body())
                .isEqualTo(201);
    }

    // ──────────────────── the stub library ────────────────────

    private static void startLibrary() throws IOException {
        library = HttpServer.create(new InetSocketAddress(0), 0);
        libraryPort = library.getAddress().getPort();

        library.createContext("/library/kits", exchange -> {
            if (!authorised(exchange)) {
                respond(
                        exchange,
                        401,
                        "application/json",
                        "{\"error\":\"the stub expects the token from settings\"}".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String path = exchange.getRequestURI().getPath();
            if (path.equals("/library/kits")) {
                respond(exchange, 200, "application/json", listing().getBytes(StandardCharsets.UTF_8));
                return;
            }
            // /library/kits/{vendor}/{kitId}/download
            String coordinate = path.substring("/library/kits/".length()).replace("/download", "");
            byte[] archive = ARCHIVES.get(coordinate);
            if (archive == null) {
                respond(exchange, 404, "text/plain", new byte[0]);
                return;
            }
            respond(exchange, 200, "application/octet-stream", archive);
        });
        library.start();
    }

    /**
     * The token has to be the one in settings.
     *
     * <p>Nothing in the install request carries a credential, so this is
     * what proves the cascade was read rather than the body.
     */
    private static boolean authorised(HttpExchange exchange) {
        String header = exchange.getRequestHeaders().getFirst("Authorization");
        return ("Bearer " + LINK_TOKEN).equals(header);
    }

    private static String listing() {
        return """
                [{"kitId":"starter","vendor":"acme","displayName":"Starter",
                  "version":"1.0.0","downloadable":true},
                 {"kitId":"foreign","vendor":"acme","displayName":"Foreign",
                  "version":"1.0.0","downloadable":true}]
                """;
    }

    private static void respond(HttpExchange exchange, int status, String type, byte[] body) throws IOException {
        exchange.getResponseHeaders().add("Content-Type", type);
        exchange.sendResponseHeaders(status, body.length == 0 ? -1 : body.length);
        if (body.length > 0) {
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        }
    }

    // ──────────────────── building a delivered kit ────────────────────

    /**
     * A kit as the delivery service would have handed it over: personalised
     * with the buyer's account, then signed over the canonical tree hash
     * plus those claims.
     *
     * <p>The payload is built with {@link KitTreeHash#signedPayload} — the
     * same call the real signer makes. If that contract ever changes, both
     * sides move together or this test fails, which is the point of not
     * spelling the bytes out here.
     */
    private static byte[] signedKit(String name, String licensedTo, String purchaseId) throws Exception {
        Path tree = Files.createTempDirectory("library-kit-" + name);
        Files.writeString(tree.resolve("kit.yaml"), """
                name: %s
                description: a kit from a library
                version: 1.0.0
                vendor: acme
                licensedTo: %s
                purchaseId: %s
                """.formatted(name, licensedTo, purchaseId));
        Files.createDirectories(tree.resolve("documents"));
        Files.writeString(
                tree.resolve("documents").resolve(name + ".md"), "# " + name + "\n\nDelivered by a library.\n");

        String treeHash = KitTreeHash.of(tree);
        byte[] payload = KitTreeHash.signedPayload(treeHash, licensedTo, purchaseId, "");
        Signature signer = Signature.getInstance("Ed25519");
        signer.initSign(vendorKey.getPrivate());
        signer.update(payload);
        String signature = Base64.getEncoder().encodeToString(signer.sign());

        Files.writeString(tree.resolve(KitTreeHash.SIGNATURE_FILENAME), """
                algorithm: Ed25519
                keyId: %s
                treeHash: %s
                signedAt: '%s'
                signature: %s
                """.formatted(
                        KEY_ID, treeHash, Instant.now(), signature));

        return zip(tree);
    }

    private static byte[] zip(Path tree) throws IOException {
        java.io.ByteArrayOutputStream bytes = new java.io.ByteArrayOutputStream();
        try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
            for (Path file : KitTree.walkNoSymlinks(tree)) {
                if (!Files.isRegularFile(file)) continue;
                zip.putNextEntry(new ZipEntry(tree.relativize(file).toString().replace('\\', '/')));
                Files.copy(file, zip);
                zip.closeEntry();
            }
        }
        return bytes.toByteArray();
    }

    private static String publicKeyPem() {
        return "-----BEGIN PUBLIC KEY-----\n"
                + Base64.getMimeEncoder().encodeToString(vendorKey.getPublic().getEncoded())
                + "\n-----END PUBLIC KEY-----";
    }

    private static String indent(String pem) {
        return pem.lines().map(line -> "        " + line).collect(java.util.stream.Collectors.joining("\n"));
    }
}
