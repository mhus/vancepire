package de.mhus.vance.brain.kit;

import de.mhus.vance.api.kit.KitConfigDto;
import de.mhus.vance.api.kit.KitDescriptorDto;
import de.mhus.vance.api.kit.KitInstalledRecordDto;
import de.mhus.vance.api.kit.KitManifestDto;
import de.mhus.vance.api.kit.KitOriginDto;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.kit.KitException;
import de.mhus.vance.shared.permission.WriteActor;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Document access for the kit subsystem: install records, the optional
 * user config beside each one, and the authoring manifest.
 *
 * <p>Three paths, three owners:
 *
 * <ul>
 *   <li>{@code _vance/kits/installed/<id>.yaml} — one per installed kit,
 *       written exclusively here, rewritten in full on every update.</li>
 *   <li>{@code _vance/kits/config/<id>.yaml} — optional, hand-written by
 *       the user. This class <b>reads</b> it; {@link #saveConfig} exists
 *       for the UI's policy editor, never for the install path.</li>
 *   <li>{@code _vance/kits/manifest.yaml} — at most one, says "this
 *       project is a kit source". Only written on explicit request.</li>
 *   <li>{@code _vance/kits/kit.yaml} — the authored descriptor beside that
 *       manifest, holding the fields the manifest cannot derive. Written and
 *       removed together with it; see {@link #DESCRIPTOR_PATH}.</li>
 * </ul>
 *
 * <p>Spec: {@code planning/kit-installed-multi.md} §2, §D10.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class KitRecordStore {

    /** Everything the kit subsystem owns. Kits may not write in here — see {@link #isReservedPath}. */
    public static final String KITS_PREFIX = "_vance/kits/";

    public static final String INSTALLED_PREFIX = KITS_PREFIX + "installed/";

    public static final String CONFIG_PREFIX = KITS_PREFIX + "config/";

    public static final String MANIFEST_PATH = KITS_PREFIX + "manifest.yaml";

    /**
     * The authored kit descriptor, kept beside the manifest.
     *
     * <p>Exists because the manifest cannot hold it. A manifest states name,
     * description, version, inherits and the encrypted-secrets flag — the five
     * things it can derive from what was installed. Everything else an author
     * writes into a {@code kit.yaml} ({@code sealed}, {@code installable},
     * {@code artifact}, {@code policy}, {@code vendor}, {@code license},
     * {@code homepage}, {@code render}) lived <em>only</em> in the git
     * repository, which had two consequences: an export into a fresh
     * repository silently dropped every one of them, and a project could not
     * serve as a kit source at all without losing the flags that say how the
     * kit may be used.
     *
     * <p>So the project keeps its own copy. Written wherever
     * {@link #saveManifest} is — being a kit source is one state, described by
     * two documents — and read by the exporter as the base it lays the
     * manifest's five fields on top of.
     */
    public static final String DESCRIPTOR_PATH = KITS_PREFIX + "kit.yaml";

    private static final String YAML_SUFFIX = ".yaml";

    /**
     * Floor for explicitly ranked kits, above any plausible epoch second.
     * Saying "configured beats unconfigured" needs the two scales kept
     * apart; long arithmetic makes the headroom a non-question.
     */
    private static final long EXPLICIT_RANK_BASE = 1_000_000_000_000L;

    private final DocumentService documentService;

    // ──────────────────── install records ────────────────────

    /**
     * All installed kits of a project, in layer order: lowest priority
     * first, so a later entry overwrites an earlier one on artefact
     * collision.
     *
     * <p>Order is {@code installedAt} unless the kit's config document
     * overrides it with {@code sortIndex} — the default matches what a
     * user expects without configuring anything ("the kit I installed
     * last wins"), and the override exists for when it doesn't.
     */
    public List<KitInstalledRecordDto> listInLayerOrder(String tenantId, String projectId) {
        List<KitInstalledRecordDto> records = list(tenantId, projectId);
        // Ranks first, sort second. A comparator that reads a document would
        // hit Mongo on every comparison — O(n log n) round trips to order a
        // handful of kits.
        Map<String, Long> ranks = new HashMap<>();
        for (KitInstalledRecordDto record : records) {
            ranks.put(record.getId(), layerRank(tenantId, projectId, record));
        }
        records.sort(Comparator.comparingLong((KitInstalledRecordDto r) -> ranks.get(r.getId()))
                .thenComparing(KitInstalledRecordDto::getId));
        return records;
    }

    /**
     * Position in the layer order — <b>higher wins</b>, and the list is
     * sorted ascending, so the winner comes last.
     *
     * <p>The two sources of a rank are on wildly different scales: a
     * hand-written {@code sortIndex} is a small number, an install time is
     * ~1.8e9 seconds. Comparing them directly would put every configured
     * kit <em>below</em> every unconfigured one — so a user who sets
     * {@code sortIndex: 20} to win would lose, which is precisely
     * backwards. An explicit index therefore ranks above every
     * time-derived one by construction.
     */
    private long layerRank(String tenantId, String projectId, KitInstalledRecordDto record) {
        Integer explicit;
        try {
            explicit = loadConfig(tenantId, projectId, record.getId()).getSortIndex();
        } catch (KitException e) {
            // Same reasoning as the malformed-record skip in list(): the config
            // document is the only kit file a human edits by hand, so it is the
            // likeliest to be broken — and letting it throw here took down
            // `status`, `update-all` and `reapply-all` for every *other* kit in
            // the project with an HTTP 500. Ordering falls back to install time.
            // Applying the policy still fails hard (KitInstaller.apply), which
            // is where a wrong `action:` must not be guessed at.
            log.warn(
                    "KitRecordStore: malformed config for kit '{}' in {}/{} — "
                            + "ordering by install time instead: {}",
                    record.getId(),
                    tenantId,
                    projectId,
                    e.getMessage());
            explicit = null;
        }
        if (explicit != null) return EXPLICIT_RANK_BASE + explicit;
        // No index: install order, most recent wins. Seconds are plenty —
        // two kits installed in the same second fall back to id, which is at
        // least stable.
        return record.getOrigin() != null && record.getOrigin().getInstalledAt() != null
                ? record.getOrigin().getInstalledAt().getEpochSecond()
                : 0L;
    }

    /** Unordered list of every parseable install record in the project. */
    public List<KitInstalledRecordDto> list(String tenantId, String projectId) {
        List<KitInstalledRecordDto> out = new ArrayList<>();
        for (DocumentDocument doc : documentService.listUnderFolder(tenantId, projectId, INSTALLED_PREFIX)) {
            if (!doc.getPath().endsWith(YAML_SUFFIX)) continue;
            String content = readText(doc, doc.getPath());
            if (content == null) continue;
            try {
                out.add(KitYamlMapper.parseInstalledRecord(content));
            } catch (KitException e) {
                // One broken record must not hide the other installed kits —
                // the user needs the list to fix it in the first place.
                log.warn(
                        "KitRecordStore: skipping malformed install record '{}/{}/{}': {}",
                        tenantId,
                        projectId,
                        doc.getPath(),
                        e.getMessage());
            }
        }
        return out;
    }

    public @Nullable KitInstalledRecordDto find(String tenantId, String projectId, String id) {
        for (KitInstalledRecordDto record : list(tenantId, projectId)) {
            if (record.getId().equals(id)) return record;
        }
        return null;
    }

    /**
     * Find the record for a set of source coordinates.
     *
     * <p>The id contains the kit's <i>name</i> for readability, but the
     * identity is {@code (url, path)} alone. Looking up by id would
     * therefore lose the record the moment a kit renames itself in a new
     * version: the update would fork into a second record, prune would
     * find nothing to compare against, and every already-installed file
     * would look like a stranger's under the default keep policy.
     */
    public @Nullable KitInstalledRecordDto findByOrigin(
            String tenantId, String projectId, String url, @Nullable String path) {
        String wanted = KitRecordId.originKey(url, path);
        for (KitInstalledRecordDto record : list(tenantId, projectId)) {
            KitOriginDto origin = record.getOrigin();
            if (origin == null) continue;
            if (wanted.equals(KitRecordId.originKey(origin.getUrl(), origin.getPath()))) {
                return record;
            }
        }
        return null;
    }

    public void save(String tenantId, String projectId, KitInstalledRecordDto record, @Nullable String actor) {
        writeDocument(
                tenantId,
                projectId,
                recordPath(record.getId()),
                KitYamlMapper.writeInstalledRecord(record),
                "Kit: " + record.getKit().getName(),
                actor);
    }

    public void delete(String tenantId, String projectId, String id) {
        deleteDocument(tenantId, projectId, recordPath(id));
    }

    public static String recordPath(String id) {
        return INSTALLED_PREFIX + id + YAML_SUFFIX;
    }

    // ──────────────────── user config ────────────────────

    /**
     * The user's config for one kit, or the defaults when no config
     * document exists — which is the normal case. A malformed config is
     * <b>not</b> silently defaulted: it means the user wrote something
     * they believe is in effect, and quietly ignoring it would apply the
     * opposite of their intent to their own files.
     */
    public KitConfigDto loadConfig(String tenantId, String projectId, String id) {
        Optional<DocumentDocument> doc = documentService.findByPath(tenantId, projectId, configPath(id));
        if (doc.isEmpty()) return KitConfigDto.builder().build();
        String content = readText(doc.get(), configPath(id));
        if (content == null || content.isBlank()) return KitConfigDto.builder().build();
        return KitYamlMapper.parseConfig(content);
    }

    /**
     * Write a config document. Used by the UI's policy editor — the
     * install path never calls this, which is the whole point of keeping
     * config out of the record.
     */
    public void saveConfig(String tenantId, String projectId, String id, KitConfigDto config, @Nullable String actor) {
        writeDocument(
                tenantId, projectId, configPath(id), KitYamlMapper.writeConfig(config), "Kit config: " + id, actor);
    }

    public static String configPath(String id) {
        return CONFIG_PREFIX + id + YAML_SUFFIX;
    }

    // ──────────────────── authoring manifest ────────────────────

    /**
     * The authoring manifest, or {@code null} when the project is not a kit
     * source or its manifest is malformed — the lenient read for callers
     * with a fallback. Callers that must tell the two apart use
     * {@link #loadManifestStrict}.
     */
    public @Nullable KitManifestDto loadManifest(String tenantId, String projectId) {
        ManifestLoad load = loadManifestStrict(tenantId, projectId);
        if (load.parseError() != null) {
            log.warn(
                    "KitRecordStore: manifest at {} is malformed: {} — treating as absent",
                    MANIFEST_PATH,
                    load.parseError());
        }
        return load.manifest();
    }

    /**
     * Manifest load outcome that keeps absent and malformed apart.
     *
     * <p>{@code manifest == null && parseError == null} means the project is
     * not a kit source; a non-null {@code parseError} means it tried to be
     * one and the document does not parse.
     */
    public record ManifestLoad(
            @Nullable KitManifestDto manifest, @Nullable String parseError) {

        static ManifestLoad absent() {
            return new ManifestLoad(null, null);
        }

        static ManifestLoad ok(KitManifestDto manifest) {
            return new ManifestLoad(manifest, null);
        }

        static ManifestLoad broken(String parseError) {
            return new ManifestLoad(null, parseError);
        }
    }

    /**
     * Read the authoring manifest, distinguishing absent from malformed —
     * the validation surface needs the parse error as an answer, not as a
     * warning in the log.
     */
    public ManifestLoad loadManifestStrict(String tenantId, String projectId) {
        Optional<DocumentDocument> doc = documentService.findByPath(tenantId, projectId, MANIFEST_PATH);
        if (doc.isEmpty()) return ManifestLoad.absent();
        String content = readText(doc.get(), MANIFEST_PATH);
        if (content == null) return ManifestLoad.absent();
        try {
            return ManifestLoad.ok(KitYamlMapper.parseManifest(content));
        } catch (KitException e) {
            return ManifestLoad.broken(e.getMessage());
        }
    }

    public void saveManifest(String tenantId, String projectId, KitManifestDto manifest, @Nullable String actor) {
        writeDocument(tenantId, projectId, MANIFEST_PATH, KitYamlMapper.writeManifest(manifest), "Kit Manifest", actor);
    }

    public void removeManifest(String tenantId, String projectId) {
        deleteDocument(tenantId, projectId, MANIFEST_PATH);
        deleteDocument(tenantId, projectId, DESCRIPTOR_PATH);
    }

    /**
     * The authored descriptor of the kit this project is the source of, or
     * {@code null} when there is none.
     *
     * <p>Malformed is treated as absent, same as {@link #loadManifest}: the
     * caller's fallback (the clone's file, then the generated form) is a
     * better outcome than a failed export. Callers that must tell the two
     * apart use {@link #loadDescriptorStrict}.
     */
    public @Nullable KitDescriptorDto loadDescriptor(String tenantId, String projectId) {
        DescriptorLoad load = loadDescriptorStrict(tenantId, projectId);
        if (load.parseError() != null) {
            log.warn(
                    "KitRecordStore: descriptor at {} is malformed: {} — treating as absent",
                    DESCRIPTOR_PATH,
                    load.parseError());
        }
        return load.descriptor();
    }

    /**
     * Descriptor load outcome that keeps absent and malformed apart — same
     * contract as {@link ManifestLoad}, same reason.
     */
    public record DescriptorLoad(
            @Nullable KitDescriptorDto descriptor, @Nullable String parseError) {

        static DescriptorLoad absent() {
            return new DescriptorLoad(null, null);
        }

        static DescriptorLoad ok(KitDescriptorDto descriptor) {
            return new DescriptorLoad(descriptor, null);
        }

        static DescriptorLoad broken(String parseError) {
            return new DescriptorLoad(null, parseError);
        }
    }

    public DescriptorLoad loadDescriptorStrict(String tenantId, String projectId) {
        Optional<DocumentDocument> doc = documentService.findByPath(tenantId, projectId, DESCRIPTOR_PATH);
        if (doc.isEmpty()) return DescriptorLoad.absent();
        String content = readText(doc.get(), DESCRIPTOR_PATH);
        if (content == null) return DescriptorLoad.absent();
        try {
            return DescriptorLoad.ok(KitYamlMapper.parseDescriptor(content));
        } catch (KitException e) {
            return DescriptorLoad.broken(e.getMessage());
        }
    }

    public void saveDescriptor(String tenantId, String projectId, KitDescriptorDto descriptor, @Nullable String actor) {
        writeDocument(
                tenantId,
                projectId,
                DESCRIPTOR_PATH,
                KitYamlMapper.writeDescriptor(descriptor),
                "Kit Descriptor",
                actor);
    }

    // ──────────────────── guard ────────────────────

    /**
     * The kit subsystem's own configuration outside {@link #KITS_PREFIX}:
     * {@code _vance/config/kit-sources.yaml} today, and any {@code kit-*}
     * sibling that joins it. See {@link #isReservedPath}.
     */
    public static final String KIT_CONFIG_PREFIX = "_vance/config/kit-";

    /**
     * True for paths a kit must never ship.
     *
     * <p>Two families, one reason — a kit must not be able to rewrite the
     * rules it is judged by.
     *
     * <ul>
     *   <li>{@link #KITS_PREFIX} — a kit that could write here would forge its
     *       own install record: set a competing kit's policy to {@code ignore},
     *       rewrite ownership, embellish its own descriptor.</li>
     *   <li>{@link #KIT_CONFIG_PREFIX} — {@code kit-sources.yaml} decides the
     *       type, the signature policy and the public key of <b>every</b>
     *       source. A kit installed into {@code _tenant} (a supported case, and
     *       one that targets the whole tenant) could
     *       otherwise ship its own copy with {@code signature: off} for the
     *       attacker's host, and every later install would check nothing.</li>
     * </ul>
     *
     * <p>Harmless for a kit a colleague shares, not harmless for one that was
     * bought. Spec: {@code specification/public/kits.md} §12a.5.
     */
    public static boolean isReservedPath(String documentPath) {
        String normalized = documentPath.startsWith("/") ? documentPath.substring(1) : documentPath;
        return normalized.startsWith(KITS_PREFIX) || normalized.startsWith(KIT_CONFIG_PREFIX);
    }

    // ──────────────────── document plumbing ────────────────────

    private @Nullable String readText(DocumentDocument doc, String path) {
        String content = documentService.readContent(doc);
        if (content != null) return content;
        try (var in = documentService.loadContent(doc)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new KitException("failed to read " + path, e);
        }
    }

    private void writeDocument(
            String tenantId, String projectId, String path, String yaml, String title, @Nullable String actor) {
        Optional<DocumentDocument> existing = documentService.findByPath(tenantId, projectId, path);
        if (existing.isEmpty()) {
            documentService.createText(
                    tenantId, projectId, path, title, List.of("vance", "kit"), yaml, actor, WriteActor.SYSTEM);
            return;
        }
        DocumentDocument doc = existing.get();
        if (documentService.readContent(doc) != null) {
            try {
                documentService.update(
                        doc.getId(),
                        /*title*/ null, /*tags*/
                        null, /*inlineText*/
                        yaml,
                        /*newPath*/ null, /*autoSummary*/
                        null,
                        /*summaryDirty*/ null, /*ragEnabled*/
                        null,
                        /*mimeType*/ null,
                        DocumentService.KIT_IDENTITY,
                        WriteActor.SYSTEM);
                return;
            } catch (IllegalArgumentException e) {
                log.debug("inline update rejected for {} — recreating: {}", path, e.getMessage());
            }
        }
        documentService.delete(doc.getId(), DocumentService.KIT_IDENTITY, WriteActor.SYSTEM);
        documentService.createText(
                tenantId, projectId, path, title, List.of("vance", "kit"), yaml, actor, WriteActor.SYSTEM);
    }

    private void deleteDocument(String tenantId, String projectId, String path) {
        documentService
                .findByPath(tenantId, projectId, path)
                .ifPresent(doc -> documentService.delete(doc.getId(), DocumentService.KIT_IDENTITY, WriteActor.SYSTEM));
    }
}
