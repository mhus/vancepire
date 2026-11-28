package de.mhus.vance.aitest;

import static org.assertj.core.api.Assertions.assertThat;

import de.mhus.vance.brain.VanceBrainApplication;
import de.mhus.vance.brain.servertool.ServerToolService;
import de.mhus.vance.toolpack.Tool;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * The hard gate of the tool-surface audit ({@code planning/archive/tool-surface-audit.md}, technique A) —
 * the objective, always-true subset that currently has ZERO violations, so it ships green and only
 * fails on a regression. Deterministic, no LLM, {@code @Tag("it")} → runs in {@code scripts/qa.sh}.
 *
 * <p>Gated rules (the threshold/judgment parts — overlap ranking, param-description coverage — stay
 * in the always-green report {@code ToolSurfaceAuditE2ETest}, NOT here):
 * <ol>
 *   <li>every server tool has a non-blank description;</li>
 *   <li>no two tools share a byte-identical (normalised) description — a copy-paste smell that makes
 *       them indistinguishable to the model;</li>
 *   <li>every {@code required} param is actually declared in {@code properties} (well-formed schema).</li>
 * </ol>
 *
 * <p>If this test starts failing, a new/edited tool violated one of the three — fix the tool, don't
 * relax the gate.
 */
@SpringBootTest(
        classes = VanceBrainApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.DEFINED_PORT)
@ActiveProfiles("aitest")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@Tag("it")
class ToolSurfaceLintITTest {

    private static final String TENANT = "acme";
    private static final String PROJECT = "_tenant";

    @Autowired private ServerToolService serverToolService;

    @DynamicPropertySource
    static void mongoProperties(DynamicPropertyRegistry registry) {
        AbstractAiTest.wipeAiTestArtifacts();
        MongoFixture.start();
        registry.add("spring.mongodb.uri", MongoFixture::uri);
        registry.add("spring.mongodb.database", () -> MongoFixture.DATABASE);
    }

    @Test
    void everyServerTool_hasANonBlankDescription() {
        List<String> offenders = new ArrayList<>();
        for (Tool t : serverToolService.listAll(TENANT, PROJECT)) {
            if (t.description() == null || t.description().isBlank()) {
                offenders.add(t.name());
            }
        }
        assertThat(offenders)
                .as("server tools with a blank description (the model has nothing to select on)")
                .isEmpty();
    }

    @Test
    void noTwoServerTools_shareAnIdenticalDescription() {
        Map<String, List<String>> byDesc = new HashMap<>();
        for (Tool t : serverToolService.listAll(TENANT, PROJECT)) {
            String d = t.description();
            if (d == null || d.isBlank()) continue;
            byDesc.computeIfAbsent(d.trim().toLowerCase().replaceAll("\\s+", " "),
                    k -> new ArrayList<>()).add(t.name());
        }
        Map<String, List<String>> dupes = new TreeMap<>();
        byDesc.forEach((d, names) -> {
            if (names.size() > 1) dupes.put(d.substring(0, Math.min(60, d.length())), names);
        });
        assertThat(dupes)
                .as("tool groups sharing a byte-identical description — indistinguishable to the model")
                .isEmpty();
    }

    @Test
    void everyRequiredParam_isDeclaredInProperties() {
        List<String> offenders = new ArrayList<>();
        for (Tool t : serverToolService.listAll(TENANT, PROJECT)) {
            Map<String, Object> schema = safeSchema(t);
            Map<String, Object> props = asMap(schema.get("properties"));
            for (String req : asStringList(schema.get("required"))) {
                if (!props.containsKey(req)) {
                    offenders.add(t.name() + "#" + req);
                }
            }
        }
        assertThat(offenders)
                .as("required params not declared in the tool's own properties (malformed schema)")
                .isEmpty();
    }

    @Test
    void everyServerToolParam_hasADescription() {
        // Promoted from the report to a gate once tool-surface-audit reported 0 violations
        // (see planning/archive/tool-surface-followups.md FIX-3). A param the model sees on
        // tool_description with no description is guidance it can't act on.
        List<String> offenders = new ArrayList<>();
        for (Tool t : serverToolService.listAll(TENANT, PROJECT)) {
            Map<String, Object> props = asMap(safeSchema(t).get("properties"));
            for (Map.Entry<String, Object> e : props.entrySet()) {
                Object desc = asMap(e.getValue()).get("description");
                if (desc == null || desc.toString().isBlank()) {
                    offenders.add(t.name() + "#" + e.getKey());
                }
            }
        }
        assertThat(offenders)
                .as("server-tool params without a description")
                .isEmpty();
    }

    private static Map<String, Object> safeSchema(Tool t) {
        try {
            Map<String, Object> s = t.paramsSchema();
            return s == null ? Map.of() : s;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object o) {
        return o instanceof Map<?, ?> m ? (Map<String, Object>) m : Map.of();
    }

    @SuppressWarnings("unchecked")
    private static List<String> asStringList(Object o) {
        if (o instanceof List<?> l) {
            List<String> out = new ArrayList<>();
            for (Object e : l) if (e != null) out.add(e.toString());
            return out;
        }
        return List.of();
    }
}
