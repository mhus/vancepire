package de.mhus.vance.brain.kit;

import static de.mhus.vance.shared.kit.KitYamlSupport.booleanOr;
import static de.mhus.vance.shared.kit.KitYamlSupport.booleanOrFalse;
import static de.mhus.vance.shared.kit.KitYamlSupport.loadMap;
import static de.mhus.vance.shared.kit.KitYamlSupport.parseInstant;
import static de.mhus.vance.shared.kit.KitYamlSupport.requireString;
import static de.mhus.vance.shared.kit.KitYamlSupport.stringOrNull;

import de.mhus.vance.api.kit.InheritArtefactsDto;
import de.mhus.vance.api.kit.KitArtefactDto;
import de.mhus.vance.api.kit.KitArtefactsDto;
import de.mhus.vance.api.kit.KitConfigDto;
import de.mhus.vance.api.kit.KitDescriptorDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.KitInstalledRecordDto;
import de.mhus.vance.api.kit.KitManifestDto;
import de.mhus.vance.api.kit.KitMetadataDto;
import de.mhus.vance.api.kit.KitOriginDto;
import de.mhus.vance.api.kit.KitPolicyDto;
import de.mhus.vance.api.kit.KitPolicyRuleDto;
import de.mhus.vance.api.kit.KitSecretEncoding;
import de.mhus.vance.api.kit.KitSignatureDto;
import de.mhus.vance.api.kit.KitSignaturePolicy;
import de.mhus.vance.api.kit.KitSignatureStatus;
import de.mhus.vance.api.kit.KitSourceDto;
import de.mhus.vance.api.kit.KitSourceType;
import de.mhus.vance.api.kit.KitSourcesDto;
import de.mhus.vance.api.settings.SettingType;
import de.mhus.vance.shared.kit.KitDescriptorParser;
import de.mhus.vance.shared.kit.KitException;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.DumperOptions;
import org.yaml.snakeyaml.Yaml;

/**
 * Map between YAML strings and the kit DTOs. Uses SnakeYAML for both
 * directions — read via {@code Yaml.load} into untyped maps and walk
 * the structure manually so a malformed file fails with a clear
 * message rather than a stack trace.
 *
 * <p>All methods are stateless utilities; instantiation is unnecessary.
 */
public final class KitYamlMapper {

    private KitYamlMapper() {}

    // ──────────────────── kit.yaml ────────────────────

    public static KitDescriptorDto parseDescriptor(String yamlText) {
        return KitDescriptorParser.parse(yamlText);
    }

    public static String writeDescriptor(KitDescriptorDto descriptor) {
        return dump(descriptorMap(descriptor));
    }

    /** Serialisable form of a descriptor, shared by kit.yaml and the record's {@code descriptor:}. */
    private static Map<String, Object> descriptorMap(KitDescriptorDto descriptor) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("name", descriptor.getName());
        root.put("description", descriptor.getDescription());
        if (descriptor.getVersion() != null) {
            root.put("version", descriptor.getVersion());
        }
        if (descriptor.getVendor() != null) root.put("vendor", descriptor.getVendor());
        if (descriptor.getLicense() != null) root.put("license", descriptor.getLicense());
        if (descriptor.getHomepage() != null) root.put("homepage", descriptor.getHomepage());
        if (descriptor.getLicensedTo() != null) {
            root.put("licensedTo", descriptor.getLicensedTo());
        }
        if (descriptor.getPurchaseId() != null) {
            root.put("purchaseId", descriptor.getPurchaseId());
        }
        if (descriptor.getLicenseExpiresAt() != null) {
            root.put("licenseExpiresAt", descriptor.getLicenseExpiresAt().toString());
        }
        if (descriptor.isHasEncryptedSecrets()) {
            root.put("hasEncryptedSecrets", true);
        }
        // Visibility flags only round-trip when they deviate from the
        // default — keeps the export YAML noise-free for normal kits.
        if (descriptor.isArtifact()) {
            root.put("artifact", true);
        }
        if (!descriptor.isInstallable()) {
            root.put("installable", false);
        }
        if (descriptor.isSealed()) {
            root.put("sealed", true);
        }
        if (descriptor.getPolicy() != null) {
            root.put("policy", policyMap(descriptor.getPolicy()));
        }
        if (descriptor.getInherits() != null && !descriptor.getInherits().isEmpty()) {
            List<Map<String, Object>> inherits = new ArrayList<>();
            for (KitInheritDto i : descriptor.getInherits()) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("url", i.getUrl());
                if (i.getPath() != null) e.put("path", i.getPath());
                if (i.getBranch() != null) e.put("branch", i.getBranch());
                if (i.getCommit() != null) e.put("commit", i.getCommit());
                inherits.add(e);
            }
            root.put("inherits", inherits);
        }
        // Round-tripped so a descriptor that passes through an install
        // record comes back out as it went in. Parse and write have to
        // agree on the field set, or a re-export quietly drops it.
        return root;
    }

    // ──────────────────── kits/installed/<id>.yaml ────────────────────

    /**
     * Parse an install record. Unlike the manifest parser this is strict
     * about {@code id} — a record without one cannot be addressed for
     * update or uninstall, so silently tolerating it would produce a
     * ghost entry the user cannot get rid of.
     */
    public static KitInstalledRecordDto parseInstalledRecord(String yamlText) {
        final String label = "kits/installed/*.yaml";
        Map<String, Object> map = loadMap(yamlText, label);

        String id = requireString(map, "id", label);

        Object kitRaw = map.get("kit");
        if (!(kitRaw instanceof Map<?, ?> kitMap)) {
            throw new KitException(label + " must have a 'kit' map");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> kitTyped = (Map<String, Object>) kitMap;
        KitMetadataDto metadata = KitMetadataDto.builder()
                .name(requireString(kitTyped, "name", label + " kit"))
                .description(requireString(kitTyped, "description", label + " kit"))
                .version(stringOrNull(kitTyped.get("version")))
                .build();

        Object originRaw = map.get("origin");
        if (!(originRaw instanceof Map<?, ?> originMap)) {
            throw new KitException(label + " must have an 'origin' map");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> originTyped = (Map<String, Object>) originMap;
        KitOriginDto origin = KitOriginDto.builder()
                .url(requireString(originTyped, "url", label + " origin"))
                .path(stringOrNull(originTyped.get("path")))
                .branch(stringOrNull(originTyped.get("branch")))
                .commit(stringOrNull(originTyped.get("commit")))
                .installedAt(parseInstant(originTyped.get("installedAt")))
                .installedBy(stringOrNull(originTyped.get("installedBy")))
                .build();

        KitDescriptorDto descriptor = null;
        Object descriptorRaw = map.get("descriptor");
        if (descriptorRaw instanceof Map<?, ?> descriptorMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) descriptorMap;
            descriptor = KitDescriptorParser.parse(typed, label + " descriptor");
        }

        KitArtefactsDto artefacts = KitArtefactsDto.builder().build();
        Object artefactsRaw = map.get("artefacts");
        if (artefactsRaw instanceof Map<?, ?> artefactsMap) {
            @SuppressWarnings("unchecked")
            Map<String, Object> typed = (Map<String, Object>) artefactsMap;
            artefacts = KitArtefactsDto.builder()
                    .documents(parseArtefactList(typed.get("documents"), "path", label))
                    .settings(parseArtefactList(typed.get("settings"), "key", label))
                    .build();
        }

        return KitInstalledRecordDto.builder()
                .id(id)
                .kit(metadata)
                .origin(origin)
                .descriptor(descriptor)
                .artefacts(artefacts)
                .hasEncryptedSecrets(booleanOrFalse(map.get("hasEncryptedSecrets")))
                .signatureStatus(parseSignatureStatus(map.get("signatureStatus")))
                .sourceId(stringOrNull(map.get("sourceId")))
                .build();
    }

    /**
     * Tolerant on read: an unknown status is treated as absent rather
     * than failing the whole record. A value we cannot interpret says
     * nothing, and a record that cannot be parsed hides an installed kit
     * from its owner.
     */
    private static @Nullable KitSignatureStatus parseSignatureStatus(@Nullable Object raw) {
        String value = stringOrNull(raw);
        if (value == null) return null;
        try {
            return KitSignatureStatus.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<KitArtefactDto> parseArtefactList(@Nullable Object raw, String idField, String label) {
        List<KitArtefactDto> out = new ArrayList<>();
        if (raw == null) return out;
        if (!(raw instanceof List<?> list)) {
            throw new KitException(label + ": artefacts." + idField + " section must be a list");
        }
        for (Object element : list) {
            if (!(element instanceof Map<?, ?> nested)) continue;
            Map<String, Object> e = (Map<String, Object>) nested;
            String id = stringOrNull(e.get(idField));
            if (id == null) continue;
            out.add(KitArtefactDto.builder()
                    .id(id)
                    .hash(stringOrNull(e.get("hash")))
                    .layer(stringOrNull(e.get("layer")))
                    .build());
        }
        return out;
    }

    public static String writeInstalledRecord(KitInstalledRecordDto record) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("id", record.getId());

        Map<String, Object> kit = new LinkedHashMap<>();
        kit.put("name", record.getKit().getName());
        kit.put("description", record.getKit().getDescription());
        if (record.getKit().getVersion() != null) {
            kit.put("version", record.getKit().getVersion());
        }
        root.put("kit", kit);

        Map<String, Object> origin = new LinkedHashMap<>();
        KitOriginDto o = record.getOrigin();
        origin.put("url", o.getUrl());
        if (o.getPath() != null) origin.put("path", o.getPath());
        if (o.getBranch() != null) origin.put("branch", o.getBranch());
        if (o.getCommit() != null) origin.put("commit", o.getCommit());
        if (o.getInstalledAt() != null)
            origin.put("installedAt", o.getInstalledAt().toString());
        if (o.getInstalledBy() != null) origin.put("installedBy", o.getInstalledBy());
        root.put("origin", origin);

        if (record.getDescriptor() != null) {
            root.put("descriptor", descriptorMap(record.getDescriptor()));
        }

        Map<String, Object> artefacts = new LinkedHashMap<>();
        KitArtefactsDto a = record.getArtefacts();
        if (a != null) {
            if (a.getDocuments() != null && !a.getDocuments().isEmpty()) {
                artefacts.put("documents", writeArtefactList(a.getDocuments(), "path"));
            }
            if (a.getSettings() != null && !a.getSettings().isEmpty()) {
                artefacts.put("settings", writeArtefactList(a.getSettings(), "key"));
            }
        }
        root.put("artefacts", artefacts);

        if (record.isHasEncryptedSecrets()) {
            root.put("hasEncryptedSecrets", true);
        }
        if (record.getSignatureStatus() != null) {
            root.put("signatureStatus", record.getSignatureStatus().name().toLowerCase(Locale.ROOT));
        }
        if (record.getSourceId() != null) {
            root.put("sourceId", record.getSourceId());
        }
        return dump(root);
    }

    private static List<Map<String, Object>> writeArtefactList(List<KitArtefactDto> artefacts, String idField) {
        List<Map<String, Object>> out = new ArrayList<>(artefacts.size());
        for (KitArtefactDto a : artefacts) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put(idField, a.getId());
            if (a.getHash() != null) e.put("hash", a.getHash());
            if (a.getLayer() != null) e.put("layer", a.getLayer());
            out.add(e);
        }
        return out;
    }

    // ──────────────────── kits/config/<id>.yaml ────────────────────

    /**
     * Parse the optional user-authored config document. Hand-written, so
     * every violation names the offending value — this is the one kit
     * file a human edits directly.
     */
    public static KitConfigDto parseConfig(String yamlText) {
        final String label = "kits/config/*.yaml";
        Map<String, Object> map = loadMap(yamlText, label);

        Integer sortIndex = null;
        Object sortRaw = map.get("sortIndex");
        if (sortRaw instanceof Number n) {
            sortIndex = n.intValue();
        } else if (sortRaw != null) {
            try {
                sortIndex = Integer.valueOf(sortRaw.toString().trim());
            } catch (NumberFormatException e) {
                throw new KitException(label + ": sortIndex must be a number, got '" + sortRaw + "'", e);
            }
        }

        return KitConfigDto.builder()
                .sortIndex(sortIndex)
                // Absent means "no opinion", which is what lets the kit's own
                // suggestion through — not the same as an explicit `keep`.
                .policy(map.get("policy") == null ? null : KitDescriptorParser.parsePolicy(map.get("policy"), label))
                .overwriteSecrets(parseOverwriteSecrets(map.get("overwriteSecrets"), label))
                .build();
    }

    /**
     * Read {@code overwriteSecrets:} — strictly, because it decides whether
     * an unattended update may replace a live credential.
     *
     * <p>SnakeYAML resolves {@code yes}/{@code no}/{@code on}/{@code off} to
     * booleans already, so this only has to catch what it did <em>not</em>
     * resolve. Anything else is refused rather than read as false: a value
     * this switch does not understand means the author intended something,
     * and the safe-looking direction would silently be the one they were
     * trying to turn off.
     */
    private static @Nullable Boolean parseOverwriteSecrets(@Nullable Object raw, String label) {
        if (raw == null) return null;
        if (raw instanceof Boolean b) return b;
        String text = raw.toString().trim().toLowerCase(Locale.ROOT);
        if (text.equals("true")) return Boolean.TRUE;
        if (text.equals("false")) return Boolean.FALSE;
        throw new KitException(label + ": overwriteSecrets must be true or false, got '" + raw + "'");
    }

    public static String writeConfig(KitConfigDto config) {
        Map<String, Object> root = new LinkedHashMap<>();
        if (config.getSortIndex() != null) {
            root.put("sortIndex", config.getSortIndex());
        }
        if (config.getPolicy() != null) {
            root.put("policy", policyMap(config.getPolicy()));
        }
        // Written even when false, unlike the other fields: this one is a
        // deliberate "no", and round-tripping it to absent would lose the
        // difference between "decided against" and "never considered".
        if (config.getOverwriteSecrets() != null) {
            root.put("overwriteSecrets", config.getOverwriteSecrets());
        }
        return dump(root);
    }

    /**
     * Serialise a policy, collapsing to the scalar shorthand when there
     * are no exceptions — the common case should not pay for ceremony.
     */
    private static Object policyMap(KitPolicyDto policy) {
        String defaultAction = policy.getDefaultAction().name().toLowerCase(Locale.ROOT);
        if (policy.getRules() == null || policy.getRules().isEmpty()) {
            return defaultAction;
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("default", defaultAction);
        List<Map<String, Object>> rules = new ArrayList<>();
        for (KitPolicyRuleDto r : policy.getRules()) {
            Map<String, Object> e = new LinkedHashMap<>();
            if (r.getDocument() != null) e.put("document", r.getDocument());
            if (r.getSetting() != null) e.put("setting", r.getSetting());
            e.put("action", r.getAction().name().toLowerCase(Locale.ROOT));
            rules.add(e);
        }
        out.put("rules", rules);
        return out;
    }

    // ──────────────────── kit.sig.yaml ────────────────────

    /** Parse a detached kit signature. Every field is required — a partial one verifies nothing. */
    public static KitSignatureDto parseSignature(String yamlText) {
        final String label = KitSignature.SIGNATURE_FILENAME;
        Map<String, Object> map = loadMap(yamlText, label);
        return KitSignatureDto.builder()
                .algorithm(requireString(map, "algorithm", label))
                .keyId(requireString(map, "keyId", label))
                .treeHash(requireString(map, "treeHash", label))
                .signedAt(parseInstant(map.get("signedAt")))
                .signature(requireString(map, "signature", label))
                .build();
    }

    public static String writeSignature(KitSignatureDto signature) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("algorithm", signature.getAlgorithm());
        root.put("keyId", signature.getKeyId());
        root.put("treeHash", signature.getTreeHash());
        if (signature.getSignedAt() != null) {
            root.put("signedAt", signature.getSignedAt().toString());
        }
        root.put("signature", signature.getSignature());
        return dump(root);
    }

    // ──────────────────── config/kit-sources.yaml ────────────────────

    /**
     * Parse the tenant's source configuration.
     *
     * <p>Strict on every field, because this document decides where a
     * tenant's kits may come from. A typo that silently degrades to
     * "unconfigured" would quietly turn a required signature into no
     * signature at all — so an unreadable entry is an error, not a
     * shrug.
     */
    @SuppressWarnings("unchecked")
    public static KitSourcesDto parseSources(String yamlText) {
        final String label = "kit-sources.yaml";
        // Strict about duplicate keys, unlike the other kit files: a second
        // `publicKeys` entry under the same id (or a second `signature:`)
        // would otherwise silently replace the first, and which key a source
        // trusts is not something to leave to the order of lines.
        Map<String, Object> map = loadMap(yamlText, label, false);

        List<KitSourceDto> sources = new ArrayList<>();
        Object raw = map.get("sources");
        if (raw == null) return KitSourcesDto.builder().sources(sources).build();
        if (!(raw instanceof List<?> list)) {
            throw new KitException(label + ": 'sources' must be a list");
        }
        Set<String> seenIds = new java.util.LinkedHashSet<>();
        for (int i = 0; i < list.size(); i++) {
            String entryLabel = label + " sources[" + i + "]";
            if (!(list.get(i) instanceof Map<?, ?> nested)) {
                throw new KitException(entryLabel + " must be a map");
            }
            Map<String, Object> e = (Map<String, Object>) nested;
            String id = requireString(e, "id", entryLabel);
            if (!seenIds.add(id)) {
                throw new KitException(entryLabel + ": duplicate source id '" + id + "'");
            }
            KitSourceType type = parseSourceType(requireString(e, "type", entryLabel), entryLabel);
            if (e.containsKey("publicKey")) {
                // Refused rather than read as a one-key ring: the single key
                // had no id, and a ring without ids cannot pick a key — so
                // there is no faithful translation, only a guess that would
                // quietly trust the key under whatever id a kit claims.
                throw new KitException(entryLabel + ": 'publicKey' was replaced by 'publicKeys', a map"
                        + " from the key id a kit's signature names to its PEM key"
                        + " (publicKeys: {<keyId>: |-----BEGIN PUBLIC KEY-----…})");
            }
            sources.add(KitSourceDto.builder()
                    .id(id)
                    .type(type)
                    .url(requireString(e, "url", entryLabel))
                    .signature(
                            e.get("signature") == null
                                    ? KitSignaturePolicy.defaultFor(type)
                                    : parseSignaturePolicy(e.get("signature"), entryLabel))
                    .publicKeys(parsePublicKeys(e.get("publicKeys"), entryLabel))
                    .storeUrl(stringOrNull(e.get("storeUrl")))
                    .title(stringOrNull(e.get("title")))
                    .build());
        }
        return KitSourcesDto.builder().sources(sources).build();
    }

    /**
     * The key ring of a source: key id → PEM public key. Null when absent,
     * so the default library's fallback to its bundled keys can tell "said
     * nothing" from a ring — an empty map is refused for the same reason.
     *
     * <p>Every key is parsed here, not only when a kit is verified: a broken
     * PEM found at verification time can only be reported as a failed
     * signature ("wrong key, or the signature was altered"), which sends the
     * user looking at the kit instead of at this file. Two ids that are equal
     * after trimming are refused for the same reason duplicate YAML keys are.
     */
    private static @Nullable Map<String, String> parsePublicKeys(@Nullable Object raw, String label) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            throw new KitException(label + ": 'publicKeys' must be a non-empty map of key id to PEM public key");
        }
        Map<String, String> keys = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (!(entry.getKey() instanceof String keyId)
                    || keyId.isBlank()
                    || !(entry.getValue() instanceof String pem)
                    || pem.isBlank()) {
                throw new KitException(
                        label + ": 'publicKeys' entry '" + entry.getKey() + "' must map a key id to a PEM public key");
            }
            String id = keyId.trim();
            if (keys.containsKey(id)) {
                throw new KitException(label + ": 'publicKeys' names key id '" + id + "' more than once");
            }
            try {
                KitSignature.parsePublicKey(pem);
            } catch (GeneralSecurityException | IllegalArgumentException e) {
                throw new KitException(
                        label + ": 'publicKeys' entry '" + id + "' is not a PEM-encoded " + KitSignature.ALGORITHM
                                + " public key (" + e.getMessage() + ")",
                        e);
            }
            keys.put(id, pem);
        }
        return keys;
    }

    private static KitSourceType parseSourceType(String raw, String label) {
        try {
            return KitSourceType.valueOf(raw.trim().toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new KitException(
                    label + ": unknown source type '" + raw.trim()
                            + "' — expected one of git, folder, library, project",
                    e);
        }
    }

    /**
     * Parse a signature policy, working around a YAML trap: in YAML 1.1
     * the bare word {@code off} is a <em>boolean</em>, so
     * {@code signature: off} arrives here as {@code false} and never as
     * the string anyone typed. Rejecting that would fail the most
     * obvious way to write the most common setting.
     *
     * <p>{@code true} is refused rather than guessed — {@code on} would
     * be its source, and "on" says nothing about whether signatures are
     * merely checked or actually required.
     */
    private static KitSignaturePolicy parseSignaturePolicy(Object raw, String label) {
        if (Boolean.FALSE.equals(raw)) return KitSignaturePolicy.OFF;
        if (Boolean.TRUE.equals(raw)) {
            throw new KitException(
                    label + ": signature must say how strict it is — " + "write 'required' or 'warn', not 'on'/'true'");
        }
        String value = raw.toString().trim();
        try {
            return KitSignaturePolicy.valueOf(value.toUpperCase(Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new KitException(
                    label + ": unknown signature policy '" + value + "' — expected one of off, warn, required", e);
        }
    }

    public static String writeSources(KitSourcesDto sources) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (KitSourceDto s : sources.getSources()) {
            Map<String, Object> e = new LinkedHashMap<>();
            e.put("id", s.getId());
            e.put("type", s.getType().name().toLowerCase(Locale.ROOT));
            e.put("url", s.getUrl());
            e.put("signature", s.getSignature().name().toLowerCase(Locale.ROOT));
            if (s.getPublicKeys() != null && !s.getPublicKeys().isEmpty()) {
                e.put("publicKeys", new LinkedHashMap<>(s.getPublicKeys()));
            }
            // Parse and write have to agree on the field set, or a re-export
            // quietly drops it — the same rule descriptorMap states above.
            if (s.getStoreUrl() != null) e.put("storeUrl", s.getStoreUrl());
            if (s.getTitle() != null) e.put("title", s.getTitle());
            out.add(e);
        }
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("sources", out);
        return dump(root);
    }

    // ──────────────────── kit-manifest.yaml ────────────────────

    public static KitManifestDto parseManifest(String yamlText) {
        Map<String, Object> map = loadMap(yamlText, "kit-manifest.yaml");

        Object kitRaw = map.get("kit");
        if (!(kitRaw instanceof Map<?, ?> kitMap)) {
            throw new KitException("kit-manifest.yaml must have a 'kit' map");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> kitTyped = (Map<String, Object>) kitMap;
        KitMetadataDto metadata = KitMetadataDto.builder()
                .name(requireString(kitTyped, "name", "kit-manifest.yaml kit"))
                .description(requireString(kitTyped, "description", "kit-manifest.yaml kit"))
                .version(stringOrNull(kitTyped.get("version")))
                .build();

        Object originRaw = map.get("origin");
        if (!(originRaw instanceof Map<?, ?> originMap)) {
            throw new KitException("kit-manifest.yaml must have an 'origin' map");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> originTyped = (Map<String, Object>) originMap;
        KitOriginDto origin = KitOriginDto.builder()
                .url(requireString(originTyped, "url", "kit-manifest.yaml origin"))
                .path(stringOrNull(originTyped.get("path")))
                .branch(stringOrNull(originTyped.get("branch")))
                .commit(stringOrNull(originTyped.get("commit")))
                .installedAt(parseInstant(originTyped.get("installedAt")))
                .installedBy(stringOrNull(originTyped.get("installedBy")))
                .build();

        List<KitInheritDto> inherits = new ArrayList<>();
        Object inheritsRaw = map.get("inherits");
        if (inheritsRaw instanceof List<?> list) {
            for (int i = 0; i < list.size(); i++) {
                Object element = list.get(i);
                if (!(element instanceof Map<?, ?> nested)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> e = (Map<String, Object>) nested;
                String url = stringOrNull(e.get("url"));
                if (url == null) continue;
                inherits.add(KitInheritDto.builder()
                        .url(url)
                        .path(stringOrNull(e.get("path")))
                        .branch(stringOrNull(e.get("branch")))
                        .commit(stringOrNull(e.get("commit")))
                        .build());
            }
        }

        List<InheritArtefactsDto> inheritArtefacts = new ArrayList<>();
        Object inheritArtefactsRaw = map.get("inheritArtefacts");
        if (inheritArtefactsRaw instanceof List<?> list) {
            for (Object element : list) {
                if (!(element instanceof Map<?, ?> nested)) continue;
                @SuppressWarnings("unchecked")
                Map<String, Object> e = (Map<String, Object>) nested;
                String name = stringOrNull(e.get("name"));
                if (name == null) continue;
                inheritArtefacts.add(InheritArtefactsDto.builder()
                        .name(name)
                        .documents(stringList(e.get("documents")))
                        .settings(stringList(e.get("settings")))
                        .tools(stringList(e.get("tools")))
                        .build());
            }
        }

        return KitManifestDto.builder()
                .kit(metadata)
                .origin(origin)
                .documents(stringList(map.get("documents")))
                .settings(stringList(map.get("settings")))
                .tools(stringList(map.get("tools")))
                .inherits(inherits)
                .resolvedInherits(stringList(map.get("resolvedInherits")))
                .inheritArtefacts(inheritArtefacts)
                .hasEncryptedSecrets(booleanOrFalse(map.get("hasEncryptedSecrets")))
                .build();
    }

    public static String writeManifest(KitManifestDto manifest) {
        Map<String, Object> root = new LinkedHashMap<>();

        Map<String, Object> kit = new LinkedHashMap<>();
        kit.put("name", manifest.getKit().getName());
        kit.put("description", manifest.getKit().getDescription());
        if (manifest.getKit().getVersion() != null) {
            kit.put("version", manifest.getKit().getVersion());
        }
        root.put("kit", kit);

        Map<String, Object> origin = new LinkedHashMap<>();
        origin.put("url", manifest.getOrigin().getUrl());
        if (manifest.getOrigin().getPath() != null)
            origin.put("path", manifest.getOrigin().getPath());
        if (manifest.getOrigin().getBranch() != null)
            origin.put("branch", manifest.getOrigin().getBranch());
        if (manifest.getOrigin().getCommit() != null)
            origin.put("commit", manifest.getOrigin().getCommit());
        if (manifest.getOrigin().getInstalledAt() != null) {
            origin.put("installedAt", manifest.getOrigin().getInstalledAt().toString());
        }
        if (manifest.getOrigin().getInstalledBy() != null) {
            origin.put("installedBy", manifest.getOrigin().getInstalledBy());
        }
        root.put("origin", origin);

        if (manifest.getDocuments() != null && !manifest.getDocuments().isEmpty()) {
            root.put("documents", new ArrayList<>(manifest.getDocuments()));
        }
        if (manifest.getSettings() != null && !manifest.getSettings().isEmpty()) {
            root.put("settings", new ArrayList<>(manifest.getSettings()));
        }
        if (manifest.getTools() != null && !manifest.getTools().isEmpty()) {
            root.put("tools", new ArrayList<>(manifest.getTools()));
        }
        if (manifest.getInherits() != null && !manifest.getInherits().isEmpty()) {
            List<Map<String, Object>> serialized = new ArrayList<>();
            for (KitInheritDto i : manifest.getInherits()) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("url", i.getUrl());
                if (i.getPath() != null) e.put("path", i.getPath());
                if (i.getBranch() != null) e.put("branch", i.getBranch());
                if (i.getCommit() != null) e.put("commit", i.getCommit());
                serialized.add(e);
            }
            root.put("inherits", serialized);
        }
        if (manifest.getResolvedInherits() != null
                && !manifest.getResolvedInherits().isEmpty()) {
            root.put("resolvedInherits", new ArrayList<>(manifest.getResolvedInherits()));
        }
        if (manifest.getInheritArtefacts() != null
                && !manifest.getInheritArtefacts().isEmpty()) {
            List<Map<String, Object>> serialized = new ArrayList<>();
            for (InheritArtefactsDto i : manifest.getInheritArtefacts()) {
                Map<String, Object> e = new LinkedHashMap<>();
                e.put("name", i.getName());
                if (i.getDocuments() != null && !i.getDocuments().isEmpty()) {
                    e.put("documents", new ArrayList<>(i.getDocuments()));
                }
                if (i.getSettings() != null && !i.getSettings().isEmpty()) {
                    e.put("settings", new ArrayList<>(i.getSettings()));
                }
                if (i.getTools() != null && !i.getTools().isEmpty()) {
                    e.put("tools", new ArrayList<>(i.getTools()));
                }
                serialized.add(e);
            }
            root.put("inheritArtefacts", serialized);
        }
        if (manifest.isHasEncryptedSecrets()) {
            root.put("hasEncryptedSecrets", true);
        }
        return dump(root);
    }

    // ──────────────────── settings/<key>.yaml ────────────────────

    /**
     * One {@code settings/<key>.yaml} file.
     *
     * @param encoding how {@code value} is encoded; only consulted for
     *        encrypted types, and {@link KitSecretEncoding#VAULT} for
     *        everything else so a caller never has to special-case it
     */
    public record ParsedSetting(
            SettingType type,
            @Nullable String value,
            @Nullable String description,
            KitSecretEncoding encoding) {

        /** The shape every caller that does not ship a credential wants. */
        public ParsedSetting(SettingType type, @Nullable String value, @Nullable String description) {
            this(type, value, description, KitSecretEncoding.DEFAULT);
        }
    }

    // ──────────────────── template.yaml ────────────────────

    /**
     * Parse the {@code template.yaml} sibling of a kit's {@code kit.yaml}.
     * Tool-template kits carry this extra manifest to declare which
     * inputs the apply step needs — see
     * {@link TemplateDescriptor}.
     *
     * @param yamlText file content
     * @return parsed descriptor; never null
     * @throws KitException on schema violation (missing name, bad type, …)
     */
    @SuppressWarnings("unchecked")
    public static TemplateDescriptor parseTemplate(String yamlText) {
        Map<String, Object> map = loadMap(yamlText, "template.yaml");
        String name = requireString(map, "name", "template.yaml");
        String title = stringOrNull(map.get("title"));
        String description = stringOrNull(map.get("description"));
        String icon = stringOrNull(map.get("icon"));

        List<TemplateInput> inputs = new ArrayList<>();
        Object inputsRaw = map.get("inputs");
        if (inputsRaw instanceof List<?> list) {
            int idx = 0;
            for (Object e : list) {
                if (!(e instanceof Map<?, ?> m)) {
                    throw new KitException("template.yaml: inputs[" + idx + "] must be a map");
                }
                try {
                    inputs.add(parseInput((Map<String, Object>) m));
                } catch (IllegalArgumentException ex) {
                    throw new KitException("template.yaml: " + ex.getMessage(), ex);
                }
                idx++;
            }
        }
        // Reject duplicate input names — would silently win/lose in the
        // substitution map and is always a config bug.
        java.util.Set<String> seen = new java.util.LinkedHashSet<>();
        for (TemplateInput i : inputs) {
            if (!seen.add(i.name())) {
                throw new KitException("template.yaml: duplicate input name '" + i.name() + "'");
            }
        }

        TemplatePostInstall postInstall = null;
        Object piRaw = map.get("postInstall");
        if (piRaw instanceof Map<?, ?> piMap) {
            try {
                postInstall = parsePostInstall((Map<String, Object>) piMap);
            } catch (IllegalArgumentException ex) {
                throw new KitException("template.yaml: " + ex.getMessage(), ex);
            }
        }

        List<TemplateDerived> derived = parseDerived(map.get("derived"), inputs);
        List<TemplateDocumentOverlay> documents = parseDocumentsOverlay(map.get("documents"), inputs);

        return new TemplateDescriptor(
                name, title, description, icon, List.copyOf(inputs), derived, documents, postInstall);
    }

    @SuppressWarnings("unchecked")
    private static List<TemplateDerived> parseDerived(@Nullable Object raw, List<TemplateInput> inputs) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new KitException("template.yaml: 'derived' must be a list");
        }
        // Build a lookup of multi-select input names + their choice values
        // so we can validate `from` and `perChoice` keys at parse time.
        Map<String, java.util.Set<String>> multiSelectChoices = new LinkedHashMap<>();
        for (TemplateInput in : inputs) {
            if (in.type() == TemplateInputType.MULTI_SELECT) {
                multiSelectChoices.put(in.name(), new java.util.LinkedHashSet<>(in.choiceValues()));
            }
        }
        List<TemplateDerived> out = new ArrayList<>();
        java.util.Set<String> seenNames = new java.util.LinkedHashSet<>();
        int idx = 0;
        for (Object el : list) {
            if (!(el instanceof Map<?, ?> mm)) {
                throw new KitException("template.yaml: derived[" + idx + "] must be a map");
            }
            Map<String, Object> mp = (Map<String, Object>) mm;
            try {
                TemplateDerived d = parseDerivedOne(mp, multiSelectChoices);
                if (!seenNames.add(d.name())) {
                    throw new IllegalArgumentException("duplicate derived name '" + d.name() + "'");
                }
                // Also forbid name collisions with inputs (would mask the input).
                for (TemplateInput in : inputs) {
                    if (in.name().equals(d.name())) {
                        throw new IllegalArgumentException("derived '" + d.name() + "' shadows input of the same name");
                    }
                }
                out.add(d);
            } catch (IllegalArgumentException e) {
                throw new KitException("template.yaml: derived[" + idx + "]: " + e.getMessage(), e);
            }
            idx++;
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static TemplateDerived parseDerivedOne(
            Map<String, Object> mp, Map<String, java.util.Set<String>> multiSelectChoices) {
        String name = stringOrNull(mp.get("name"));
        if (name == null) {
            throw new IllegalArgumentException("'name' is required");
        }
        TemplateDerived.Kind kind = TemplateDerived.Kind.parse(stringOrNull(mp.get("kind")), name);
        String from = stringOrNull(mp.get("from"));
        if (from == null) {
            throw new IllegalArgumentException("derived '" + name + "': 'from' (multi-select input name) is required");
        }
        java.util.Set<String> allowedChoices = multiSelectChoices.get(from);
        if (allowedChoices == null) {
            throw new IllegalArgumentException("derived '" + name + "': 'from' must reference a multi-select input "
                    + "(known multi-select inputs: " + multiSelectChoices.keySet() + ")");
        }
        List<String> base = stringList(mp.get("base"));
        Map<String, List<String>> perChoice = new LinkedHashMap<>();
        Object perChoiceRaw = mp.get("perChoice");
        if (perChoiceRaw != null) {
            if (!(perChoiceRaw instanceof Map<?, ?> pm)) {
                throw new IllegalArgumentException("derived '" + name + "': perChoice must be a map");
            }
            for (Map.Entry<?, ?> e : pm.entrySet()) {
                String key = e.getKey() == null ? null : e.getKey().toString();
                if (key == null) continue;
                if (!allowedChoices.contains(key)) {
                    throw new IllegalArgumentException("derived '" + name + "': perChoice key '" + key
                            + "' is not a value of input '" + from
                            + "' (allowed: " + allowedChoices + ")");
                }
                perChoice.put(key, stringList(e.getValue()));
            }
        }
        return new TemplateDerived(name, kind, from, base, perChoice);
    }

    @SuppressWarnings("unchecked")
    private static List<TemplateDocumentOverlay> parseDocumentsOverlay(
            @Nullable Object raw, List<TemplateInput> inputs) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new KitException("template.yaml: 'documents' must be a list");
        }
        // Collect all known multi-select choice values across all multi-select
        // inputs (we accept overlay-`requires` referring to any of them).
        java.util.Set<String> knownChoices = new java.util.LinkedHashSet<>();
        for (TemplateInput in : inputs) {
            if (in.type() == TemplateInputType.MULTI_SELECT) {
                knownChoices.addAll(in.choiceValues());
            }
        }
        List<TemplateDocumentOverlay> out = new ArrayList<>();
        java.util.Set<String> seenPaths = new java.util.LinkedHashSet<>();
        int idx = 0;
        for (Object el : list) {
            if (!(el instanceof Map<?, ?> mm)) {
                throw new KitException("template.yaml: documents[" + idx + "] must be a map");
            }
            Map<String, Object> mp = (Map<String, Object>) mm;
            try {
                String path = stringOrNull(mp.get("path"));
                if (path == null) {
                    throw new IllegalArgumentException("'path' is required");
                }
                if (!seenPaths.add(path)) {
                    throw new IllegalArgumentException("duplicate path '" + path + "'");
                }
                List<String> requires = stringOrList(mp.get("requires"));
                if (knownChoices.isEmpty()) {
                    throw new IllegalArgumentException("documents overlay on '" + path
                            + "': requires a multi-select input " + "(none declared in template.yaml)");
                }
                for (String r : requires) {
                    if (!knownChoices.contains(r)) {
                        throw new IllegalArgumentException("documents '" + path + "': requires '" + r
                                + "' is not a known multi-select choice value "
                                + "(known: " + knownChoices + ")");
                    }
                }
                out.add(new TemplateDocumentOverlay(path, requires));
            } catch (IllegalArgumentException e) {
                throw new KitException("template.yaml: documents[" + idx + "]: " + e.getMessage(), e);
            }
            idx++;
        }
        return out;
    }

    /**
     * Accepts either a single string or a list of strings — used for
     * {@code documents.requires:} which is naturally one-or-many.
     */
    private static List<String> stringOrList(@Nullable Object raw) {
        if (raw == null) return List.of();
        if (raw instanceof List<?>) return stringList(raw);
        return List.of(raw.toString());
    }

    @SuppressWarnings("unchecked")
    private static TemplateInput parseInput(Map<String, Object> m) {
        String inputName = stringOrNull(m.get("name"));
        if (inputName == null) {
            throw new IllegalArgumentException("input: 'name' is required");
        }
        TemplateInputType type = TemplateInputType.parse(stringOrNull(m.get("type")), inputName);
        String label = stringOrNull(m.get("label"));
        String help = stringOrNull(m.get("help"));
        boolean required = booleanOr(m.get("required"), true);
        String defaultValue = stringOrNull(m.get("default"));
        List<TemplateChoice> choices = parseChoices(m.get("choices"), inputName);
        TemplateInputTarget target = parseTarget(m.get("target"), inputName);
        return new TemplateInput(inputName, type, label, help, required, defaultValue, choices, target);
    }

    /**
     * Accepts both the v1 flat string-list shape ({@code [a, b, c]}) and
     * the v2 richer map-list shape
     * ({@code [{value: a, label: A, default: true}, …]}).
     *
     * <p>For multi-select, per-choice defaults can only be expressed via
     * the map form — the flat form is allowed for compatibility but
     * defaults to {@code default=false} per choice. The string form is
     * deliberately permitted so existing v1 single-select templates keep
     * parsing unchanged.
     */
    @SuppressWarnings("unchecked")
    private static List<TemplateChoice> parseChoices(@Nullable Object raw, String inputName) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalArgumentException("input '" + inputName + "': choices must be a list");
        }
        List<TemplateChoice> out = new ArrayList<>(list.size());
        int idx = 0;
        for (Object el : list) {
            if (el == null) {
                throw new IllegalArgumentException("input '" + inputName + "': choices[" + idx + "] is null");
            }
            if (el instanceof Map<?, ?> mm) {
                Map<String, Object> mp = (Map<String, Object>) mm;
                String value = stringOrNull(mp.get("value"));
                if (value == null) {
                    throw new IllegalArgumentException(
                            "input '" + inputName + "': choices[" + idx + "]: 'value' is required");
                }
                String label = stringOrNull(mp.get("label"));
                boolean dflt = booleanOr(mp.get("default"), false);
                out.add(new TemplateChoice(value, label, dflt));
            } else {
                out.add(new TemplateChoice(el.toString(), null, false));
            }
            idx++;
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static TemplateInputTarget parseTarget(@Nullable Object raw, String inputName) {
        if (raw == null) return TemplateInputTarget.documentInline();
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalArgumentException("input '" + inputName + "': target must be a map");
        }
        Map<String, Object> tm = (Map<String, Object>) m;
        String kindRaw = stringOrNull(tm.get("kind"));
        if (kindRaw == null || "document-inline".equalsIgnoreCase(kindRaw) || "inline".equalsIgnoreCase(kindRaw)) {
            return TemplateInputTarget.documentInline();
        }
        if (!"setting".equalsIgnoreCase(kindRaw)) {
            throw new IllegalArgumentException(
                    "input '" + inputName + "': target.kind must be 'setting' or 'document-inline'");
        }
        TemplateInputTarget.Scope scope = TemplateInputTarget.Scope.parse(stringOrNull(tm.get("scope")), inputName);
        String project = stringOrNull(tm.get("project"));
        String key = stringOrNull(tm.get("key"));
        if (key == null) {
            throw new IllegalArgumentException("input '" + inputName + "': target.key is required for kind=setting");
        }
        if (scope == TemplateInputTarget.Scope.PROJECT && project == null) {
            // project=null means "apply to the project the kit is being
            // applied to" — explicit choice, validated at apply time.
        }
        return new TemplateInputTarget(TemplateInputTarget.Kind.SETTING, scope, project, key);
    }

    private static TemplatePostInstall parsePostInstall(Map<String, Object> m) {
        TemplatePostInstall.Kind kind = TemplatePostInstall.Kind.parse(stringOrNull(m.get("kind")));
        String message = stringOrNull(m.get("message"));
        return new TemplatePostInstall(kind, message);
    }

    // ──────────────────── settings/*.yaml ────────────────────

    public static ParsedSetting parseSetting(String yamlText, String filename) {
        Map<String, Object> map = loadMap(yamlText, filename);
        String typeRaw = requireString(map, "type", filename);
        SettingType type;
        try {
            type = SettingType.valueOf(typeRaw.trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new KitException(filename + ": unknown setting type '" + typeRaw + "'", e);
        }
        Object valueRaw = map.get("value");
        String value = valueRaw == null ? null : valueRaw.toString();
        return new ParsedSetting(
                type, value, stringOrNull(map.get("description")), parseEncoding(map.get("encoding"), type, filename));
    }

    /**
     * Read the {@code encoding:} line.
     *
     * <p>Two refusals rather than a lenient default. An unknown word is a
     * typo in a security-relevant field, and taking it as {@code vault}
     * would turn {@code encoding: plian} into a decryption failure three
     * layers away. And the field on a type that has nothing to encode means
     * the author believed something about this file that is not true —
     * most likely that it would be encrypted.
     */
    private static KitSecretEncoding parseEncoding(@Nullable Object raw, SettingType type, String filename) {
        if (raw == null) return KitSecretEncoding.DEFAULT;
        KitSecretEncoding encoding;
        try {
            encoding = KitSecretEncoding.valueOf(raw.toString().trim().toUpperCase());
        } catch (IllegalArgumentException e) {
            throw new KitException(
                    filename + ": unknown setting encoding '" + raw + "' — expected one of vault, server", e);
        }
        if (!type.encrypted()) {
            throw new KitException(
                    filename + ": encoding is only meaningful for an encrypted " + "setting type, not for " + type);
        }
        return encoding;
    }

    public static String writeSetting(ParsedSetting setting) {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("type", setting.type().name());
        // Omitted at the default, so an export keeps producing the file it
        // always did and a diff against an older kit shows nothing new.
        if (setting.encoding() != KitSecretEncoding.DEFAULT) {
            root.put("encoding", setting.encoding().name().toLowerCase());
        }
        if (setting.value() != null) root.put("value", setting.value());
        if (setting.description() != null) root.put("description", setting.description());
        return dump(root);
    }

    // ──────────────────── helpers ────────────────────

    private static String dump(Map<String, Object> map) {
        DumperOptions options = new DumperOptions();
        options.setDefaultFlowStyle(DumperOptions.FlowStyle.BLOCK);
        options.setIndent(2);
        options.setPrettyFlow(true);
        return new Yaml(options).dump(map);
    }

    private static List<String> stringList(@Nullable Object v) {
        if (v == null) return new ArrayList<>();
        if (!(v instanceof List<?> list)) {
            throw new KitException("expected a list, got " + v.getClass().getSimpleName());
        }
        List<String> result = new ArrayList<>();
        for (Object e : list) {
            if (e == null) continue;
            String s = e.toString().trim();
            if (!s.isEmpty()) result.add(s);
        }
        return result;
    }
}
