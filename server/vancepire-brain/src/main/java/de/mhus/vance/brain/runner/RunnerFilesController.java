package de.mhus.vance.brain.runner;

import de.mhus.vance.api.projects.WorkspaceNodeType;
import de.mhus.vance.api.projects.WorkspaceTreeNodeDto;
import de.mhus.vance.brain.permission.RequestAuthority;
import de.mhus.vance.brain.tools.runner.RunnerRefusedException;
import de.mhus.vance.brain.tools.runner.RunnerWork;
import de.mhus.vance.shared.access.AccessFilterBase;
import de.mhus.vance.shared.permission.Action;
import de.mhus.vance.shared.permission.Resource;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import jakarta.servlet.http.HttpServletRequest;
import java.io.IOException;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

/**
 * The web UI's file browser over a project's runner: {@code /tree} lists the RootDirs and then one
 * directory level at a time, {@code /file} serves a file's bytes. Paths are {@code <rootDir>} or
 * {@code <rootDir>/<relative path>}; the first segment names the RootDir on the runner.
 *
 * <p>A project without a runner has nothing to show: {@code /tree} answers an empty root and
 * {@code /file} a {@code 404}. The runner is reachable from every server, so there is nothing to route.
 */
@RestController
@RequestMapping("/brain/{tenant}/projects/{project}/workspace")
@RequiredArgsConstructor
@Slf4j
public class RunnerFilesController {

    /** Files above this size are refused with {@code 413}. */
    static final long MAX_FILE_BYTES = 10L * 1024 * 1024;

    private final RunnerWork runner;
    private final RequestAuthority authority;

    @GetMapping("/tree")
    public WorkspaceTreeNodeDto tree(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @RequestParam(value = "path", required = false) @Nullable String path,
            HttpServletRequest httpRequest) {
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        if (!runner.available(tenant, project)) {
            return node("", "", WorkspaceNodeType.DIR, 0L, null, List.of());
        }
        ToolInvocationContext ctx = scope(tenant, project, httpRequest);
        try {
            if (path == null || path.isBlank()) {
                return rootDirs(ctx);
            }
            String[] split = split(path);
            return level(ctx, split[0], split[1], path.strip());
        } catch (RunnerRefusedException e) {
            throw map(e);
        } catch (ToolException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }

    @GetMapping("/file")
    public ResponseEntity<byte[]> file(
            @PathVariable("tenant") String tenant,
            @PathVariable("project") String project,
            @RequestParam("path") String path,
            HttpServletRequest httpRequest) {
        if (path == null || path.isBlank()) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "path is required");
        }
        authority.enforce(httpRequest, new Resource.Project(tenant, project), Action.READ);
        String[] split = split(path);
        if (split[1] == null) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "path must point at a file inside a RootDir");
        }
        if (!runner.available(tenant, project)) {
            throw new ResponseStatusException(HttpStatus.NOT_FOUND, "File not found: '" + path + "'");
        }
        try {
            RunnerWork.Binary got = runner.callBinary(
                    scope(tenant, project, httpRequest),
                    "file.get",
                    Map.of("dirName", split[0], "path", split[1], "maxBytes", MAX_FILE_BYTES),
                    new byte[0]);
            return ResponseEntity.ok()
                    .contentType(contentType(split[1]))
                    .header(HttpHeaders.CONTENT_LENGTH, Integer.toString(got.body().length))
                    .body(got.body());
        } catch (RunnerRefusedException e) {
            throw map(e);
        } catch (ToolException e) {
            throw new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        }
    }

    // ───────────────────────── tree ─────────────────────────

    /** The root node: one directory node per RootDir, unexpanded. */
    private WorkspaceTreeNodeDto rootDirs(ToolInvocationContext ctx) {
        Map<String, Object> listed = runner.call(ctx, "root.list", Map.of());
        List<WorkspaceTreeNodeDto> children = new ArrayList<>();
        if (listed.get("rootDirs") instanceof Iterable<?> dirs) {
            for (Object entry : dirs) {
                if (entry instanceof Map<?, ?> dir && dir.get("dirName") instanceof String name) {
                    children.add(node(name, name, WorkspaceNodeType.DIR, 0L, instant(dir.get("createdAt")), null));
                }
            }
        }
        return node("", "", WorkspaceNodeType.DIR, 0L, null, children);
    }

    /** One directory level inside a RootDir. */
    private WorkspaceTreeNodeDto level(
            ToolInvocationContext ctx, String dirName, @Nullable String relative, String path) {
        Map<String, Object> args =
                relative == null ? Map.of("dirName", dirName) : Map.of("dirName", dirName, "path", relative);
        Map<String, Object> listed = runner.call(ctx, "file.tree", args);
        String prefix = path.endsWith("/") ? path : path + "/";
        List<WorkspaceTreeNodeDto> children = new ArrayList<>();
        if (listed.get("entries") instanceof Iterable<?> entries) {
            for (Object item : entries) {
                if (!(item instanceof Map<?, ?> entry) || !(entry.get("name") instanceof String name)) {
                    continue;
                }
                boolean dir = "DIR".equals(entry.get("type"));
                children.add(node(
                        name,
                        prefix + name,
                        dir ? WorkspaceNodeType.DIR : WorkspaceNodeType.FILE,
                        entry.get("size") instanceof Number n ? n.longValue() : 0L,
                        instant(entry.get("lastModified")),
                        null));
            }
        }
        String name = relative == null ? dirName : relative.substring(relative.lastIndexOf('/') + 1);
        return node(name, path, WorkspaceNodeType.DIR, 0L, null, children);
    }

    private static WorkspaceTreeNodeDto node(
            String name,
            String path,
            WorkspaceNodeType type,
            long size,
            @Nullable Instant lastModified,
            @Nullable List<WorkspaceTreeNodeDto> children) {
        return WorkspaceTreeNodeDto.builder()
                .name(name)
                .path(path)
                .type(type)
                .size(size)
                .lastModified(lastModified)
                .children(children)
                .build();
    }

    // ───────────────────────── helpers ─────────────────────────

    /** {@code <rootDir>[/<relative>]} into the RootDir name and the path below it ({@code null} for none). */
    static String[] split(String path) {
        String trimmed = path.strip();
        while (trimmed.startsWith("/")) {
            trimmed = trimmed.substring(1);
        }
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        int slash = trimmed.indexOf('/');
        if (slash < 0) {
            return new String[] {trimmed, null};
        }
        return new String[] {trimmed.substring(0, slash), trimmed.substring(slash + 1)};
    }

    private static ToolInvocationContext scope(String tenant, String project, HttpServletRequest request) {
        String user = (String) request.getAttribute(AccessFilterBase.ATTR_USERNAME);
        return new ToolInvocationContext(tenant, project, null, null, user);
    }

    private static @Nullable Instant instant(@Nullable Object value) {
        if (value == null) {
            return null;
        }
        try {
            return Instant.parse(String.valueOf(value));
        } catch (DateTimeParseException e) {
            return null;
        }
    }

    private static ResponseStatusException map(RunnerRefusedException e) {
        return switch (e.code()) {
            case "unknown-rootdir", "not-found" -> new ResponseStatusException(HttpStatus.NOT_FOUND, e.getMessage(), e);
            case "too-large" -> new ResponseStatusException(HttpStatus.PAYLOAD_TOO_LARGE, e.getMessage(), e);
            case "bad-args", "rootdir" -> new ResponseStatusException(HttpStatus.BAD_REQUEST, e.getMessage(), e);
            default -> new ResponseStatusException(HttpStatus.BAD_GATEWAY, e.getMessage(), e);
        };
    }

    private static MediaType contentType(String relativePath) {
        try {
            String probe = java.nio.file.Files.probeContentType(java.nio.file.Paths.get(relativePath));
            if (probe != null) {
                return MediaType.parseMediaType(probe);
            }
        } catch (IOException | IllegalArgumentException ignored) {
            // fall through to the opaque type
        }
        return MediaType.APPLICATION_OCTET_STREAM;
    }
}
