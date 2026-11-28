package de.mhus.vance.brain.ai;

/** What a tenant may add to the bundled model catalog; see {@link SettingTenantModelSource}. */
public interface TenantModelSource {

    /**
     * Whether the tenant's own model documents (tenant and project layers of the catalog) take
     * part in the catalog. {@code false} confines the tenant to the bundled catalog: its own
     * models and provider sidecars are ignored when the view is built.
     */
    boolean ownModelsAllowed(String tenantId);

    /** Every tenant may bring its own models. */
    static TenantModelSource allowAll() {
        return tenantId -> true;
    }
}
