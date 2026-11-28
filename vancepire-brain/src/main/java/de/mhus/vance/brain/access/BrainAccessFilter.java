package de.mhus.vance.brain.access;

import de.mhus.vance.shared.access.AccessFilterBase;
import de.mhus.vance.shared.jwt.JwtService;
import de.mhus.vance.shared.jwt.TokenType;
import de.mhus.vance.shared.jwt.VanceJwtClaims;
import jakarta.servlet.http.HttpServletRequest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * Access filter for the Brain.
 *
 * <p>All tenant-scoped endpoints live under {@code /brain/{tenant}/...}. The
 * filter enforces two things uniformly:
 * <ol>
 *   <li>A valid bearer JWT is required (except {@code /actuator/**} and the
 *       token-mint endpoint, which cannot by definition).</li>
 *   <li>The tenant in the URL must match the {@code tid} claim in the JWT —
 *       i.e. a user authenticated for tenant A cannot reach
 *       {@code /brain/B/...}.</li>
 * </ol>
 */
@Component
@Slf4j
public class BrainAccessFilter extends AccessFilterBase {

    /** {@code POST /brain/{tenant}/access/{username}} — open (client has no token yet). */
    private static final Pattern TOKEN_MINT_PATH = Pattern.compile("^/brain/[^/]+/access/[^/]+/?$");

    /**
     * {@code POST /brain/{tenant}/logout} — open. Logout must succeed
     * even when the access cookie has already expired, otherwise users
     * get stuck in a state where the browser still has stale cookies
     * but no way to clear them.
     */
    private static final Pattern LOGOUT_PATH = Pattern.compile("^/brain/[^/]+/logout/?$");

    /** Any tenant-scoped path: captures the tenant name in group 1. */
    private static final Pattern BRAIN_TENANT_PATH = Pattern.compile("^/brain/([^/]+)(?:/.*)?$");

    /**
     * Document-content streaming endpoint. The web UI renders this
     * URL inside {@code <img src>}, {@code <iframe src>} and
     * {@code <a href download>} — none of which can carry an
     * {@code Authorization} header. Allow {@code ?token=<jwt>} as a
     * fallback for GET-only access here, scoped tightly to this
     * route so the security trade-off (token in URL → access logs,
     * referer headers, history) stays minimal.
     */
    private static final Pattern DOCUMENT_CONTENT_PATH = Pattern.compile("^/brain/[^/]+/documents/[^/]+/content/?$");

    /**
     * WebSocket upgrade endpoint. The browser {@code WebSocket()} API
     * cannot attach an {@code Authorization} header, so web clients
     * pass the JWT as {@code ?token=}. Same caveat as the document
     * route: token will appear in access logs of the upgrade request.
     * Acceptable here because the JWT is short-lived and the WS
     * connection itself authenticates by socket identity afterwards.
     */
    private static final Pattern WS_UPGRADE_PATH = Pattern.compile("^/brain/[^/]+/ws/?$");

    /**
     * External event-trigger endpoint —
     * {@code /brain/{tenant}/event/{project}/{event}}. External
     * callers (webhooks, CI, IoT) don't hold a JWT; auth is performed
     * inside {@link de.mhus.vance.brain.ursaeventtrigger.UrsaEventService}
     * against the YAML-configured bearer token. The filter bypass is
     * scoped tightly to this exact path shape so unrelated
     * {@code /brain/{tenant}/event/...} typos don't accidentally
     * open up.
     */
    private static final Pattern EVENT_TRIGGER_PATH = Pattern.compile("^/brain/[^/]+/event/[^/]+/[^/]+/?$");

    private final ScriptRunAuthService scriptRunAuthService;
    private final IntegrationTokenAuthService integrationTokenAuthService;

    public BrainAccessFilter(
            JwtService jwtService,
            ScriptRunAuthService scriptRunAuthService,
            IntegrationTokenAuthService integrationTokenAuthService) {
        super(jwtService);
        this.scriptRunAuthService = scriptRunAuthService;
        this.integrationTokenAuthService = integrationTokenAuthService;
    }

    @Override
    protected boolean shouldRequireAuthentication(String requestUri, String method) {
        if (requestUri.startsWith("/actuator/")) {
            return false;
        }
        if (requestUri.startsWith("/face/")) {
            // Face-bootstrap discovery endpoints (addon list, future
            // manifest, ...) — the browser hits these before the user
            // is logged in, so they must be reachable without a JWT.
            // The data behind /face/ is intentionally system-wide
            // and non-sensitive (addon names + source paths).
            return false;
        }
        if (TOKEN_MINT_PATH.matcher(requestUri).matches()) {
            return false;
        }
        if (LOGOUT_PATH.matcher(requestUri).matches()) {
            return false;
        }
        if (EVENT_TRIGGER_PATH.matcher(requestUri).matches()) {
            // External callers don't have a JWT — the UrsaEventService
            // performs its own bearer-token check based on the
            // event's YAML config.
            return false;
        }
        return true;
    }

    @Override
    protected boolean allowsQueryToken(String requestUri, String method) {
        if (!"GET".equals(method)) {
            return false;
        }
        // Document-content streaming and WebSocket upgrade — both routes
        // can't carry an Authorization header from the browser.
        return DOCUMENT_CONTENT_PATH.matcher(requestUri).matches()
                || WS_UPGRADE_PATH.matcher(requestUri).matches();
    }

    @Override
    protected boolean isTokenTypeAcceptable(TokenType type) {
        // SCRIPT_RUN tokens are loopback-bound and registry-gated —
        // ScriptRunAuthService does the extra checks in isClaimsAcceptable.
        // INTEGRATION tokens are profile- and registry-gated the same way,
        // via IntegrationTokenAuthService.
        return type == TokenType.ACCESS || type == TokenType.SCRIPT_RUN || type == TokenType.INTEGRATION;
    }

    @Override
    protected boolean isClaimsAcceptable(VanceJwtClaims claims, HttpServletRequest request) {
        String uri = request.getRequestURI();
        Matcher matcher = BRAIN_TENANT_PATH.matcher(uri);
        if (!matcher.matches()) {
            // Non-tenant-scoped paths — there is no tenant to cross-check, and
            // no narrowing that could be checked either: profiles and project
            // pins are expressed relative to /brain/{tenant}. So only the plain
            // login token passes here; every attenuated credential
            // (INTEGRATION, SCRIPT_RUN) is refused rather than waved through
            // unchecked.
            if (claims.tokenType() != TokenType.ACCESS) {
                log.debug(
                        "{} token rejected on non-tenant path '{}' (user='{}')",
                        claims.tokenType(),
                        uri,
                        claims.username());
                return false;
            }
            return true;
        }
        String pathTenant = matcher.group(1);
        if (!pathTenant.equals(claims.tenantId())) {
            log.debug("Tenant mismatch: path='{}' jwt='{}' on {}", pathTenant, claims.tenantId(), uri);
            return false;
        }
        if (claims.tokenType() == TokenType.SCRIPT_RUN) {
            return scriptRunAuthService.isAcceptable(claims, request);
        }
        if (claims.tokenType() == TokenType.INTEGRATION) {
            return integrationTokenAuthService.isAcceptable(claims, request);
        }
        return true;
    }
}
