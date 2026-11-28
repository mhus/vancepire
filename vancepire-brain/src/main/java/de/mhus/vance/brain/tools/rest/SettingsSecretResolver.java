package de.mhus.vance.brain.tools.rest;

import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.settings.SecretAccessDeniedException;
import de.mhus.vance.shared.settings.SecretReferenceKeyPolicy;
import de.mhus.vance.shared.settings.SettingService;
import de.mhus.vance.shared.vault.VaultException;
import de.mhus.vance.shared.vault.VaultScope;
import de.mhus.vance.shared.vault.VaultService;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.core.SecretResolver;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Server-side {@link SecretResolver}. Substitutes {@code {{secret:…}}}
 * references in tool inputs (URLs, headers, bodies) with the matching
 * setting value from {@link SettingService}.
 *
 * <h2>Syntax</h2>
 * <pre>
 *   {{secret:&lt;key&gt;}}                      cascade lookup (default)
 *   {{secret:project:&lt;key&gt;}}              explicit project scope
 *   {{secret:tenant:&lt;key&gt;}}               explicit tenant scope ({@code _tenant} project)
 *   {{secret:user:&lt;key&gt;}}                 explicit user scope
 *   {{secret:vault:&lt;key&gt;}}                external secret manager (Infisical, …)
 * </pre>
 *
 * <p>The {@code vault:} scope reads from the external secret manager bound at
 * the invocation's scope via {@link VaultService} (fixed prefix, provider-agnostic
 * — the backing manager is decided by the {@code vault.type} setting, not the
 * reference). A {@link VaultException} — no vault bound, provider unreachable,
 * auth failure — is caught and treated like any other unresolved reference
 * (empty + WARN), so a broken vault escalates to a downstream 401 rather than
 * propagating.
 *
 * <p>Unresolved references substitute to the empty string with a
 * {@code WARN} log line — REST calls that depend on the auth header
 * will then fail with a 401, the right escalation path for the LLM.
 * One exception propagates unchanged instead, because it carries a "a human has
 * to change something" signal that the fail-closed-to-empty rule would hide:
 * {@link de.mhus.vance.shared.settings.SecretAccessDeniedException} (the
 * referenced setting is PASSWORD-typed and has to be re-typed as HIDDEN to be
 * usable here).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SettingsSecretResolver implements SecretResolver {

    /** Matches {@code {{secret:any.dotted.key}}}. Group 1 = scope-prefixed key body. */
    private static final Pattern REF = Pattern.compile("\\{\\{\\s*secret\\s*:\\s*([^}\\s]+)\\s*\\}\\}");

    /** Recognised scope prefixes (mutually exclusive). */
    private static final String SCOPE_USER = "user";

    private static final String SCOPE_TENANT = "tenant";
    private static final String SCOPE_PROJECT = "project";
    private static final String SCOPE_VAULT = "vault";

    private final SettingService settings;
    private final VaultService vaultService;
    private final SecretReferenceKeyPolicy referenceKeyPolicy;

    @Override
    public @Nullable String substitute(@Nullable String input, ToolInvocationContext ctx) {
        return substitute(input, ctx, /*connector*/ false);
    }

    @Override
    public @Nullable String substituteForConnector(@Nullable String input, ToolInvocationContext ctx) {
        return substitute(input, ctx, /*connector*/ true);
    }

    private @Nullable String substitute(@Nullable String input, ToolInvocationContext ctx, boolean connector) {
        if (input == null || input.isEmpty()) return input;
        Matcher m = REF.matcher(input);
        if (!m.find()) return input;
        StringBuilder out = new StringBuilder();
        m.reset();
        int last = 0;
        while (m.find()) {
            out.append(input, last, m.start());
            String body = m.group(1);
            String resolved = resolveOne(body, ctx, connector);
            if (resolved == null) {
                log.warn(
                        "SettingsSecretResolver: no value found for '{}' "
                                + "(tenant='{}', project='{}', process='{}', user='{}') "
                                + "— substituting empty string",
                        body,
                        ctx == null ? null : ctx.tenantId(),
                        ctx == null ? null : ctx.projectId(),
                        ctx == null ? null : ctx.processId(),
                        ctx == null ? null : ctx.userId());
                resolved = "";
            }
            out.append(resolved);
            last = m.end();
        }
        out.append(input, last, input.length());
        return out.toString();
    }

    private @Nullable String resolveOne(String body, @Nullable ToolInvocationContext ctx, boolean connector) {
        if (ctx == null || ctx.tenantId() == null || ctx.tenantId().isBlank()) {
            return null;
        }
        Scoped scoped = parseScope(body);
        if (!SCOPE_VAULT.equals(scoped.scope())) {
            // Reserved server-internal keys are off-limits to every reference,
            // whichever scope names them and whoever asks. On the connector
            // path this is the *only* guard: PASSWORD is readable there by
            // design, so the type no longer keeps a tool document from
            // pointing an Authorization header at ai.provider.*.apiKey and
            // sending it to whatever URL that same document declares.
            //
            // Not applied to `vault:` *here* — that key names an entry in the
            // vault's own namespace, and an Infisical secret that happens to be
            // called `ai.provider.openai.apiKey` is not the setting of that
            // name; denying it would be a refusal based on a coincidence of
            // spelling. The exception is only honest as long as the namespace
            // really is foreign, which stopped being true for the default
            // installation when SettingsVaultProvider became the fallback — so
            // that provider applies the very same policy to the keys it reads,
            // where they *are* setting keys. The barrier holds on both paths;
            // it just sits at the place that knows whose namespace it is.
            referenceKeyPolicy.requireReferenceReadable(scoped.key());
        }
        return switch (scoped.scope()) {
            case SCOPE_USER -> resolveUser(scoped.key(), ctx, connector);
            case SCOPE_TENANT -> resolveTenant(scoped.key(), ctx, connector);
            case SCOPE_PROJECT -> resolveProject(scoped.key(), ctx, connector);
            case SCOPE_VAULT -> resolveVault(scoped.key(), ctx);
            default -> resolveCascade(scoped.key(), ctx, connector);
        };
    }

    private @Nullable String resolveUser(String key, ToolInvocationContext ctx, boolean connector) {
        if (ctx.userId() == null || ctx.userId().isBlank()) {
            log.warn(
                    "SettingsSecretResolver: user-scope lookup '{}' requested without a userId "
                            + "in ToolInvocationContext (tenant='{}', project='{}')",
                    key,
                    ctx.tenantId(),
                    ctx.projectId());
            return null;
        }
        String pw = connector
                ? settings.getDecryptedUserPassword(ctx.tenantId(), ctx.userId(), key)
                : settings.getReferenceUserSecret(ctx.tenantId(), ctx.userId(), key);
        if (pw != null) return pw;
        // Fall back to STRING-typed user settings: non-secret metadata (a site
        // URL, an account id) goes through the same {{secret:user:…}} syntax.
        return settings.getUserStringValue(ctx.tenantId(), ctx.userId(), key);
    }

    private @Nullable String resolveTenant(String key, ToolInvocationContext ctx, boolean connector) {
        return connector
                ? settings.getDecryptedPassword(
                        ctx.tenantId(), SettingService.SCOPE_PROJECT, HomeBootstrapService.TENANT_PROJECT_NAME, key)
                : settings.getReferenceSecret(
                        ctx.tenantId(), SettingService.SCOPE_PROJECT, HomeBootstrapService.TENANT_PROJECT_NAME, key);
    }

    private @Nullable String resolveProject(String key, ToolInvocationContext ctx, boolean connector) {
        if (ctx.projectId() == null || ctx.projectId().isBlank()) {
            return null;
        }
        return connector
                ? settings.getDecryptedPassword(ctx.tenantId(), SettingService.SCOPE_PROJECT, ctx.projectId(), key)
                : settings.getReferenceSecret(ctx.tenantId(), SettingService.SCOPE_PROJECT, ctx.projectId(), key);
    }

    private @Nullable String resolveCascade(String key, ToolInvocationContext ctx, boolean connector) {
        return connector
                ? settings.getDecryptedPasswordCascade(ctx.tenantId(), ctx.projectId(), ctx.processId(), key)
                : settings.getReferenceSecretCascade(ctx.tenantId(), ctx.projectId(), ctx.processId(), key);
    }

    /**
     * {@code SecretAccessDeniedException} is intentionally not caught: with the
     * settings-backed vault as the default provider, a {@code vault:} reference
     * can land on a {@code PASSWORD}-typed setting, and that has to surface as
     * the named "re-type it to HIDDEN" failure just like the {@code project:} /
     * {@code tenant:} / {@code user:} scopes do. Only transport-ish
     * {@link VaultException}s fail closed to empty.
     */
    private @Nullable String resolveVault(String key, ToolInvocationContext ctx) {
        try {
            return vaultService.readSecret(new VaultScope(ctx.tenantId(), ctx.userId(), ctx.projectId()), key);
        } catch (VaultException e) {
            // Fail closed like any other unresolved secret: returning null makes
            // the outer loop substitute empty (+ WARN) and the dependent call
            // escalates to a 401. The cause detail goes to trace so we don't
            // double-warn — the outer loop already logs the unresolved reference.
            log.trace(
                    "SettingsSecretResolver: vault lookup '{}' failed " + "(tenant='{}', project='{}', user='{}'): {}",
                    key,
                    ctx.tenantId(),
                    ctx.projectId(),
                    ctx.userId(),
                    e.getMessage());
            return null;
        }
    }

    /** Split {@code "user:my.api.token"} → ({@code user}, {@code my.api.token}). */
    private static Scoped parseScope(String body) {
        int colon = body.indexOf(':');
        if (colon < 0) {
            return new Scoped("", body);
        }
        String prefix = body.substring(0, colon);
        if (!isScopePrefix(prefix)) {
            // Not a known scope prefix — treat the whole thing as a key.
            // This keeps backward compatibility with keys that happen to
            // contain a colon (currently none, but defensive).
            return new Scoped("", body);
        }
        return new Scoped(prefix, body.substring(colon + 1));
    }

    private static boolean isScopePrefix(String s) {
        return SCOPE_USER.equals(s) || SCOPE_TENANT.equals(s) || SCOPE_PROJECT.equals(s) || SCOPE_VAULT.equals(s);
    }

    private record Scoped(String scope, String key) {}
}
