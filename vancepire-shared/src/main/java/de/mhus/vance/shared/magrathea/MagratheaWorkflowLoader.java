package de.mhus.vance.shared.magrathea;

import de.mhus.vance.api.magrathea.MagratheaErrorKind;
import de.mhus.vance.api.magrathea.MagratheaTaskType;
import de.mhus.vance.api.magrathea.MagratheaWorkflowSource;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.document.LookupResult;
import de.mhus.vance.shared.home.HomeBootstrapService;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.nodes.Tag;
import org.yaml.snakeyaml.resolver.Resolver;

/**
 * Cascade-aware workflow loader for Magrathea. Reads one YAML per
 * workflow through {@link DocumentService#lookupCascade} /
 * {@link DocumentService#listByPrefixCascade}:
 * {@code project → _vance/workflows/<name>.yaml}.
 *
 * <p>Unlike recipes there is intentionally no resource tier — workflows
 * are always project- or tenant-specific (plan §12, mirrors scheduler).
 *
 * <p>Parse errors on individual entries surface to the caller via
 * {@link MagratheaWorkflowParseException}; bulk listings ({@link #listAll})
 * log and skip — a single broken doc must not poison project bootstrap
 * or admin views.
 *
 * <p>No in-memory cache. Each {@link #load} hits the document layer
 * once; callers that need a frozen snapshot (the running
 * {@code MagratheaProcess}) capture the YAML in {@code StartRecord} at
 * spawn time and never re-resolve.
 */
@Service
@ConditionalOnProperty(value = "vance.services.magrathea", havingValue = "true", matchIfMissing = false)
@RequiredArgsConstructor
@Slf4j
public class MagratheaWorkflowLoader {

    /** Path prefix for workflow documents in any cascade tier. */
    public static final String WORKFLOW_PATH_PREFIX = "_vance/workflows/";

    /** File suffix kept on the document path; the workflow name itself does not carry it. */
    public static final String WORKFLOW_PATH_SUFFIX = ".yaml";

    private final DocumentService documentService;

    /**
     * Resolve a single workflow by name in the project/_tenant cascade.
     * Returns empty if no tier carries it.
     */
    public Optional<ResolvedMagratheaWorkflow> load(String tenantId, @Nullable String projectId, String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        String norm = normalizedName(name);
        String path = pathFor(norm);
        Optional<LookupResult> hit = documentService.lookupCascade(tenantId, effectiveProjectId(projectId), path);
        if (hit.isEmpty()) return Optional.empty();
        LookupResult result = hit.get();
        if (result.source() == LookupResult.Source.RESOURCE) {
            // Defensive: resource layer is not part of the workflow design.
            log.warn("MagratheaWorkflowLoader: ignoring resource-layer workflow at '{}'", result.path());
            return Optional.empty();
        }
        try {
            return Optional.of(parse(norm, result));
        } catch (RuntimeException e) {
            throw new MagratheaWorkflowParseException(
                    "Failed to parse workflow '" + name + "' from "
                            + result.source() + " at path '" + result.path()
                            + "': " + e.getMessage(),
                    e);
        }
    }

    /**
     * Every workflow visible to the project: project entries override
     * {@code _vance/workflows/} entries by name. Malformed entries are
     * logged and skipped — the rest of the bootstrap continues.
     */
    public List<ResolvedMagratheaWorkflow> listAll(String tenantId, @Nullable String projectId) {
        Map<String, LookupResult> hits =
                documentService.listByPrefixCascade(tenantId, effectiveProjectId(projectId), WORKFLOW_PATH_PREFIX);
        List<ResolvedMagratheaWorkflow> out = new ArrayList<>(hits.size());
        for (Map.Entry<String, LookupResult> e : hits.entrySet()) {
            String path = e.getKey();
            String name = nameFromPath(path);
            if (name == null) continue;
            LookupResult hit = e.getValue();
            if (hit.source() == LookupResult.Source.RESOURCE) continue;
            try {
                out.add(parse(name, hit));
            } catch (RuntimeException ex) {
                log.warn(
                        "MagratheaWorkflowLoader: skipping malformed workflow path='{}' source={}: {}",
                        path,
                        hit.source(),
                        ex.getMessage());
            }
        }
        return out;
    }

    /**
     * Validate a YAML body without persisting it. Used by REST and the
     * agent tools before writing — malformed input never reaches the
     * document layer.
     *
     * @throws MagratheaWorkflowParseException with a field-level error message
     */
    public ResolvedMagratheaWorkflow validateYaml(String name, String yaml) {
        return parseYaml(name, yaml);
    }

    /**
     * Static counterpart of {@link #validateYaml}. Parsing never touches the
     * document layer, so callers that must work regardless of
     * {@code vance.services.magrathea} — the {@code vance-workflow}
     * {@link de.mhus.vance.shared.document.kind.KindHandler}, which keeps the
     * kind known even on a server that runs no workflows — validate content
     * without holding a loader bean.
     *
     * @throws MagratheaWorkflowParseException with a field-level error message
     */
    public static ResolvedMagratheaWorkflow parseYaml(String name, String yaml) {
        String norm = normalizedName(name);
        try {
            return parse(norm, syntheticHit(norm, yaml));
        } catch (RuntimeException ex) {
            throw new MagratheaWorkflowParseException("workflow YAML invalid: " + ex.getMessage(), ex);
        }
    }

    private static String pathFor(String name) {
        return WORKFLOW_PATH_PREFIX + name + WORKFLOW_PATH_SUFFIX;
    }

    private static String normalizedName(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    private static String effectiveProjectId(@Nullable String projectId) {
        return (projectId == null || projectId.isBlank()) ? HomeBootstrapService.TENANT_PROJECT_NAME : projectId;
    }

    public static @Nullable String nameFromPath(String path) {
        if (!path.startsWith(WORKFLOW_PATH_PREFIX)) return null;
        if (!path.endsWith(WORKFLOW_PATH_SUFFIX)) return null;
        String stem = path.substring(WORKFLOW_PATH_PREFIX.length(), path.length() - WORKFLOW_PATH_SUFFIX.length());
        return stem.isBlank() ? null : stem;
    }

    private static LookupResult syntheticHit(String name, String yaml) {
        return new LookupResult(
                WORKFLOW_PATH_PREFIX + name + WORKFLOW_PATH_SUFFIX,
                yaml,
                LookupResult.Source.PROJECT,
                /*document*/ null);
    }

    // ──────────── parser ────────────

    /**
     * YAML resolver that uses YAML-1.2 boolean semantics — only
     * {@code true}/{@code false} are coerced to {@link Boolean}.
     * Default SnakeYAML uses YAML-1.1 which also treats
     * {@code on}/{@code off}/{@code yes}/{@code no} as booleans, which
     * would silently rewrite the {@code on:} keys workflows depend on
     * to {@link Boolean#TRUE} — the same gotcha GitHub Actions avoids
     * by adopting YAML-1.2 in its own parser.
     */
    private static final Resolver YAML_1_2_RESOLVER = new Resolver() {
        @Override
        protected void addImplicitResolvers() {
            addImplicitResolver(Tag.BOOL, Pattern.compile("^(?:true|True|TRUE|false|False|FALSE)$"), "tTfF");
            addImplicitResolver(Tag.INT, Pattern.compile("^(?:[-+]?(?:[0-9][0-9_]*))$"), "-+0123456789");
            addImplicitResolver(
                    Tag.FLOAT,
                    Pattern.compile("^(?:[-+]?(?:[0-9][0-9_]*)?\\.[0-9_]+(?:[eE][-+]?[0-9]+)?"
                            + "|[-+]?(?:[0-9][0-9_]*)(?:[eE][-+]?[0-9]+)|[-+]?\\.(?:inf|Inf|INF)|\\.(?:nan|NaN|NAN))$"),
                    "-+0123456789.");
            addImplicitResolver(Tag.MERGE, Pattern.compile("^(?:<<)$"), "<");
            addImplicitResolver(Tag.NULL, Pattern.compile("^(?:~|null|Null|NULL| *)$"), "~nN\0");
            addImplicitResolver(Tag.NULL, Pattern.compile("^$"), null);
            addImplicitResolver(
                    Tag.TIMESTAMP,
                    Pattern.compile("^(?:[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]"
                            + "|[0-9][0-9][0-9][0-9]-[0-9][0-9]?-[0-9][0-9]?"
                            + "(?:[Tt]|[ \\t]+)[0-9][0-9]?:[0-9][0-9]:[0-9][0-9](?:\\.[0-9]*)?"
                            + "(?:[ \\t]*(?:Z|[-+][0-9][0-9]?(?::[0-9][0-9])?))?)$"),
                    "0123456789");
        }
    };

    private static Yaml createWorkflowYamlParser() {
        Yaml y = new Yaml();
        // Replace the default 1.1 resolver with our 1.2 variant — see field javadoc.
        java.lang.reflect.Field f;
        try {
            f = Yaml.class.getDeclaredField("resolver");
            f.setAccessible(true);
            f.set(y, YAML_1_2_RESOLVER);
        } catch (ReflectiveOperationException ex) {
            throw new IllegalStateException("SnakeYAML internals changed — cannot install YAML-1.2 resolver", ex);
        }
        return y;
    }

    @SuppressWarnings("unchecked")
    private static ResolvedMagratheaWorkflow parse(String name, LookupResult hit) {
        Yaml yaml = createWorkflowYamlParser();
        Object parsed = yaml.load(hit.content());
        if (parsed == null) {
            throw new IllegalStateException("workflow YAML is empty");
        }
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            throw new IllegalStateException("workflow YAML must have a top-level map");
        }
        Map<String, Object> spec = (Map<String, Object>) rawMap;

        String description = stringOrNull(spec.get("description"));
        String version = stringOrNull(spec.get("version"));
        String startState = stringOrThrow(spec.get("start"), "start");

        Map<String, MagratheaParameterSpec> parameters = parseParameters(spec.get("parameters"));
        MagratheaBoundsSpec bounds = parseBounds(spec.get("bounds"));
        List<String> allowedTools = stringList(spec.get("allowedTools"), "allowedTools");
        List<String> tags = stringList(spec.get("tags"), "tags");

        Map<String, MagratheaStateSpec> states = parseStates(spec.get("states"));
        if (states.isEmpty()) {
            throw new IllegalStateException("workflow has no 'states' — at least one is required");
        }
        if (!states.containsKey(startState)) {
            throw new IllegalStateException("'start: " + startState + "' does not match any state in 'states:'");
        }

        validateTransitionTargets(states);
        validateLoops(states);

        DocumentDocument doc = hit.document();
        return new ResolvedMagratheaWorkflow(
                name,
                hit.content(),
                mapSource(hit.source()),
                doc == null ? null : doc.getId(),
                doc == null ? null : doc.getCreatedBy(),
                description,
                version,
                startState,
                orderedCopy(parameters),
                orderedCopy(states),
                bounds,
                allowedTools,
                tags);
    }

    /**
     * Unmodifiable copy that keeps the order things were declared in.
     * {@code Map.copyOf} does not: its iteration order is unspecified, so a
     * form built from the parameters showed them in a different order than
     * the document lists them — the required one last.
     */
    private static <K, V> Map<K, V> orderedCopy(Map<K, V> source) {
        return java.util.Collections.unmodifiableMap(new LinkedHashMap<>(source));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, MagratheaParameterSpec> parseParameters(@Nullable Object raw) {
        if (raw == null) return Map.of();
        if (!(raw instanceof Map<?, ?> pm)) {
            throw new IllegalStateException("'parameters' must be a map");
        }
        Map<String, MagratheaParameterSpec> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : pm.entrySet()) {
            String key = String.valueOf(e.getKey());
            if (!(e.getValue() instanceof Map<?, ?> v)) {
                throw new IllegalStateException("parameter '" + key + "' must be a map of {type, required?, default?}");
            }
            Map<String, Object> entry = (Map<String, Object>) v;
            String type = stringOrThrow(entry.get("type"), "parameters." + key + ".type");
            boolean required = entry.get("required") instanceof Boolean b && b;
            Object defaultValue = entry.get("default");
            out.put(key, new MagratheaParameterSpec(type, required, defaultValue));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static MagratheaBoundsSpec parseBounds(@Nullable Object raw) {
        if (raw == null) return MagratheaBoundsSpec.empty();
        if (!(raw instanceof Map<?, ?> bm)) {
            throw new IllegalStateException("'bounds' must be a map");
        }
        Map<String, Object> b = (Map<String, Object>) bm;
        return new MagratheaBoundsSpec(
                numberAsDoubleOrNull(b.get("maxTotalCostUsd"), "bounds.maxTotalCostUsd"),
                numberAsLongOrNull(b.get("maxWallclockSeconds"), "bounds.maxWallclockSeconds"),
                numberAsIntOrNull(b.get("maxTaskSpawns"), "bounds.maxTaskSpawns"));
    }

    @SuppressWarnings("unchecked")
    private static Map<String, MagratheaStateSpec> parseStates(@Nullable Object raw) {
        if (raw == null) {
            throw new IllegalStateException("missing required field 'states'");
        }
        if (!(raw instanceof Map<?, ?> sm)) {
            throw new IllegalStateException("'states' must be a map of state-name → state-def");
        }
        Map<String, MagratheaStateSpec> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : sm.entrySet()) {
            String name = String.valueOf(e.getKey());
            if (!(e.getValue() instanceof Map<?, ?> v)) {
                throw new IllegalStateException("state '" + name + "' must be a map");
            }
            out.put(name, parseState(name, (Map<String, Object>) v));
        }
        return out;
    }

    private static MagratheaStateSpec parseState(String name, Map<String, Object> raw) {
        MagratheaTaskType type = parseTaskType(raw.get("type"), name);
        String description = stringOrNull(raw.get("description"));
        Integer timeoutSeconds = numberAsIntOrNull(raw.get("timeoutSeconds"), "states." + name + ".timeoutSeconds");
        String storeAs = stringOrNull(raw.get("storeAs"));
        String enterCounter = stringOrNull(raw.get("enterCounter"));
        List<String> resetCounters = parseNameList(raw.get("resetCounters"), name);

        Map<String, String> onOutcomes = parseOnBlock(raw.get("on"), name);
        Map<MagratheaErrorKind, String> catchKinds = parseCatchBlock(raw.get("catch"), name);
        List<MagratheaTransition> transitions = parseTransitions(raw.get("transitions"), name, type);
        MagratheaRetrySpec retry = parseRetry(raw.get("retry"), name);

        // Everything left over is type-specific — copy verbatim for the type-executor.
        // A key written without a value (`recipe:` on its own line, which any
        // half-finished edit produces) parses to null. Drop those: the map is
        // read with get(), where absent and present-but-null are the same
        // answer — but Map.copyOf below rejects a null value with a raw NPE,
        // which would surface as the useless message "workflow YAML invalid: null".
        Map<String, Object> spec = new LinkedHashMap<>();
        Set<String> lifecycleKeys = Set.of(
                "type",
                "description",
                "timeoutSeconds",
                "storeAs",
                "enterCounter",
                "resetCounters",
                "on",
                "catch",
                "transitions",
                "retry");
        for (Map.Entry<String, Object> e : raw.entrySet()) {
            if (lifecycleKeys.contains(e.getKey())) continue;
            if (e.getValue() == null) continue;
            spec.put(e.getKey(), e.getValue());
        }

        if (type == MagratheaTaskType.FOR_EACH_TASK) {
            validateForEach(name, onOutcomes, spec);
        }
        if (type == MagratheaTaskType.END && (!onOutcomes.isEmpty() || !catchKinds.isEmpty())) {
            throw new IllegalStateException(
                    "state '" + name + "' (end) has no way on of its own: it takes no 'on:' and no 'catch:'");
        }

        return new MagratheaStateSpec(
                name,
                type,
                description,
                timeoutSeconds,
                storeAs,
                enterCounter,
                resetCounters,
                orderedCopy(onOutcomes),
                orderedCopy(catchKinds),
                List.copyOf(transitions),
                retry,
                Map.copyOf(spec));
    }

    /** Names a loop may not give its element: the engine writes them next to it. */
    private static final Set<String> RESERVED_LOOP_NAMES = Set.of("index", "count");

    private static final java.util.regex.Pattern LOOP_NAME = java.util.regex.Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

    /**
     * What a {@code for_each_task} has to say: the list ({@code items}), where each element goes ({@code each})
     * and where the loop ends up ({@code done}); and, when given, a usable element name and a sane
     * {@code maxItems}.
     */
    private static void validateForEach(String name, Map<String, String> onOutcomes, Map<String, Object> spec) {
        Object items = spec.get("items");
        if (items == null || (items instanceof String s && s.isBlank())) {
            throw new IllegalStateException("state '" + name + "' (for_each_task) needs 'items'");
        }
        for (String outcome : List.of(MagratheaLoopBody.OUTCOME_EACH, MagratheaLoopBody.OUTCOME_DONE)) {
            if (!onOutcomes.containsKey(outcome)) {
                throw new IllegalStateException(
                        "state '" + name + "' (for_each_task) needs 'on: " + outcome + ": <state>'");
            }
        }
        Object as = spec.get("as");
        if (as != null) {
            String element = String.valueOf(as);
            if (!LOOP_NAME.matcher(element).matches() || RESERVED_LOOP_NAMES.contains(element)) {
                throw new IllegalStateException("state '" + name + "' 'as: " + element
                        + "' is not a usable element name" + " (letters, digits and '_'; not 'index' or 'count')");
            }
        }
        Integer maxItems = numberAsIntOrNull(spec.get("maxItems"), "states." + name + ".maxItems");
        if (maxItems != null && (maxItems < 1 || maxItems > 1000)) {
            throw new IllegalStateException("state '" + name + "' maxItems must be between 1 and 1000");
        }
    }

    /**
     * The arrow {@code each} of a loop must lead somewhere else than back to the loop: that body would be empty.
     * An {@code end} has to sit in the body of a loop, or there is nothing for it to end — and in the bodies of
     * loops that lie one inside the other, or it is unclear which it ends.
     */
    private static void validateLoops(Map<String, MagratheaStateSpec> states) {
        for (MagratheaStateSpec state : states.values()) {
            if (state.type() == MagratheaTaskType.FOR_EACH_TASK
                    && state.name().equals(state.onOutcomes().get(MagratheaLoopBody.OUTCOME_EACH))) {
                throw new IllegalStateException(
                        "state '" + state.name() + "' (for_each_task) leads 'each' back to itself; it has no body");
            }
            if (state.type() == MagratheaTaskType.END
                    && MagratheaLoopBody.enclosingLoop(states, state.name()).isEmpty()) {
                throw new IllegalStateException(
                        "state '" + state.name() + "' (end) is not in the body of a for_each_task; there is nothing"
                                + " for it to end — use a terminal to end the run");
            }
        }
    }

    /** A list of variable names, as {@code resetCounters:} takes. */
    private static List<String> parseNameList(@Nullable Object raw, String stateName) {
        if (raw == null) return List.of();
        if (raw instanceof String s) {
            return s.isBlank() ? List.of() : List.of(s.trim());
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("state '" + stateName + "' resetCounters must be a list of names");
        }
        List<String> out = new java.util.ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String s && !s.isBlank()) {
                out.add(s.trim());
            } else {
                throw new IllegalStateException("state '" + stateName + "' resetCounters entries must be names");
            }
        }
        return List.copyOf(out);
    }

    private static MagratheaTaskType parseTaskType(@Nullable Object raw, String stateName) {
        if (!(raw instanceof String s) || s.isBlank()) {
            throw new IllegalStateException("state '" + stateName + "' is missing required 'type'");
        }
        String norm = s.trim().toUpperCase(Locale.ROOT).replace('-', '_');
        try {
            return MagratheaTaskType.valueOf(norm);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("state '" + stateName + "' has unknown type '" + s + "'", ex);
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, String> parseOnBlock(@Nullable Object raw, String stateName) {
        if (raw == null) return Map.of();
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalStateException("state '" + stateName + "' has non-map 'on:' block");
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<String, Object>) m).entrySet()) {
            String outcome = String.valueOf(e.getKey());
            if (!(e.getValue() instanceof String target) || target.isBlank()) {
                throw new IllegalStateException(
                        "state '" + stateName + "' has non-string target for outcome '" + outcome + "'");
            }
            out.put(outcome, target);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static Map<MagratheaErrorKind, String> parseCatchBlock(@Nullable Object raw, String stateName) {
        if (raw == null) return Map.of();
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalStateException("state '" + stateName + "' has non-map 'catch:' block");
        }
        Map<MagratheaErrorKind, String> out = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : ((Map<String, Object>) m).entrySet()) {
            String key =
                    String.valueOf(e.getKey()).trim().toUpperCase(Locale.ROOT).replace('-', '_');
            MagratheaErrorKind kind;
            try {
                kind = MagratheaErrorKind.valueOf(key);
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException(
                        "state '" + stateName + "' catch-key '" + e.getKey() + "' is not a known error kind", ex);
            }
            if (!(e.getValue() instanceof String target) || target.isBlank()) {
                throw new IllegalStateException(
                        "state '" + stateName + "' catch target for '" + key + "' must be a non-blank state name");
            }
            out.put(kind, target);
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static List<MagratheaTransition> parseTransitions(
            @Nullable Object raw, String stateName, MagratheaTaskType type) {
        if (raw == null) return List.of();
        if (type != MagratheaTaskType.CONDITION_TASK) {
            throw new IllegalStateException("state '" + stateName + "' has 'transitions:' but type is " + type
                    + " — only CONDITION_TASK accepts an ordered transition list");
        }
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("state '" + stateName + "' 'transitions:' must be a list");
        }
        List<MagratheaTransition> out = new ArrayList<>(list.size());
        boolean elseSeen = false;
        for (Object item : list) {
            if (!(item instanceof Map<?, ?> entry)) {
                throw new IllegalStateException("state '" + stateName + "' transition entry must be a map");
            }
            Map<String, Object> e = (Map<String, Object>) entry;
            String target;
            String condition;
            if (e.containsKey("else")) {
                condition = null;
                target = stringOrThrow(e.get("else"), "transitions[else].target");
                elseSeen = true;
            } else {
                if (elseSeen) {
                    throw new IllegalStateException(
                            "state '" + stateName + "' has transition entries after the 'else:' branch");
                }
                condition = stringOrThrow(e.get("if"), "transitions[if]");
                target = stringOrThrow(e.get("to"), "transitions[to]");
            }
            out.add(new MagratheaTransition(condition, target));
        }
        return out;
    }

    @SuppressWarnings("unchecked")
    private static MagratheaRetrySpec parseRetry(@Nullable Object raw, String stateName) {
        if (raw == null) return MagratheaRetrySpec.none();
        if (!(raw instanceof Map<?, ?> m)) {
            throw new IllegalStateException("state '" + stateName + "' has non-map 'retry:' block");
        }
        Map<String, Object> r = (Map<String, Object>) m;
        int maxAttempts = numberAsIntOrDefault(r.get("maxAttempts"), 1, "states." + stateName + ".retry.maxAttempts");
        if (maxAttempts < 1) {
            throw new IllegalStateException("state '" + stateName + "' retry.maxAttempts must be ≥ 1");
        }
        int backoff =
                numberAsIntOrDefault(r.get("backoffSeconds"), 30, "states." + stateName + ".retry.backoffSeconds");
        if (backoff < 0) {
            throw new IllegalStateException("state '" + stateName + "' retry.backoffSeconds must be ≥ 0");
        }
        Set<MagratheaErrorKind> onKinds = parseErrorKindList(r.get("on"), "states." + stateName + ".retry.on");
        return new MagratheaRetrySpec(maxAttempts, onKinds, backoff);
    }

    private static Set<MagratheaErrorKind> parseErrorKindList(@Nullable Object raw, String fieldPath) {
        if (raw == null) return Set.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("'" + fieldPath + "' must be a list");
        }
        EnumSet<MagratheaErrorKind> set = EnumSet.noneOf(MagratheaErrorKind.class);
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new IllegalStateException("'" + fieldPath + "' contains a non-string or blank entry");
            }
            String key = s.trim().toUpperCase(Locale.ROOT).replace('-', '_');
            try {
                set.add(MagratheaErrorKind.valueOf(key));
            } catch (IllegalArgumentException ex) {
                throw new IllegalStateException("'" + fieldPath + "' has unknown error kind '" + s + "'", ex);
            }
        }
        return Set.copyOf(set);
    }

    private static void validateTransitionTargets(Map<String, MagratheaStateSpec> states) {
        Set<String> known = states.keySet();
        for (MagratheaStateSpec state : states.values()) {
            for (Map.Entry<String, String> e : state.onOutcomes().entrySet()) {
                if (!known.contains(e.getValue())) {
                    throw new IllegalStateException("state '" + state.name() + "' outcome '" + e.getKey()
                            + "' points to unknown state '" + e.getValue() + "'");
                }
            }
            for (Map.Entry<MagratheaErrorKind, String> e : state.catchKinds().entrySet()) {
                if (!known.contains(e.getValue())) {
                    throw new IllegalStateException("state '" + state.name() + "' catch '" + e.getKey()
                            + "' points to unknown state '" + e.getValue() + "'");
                }
            }
            for (MagratheaTransition t : state.transitions()) {
                if (!known.contains(t.target())) {
                    throw new IllegalStateException("state '" + state.name() + "' transition target '" + t.target()
                            + "' is not a declared state");
                }
            }
        }
    }

    // ──────────── small helpers ────────────

    private static MagratheaWorkflowSource mapSource(LookupResult.Source source) {
        return switch (source) {
            case PROJECT -> MagratheaWorkflowSource.PROJECT;
            case VANCE -> MagratheaWorkflowSource.TENANT;
            case RESOURCE -> throw new IllegalStateException("resource layer is not allowed for workflows");
        };
    }

    private static String stringOrThrow(@Nullable Object raw, String fieldName) {
        if (!(raw instanceof String s) || s.isBlank()) {
            throw new IllegalStateException("missing required field '" + fieldName + "' (must be a non-empty string)");
        }
        return s;
    }

    private static @Nullable String stringOrNull(@Nullable Object raw) {
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(@Nullable Object raw, String fieldName) {
        if (raw == null) return List.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("'" + fieldName + "' must be a list");
        }
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new IllegalStateException("'" + fieldName + "' contains a non-string or blank entry");
            }
            out.add(s);
        }
        return List.copyOf(out);
    }

    private static @Nullable Integer numberAsIntOrNull(@Nullable Object raw, String fieldPath) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.intValue();
        throw new IllegalStateException("'" + fieldPath + "' must be a number");
    }

    private static int numberAsIntOrDefault(@Nullable Object raw, int fallback, String fieldPath) {
        Integer val = numberAsIntOrNull(raw, fieldPath);
        return val == null ? fallback : val;
    }

    private static @Nullable Long numberAsLongOrNull(@Nullable Object raw, String fieldPath) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.longValue();
        throw new IllegalStateException("'" + fieldPath + "' must be a number");
    }

    private static @Nullable Double numberAsDoubleOrNull(@Nullable Object raw, String fieldPath) {
        if (raw == null) return null;
        if (raw instanceof Number n) return n.doubleValue();
        throw new IllegalStateException("'" + fieldPath + "' must be a number");
    }
}
