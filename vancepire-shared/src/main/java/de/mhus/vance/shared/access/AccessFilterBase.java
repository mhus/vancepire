package de.mhus.vance.shared.access;

import de.mhus.vance.shared.jwt.JwtService;
import de.mhus.vance.shared.jwt.TokenType;
import de.mhus.vance.shared.jwt.VanceJwtClaims;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Base servlet filter that verifies {@code Authorization: Bearer &lt;jwt&gt;} on
 * every request and attaches the verified claims as request attributes.
 *
 * <p>Token resolution order: {@code Authorization: Bearer &lt;jwt&gt;} header first
 * (CLI and native clients), then the {@code HttpOnly} {@code vance_access} cookie
 * the Web-UI login controller sets (so JavaScript never holds the token), then —
 * only for endpoints that opt in via {@link #allowsQueryToken} — a query-parameter
 * token. For the WebSocket endpoint the filter runs during the HTTP upgrade
 * request, before the handshake interceptor; the interceptor simply reads
 * {@link #ATTR_CLAIMS} from the request.
 *
 * <p>Concrete subclasses decide which paths require authentication by
 * implementing {@link #shouldRequireAuthentication(String, String)}.
 *
 * <p>Request attributes set on success:
 * <ul>
 *   <li>{@link #ATTR_AUTHENTICATED} — {@code Boolean}</li>
 *   <li>{@link #ATTR_USERNAME}      — {@code String}, from {@code sub}</li>
 *   <li>{@link #ATTR_TENANT_ID}     — {@code String}, from {@code tid}</li>
 *   <li>{@link #ATTR_CLAIMS}        — {@link VanceJwtClaims}</li>
 * </ul>
 */
@Slf4j
public abstract class AccessFilterBase extends OncePerRequestFilter {

    public static final String ATTR_AUTHENTICATED = "vance.access.authenticated";
    public static final String ATTR_USERNAME = "vance.access.username";
    public static final String ATTR_TENANT_ID = "vance.access.tenantId";
    public static final String ATTR_CLAIMS = "vance.access.claims";

    /**
     * The authenticated username on this request, or {@code null} when there
     * is none.
     *
     * <p>Exists so that "who is doing this" has <em>one</em> spelling. Several
     * controllers already read {@link #ATTR_USERNAME} by hand to build an
     * actor; each copy is a chance to get the attribute name wrong or to turn a
     * missing user into an empty string that then travels into an audit row.
     * Deliberately nullable rather than throwing: an actor is a fact to record,
     * not an authorization decision — that has already happened by the time
     * anyone asks this.
     */
    public static @org.jspecify.annotations.Nullable String usernameOrNull(
            jakarta.servlet.http.HttpServletRequest request) {
        Object value = request.getAttribute(ATTR_USERNAME);
        return value instanceof String s && !s.isBlank() ? s : null;
    }

    private static final String BEARER_PREFIX = "Bearer ";

    private final JwtService jwtService;

    protected AccessFilterBase(JwtService jwtService) {
        this.jwtService = jwtService;
    }

    /**
     * Whether the given request path/method requires a valid bearer token.
     * Return {@code false} to let the request through unauthenticated
     * (e.g. for {@code /actuator/**} or a future {@code /api/auth/login}).
     */
    protected abstract boolean shouldRequireAuthentication(String requestUri, String method);

    /**
     * Whether the given request path/method may authenticate via a
     * {@code ?token=<jwt>} query parameter as a fallback when the
     * {@code Authorization} header is missing.
     *
     * <p>Default {@code false} — only the {@code Authorization}
     * header is accepted. Concrete filters open this for specific
     * routes where {@code <img src>} / {@code <a href>} can't set
     * a header (typically GET-only content streaming endpoints).
     *
     * <p>Caveats when enabling: tokens land in browser history /
     * server access logs / referer headers. Use only for short-lived
     * GETs where the threat model accepts that.
     */
    protected boolean allowsQueryToken(String requestUri, String method) {
        return false;
    }

    /**
     * Hook for subclass-specific claim validation after signature has been verified.
     * Gets the request so subclasses can cross-check against the target path
     * (e.g. a tenant in the URL must match the tenant in the JWT).
     *
     * <p>Default accepts everything.
     */
    protected boolean isClaimsAcceptable(VanceJwtClaims claims, HttpServletRequest request) {
        return true;
    }

    /**
     * Hook deciding which {@link TokenType} values are bearer-acceptable
     * on regular API requests. Default: only {@link TokenType#ACCESS}.
     *
     * <p>{@link TokenType#REFRESH} is always rejected here — refresh tokens
     * are credentials for the mint endpoint and never grant API access.
     * Subclasses can extend the accept-set (e.g. brain accepts
     * {@link TokenType#SCRIPT_RUN} via {@code BrainAccessFilter}); the
     * extra validation (loopback origin, registry-status check) goes into
     * {@link #isClaimsAcceptable(VanceJwtClaims, HttpServletRequest)}.
     */
    protected boolean isTokenTypeAcceptable(TokenType type) {
        return type == TokenType.ACCESS;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {

        if ("OPTIONS".equals(request.getMethod())) {
            filterChain.doFilter(request, response);
            return;
        }

        VanceJwtClaims claims = resolveClaims(request);
        boolean authenticated = claims != null;

        if (authenticated) {
            request.setAttribute(ATTR_AUTHENTICATED, Boolean.TRUE);
            request.setAttribute(ATTR_USERNAME, claims.username());
            request.setAttribute(ATTR_TENANT_ID, claims.tenantId());
            request.setAttribute(ATTR_CLAIMS, claims);
        } else {
            request.setAttribute(ATTR_AUTHENTICATED, Boolean.FALSE);
        }

        if (!authenticated && shouldRequireAuthentication(request.getRequestURI(), request.getMethod())) {
            log.debug("Rejecting {} {} — no valid bearer token", request.getMethod(), request.getRequestURI());
            writeUnauthorized(response, null);
            return;
        }

        filterChain.doFilter(request, response);
    }

    private @Nullable VanceJwtClaims resolveClaims(HttpServletRequest request) {
        String token = extractBearer(request);
        if (token == null) {
            // Web UI fallback: the SPA stores its access JWT in the
            // {@code vance_access} {@code HttpOnly} cookie set by the
            // login controller, so JavaScript never holds the token.
            // The browser attaches the cookie automatically on every
            // same-origin request — accepting it here completes the
            // cookie-based session loop.
            token = extractAccessCookie(request);
        }
        if (token == null && allowsQueryToken(request.getRequestURI(), request.getMethod())) {
            token = extractQueryToken(request);
        }
        if (token == null) {
            return null;
        }
        VanceJwtClaims claims = jwtService.validateToken(token).orElse(null);
        if (claims == null) {
            log.debug("Bearer token did not pass JWT verification for {}", request.getRequestURI());
            return null;
        }
        if (claims.tokenType() == TokenType.REFRESH) {
            // Refresh tokens are credentials for the token-mint endpoint
            // only — they must never authenticate API requests. The
            // mint endpoint sits behind shouldRequireAuthentication=false
            // and validates the refresh token itself.
            log.debug(
                    "Refresh token rejected as bearer for {} (user='{}' tenant='{}')",
                    request.getRequestURI(),
                    claims.username(),
                    claims.tenantId());
            return null;
        }
        if (!isTokenTypeAcceptable(claims.tokenType())) {
            log.debug(
                    "Token type {} rejected as bearer for {} (user='{}' tenant='{}')",
                    claims.tokenType(),
                    request.getRequestURI(),
                    claims.username(),
                    claims.tenantId());
            return null;
        }
        if (!isClaimsAcceptable(claims, request)) {
            log.debug(
                    "Claims rejected by subclass for {} (user='{}' tenant='{}')",
                    request.getRequestURI(),
                    claims.username(),
                    claims.tenantId());
            return null;
        }
        return claims;
    }

    private static @Nullable String extractBearer(HttpServletRequest request) {
        String header = request.getHeader("Authorization");
        if (header == null || !header.startsWith(BEARER_PREFIX)) {
            return null;
        }
        String token = header.substring(BEARER_PREFIX.length()).trim();
        return token.isEmpty() ? null : token;
    }

    private static @Nullable String extractQueryToken(HttpServletRequest request) {
        String token = request.getParameter("token");
        return token == null || token.isBlank() ? null : token.trim();
    }

    private static @Nullable String extractAccessCookie(HttpServletRequest request) {
        Cookie[] cookies = request.getCookies();
        if (cookies == null) return null;
        for (Cookie cookie : cookies) {
            if (!WebUiCookies.ACCESS.equals(cookie.getName())) continue;
            String value = cookie.getValue();
            if (value == null || value.isBlank()) return null;
            return value.trim();
        }
        return null;
    }

    private static void writeUnauthorized(HttpServletResponse response, @Nullable String challenge) throws IOException {
        response.setStatus(HttpServletResponse.SC_UNAUTHORIZED);
        if (challenge != null) {
            response.setHeader("WWW-Authenticate", challenge);
        }
        response.setContentType("text/plain; charset=UTF-8");
        response.getWriter().write("401 Unauthorized\n");
    }
}
