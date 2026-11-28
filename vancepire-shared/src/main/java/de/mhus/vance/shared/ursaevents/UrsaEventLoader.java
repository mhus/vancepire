package de.mhus.vance.shared.ursaevents;

import de.mhus.vance.api.ursaevents.EventSource;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.document.LookupResult;
import de.mhus.vance.shared.home.HomeBootstrapService;
import de.mhus.vance.shared.permission.RunAsReader;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Service;
import org.yaml.snakeyaml.Yaml;

/**
 * Cascade-aware event loader. Mirrors {@code UrsaSchedulerLoader}: one YAML
 * per event under {@code _vance/events/<name>.yaml}, resolved through
 * {@link DocumentService#lookupCascade}: {@code project → _tenant}.
 *
 * <p>The resource tier is intentionally not supported — events ship
 * tenant-specific secrets, so a classpath layer would be a security
 * footgun.
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class UrsaEventLoader implements RunAsReader {

    /** Path prefix used for event documents in any cascade tier. */
    public static final String EVENT_PATH_PREFIX = "_vance/events/";

    /** File suffix kept on the document path; the event name itself does not carry it. */
    public static final String EVENT_PATH_SUFFIX = ".yaml";

    /** What a name of an event made by the server may be: it becomes a document path, a setting key and a URL segment. */
    public static final java.util.regex.Pattern NAME = java.util.regex.Pattern.compile("[a-z0-9][a-z0-9._-]{0,63}");

    private final DocumentService documentService;

    /**
     * Resolve a single event by name in the project/_tenant cascade.
     * Returns empty if no tier carries it.
     */
    public Optional<ResolvedUrsaEvent> load(String tenantId, @Nullable String projectId, String name) {
        if (name == null || name.isBlank()) return Optional.empty();
        String path = pathFor(name);
        Optional<LookupResult> hit = documentService.lookupCascade(tenantId, effectiveProjectId(projectId), path);
        if (hit.isEmpty()) return Optional.empty();
        LookupResult result = hit.get();
        if (result.source() == LookupResult.Source.RESOURCE) {
            log.warn("UrsaEventLoader: ignoring resource-layer event at '{}'", result.path());
            return Optional.empty();
        }
        try {
            return Optional.of(parse(normalizedName(name), result));
        } catch (RuntimeException e) {
            throw new UrsaEventParseException(
                    "Failed to parse event '" + name + "' from "
                            + result.source() + " at path '" + result.path()
                            + "': " + e.getMessage(),
                    e);
        }
    }

    /**
     * Every event visible to the project: project entries override
     * {@code _vance/events/} entries by name. Malformed entries are
     * logged and skipped — the rest of the listing continues.
     */
    public List<ResolvedUrsaEvent> listAll(String tenantId, @Nullable String projectId) {
        Map<String, LookupResult> hits =
                documentService.listByPrefixCascade(tenantId, effectiveProjectId(projectId), EVENT_PATH_PREFIX);
        List<ResolvedUrsaEvent> out = new ArrayList<>(hits.size());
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
                        "UrsaEventLoader: skipping malformed event path='{}' source={}: {}",
                        path,
                        hit.source(),
                        ex.getMessage());
            }
        }
        return out;
    }

    /** Event documents are executed under their author or their {@code runAs}. */
    @Override
    public boolean executes(String path) {
        return nameFromPath(path) != null;
    }

    @Override
    public @Nullable String declaredRunAs(String path, String content) {
        String name = nameFromPath(path);
        if (name == null) return null;
        try {
            String runAs = validateYaml(name, content).runAs();
            return runAs == null || runAs.isBlank() ? null : runAs;
        } catch (RuntimeException e) {
            // Does not parse → the event endpoint will not run it either.
            return null;
        }
    }

    /**
     * Validate a YAML body without persisting. Used by the agent tools
     * and the REST controller before writing an event document.
     *
     * @throws UrsaEventParseException with a field-level error message
     */
    public ResolvedUrsaEvent validateYaml(String name, String yaml) {
        String norm = normalizedName(name);
        try {
            return parse(norm, syntheticHit(norm, yaml));
        } catch (RuntimeException ex) {
            throw new UrsaEventParseException("event YAML invalid: " + ex.getMessage(), ex);
        }
    }

    private static String pathFor(String name) {
        return EVENT_PATH_PREFIX + normalizedName(name) + EVENT_PATH_SUFFIX;
    }

    private static String normalizedName(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    private static String effectiveProjectId(@Nullable String projectId) {
        return (projectId == null || projectId.isBlank()) ? HomeBootstrapService.TENANT_PROJECT_NAME : projectId;
    }

    private static @Nullable String nameFromPath(String path) {
        if (!path.startsWith(EVENT_PATH_PREFIX)) return null;
        if (!path.endsWith(EVENT_PATH_SUFFIX)) return null;
        String stem = path.substring(EVENT_PATH_PREFIX.length(), path.length() - EVENT_PATH_SUFFIX.length());
        return stem.isBlank() ? null : stem;
    }

    private static LookupResult syntheticHit(String name, String yaml) {
        return new LookupResult(
                EVENT_PATH_PREFIX + name + EVENT_PATH_SUFFIX, yaml, LookupResult.Source.PROJECT, /*document*/ null);
    }

    @SuppressWarnings("unchecked")
    private static ResolvedUrsaEvent parse(String name, LookupResult hit) {
        Yaml yaml = new Yaml();
        Object parsed = yaml.load(hit.content());
        if (parsed == null) {
            throw new IllegalStateException("event YAML is empty");
        }
        if (!(parsed instanceof Map<?, ?> rawMap)) {
            throw new IllegalStateException("event YAML must have a top-level map");
        }
        Map<String, Object> spec = (Map<String, Object>) rawMap;

        String recipe = stringOrNull(spec.get("recipe"));
        String workflow = stringOrNull(spec.get("workflow"));
        de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler.ScriptSpec script =
                parseScriptSpec(spec.get("script"));
        int targetCount = (recipe != null ? 1 : 0) + (workflow != null ? 1 : 0) + (script != null ? 1 : 0);
        if (targetCount > 1) {
            throw new IllegalStateException("'recipe', 'workflow', 'script' are mutually exclusive — set exactly one");
        }
        if (targetCount == 0) {
            throw new IllegalStateException("missing trigger target — set 'recipe', 'workflow' or 'script'");
        }
        String initialMessage = stringOrNull(spec.get("initialMessage"));
        String description = stringOrNull(spec.get("description"));
        boolean enabled = !(spec.get("enabled") instanceof Boolean b) || b;

        Set<String> methods = parseMethods(spec.get("methods"));

        // Auth is mandatory, and an open event must say so. Omitting the
        // block used to mean "public", which made the unsafe case the
        // silent one; now it is a load error naming the one-line fix.
        Object rawAuth = spec.get("auth");
        if (rawAuth == null) {
            throw new IllegalStateException("missing 'auth' block — set 'auth.tokenSetting', 'auth.token', "
                    + "or 'auth.public: true' to declare the event deliberately open");
        }
        if (!(rawAuth instanceof Map<?, ?> am)) {
            throw new IllegalStateException("'auth' must be a map");
        }
        Map<String, Object> auth = (Map<String, Object>) am;
        String tokenLiteral = stringOrNull(auth.get("token"));
        String tokenSettingKey = stringOrNull(auth.get("tokenSetting"));
        boolean authPublic = auth.get("public") instanceof Boolean pub && pub;
        WebhookSignatureSpec signature = null;
        if (auth.get("signature") != null) {
            if (!(auth.get("signature") instanceof Map<?, ?> sm)) {
                throw new IllegalStateException("'auth.signature' must be a map");
            }
            signature = WebhookSignatureSpec.parse(sm);
        }
        int authCount = (tokenLiteral != null ? 1 : 0)
                + (tokenSettingKey != null ? 1 : 0)
                + (authPublic ? 1 : 0)
                + (signature != null ? 1 : 0);
        if (authCount > 1) {
            throw new IllegalStateException("'auth.token', 'auth.tokenSetting', 'auth.signature' and 'auth.public' "
                    + "are mutually exclusive — set exactly one");
        }
        if (authCount == 0) {
            throw new IllegalStateException("'auth' block carries none of 'tokenSetting', 'token', 'signature', "
                    + "'public: true' — set exactly one");
        }

        Integer rateLimitPerMinute = null;
        if (spec.get("rateLimit") != null) {
            if (!(spec.get("rateLimit") instanceof Map<?, ?> rl)
                    || !(rl.get("perMinute") instanceof Number perMinute)
                    || perMinute.intValue() < 0) {
                throw new IllegalStateException("'rateLimit' must be a map with a non-negative 'perMinute'");
            }
            rateLimitPerMinute = perMinute.intValue();
        }
        String idempotencyHeader = stringOrNull(spec.get("idempotencyHeader"));

        Boolean async = booleanOrNull(spec.get("async"), "async");
        if (Boolean.FALSE.equals(async) && script == null) {
            // Waiting for a spawn is unbounded: a think-process is
            // lane-serialised and may block on user input, so there is no
            // result to return and no error either. Rejecting here beats
            // a request that hangs until some proxy gives up.
            throw new IllegalStateException("'async: false' is only supported for 'script:' events — a recipe or "
                    + "workflow spawn is open-ended; poll its id instead");
        }
        Boolean outputToAgents = booleanOrNull(spec.get("outputToAgents"), "outputToAgents");
        WebhookReplySpec reply = parseReply(spec.get("reply"), script != null);

        Map<String, Object> params = new LinkedHashMap<>();
        Object rawParams = spec.get("params");
        if (rawParams != null) {
            if (!(rawParams instanceof Map<?, ?> pm)) {
                throw new IllegalStateException("'params' must be a map");
            }
            for (Map.Entry<?, ?> p : pm.entrySet()) {
                params.put(String.valueOf(p.getKey()), p.getValue());
            }
        }

        String runAsRaw = stringOrNull(spec.get("runAs"));
        List<String> tags = stringList(spec.get("tags"), "tags");

        DocumentDocument doc = hit.document();
        // Impersonation gate: honor runAs only from a *persisted, privileged*
        // source document ($meta.privileged); a non-privileged event trigger
        // cannot escalate. doc == null means validation/preview or a bundled
        // (in-code, trusted) source — keep the raw value there. See
        // planning/permission-system-concept.md §4.3a.
        String runAs = (doc == null || doc.isPrivileged()) ? runAsRaw : null;
        return new ResolvedUrsaEvent(
                name,
                hit.content(),
                mapSource(hit.source()),
                doc == null ? null : doc.getId(),
                doc == null ? null : doc.getCreatedBy(),
                description,
                recipe,
                workflow,
                script,
                initialMessage,
                enabled,
                Set.copyOf(methods),
                tokenLiteral,
                tokenSettingKey,
                authPublic,
                Map.copyOf(params),
                runAs,
                async,
                outputToAgents,
                tags,
                signature,
                rateLimitPerMinute,
                idempotencyHeader,
                reply,
                stringOrNull(spec.get("from")),
                stringOrNull(spec.get("subscription")),
                stringMap(spec.get("inputs")),
                doc == null ? null : doc.getCreatedAt());
    }

    private static Map<String, String> stringMap(@Nullable Object raw) {
        Map<String, String> out = new LinkedHashMap<>();
        if (raw instanceof Map<?, ?> map) {
            map.forEach((k, v) -> out.put(String.valueOf(k), String.valueOf(v)));
        }
        return Map.copyOf(out);
    }

    /** Parses {@code reply:}; {@code null} when absent. */
    private static @Nullable WebhookReplySpec parseReply(@Nullable Object raw, boolean scriptEvent) {
        if (raw == null) return null;
        if (scriptEvent) {
            throw new IllegalStateException(
                    "'reply' is not supported for 'script:' events — a script answers with " + "its own return value");
        }
        if (!(raw instanceof Map<?, ?> map)) {
            throw new IllegalStateException("'reply' must be a map with 'status', 'body' and 'contentType'");
        }
        int status = 200;
        if (map.get("status") != null) {
            if (!(map.get("status") instanceof Number n) || n.intValue() < 200 || n.intValue() > 299) {
                throw new IllegalStateException("'reply.status' must be a status from 200 to 299 — an error answer "
                        + "would tell the provider to deliver again");
            }
            status = n.intValue();
        }
        Object body = map.get("body");
        if (body != null && !(body instanceof String) && !(body instanceof Map<?, ?>) && !(body instanceof List<?>)) {
            body = String.valueOf(body);
        }
        String contentType = stringOrNull(map.get("contentType"));
        if (contentType == null) {
            contentType = body instanceof Map<?, ?> || body instanceof List<?> ? "application/json" : "text/plain";
        }
        return new WebhookReplySpec(status, contentType, body);
    }

    /** Parses the {@code script:} block when present; returns {@code null} when absent. */
    private static de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler.@Nullable ScriptSpec parseScriptSpec(
            @Nullable Object raw) {
        if (raw == null) return null;
        if (!(raw instanceof Map<?, ?> sm)) {
            throw new IllegalStateException("'script' must be a map with 'source', 'path' [, 'timeoutSeconds']");
        }
        Map<String, Object> map = new LinkedHashMap<>();
        for (Map.Entry<?, ?> e : sm.entrySet()) {
            map.put(String.valueOf(e.getKey()), e.getValue());
        }
        String sourceRaw = stringOrNull(map.get("source"));
        if (sourceRaw == null) {
            throw new IllegalStateException("'script.source' is required (document | workspace)");
        }
        de.mhus.vance.api.action.ScriptSource source;
        try {
            source = de.mhus.vance.api.action.ScriptSource.valueOf(
                    sourceRaw.trim().toUpperCase(java.util.Locale.ROOT));
        } catch (IllegalArgumentException e) {
            throw new IllegalStateException("unknown 'script.source' '" + sourceRaw + "' (expected: document)", e);
        }
        String path = stringOrNull(map.get("path"));
        if (path == null || path.isBlank()) {
            throw new IllegalStateException("'script.path' must be non-blank");
        }
        if (map.containsKey("dirName")) {
            throw new IllegalStateException("'script.dirName' is not supported — scripts are read from documents");
        }
        Integer timeoutSeconds = null;
        Object rawTimeout = map.get("timeoutSeconds");
        if (rawTimeout instanceof Number n) {
            timeoutSeconds = n.intValue();
        } else if (rawTimeout instanceof String s) {
            try {
                timeoutSeconds = Integer.parseInt(s.trim());
            } catch (NumberFormatException e) {
                throw new IllegalStateException("'script.timeoutSeconds' must be an integer, got '" + s + "'", e);
            }
        }
        if (timeoutSeconds != null && timeoutSeconds <= 0) {
            throw new IllegalStateException("'script.timeoutSeconds' must be > 0, got " + timeoutSeconds);
        }
        return new de.mhus.vance.shared.ursascheduler.ResolvedUrsaScheduler.ScriptSpec(source, path, timeoutSeconds);
    }

    @SuppressWarnings("unchecked")
    private static Set<String> parseMethods(@Nullable Object raw) {
        if (raw == null) return Set.of();
        if (!(raw instanceof List<?> list)) {
            throw new IllegalStateException("'methods' must be a list");
        }
        Set<String> out = new LinkedHashSet<>();
        for (Object item : list) {
            if (!(item instanceof String s) || s.isBlank()) {
                throw new IllegalStateException("'methods' contains a non-string or blank entry");
            }
            String norm = s.trim().toUpperCase(Locale.ROOT);
            if (!"GET".equals(norm) && !"POST".equals(norm)) {
                throw new IllegalStateException(
                        "'methods' contains unsupported entry '" + s + "' — expected GET or POST");
            }
            out.add(norm);
        }
        return out;
    }

    private static EventSource mapSource(LookupResult.Source source) {
        return switch (source) {
            case PROJECT -> EventSource.PROJECT;
            case VANCE -> EventSource.TENANT;
            case RESOURCE -> throw new IllegalStateException("resource layer is not allowed for events");
        };
    }

    private static @Nullable String stringOrNull(@Nullable Object raw) {
        return raw instanceof String s && !s.isBlank() ? s : null;
    }

    /**
     * Tri-state boolean: absent stays {@code null} so the caller can tell
     * "not stated" from "stated false" and apply its own default.
     */
    private static @Nullable Boolean booleanOrNull(@Nullable Object raw, String fieldName) {
        if (raw == null) return null;
        if (raw instanceof Boolean b) return b;
        throw new IllegalStateException("'" + fieldName + "' must be a boolean");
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
}
