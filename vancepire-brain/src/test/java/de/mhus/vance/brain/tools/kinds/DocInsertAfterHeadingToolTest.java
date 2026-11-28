package de.mhus.vance.brain.tools.kinds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import de.mhus.vance.toolpack.ToolException;
import org.junit.jupiter.api.Test;

class DocInsertAfterHeadingToolTest {

    private static final String BODY = "# Doc\n\n## A\n\nline a1\nline a2\n\n## B\n\nline b1\n";

    @Test
    void end_insertsBelowTheLastNonBlankLineOfTheSection() {
        String out = DocInsertAfterHeadingTool.insert(BODY, "A", null, true, "new");

        assertThat(out).isEqualTo("# Doc\n\n## A\n\nline a1\nline a2\nnew\n\n## B\n\nline b1\n");
    }

    @Test
    void start_insertsDirectlyBelowTheHeadingLine() {
        String out = DocInsertAfterHeadingTool.insert(BODY, "A", null, false, "new");

        assertThat(out).isEqualTo("# Doc\n\n## A\nnew\n\nline a1\nline a2\n\n## B\n\nline b1\n");
    }

    @Test
    void end_ofTheLastSection_runsToTheEndOfTheDocument() {
        String out = DocInsertAfterHeadingTool.insert(BODY, "B", null, true, "tail");

        assertThat(out).isEqualTo("# Doc\n\n## A\n\nline a1\nline a2\n\n## B\n\nline b1\ntail\n");
    }

    @Test
    void end_ofAHigherLevelHeading_includesItsSubsections() {
        String body = "# Top\n\ntext\n\n## Sub\n\nsub text\n\n# Next\n";

        String out = DocInsertAfterHeadingTool.insert(body, "Top", null, true, "added");

        assertThat(out).isEqualTo("# Top\n\ntext\n\n## Sub\n\nsub text\nadded\n\n# Next\n");
    }

    @Test
    void contentWithTrailingNewline_doesNotAddABlankLine() {
        String out = DocInsertAfterHeadingTool.insert(BODY, "A", null, true, "new\n");

        assertThat(out).contains("line a2\nnew\n\n## B");
    }

    @Test
    void emptySection_endInsertsRightBelowTheHeading() {
        String out = DocInsertAfterHeadingTool.insert("## A\n\n## B\n", "A", null, true, "x");

        assertThat(out).isEqualTo("## A\nx\n\n## B\n");
    }

    @Test
    void unknownHeading_isRefused() {
        assertThatThrownBy(() -> DocInsertAfterHeadingTool.insert(BODY, "Nope", null, true, "x"))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("No heading 'Nope'");
    }

    @Test
    void ambiguousHeading_isRefusedWithTheLines_andLevelDisambiguates() {
        String body = "# Notes\n\n## Notes\n\ntext\n";

        assertThatThrownBy(() -> DocInsertAfterHeadingTool.insert(body, "Notes", null, true, "x"))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("line 1")
                .hasMessageContaining("line 3");
        assertThat(DocInsertAfterHeadingTool.insert(body, "Notes", 2, true, "x"))
                .endsWith("text\nx\n");
    }

    @Test
    void untouchedLinesKeepTheirCarriageReturns() {
        String out = DocInsertAfterHeadingTool.insert("## A\r\ntext\r\n", "A", null, true, "x");

        assertThat(out).startsWith("## A\r\ntext\r\n");
    }

    @Test
    void unicodeLineSeparatorAboveTheHeading_doesNotMoveTheInsertion() {
        String body = "intro\u2028more\n## A\ntext\n## B\n";

        String out = DocInsertAfterHeadingTool.insert(body, "A", null, true, "x");

        assertThat(out).isEqualTo("intro\u2028more\n## A\ntext\nx\n## B\n");
    }

    @Test
    void crlfDocument_getsCrlfOnTheInsertedLines() {
        String out = DocInsertAfterHeadingTool.insert("## A\r\ntext\r\n", "A", null, true, "x\ny");

        assertThat(out).isEqualTo("## A\r\ntext\r\nx\r\ny\r\n");
    }

    @Test
    void documentWithoutTrailingNewline_appendsWithoutOne() {
        String out = DocInsertAfterHeadingTool.insert("## A\ntext", "A", null, true, "x");

        assertThat(out).isEqualTo("## A\ntext\nx");
    }

    @Test
    void headingWithAHashInItsTitle_isFound() {
        String out = DocInsertAfterHeadingTool.insert("# C#\ntext\n", "C#", null, true, "x");

        assertThat(out).isEqualTo("# C#\ntext\nx\n");
    }
}
