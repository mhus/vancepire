package de.mhus.vance.modellab;

import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A prompt the size and shape of a real Arthur turn, assembled from real Vance
 * artefacts, with every component individually switchable.
 *
 * <p>The knobs exist for ablation: measure the full scenario, then drop one
 * component at a time and attribute the difference. Each component mirrors
 * something the brain actually sends:
 *
 * <ul>
 *   <li>{@code systemPrompt} — the bundled engine prompt (arthur-prompt.md)</li>
 *   <li>{@code tools} — schemas from the ToolSurfaceDumpE2ETest dump</li>
 *   <li>{@code textTurns} — plain user/assistant chat history</li>
 *   <li>{@code toolRounds} — assistant tool_calls paired with role=tool results</li>
 *   <li>{@code docChars} — document payload carried inside each tool result</li>
 * </ul>
 */
public record Scenario(
        boolean systemPrompt,
        int tools,
        int textTurns,
        int toolRounds,
        int docChars) {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Roughly the median real turn measured in the benchmark runs (~108K chars). */
    public static Scenario full() {
        return new Scenario(true, 286, 6, 12, 4000);
    }

    /**
     * Varies one knob of {@link #full()} for a scaling sweep. The other
     * four are set by the canonical constructor at the call site — a
     * wither per field would only add four unused methods.
     */
    public Scenario withToolRounds(int v) {
        return new Scenario(systemPrompt, tools, textTurns, v, docChars);
    }

    /** Everything the probe needs, plus the character accounting for tok/char. */
    public record Built(
            List<Map<String, Object>> messages,
            List<Map<String, Object>> toolSchemas,
            int messageChars,
            int toolChars) {

        public int totalChars() {
            return messageChars + toolChars;
        }
    }

    public Built build() throws IOException {
        List<Map<String, Object>> messages = new ArrayList<>();
        if (systemPrompt) {
            messages.add(msg("system", Files.readString(RepoPaths.enginePrompt("arthur-prompt.md"))));
        }

        String doc = documentBody(docChars);
        for (int i = 0; i < textTurns; i++) {
            messages.add(msg("user", "Turn " + i + ": review the current project state and "
                    + "tell me what changed since the last checkpoint. Be concrete."));
            messages.add(msg("assistant", "Checkpoint " + i + " reviewed. Three documents "
                    + "changed, one workflow is still waiting on input, nothing failed."));
        }

        for (int i = 0; i < toolRounds; i++) {
            Map<String, Object> call = new LinkedHashMap<>();
            call.put("function", Map.of("name", "doc_read",
                    "arguments", Map.of("path", "notes/entry-" + i + ".md")));
            Map<String, Object> assistant = new LinkedHashMap<>();
            assistant.put("role", "assistant");
            assistant.put("content", "");
            assistant.put("tool_calls", List.of(call));
            messages.add(assistant);

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("ok", true);
            result.put("path", "notes/entry-" + i + ".md");
            result.put("content", doc);
            Map<String, Object> toolMsg = new LinkedHashMap<>();
            toolMsg.put("role", "tool");
            toolMsg.put("tool_name", "doc_read");
            toolMsg.put("content", MAPPER.writeValueAsString(result));
            messages.add(toolMsg);
        }

        messages.add(msg("user", "Now summarise the state in three sentences."));

        List<Map<String, Object>> schemas = toolSchemas(tools);
        return new Built(messages, schemas, messageChars(messages),
                MAPPER.writeValueAsString(schemas).length());
    }

    private static Map<String, Object> msg(String role, String content) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("role", role);
        m.put("content", content);
        return m;
    }

    private static int messageChars(List<Map<String, Object>> messages) {
        int n = 0;
        for (Map<String, Object> m : messages) {
            Object c = m.get("content");
            if (c instanceof String s) {
                n += s.length();
            }
            Object calls = m.get("tool_calls");
            if (calls != null) {
                n += MAPPER.writeValueAsString(calls).length();
            }
        }
        return n;
    }

    /** Real repo prose, so the payload tokenises like real Vance content. */
    private static String documentBody(int chars) throws IOException {
        if (chars <= 0) {
            return "";
        }
        String src = Files.readString(RepoPaths.workbenchRoot().resolve("CLAUDE.md"));
        StringBuilder sb = new StringBuilder();
        while (sb.length() < chars) {
            sb.append(src);
        }
        return sb.substring(0, chars);
    }

    /**
     * Tool schemas rebuilt from the dump (real names, descriptions,
     * parameters). Public because a manifest of the real surface is
     * useful on its own — {@code InstructionDilutionLabTest} varies the
     * count while holding the prompt fixed.
     */
    public static List<Map<String, Object>> toolSchemas(int count) throws IOException {
        if (count <= 0) {
            return List.of();
        }
        JsonNode rows = MAPPER.readTree(Files.readString(RepoPaths.toolSurfaceDump()));
        List<Map<String, Object>> out = new ArrayList<>();
        for (JsonNode row : rows) {
            if (out.size() >= count) {
                break;
            }
            Map<String, Object> props = new LinkedHashMap<>();
            JsonNode params = row.get("params");
            if (params != null) {
                for (JsonNode p : params) {
                    props.put(p.asString(), Map.of("type", "string"));
                }
            }
            List<String> required = new ArrayList<>();
            JsonNode req = row.get("required");
            if (req != null) {
                for (JsonNode r : req) {
                    required.add(r.asString());
                }
            }
            JsonNode desc = row.get("description");
            out.add(Map.of("type", "function", "function", Map.of(
                    "name", row.get("name").asString(),
                    "description", desc == null ? "" : desc.asString(),
                    "parameters", Map.of("type", "object", "properties", props,
                            "required", required))));
        }
        return out;
    }
}
