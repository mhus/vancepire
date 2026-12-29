package de.mhus.vance.brain.ai;

import de.mhus.vance.api.insights.ModelCatalogLayer;
import de.mhus.vance.brain.ai.audio.AuModelInfo;
import de.mhus.vance.brain.ai.audio.MusicModelInfo;
import de.mhus.vance.brain.ai.audio.SttModelInfo;
import de.mhus.vance.brain.ai.audio.TtsModelInfo;
import de.mhus.vance.brain.ai.decision.DecisionModelInfo;
import de.mhus.vance.brain.ai.image.ImageModelInfo;
import de.mhus.vance.brain.resources.BundledResourceFile;
import de.mhus.vance.brain.resources.ClasspathResourceSource;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.home.HomeBootstrapService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

/**
 * Catalog of {@link ModelInfo} entries indexed by {@code (providerInstance,
 * modelName)}. Each model is a separate YAML document under
 * {@code _vance/model/<providerInstance>/<filenameSlug>.yaml}; provider
 * metadata sits beside it as {@code _provider.yaml}. The bundled layer
 * mirrors the same structure under classpath
 * {@code vance-defaults/_vance/model/...}.
 *
 * <p>Override cascade (outermost → innermost, innermost wins per
 * field):
 *
 * <ol>
 *   <li>Bundled (classpath)</li>
 *   <li>System tenant ({@code _vance / _tenant})</li>
 *   <li>Per-tenant default project ({@code <tenant> / _tenant})</li>
 *   <li>Per-project ({@code <tenant> / <project>}) when the lookup
 *       carries a {@code projectId} that isn't {@code _tenant}</li>
 * </ol>
 *
 * <p>Merge is <b>deep per field</b>: an override only carries the
 * fields it changes; everything else inherits from the next outer
 * layer. Lists (e.g. {@code capabilities}) are replaced as a whole —
 * owners must be able to <i>remove</i> a capability, not just append.
 *
 * <h2>Wire-name encoding</h2>
 * Model wire-names with {@code '/'} (HF-style: {@code
 * google/gemma-4-31B-it}) are encoded by nesting the YAML file under
 * matching subdirectories — the relative path under the provider
 * directory <i>is</i> the wire name. Names with {@code ':'} (Ollama
 * tags: {@code qwen3:30b}) carry an explicit {@code wireName: "..."}
 * field at the top of the YAML; the filename then uses a
 * filesystem-safe slug.
 *
 * <h2>Cache lifecycle — atomic snapshot</h2>
 * The full merged catalog is built once at boot, then refreshed every
 * 30 minutes plus on-demand via {@link #refresh()}. Each refresh
 * builds a new {@link Snapshot} on a worker thread, then publishes it
 * with a single volatile write — readers never see a half-built
 * catalog. There is intentionally <b>no</b> {@code DocumentChangedEvent}
 * listener: model catalogs change on the scale of days, not seconds.
 *
 * <p>Unknown {@code (provider, modelName)} pairs resolve via
 * {@link #lookupOrDefault} to a conservative fallback (8K context, 4K
 * output) and a WARN log line so the gap is visible.
 */
@Service
@Slf4j
public class ModelCatalog {

    /** Document path prefix every <b>manual</b> (operator-managed) model + provider YAML sits under. */
    public static final String MODEL_PATH_PREFIX = "_vance/model/";

    /**
     * Document path prefix every <b>auto</b>-discovered model YAML
     * sits under. Written by {@code ModelDiscoveryService}; never
     * touched by hand. Within one scope, manual fields always beat
     * auto fields at lookup time — operators own the prices,
     * discovery owns the inventory.
     */
    public static final String AUTO_MODEL_PATH_PREFIX = "_vance/model-auto/";

    /** Reserved tenant id whose {@code _tenant} project is the global override layer. */
    static final String SYSTEM_TENANT = "_vance";

    /**
     * Filename of the provider-metadata sidecar (one per provider
     * directory). The leading underscore reserves the name so it can't
     * collide with a model called {@code provider}.
     */
    private static final String PROVIDER_FILE = "_provider.yaml";

    private static final Pattern PROVIDER_NAME_RE = Pattern.compile("[a-z0-9._-]+");
    private static final Pattern FILE_SLUG_RE = Pattern.compile("[A-Za-z0-9._-]+");

    private static final ModelInfo FALLBACK_TEMPLATE = new ModelInfo(
            "?",
            "?",
            8192,
            4096,
            ModelSize.LARGE,
            Set.of(),
            ModelInfo.DEFAULT_TIMEOUT_SECONDS,
            ModelInfo.DEFAULT_ACTION_LOOP_CORRECTIONS,
            false,
            /*messageParser*/ null,
            /*pricing*/ null,
            OutputTokenParam.MAX_TOKENS,
            /*unsupportedParams*/ Set.of(),
            /*reasoningEffortWhenOff*/ null);

    private final DocumentService documentService;
    private final ModelQuirks modelQuirks;
    private final TenantModelSource tenantSource;

    private static final String RESOURCE_SECTION = "model";

    /** Atomic-swap target — readers see a fully-built snapshot or the previous one. */
    private volatile Snapshot snapshot = Snapshot.empty();

    /** Every tenant may bring its own models — what runs without the setting store. */
    public ModelCatalog(DocumentService documentService, ModelQuirks modelQuirks) {
        this(documentService, modelQuirks, TenantModelSource.allowAll());
    }

    @Autowired
    public ModelCatalog(DocumentService documentService, ModelQuirks modelQuirks, TenantModelSource tenantSource) {
        this.documentService = documentService;
        this.modelQuirks = modelQuirks;
        this.tenantSource = tenantSource;
        try {
            // Eager initial load — covers both Spring-managed boot and
            // direct test construction. A Mongo glitch can't keep the
            // brain from booting; the scheduled refresh will retry.
            refresh();
        } catch (RuntimeException e) {
            log.error("ModelCatalog: initial refresh failed — catalog stays empty until next refresh", e);
        }
    }

    /**
     * Scheduled refresh. Default 30 minutes; tunable via
     * {@code vance.model-catalog.refresh.interval}. Misfires are
     * harmless — the next refresh will pick up the latest state.
     */
    @Scheduled(fixedDelayString = "${vance.model-catalog.refresh.interval:PT30M}", initialDelayString = "PT30M")
    public void scheduledRefresh() {
        try {
            refresh();
        } catch (RuntimeException e) {
            log.error("ModelCatalog: scheduled refresh failed — keeping previous snapshot", e);
        }
    }

    /**
     * Build a fresh snapshot from classpath + Mongo and publish it
     * atomically. Returns counters that the admin REST endpoint
     * surfaces to operators. Synchronized so two refreshes cannot publish
     * out of order.
     */
    public synchronized RefreshResult refresh() {
        Instant start = Instant.now();
        Snapshot built = buildSnapshot(readBundledLayer(new ClasspathResourceSource().load(RESOURCE_SECTION)));
        snapshot = built;
        Duration elapsed = Duration.between(start, Instant.now());
        int overrideScopes = built.uniqueScopeCount();
        log.info(
                "ModelCatalog: refreshed in {} ms — {} bundled, {} override scopes "
                        + "({} manual + {} auto), {} providers",
                elapsed.toMillis(),
                countModels(built.bundled),
                overrideScopes,
                built.perScopeManual.size(),
                built.perScopeAuto.size(),
                countProviders(built.bundled));
        return new RefreshResult(
                Instant.now(),
                countModels(built.bundled),
                countProviders(built.bundled),
                overrideScopes,
                elapsed.toMillis());
    }

    // ──────────────────── Scoped lookups (preferred) ────────────────────

    /**
     * Whether the tenant may bring its own models and endpoints; {@code false} confines it to the
     * bundled catalog (see {@link TenantModelSource#ownModelsAllowed}).
     */
    public boolean ownModelsAllowed(String tenantId) {
        return tenantSource.ownModelsAllowed(tenantId);
    }

    public Optional<ModelInfo> lookup(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        if (provider == null || modelName == null) {
            return Optional.empty();
        }
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        Map<String, Object> spec = view.get(key(provider, modelName));
        if (spec == null || !isChatKind(spec)) {
            return Optional.empty();
        }
        return Optional.of(buildInfo(provider, modelName, spec, providerSpec(tenantId, projectId, provider)));
    }

    public Optional<ImageModelInfo> lookupImage(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        if (provider == null || modelName == null) {
            return Optional.empty();
        }
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        Map<String, Object> spec = view.get(key(provider, modelName));
        if (spec == null || !isImageKind(spec)) {
            return Optional.empty();
        }
        return Optional.of(buildImageInfo(provider, modelName, spec));
    }

    public Optional<TtsModelInfo> lookupTts(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        if (provider == null || modelName == null) {
            return Optional.empty();
        }
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        Map<String, Object> spec = view.get(key(provider, modelName));
        if (spec == null || !isKind(spec, "tts")) {
            return Optional.empty();
        }
        return Optional.of(buildTtsInfo(provider, modelName, spec));
    }

    public Optional<SttModelInfo> lookupStt(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        if (provider == null || modelName == null) {
            return Optional.empty();
        }
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        Map<String, Object> spec = view.get(key(provider, modelName));
        if (spec == null || !isKind(spec, "stt")) {
            return Optional.empty();
        }
        return Optional.of(buildSttInfo(provider, modelName, spec));
    }

    public Optional<MusicModelInfo> lookupMusic(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        if (provider == null || modelName == null) {
            return Optional.empty();
        }
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        Map<String, Object> spec = view.get(key(provider, modelName));
        if (spec == null || !isKind(spec, "music")) {
            return Optional.empty();
        }
        return Optional.of(buildMusicInfo(provider, modelName, spec));
    }

    /**
     * Audio-understanding counterpart of {@link #lookupStt} — only
     * {@code kind: au} entries answer. Kept disjunct from chat docs on
     * purpose: one model id is one catalog key, so an {@code au} doc
     * must reference an audio-native model that carries no chat doc,
     * or a chat override would silently replace it (see
     * planning/archive/audio-analyze.md §4.2).
     */
    public Optional<AuModelInfo> lookupAu(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        if (provider == null || modelName == null) {
            return Optional.empty();
        }
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        Map<String, Object> spec = view.get(key(provider, modelName));
        if (spec == null || !isKind(spec, "au")) {
            return Optional.empty();
        }
        return Optional.of(buildAuInfo(provider, modelName, spec));
    }

    /**
     * Decision-model lookup — only {@code kind: decision} entries answer
     * (Zem, System-One models). Decision models have no chat wire and no
     * chat twin, so the {@code au}-style key collision does not arise.
     */
    public Optional<DecisionModelInfo> lookupDecision(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        if (provider == null || modelName == null) {
            return Optional.empty();
        }
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        Map<String, Object> spec = view.get(key(provider, modelName));
        if (spec == null || !isKind(spec, "decision")) {
            return Optional.empty();
        }
        return Optional.of(buildDecisionInfo(provider, modelName, spec));
    }

    public ModelInfo lookupOrDefault(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        return lookup(tenantId, projectId, provider, modelName)
                .orElseGet(() -> fallback(tenantId, projectId, provider, modelName));
    }

    /** Cascade-aware lookup with named-instance → protocol-type fallback (see §3 spec). */
    public ModelInfo lookupOrDefault(
            @Nullable String tenantId,
            @Nullable String projectId,
            String providerInstance,
            String protocolType,
            String modelName) {
        Optional<ModelInfo> direct = lookup(tenantId, projectId, providerInstance, modelName);
        if (direct.isPresent()) {
            return direct.get();
        }
        if (!providerInstance.equals(protocolType)) {
            Optional<ModelInfo> viaType = lookup(tenantId, projectId, protocolType, modelName);
            if (viaType.isPresent()) {
                return viaType.get();
            }
        }
        return fallback(tenantId, projectId, providerInstance, modelName);
    }

    // ──────────────────── Bundled-only convenience ────────────────────

    public Optional<ModelInfo> lookup(String provider, String modelName) {
        return lookup(null, null, provider, modelName);
    }

    public ModelInfo lookupOrDefault(String provider, String modelName) {
        return lookupOrDefault(null, null, provider, modelName);
    }

    // ──────────────────── Enumeration ────────────────────

    public List<ModelInfo> listAll(@Nullable String tenantId, @Nullable String projectId) {
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        List<ModelInfo> out = new ArrayList<>(view.size());
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            Map<String, Object> spec = entry.getValue();
            if (!isChatKind(spec)) continue;
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(buildInfo(
                    parts[0], originalCaseName(spec, parts[1]), spec, providerSpec(tenantId, projectId, parts[0])));
        }
        return out;
    }

    public List<ImageModelInfo> listAllImages(@Nullable String tenantId, @Nullable String projectId) {
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        List<ImageModelInfo> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            Map<String, Object> spec = entry.getValue();
            if (!isImageKind(spec)) continue;
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(buildImageInfo(parts[0], originalCaseName(spec, parts[1]), spec));
        }
        return out;
    }

    public List<TtsModelInfo> listAllTts(@Nullable String tenantId, @Nullable String projectId) {
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        List<TtsModelInfo> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            Map<String, Object> spec = entry.getValue();
            if (!isKind(spec, "tts")) continue;
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(buildTtsInfo(parts[0], originalCaseName(spec, parts[1]), spec));
        }
        return out;
    }

    public List<SttModelInfo> listAllStt(@Nullable String tenantId, @Nullable String projectId) {
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        List<SttModelInfo> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            Map<String, Object> spec = entry.getValue();
            if (!isKind(spec, "stt")) continue;
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(buildSttInfo(parts[0], originalCaseName(spec, parts[1]), spec));
        }
        return out;
    }

    public List<MusicModelInfo> listAllMusic(@Nullable String tenantId, @Nullable String projectId) {
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        List<MusicModelInfo> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            Map<String, Object> spec = entry.getValue();
            if (!isKind(spec, "music")) continue;
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(buildMusicInfo(parts[0], originalCaseName(spec, parts[1]), spec));
        }
        return out;
    }

    public List<AuModelInfo> listAllAu(@Nullable String tenantId, @Nullable String projectId) {
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        List<AuModelInfo> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            Map<String, Object> spec = entry.getValue();
            if (!isKind(spec, "au")) continue;
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(buildAuInfo(parts[0], originalCaseName(spec, parts[1]), spec));
        }
        return out;
    }

    public List<DecisionModelInfo> listAllDecision(@Nullable String tenantId, @Nullable String projectId) {
        Map<String, Map<String, Object>> view = snapshot.viewFor(tenantId, projectId);
        List<DecisionModelInfo> out = new ArrayList<>();
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            Map<String, Object> spec = entry.getValue();
            if (!isKind(spec, "decision")) continue;
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(buildDecisionInfo(parts[0], originalCaseName(spec, parts[1]), spec));
        }
        return out;
    }

    // ──────────────────── Diagnostics (Insights) ────────────────────

    /**
     * One merged catalog document, any kind, with the cascade layer each
     * top-level field came from. For diagnostics only — runtime callers
     * use the typed lookups.
     *
     * @param kind   {@code chat} when the document carries no {@code kind}
     * @param spec   merged document, unmodifiable
     * @param fieldSources innermost layer per top-level field
     */
    public record CatalogEntry(
            String provider,
            String modelName,
            String kind,
            Map<String, Object> spec,
            Map<String, ModelCatalogLayer> fieldSources) {}

    /** Every catalog document visible in the scope, all kinds. */
    public List<CatalogEntry> listEntries(@Nullable String tenantId, @Nullable String projectId) {
        Snapshot snap = snapshot;
        Map<String, Map<String, Object>> view = snap.viewFor(tenantId, projectId);
        Map<String, Map<String, ModelCatalogLayer>> sources = snap.modelSourcesFor(tenantId, projectId);
        List<CatalogEntry> out = new ArrayList<>(view.size());
        for (Map.Entry<String, Map<String, Object>> entry : view.entrySet()) {
            String[] parts = splitKey(entry.getKey());
            if (parts == null) continue;
            out.add(toEntry(parts, entry.getValue(), sources.get(entry.getKey())));
        }
        return out;
    }

    /** One catalog document, any kind, or empty. */
    public Optional<CatalogEntry> lookupEntry(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        Snapshot snap = snapshot;
        String k = key(provider, modelName);
        Map<String, Object> spec = snap.viewFor(tenantId, projectId).get(k);
        String[] parts = splitKey(k);
        if (spec == null || parts == null) {
            return Optional.empty();
        }
        return Optional.of(
                toEntry(parts, spec, snap.modelSourcesFor(tenantId, projectId).get(k)));
    }

    /**
     * Currency the per-unit costs of a model (image, speech, transcription, music,
     * decision) are stated in and booked in: the document's {@code costCurrency},
     * USD when it says nothing — the convention of every bundled document. Chat
     * prices carry their own currency in the {@code pricing} block.
     */
    public String costCurrency(
            @Nullable String tenantId, @Nullable String projectId, String provider, String modelName) {
        return lookupEntry(tenantId, projectId, provider, modelName)
                .map(e -> e.spec().get("costCurrency"))
                .map(Object::toString)
                .map(String::trim)
                .filter(c -> !c.isEmpty())
                .orElse("USD");
    }

    /** Source layer per field of an instance's {@code _provider.yaml}; empty when there is none. */
    public Map<String, ModelCatalogLayer> providerFieldSources(
            @Nullable String tenantId, @Nullable String projectId, String providerInstance) {
        Map<String, ModelCatalogLayer> sources =
                snapshot.providerSourcesFor(tenantId, projectId).get(providerInstance.toLowerCase(Locale.ROOT));
        return sources == null ? Map.of() : Collections.unmodifiableMap(sources);
    }

    private static CatalogEntry toEntry(
            String[] parts, Map<String, Object> spec, @Nullable Map<String, ModelCatalogLayer> sources) {
        Object rawKind = spec.get("kind");
        String kind = rawKind == null ? "chat" : rawKind.toString().trim().toLowerCase(Locale.ROOT);
        return new CatalogEntry(
                parts[0],
                originalCaseName(spec, parts[1]),
                kind,
                Collections.unmodifiableMap(spec),
                sources == null ? Map.of() : Collections.unmodifiableMap(sources));
    }

    /** Provider metadata ({@code _provider.yaml}) for a scoped instance, or empty. */
    public Optional<Map<String, Object>> lookupProvider(
            @Nullable String tenantId, @Nullable String projectId, String providerInstance) {
        Map<String, Map<String, Object>> view = snapshot.providerViewFor(tenantId, projectId);
        return Optional.ofNullable(view.get(providerInstance.toLowerCase(Locale.ROOT)));
    }

    /**
     * Provider sidecar for the scope, or {@code null}. Used to inherit
     * endpoint-level facts ({@code maxTools}) that hold for every model
     * behind the same instance — a gateway serving 100 models should
     * state its tool cap once, not in 100 documents.
     */
    private @Nullable Map<String, Object> providerSpec(
            @Nullable String tenantId, @Nullable String projectId, @Nullable String provider) {
        if (provider == null || provider.isBlank()) return null;
        return snapshot.providerViewFor(tenantId, projectId).get(provider.toLowerCase(Locale.ROOT));
    }

    // ──────────────────── Snapshot build ────────────────────

    private Snapshot buildSnapshot(Layer bundled) {
        Map<TenantProject, Layer> manual = readOverrideLayers(MODEL_PATH_PREFIX);
        Map<TenantProject, Layer> auto = readOverrideLayers(AUTO_MODEL_PATH_PREFIX);
        return new Snapshot(bundled, tenantSource, manual, auto);
    }

    private Layer readBundledLayer(List<BundledResourceFile> files) {
        Map<String, Map<String, Map<String, Object>>> models = new LinkedHashMap<>();
        Map<String, Map<String, Object>> providers = new LinkedHashMap<>();
        for (BundledResourceFile file : files) {
            ingestFile(file.path(), file.content(), models, providers, "bundled");
        }
        return new Layer(deepImmutable(models), deepImmutableProviders(providers));
    }

    /**
     * Read every active document under {@code pathPrefix} into per-scope
     * {@link Layer}s. Used twice per refresh — once with
     * {@link #MODEL_PATH_PREFIX} for manual docs, once with
     * {@link #AUTO_MODEL_PATH_PREFIX} for auto-discovered ones.
     */
    private Map<TenantProject, Layer> readOverrideLayers(String pathPrefix) {
        List<DocumentDocument> docs = documentService.findAllByPathPrefix(pathPrefix);
        // Group by (tenantId, projectId) first, then ingest each file into
        // that scope's accumulating layer. Two passes keep the layer-build
        // logic linear and order-independent.
        Map<TenantProject, ScopeAcc> grouped = new LinkedHashMap<>();
        String layerKind = pathPrefix.equals(AUTO_MODEL_PATH_PREFIX) ? "auto" : "manual";
        for (DocumentDocument doc : docs) {
            String path = doc.getPath();
            if (path == null || !path.startsWith(pathPrefix)) continue;
            String relPath = path.substring(pathPrefix.length());
            String tenant = doc.getTenantId();
            String project = doc.getProjectId();
            if (tenant == null || project == null) continue;
            String content = documentService.readContent(doc);
            if (content == null || content.isBlank()) continue;
            TenantProject key = new TenantProject(tenant, project);
            ScopeAcc acc = grouped.computeIfAbsent(key, k -> new ScopeAcc());
            ingestFile(
                    relPath, content, acc.models, acc.providers, layerKind + "-scope[" + tenant + "/" + project + "]");
        }
        Map<TenantProject, Layer> out = new LinkedHashMap<>();
        for (Map.Entry<TenantProject, ScopeAcc> e : grouped.entrySet()) {
            ScopeAcc acc = e.getValue();
            out.put(e.getKey(), new Layer(deepImmutable(acc.models), deepImmutableProviders(acc.providers)));
        }
        return Map.copyOf(out);
    }

    /**
     * Parse {@code content} and feed it into the per-provider model /
     * provider maps. {@code relPath} is the path under
     * {@link #MODEL_PATH_PREFIX} (or the classpath equivalent) — its
     * first segment names the provider directory, the rest forms the
     * model's wire name (unless overridden by an explicit
     * {@code wireName} field in the YAML).
     */
    private static void ingestFile(
            String relPath,
            String content,
            Map<String, Map<String, Map<String, Object>>> models,
            Map<String, Map<String, Object>> providers,
            String layerName) {
        int firstSlash = relPath.indexOf('/');
        if (firstSlash < 0) {
            log.warn(
                    "ModelCatalog[{}]: top-level YAML file {} ignored — must sit under a provider directory",
                    layerName,
                    relPath);
            return;
        }
        String provider = relPath.substring(0, firstSlash);
        String tail = relPath.substring(firstSlash + 1);
        if (!PROVIDER_NAME_RE.matcher(provider).matches()) {
            log.warn(
                    "ModelCatalog[{}]: invalid provider directory name '{}' (must match {}); skipping {}",
                    layerName,
                    provider,
                    PROVIDER_NAME_RE.pattern(),
                    relPath);
            return;
        }
        if (!tail.endsWith(".yaml")) {
            log.warn("ModelCatalog[{}]: ignoring non-yaml file {}", layerName, relPath);
            return;
        }
        String body = tail.substring(0, tail.length() - ".yaml".length());

        Map<String, Object> spec = parseYaml(content, "model file '" + relPath + "'");
        if (spec == null) return;

        // _provider.yaml or any file whose basename is _provider — store
        // as provider metadata, not as a model entry.
        int lastSlash = body.lastIndexOf('/');
        String basename = lastSlash < 0 ? body : body.substring(lastSlash + 1);
        if ("_provider".equals(basename)) {
            providers.merge(provider, spec, (existing, incoming) -> {
                Map<String, Object> merged = new LinkedHashMap<>(existing);
                merged.putAll(incoming);
                return merged;
            });
            return;
        }

        // Validate each filename slug segment. Sub-directories under the
        // provider dir form the wire name's '/'-separated parts (HF-style).
        for (String segment : body.split("/")) {
            if (!FILE_SLUG_RE.matcher(segment).matches()) {
                log.warn(
                        "ModelCatalog[{}]: invalid filename slug segment '{}' in {}; skipping",
                        layerName,
                        segment,
                        relPath);
                return;
            }
        }

        // Wire name: explicit `wireName:` field wins; else derive from
        // the relative path (preserves '/' for HF-style names).
        String wireName = readString(spec.get("wireName"));
        if (wireName == null || wireName.isBlank()) {
            wireName = body;
        }
        // Stash the original-case name on the spec so listAll can
        // reproduce it. The merge-key is lowercased downstream.
        spec.putIfAbsent("modelName", wireName);

        Map<String, Map<String, Object>> bucket = models.computeIfAbsent(provider, p -> new LinkedHashMap<>());
        String mergeKey = wireName.toLowerCase(Locale.ROOT);
        Map<String, Object> existing = bucket.get(mergeKey);
        if (existing == null) {
            bucket.put(mergeKey, new LinkedHashMap<>(spec));
        } else {
            // Same key within one layer — second file wins per field.
            // In practice this only happens when a YAML uses both a slug
            // file and an explicit wireName that collides; we accept the
            // later read.
            existing.putAll(spec);
        }
    }

    @SuppressWarnings("unchecked")
    private static @Nullable Map<String, Object> parseYaml(String content, String origin) {
        try {
            Object parsed = new Yaml().load(content);
            if (parsed == null) return null;
            if (!(parsed instanceof Map<?, ?> m)) {
                log.warn("ModelCatalog: {} top level is not a map — ignoring", origin);
                return null;
            }
            return new LinkedHashMap<>((Map<String, Object>) m);
        } catch (RuntimeException e) {
            log.warn("ModelCatalog: failed to parse {}: {}", origin, e.toString());
            return null;
        }
    }

    // ──────────────────── Snapshot type ────────────────────

    /**
     * Immutable snapshot of the bundled layer + per-scope manual and
     * auto layers, plus per-scope merged-view memoization. Lookups go
     * through {@link #viewFor(String, String)}.
     *
     * <p>The two override maps ({@link #perScopeManual} and
     * {@link #perScopeAuto}) are physically separated by document
     * path: {@code _vance/model/**} flows into manual,
     * {@code _vance/model-auto/**} flows into auto. At lookup time,
     * within one scope, the manual layer is applied <i>after</i> the
     * auto layer — manual fields therefore beat auto fields.
     */
    static final class Snapshot {
        final Layer bundled;

        private final TenantModelSource tenantSource;
        final Map<TenantProject, Layer> perScopeManual;
        final Map<TenantProject, Layer> perScopeAuto;

        /**
         * Memoized merged views per lookup-scope. Built lazily on first
         * access for each {@code (tenant, project)} pair; reset only
         * when a new {@code Snapshot} is published.
         */
        private final Map<ScopeKey, Map<String, Map<String, Object>>> mergedCache = new ConcurrentHashMap<>();

        private final Map<ScopeKey, Map<String, Map<String, Object>>> providerCache = new ConcurrentHashMap<>();

        /** A lookup scope plus whether the tenant's own models count; the latter can change without a new snapshot. */
        private record ScopeKey(TenantProject scope, boolean ownModels) {}

        Snapshot(
                Layer bundled,
                TenantModelSource tenantSource,
                Map<TenantProject, Layer> perScopeManual,
                Map<TenantProject, Layer> perScopeAuto) {
            this.bundled = bundled;
            this.tenantSource = tenantSource;
            this.perScopeManual = perScopeManual;
            this.perScopeAuto = perScopeAuto;
        }

        static Snapshot empty() {
            return new Snapshot(Layer.empty(), TenantModelSource.allowAll(), Map.of(), Map.of());
        }

        /**
         * Count of {@code (tenantId, projectId)} pairs that have any
         * override docs (manual + auto union) — for the
         * {@link RefreshResult} counter.
         */
        int uniqueScopeCount() {
            if (perScopeManual.isEmpty()) return perScopeAuto.size();
            if (perScopeAuto.isEmpty()) return perScopeManual.size();
            java.util.Set<TenantProject> union = new java.util.HashSet<>(perScopeManual.keySet());
            union.addAll(perScopeAuto.keySet());
            return union.size();
        }

        Map<String, Map<String, Object>> viewFor(@Nullable String tenantId, @Nullable String projectId) {
            ScopeKey key = scopeKey(tenantId, projectId);
            return mergedCache.computeIfAbsent(key, this::buildModelView);
        }

        Map<String, Map<String, Object>> providerViewFor(@Nullable String tenantId, @Nullable String projectId) {
            ScopeKey key = scopeKey(tenantId, projectId);
            return providerCache.computeIfAbsent(key, this::buildProviderView);
        }

        private ScopeKey scopeKey(@Nullable String tenantId, @Nullable String projectId) {
            TenantProject scope = normalizeScope(tenantId, projectId);
            boolean ownModels = scope.tenantId == null || tenantSource.ownModelsAllowed(scope.tenantId);
            return new ScopeKey(scope, ownModels);
        }

        private Map<String, Map<String, Object>> buildModelView(ScopeKey key) {
            // Outer → inner application. Each layer overrides fields on
            // any (provider, model) key it carries.
            Map<String, Map<String, Object>> acc = new LinkedHashMap<>();
            for (LabeledLayer l : layersFor(key)) {
                applyModelLayer(acc, l.layer());
            }
            return Collections.unmodifiableMap(acc);
        }

        private Map<String, Map<String, Object>> buildProviderView(ScopeKey key) {
            Map<String, Map<String, Object>> acc = new LinkedHashMap<>();
            for (LabeledLayer l : layersFor(key)) {
                applyProviderLayer(acc, l.layer());
            }
            return Collections.unmodifiableMap(acc);
        }

        /**
         * Source layer of every top-level model field in the scope's view,
         * keyed like {@link #viewFor}. Same walk as {@link #buildModelView},
         * so the innermost layer that wrote a field is the one recorded.
         * Not memoized — only Insights asks.
         */
        Map<String, Map<String, ModelCatalogLayer>> modelSourcesFor(
                @Nullable String tenantId, @Nullable String projectId) {
            Map<String, Map<String, ModelCatalogLayer>> acc = new LinkedHashMap<>();
            for (LabeledLayer l : layersFor(scopeKey(tenantId, projectId))) {
                for (Map.Entry<String, Map<String, Map<String, Object>>> provEntry :
                        l.layer().models.entrySet()) {
                    for (Map.Entry<String, Map<String, Object>> modelEntry :
                            provEntry.getValue().entrySet()) {
                        Map<String, ModelCatalogLayer> fields = acc.computeIfAbsent(
                                provEntry.getKey() + "/" + modelEntry.getKey(), k -> new LinkedHashMap<>());
                        for (String field : modelEntry.getValue().keySet()) {
                            fields.put(field, l.label());
                        }
                    }
                }
            }
            return acc;
        }

        /** Provider-sidecar counterpart of {@link #modelSourcesFor}, keyed by instance. */
        Map<String, Map<String, ModelCatalogLayer>> providerSourcesFor(
                @Nullable String tenantId, @Nullable String projectId) {
            Map<String, Map<String, ModelCatalogLayer>> acc = new LinkedHashMap<>();
            for (LabeledLayer l : layersFor(scopeKey(tenantId, projectId))) {
                for (Map.Entry<String, Map<String, Object>> e :
                        l.layer().providers.entrySet()) {
                    Map<String, ModelCatalogLayer> fields = acc.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>());
                    for (String field : e.getValue().keySet()) {
                        fields.put(field, l.label());
                    }
                }
            }
            return acc;
        }

        /**
         * The layers a scope's view is merged from, outermost first. Within
         * one scope auto comes before manual, so manual fields win.
         */
        private List<LabeledLayer> layersFor(ScopeKey key) {
            TenantProject scope = key.scope();
            List<LabeledLayer> out = new ArrayList<>();
            out.add(new LabeledLayer(ModelCatalogLayer.BUNDLED, bundled));
            addScope(
                    out,
                    new TenantProject(SYSTEM_TENANT, HomeBootstrapService.TENANT_PROJECT_NAME),
                    ModelCatalogLayer.SYSTEM_AUTO,
                    ModelCatalogLayer.SYSTEM);
            // A tenant locked to the bundled catalog gets no layer of its own: the bundled and
            // system layers are the operator's configuration, everything below is the tenant's.
            if (scope.tenantId != null && key.ownModels()) {
                addScope(
                        out,
                        new TenantProject(scope.tenantId, HomeBootstrapService.TENANT_PROJECT_NAME),
                        ModelCatalogLayer.TENANT_AUTO,
                        ModelCatalogLayer.TENANT);
                if (scope.projectId != null && !HomeBootstrapService.TENANT_PROJECT_NAME.equals(scope.projectId)) {
                    addScope(
                            out,
                            new TenantProject(scope.tenantId, scope.projectId),
                            ModelCatalogLayer.PROJECT_AUTO,
                            ModelCatalogLayer.PROJECT);
                }
            }
            return out;
        }

        private void addScope(
                List<LabeledLayer> out, TenantProject key, ModelCatalogLayer autoLabel, ModelCatalogLayer manualLabel) {
            Layer auto = perScopeAuto.get(key);
            if (auto != null) out.add(new LabeledLayer(autoLabel, auto));
            Layer manual = perScopeManual.get(key);
            if (manual != null) out.add(new LabeledLayer(manualLabel, manual));
        }

        private static void applyModelLayer(Map<String, Map<String, Object>> acc, Layer layer) {
            for (Map.Entry<String, Map<String, Map<String, Object>>> provEntry : layer.models.entrySet()) {
                String provider = provEntry.getKey();
                for (Map.Entry<String, Map<String, Object>> modelEntry :
                        provEntry.getValue().entrySet()) {
                    String compositeKey = provider + "/" + modelEntry.getKey();
                    Map<String, Object> base = acc.computeIfAbsent(compositeKey, k -> new LinkedHashMap<>());
                    base.putAll(modelEntry.getValue());
                }
            }
        }

        private static void applyProviderLayer(Map<String, Map<String, Object>> acc, Layer layer) {
            for (Map.Entry<String, Map<String, Object>> e : layer.providers.entrySet()) {
                Map<String, Object> base = acc.computeIfAbsent(e.getKey(), k -> new LinkedHashMap<>());
                base.putAll(e.getValue());
            }
        }

        private static TenantProject normalizeScope(@Nullable String tenant, @Nullable String project) {
            String t = (tenant == null || tenant.isBlank()) ? null : tenant;
            String p = (project == null || project.isBlank()) ? null : project;
            return new TenantProject(t, p);
        }
    }

    /** A layer together with its place in the cascade. */
    private record LabeledLayer(ModelCatalogLayer label, Layer layer) {}

    /** One layer of the catalog — bundled, system, or a single (tenant, project). */
    static final class Layer {
        final Map<String, Map<String, Map<String, Object>>> models; // provider -> modelKey -> spec
        final Map<String, Map<String, Object>> providers; // provider -> _provider.yaml content

        Layer(Map<String, Map<String, Map<String, Object>>> models, Map<String, Map<String, Object>> providers) {
            this.models = models;
            this.providers = providers;
        }

        static Layer empty() {
            return new Layer(Map.of(), Map.of());
        }
    }

    /** Mutable accumulator for one scope during refresh. */
    private static final class ScopeAcc {
        final Map<String, Map<String, Map<String, Object>>> models = new LinkedHashMap<>();
        final Map<String, Map<String, Object>> providers = new LinkedHashMap<>();
    }

    /** Compound key for {@link Snapshot#perScope} and merged-cache. */
    record TenantProject(
            @Nullable String tenantId, @Nullable String projectId) {
        @Override
        public int hashCode() {
            return Objects.hash(tenantId, projectId);
        }
    }

    /** REST response payload for {@code POST /admin/ai-models/refresh}. */
    public record RefreshResult(
            Instant refreshedAt,
            int bundledModelsLoaded,
            int bundledProvidersLoaded,
            int overrideScopes,
            long durationMs) {}

    // ──────────────────── ModelInfo construction ────────────────────

    private static boolean isChatKind(Map<String, Object> spec) {
        Object kind = spec.get("kind");
        if (kind == null) return true;
        return "chat".equalsIgnoreCase(kind.toString().trim());
    }

    private static boolean isImageKind(Map<String, Object> spec) {
        Object kind = spec.get("kind");
        if (kind == null) return false;
        return "image".equalsIgnoreCase(kind.toString().trim());
    }

    private static ImageModelInfo buildImageInfo(String provider, String modelName, Map<String, Object> spec) {
        Set<String> aspects = readStringList(spec.get("supportedAspectRatios"));
        int maxPromptChars = readInt(spec.get("maxPromptChars"), ImageModelInfo.DEFAULT_MAX_PROMPT_CHARS);
        Map<String, Double> costs = readCostMap(spec.get("costPerImage"), provider, modelName);
        int timeout = readInt(spec.get("timeoutSeconds"), ImageModelInfo.DEFAULT_TIMEOUT_SECONDS);
        int maxRefs = readInt(spec.get("maxInputReferences"), 0);
        return new ImageModelInfo(provider, modelName, aspects, maxPromptChars, costs, timeout, maxRefs);
    }

    /** Generic kind discriminator for the non-chat, non-image kinds. */
    private static boolean isKind(Map<String, Object> spec, String kind) {
        Object raw = spec.get("kind");
        return raw != null && kind.equalsIgnoreCase(raw.toString().trim());
    }

    private static TtsModelInfo buildTtsInfo(String provider, String modelName, Map<String, Object> spec) {
        List<TtsModelInfo.Voice> voices = readVoices(spec.get("supportedVoices"));
        Set<String> languages = readStringList(spec.get("supportedLanguages"));
        Set<String> formats = readStringList(spec.get("supportedFormats"));
        int maxInputChars = readInt(spec.get("maxInputChars"), TtsModelInfo.DEFAULT_MAX_INPUT_CHARS);
        boolean supportsSpeed = readBoolean(spec.get("supportsSpeed"), false);
        Double costPerChar = readDouble(spec.get("costPerChar"));
        Double costPerSecond = readDouble(spec.get("costPerSecond"));
        int timeout = readInt(spec.get("timeoutSeconds"), TtsModelInfo.DEFAULT_TIMEOUT_SECONDS);
        return new TtsModelInfo(
                provider,
                modelName,
                voices,
                languages,
                formats,
                maxInputChars,
                supportsSpeed,
                costPerChar,
                costPerSecond,
                timeout);
    }

    private static SttModelInfo buildSttInfo(String provider, String modelName, Map<String, Object> spec) {
        Set<String> formats = readStringList(spec.get("supportedFormats"));
        int maxDuration = readInt(spec.get("maxDurationSeconds"), SttModelInfo.DEFAULT_MAX_DURATION_SECONDS);
        Set<String> languages = readStringList(spec.get("supportedLanguages"));
        Double costPerSecond = readDouble(spec.get("costPerSecond"));
        Double costPerMinute = readDouble(spec.get("costPerMinute"));
        int timeout = readInt(spec.get("timeoutSeconds"), SttModelInfo.DEFAULT_TIMEOUT_SECONDS);
        return new SttModelInfo(
                provider, modelName, formats, maxDuration, languages, costPerSecond, costPerMinute, timeout);
    }

    private static MusicModelInfo buildMusicInfo(String provider, String modelName, Map<String, Object> spec) {
        Set<String> formats = readStringList(spec.get("supportedFormats"));
        int maxDuration = readInt(spec.get("maxDurationSeconds"), MusicModelInfo.DEFAULT_MAX_DURATION_SECONDS);
        Set<String> languages = readStringList(spec.get("supportedLanguages"));
        Double costPerSecond = readDouble(spec.get("costPerSecond"));
        Double costPerTrack = readDouble(spec.get("costPerTrack"));
        int timeout = readInt(spec.get("timeoutSeconds"), MusicModelInfo.DEFAULT_TIMEOUT_SECONDS);
        return new MusicModelInfo(
                provider, modelName, formats, maxDuration, languages, costPerSecond, costPerTrack, timeout);
    }

    private static AuModelInfo buildAuInfo(String provider, String modelName, Map<String, Object> spec) {
        Set<String> formats = readStringList(spec.get("supportedFormats"));
        int maxDuration = readInt(spec.get("maxDurationSeconds"), AuModelInfo.DEFAULT_MAX_DURATION_SECONDS);
        Double costPerSecond = readDouble(spec.get("costPerSecond"));
        int timeout = readInt(spec.get("timeoutSeconds"), AuModelInfo.DEFAULT_TIMEOUT_SECONDS);
        return new AuModelInfo(provider, modelName, formats, maxDuration, costPerSecond, timeout);
    }

    private static DecisionModelInfo buildDecisionInfo(String provider, String modelName, Map<String, Object> spec) {
        Double rps = readDouble(spec.get("rateLimitRps"));
        Object concurrent = spec.get("maxConcurrentCalls");
        Object stateTokens = spec.get("maxStateTokens");
        return new DecisionModelInfo(
                provider,
                modelName,
                readInt(spec.get("timeoutSeconds"), DecisionModelInfo.DEFAULT_TIMEOUT_SECONDS),
                readInt(spec.get("maxQuestions"), DecisionModelInfo.DEFAULT_MAX_QUESTIONS),
                readInt(spec.get("maxChoiceOptions"), DecisionModelInfo.DEFAULT_MAX_CHOICE_OPTIONS),
                readInt(spec.get("maxScoreLevels"), DecisionModelInfo.MAX_SCORE_LEVELS),
                readBoolean(spec.get("structuredCriteria"), false),
                stateTokens == null ? null : readInt(stateTokens, 0),
                readDouble(spec.get("costPerMillionInput")),
                rps,
                concurrent == null ? null : readInt(concurrent, 0));
    }

    /**
     * Voice-list parser — accepts the short form (list of voice-id
     * strings) and the long form (list of maps with id / locale /
     * gender / description), whichever the model document uses.
     */
    private static List<TtsModelInfo.Voice> readVoices(@Nullable Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<TtsModelInfo.Voice> out = new ArrayList<>();
        for (Object entry : list) {
            if (entry == null) continue;
            if (entry instanceof Map<?, ?> map) {
                String id = stringOf(map.get("id"));
                if (id == null) continue;
                out.add(new TtsModelInfo.Voice(
                        id,
                        stringOf(map.get("locale")),
                        stringOf(map.get("gender")),
                        stringOf(map.get("description"))));
            } else {
                String id = entry.toString().trim();
                if (!id.isEmpty()) {
                    out.add(new TtsModelInfo.Voice(id, null, null, null));
                }
            }
        }
        return List.copyOf(out);
    }

    private static @Nullable String stringOf(@Nullable Object o) {
        if (o == null) return null;
        String s = o.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * Known top-level field names accepted in a model YAML. Used by
     * {@link #checkUnknownFields} to surface LLM-typed field-name typos
     * — strict whitelist means anything not on this list shows up in
     * the logs the first time the operator looks for "why doesn't my
     * override work".
     */
    private static final Set<String> KNOWN_MODEL_FIELDS = Set.of(
            // Identification
            "auto", // machine-ownership marker of discovery-written manual docs
            "wireName",
            "modelName",
            // Chat
            "contextWindowTokens",
            "defaultMaxOutputTokens",
            // The model's own maximum as its endpoint reports it; defaultMaxOutputTokens is what requests send
            "maxOutputTokens",
            // "required": the action loop demands a tool call in every request (tool_choice)
            "toolChoice",
            // Anthropic wire: "adaptive" (default) or "budget" (Claude 4.5 and older)
            "thinkingMode",
            "size",
            "kind",
            "capabilities",
            "stripThinkTags",
            "timeoutSeconds",
            "actionLoopCorrections",
            "messageParser",
            "outputTokenParam",
            "unsupportedParams",
            "reasoningEffortWhenOff",
            "pricing",
            "maxTools",
            "mergeSystemMessages",
            "fimTemplate",
            "minCacheableInputTokens",
            // Image
            "supportedAspectRatios",
            "maxPromptChars",
            "costPerImage",
            "maxInputReferences",
            // Audio (Hotblack: tts / stt / music / au)
            "supportedVoices",
            "supportedLanguages",
            "supportedFormats",
            "maxInputChars",
            "maxDurationSeconds",
            "supportsSpeed",
            "costPerChar",
            "costPerSecond",
            "costPerMinute",
            "costPerTrack",
            // Decision (Zem: System-One models)
            "maxQuestions",
            "maxChoiceOptions",
            "maxScoreLevels",
            "structuredCriteria",
            "maxStateTokens",
            "costPerMillionInput",
            "rateLimitRps",
            "maxConcurrentCalls",
            // Currency of the per-unit cost fields above (default USD)
            "costCurrency",
            // Discovery markers (informational)
            "discoveredBy",
            "discoveredAt");

    private ModelInfo buildInfo(
            String provider, String modelName, Map<String, Object> spec, @Nullable Map<String, Object> providerSpec) {
        checkUnknownFields(provider, modelName, spec);
        int ctx = readInt(spec.get("contextWindowTokens"), FALLBACK_TEMPLATE.contextWindowTokens());
        int out = readInt(spec.get("defaultMaxOutputTokens"), FALLBACK_TEMPLATE.defaultMaxOutputTokens());
        ModelSize size = readSize(spec.get("size"), provider, modelName);
        Set<ModelCapability> caps = readCapabilities(spec.get("capabilities"), provider, modelName);
        int timeout = readInt(spec.get("timeoutSeconds"), FALLBACK_TEMPLATE.timeoutSeconds());
        int corrections = readInt(spec.get("actionLoopCorrections"), FALLBACK_TEMPLATE.actionLoopCorrections());
        boolean stripThinkTags = readBoolean(spec.get("stripThinkTags"), FALLBACK_TEMPLATE.stripThinkTags());
        // Explicit per-model YAML wins; pattern-based quirks fill in
        // the gap for whole model families (deepseek-v4*, gemma-4*, …).
        String messageParser = readString(spec.get("messageParser"));
        if (messageParser == null) {
            messageParser = modelQuirks.messageParserFor(modelName).orElse(null);
        }
        // Same two-layer resolution as messageParser: explicit YAML
        // field wins, family pattern fills the gap (gpt-5*, o3*, …),
        // built-in default (max_tokens) is the floor.
        OutputTokenParam outputTokenParam = readOutputTokenParam(spec.get("outputTokenParam"), provider, modelName);
        if (outputTokenParam == null) {
            outputTokenParam = modelQuirks.outputTokenParamFor(modelName).orElse(OutputTokenParam.MAX_TOKENS);
        }
        Set<SamplingParam> unsupported = readUnsupportedParams(spec.get("unsupportedParams"), provider, modelName);
        if (unsupported == null) {
            unsupported = modelQuirks.unsupportedParamsFor(modelName).orElse(Set.of());
        }
        String reasoningOff = readString(spec.get("reasoningEffortWhenOff"));
        if (reasoningOff == null) {
            reasoningOff = modelQuirks.reasoningEffortWhenOffFor(modelName).orElse(null);
        }
        // Same two-layer resolution as messageParser: explicit YAML
        // field wins, family pattern (qwen*coder*, deepseek-coder*, …)
        // fills the gap, absent in both = no FIM shape.
        String fimTemplate = readString(spec.get("fimTemplate"));
        if (fimTemplate == null) {
            fimTemplate = modelQuirks.fimTemplateFor(modelName).orElse(null);
        }
        // Same two-layer resolution: explicit YAML wins, family pattern fills the gap.
        String toolChoice = readString(spec.get("toolChoice"));
        ToolChoicePolicy toolChoicePolicy = java.util.Arrays.stream(ToolChoicePolicy.values())
                .filter(policy -> policy.name().equalsIgnoreCase(toolChoice))
                .findFirst()
                .or(() -> modelQuirks.toolChoiceFor(modelName))
                .orElse(ToolChoicePolicy.AUTO);
        // Same two-layer resolution; the default is what every Claude since 4.6 takes.
        String thinkingModeRaw = readString(spec.get("thinkingMode"));
        ThinkingMode thinkingMode = ThinkingMode.fromYaml(thinkingModeRaw);
        if (thinkingMode == null) {
            if (thinkingModeRaw != null) {
                log.warn(
                        "ModelCatalog: '{}/{}' has unknown thinkingMode '{}' — ignored (expected adaptive / budget)",
                        provider,
                        modelName,
                        thinkingModeRaw);
            }
            thinkingMode = modelQuirks.thinkingModeFor(modelName).orElse(ThinkingMode.ADAPTIVE);
        }
        // Smallest cacheable prompt — Anthropic refuses to cache below a
        // per-family floor (512–4.096 tokens) and says nothing about it.
        // Absent = no known minimum.
        Integer minCacheableInputTokens =
                readPositiveInt(spec.get("minCacheableInputTokens"), provider, modelName, "minCacheableInputTokens");
        ModelInfo.Pricing pricing = readPricing(spec.get("pricing"), provider, modelName);
        // Endpoint-level tool cap: per-model value wins, provider sidecar
        // fills the gap, absent in both = no known limit. A *present*
        // per-model `maxTools: 0` is meaningful — it says "this model has
        // no cap" and suppresses the provider default (same convention as
        // an empty `unsupportedParams` list).
        Integer maxTools;
        if (spec.containsKey("maxTools")) {
            maxTools = readPositiveInt(spec.get("maxTools"), provider, modelName, "maxTools");
        } else {
            maxTools = providerSpec == null
                    ? null
                    : readPositiveInt(providerSpec.get("maxTools"), provider, "_provider", "maxTools");
        }
        // Endpoint quirk, per model: some renderers repeat the whole tool
        // manifest for every system message (Ollama's `glimmer`). Off
        // unless a model asks for it — the block split carries the
        // Anthropic cache boundary. See SystemMessageMerger.
        boolean mergeSystemMessages =
                readBoolean(spec.get("mergeSystemMessages"), FALLBACK_TEMPLATE.mergeSystemMessages());
        return new ModelInfo(
                provider,
                modelName,
                ctx,
                out,
                size,
                caps,
                timeout,
                corrections,
                stripThinkTags,
                messageParser,
                pricing,
                outputTokenParam,
                unsupported,
                reasoningOff,
                maxTools,
                mergeSystemMessages,
                fimTemplate,
                minCacheableInputTokens,
                readInt(spec.get("maxOutputTokens"), 0),
                toolChoicePolicy,
                thinkingMode);
    }

    /**
     * Reads an optional positive integer. {@code null} means "not set
     * here" so the caller can fall back to an outer layer; a present but
     * unusable value is logged rather than silently treated as absent.
     */
    private static @Nullable Integer readPositiveInt(
            @Nullable Object raw, String provider, String modelName, String field) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            int value = n.intValue();
            return value > 0 ? value : null;
        }
        if (raw instanceof String s && !s.isBlank()) {
            try {
                int value = Integer.parseInt(s.trim());
                return value > 0 ? value : null;
            } catch (NumberFormatException ignored) {
                // fall through to the warning
            }
        }
        log.warn("ModelCatalog: '{}/{}' has non-numeric {} '{}' — ignored", provider, modelName, field, raw);
        return null;
    }

    /**
     * Diagnostic: log a WARN for any top-level field not in the
     * whitelist. Drives operator/LLM error visibility — a typo'd
     * {@code contextWindow} (missing "Tokens" suffix) otherwise
     * silently loses the override.
     */
    private static void checkUnknownFields(String provider, String modelName, Map<String, Object> spec) {
        for (String key : spec.keySet()) {
            if (KNOWN_MODEL_FIELDS.contains(key)) continue;
            log.warn(
                    "ModelCatalog: '{}/{}' has unknown field '{}' — typo? " + "(known fields: {})",
                    provider,
                    modelName,
                    key,
                    KNOWN_MODEL_FIELDS);
        }
    }

    /**
     * Synthetic entry for a model with no catalog document. Instance
     * method, not static: the pattern-based quirks still apply — a
     * model family that rejects {@code max_tokens} does so whether or
     * not someone got around to writing its YAML.
     */
    /**
     * The stand-in for a model that has no document anywhere in the
     * cascade — a new release, an exotic gateway model, discovery not run.
     *
     * <p>Takes the scope because {@code maxTools} does not belong to the
     * model: it is what the <em>endpoint</em> accepts, and the provider
     * sidecar states it once for every model behind that endpoint
     * ("a gateway serving 100 models should state its tool cap once, not
     * in 100 documents"). Dropping it here was the one case where the
     * operator had written the number down and the budget still went in
     * blind — costing a visible 400 per server before
     * {@code ObservedToolLimitRegistry} learned it back from the rejection.
     */
    private ModelInfo fallback(
            @Nullable String tenantId,
            @Nullable String projectId,
            @Nullable String provider,
            @Nullable String modelName) {
        // Instance-keyed, not protocol-keyed: the bundled
        // openai/_provider.yaml says so in as many words — a gateway
        // configured as `ai.provider.cortecs.type=openai` does not inherit
        // OpenAI's cap, because it is a different endpoint that may enforce
        // a different number or none.
        Integer maxTools = sidecarMaxTools(tenantId, projectId, provider);
        log.warn(
                "ModelCatalog: no entry for '{}/{}' — falling back to {}-token context, "
                        + "no capabilities, {}s timeout, maxTools={}",
                provider,
                modelName,
                FALLBACK_TEMPLATE.contextWindowTokens(),
                FALLBACK_TEMPLATE.timeoutSeconds(),
                maxTools == null ? "unknown" : maxTools);
        return new ModelInfo(
                provider == null ? "?" : provider,
                modelName == null ? "?" : modelName,
                FALLBACK_TEMPLATE.contextWindowTokens(),
                FALLBACK_TEMPLATE.defaultMaxOutputTokens(),
                FALLBACK_TEMPLATE.size(),
                FALLBACK_TEMPLATE.capabilities(),
                FALLBACK_TEMPLATE.timeoutSeconds(),
                FALLBACK_TEMPLATE.actionLoopCorrections(),
                FALLBACK_TEMPLATE.stripThinkTags(),
                modelQuirks.messageParserFor(modelName).orElse(null),
                /*pricing*/ null,
                modelQuirks.outputTokenParamFor(modelName).orElse(OutputTokenParam.MAX_TOKENS),
                modelQuirks.unsupportedParamsFor(modelName).orElse(Set.of()),
                modelQuirks.reasoningEffortWhenOffFor(modelName).orElse(null),
                maxTools,
                /*mergeSystemMessages*/ false,
                modelQuirks.fimTemplateFor(modelName).orElse(null),
                /*minCacheableInputTokens*/ null);
    }

    /** The {@code maxTools} a provider sidecar declares, if any. */
    private @Nullable Integer sidecarMaxTools(
            @Nullable String tenantId, @Nullable String projectId, @Nullable String provider) {
        Map<String, Object> spec = providerSpec(tenantId, projectId, provider);
        if (spec == null) return null;
        return readPositiveInt(spec.get("maxTools"), provider == null ? "?" : provider, "_provider", "maxTools");
    }

    /**
     * Parse the {@code unsupportedParams} list. {@code null} means "not
     * set here" — the caller falls back to the quirk patterns. An empty
     * list in the YAML is meaningful: it says "this model accepts
     * everything", overriding a pattern from an outer layer.
     */
    private static @Nullable Set<SamplingParam> readUnsupportedParams(
            @Nullable Object raw, String provider, String modelName) {
        if (raw == null) return null;
        if (!(raw instanceof List<?> list)) {
            log.warn("ModelCatalog: '{}/{}' has non-list unsupportedParams '{}' — ignored", provider, modelName, raw);
            return null;
        }
        Set<SamplingParam> out = EnumSet.noneOf(SamplingParam.class);
        for (Object entry : list) {
            SamplingParam parsed = SamplingParam.fromYaml(entry == null ? null : entry.toString());
            if (parsed == null) {
                log.warn(
                        "ModelCatalog: '{}/{}' has unknown unsupportedParams entry '{}' " + "— ignored (known: {})",
                        provider,
                        modelName,
                        entry,
                        List.of(SamplingParam.values()));
                continue;
            }
            out.add(parsed);
        }
        return out;
    }

    /**
     * Parse the {@code outputTokenParam} field. {@code null} means
     * "not set here" (caller falls back to patterns); an unrecognised
     * value is logged and treated the same way rather than failing the
     * whole catalog entry.
     */
    private static @Nullable OutputTokenParam readOutputTokenParam(
            @Nullable Object raw, String provider, String modelName) {
        if (raw == null) return null;
        OutputTokenParam parsed = OutputTokenParam.fromYaml(raw.toString());
        if (parsed == null) {
            log.warn(
                    "ModelCatalog: '{}/{}' has unknown outputTokenParam '{}' — ignored "
                            + "(expected max_tokens / max_completion_tokens)",
                    provider,
                    modelName,
                    raw);
        }
        return parsed;
    }

    /**
     * Pricing block parser, lenient against LLM-typed input variants.
     * Required field names are {@code inputPerMTok} and {@code outputPerMTok};
     * a handful of common synonyms (snake_case, "PerMillion" spelling,
     * "Price"-suffixed names) are silently translated. Anything outside
     * the recognised set is logged and ignored — pricing is then dropped
     * (the model shows as unpriced) rather than partial.
     */
    @SuppressWarnings("unchecked")
    private static ModelInfo.@Nullable Pricing readPricing(@Nullable Object raw, String provider, String modelName) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> m)) {
            log.warn(
                    "ModelCatalog: '{}/{}' has non-map pricing '{}' ({}) — ignored",
                    provider,
                    modelName,
                    raw,
                    raw.getClass().getSimpleName());
            return null;
        }
        Map<String, Object> map = (Map<String, Object>) m;
        Double input = pickPricingField(
                map,
                "inputPerMTok",
                "input_per_m_tok",
                "inputPerMillionTokens",
                "inputPricePerMTok",
                "inputPrice",
                "inputCostPerMTok",
                "input");
        Double output = pickPricingField(
                map,
                "outputPerMTok",
                "output_per_m_tok",
                "outputPerMillionTokens",
                "outputPricePerMTok",
                "outputPrice",
                "outputCostPerMTok",
                "output");
        if (input == null || output == null) {
            log.warn(
                    "ModelCatalog: '{}/{}' pricing missing inputPerMTok/outputPerMTok "
                            + "(actual keys: {}) — pricing ignored",
                    provider,
                    modelName,
                    map.keySet());
            return null;
        }
        Double cacheRead = pickPricingField(
                map, "cacheReadPerMTok", "cache_read_per_m_tok", "cacheReadPerMillionTokens", "cacheReadPrice");
        Double cacheWrite = pickPricingField(
                map, "cacheWritePerMTok", "cache_write_per_m_tok", "cacheWritePerMillionTokens", "cacheWritePrice");
        Object currencyRaw = map.get("currency");
        String currency = currencyRaw == null ? "USD" : currencyRaw.toString().trim();
        if (currency.isEmpty()) currency = "USD";
        return new ModelInfo.Pricing(currency, input, output, cacheRead, cacheWrite);
    }

    /**
     * Try the canonical field name first; if missing, fall back through
     * a list of common LLM-misspellings. Logs at DEBUG when a synonym
     * was used so the operator sees the file should be cleaned up, but
     * doesn't spam WARN for known acceptable variants.
     */
    private static @Nullable Double pickPricingField(Map<String, Object> map, String canonical, String... synonyms) {
        if (map.containsKey(canonical)) {
            return readDouble(map.get(canonical));
        }
        for (String s : synonyms) {
            if (map.containsKey(s)) {
                log.debug("ModelCatalog: pricing uses synonym '{}' (canonical: '{}')", s, canonical);
                return readDouble(map.get(s));
            }
        }
        return null;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Double> readCostMap(@Nullable Object raw, String provider, String modelName) {
        if (raw == null) return Map.of();
        if (!(raw instanceof Map<?, ?> m)) {
            log.warn("ModelCatalog: '{}/{}' has non-map costPerImage '{}' — ignored", provider, modelName, raw);
            return Map.of();
        }
        Map<String, Double> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : m.entrySet()) {
            String tier =
                    entry.getKey() == null ? null : entry.getKey().toString().trim();
            if (tier == null || tier.isEmpty()) continue;
            Object value = entry.getValue();
            Double cost = null;
            if (value instanceof Number n) {
                cost = n.doubleValue();
            } else if (value instanceof String s) {
                try {
                    cost = Double.parseDouble(s.trim());
                } catch (NumberFormatException ignored) {
                    // fall through to warn below
                }
            }
            if (cost == null) {
                log.warn(
                        "ModelCatalog: '{}/{}' costPerImage.{} is not a number '{}' — skipped",
                        provider,
                        modelName,
                        tier,
                        value);
                continue;
            }
            out.put(tier, cost);
        }
        return out;
    }

    // ──────────────────── Primitive parsers ────────────────────

    private static @Nullable Double readDouble(@Nullable Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.doubleValue();
        if (raw instanceof String s) {
            try {
                // Strip currency hints ($, €, £, USD/EUR/GBP suffixes) and
                // thousands separators an LLM might leave in. The field
                // semantics are "amount only" — currency is its own field.
                String normalised = s.trim()
                        .replaceAll("[\\$€£]", "")
                        .replaceAll("(?i)\\s*(usd|eur|gbp)\\s*$", "")
                        .replace("_", "")
                        .replace(",", "")
                        .trim();
                return Double.parseDouble(normalised);
            } catch (NumberFormatException e) {
                log.warn("ModelCatalog: number field has unparseable string '{}' — ignored", s);
                return null;
            }
        }
        log.warn(
                "ModelCatalog: number field has unexpected type {} (value: {}) — ignored",
                raw.getClass().getSimpleName(),
                raw);
        return null;
    }

    private static boolean readBoolean(@Nullable Object raw, boolean fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Boolean b) return b;
        if (raw instanceof Number n) {
            // 0 → false, anything else → true. SnakeYAML can give an Integer
            // for `field: 1` if the catalog file was written by an LLM that
            // prefers numeric flags.
            return n.intValue() != 0;
        }
        if (raw instanceof String s) {
            String t = s.trim().toLowerCase(Locale.ROOT);
            if (t.equals("true") || t.equals("yes") || t.equals("on") || t.equals("1")) return true;
            if (t.equals("false") || t.equals("no") || t.equals("off") || t.equals("0")) return false;
        }
        log.warn(
                "ModelCatalog: boolean field has unparseable value {} ({}) — using default {}",
                raw,
                raw.getClass().getSimpleName(),
                fallback);
        return fallback;
    }

    private static int readInt(@Nullable Object raw, int fallback) {
        if (raw == null) return fallback;
        if (raw instanceof Number n) return n.intValue();
        if (raw instanceof String s) {
            try {
                // Tolerate values like "200_000" (Java/Python literal style)
                // or "200,000" (locale-formatted) that LLMs sometimes emit.
                String normalised = s.trim().replace("_", "").replace(",", "");
                return Integer.parseInt(normalised);
            } catch (NumberFormatException e) {
                log.warn("ModelCatalog: integer field has unparseable string '{}' — using default {}", s, fallback);
                return fallback;
            }
        }
        log.warn(
                "ModelCatalog: integer field has unexpected type {} (value: {}) — using default {}",
                raw.getClass().getSimpleName(),
                raw,
                fallback);
        return fallback;
    }

    private static @Nullable String readString(@Nullable Object raw) {
        if (raw == null) return null;
        String s = raw.toString().trim();
        return s.isEmpty() ? null : s;
    }

    /**
     * Tolerant list-of-strings reader. Accepts proper YAML lists or a
     * comma-separated single string ({@code "a, b, c"}) — LLMs forget
     * the {@code []} regularly.
     */
    private static Set<String> readStringList(@Nullable Object raw) {
        if (raw == null) return Set.of();
        Set<String> out = new LinkedHashSet<>();
        if (raw instanceof List<?> list) {
            for (Object e : list) {
                if (e == null) continue;
                String s = e.toString().trim();
                if (!s.isEmpty()) out.add(s);
            }
            return out;
        }
        if (raw instanceof String s) {
            for (String part : s.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) out.add(trimmed);
            }
        }
        return out;
    }

    private static Set<ModelCapability> readCapabilities(@Nullable Object raw, String provider, String modelName) {
        if (raw == null) {
            return Set.of();
        }
        // Accept proper list OR a comma-separated string — LLMs that
        // skip the YAML brackets ('capabilities: vision, pdf') still
        // get the intended set rather than a silently-empty one.
        Set<String> elements;
        if (raw instanceof List<?> list) {
            elements = new LinkedHashSet<>();
            for (Object e : list) {
                if (e == null) continue;
                String s = e.toString().trim();
                if (!s.isEmpty()) elements.add(s);
            }
        } else if (raw instanceof String s) {
            log.debug(
                    "ModelCatalog: '{}/{}' capabilities given as comma-separated string — accepted",
                    provider,
                    modelName);
            elements = new LinkedHashSet<>();
            for (String part : s.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) elements.add(trimmed);
            }
        } else {
            log.warn(
                    "ModelCatalog: '{}/{}' has capabilities of unsupported type {} (value: {}) — ignoring",
                    provider,
                    modelName,
                    raw.getClass().getSimpleName(),
                    raw);
            return Set.of();
        }
        EnumSet<ModelCapability> caps = EnumSet.noneOf(ModelCapability.class);
        for (String element : elements) {
            ModelCapability.fromString(element)
                    .ifPresentOrElse(
                            caps::add,
                            () -> log.warn(
                                    "ModelCatalog: '{}/{}' has unknown capability '{}' — skipped",
                                    provider,
                                    modelName,
                                    element));
        }
        return caps;
    }

    private static ModelSize readSize(@Nullable Object raw, String provider, String modelName) {
        if (raw == null) return ModelSize.LARGE;
        if (!(raw instanceof String s)) {
            log.warn(
                    "ModelCatalog: '{}/{}' has non-string size '{}' ({}) — defaulting to LARGE",
                    provider,
                    modelName,
                    raw,
                    raw.getClass().getSimpleName());
            return ModelSize.LARGE;
        }
        try {
            return ModelSize.valueOf(s.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            log.warn(
                    "ModelCatalog: '{}/{}' has unknown size '{}' (valid: SMALL, LARGE) — defaulting to LARGE",
                    provider,
                    modelName,
                    s);
            return ModelSize.LARGE;
        }
    }

    // ──────────────────── Helpers ────────────────────

    /** Composite key {@code <provider>/<lowercased-modelName>} used as snapshot map key. */
    private static String key(String provider, String modelName) {
        return provider.toLowerCase(Locale.ROOT) + "/" + modelName.toLowerCase(Locale.ROOT);
    }

    /** Reverse of {@link #key} — returns {@code [provider, lower-model]} or null. */
    private static String @Nullable [] splitKey(String compositeKey) {
        int slash = compositeKey.indexOf('/');
        if (slash <= 0) return null;
        return new String[] {compositeKey.substring(0, slash), compositeKey.substring(slash + 1)};
    }

    /**
     * Returns the case-preserved model name from the spec when
     * available, falling back to the lowercase merge-key form. Used by
     * {@link #listAll} so dropdowns show {@code google/gemma-4-31B-it}
     * verbatim rather than mangled.
     */
    private static String originalCaseName(Map<String, Object> spec, String fallbackLower) {
        String wire = readString(spec.get("wireName"));
        if (wire != null) return wire;
        String mn = readString(spec.get("modelName"));
        if (mn != null) return mn;
        return fallbackLower;
    }

    private static int countModels(Layer layer) {
        int n = 0;
        for (Map<String, Map<String, Object>> m : layer.models.values()) n += m.size();
        return n;
    }

    private static int countProviders(Layer layer) {
        return layer.providers.size();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Map<String, Map<String, Object>>> deepImmutable(
            Map<String, Map<String, Map<String, Object>>> mutable) {
        Map<String, Map<String, Map<String, Object>>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Map<String, Object>>> e : mutable.entrySet()) {
            Map<String, Map<String, Object>> inner = new LinkedHashMap<>();
            for (Map.Entry<String, Map<String, Object>> ie : e.getValue().entrySet()) {
                inner.put(ie.getKey(), Map.copyOf(ie.getValue()));
            }
            out.put(e.getKey(), Collections.unmodifiableMap(inner));
        }
        return Collections.unmodifiableMap(out);
    }

    private static Map<String, Map<String, Object>> deepImmutableProviders(Map<String, Map<String, Object>> mutable) {
        Map<String, Map<String, Object>> out = new LinkedHashMap<>();
        for (Map.Entry<String, Map<String, Object>> e : mutable.entrySet()) {
            out.put(e.getKey(), Map.copyOf(e.getValue()));
        }
        return Collections.unmodifiableMap(out);
    }
}
