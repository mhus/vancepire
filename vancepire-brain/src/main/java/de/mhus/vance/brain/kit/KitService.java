package de.mhus.vance.brain.kit;

import de.mhus.vance.api.kit.KitAuthoringRequestDto;
import de.mhus.vance.api.kit.KitAuthoringValidationDto;
import de.mhus.vance.api.kit.KitConfigDto;
import de.mhus.vance.api.kit.KitDescriptorDto;
import de.mhus.vance.api.kit.KitExportRequestDto;
import de.mhus.vance.api.kit.KitImportMode;
import de.mhus.vance.api.kit.KitImportRequestDto;
import de.mhus.vance.api.kit.KitInheritDto;
import de.mhus.vance.api.kit.KitInstalledRecordDto;
import de.mhus.vance.api.kit.KitManifestDto;
import de.mhus.vance.api.kit.KitMetadataDto;
import de.mhus.vance.api.kit.KitOperationResultDto;
import de.mhus.vance.api.kit.KitOriginDto;
import de.mhus.vance.shared.kit.KitException;
import de.mhus.vance.shared.megadodo.MegadodoService;
import de.mhus.vance.shared.project.ProjectService;
import de.mhus.vance.shared.settings.SettingWriteOrigin;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;

/**
 * Public entry point for the kit subsystem. Wraps the
 * loader/resolver/installer/exporter chain in clean
 * {@code install/update/uninstall/apply/export/status} verbs.
 *
 * <p>A project holds any number of installed kits, one install record
 * each. Installing is the everyday act; marking a project as a kit
 * <i>source</i> (the authoring manifest, which {@code export} works
 * from) is a separate, opt-in decision — see {@link #promoteToAuthoring}.
 *
 * <p>Every operation is project-scoped — the caller passes the target
 * project explicitly. Whether that's a regular project, the
 * tenant-wide {@code _tenant} project, or a per-user
 * {@code _user_<id>} project does not matter to the service.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class KitService {

    private final KitResolver resolver;
    private final KitInstaller installer;
    private final KitExporter exporter;
    private final KitWorkspace workspace;
    private final KitRecordStore recordStore;
    private final KitLegacyMigrator legacyMigrator;
    private final ProjectService projectService;
    private final TemplateApplier templateApplier;
    private final KitStoreCredentials storeCredentials;
    /**
     * The activity feed. Here rather than at any one caller, so the admin
     * REST surface, the LLM tools, project-create and provisioning all
     * produce the same rows — and so the one path that runs unattended is
     * not the one path that stays silent.
     */
    private final MegadodoService megadodo;

    private final KitAuthoringValidator authoringValidator;
    /**
     * Install / update / apply a kit. The {@code mode} on the request
     * selects the variant: {@code INSTALL} and {@code UPDATE} write an
     * install record, {@code APPLY} deliberately writes nothing but the
     * artefacts themselves.
     */
    public KitOperationResultDto importKit(
            String tenantId, KitImportRequestDto request, @Nullable String actor, SettingWriteOrigin origin) {
        validateImport(request);
        requireProject(tenantId, request.getProjectId());
        // APPLY is the untracked splat: no record, no update path, no export
        // (kits.md §6.4). Writing the authoring manifest anyway produced
        // exactly the state that combination is meant to exclude — a project
        // that can export a kit it has no record of. The two checkboxes sit
        // next to each other in the UI, so this needs saying rather than
        // assuming.
        if (request.getMode() == KitImportMode.APPLY && request.isWriteManifest()) {
            throw new KitException("apply cannot write the authoring manifest — apply leaves"
                    + " no trace by design. Use install or update if this project should"
                    + " become the source of this kit.");
        }

        // One lookup for the whole operation: which store account this
        // installation is signed in to, and the credential to fetch with.
        // Both the resolve and the install below need it, and asking twice
        // could answer differently if a setting changed in between.
        // Params ride along on the access object because that is what reaches
        // the loader; they are not a credential and not identity, but a source
        // that assembles per request cannot be served without them.
        KitAccess access = storeCredentials
                .resolve(
                        tenantId,
                        request.getProjectId(),
                        actor,
                        request.getSource() == null ? null : request.getSource().getUrl(),
                        request.getToken())
                // Absent means on — see the field's own note for why it is a
                // Boolean rather than a boolean with a default.
                .withCopySecrets(request.getCopySecrets() == null || request.getCopySecrets());

        // One trace per operation. The feed UI folds rows by it, so an id
        // that outlived the operation would collapse a kit's whole history
        // into a single entry.
        String traceId = UUID.randomUUID().toString();
        // The best name available before the descriptor is read — and the
        // only one there will be if the resolve is what fails.
        String subject = request.getSource().getPath() == null
                        || request.getSource().getPath().isBlank()
                ? request.getSource().getUrl()
                : request.getSource().getPath();

        KitResolver.ResolvedKit resolved = null;
        try {
            resolved = resolver.resolve(access, request.getSource());
            KitDescriptorDto top = resolved.topLayer();
            validateResolvedTopLayer(top, request.isWriteManifest());

            // Identity is the source coordinates, so "install what is already
            // installed" is not an error we can silently absorb — the user
            // would expect an update and get a surprise re-write instead.
            // By origin, not by derived id: the installer resolves the previous
            // record that way because identity is (url, path). Looking it up by
            // id here would miss a kit that renamed itself — INSTALL would then
            // slip through and silently perform an update, which is the exact
            // surprise this guard exists to prevent.
            KitInstalledRecordDto existing = recordStore.findByOrigin(
                    tenantId,
                    request.getProjectId(),
                    request.getSource().getUrl(),
                    request.getSource().getPath());
            if (request.getMode() == KitImportMode.INSTALL && existing != null) {
                throw new KitException("kit '" + top.getName() + "' is already installed in project "
                        + request.getProjectId() + " (record '" + existing.getId()
                        + "') — use update");
            }

            KitOperationResultDto result = installer.apply(
                    access,
                    request.getProjectId(),
                    request.getSource(),
                    resolved,
                    request.getMode(),
                    request.isPrune(),
                    request.isKeepPasswords(),
                    request.getVaultPassword(),
                    request.isWriteManifest(),
                    origin,
                    actor);
            megadodo.kitImported(
                    tenantId,
                    request.getProjectId(),
                    request.getMode(),
                    result.getKitName() == null ? subject : result.getKitName(),
                    request.getSource().getUrl(),
                    actor,
                    heldBackOf(result),
                    traceId);
            return result;
        } catch (RuntimeException e) {
            // Emitted here rather than at any one caller, so the admin REST
            // surface, the LLM tools, project-create and provisioning all
            // produce the same row. Deliberately *inside* the try that wraps
            // the resolve and the write, not around the argument checks above:
            // "you passed apply and writeManifest together" is a mistake the
            // caller sees immediately and does not belong in a feed somebody
            // scans for what went wrong unattended.
            megadodo.kitImportFailed(
                    tenantId, request.getProjectId(), request.getMode(), subject, e.toString(), actor, traceId);
            throw e;
        } finally {
            if (resolved != null) resolved.cleanup(workspace);
        }
    }

    /**
     * What an operation did not write — the lines that turn a success row
     * into an incomplete one.
     *
     * <p>Documents skipped because they are <b>locked</b> are deliberately
     * absent: that is the lock doing its job, not a shortfall. A credential
     * that could not be delivered is the opposite — nobody asked for it to
     * be missing, and without saying so the operation reports success while
     * whatever needs the setting fails at its first call.
     */
    private static List<String> heldBackOf(KitOperationResultDto result) {
        List<String> out = new ArrayList<>();
        if (result.getSkippedPasswords() != null
                && !result.getSkippedPasswords().isEmpty()) {
            out.add("credential(s) not delivered: " + String.join(", ", result.getSkippedPasswords()));
        }
        if (result.getWarnings() != null) {
            out.addAll(result.getWarnings());
        }
        return out;
    }

    /**
     * Enforce the visibility flags of the resolved top-layer descriptor
     * before any Mongo write happens. Spec: kits.md §3.2.
     *
     * <p>{@code artifact: true} gates the <b>authoring manifest</b>, not
     * the install record: the flag's rationale is that export would work
     * from an incomplete base, and export is the manifest's job.
     * Tracking a tuning bundle so it can be updated is useful and was
     * only ever forbidden because record and manifest were the same file.
     */
    private static void validateResolvedTopLayer(KitDescriptorDto top, boolean writeManifest) {
        if (!top.isInstallable()) {
            throw new KitException("kit '" + top.getName()
                    + "' is marked installable=false — usable only as an inherits: entry,"
                    + " not for direct import");
        }
        if (top.isArtifact() && writeManifest) {
            throw new KitException("kit '" + top.getName()
                    + "' is marked as artifact — it is a tuning bundle, not a complete kit,"
                    + " and cannot serve as this project's kit source. Install it without"
                    + " the authoring manifest.");
        }
    }

    /** Convenience wrapper: forces {@link KitImportMode#INSTALL}. */
    public KitOperationResultDto install(
            String tenantId, KitImportRequestDto request, @Nullable String actor, SettingWriteOrigin origin) {
        request.setMode(KitImportMode.INSTALL);
        return importKit(tenantId, request, actor, origin);
    }

    /** Convenience wrapper: forces {@link KitImportMode#UPDATE}. */
    public KitOperationResultDto update(
            String tenantId, KitImportRequestDto request, @Nullable String actor, SettingWriteOrigin origin) {
        request.setMode(KitImportMode.UPDATE);
        return importKit(tenantId, request, actor, origin);
    }

    /** Convenience wrapper: forces {@link KitImportMode#APPLY}. */
    public KitOperationResultDto apply(
            String tenantId, KitImportRequestDto request, @Nullable String actor, SettingWriteOrigin origin) {
        request.setMode(KitImportMode.APPLY);
        return importKit(tenantId, request, actor, origin);
    }

    // ──────────────────── update by record ────────────────────

    /**
     * Re-run one installed kit against its source. The record supplies
     * url, path and branch; the pinned {@code commit} is deliberately
     * <b>not</b> reused — it records what is installed, not what to
     * install, so an update follows the branch head.
     */
    public KitOperationResultDto updateInstalled(
            String tenantId,
            String projectId,
            String kitId,
            boolean prune,
            @Nullable String token,
            @Nullable String vaultPassword,
            @Nullable String actor,
            SettingWriteOrigin origin) {
        requireProject(tenantId, projectId);
        KitInstalledRecordDto record = requireInstalled(tenantId, projectId, kitId);
        return importKit(tenantId, updateRequestFor(record, projectId, prune, token, vaultPassword), actor, origin);
    }

    /**
     * Re-run every installed kit of a project, in layer order so the
     * result on disk matches what the ordering promises.
     *
     * <p>One failing kit does not abort the rest: with several kits
     * installed, an unreachable repo or a broken new version would
     * otherwise block updates of everything behind it. Failures surface
     * as a warning entry on that kit's result.
     */
    public List<KitOperationResultDto> updateAllInstalled(
            String tenantId,
            String projectId,
            boolean prune,
            @Nullable String token,
            @Nullable String vaultPassword,
            @Nullable String actor,
            SettingWriteOrigin origin) {
        requireProject(tenantId, projectId);
        List<KitOperationResultDto> results = new ArrayList<>();
        for (KitInstalledRecordDto record : recordStore.listInLayerOrder(tenantId, projectId)) {
            try {
                results.add(importKit(
                        tenantId, updateRequestFor(record, projectId, prune, token, vaultPassword), actor, origin));
            } catch (KitException e) {
                log.warn(
                        "KitService: update of kit '{}' in {}/{} failed: {}",
                        record.getId(),
                        tenantId,
                        projectId,
                        e.getMessage());
                results.add(KitOperationResultDto.builder()
                        .kitName(record.getKit().getName())
                        .kitId(record.getId())
                        .mode(KitImportMode.UPDATE.name())
                        .warnings(List.of("update failed: " + e.getMessage()))
                        .build());
            }
        }
        return results;
    }

    private static KitImportRequestDto updateRequestFor(
            KitInstalledRecordDto record,
            String projectId,
            boolean prune,
            @Nullable String token,
            @Nullable String vaultPassword) {
        KitInheritDto source = KitInheritDto.builder()
                .url(record.getOrigin().getUrl())
                .path(record.getOrigin().getPath())
                .branch(record.getOrigin().getBranch())
                .build();
        return KitImportRequestDto.builder()
                .projectId(projectId)
                .source(source)
                .mode(KitImportMode.UPDATE)
                .prune(prune)
                .token(token)
                .vaultPassword(vaultPassword)
                .build();
    }

    /**
     * Re-apply every installed kit at the version each one already has,
     * in layer order.
     *
     * <p>Repairs the on-disk state after the layer order changed or after
     * a kit stopped shipping an artefact a lower kit still owns: the
     * artefact is then left holding the higher kit's old content, and
     * only writing the layers out in order again fixes it. Uses each
     * record's <b>pinned commit</b>, so this changes what is on disk but
     * never which version is installed — that is what update is for.
     *
     * <p>Local edits stay safe: the ordinary policy applies, and a
     * sibling kit's content is no longer mistaken for a user edit
     * (see {@code KitPolicy.decide}).
     */
    public List<KitOperationResultDto> reapplyAll(
            String tenantId,
            String projectId,
            @Nullable String token,
            @Nullable String vaultPassword,
            @Nullable String actor,
            SettingWriteOrigin origin) {
        requireProject(tenantId, projectId);
        List<KitOperationResultDto> results = new ArrayList<>();
        for (KitInstalledRecordDto record : recordStore.listInLayerOrder(tenantId, projectId)) {
            try {
                results.add(
                        importKit(tenantId, reapplyRequestFor(record, projectId, token, vaultPassword), actor, origin));
            } catch (KitException e) {
                log.warn(
                        "KitService: reapply of kit '{}' in {}/{} failed: {}",
                        record.getId(),
                        tenantId,
                        projectId,
                        e.getMessage());
                results.add(KitOperationResultDto.builder()
                        .kitName(record.getKit().getName())
                        .kitId(record.getId())
                        .mode(KitImportMode.UPDATE.name())
                        .warnings(List.of("reapply failed: " + e.getMessage()))
                        .build());
            }
        }
        return results;
    }

    /**
     * Unlike {@link #updateRequestFor}, this one <b>keeps</b> the pinned
     * commit — reapply is about the order things were written in, not
     * about fetching anything newer.
     */
    private static KitImportRequestDto reapplyRequestFor(
            KitInstalledRecordDto record, String projectId, @Nullable String token, @Nullable String vaultPassword) {
        return KitImportRequestDto.builder()
                .projectId(projectId)
                .source(KitInheritDto.builder()
                        .url(record.getOrigin().getUrl())
                        .path(record.getOrigin().getPath())
                        .branch(record.getOrigin().getBranch())
                        .commit(record.getOrigin().getCommit())
                        .build())
                .mode(KitImportMode.UPDATE)
                .prune(false)
                .token(token)
                .vaultPassword(vaultPassword)
                .build();
    }

    /**
     * Remove one installed kit. Without {@code prune} this only forgets
     * the record — the artefacts stay, because the user may well have
     * built on them. With {@code prune} the artefacts go too, except
     * those another installed kit also owns.
     *
     * @param actor who asked, for the feed row; {@code null} means the
     *              server itself rather than an unknown person
     */
    public KitOperationResultDto uninstall(
            String tenantId, String projectId, String kitId, boolean prune, @Nullable String actor) {
        requireProject(tenantId, projectId);
        String traceId = UUID.randomUUID().toString();
        try {
            KitOperationResultDto result =
                    installer.uninstall(tenantId, projectId, requireInstalled(tenantId, projectId, kitId), prune);
            megadodo.kitUninstalled(tenantId, projectId, kitId, prune, actor, traceId);
            return result;
        } catch (RuntimeException e) {
            megadodo.kitUninstallFailed(tenantId, projectId, kitId, e.toString(), actor, traceId);
            throw e;
        }
    }

    /**
     * Apply a tool-template kit — one that ships a {@code template.yaml}
     * sibling of {@code kit.yaml}. The supplied {@code inputs} are
     * validated against the template's input schema, {@code {{var:X}}}
     * placeholders in the kit's documents are substituted in place, and
     * any input with {@code target.kind=setting} is persisted via
     * {@link de.mhus.vance.shared.settings.SettingService} (PASSWORD
     * inputs encrypted at rest).
     *
     * <p>Mode is always {@link KitImportMode#APPLY} — templates are
     * artifact-style by design (no tracking, idempotent re-apply with new
     * inputs is the supported update path).
     *
     * @return result wrapping the underlying installer outcome plus the
     *         template's {@code postInstall} hook for the caller to surface
     */
    public TemplateApplier.ApplyResult applyTemplate(
            String tenantId,
            String projectId,
            KitInheritDto source,
            java.util.Map<String, String> inputs,
            @Nullable String token,
            @Nullable String actor,
            SettingWriteOrigin origin) {
        requireProject(tenantId, projectId);
        KitResolver.ResolvedKit resolved = null;
        try {
            resolved = resolver.resolve(
                    storeCredentials.resolve(tenantId, projectId, actor, source.getUrl(), token), source);
            // Templates are by definition artifact-style; reject any
            // attempt to track them in a manifest.
            if (!resolved.topLayer().isArtifact()) {
                log.warn(
                        "KitService.applyTemplate: top-layer '{}' is not marked artifact:true — "
                                + "applying as-if-artifact (no manifest written)",
                        resolved.topLayer().getName());
            }
            return templateApplier.applyTemplate(tenantId, projectId, source, resolved, inputs, actor, origin);
        } finally {
            if (resolved != null) resolved.cleanup(workspace);
        }
    }

    // ──────────────────── authoring ────────────────────

    /**
     * Export the project's kit source back to a git remote. Uses the
     * authoring manifest's {@code origin} for url/path/branch defaults
     * when {@link KitExportRequestDto} fields are blank.
     */
    public KitOperationResultDto export(String tenantId, KitExportRequestDto request, @Nullable String actor) {
        if (request.getProjectId() == null || request.getProjectId().isBlank()) {
            throw new KitException("export request must carry a projectId");
        }
        requireProject(tenantId, request.getProjectId());
        return exporter.export(tenantId, request.getProjectId(), request, actor);
    }

    /**
     * Turn an installed kit into this project's kit source, so it can be
     * edited here and exported back.
     *
     * <p>Exists because the decision comes late: at install time nobody
     * knows yet that they will end up changing the kit. The record
     * already carries origin, descriptor and per-layer ownership, so this
     * needs neither a re-clone nor a reinstall.
     */
    public KitManifestDto promoteToAuthoring(String tenantId, String projectId, String kitId, @Nullable String actor) {
        requireProject(tenantId, projectId);
        KitInstalledRecordDto record = requireInstalled(tenantId, projectId, kitId);
        KitManifestDto existing = recordStore.loadManifest(tenantId, projectId);
        if (existing != null) {
            throw new KitException("project " + projectId + " is already the source of kit '"
                    + existing.getKit().getName() + "' — a project can only be one kit."
                    + " Remove " + KitRecordStore.MANIFEST_PATH + " first.");
        }
        KitDescriptorDto descriptor = record.getDescriptor();
        if (descriptor != null && descriptor.isArtifact()) {
            throw new KitException("kit '" + record.getKit().getName()
                    + "' is marked as artifact — a tuning bundle cannot serve as a kit source");
        }
        KitManifestDto manifest = installer.manifestFromRecord(record);
        recordStore.saveManifest(tenantId, projectId, manifest, actor);
        // The record kept the descriptor from install time, so promoting needs
        // no re-clone here either — and without it the project would be a kit
        // source whose authored flags live only in the remote repository.
        if (descriptor != null) {
            recordStore.saveDescriptor(tenantId, projectId, descriptor, actor);
        }
        return manifest;
    }

    /**
     * Turns a project into a kit source <em>from scratch</em> — the third
     * way an authoring manifest can come to exist, next to
     * {@code writeManifest} at install time and {@link #promoteToAuthoring}.
     *
     * <p>For the kit that was never installed anywhere: the author writes
     * the kit's content as ordinary project documents and settings, then
     * declares here which of them the kit consists of. The service refuses
     * when a listed artefact does not exist — a kit source that claims
     * things it does not have would export a silently incomplete kit
     * (the writer skips missing artefacts with a warning) — and computes
     * the encrypted-secrets flag from the settings' actual types instead
     * of trusting the caller to know them.
     *
     * <p>Writes the manifest <em>and</em> a starter descriptor beside it;
     * the descriptor is where the author's own decisions live
     * ({@code sealed}, {@code installable}, {@code policy}, vendor,
     * license), so it must exist from the first moment, not only after
     * the first export round-trip.
     */
    public KitManifestDto createAuthoringManifest(
            String tenantId, KitAuthoringRequestDto request, @Nullable String actor) {
        validateAuthoringRequest(request);
        requireProject(tenantId, request.getProjectId());

        KitManifestDto existing = recordStore.loadManifest(tenantId, request.getProjectId());
        if (existing != null) {
            throw new KitException("project " + request.getProjectId()
                    + " is already the source of kit '" + existing.getKit().getName()
                    + "' — a project can only be one kit. To adjust the existing manifest,"
                    + " edit " + KitRecordStore.MANIFEST_PATH + " directly.");
        }

        List<String> problems = authoringValidator.artefactProblems(
                tenantId, request.getProjectId(), request.getDocuments(), request.getSettings());
        if (!problems.isEmpty()) {
            throw new KitException("cannot mark this project as a kit source — " + String.join("; ", problems));
        }

        List<KitInheritDto> inherits = new ArrayList<>();
        for (String url : orEmptyList(request.getInherits())) {
            inherits.add(KitInheritDto.builder().url(url).build());
        }
        boolean hasEncryptedSecrets =
                authoringValidator.anyEncryptedSetting(tenantId, request.getProjectId(), request.getSettings());

        KitManifestDto manifest = KitManifestDto.builder()
                .kit(KitMetadataDto.builder()
                        .name(request.getName())
                        .description(request.getDescription())
                        .version(request.getVersion())
                        .build())
                .origin(KitOriginDto.builder()
                        .url(request.getOriginUrl())
                        .branch(request.getOriginBranch())
                        .path(request.getOriginPath())
                        .build())
                .documents(new ArrayList<>(orEmptyList(request.getDocuments())))
                .settings(new ArrayList<>(orEmptyList(request.getSettings())))
                .tools(new ArrayList<>())
                .inherits(inherits)
                .resolvedInherits(new ArrayList<>())
                .inheritArtefacts(new ArrayList<>())
                .hasEncryptedSecrets(hasEncryptedSecrets)
                .build();
        recordStore.saveManifest(tenantId, request.getProjectId(), manifest, actor);
        recordStore.saveDescriptor(
                tenantId,
                request.getProjectId(),
                KitDescriptorDto.builder()
                        .name(request.getName())
                        .description(request.getDescription())
                        .version(request.getVersion())
                        .inherits(new ArrayList<>(inherits))
                        .hasEncryptedSecrets(hasEncryptedSecrets)
                        .build(),
                actor);
        log.info(
                "Created authoring manifest for kit '{}' in project '{}/{}' ({} document(s),"
                        + " {} setting(s), {} inherit(s))",
                request.getName(),
                tenantId,
                request.getProjectId(),
                manifest.getDocuments().size(),
                manifest.getSettings().size(),
                inherits.size());
        return manifest;
    }

    /**
     * Checks the project's kit-source setup without writing anything —
     * manifest, descriptor and artefacts as {@link KitAuthoringValidator}
     * sees them. The natural companion to the authoring tools: run it
     * before {@code export}, after adjusting the manifest by hand, or to
     * find out why a project is not a kit source.
     */
    public KitAuthoringValidationDto validateAuthoring(String tenantId, String projectId) {
        requireProject(tenantId, projectId);
        return authoringValidator.validate(tenantId, projectId);
    }

    private static void validateAuthoringRequest(KitAuthoringRequestDto request) {
        if (request.getProjectId() == null || request.getProjectId().isBlank()) {
            throw new KitException("authoring request must carry a projectId");
        }
        String name = request.getName() == null ? "" : request.getName().trim();
        if (name.isEmpty()) {
            throw new KitException("authoring request must carry a kit name");
        }
        if (name.contains("/") || name.contains("\\")) {
            throw new KitException("kit name must not contain path separators: " + name);
        }
        if (request.getDescription() == null || request.getDescription().isBlank()) {
            throw new KitException("authoring request must carry a kit description");
        }
        // Not optional pedantry: a manifest without an origin url does not
        // parse, so omitting it here would write a manifest that turns the
        // project into a non-source on the next lenient read.
        if (request.getOriginUrl() == null || request.getOriginUrl().isBlank()) {
            throw new KitException("authoring request must carry an origin url — the git"
                    + " remote the kit lives at and export pushes to by default");
        }
    }

    private static List<String> orEmptyList(List<String> list) {
        return list == null ? List.of() : list;
    }

    // ──────────────────── legacy migration ────────────────────

    /**
     * Convert a pre-multi-kit {@code _vance/kit-manifest.yaml} into an
     * install record. Explicit by design — see {@link KitLegacyMigrator}.
     */
    public KitLegacyMigrator.Result migrateLegacy(
            String tenantId, String projectId, boolean keepAsKitSource, @Nullable String actor) {
        requireProject(tenantId, projectId);
        return legacyMigrator.migrate(tenantId, projectId, keepAsKitSource, actor);
    }

    /** True when this project still carries an old single-kit manifest. */
    public boolean hasLegacyManifest(String tenantId, String projectId) {
        requireProject(tenantId, projectId);
        return legacyMigrator.hasLegacyManifest(tenantId, projectId);
    }

    // ──────────────────── user config ────────────────────

    /**
     * The user's config for one installed kit — update policy and layer
     * order. Returns the defaults when no config document exists, which
     * is the normal case.
     */
    public KitConfigDto loadConfig(String tenantId, String projectId, String kitId) {
        requireProject(tenantId, projectId);
        requireInstalled(tenantId, projectId, kitId);
        return recordStore.loadConfig(tenantId, projectId, kitId);
    }

    /**
     * Write the user's config for one installed kit.
     *
     * <p>Deliberately its own verb rather than a field on the install
     * path: the record is machine-generated and rewritten on every
     * update, this is hand-authored and must survive that untouched.
     */
    public void saveConfig(
            String tenantId, String projectId, String kitId, KitConfigDto config, @Nullable String actor) {
        requireProject(tenantId, projectId);
        requireInstalled(tenantId, projectId, kitId);
        recordStore.saveConfig(tenantId, projectId, kitId, config, actor);
    }

    private KitInstalledRecordDto requireInstalled(String tenantId, String projectId, String kitId) {
        KitInstalledRecordDto record = recordStore.find(tenantId, projectId, kitId);
        if (record == null) {
            throw new KitException("no installed kit '" + kitId + "' in project " + projectId);
        }
        return record;
    }

    // ──────────────────── status ────────────────────

    /** Every kit installed in the project, in layer order (last one wins on collision). */
    public List<KitInstalledRecordDto> status(String tenantId, String projectId) {
        return recordStore.listInLayerOrder(tenantId, projectId);
    }

    /**
     * The project's authoring manifest, or {@code null} when this project
     * is not a kit source — which is the normal case.
     */
    public @Nullable KitManifestDto authoringManifest(String tenantId, String projectId) {
        return recordStore.loadManifest(tenantId, projectId);
    }

    // ──────────────────── validation ────────────────────

    private void requireProject(String tenantId, String projectId) {
        // The installer writes documents and settings under projectId. Without
        // a ProjectDocument, downstream tools that go through
        // EddieContext.resolveProject would fail with "project not found in
        // tenant" — reject up front rather than leaving a half-configured project.
        if (projectService.findByTenantAndName(tenantId, projectId).isEmpty()) {
            throw new KitException("project '" + projectId + "' does not exist in tenant '" + tenantId + "'");
        }
    }

    private static void validateImport(KitImportRequestDto request) {
        if (request.getProjectId() == null || request.getProjectId().isBlank()) {
            throw new KitException("kit request must carry a projectId");
        }
        KitInheritDto source = request.getSource();
        if (source == null || source.getUrl() == null || source.getUrl().isBlank()) {
            throw new KitException("kit request must carry a source url");
        }
        if (request.getMode() == null) {
            throw new KitException("kit request must carry a mode");
        }
    }
}
