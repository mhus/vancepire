package de.mhus.vance.aitest;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.jsonwebtoken.Jwts;
import java.io.IOException;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.util.Arrays;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A minimal OpenID provider that speaks Google's dialect, for the SSO E2E test
 * ({@code specification/public/sso-login.md}). Discovery, token endpoint and
 * key set are real HTTP; the authorization step is played by the test itself:
 * it reads {@code state}, {@code nonce} and the PKCE challenge from the
 * redirect Vance produced, registers a code with the identity it wants
 * ({@link #issueCode}), and calls Vance's callback.
 *
 * <p>The token endpoint checks what Google checks: client credentials,
 * redirect URI, one-time code, PKCE verifier against the challenge.
 */
final class FakeOidcProvider implements AutoCloseable {

    static final String KID = "fake-key-1";

    private final HttpServer server;
    private final KeyPair keys;
    private final String clientId;
    private final String clientSecret;
    private final Map<String, PendingCode> codes = new ConcurrentHashMap<>();

    /** What the token endpoint hands out for a code. */
    record Identity(String subject, String email, boolean emailVerified, String hostedDomain) {}

    private record PendingCode(
            Identity identity, String nonce, String codeChallenge, String redirectUri, String audience) {}

    FakeOidcProvider(String clientId, String clientSecret) throws Exception {
        this.clientId = clientId;
        this.clientSecret = clientSecret;
        KeyPairGenerator gen = KeyPairGenerator.getInstance("RSA");
        gen.initialize(2048);
        this.keys = gen.generateKeyPair();
        this.server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/.well-known/openid-configuration", this::discovery);
        server.createContext("/token", this::token);
        server.createContext("/jwks", this::jwks);
        server.start();
    }

    String issuer() {
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /**
     * Registers a code for {@code identity}, bound to what Vance sent in its
     * authorization request. {@code hostedDomain} {@code null} = private account.
     */
    String issueCode(Identity identity, String nonce, String codeChallenge, String redirectUri) {
        return issueCode(identity, nonce, codeChallenge, redirectUri, clientId);
    }

    /** Same, with a foreign audience in the ID token — a token minted for another client. */
    String issueCode(Identity identity, String nonce, String codeChallenge, String redirectUri, String audience) {
        String code = "code-" + UUID.randomUUID();
        codes.put(code, new PendingCode(identity, nonce, codeChallenge, redirectUri, audience));
        return code;
    }

    private void discovery(HttpExchange ex) throws IOException {
        String iss = issuer();
        respond(ex, 200, """
                {"issuer":"%s","authorization_endpoint":"%s/authorize","token_endpoint":"%s/token","jwks_uri":"%s/jwks"}
                """.formatted(iss, iss, iss, iss));
    }

    private void jwks(HttpExchange ex) throws IOException {
        RSAPublicKey pub = (RSAPublicKey) keys.getPublic();
        respond(ex, 200, """
                {"keys":[{"kty":"RSA","use":"sig","alg":"RS256","kid":"%s","n":"%s","e":"%s"}]}
                """.formatted(KID, b64(pub.getModulus()), b64(pub.getPublicExponent())));
    }

    private void token(HttpExchange ex) throws IOException {
        Map<String, String> form = form(new String(ex.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        if (!clientId.equals(form.get("client_id")) || !clientSecret.equals(form.get("client_secret"))) {
            respond(ex, 401, "{\"error\":\"invalid_client\"}");
            return;
        }
        PendingCode pending = codes.remove(String.valueOf(form.get("code")));
        if (pending == null
                || !pending.redirectUri().equals(form.get("redirect_uri"))
                || !pending.codeChallenge().equals(s256(String.valueOf(form.get("code_verifier"))))) {
            respond(ex, 400, "{\"error\":\"invalid_grant\"}");
            return;
        }
        Instant now = Instant.now();
        var builder = Jwts.builder()
                .header()
                .keyId(KID)
                .and()
                .issuer(issuer())
                .audience()
                .add(pending.audience())
                .and()
                .subject(pending.identity().subject())
                .issuedAt(Date.from(now))
                .expiration(Date.from(now.plusSeconds(3600)))
                .claim("azp", pending.audience())
                .claim("nonce", pending.nonce())
                .claim("email", pending.identity().email())
                .claim("email_verified", pending.identity().emailVerified());
        if (pending.identity().hostedDomain() != null) {
            builder.claim("hd", pending.identity().hostedDomain());
        }
        String idToken = builder.signWith(keys.getPrivate()).compact();
        respond(ex, 200, "{\"access_token\":\"at\",\"token_type\":\"Bearer\",\"id_token\":\"" + idToken + "\"}");
    }

    private static void respond(HttpExchange ex, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        ex.getResponseHeaders().add("Content-Type", "application/json");
        ex.sendResponseHeaders(status, bytes.length);
        try (OutputStream out = ex.getResponseBody()) {
            out.write(bytes);
        }
    }

    private static Map<String, String> form(String body) {
        Map<String, String> out = new HashMap<>();
        for (String pair : body.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                out.put(
                        URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8),
                        URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8));
            }
        }
        return out;
    }

    private static String b64(BigInteger value) {
        byte[] bytes = value.toByteArray();
        if (bytes.length > 1 && bytes[0] == 0) {
            bytes = Arrays.copyOfRange(bytes, 1, bytes.length);
        }
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    private static String s256(String verifier) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(verifier.getBytes(StandardCharsets.US_ASCII));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(digest);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public void close() {
        server.stop(0);
    }
}
