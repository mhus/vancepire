package de.mhus.vance.aitest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * In-process mock OpenAPI server used by the kit/tool-pack ai-tests.
 * Listens on a fixed port (18099 by default) and serves:
 *
 * <ul>
 *   <li>{@code GET /openapi.json} — minimal OpenAPI 3.0 spec referencing
 *       a single operation {@code getCurrentTime} at {@code GET /clock/now}.</li>
 *   <li>{@code GET /clock/now} — returns the current ISO timestamp as a
 *       JSON object plus a stable {@code marker} string so tests can
 *       assert the actual remote was hit (vs. the LLM hallucinating).</li>
 * </ul>
 *
 * <p>Thread-safe — every incoming request is appended to {@link #requests()}
 * under a {@code CopyOnWriteArrayList}. The harness shuts the server down
 * via {@link #close()} which calls {@code stop(0)} (immediate).
 *
 * <p>Why JDK HttpServer rather than Mockwebserver/WireMock: zero new
 * dependencies, zero classpath surprise, and the routing is trivial enough
 * that wrapping it in a real DSL would add more code than it saves.
 */
public final class MockOpenApiServer implements AutoCloseable {

    public static final int DEFAULT_PORT = 18099;

    /** Stable marker the brain/foot has no way of inventing — proves a real HTTP hit. */
    public static final String CLOCK_MARKER = "qa-localrest-mock-clock-marker";

    private final HttpServer server;
    private final int port;
    private final List<RequestRecord> recorded = new CopyOnWriteArrayList<>();

    public MockOpenApiServer() throws IOException {
        this(DEFAULT_PORT);
    }

    public MockOpenApiServer(int port) throws IOException {
        this.port = port;
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
        server.createContext("/openapi.json", this::handleOpenApi);
        server.createContext("/clock/now", this::handleClockNow);
        // Catch-all for everything else so unknown calls show up in
        // recorded requests as 404s instead of mysterious connection errors.
        server.createContext("/", this::handle404);
        server.setExecutor(null);
        server.start();
    }

    public int port() { return port; }

    public String baseUrl() { return "http://127.0.0.1:" + port; }

    /** Live, append-only list of recorded requests — safe to iterate while the server runs. */
    public List<RequestRecord> requests() { return recorded; }

    /** Convenience: number of times {@code GET /clock/now} was hit. */
    public long clockHitCount() {
        return recorded.stream()
                .filter(r -> r.method().equals("GET") && r.path().equals("/clock/now"))
                .count();
    }

    @Override
    public void close() {
        server.stop(0);
    }

    // ─────── handlers ───────

    private void handleOpenApi(HttpExchange ex) throws IOException {
        record(ex, null);
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            send(ex, 405, "{\"error\":\"method-not-allowed\"}");
            return;
        }
        String spec = """
                {
                  "openapi": "3.0.0",
                  "info": { "title": "QA Localrest Mock", "version": "1.0.0" },
                  "servers": [ { "url": "%s" } ],
                  "paths": {
                    "/clock/now": {
                      "get": {
                        "operationId": "getCurrentTime",
                        "summary": "Returns the current server time as ISO timestamp.",
                        "description": "Reads the real wall-clock from the QA mock OpenAPI server. Use this when the user asks for the current server time.",
                        "responses": {
                          "200": {
                            "description": "Current server time",
                            "content": {
                              "application/json": {
                                "schema": {
                                  "type": "object",
                                  "properties": {
                                    "time":   { "type": "string" },
                                    "marker": { "type": "string" }
                                  }
                                }
                              }
                            }
                          }
                        }
                      }
                    }
                  }
                }
                """.formatted(baseUrl());
        ex.getResponseHeaders().add("Content-Type", "application/json");
        send(ex, 200, spec);
    }

    private void handleClockNow(HttpExchange ex) throws IOException {
        String body = readBody(ex);
        record(ex, body);
        if (!"GET".equalsIgnoreCase(ex.getRequestMethod())) {
            send(ex, 405, "{\"error\":\"method-not-allowed\"}");
            return;
        }
        String now = Instant.now().toString();
        String json = "{\"time\":\"" + now + "\",\"marker\":\"" + CLOCK_MARKER + "\"}";
        ex.getResponseHeaders().add("Content-Type", "application/json");
        send(ex, 200, json);
    }

    private void handle404(HttpExchange ex) throws IOException {
        String body = readBody(ex);
        record(ex, body);
        send(ex, 404, "{\"error\":\"unknown-path\",\"path\":\"" + ex.getRequestURI().getPath() + "\"}");
    }

    private void record(HttpExchange ex, String body) {
        Map<String, List<String>> headers = ex.getRequestHeaders();
        recorded.add(new RequestRecord(
                ex.getRequestMethod(),
                ex.getRequestURI().getPath(),
                ex.getRequestURI().getRawQuery(),
                Map.copyOf(headers),
                body == null ? "" : body));
    }

    private static String readBody(HttpExchange ex) throws IOException {
        try (InputStream in = ex.getRequestBody()) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    private static void send(HttpExchange ex, int status, String body) throws IOException {
        byte[] payload = body.getBytes(StandardCharsets.UTF_8);
        ex.sendResponseHeaders(status, payload.length);
        ex.getResponseBody().write(payload);
        ex.getResponseBody().close();
    }

    /** One captured HTTP request — inspected by tests to assert the actual remote was hit. */
    public record RequestRecord(
            String method,
            String path,
            String query,
            Map<String, List<String>> headers,
            String body) {
    }
}
