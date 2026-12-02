package de.mhus.vance.shared.jwt;

import de.mhus.vance.runner.protocol.RunnerTokenClaims;
import de.mhus.vance.shared.keystore.KeyPurpose;
import de.mhus.vance.shared.keystore.KeyService;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jws;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Date;
import java.util.List;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Creates and verifies Vance JWTs.
 *
 * <p>Tokens are signed with the tenant's latest ECC private key (purpose
 * {@link KeyPurpose#JWT_SIGNING}). The tenant id goes into the {@code tid} claim
 * so the verifier can pick the right key set without an external hint.
 *
 * <p>Verification is done by first reading the unverified {@code tid} claim,
 * then trying every currently enabled public key for that tenant. This keeps
 * key rotation transparent — old and new keys coexist until the old one is
 * disabled.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class JwtService {

    private final KeyService keyService;
    private final ObjectMapper objectMapper = new ObjectMapper();

    /**
     * Creates a signed JWT for {@code username} under {@code tenantId}.
     *
     * <p>Convenience overload that mints an {@link TokenType#ACCESS} token —
     * the historical default. New code that mints refresh tokens must use
     * {@link #createToken(String, String, Instant, TokenType)}.
     *
     * @param tenantId  tenant business name (e.g. {@code "acme"})
     * @param username  the human-readable user identifier that ends up as {@code sub}
     * @param expiresAt absolute expiration time, or {@code null} for a non-expiring token
     * @return the compact JWT string
     * @throws IllegalStateException if no signing key exists for the tenant
     */
    public String createToken(String tenantId, String username, Instant expiresAt) {
        return createToken(tenantId, username, expiresAt, TokenType.ACCESS);
    }

    /**
     * Creates a signed JWT for {@code username} under {@code tenantId} with
     * an explicit {@link TokenType}. Refresh tokens carry {@code tt=refresh}
     * so {@link de.mhus.vance.shared.access.AccessFilterBase} can reject
     * them on regular API requests.
     */
    public String createToken(String tenantId, String username, Instant expiresAt, TokenType type) {
        PrivateKey privateKey = signingKey(tenantId);

        var builder = Jwts.builder()
                .subject(username)
                .claim(VanceJwtClaims.CLAIM_TENANT_ID, tenantId)
                .claim(VanceJwtClaims.CLAIM_TOKEN_TYPE, type.wireValue())
                .issuedAt(Date.from(Instant.now()));
        if (expiresAt != null) {
            builder.expiration(Date.from(expiresAt));
        }
        return builder.signWith(privateKey).compact();
    }

    /**
     * Mints a {@link TokenType#SCRIPT_RUN} token scoped to a single
     * execution. The {@code runId} is the lookup key the
     * loopback-bound validator uses to check that the run is still
     * in flight — see {@code planning/archive/script-document-api.md} §4.4.
     *
     * <p>{@code expiresAt} acts only as a safety net; the registry
     * status is the primary revocation channel.
     */
    public String createScriptRunToken(
            String tenantId,
            String username,
            String runId,
            String projectId,
            @Nullable String sessionId,
            @Nullable Instant expiresAt) {
        PrivateKey privateKey = signingKey(tenantId);

        Instant now = Instant.now();
        var builder = Jwts.builder()
                .subject(username)
                .claim(VanceJwtClaims.CLAIM_TENANT_ID, tenantId)
                .claim(VanceJwtClaims.CLAIM_TOKEN_TYPE, TokenType.SCRIPT_RUN.wireValue())
                .claim(VanceJwtClaims.CLAIM_RUN_ID, runId)
                .claim(VanceJwtClaims.CLAIM_PROJECT_ID, projectId)
                .issuedAt(Date.from(now));
        if (sessionId != null) {
            builder.claim(VanceJwtClaims.CLAIM_SESSION_ID, sessionId);
        }
        if (expiresAt != null) {
            builder.expiration(Date.from(expiresAt));
        }
        return builder.signWith(privateKey).compact();
    }

    /**
     * Mints a {@link TokenType#INTEGRATION} token for an external caller.
     *
     * <p>{@code tokenId} is the {@code jti} the per-request revocation check
     * looks up — a token minted without a matching registry row authenticates
     * nobody, by design: absence of the row is treated as revoked, so a
     * half-finished mint fails closed.
     *
     * <p>{@code expiresAt} may be far out; it is a safety net, not the
     * revocation channel.
     */
    public String createIntegrationToken(
            String tenantId,
            String username,
            String tokenId,
            List<String> scopeProfiles,
            @Nullable String projectId,
            @Nullable Instant expiresAt) {
        PrivateKey privateKey = signingKey(tenantId);

        var builder = Jwts.builder()
                .subject(username)
                .claim(VanceJwtClaims.CLAIM_TENANT_ID, tenantId)
                .claim(VanceJwtClaims.CLAIM_TOKEN_TYPE, TokenType.INTEGRATION.wireValue())
                .claim(VanceJwtClaims.CLAIM_TOKEN_ID, tokenId)
                .claim(VanceJwtClaims.CLAIM_SCOPE_PROFILES, List.copyOf(scopeProfiles))
                .issuedAt(Date.from(Instant.now()));
        if (projectId != null) {
            builder.claim(VanceJwtClaims.CLAIM_PROJECT_ID, projectId);
        }
        if (expiresAt != null) {
            builder.expiration(Date.from(expiresAt));
        }
        return builder.signWith(privateKey).compact();
    }

    /**
     * Mints a {@link TokenType#DESIGN_PREVIEW} token scoped to one
     * designer-app folder. The token authenticates nothing but the addon's
     * own content route — the access filters reject it as a bearer — so
     * a leak can only ever re-read files under {@code appFolder} that the
     * minter could already read, and only until {@code expiresAt}.
     */
    public String createDesignPreviewToken(
            String tenantId, String username, String projectId, String appFolder, Instant expiresAt) {
        PrivateKey privateKey = signingKey(tenantId);

        var builder = Jwts.builder()
                .subject(username)
                .claim(VanceJwtClaims.CLAIM_TENANT_ID, tenantId)
                .claim(VanceJwtClaims.CLAIM_TOKEN_TYPE, TokenType.DESIGN_PREVIEW.wireValue())
                .claim(VanceJwtClaims.CLAIM_PROJECT_ID, projectId)
                .claim(VanceJwtClaims.CLAIM_APP_FOLDER, appFolder)
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(expiresAt));
        return builder.signWith(privateKey).compact();
    }

    /**
     * Mints the credential the brain presents to a runner
     * ({@code planning/archive/runner.md} §4.2): {@code tt=runner}, bound to one runner by
     * {@code aud=runner:<id>}, to one project and optionally one RootDir, valid for
     * a minute or so. The runner verifies it with the tenant's public key and
     * remembers the {@code jti}, so the token works once.
     *
     * @param signerTenantId tenant whose key signs the token; the calling tenant, or the system
     *                 tenant for a runner shared by all tenants
     * @param tenantId the tenant the call is made for (the {@code tid} claim)
     * @param subject  the acting user, for audit; the runner does not rely on it
     * @param rootDir  RootDir the call is confined to, or {@code null}
     * @param jti      unique id of this call — the runner's answer must carry it
     */
    public String createRunnerToken(
            String signerTenantId,
            String tenantId,
            String subject,
            String runnerId,
            String projectId,
            @Nullable String rootDir,
            String jti,
            Instant expiresAt) {
        PrivateKey privateKey = signingKey(signerTenantId);

        var builder = Jwts.builder()
                .subject(subject)
                .claim(RunnerTokenClaims.CLAIM_TENANT_ID, tenantId)
                .claim(RunnerTokenClaims.CLAIM_TYPE, TokenType.RUNNER.wireValue())
                .claim(RunnerTokenClaims.CLAIM_PROJECT_ID, projectId)
                .id(jti)
                .issuedAt(Date.from(Instant.now()))
                .expiration(Date.from(expiresAt));
        if (rootDir != null) {
            builder.claim(RunnerTokenClaims.CLAIM_ROOT, rootDir);
        }
        builder.audience().add(RunnerTokenClaims.audience(runnerId));
        return builder.signWith(privateKey).compact();
    }

    private PrivateKey signingKey(String tenantId) {
        PrivateKey privateKey = keyService
                .getLatestPrivateKey(tenantId, KeyPurpose.JWT_SIGNING)
                .orElseThrow(() -> new IllegalStateException("No JWT signing key for tenant '" + tenantId + "'"));
        if (!"EC".equalsIgnoreCase(privateKey.getAlgorithm())) {
            throw new IllegalStateException(
                    "JWT signing key for tenant '" + tenantId + "' is not EC — got " + privateKey.getAlgorithm());
        }
        return privateKey;
    }

    /**
     * Verifies a JWT and returns its Vance claims if the signature checks out
     * against any currently-enabled public key for the token's tenant and the
     * token is not expired. Returns {@link Optional#empty()} otherwise.
     */
    public Optional<VanceJwtClaims> validateToken(String token) {
        String tenantId = extractUnverifiedTenantId(token).orElse(null);
        if (tenantId == null) {
            log.debug("JWT rejected: no {} claim", VanceJwtClaims.CLAIM_TENANT_ID);
            return Optional.empty();
        }
        for (PublicKey publicKey : keyService.getPublicKeys(tenantId, KeyPurpose.JWT_SIGNING)) {
            Optional<Jws<Claims>> verified = tryVerify(token, publicKey);
            if (verified.isPresent()) {
                return Optional.of(toClaims(verified.get().getPayload()));
            }
        }
        log.debug("JWT rejected: no public key verified the signature for tenant '{}'", tenantId);
        return Optional.empty();
    }

    private Optional<Jws<Claims>> tryVerify(String token, PublicKey publicKey) {
        try {
            return Optional.of(Jwts.parser().verifyWith(publicKey).build().parseSignedClaims(token));
        } catch (JwtException | IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    /**
     * Reads the {@code tid} claim straight from the token's payload segment
     * without verifying the signature. Used only to pick the key set for
     * verification — the full signature check follows.
     */
    private Optional<String> extractUnverifiedTenantId(String token) {
        int firstDot = token.indexOf('.');
        int secondDot = firstDot < 0 ? -1 : token.indexOf('.', firstDot + 1);
        if (firstDot < 0 || secondDot < 0) {
            return Optional.empty();
        }
        String payloadB64 = token.substring(firstDot + 1, secondDot);
        try {
            byte[] payload = Base64.getUrlDecoder().decode(payloadB64);
            JsonNode json = objectMapper.readTree(payload);
            JsonNode tid = json.get(VanceJwtClaims.CLAIM_TENANT_ID);
            return tid == null || tid.isNull() ? Optional.empty() : Optional.of(tid.asText());
        } catch (Exception e) {
            return Optional.empty();
        }
    }

    /**
     * The {@code scp} claim, tolerant of the shape it finds. A token minted
     * before the claim became a list carries a bare string; reading it as one
     * entry costs nothing and beats rejecting a credential over a JSON shape.
     */
    private static List<String> scopeProfiles(Claims claims) {
        Object raw = claims.get(VanceJwtClaims.CLAIM_SCOPE_PROFILES);
        if (raw instanceof String single) {
            return single.isBlank() ? List.of() : List.of(single);
        }
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o instanceof String s && !s.isBlank()) out.add(s);
        }
        return List.copyOf(out);
    }

    private VanceJwtClaims toClaims(Claims claims) {
        String username = claims.getSubject();
        String tenantId = claims.get(VanceJwtClaims.CLAIM_TENANT_ID, String.class);
        String tt = claims.get(VanceJwtClaims.CLAIM_TOKEN_TYPE, String.class);
        Date iat = claims.getIssuedAt();
        Date exp = claims.getExpiration();
        String runId = claims.get(VanceJwtClaims.CLAIM_RUN_ID, String.class);
        String projectId = claims.get(VanceJwtClaims.CLAIM_PROJECT_ID, String.class);
        String sessionId = claims.get(VanceJwtClaims.CLAIM_SESSION_ID, String.class);
        List<String> scopeProfiles = scopeProfiles(claims);
        String tokenId = claims.getId();
        String appFolder = claims.get(VanceJwtClaims.CLAIM_APP_FOLDER, String.class);
        return new VanceJwtClaims(
                username,
                tenantId,
                iat == null ? null : iat.toInstant(),
                exp == null ? null : exp.toInstant(),
                TokenType.fromWire(tt),
                runId,
                projectId,
                sessionId,
                scopeProfiles,
                tokenId,
                appFolder);
    }
}
