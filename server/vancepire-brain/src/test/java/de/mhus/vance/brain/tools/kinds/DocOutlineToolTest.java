package de.mhus.vance.brain.tools.kinds;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.Test;

class DocOutlineToolTest {

    @Test
    void parse_returnsHeadingsWithLevelAndOneBasedLine() {
        String body = "# Title\n\ntext\n## Section A\nmore\n### Deep\n";

        List<DocOutlineTool.Heading> headings = DocOutlineTool.parse(body);

        assertThat(headings)
                .containsExactly(
                        new DocOutlineTool.Heading(1, 1, "Title"),
                        new DocOutlineTool.Heading(4, 2, "Section A"),
                        new DocOutlineTool.Heading(6, 3, "Deep"));
    }

    @Test
    void parse_ignoresHeadingsInsideCodeFences() {
        String body = "# Real\n```\n# not a heading\n```\n~~~\n## nor this\n~~~\n## Also real\n";

        assertThat(DocOutlineTool.parse(body))
                .extracting(DocOutlineTool.Heading::title)
                .containsExactly("Real", "Also real");
    }

    @Test
    void parse_skipsFrontMatter_keepingLineNumbersOfTheWholeBody() {
        String body = "---\n# comment in yaml\ntitle: x\n---\n# Heading\n";

        assertThat(DocOutlineTool.parse(body)).containsExactly(new DocOutlineTool.Heading(5, 1, "Heading"));
    }

    @Test
    void parse_unclosedFrontMatterIsNotFrontMatter() {
        String body = "---\n# Heading\n";

        assertThat(DocOutlineTool.parse(body)).containsExactly(new DocOutlineTool.Heading(2, 1, "Heading"));
    }

    @Test
    void parse_stripsClosingHashesAndRequiresSpaceAfterMarker() {
        String body = "## Closed ##\n#nospace\n####### seven\n";

        assertThat(DocOutlineTool.parse(body)).containsExactly(new DocOutlineTool.Heading(1, 2, "Closed"));
    }

    @Test
    void parse_documentWithoutHeadings_isEmpty() {
        assertThat(DocOutlineTool.parse("just text\nand more\n")).isEmpty();
    }

    @Test
    void parse_keepsAHashThatIsPartOfTheTitle() {
        assertThat(DocOutlineTool.parse("# C#\n## F# ##\n"))
                .extracting(DocOutlineTool.Heading::title)
                .containsExactly("C#", "F#");
    }

    @Test
    void parse_numbersLinesWithTheSameSeparatorsAsDocReadLines() {
        String body = "intro\u2028more\n# H\n";

        assertThat(DocOutlineTool.parse(body)).containsExactly(new DocOutlineTool.Heading(3, 1, "H"));
    }
}
