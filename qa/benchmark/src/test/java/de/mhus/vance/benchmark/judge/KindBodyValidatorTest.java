package de.mhus.vance.benchmark.judge;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Optional;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Pure unit tests for {@link KindBodyValidator} — exercises every YAML/JSON
 * shape we have seen worker models produce. Each test names the exact
 * body the model emitted (verbatim from a real benchmark trace) so a
 * regression renames itself to the model output it broke on.
 *
 * <p>These tests run in seconds, no LLM, no docker. They are the
 * counterweight to the integration-heavy {@code *Benchmark} classes —
 * they catch validator drift before we burn an end-to-end run.
 */
class KindBodyValidatorTest {

    @Test
    void parsesGraphYamlWithLeadingDocumentStart() {
        // Verbatim from a deepseek-v3.2 run on 2026-06-04T22:11 that
        // FAILED our structural check with "body does not parse as JSON
        // or YAML". The body is a single YAML document — Jackson's
        // YAMLMapper must accept it.
        String body = """
                ---
                kind: graph
                directed: true
                nodes:
                  - id: A
                    label: Knoten A
                  - id: B
                    label: Knoten B
                  - id: C
                    label: Knoten C
                  - id: D
                    label: Knoten D
                edges:
                  - source: A
                    target: B
                    label: A->B
                  - source: A
                    target: C
                  - source: B
                    target: D
                  - source: C
                    target: D
                """;
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        assertThat(parsed)
                .as("YAML with `---` document-start must parse — Jackson supports it")
                .isPresent();
        JsonNode n = parsed.get();
        assertThat(KindBodyValidator.hasArrayAt(n, "nodes"))
                .as("nodes[] must be recognised at the top level")
                .isTrue();
        assertThat(KindBodyValidator.hasArrayAt(n, "edges"))
                .as("edges[] must be recognised at the top level")
                .isTrue();
        assertThat(KindBodyValidator.extractKind(n))
                .as("kind discriminator at top level")
                .isEqualTo("graph");
    }

    @Test
    void parsesChartJsonWithMetaBlock() {
        String body = """
                {
                  "$meta": { "kind": "chart" },
                  "chart": { "chartType": "bar", "title": "Sales" },
                  "series": [
                    { "name": "Sales", "data": [
                      { "x": "Jan", "y": 10 },
                      { "x": "Feb", "y": 25 }
                    ] }
                  ]
                }
                """;
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        assertThat(parsed).isPresent();
        JsonNode n = parsed.get();
        assertThat(KindBodyValidator.hasStringAt(n, "chart.chartType")).isTrue();
        assertThat(KindBodyValidator.hasArrayAt(n, "series")).isTrue();
        // extractKind handles both top-level and $meta.kind
        assertThat(KindBodyValidator.extractKind(n)).isEqualTo("chart");
    }

    @Test
    void rejectsMarkdownFencedYaml() {
        // The chart-test failure mode: model wraps YAML in a markdown
        // ```chart fence. NOT valid JSON OR YAML — must return empty.
        String body = """
                ```chart
                $meta:
                  kind: chart
                chart:
                  chartType: bar
                ```
                """;
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        assertThat(parsed)
                .as("a markdown ```chart fence is neither JSON nor YAML")
                .isEmpty();
    }

    @Test
    void parsesYamlInlineFlowStyle() {
        // Mixed YAML — `{ x: Jan, y: 10 }` inline flow style. Jackson
        // accepts this; just guards against a future YAML-strictness
        // regression.
        String body = """
                chart: { chartType: bar }
                series:
                  - name: Sales
                    data: [ { x: Jan, y: 10 } ]
                """;
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        assertThat(parsed).isPresent();
        assertThat(KindBodyValidator.hasStringAt(parsed.get(), "chart.chartType")).isTrue();
    }

    @Test
    void extractKindHonoursDollarMetaFallback() {
        // Brain accepts both top-level kind and nested $meta.kind for
        // structured documents — extractKind must mirror that.
        String topLevel = "{ \"kind\": \"graph\" }";
        String metaForm = "{ \"$meta\": { \"kind\": \"graph\" } }";
        Optional<JsonNode> a = KindBodyValidator.parseJsonOrYaml(topLevel);
        Optional<JsonNode> b = KindBodyValidator.parseJsonOrYaml(metaForm);
        assertThat(a).isPresent();
        assertThat(b).isPresent();
        assertThat(KindBodyValidator.extractKind(a.get())).isEqualTo("graph");
        assertThat(KindBodyValidator.extractKind(b.get())).isEqualTo("graph");
    }

    @Test
    void tryParseFencedBlockUnwrapsValidContent() {
        // The verbatim fence-wrapped body deepseek emitted on a
        // 2026-06-04T20:17 run. The wrapper is spec-illegal for stored
        // graph docs, but the inner content is valid YAML — the
        // diagnostic must surface it so the test reason can name the
        // exact failure mode (right content, wrong wrapper).
        String body = """
                ```graph
                $meta:
                  kind: graph
                graph:
                  directed: true
                nodes:
                  - id: A
                  - id: B
                edges:
                  - source: A
                    target: B
                ```
                """;
        Optional<JsonNode> inFence = KindBodyValidator.tryParseFencedBlock(body);
        assertThat(inFence)
                .as("fenced YAML should be diagnosable")
                .isPresent();
        assertThat(KindBodyValidator.hasArrayAt(inFence.get(), "nodes")).isTrue();
        assertThat(KindBodyValidator.hasArrayAt(inFence.get(), "edges")).isTrue();
    }

    @Test
    void parsesYamlWithLeadingAndTrailingDocumentMarkers() {
        // Verbatim from a 2026-06-04T20:31 deepseek run. Single-document
        // YAML wrapped in --- ... --- markers (frontmatter-style with
        // empty body, or just the YAML document-start + document-end).
        // Jackson's YAMLMapper.readTree on this content used to FAIL the
        // structural check — this test pins the behaviour we want.
        String body = """
                ---
                kind: graph
                directed: true
                nodes:
                  - id: A
                    label: Node A
                  - id: B
                    label: Node B
                edges:
                  - source: A
                    target: B
                ---
                """;
        Optional<JsonNode> parsed = KindBodyValidator.parseJsonOrYaml(body);
        assertThat(parsed)
                .as("YAML wrapped in --- ... --- markers must parse — Jackson's "
                        + "default readTree may need a frontmatter-strip step")
                .isPresent();
        JsonNode n = parsed.get();
        assertThat(KindBodyValidator.hasArrayAt(n, "nodes")).isTrue();
        assertThat(KindBodyValidator.hasArrayAt(n, "edges")).isTrue();
        assertThat(KindBodyValidator.extractKind(n)).isEqualTo("graph");
    }

    @Test
    void tryParseFencedBlockReturnsEmptyForNonFencedContent() {
        // Raw YAML — NOT fence-wrapped; diagnostic must return empty
        // so the structural check falls back to the generic miss reason.
        String raw = """
                ---
                kind: graph
                nodes: []
                edges: []
                """;
        assertThat(KindBodyValidator.tryParseFencedBlock(raw)).isEmpty();
    }

    @Test
    void hasArrayAtReturnsFalseForMissingPath() {
        String body = "{ \"foo\": 1 }";
        JsonNode n = KindBodyValidator.parseJsonOrYaml(body).orElseThrow();
        assertThat(KindBodyValidator.hasArrayAt(n, "nodes")).isFalse();
        assertThat(KindBodyValidator.hasArrayAt(n, "edges")).isFalse();
        assertThat(KindBodyValidator.hasArrayAt(n, "a.b.c")).isFalse();
    }
}
