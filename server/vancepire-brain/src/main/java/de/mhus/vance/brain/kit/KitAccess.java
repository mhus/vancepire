package de.mhus.vance.brain.kit;

import org.jspecify.annotations.Nullable;

/**
 * Who is fetching a kit, with what, and for what.
 *
 * <p>Replaces the bare {@code (tenantId, token)} pair that used to travel
 * through the resolve chain. It is one parameter fewer at every call site,
 * and it carries the piece that pair could not: which store account this
 * installation is signed in to.
 *
 * <p>That account is what {@link KitLicenseGate} compares a delivered
 * kit's {@code licensedTo} against. It is deliberately not the tenant —
 * a purchase belongs to a person, who may be signed in on several brains,
 * and a tenant name is a local label anyone can choose. Spec:
 * {@code planning/kit-store.md} §3 S2.
 *
 * @param tenantId whose source configuration applies — a url may be
 *        reachable for one tenant and unconfigured for another
 * @param projectId which project the kit is being fetched for, or null
 *        on paths that are not installing into one (export, tests). A
 *        source that assembles per project needs it, and a source that
 *        merely serves files can log it; either way it is part of „who
 *        is fetching" and not of the credential.
 * @param token credential for the fetch: a bearer token for a library, a
 *        personal access token for a private git repository
 * @param storeAccount the linked store account, or null when this
 *        installation is signed in to none
 * @param actor username on whose behalf this fetch happens, or null for
 *        internal work with no person behind it (bootstrap, a scheduled
 *        reapply). Needed because one source type is <em>inside</em> this
 *        deployment: a {@link de.mhus.vance.api.kit.KitSourceType#PROJECT}
 *        source hands over another project's documents and settings, and
 *        whether that is allowed is a question about a person, not about a
 *        credential. Every other type answers it with a token.
 *
 *        <p>A null actor resolves to {@link
 *        de.mhus.vance.shared.permission.SecurityContext#SYSTEM} via
 *        {@code SecurityContextFactory.forToolSubject} — the established
 *        convention for exactly this case, and worth stating plainly: an
 *        internal path is trusted, so it may read any project. Nothing on a
 *        user-facing surface reaches the loader without an actor.
 * @param copySecrets whether the source may hand over the credentials its
 *        manifest declares. Only a {@link
 *        de.mhus.vance.api.kit.KitSourceType#PROJECT} source consults it —
 *        for every other type the answer is the vault passphrase, and there
 *        is nothing left to decide here.
 *
 *        <p><b>Default on</b>, which is the opposite of the project-copy
 *        default and deliberately so: a copy sweeps whatever a project
 *        happens to hold, while a kit manifest's {@code settings:} list is an
 *        author's explicit statement that this key is part of the kit. A kit
 *        that declares its SMTP password means to ship it, and dropping it
 *        silently leaves an installation that does not work with nobody able
 *        to say why.
 */
public record KitAccess(
        String tenantId,
        @Nullable String projectId,
        @Nullable String token,
        @Nullable String storeAccount,
        @Nullable String actor,
        boolean copySecrets) {

    /** For paths that never touch a remote source — export, local folders, tests. */
    public static KitAccess of(String tenantId) {
        return of(tenantId, null);
    }

    /**
     * A fetch for one project, with everything optional left out.
     *
     * <p>The canonical way to build one: with several nullable strings a reader
     * cannot tell the positional arguments apart, and every new field would
     * otherwise touch every call site. Add what is needed with the
     * {@code with…} methods.
     */
    public static KitAccess of(String tenantId, @Nullable String projectId) {
        return new KitAccess(tenantId, projectId, null, null, null, true);
    }

    /** Same access, different credential — used where a caller supplies its own token. */
    public KitAccess withToken(@Nullable String other) {
        return new KitAccess(tenantId, projectId, other, storeAccount, actor, copySecrets);
    }

    /** Same access, aimed at a project — for callers that learn it separately. */
    public KitAccess forProject(@Nullable String other) {
        return new KitAccess(tenantId, other, token, storeAccount, actor, copySecrets);
    }

    /** Same access, signed in to a store account. */
    public KitAccess withStoreAccount(@Nullable String other) {
        return new KitAccess(tenantId, projectId, token, other, actor, copySecrets);
    }

    /** Same access, naming the person on whose behalf it happens. */
    public KitAccess withActor(@Nullable String other) {
        return new KitAccess(tenantId, projectId, token, storeAccount, other, copySecrets);
    }

    /** Same access, told whether the source may hand over its credentials. */
    public KitAccess withCopySecrets(boolean other) {
        return new KitAccess(tenantId, projectId, token, storeAccount, actor, other);
    }
}
