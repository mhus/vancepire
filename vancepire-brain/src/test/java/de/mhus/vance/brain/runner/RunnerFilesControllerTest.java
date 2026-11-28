package de.mhus.vance.brain.runner;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import de.mhus.vance.api.projects.WorkspaceNodeType;
import de.mhus.vance.api.projects.WorkspaceTreeNodeDto;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.tools.runner.RunnerRefusedException;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import jakarta.servlet.http.HttpServletRequest;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.server.ResponseStatusException;

class RunnerFilesControllerTest {

    private final RunnerWork runner = mock(RunnerWork.class);
    private final HttpServletRequest request = mock(HttpServletRequest.class);
    private final RunnerFilesController controller = new RunnerFilesController(runner, mock(RequestAuthority.class));

    @BeforeEach
    void setUp() {
        when(runner.available("acme", "p")).thenReturn(true);
    }

    @Test
    void theRoot_listsTheRootDirsAsUnexpandedDirectories() {
        when(runner.call(any(), eq("root.list"), any()))
                .thenReturn(
                        Map.of("rootDirs", List.of(Map.of("dirName", "build", "createdAt", "2026-11-19T10:00:00Z"))));

        WorkspaceTreeNodeDto root = controller.tree("acme", "p", null, request);

        assertThat(root.getChildren()).hasSize(1);
        WorkspaceTreeNodeDto dir = root.getChildren().get(0);
        assertThat(dir.getName()).isEqualTo("build");
        assertThat(dir.getPath()).isEqualTo("build");
        assertThat(dir.getType()).isEqualTo(WorkspaceNodeType.DIR);
        assertThat(dir.getChildren()).isNull();
        assertThat(dir.getLastModified()).isNotNull();
    }

    @Test
    void aPathBelowARootDir_listsOneLevelWithSizes() {
        when(runner.call(any(), eq("file.tree"), eq(Map.of("dirName", "build", "path", "src"))))
                .thenReturn(Map.of(
                        "entries",
                        List.of(
                                Map.of(
                                        "name",
                                        "a.txt",
                                        "type",
                                        "FILE",
                                        "size",
                                        12,
                                        "lastModified",
                                        "2026-11-19T10:00:00Z"),
                                Map.of(
                                        "name",
                                        "sub",
                                        "type",
                                        "DIR",
                                        "size",
                                        0,
                                        "lastModified",
                                        "2026-11-19T10:00:00Z"))));

        WorkspaceTreeNodeDto node = controller.tree("acme", "p", "build/src", request);

        assertThat(node.getName()).isEqualTo("src");
        assertThat(node.getChildren())
                .extracting(WorkspaceTreeNodeDto::getPath)
                .containsExactly("build/src/a.txt", "build/src/sub");
        assertThat(node.getChildren().get(0).getSize()).isEqualTo(12L);
        assertThat(node.getChildren().get(0).getType()).isEqualTo(WorkspaceNodeType.FILE);
    }

    @Test
    void aProjectWithoutARunner_hasAnEmptyTree_andNoFiles() {
        when(runner.available("acme", "p")).thenReturn(false);

        assertThat(controller.tree("acme", "p", null, request).getChildren()).isEmpty();
        assertThatThrownBy(() -> controller.file("acme", "p", "build/a.txt", request))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void aFile_isServedWithItsBytes_andTheSizeCapGoesToTheRunner() {
        when(runner.callBinary(any(), eq("file.get"), any(), any()))
                .thenReturn(new RunnerWork.Binary(Map.of("size", 3), new byte[] {1, 2, 3}));

        ResponseEntity<byte[]> response = controller.file("acme", "p", "build/data.bin", request);

        assertThat(response.getBody()).containsExactly(1, 2, 3);
        @SuppressWarnings("unchecked")
        org.mockito.ArgumentCaptor<Map<String, Object>> args = org.mockito.ArgumentCaptor.forClass(Map.class);
        verify(runner).callBinary(any(), eq("file.get"), args.capture(), any());
        assertThat(args.getValue()).containsEntry("dirName", "build").containsEntry("path", "data.bin");
        assertThat(args.getValue().get("maxBytes")).isEqualTo(RunnerFilesController.MAX_FILE_BYTES);
    }

    @Test
    void aRunnerRefusal_isMappedToAStatus() {
        when(runner.callBinary(any(), eq("file.get"), any(), any()))
                .thenThrow(new RunnerRefusedException("too-large", "too big"));

        assertThatThrownBy(() -> controller.file("acme", "p", "build/big.bin", request))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.PAYLOAD_TOO_LARGE));
    }

    @Test
    void aPathWithoutAFileName_isABadRequest() {
        assertThatThrownBy(() -> controller.file("acme", "p", "build", request))
                .isInstanceOfSatisfying(
                        ResponseStatusException.class,
                        e -> assertThat(e.getStatusCode()).isEqualTo(HttpStatus.BAD_REQUEST));
    }
}
