package de.mhus.vance.brain.tools.kinds;

import de.mhus.vance.brain.tools.document.AgeDocumentGuard;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.toolpack.Tool;
import de.mhus.vance.toolpack.ToolException;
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
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * Inserts text into the section under a markdown heading, addressed by the heading itself instead of a
 * line number — one call where {@code doc_outline} + {@code doc_replace_lines} needed two and a number that
 * can go stale. A heading that is not unique is refused with the line numbers of all matches, so the
 * insertion never lands in the wrong section by guesswork.
 *
 * <p>The section of a heading runs to the next heading of the same or a higher level (or the end of the
 * document). {@code position=end} (default) inserts below the last non-blank line of the section, so
 * blank lines before the next heading stay where they are; {@code position=start} inserts directly below
 * the heading line. The content is inserted as lines of its own — blank lines around it are the caller's.
 */
@Component
@RequiredArgsConstructor
public class DocInsertAfterHeadingTool implements Tool {

    private static final Pattern LINE_TERMINATOR = Pattern.compile("\\R");

    private static final Map<String, Object> SCHEMA = Map.of(
            "type", "object",
            "properties", buildProps(),
            "required", List.of("heading", "content"));

    private static Map<String, Object> buildProps() {
        Map<String, Object> p = new LinkedHashMap<>(KindToolSupport.documentSelectorProperties());
        p.put(
                "heading",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Exact title of the heading, without the leading #s. Must match exactly one heading "
                                + "(use `level` to tell equal titles apart)."));
        p.put("level", Map.of("type", "integer", "description", "Heading level 1..6; only needed to disambiguate."));
        p.put(
                "position",
                Map.of(
                        "type",
                        "string",
                        "enum",
                        List.of("end", "start"),
                        "description",
                        "`end` (default): below the last non-blank line of the section. `start`: directly "
                                + "below the heading line."));
        p.put("content", Map.of("type", "string", "description", "The text to insert, as lines of its own."));
        p.put("expectedContentHash", KindToolSupport.expectedContentHashProperty());
        return p;
    }

    private final KindToolSupport support;

    @Override
    public String name() {
        return "doc_insert_after_heading";
    }

    @Override
    public String description() {
        return "Insert text into the section under a markdown heading, found by its title — no line "
                + "numbers needed. position=end (default) adds to the end of the section, position=start "
                + "right below the heading. Refuses a title that matches several headings and lists their "
                + "lines. Pass contentHash from your last read as expectedContentHash to refuse the "
                + "insert when the document changed since.";
    }

    @Override
    public boolean primary() {
        return true;
    }

    @Override
    public Set<String> labels() {
        return Set.of(ToolLabels.WORKER, "text-edit", "write", "document");
    }

    @Override
    public Set<String> prakLabels() {
        return Set.of("knowledge", "documents");
    }

    @Override
    public Map<String, Object> paramsSchema() {
        return SCHEMA;
    }

    @Override
    public Map<String, Object> invoke(Map<String, Object> params, ToolInvocationContext ctx) {
        DocumentDocument doc = support.requireInline(support.loadDocument(params, ctx));
        AgeDocumentGuard.requireWritable(doc);
        String heading = KindToolSupport.paramString(params, "heading");
        String content = KindToolSupport.paramRawString(params, "content");
        if (heading == null) throw new ToolException("Missing required parameter 'heading'");
        if (content == null || content.isEmpty()) throw new ToolException("content must be non-empty");
        String position = KindToolSupport.paramString(params, "position");
        if (position != null && !position.equals("end") && !position.equals("start")) {
            throw new ToolException("position must be 'end' or 'start'");
        }
        String existing = support.readBody(doc, ctx);
        KindToolSupport.enforceContentHashMatch(params, doc, existing);
        String updated = insert(
                existing, heading, KindToolSupport.paramInt(params, "level"), !"start".equals(position), content);
        Map<String, Object> validation = support.writeBody(doc, updated, ctx);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("documentId", doc.getId());
        result.put("path", doc.getPath());
        result.put("insertedLength", content.length());
        result.put("newLength", updated.length());
        result.put("contentHash", ContentHashes.sha256Hex(updated));
        if (validation != null) result.put("validation", validation);
        return result;
    }

    /** Pure core, separate from the tool so it can be tested without a document store. */
    static String insert(String body, String heading, @Nullable Integer level, boolean atEnd, String content) {
        List<DocOutlineTool.Heading> all = DocOutlineTool.parse(body);
        List<DocOutlineTool.Heading> matches = all.stream()
                .filter(h -> h.title().equals(heading.trim()))
                .filter(h -> level == null || h.level() == level)
                .toList();
        if (matches.isEmpty()) {
            throw new ToolException("No heading '" + heading.trim() + "' in the document — doc_outline lists them");
        }
        if (matches.size() > 1) {
            List<String> where = new ArrayList<>();
            for (DocOutlineTool.Heading h : matches) where.add("line " + h.line() + " (level " + h.level() + ")");
            throw new ToolException("Heading '" + heading.trim() + "' is not unique: " + String.join(", ", where)
                    + " — pass `level`" + " or use doc_replace_lines with the line number");
        }
        DocOutlineTool.Heading target = matches.get(0);
        // Lines and their terminators, split with the same \R that numbers the lines for doc_read_lines and
        // doc_outline — so target.line() is the index here — and kept apart so untouched lines keep their
        // own terminator (CRLF stays CRLF).
        List<String> texts = new ArrayList<>();
        List<String> seps = new ArrayList<>();
        Matcher m = LINE_TERMINATOR.matcher(body);
        int from = 0;
        while (m.find()) {
            texts.add(body.substring(from, m.start()));
            seps.add(m.group());
            from = m.end();
        }
        texts.add(body.substring(from));
        seps.add("");

        int headingIndex = target.line() - 1;
        int insertAt = headingIndex + 1;
        if (atEnd) {
            int sectionEnd = texts.size();
            for (DocOutlineTool.Heading h : all) {
                if (h.line() > target.line() && h.level() <= target.level()) {
                    sectionEnd = h.line() - 1;
                    break;
                }
            }
            insertAt = sectionEnd;
            while (insertAt > headingIndex + 1 && texts.get(insertAt - 1).isBlank()) insertAt--;
        }
        String block = content.endsWith("\n") ? content.substring(0, content.length() - 1) : content;
        String[] added = block.split("\n", -1);
        // The new lines take the terminator of the line above, so the document keeps one style.
        String above = seps.get(insertAt - 1);
        String sep = above.isEmpty() ? "\n" : above;
        if (insertAt == texts.size()) {
            // Appending behind a last line that has no terminator yet: it needs one now, the new last line none.
            seps.set(insertAt - 1, sep);
        }
        for (int i = 0; i < added.length; i++) {
            texts.add(insertAt + i, added[i]);
            boolean last = insertAt + added.length == texts.size() && i == added.length - 1;
            seps.add(insertAt + i, last ? "" : sep);
        }
        StringBuilder out = new StringBuilder(body.length() + content.length() + 2);
        for (int i = 0; i < texts.size(); i++) out.append(texts.get(i)).append(seps.get(i));
        return out.toString();
    }
}
