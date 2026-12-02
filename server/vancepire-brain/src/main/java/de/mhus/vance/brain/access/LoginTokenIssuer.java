package de.mhus.vance.brain.access;

import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.jwt.JwtService;
import de.mhus.vance.shared.jwt.TokenType;
import de.mhus.vance.shared.user.UserService;
import java.time.Duration;
import java.time.Instant;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Mints the credentials of a successful login ({@link AccessController}): home
 * bootstrap, ACCESS token, optional REFRESH token.
 *
 * <p>Authentication is the caller's job; this only issues.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class LoginTokenIssuer {

    /** Lifetime of an ACCESS token. */
    public static final Duration TOKEN_LIFETIME = Duration.ofHours(24);

    /**
     * Refresh-token lifetime. Long enough that a daily-active user
     * never re-types their password under normal circumstances, short
     * enough that a leaked refresh token decays on its own without
     * server-side revocation infrastructure.
     */
    public static final Duration REFRESH_TOKEN_LIFETIME = Duration.ofDays(30);

    private final JwtService jwtService;
    private final HomeBootstrapService homeBootstrapService;
    private final UserService userService;

    /** What a login hands out. */
    public record Issued(
            String accessToken,
            Instant accessExpiresAt,
            @Nullable String refreshToken,
            @Nullable Instant refreshExpiresAt) {}

    public Issued issue(String tenant, String username, boolean withRefreshToken) {
        // First-login Hub bootstrap: ensures the per-user vance-<login>
        // SYSTEM project (and the tenant-level Home group) exist before
        // the client opens a hub session. Idempotent — a no-op on
        // every subsequent login. Failure logs and re-throws; we'd
        // rather block the login than mint a token for a user whose
        // hub can't be opened.
        homeBootstrapService.ensureHome(tenant, username);
        // Tenant-wide _tenant system project — holds the override layer
        // for tenant-level documents/prompts/memory. Idempotent and cheap.
        homeBootstrapService.ensureTenantProject(tenant);

        // The one place every login ends, so the moment of the last sign-in is
        // recorded here and nowhere else.
        userService.recordLogin(tenant, username);

        Instant now = Instant.now();
        Instant expiresAt = now.plus(TOKEN_LIFETIME);
        String token = jwtService.createToken(tenant, username, expiresAt, TokenType.ACCESS);
        if (!withRefreshToken) {
            log.info("Issued JWT tenant='{}' user='{}' expiresAt={}", tenant, username, expiresAt);
            return new Issued(token, expiresAt, null, null);
        }
        Instant refreshExpiresAt = now.plus(REFRESH_TOKEN_LIFETIME);
        String refreshToken = jwtService.createToken(tenant, username, refreshExpiresAt, TokenType.REFRESH);
        log.info(
                "Issued JWT + refresh tenant='{}' user='{}' expiresAt={} refreshExpiresAt={}",
                tenant,
                username,
                expiresAt,
                refreshExpiresAt);
        return new Issued(token, expiresAt, refreshToken, refreshExpiresAt);
    }

    /** Re-mints an ACCESS token for a still-valid session ({@code POST /refresh}). */
    public Issued reissueAccess(String tenant, String username) {
        // A session that is still being refreshed belongs to a user who is still there.
        userService.recordLogin(tenant, username);
        Instant expiresAt = Instant.now().plus(TOKEN_LIFETIME);
        String token = jwtService.createToken(tenant, username, expiresAt, TokenType.ACCESS);
        return new Issued(token, expiresAt, null, null);
    }
}
