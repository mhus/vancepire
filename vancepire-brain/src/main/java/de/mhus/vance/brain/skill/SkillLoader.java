package de.mhus.vance.brain.skill;

import de.mhus.vance.api.skills.SkillActivation;
import de.mhus.vance.api.skills.SkillReferenceDocLoadMode;
import de.mhus.vance.api.skills.SkillScope;
import de.mhus.vance.api.skills.SkillTriggerType;
import de.mhus.vance.brain.command.EngineCommand;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.document.LookupResult;
import de.mhus.vance.shared.home.HomeBootstrapService;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.core.io.Resource;
import org.springframework.core.io.support.PathMatchingResourcePatternResolver;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

/**
 * Cascade-aware skill loader. Skills live as document subtrees under
 * {@code skills/<name>/SKILL.md} (frontmatter + markdown body), with
 * sibling reference files in {@code skills/<name>/<path>}.
 *
 * <p>Cascade walks USER → PROJECT → VANCE → RESOURCE:
 * <ol>
 *   <li>{@code _user_<login>/skills/<name>/SKILL.md} — only when a
 *       user is in scope</li>
 *   <li>Then {@code DocumentService.lookupCascade} on the regular
 *       {@code project → _tenant → classpath:vance-defaults/} chain.</li>
 * </ol>
 *
 * <p>Reference docs are resolved <b>against the layer that produced the
 * SKILL.md hit</b> — never re-cascaded — so a user's skill cannot
 * accidentally read a same-named reference file out of a different
 * cascade tier. The same applies to the bundled tier (sibling
 * classpath resources).
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class SkillLoader {

    /** Path prefix used for skill subtrees in any cascade tier.
     *  Skills are system-managed — installed by kits or shipped as
     *  classpath defaults — and live under the {@code _vance/} folder
     *  convention (matches manuals, hooks, scheduler, workflows, etc.). */
    public static final String SKILL_PATH_PREFIX = "_vance/skills/";

    /** Entry point file inside each skill folder. */
    public static final String SKILL_ENTRY_FILE = "SKILL.md";

    private static final String FRONTMATTER_FENCE = "---";
    private static final String BUNDLED_LISTING_PATTERN =
            "classpath*:" + DocumentService.RESOURCE_PREFIX + SKILL_PATH_PREFIX + "*/" + SKILL_ENTRY_FILE;

    private final DocumentService documentService;
    private final PathMatchingResourcePatternResolver resourcePatternResolver =
            new PathMatchingResourcePatternResolver(getClass().getClassLoader());

    // ─── Single-skill load ─────────────────────────────────────────────────

    /**
     * Resolves {@code name} via USER → PROJECT → VANCE → RESOURCE.
     * Returns empty if no tier carries the skill, or if the matched
     * tier has the skill marked {@code enabled: false}.
     */
    public Optional<ResolvedSkill> load(
            String tenantId, @Nullable String userId, @Nullable String projectId, String name) {
        if (name == null || name.isBlank()) {
            return Optional.empty();
        }
        String stem = name.toLowerCase().trim();
        return resolveTier(tenantId, userId, projectId, stem)
                .map(hit -> parse(stem, hit.raw(), hit.scope(), hit.siblings(), stem));
    }

    /**
     * Reads one sibling file of a skill — {@code relativePath} against the
     * skill folder, from the same cascade tier that carries the
     * {@code SKILL.md} (the same tier-pinning rule as reference docs: never
     * re-cascaded, so a user-layer skill cannot read a same-named file out
     * of another tier). Empty when the skill is unknown or has no such
     * file. A traversal-shaped path is rejected outright.
     *
     * <p>Deliberately independent of {@code enabled}: this is a raw asset
     * read (a style sample for a preview, not an activation), and the
     * caller owns whatever permission applies.
     */
    public Optional<String> readSkillFile(
            String tenantId, @Nullable String userId, @Nullable String projectId, String name, String relativePath) {
        if (name == null || name.isBlank() || relativePath == null || relativePath.isBlank()) {
            return Optional.empty();
        }
        String cleaned = relativePath.trim();
        if (cleaned.startsWith("/") || cleaned.contains("..") || cleaned.contains("\\")) {
            return Optional.empty();
        }
        String stem = name.toLowerCase().trim();
        return resolveTier(tenantId, userId, projectId, stem)
                .flatMap(hit -> hit.siblings().read(stem, cleaned));
    }

    /** The tier a skill resolved into: scope, tier-pinned sibling reader, raw SKILL.md. */
    private record TierHit(SkillScope scope, SiblingReader siblings, String raw) {}

    /**
     * Finds the cascade tier carrying the named skill's {@code SKILL.md}:
     * USER (own hub project only) → PROJECT → VANCE → RESOURCE, innermost
     * hit wins.
     */
    private Optional<TierHit> resolveTier(
            String tenantId, @Nullable String userId, @Nullable String projectId, String stem) {
        String entryPath = entryPathFor(stem);

        // 1. USER layer (own user only — caller filters / enforces this).
        if (userId != null && !userId.isBlank()) {
            String userProject = HomeBootstrapService.HUB_PROJECT_NAME_PREFIX + userId;
            Optional<DocumentDocument> userDoc = documentService.findByPath(tenantId, userProject, entryPath);
            if (userDoc.isPresent()) {
                return Optional.of(new TierHit(
                        SkillScope.USER,
                        new ProjectSiblingReader(tenantId, userProject),
                        readDocAsString(userDoc.get())));
            }
        }

        // 2. PROJECT → VANCE → RESOURCE via DocumentService cascade.
        String effectiveProjectId = effectiveProjectId(projectId);
        Optional<LookupResult> hit = documentService.lookupCascade(tenantId, effectiveProjectId, entryPath);
        if (hit.isEmpty()) return Optional.empty();
        LookupResult result = hit.get();

        SiblingReader siblingReader =
                switch (result.source()) {
                    case PROJECT -> new ProjectSiblingReader(tenantId, effectiveProjectId);
                    case VANCE -> new ProjectSiblingReader(tenantId, HomeBootstrapService.TENANT_PROJECT_NAME);
                    case RESOURCE -> new ResourceSiblingReader();
                };
        String raw = result.content() == null ? "" : result.content();
        return Optional.of(new TierHit(mapScope(result.source()), siblingReader, raw));
    }

    // ─── Listing ───────────────────────────────────────────────────────────

    /**
     * Lists the union of all skills visible in the given scope, with
     * cascade-deduplication by name (most specific scope wins).
     * Disabled skills are skipped.
     */
    public List<ResolvedSkill> listAvailable(String tenantId, @Nullable String userId, @Nullable String projectId) {
        Map<String, ResolvedSkill> byName = new LinkedHashMap<>();

        // Outer-to-inner so inner layers overwrite outer entries.
        for (ResolvedSkill r : listResources()) {
            if (r.enabled()) byName.put(r.name(), r);
        }
        addProjectLayer(byName, tenantId, HomeBootstrapService.TENANT_PROJECT_NAME, SkillScope.VANCE);
        if (projectId != null && !projectId.isBlank() && !HomeBootstrapService.TENANT_PROJECT_NAME.equals(projectId)) {
            addProjectLayer(byName, tenantId, projectId, SkillScope.PROJECT);
        }
        if (userId != null && !userId.isBlank()) {
            addProjectLayer(byName, tenantId, HomeBootstrapService.HUB_PROJECT_NAME_PREFIX + userId, SkillScope.USER);
        }
        return new ArrayList<>(byName.values());
    }

    // ─── Layer helpers ─────────────────────────────────────────────────────

    private void addProjectLayer(Map<String, ResolvedSkill> acc, String tenantId, String projectId, SkillScope scope) {
        SiblingReader siblings = new ProjectSiblingReader(tenantId, projectId);
        for (DocumentDocument doc : documentService.listByProject(tenantId, projectId)) {
            String path = doc.getPath();
            String stem = stemFromEntryPath(path);
            if (stem == null) continue;
            try {
                ResolvedSkill parsed = parse(stem, doc, scope, siblings);
                if (parsed.enabled()) {
                    acc.put(parsed.name(), parsed);
                } else {
                    // disabled overrides hide an outer skill of the same name
                    acc.remove(parsed.name());
                }
            } catch (RuntimeException e) {
                log.warn(
                        "SkillLoader: skipping malformed skill tenant='{}' project='{}' path='{}': {}",
                        tenantId,
                        projectId,
                        path,
                        e.getMessage());
            }
        }
    }

    private List<ResolvedSkill> listResources() {
        Resource[] resources;
        try {
            resources = resourcePatternResolver.getResources(BUNDLED_LISTING_PATTERN);
        } catch (IOException e) {
            log.warn("Failed to scan bundled skills under '{}': {}", BUNDLED_LISTING_PATTERN, e.toString());
            return List.of();
        }
        List<ResolvedSkill> out = new ArrayList<>(resources.length);
        ResourceSiblingReader siblings = new ResourceSiblingReader();
        for (Resource resource : resources) {
            if (!resource.exists() || !resource.isReadable()) continue;
            String stem = stemFromResource(resource);
            if (stem == null) continue;
            try (InputStream in = resource.getInputStream()) {
                String raw = new String(in.readAllBytes(), StandardCharsets.UTF_8);
                out.add(parse(stem, raw, SkillScope.RESOURCE, siblings, stem));
            } catch (RuntimeException | IOException e) {
                log.warn("SkillLoader: skipping malformed bundled skill '{}': {}", stem, e.getMessage());
            }
        }
        return out;
    }

    // ─── Parsing ───────────────────────────────────────────────────────────

    private static String entryPathFor(String stem) {
        return SKILL_PATH_PREFIX + stem + "/" + SKILL_ENTRY_FILE;
    }

    /**
     * Package-private: shared with {@link SkillCategoriesService} so the
     * category document resolves through the same effective project as the
     * skills it orders.
     */
    static String effectiveProjectId(@Nullable String projectId) {
        return (projectId == null || projectId.isBlank()) ? HomeBootstrapService.TENANT_PROJECT_NAME : projectId;
    }

    private static String siblingPathFor(String stem, String relativePath) {
        return SKILL_PATH_PREFIX + stem + "/" + relativePath;
    }

    private static @Nullable String stemFromEntryPath(@Nullable String path) {
        if (path == null) return null;
        if (!path.startsWith(SKILL_PATH_PREFIX)) return null;
        if (!path.endsWith("/" + SKILL_ENTRY_FILE)) return null;
        String inner = path.substring(SKILL_PATH_PREFIX.length(), path.length() - ("/" + SKILL_ENTRY_FILE).length());
        if (inner.isBlank() || inner.contains("/")) return null;
        return inner;
    }

    private static @Nullable String stemFromResource(Resource resource) {
        try {
            String uri = resource.getURI().toString();
            int suffix = uri.lastIndexOf("/" + SKILL_ENTRY_FILE);
            if (suffix < 0) return null;
            int dirStart = uri.lastIndexOf('/', suffix - 1);
            if (dirStart < 0) return null;
            return uri.substring(dirStart + 1, suffix);
        } catch (IOException e) {
            return null;
        }
    }

    private static SkillScope mapScope(LookupResult.Source source) {
        return switch (source) {
            case PROJECT -> SkillScope.PROJECT;
            case VANCE -> SkillScope.VANCE;
            case RESOURCE -> SkillScope.RESOURCE;
        };
    }

    private ResolvedSkill parse(String stem, DocumentDocument doc, SkillScope scope, SiblingReader siblings) {
        String content = readDocAsString(doc);
        return parse(stem, content, scope, siblings, stem);
    }

    private String readDocAsString(DocumentDocument doc) {
        String inline = documentService.readContent(doc);
        if (inline != null) return inline;
        try (InputStream in = documentService.loadContent(doc)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(
                    "Failed to read skill document id='" + doc.getId() + "': " + e.getMessage(), e);
        }
    }

    @SuppressWarnings("unchecked")
    /**
     * Package-private so the frontmatter contract (lifecycle, arguments,
     * triggers, reference docs) can be unit-tested without a Mongo /
     * classpath round-trip.
     */
    static ResolvedSkill parse(
            String stem, String raw, SkillScope scope, SiblingReader siblings, String skillFolderStem) {
        Frontmatter fm = splitFrontmatter(raw, stem);
        Yaml yaml = new Yaml();
        Object parsed = yaml.load(fm.frontmatter);
        if (parsed == null) {
            throw new IllegalStateException("skill '" + stem + "': empty frontmatter");
        }
        if (!(parsed instanceof Map<?, ?> m)) {
            throw new IllegalStateException("skill '" + stem + "': frontmatter must be a YAML map");
        }
        Map<String, Object> spec = (Map<String, Object>) m;

        String declaredName = stringOrNull(spec.get("name"));
        String name = declaredName == null ? stem : declaredName.toLowerCase().trim();
        if (declaredName != null && !declaredName.equalsIgnoreCase(stem)) {
            throw new IllegalStateException(
                    "skill folder '" + stem + "' does not match declared name '" + declaredName + "'");
        }
        String title = requireString(spec, "title", stem);
        String description = requireString(spec, "description", stem);
        String version = requireString(spec, "version", stem);

        List<ResolvedSkill.Trigger> triggers = parseTriggers(spec.get("triggers"), stem);
        List<String> tools = stringList(spec.get("tools"), stem, "tools");
        List<String> manualPaths = parseManualPaths(spec.get("manualPaths"), stem);
        List<String> tags = stringList(spec.get("tags"), stem, "tags");
        String category = parseCategory(spec.get("category"), stem);
        SkillActivation declaredActivation = parseActivation(spec.get("activation"), stem);
        boolean enabled = !(spec.get("enabled") instanceof Boolean b) || b;
        String promptExtension = fm.body.isBlank() ? null : fm.body.strip();
        List<ResolvedSkill.ReferenceDoc> refDocs =
                parseReferenceDocs(spec.get("referenceDocs"), stem, skillFolderStem, siblings);
        List<ResolvedSkill.Script> scripts = parseScripts(spec.get("scripts"), stem, skillFolderStem, siblings);
        List<EngineCommand> activate = parseCommandList(spec.get("activate"), stem, "activate");
        List<EngineCommand> deactivate = parseCommandList(spec.get("deactivate"), stem, "deactivate");
        SkillLifecycle lifecycle = parseLifecycle(spec.get("lifecycle"), stem);
        String action = parseAction(spec.get("action"), stem);
        ParsedArguments args = parseArguments(spec.get("arguments"), stem);
        SkillRun run = parseRun(spec.get("run"), stem, lifecycle, action, triggers);
        SkillDelegation delegation = parseDelegation(spec.get("delegation"), stem);

        // A shot skill never registers, so its only effects are the
        // activate: commands and its turn-prompt — and the auto-trigger
        // path deliberately fires no turn-prompt (a turn is already
        // running). A shot skill with triggers but no commands is
        // therefore a no-op on that path; warn instead of failing, the
        // explicit /skill route still works.
        if (lifecycle == SkillLifecycle.SHOT && !triggers.isEmpty() && activate.isEmpty()) {
            log.warn(
                    "skill '{}': lifecycle=shot with triggers but no activate: commands — "
                            + "auto-trigger will be a no-op (use lifecycle: sticky, or invoke "
                            + "explicitly via /skill)",
                    stem);
        }

        return new ResolvedSkill(
                name,
                title,
                description,
                version,
                triggers,
                promptExtension,
                tools,
                manualPaths,
                refDocs,
                scripts,
                tags,
                category,
                enabled,
                scope,
                activate,
                deactivate,
                lifecycle,
                args.consumes(),
                args.declared(),
                action,
                run,
                declaredActivation,
                delegation);
    }

    /**
     * Parses the optional {@code run:} block — where the activation takes
     * effect. Absent means {@link SkillRun#INLINE}, the behaviour every
     * skill had before this existed.
     *
     * <pre>
     * run:
     *   target: spawn          # inline (default) | spawn
     *   recipe: code-review    # required for spawn
     *   inherit: none          # default for spawn
     * </pre>
     *
     * <p>Validation is strict where a misconfiguration would produce a
     * silently useless skill:
     * <ul>
     *   <li>{@code spawn} without {@code recipe} — nothing to run.</li>
     *   <li>{@code spawn} without {@code action:} — the worker would
     *       start and idle. A spawn skill's body is the child's system
     *       prompt, not its task; the task can only come from
     *       {@code action:}.</li>
     *   <li>{@code spawn} with {@code lifecycle: shot} — contradictory.
     *       Shot means "registers nowhere", spawn means "registers sticky
     *       in the child"; there is no reading that satisfies both.</li>
     * </ul>
     * Triggers only warn: the auto-trigger path deliberately fires no
     * turn-prompt and therefore never spawns (see {@code SkillTriggerMatcher}
     * and {@code SkillSteerProcessor}), but the explicit {@code /skill}
     * route still works, so failing the load would be too harsh.
     */
    private static SkillRun parseRun(
            Object raw,
            String stem,
            SkillLifecycle lifecycle,
            @Nullable String action,
            List<ResolvedSkill.Trigger> triggers) {
        if (raw == null) {
            return SkillRun.INLINE;
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalStateException("skill '" + stem + "': 'run' must be a map");
        }
        String targetRaw = stringOrNull(map.get("target"));
        String recipe = stringOrNull(map.get("recipe"));
        String inherit = stringOrNull(map.get("inherit"));

        SkillRun.Target target = targetRaw == null
                ? SkillRun.Target.INLINE
                : switch (targetRaw.trim().toLowerCase(Locale.ROOT)) {
                    case "inline" -> SkillRun.Target.INLINE;
                    case "spawn" -> SkillRun.Target.SPAWN;
                    default ->
                        throw new IllegalStateException(
                                "skill '" + stem + "': unknown run.target '" + targetRaw + "' (expected inline|spawn)");
                };

        if (target == SkillRun.Target.INLINE) {
            if (recipe != null || inherit != null) {
                log.warn("skill '{}': run.recipe / run.inherit are ignored without " + "run.target: spawn", stem);
            }
            return SkillRun.INLINE;
        }

        if (recipe == null || recipe.isBlank()) {
            throw new IllegalStateException("skill '" + stem + "': run.target: spawn requires run.recipe");
        }
        if (action == null || action.isBlank()) {
            throw new IllegalStateException("skill '" + stem + "': run.target: spawn requires an 'action:' prompt — "
                    + "without it the spawned worker would idle (the body is the "
                    + "child's system prompt, not its task)");
        }
        if (lifecycle == SkillLifecycle.SHOT) {
            throw new IllegalStateException("skill '" + stem + "': run.target: spawn cannot combine with "
                    + "lifecycle: shot — spawn registers the skill sticky in the "
                    + "child (whatever its lifecycle), shot registers it nowhere");
        }
        if (!triggers.isEmpty()) {
            log.warn(
                    "skill '{}': run.target: spawn with triggers — the auto-trigger path "
                            + "never spawns (a turn is already running); triggers are a no-op here, "
                            + "invoke explicitly via /skill",
                    stem);
        }
        return new SkillRun(
                SkillRun.Target.SPAWN,
                recipe.trim(),
                inherit == null || inherit.isBlank() ? SkillRun.DEFAULT_INHERIT : inherit.trim());
    }

    /** Outcome of {@link #parseArguments} — the two {@code arguments:} facets. */
    private record ParsedArguments(boolean consumes, List<ResolvedSkill.Argument> declared) {

        static final ParsedArguments NONE = new ParsedArguments(false, List.of());
    }

    /**
     * Parses the optional {@code arguments:} frontmatter, which decides
     * whether the skill consumes the trailing text of its invocation
     * ({@code /skill <name> <rest…>}). Two accepted forms:
     * <ul>
     *   <li>{@code arguments: true} — raw consume. The body sees
     *       {@code args.text} / {@code args.words}, nothing named.</li>
     *   <li>{@code arguments: [ {name, type, description, required} ]} —
     *       typed positional declarations on top of the raw view.</li>
     * </ul>
     * Absent (or {@code false}) means the skill does not consume
     * arguments: the activation path then injects the trailing text as a
     * plain user message, so exactly one side gets it.
     *
     * <p>Field shape mirrors {@code scripts[].params} (see
     * {@code specification/public/skills.md} §13.7) — one schema for
     * both, rather than a second dialect.
     */
    private static ParsedArguments parseArguments(Object raw, String stem) {
        if (raw == null) {
            return ParsedArguments.NONE;
        }
        if (raw instanceof Boolean b) {
            return b ? new ParsedArguments(true, List.of()) : ParsedArguments.NONE;
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException(
                    "skill '" + stem + "': 'arguments' must be true or a list of argument declarations");
        }
        List<ResolvedSkill.Argument> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            if (!(list.get(i) instanceof Map<?, ?> rawSpec)) {
                throw new IllegalStateException("skill '" + stem + "': arguments[" + i + "] must be a map");
            }
            Map<String, Object> argSpec = (Map<String, Object>) rawSpec;
            String argName = stringOrNull(argSpec.get("name"));
            if (argName == null || argName.isBlank()) {
                throw new IllegalStateException("skill '" + stem + "': arguments[" + i + "].name is required");
            }
            String type = stringOrNull(argSpec.get("type"));
            if (type == null || type.isBlank()) {
                type = "string";
            }
            if (!SCRIPT_PARAM_TYPES.contains(type)) {
                throw new IllegalStateException("skill '" + stem + "': arguments[" + i + "].type '" + type
                        + "' must be one of " + SCRIPT_PARAM_TYPES);
            }
            String description = stringOrNull(argSpec.get("description"));
            boolean required = argSpec.get("required") instanceof Boolean r && r;
            out.add(new ResolvedSkill.Argument(argName.trim(), type, description, required));
        }
        return new ParsedArguments(true, List.copyOf(out));
    }

    /**
     * Parses an {@code activate:} / {@code deactivate:} frontmatter list
     * — each entry a command string ({@code verb [args]}) in the shared
     * grammar. See {@code planning/archive/engine-commands.md} §4.
     */
    private static List<EngineCommand> parseCommandList(Object raw, String stem, String field) {
        if (raw == null) {
            return List.of();
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("skill '" + stem + "': '" + field + "' must be a list of command strings");
        }
        List<EngineCommand> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof String str) || str.isBlank()) {
                throw new IllegalStateException(
                        "skill '" + stem + "': " + field + "[" + i + "] must be a non-blank command string");
            }
            try {
                out.add(EngineCommand.parse(str));
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(
                        "skill '" + stem + "': " + field + "[" + i + "] invalid command: " + e.getMessage(), e);
            }
        }
        return List.copyOf(out);
    }

    /**
     * Parses the optional {@code action:} frontmatter — a free-form prompt
     * (typically a YAML block scalar) that fires one LLM turn on a fresh
     * activation. Missing / blank yields {@code null} (no action turn).
     * See {@code planning/archive/engine-commands.md} §4.
     */
    private static @Nullable String parseAction(Object raw, String stem) {
        if (raw == null) {
            return null;
        }
        if (!(raw instanceof String s)) {
            throw new IllegalStateException("skill '" + stem + "': 'action' must be a string");
        }
        String stripped = s.strip();
        return stripped.isEmpty() ? null : stripped;
    }

    private static SkillLifecycle parseLifecycle(Object raw, String stem) {
        if (raw == null) {
            return SkillLifecycle.TURN;
        }
        if (!(raw instanceof String s)) {
            throw new IllegalStateException("skill '" + stem + "': 'lifecycle' must be a string");
        }
        return switch (s.trim().toLowerCase(Locale.ROOT)) {
            case "turn" -> SkillLifecycle.TURN;
            case "sticky" -> SkillLifecycle.STICKY;
            case "shot" -> SkillLifecycle.SHOT;
            default ->
                throw new IllegalStateException(
                        "skill '" + stem + "': unknown lifecycle '" + s + "' (expected turn|sticky|shot)");
        };
    }

    /**
     * Parses the optional {@code delegation:} field (skills.md §7f).
     * Absent means {@link SkillDelegation#CARRY}; a typo fails the load —
     * silently treating it as the default would hand a conversation skill
     * to every worker.
     */
    private static SkillDelegation parseDelegation(Object raw, String stem) {
        if (raw == null) return SkillDelegation.CARRY;
        if (!(raw instanceof String s)) {
            throw new IllegalStateException("skill '" + stem + "': 'delegation' must be a string");
        }
        SkillDelegation parsed = SkillDelegation.parse(s);
        if (parsed == null) {
            throw new IllegalStateException(
                    "skill '" + stem + "': unknown delegation '" + s + "' (expected carry|stay)");
        }
        return parsed;
    }

    /**
     * Parses the optional {@code activation:} frontmatter mode
     * (skills.md §2, planning/archive/skill-activation-levels.md §3.4). Absent
     * means {@code null} — the effective mode then derives from
     * {@code triggers:} (see {@link ResolvedSkill#frontmatterActivation()}).
     * An unknown value fails the load like {@code lifecycle:} does: a
     * typo would otherwise silently hide the skill ("manual") or
     * advertise a skill the author never meant to offer.
     */
    private static @Nullable SkillActivation parseActivation(Object raw, String stem) {
        if (raw == null) return null;
        if (!(raw instanceof String s)) {
            throw new IllegalStateException("skill '" + stem + "': 'activation' must be a string");
        }
        SkillActivation parsed = SkillActivation.parse(s);
        if (parsed == null) {
            throw new IllegalStateException(
                    "skill '" + stem + "': unknown activation '" + s + "' (expected hidden|manual|trigger|agent)");
        }
        return parsed;
    }

    /**
     * Parses the optional {@code category:} picker-group key.
     *
     * <p>Hand-written YAML on both sides — the skill field and the ids in
     * {@code _vance/config/skill_categories.yaml} — so the value is
     * normalised (trim, lower-case) instead of rejected; it only ever
     * matches the equally normalised ids of the category document.
     * Blank means "no category" (null). A non-string value is a
     * malformed field and fails the skill load, same as every other
     * type guard — a number here is a typo an author wants to hear
     * about, not a silently ignored key.
     */
    private static String parseCategory(Object raw, String stem) {
        if (raw == null) return null;
        if (!(raw instanceof String s)) {
            throw new IllegalStateException("skill '" + stem + "': 'category' must be a string");
        }
        String normalized = s.trim().toLowerCase(Locale.ROOT);
        return normalized.isEmpty() ? null : normalized;
    }

    /**
     * Parses the {@code manualPaths} frontmatter list — folder paths
     * (relative to the document root) the skill contributes to
     * {@code manual_read} / {@code manual_list} when active. Each entry
     * is sanitised exactly like {@code ManualReadTool} sanitises its
     * runtime input so a malicious skill cannot trick the tool into
     * resolving outside the document tree:
     * <ul>
     *   <li>{@code \\} → {@code /} (normalisation)</li>
     *   <li>no {@code ..} segments anywhere</li>
     *   <li>no leading {@code /} (paths stay relative)</li>
     * </ul>
     * Empty / missing list yields {@link List#of()}.
     */
    private static List<String> parseManualPaths(Object raw, String stem) {
        List<String> rawList = stringList(raw, stem, "manualPaths");
        if (rawList.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(rawList.size());
        for (String p : rawList) {
            String norm = p.replace('\\', '/').trim();
            if (norm.contains("..") || norm.startsWith("/")) {
                throw new IllegalStateException("skill '" + stem + "': invalid manualPaths entry '" + p + "'");
            }
            out.add(norm);
        }
        return List.copyOf(out);
    }

    private record Frontmatter(String frontmatter, String body) {}

    private static Frontmatter splitFrontmatter(String raw, String stem) {
        String text = raw.replace("\r\n", "\n");
        if (!text.startsWith(FRONTMATTER_FENCE)) {
            throw new IllegalStateException("skill '" + stem + "' must start with a YAML frontmatter fence '---'");
        }
        int firstFenceEnd = text.indexOf('\n');
        if (firstFenceEnd < 0) {
            throw new IllegalStateException("skill '" + stem + "' has no body after the opening fence");
        }
        int closingFence = text.indexOf("\n" + FRONTMATTER_FENCE, firstFenceEnd);
        if (closingFence < 0) {
            throw new IllegalStateException("skill '" + stem + "' is missing a closing '---' fence");
        }
        String frontmatter = text.substring(firstFenceEnd + 1, closingFence);
        int afterClosing = closingFence + ("\n" + FRONTMATTER_FENCE).length();
        String body = afterClosing >= text.length() ? "" : text.substring(afterClosing);
        if (body.startsWith("\n")) body = body.substring(1);
        return new Frontmatter(frontmatter, body);
    }

    @SuppressWarnings("unchecked")
    private static List<ResolvedSkill.Trigger> parseTriggers(Object raw, String stem) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("skill '" + stem + "': 'triggers' must be a list");
        }
        List<ResolvedSkill.Trigger> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> mm)) {
                throw new IllegalStateException("skill '" + stem + "': triggers[" + i + "] must be a map");
            }
            Map<String, Object> spec = (Map<String, Object>) mm;
            String typeRaw = requireString(spec, "type", stem + " triggers[" + i + "]");
            SkillTriggerType type;
            try {
                type = SkillTriggerType.valueOf(typeRaw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException("skill '" + stem + "': unknown trigger type '" + typeRaw + "'", e);
            }
            String pattern = stringOrNull(spec.get("pattern"));
            List<String> keywords = stringList(spec.get("keywords"), stem, "triggers[" + i + "].keywords");
            switch (type) {
                case PATTERN -> {
                    if (pattern == null) {
                        throw new IllegalStateException("skill '" + stem + "': PATTERN trigger needs 'pattern'");
                    }
                }
                case KEYWORDS -> {
                    if (keywords.isEmpty()) {
                        throw new IllegalStateException("skill '" + stem + "': KEYWORDS trigger needs 'keywords'");
                    }
                }
            }
            out.add(new ResolvedSkill.Trigger(type, pattern, keywords));
        }
        return List.copyOf(out);
    }

    @SuppressWarnings("unchecked")
    /**
     * Parses the {@code scripts} frontmatter list — declarative
     * descriptors that resolve to virtual tools in the active turn's
     * tool-loop when the skill is active (see
     * {@code specification/public/skills.md} §13). Each entry has a
     * required {@code name} (used to compose the tool-name
     * {@code skill_<skillname>__<scriptname>}), a {@code target}
     * (BRAIN or FOOT), and a {@code file} relative to the skill
     * folder. Optional {@code description} is shown in the LLM's
     * tool-picker.
     *
     * <p>{@code FOOT} target is parsed but dropped with a warn-log
     * — Phase-4 of §13 isn't wired up yet, and silently ignoring
     * the entry would surprise authors. Their declaration is still
     * valid YAML; we just refuse to mount the tool.
     *
     * <p>Same cascade-tier constraint as referenceDocs: the script
     * file must live in the same layer as the SKILL.md (no
     * cross-tier reads).
     */
    private static List<ResolvedSkill.Script> parseScripts(
            Object raw, String stem, String skillFolderStem, SiblingReader siblings) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("skill '" + stem + "': 'scripts' must be a list");
        }
        List<ResolvedSkill.Script> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> mm)) {
                throw new IllegalStateException("skill '" + stem + "': scripts[" + i + "] must be a map");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> spec = (Map<String, Object>) mm;
            String name = requireString(spec, "name", stem + " scripts[" + i + "]");
            String targetRaw = requireString(spec, "target", stem + " scripts[" + i + "]");
            de.mhus.vance.api.skills.ScriptTarget target;
            try {
                target = de.mhus.vance.api.skills.ScriptTarget.valueOf(
                        targetRaw.trim().toUpperCase());
            } catch (IllegalArgumentException e) {
                throw new IllegalStateException(
                        "skill '" + stem + "' scripts[" + i + "]: unknown target '" + targetRaw
                                + "' (expected BRAIN or FOOT)",
                        e);
            }
            if (target == de.mhus.vance.api.skills.ScriptTarget.FOOT) {
                log.warn(
                        "Skill '{}' script '{}' targets FOOT — not implemented in v1, "
                                + "dropping declaration. Phase-4 of skills.md §13 is open.",
                        stem,
                        name);
                continue;
            }
            String relativePath = requireString(spec, "file", stem + " scripts[" + i + "]");
            String body = siblings.read(skillFolderStem, relativePath)
                    .orElseThrow(() -> new IllegalStateException(
                            "skill '" + stem + "': script file '" + relativePath + "' not found in this layer"));
            String description = stringOrNull(spec.get("description"));
            List<ResolvedSkill.Script.ScriptParam> params = parseScriptParams(spec.get("params"), stem, i);
            out.add(new ResolvedSkill.Script(name, target, description, params, body));
        }
        return List.copyOf(out);
    }

    /** Accepted JSON-Schema primitive types for a declared script param.
     *  Kept deliberately small — scripts do their own deep validation. */
    private static final java.util.Set<String> SCRIPT_PARAM_TYPES =
            java.util.Set.of("string", "number", "integer", "boolean", "object", "array");

    /**
     * Parses the optional {@code params} list of a script entry into
     * typed {@link ResolvedSkill.Script.ScriptParam}s. Missing / empty
     * list yields {@link List#of()} — the script stays free-form. Each
     * entry needs a {@code name} and a {@code type} from
     * {@link #SCRIPT_PARAM_TYPES}; {@code description} and
     * {@code required} (default {@code false}) are optional.
     */
    @SuppressWarnings("unchecked")
    private static List<ResolvedSkill.Script.ScriptParam> parseScriptParams(Object raw, String stem, int scriptIndex) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException(
                    "skill '" + stem + "' scripts[" + scriptIndex + "]: 'params' must be a list");
        }
        List<ResolvedSkill.Script.ScriptParam> out = new ArrayList<>(list.size());
        for (int j = 0; j < list.size(); j++) {
            Object item = list.get(j);
            if (!(item instanceof Map<?, ?> mm)) {
                throw new IllegalStateException(
                        "skill '" + stem + "' scripts[" + scriptIndex + "].params[" + j + "] must be a map");
            }
            Map<String, Object> spec = (Map<String, Object>) mm;
            String ctx = stem + " scripts[" + scriptIndex + "].params[" + j + "]";
            String name = requireString(spec, "name", ctx);
            String type = requireString(spec, "type", ctx).toLowerCase();
            if (!SCRIPT_PARAM_TYPES.contains(type)) {
                throw new IllegalStateException(
                        ctx + ": unknown param type '" + type + "' (expected one of " + SCRIPT_PARAM_TYPES + ")");
            }
            String description = stringOrNull(spec.get("description"));
            boolean required = spec.get("required") instanceof Boolean b && b;
            out.add(new ResolvedSkill.Script.ScriptParam(name, type, description, required));
        }
        return List.copyOf(out);
    }

    private static List<ResolvedSkill.ReferenceDoc> parseReferenceDocs(
            Object raw, String stem, String skillFolderStem, SiblingReader siblings) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("skill '" + stem + "': 'referenceDocs' must be a list");
        }
        List<ResolvedSkill.ReferenceDoc> out = new ArrayList<>(list.size());
        for (int i = 0; i < list.size(); i++) {
            Object item = list.get(i);
            if (!(item instanceof Map<?, ?> mm)) {
                throw new IllegalStateException("skill '" + stem + "': referenceDocs[" + i + "] must be a map");
            }
            Map<String, Object> spec = (Map<String, Object>) mm;
            String title = requireString(spec, "title", stem + " referenceDocs[" + i + "]");
            String relativePath = requireString(spec, "file", stem + " referenceDocs[" + i + "]");
            SkillReferenceDocLoadMode loadMode = SkillReferenceDocLoadMode.INLINE;
            Object loadModeRaw = spec.get("loadMode");
            if (loadModeRaw instanceof String s && !s.isBlank()) {
                try {
                    loadMode = SkillReferenceDocLoadMode.valueOf(s.trim().toUpperCase());
                } catch (IllegalArgumentException e) {
                    throw new IllegalStateException("skill '" + stem + "': unknown loadMode '" + s + "'", e);
                }
            }
            String content = siblings.read(skillFolderStem, relativePath)
                    .orElseThrow(() -> new IllegalStateException(
                            "skill '" + stem + "': reference file '" + relativePath + "' not found in this layer"));
            String summary = stringOrNull(spec.get("summary"));
            out.add(new ResolvedSkill.ReferenceDoc(title, content, loadMode, summary));
        }
        return List.copyOf(out);
    }

    private static String requireString(Map<String, Object> spec, String key, String context) {
        Object raw = spec.get(key);
        if (!(raw instanceof String s) || s.isBlank()) {
            throw new IllegalStateException(context + ": missing required string '" + key + "'");
        }
        return s.trim();
    }

    private static @Nullable String stringOrNull(Object raw) {
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object raw, String stem, String fieldName) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("skill '" + stem + "': '" + fieldName + "' must be a list");
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new IllegalStateException(
                        "skill '" + stem + "': '" + fieldName + "' contains a non-string or blank entry");
            }
            out.add(s);
        }
        return List.copyOf(out);
    }

    // ─── Sibling readers ───────────────────────────────────────────────────

    /** Reads a sibling file out of the same cascade tier the SKILL.md came from. */
    interface SiblingReader {
        Optional<String> read(String skillFolderStem, String relativePath);
    }

    private final class ProjectSiblingReader implements SiblingReader {
        private final String tenantId;
        private final String projectId;

        ProjectSiblingReader(String tenantId, String projectId) {
            this.tenantId = tenantId;
            this.projectId = projectId;
        }

        @Override
        public Optional<String> read(String skillFolderStem, String relativePath) {
            String path = siblingPathFor(skillFolderStem, relativePath);
            return documentService.findByPath(tenantId, projectId, path).map(SkillLoader.this::readDocAsString);
        }
    }

    private final class ResourceSiblingReader implements SiblingReader {
        @Override
        public Optional<String> read(String skillFolderStem, String relativePath) {
            String resourcePath =
                    "classpath:" + DocumentService.RESOURCE_PREFIX + siblingPathFor(skillFolderStem, relativePath);
            Resource resource = resourcePatternResolver.getResource(resourcePath);
            if (!resource.exists() || !resource.isReadable()) {
                return Optional.empty();
            }
            try (InputStream in = resource.getInputStream()) {
                return Optional.of(new String(in.readAllBytes(), StandardCharsets.UTF_8));
            } catch (IOException e) {
                throw new IllegalStateException(
                        "failed to read bundled sibling '" + relativePath + "': " + e.getMessage(), e);
            }
        }
    }
}
