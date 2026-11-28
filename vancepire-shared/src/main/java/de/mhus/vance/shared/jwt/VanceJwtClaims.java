package de.mhus.vance.shared.jwt;

import java.time.Instant;
import java.util.List;
import org.jspecify.annotations.Nullable;

/**
 * Vance-specific view on verified JWT claims.
 *
 * Only the fields we commit to in the wire contract are exposed; raw jjwt
 * {@code Claims} stay inside {@link JwtService}.
 *
 * <p>The script-run fields ({@link #runId}, {@link #projectId},
 * {@link #sessionId}) are populated only for {@link TokenType#SCRIPT_RUN}
 * tokens and stay {@code null} for {@link TokenType#ACCESS} /
 * {@link TokenType#REFRESH}.
 *
 * <p>The integration fields ({@link #scopeProfiles}, {@link #tokenId}) are
 * populated only for {@link TokenType#INTEGRATION}. {@code scopeProfiles} is a
 * <em>list</em> because one outside tool routinely does more than one thing —
 * a browser extension that both saves links and grabs pages needs two
 * capabilities but must be set up once. Keeping it a list rather than merging
 * the surfaces into one profile is what lets each module keep declaring its
 * own: a profile describes an integration's capability, not an app. {@link #projectId} is
 * shared with the script-run shape — both mean the same thing there, "this
 * token is pinned to that project", so a second claim for it would be two
 * spellings of one fact.
 *
 * <p>The design-preview field ({@link #appFolder}) is populated only for
 * {@link TokenType#DESIGN_PREVIEW} tokens and pins the credential to one
 * designer-app folder. {@code projectId} is shared with the script-run and
 * integration shapes — "pinned to that project" means the same thing in all
 * three.
 */
public record VanceJwtClaims(
        String username,
        String tenantId,
        @Nullable Instant issuedAt,
        @Nullable Instant expiresAt,
        TokenType tokenType,
        @Nullable String runId,
        @Nullable String projectId,
        @Nullable String sessionId,
        List<String> scopeProfiles,
        @Nullable String tokenId,
        /** App-folder scope of a {@link TokenType#DESIGN_PREVIEW} token. */
        @Nullable String appFolder) {

    public VanceJwtClaims {
        scopeProfiles = scopeProfiles == null ? List.of() : List.copyOf(scopeProfiles);
    }

    /** JWT claim name for the Vance tenant id. */
    public static final String CLAIM_TENANT_ID = "tid";

    /** JWT claim name for the {@link TokenType} discriminator. */
    public static final String CLAIM_TOKEN_TYPE = "tt";

    /** JWT claim name for the script-run id (only on
     *  {@link TokenType#SCRIPT_RUN} tokens). */
    public static final String CLAIM_RUN_ID = "srid";

    /** JWT claim name for the project id scope of a
     *  {@link TokenType#SCRIPT_RUN} token. */
    public static final String CLAIM_PROJECT_ID = "pid";

    /** JWT claim name for the session id scope of a
     *  {@link TokenType#SCRIPT_RUN} token (optional). */
    public static final String CLAIM_SESSION_ID = "sid";

    /** JWT claim name for the scope-profile ids of an
     *  {@link TokenType#INTEGRATION} token. Always a list on the wire. */
    public static final String CLAIM_SCOPE_PROFILES = "scp";

    /**
     * JWT claim name for the token id of an {@link TokenType#INTEGRATION}
     * token — the registry key that makes revocation possible. Standard
     * {@code jti} rather than a Vance-specific name: it is the registered
     * claim for exactly this, and nothing here needs it to mean more.
     */
    public static final String CLAIM_TOKEN_ID = "jti";

    /** JWT claim name for the app-folder scope of a
     *  {@link TokenType#DESIGN_PREVIEW} token.
     */
    public static final String CLAIM_APP_FOLDER = "fld";

    /**
     * Whether this credential carries the account's full rights — an
     * {@link TokenType#ACCESS} token.
     *
     * <p>The question every endpoint asks that mints or extends a credential:
     * a narrowed credential must not be able to produce credentials, or it
     * walks out of its own restriction one mint at a time.
     */
    public boolean isFullAccountCredential() {
        return tokenType == TokenType.ACCESS;
    }

    /**
     * Standard user-token shape — no script-run scope fields. Matches
     * the historical 5-arg construction call-sites.
     */
    public static VanceJwtClaims user(
            String username,
            String tenantId,
            @Nullable Instant issuedAt,
            @Nullable Instant expiresAt,
            TokenType tokenType) {
        return new VanceJwtClaims(
                username, tenantId, issuedAt, expiresAt, tokenType, null, null, null, List.of(), null, null);
    }

    /**
     * Script-run shape — pins access to a single execution. Type is
     * always {@link TokenType#SCRIPT_RUN}.
     */
    public static VanceJwtClaims scriptRun(
            String username,
            String tenantId,
            @Nullable Instant issuedAt,
            @Nullable Instant expiresAt,
            String runId,
            String projectId,
            @Nullable String sessionId) {
        return new VanceJwtClaims(
                username,
                tenantId,
                issuedAt,
                expiresAt,
                TokenType.SCRIPT_RUN,
                runId,
                projectId,
                sessionId,
                List.of(),
                null,
                null);
    }

    /**
     * Integration shape — a long-lived credential narrowed by a scope
     * profile and (optionally) pinned to one project. Type is always
     * {@link TokenType#INTEGRATION}.
     *
     * <p>{@code tokenId} is mandatory: it is the registry key, and a token
     * without one cannot be revoked. There is deliberately no overload that
     * omits it.
     */
    public static VanceJwtClaims integration(
            String username,
            String tenantId,
            @Nullable Instant issuedAt,
            @Nullable Instant expiresAt,
            String tokenId,
            List<String> scopeProfiles,
            @Nullable String projectId) {
        return new VanceJwtClaims(
                username,
                tenantId,
                issuedAt,
                expiresAt,
                TokenType.INTEGRATION,
                null,
                projectId,
                null,
                scopeProfiles,
                tokenId,
                null);
    }

    /**
     * Design-preview shape — pins read access to one designer-app folder.
     * Type is always {@link TokenType#DESIGN_PREVIEW}.
     */
    public static VanceJwtClaims designPreview(
            String username,
            String tenantId,
            @Nullable Instant issuedAt,
            @Nullable Instant expiresAt,
            String projectId,
            String appFolder) {
        return new VanceJwtClaims(
                username,
                tenantId,
                issuedAt,
                expiresAt,
                TokenType.DESIGN_PREVIEW,
                null,
                projectId,
                null,
                List.of(),
                null,
                appFolder);
    }
}
