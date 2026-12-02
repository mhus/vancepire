package de.mhus.vance.brain.tools.kinds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import de.mhus.vance.brain.tools.eddie.EddieContext;
import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.project.ProjectDocument;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DocListInFolderToolTest {

    private static final ToolInvocationContext CTX =
            new ToolInvocationContext("acme", "proj-a", "sess", "proc", "user", null);

    private DocumentService documentService;
    private DocListInFolderTool tool;

    @BeforeEach
    void setUp() {
        KindToolSupport support = mock(KindToolSupport.class);
        documentService = mock(DocumentService.class);
        when(support.documentService()).thenReturn(documentService);
        EddieContext eddie = mock(EddieContext.class);
        when(support.eddieContext()).thenReturn(eddie);
        ProjectDocument project = mock(ProjectDocument.class);
        when(project.getName()).thenReturn("proj-a");
        when(eddie.resolveProject(any(), any(), anyBoolean())).thenReturn(project);
        tool = new DocListInFolderTool(support);
    }

    private DocumentDocument doc(String path) {
        DocumentDocument d = new DocumentDocument();
        d.setId("id-" + path);
        d.setPath(path);
        d.setName(path.substring(path.lastIndexOf('/') + 1));
        d.setSize(10);
        d.setSummary("a summary");
        return d;
    }

    private void projectHas(List<DocumentDocument> docs) {
        when(documentService.listByProject(anyString(), anyString())).thenReturn(docs);
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> rows(Map<String, Object> out) {
        return (List<Map<String, Object>>) out.get("documents");
    }

    @Test
    void rows_areCompact_noIdNoNameNoSummaryByDefault() {
        projectHas(List.of(doc("documents/a.md")));

        Map<String, Object> out = tool.invoke(new HashMap<>(), CTX);

        assertThat(rows(out)).hasSize(1);
        assertThat(rows(out).get(0)).containsKeys("path", "size").doesNotContainKeys("id", "name", "summary");
    }

    @Test
    void includeSummary_addsTheCachedSummary() {
        projectHas(List.of(doc("documents/a.md")));

        Map<String, Object> out = tool.invoke(new HashMap<>(Map.of("includeSummary", true)), CTX);

        assertThat(rows(out).get(0)).containsEntry("summary", "a summary");
    }

    @Test
    void limit_capsRows_andReportsTotalAndTruncated() {
        List<DocumentDocument> docs = new ArrayList<>();
        for (int i = 0; i < 5; i++) docs.add(doc("documents/d" + i + ".md"));
        projectHas(docs);

        Map<String, Object> out = tool.invoke(new HashMap<>(Map.of("limit", 2)), CTX);

        assertThat(rows(out)).hasSize(2);
        assertThat(out).containsEntry("count", 2).containsEntry("total", 5).containsEntry("truncated", true);
    }

    @Test
    void underTheLimit_isNotTruncated() {
        projectHas(List.of(doc("documents/a.md"), doc("documents/b.md")));

        Map<String, Object> out = tool.invoke(new HashMap<>(), CTX);

        assertThat(out).containsEntry("count", 2).containsEntry("total", 2).containsEntry("truncated", false);
    }
}
