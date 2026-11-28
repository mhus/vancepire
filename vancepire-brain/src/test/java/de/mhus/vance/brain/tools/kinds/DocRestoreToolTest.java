package de.mhus.vance.brain.tools.kinds;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.shared.document.DocumentDocument;
import de.mhus.vance.shared.document.DocumentService;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.WriteActor;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DocRestoreToolTest {

    private static final ToolInvocationContext CTX =
            new ToolInvocationContext("acme", "proj-a", "sess", "proc", "user", null);
    private static final String TRASH = "_vance/trash/1234_x.md";

    private KindToolSupport support;
    private DocumentService documentService;
    private DocRestoreTool tool;
    private DocumentDocument trashed;

    @BeforeEach
    void setUp() {
        support = mock(KindToolSupport.class);
        documentService = mock(DocumentService.class);
        when(support.documentService()).thenReturn(documentService);
        trashed = new DocumentDocument();
        trashed.setId("id-1");
        trashed.setProjectId("proj-a");
        trashed.setPath(TRASH);
        trashed.setHeaders(new HashMap<>(Map.of(DocumentService.TRASH_ORIGINAL_PATH_HEADER, "spec/x.md")));
        when(support.loadDocument(any(), any())).thenReturn(trashed);
        when(support.writeActor(any(ToolInvocationContext.class), anyString())).thenReturn(mock(WriteActor.class));
        DocumentDocument restored = new DocumentDocument();
        restored.setId("id-1");
        restored.setPath("spec/x.md");
        when(documentService.restore(anyString(), any(), any())).thenReturn(restored);
        tool = new DocRestoreTool(support);
    }

    @Test
    void authorizesAgainstTheVisibleOriginalPath_notTheReservedTrashPath() {
        tool.invoke(new HashMap<>(Map.of("path", TRASH)), CTX);

        verify(support).enforceDocWrite(CTX, "proj-a", "spec/x.md", Action.WRITE);
        verify(support, never()).enforceDocWrite(CTX, "proj-a", TRASH, Action.WRITE);
    }

    @Test
    void anExplicitNewPath_isWhatGetsAuthorized() {
        tool.invoke(new HashMap<>(Map.of("path", TRASH, "newPath", "other/y.md")), CTX);

        verify(support).enforceDocWrite(CTX, "proj-a", "other/y.md", Action.WRITE);
        verify(documentService).restore(eq("id-1"), eq("other/y.md"), any());
    }

    @Test
    void noRecordedOriginalAndNoNewPath_isAToolError() {
        trashed.setHeaders(new HashMap<>());

        assertThatThrownBy(() -> tool.invoke(new HashMap<>(Map.of("path", TRASH)), CTX))
                .isInstanceOf(ToolException.class)
                .hasMessageContaining("no original path");
        verify(documentService, never()).restore(anyString(), any(), any());
    }

    @Test
    void returnsTheRestoredPath() {
        Map<String, Object> out = tool.invoke(new HashMap<>(Map.of("path", TRASH)), CTX);

        assertThat(out).containsEntry("restoredPath", "spec/x.md").containsEntry("trashPath", TRASH);
    }
}
