package de.mhus.vance.benchmark.judge;

import java.util.Optional;
import org.jspecify.annotations.Nullable;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;

/**
 * Parses a stored document body and exposes kind-specific structural
 * checks. Per the per-kind specs under {@code specification/doc-kind-*.md}:
 *
 * <ul>
 *   <li>{@code graph} / {@code chart} — JSON or YAML only, no markdown.</li>
 *   <li>{@code mindmap} — md / JSON / YAML; structured form has
 *       {@code items[]} with {@code text + children}.</li>
 *   <li>{@code diagram} — canonical md with a {@code ```mermaid} fence;
 *       structured form has {@code source: string} (Mermaid DSL).</li>
 *   <li>{@code application} — YAML manifest with top-level {@code kind}
 *       and {@code app}.</li>
 * </ul>
 *
 * <p>The validator does <b>structure-only</b> checks (parseability +
 * required keys). Content correctness (e.g. "are the four diamond edges
 * actually present?") is the LLM judge's job. Splitting it this way
 * keeps the structural verdict deterministic and cheap.
 *
 * <p>Internals: Jackson 3 ({@code tools.jackson}) is on the brain
 * transitive classpath. {@code JsonMapper} handles JSON, {@code YAMLMapper}
 * handles YAML; both produce a {@code JsonNode} so the structural
 * predicates work against one common shape.
 */
public final class KindBodyValidator {

    private static final ObjectMapper JSON = JsonMapper.builder().build();
    private static final ObjectMapper YAML = new YAMLMapper();

    private KindBodyValidator() {}

    // ─── Parsing ────────────────────────────────────────────────────────

    /**
     * Tries to parse {@code body} as JSON first, then YAML. Returns the
     * resulting {@link JsonNode} on success, {@link Optional#empty()}
     * when neither format accepts the body.
     *
     * <p>If the YAML parse fails, a second attempt strips YAML
     * document-start ({@code ---} at the top) and document-end
     * ({@code ---} at the bottom) markers. Jackson's {@code readTree}
     * accepts a single document with a leading {@code ---} but trips
     * on the trailing close-marker some models emit when they treat
     * YAML as a frontmatter-style block ({@code ---<yaml>---}). This
     * round-trips to the spec-compliant content without making the
     * parser actually multi-doc-aware.
     */
    public static Optional<JsonNode> parseJsonOrYaml(String body) {
        if (body == null || body.isBlank()) return Optional.empty();
        try {
            return Optional.of(JSON.readTree(body));
        } catch (JacksonException ignored) {
            // fall through to YAML
        }
        try {
            return Optional.of(YAML.readTree(body));
        } catch (JacksonException ignored) {
            // fall through to frontmatter-style retry
        }
        String stripped = stripYamlDocumentMarkers(body);
        if (!stripped.equals(body)) {
            try {
                return Optional.of(YAML.readTree(stripped));
            } catch (JacksonException ignored) {
                // give up
            }
        }
        return Optional.empty();
    }

    /**
     * Removes a top {@code ---\n} document-start marker and any
     * matching {@code \n---} or {@code \n---\n} document-end / next-doc
     * marker, leaving the inner YAML body for a plain {@code readTree}
     * call. Returns the input unchanged when no such markers bookend
     * the content — keeps the no-op path cheap.
     */
    private static String stripYamlDocumentMarkers(String body) {
        String s = body.trim();
        boolean stripped = false;
        if (s.startsWith("---\n")) {
            s = s.substring(4);
            stripped = true;
        }
        // Trailing form: either "\n---" (close marker) or "\n---\n<more>"
        // (multi-doc start). For our purposes (the first doc's structure
        // is all we care about) we cut at the first inner "\n---".
        int closer = s.indexOf("\n---");
        if (closer >= 0) {
            s = s.substring(0, closer);
            stripped = true;
        }
        return stripped ? s : body;
    }

    /**
     * Diagnostic-only: parses the contents of a single
     * {@code ```<tag> ... ```} markdown fence wrapper. Returns the
     * parsed inner body, OR {@link Optional#empty()} if the body is
     * not fence-wrapped or the inner content does not itself parse.
     *
     * <p>Per the doc-kind specs for {@code graph} / {@code chart},
     * markdown wrappers are NOT valid on disk — Brain's Web-UI falls
     * back to the Raw editor and the kind-specific renderer never
     * fires. Tests use this method to DIAGNOSE the failure mode
     * (right content, wrong wrapper) without flipping the verdict to
     * pass — Tolerance here would falsely signal that the live system
     * is happy with what the model produced.
     */
    public static Optional<JsonNode> tryParseFencedBlock(String body) {
        if (body == null) return Optional.empty();
        // Match ```<tag>[optional info]\n<inner>\n```  — trim outside
        // so trailing newlines on the document don't break the anchor.
        java.util.regex.Pattern p = java.util.regex.Pattern.compile(
                "^```[a-zA-Z0-9_-]*\\b[^\\n]*\\n(.+?)\\n```\\s*$",
                java.util.regex.Pattern.DOTALL);
        java.util.regex.Matcher m = p.matcher(body.trim());
        if (!m.matches()) return Optional.empty();
        return parseJsonOrYaml(m.group(1));
    }

    // ─── Predicate helpers ──────────────────────────────────────────────

    /**
     * True if the node at the dotted path is a non-null array. Path
     * segments are dot-separated ({@code "graph.directed"}, {@code "$meta.kind"}).
     * Path resolution is forgiving — a missing intermediate segment
     * yields {@code false}, never an exception.
     */
    public static boolean hasArrayAt(@Nullable JsonNode root, String path) {
        JsonNode n = at(root, path);
        return n != null && n.isArray();
    }

    /** True if the node at {@code path} resolves to a non-blank string. */
    public static boolean hasStringAt(@Nullable JsonNode root, String path) {
        JsonNode n = at(root, path);
        return n != null && n.isString() && !n.asString("").isBlank();
    }

    /** True if the node at {@code path} resolves to ANY non-null value. */
    public static boolean hasAt(@Nullable JsonNode root, String path) {
        JsonNode n = at(root, path);
        return n != null && !n.isNull();
    }

    /**
     * Extracts a string value at {@code path}; returns {@code null} when
     * the path resolves to a non-string or is absent. Convenience for
     * pulling out the {@code kind} discriminator regardless of whether
     * it lives at the top-level or under {@code $meta}.
     */
    public static @Nullable String stringAt(@Nullable JsonNode root, String path) {
        JsonNode n = at(root, path);
        return n != null && n.isString() ? n.asString(null) : null;
    }

    /**
     * Resolves a dotted path. Returns {@code null} if any intermediate
     * step is missing or non-object. {@code $meta} is handled like any
     * other key — Jackson reads it verbatim.
     */
    private static @Nullable JsonNode at(@Nullable JsonNode root, String path) {
        if (root == null) return null;
        JsonNode cur = root;
        for (String seg : path.split("\\.")) {
            if (cur == null || !cur.isObject()) return null;
            cur = cur.get(seg);
            if (cur == null) return null;
        }
        return cur;
    }

    // ─── Kind discriminator ─────────────────────────────────────────────

    /**
     * Looks up the {@code kind} discriminator in either the canonical
     * top-level position (per the doc-kind specs) or the legacy
     * {@code $meta.kind} position (older bundled manuals showed this
     * shape — some models still emit it).
     */
    public static @Nullable String extractKind(@Nullable JsonNode root) {
        String topLevel = stringAt(root, "kind");
        if (topLevel != null && !topLevel.isBlank()) return topLevel;
        return stringAt(root, "$meta.kind");
    }
}
