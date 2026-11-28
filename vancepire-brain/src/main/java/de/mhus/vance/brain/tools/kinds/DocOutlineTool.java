package de.mhus.vance.brain.tools.kinds;

import de.mhus.vance.brain.tools.document.AgeDocumentGuard;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolInvocationContext;
import de.mhus.vance.toolpack.ToolLabels;
import de.mhus.vance.toolpack.core.ContentHashes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

/**
 * The heading structure of a markdown document with line numbers — the cheap way to find the part of a
 * long document worth reading. Counterpart to {@code doc_read}: outline first, then
 * {@code doc_read_lines} on the one section that matters, instead of pulling the whole body.
 *
 * <p>Headings inside fenced code blocks and in a leading front-matter block are not headings and are
 * skipped. Line numbers are 1-based and address the same lines as {@code doc_read_lines}.
 */
@Component
@RequiredArgsConstructor
public class DocOutlineTool implements Tool {

    private static final int MAX_HEADINGS = 300;

    private static final Pattern HEADING = Pattern.compile("^ {0,3}(#{1,6})[ \\t]+(.+?)(?:[ \\t]+#+)?[ \\t]*$");
    private static final Pattern FENCE = Pattern.compile("^ {0,3}(```|~~~)");

    private static final Map<String, Object> SCHEMA = Map.of(
            "type",
            "object",
            "properties",
            new LinkedHashMap<>(KindToolSupport.documentSelectorProperties()),
            "required",
            List.of());

    private final KindToolSupport support;

    /** One heading: {@code line} is 1-based, {@code level} 1..6. */
    public record Heading(int line, int level, String title) {}

    @Override
    public String name() {
        return "doc_outline";
    }

    @Override
    public String description() {
        return "Heading outline of a markdown document: level, title and line number per heading, plus "
                + "totalLines and contentHash. Use it before doc_read on a long document, then read just "
                + "the section you need with doc_read_lines(startLine, maxLines). Headings in code "
                + "fences and front matter are ignored. Capped at " + MAX_HEADINGS + " headings.";
    }

    @Override
    public boolean primary() {
        return true;
    }

    @Override
    public boolean contributesPrak() {
        // Structure of a document — no durable insight.
        return false;
    }

    @Override
    public Set<String> labels() {
        return Set.of(ToolLabels.WORKER, "text-search", "read-only", "document");
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        DocumentDocument doc = support.requireInline(support.loadDocument(params, ctx));
        AgeDocumentGuard.requireReadable(doc);
        String body = support.readBody(doc, ctx);
        List<Heading> headings = parse(body);
        boolean truncated = headings.size() > MAX_HEADINGS;
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Heading h : headings.subList(0, Math.min(headings.size(), MAX_HEADINGS))) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("line", h.line());
            row.put("level", h.level());
            row.put("title", h.title());
            rows.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("path", doc.getPath());
        out.put("totalLines", body.split("\\R", -1).length);
        out.put("contentHash", ContentHashes.sha256Hex(body));
        out.put("count", headings.size());
        out.put("truncated", truncated);
        out.put("headings", rows);
        return out;
    }

    /** Pure parser, separate from the tool so it can be tested without a document store. */
    static List<Heading> parse(String body) {
        String[] lines = body.split("\\R", -1);
        List<Heading> out = new ArrayList<>();
        int i = 0;
        if (lines.length > 0 && lines[0].trim().equals("---")) {
            // Front matter runs to the next '---'; an unclosed one is not front matter.
            for (int j = 1; j < lines.length; j++) {
                if (lines[j].trim().equals("---")) {
                    i = j + 1;
                    break;
                }
            }
        }
        String openFence = null;
        for (; i < lines.length; i++) {
            Matcher fence = FENCE.matcher(lines[i]);
            if (fence.find()) {
                String marker = fence.group(1);
                if (openFence == null) {
                    openFence = marker;
                } else if (openFence.equals(marker)) {
                    openFence = null;
                }
                continue;
            }
            if (openFence != null) continue;
            Matcher m = HEADING.matcher(lines[i]);
            if (m.matches()) {
                out.add(new Heading(i + 1, m.group(1).length(), m.group(2)));
            }
        }
        return out;
    }
}
