package de.mhus.vance.brain.tools.runner;

import de.mhus.vance.exec.FileWalkDefaults;
import de.mhus.vance.exec.RootDirSearch;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Parameter schemas of the four RootDir searches ({@code runner_file_find|grep|count|head_tail}).
 * The code behind them is {@link RootDirSearch}, running on the runner; the schema is declared here
 * because the generic {@code file_*} wrappers reject a parameter the backend does not declare.
 */
final class RunnerSearchSchemas {

    private RunnerSearchSchemas() {}

    static Map<String, Object> find() {
        return schema(findProps(), List.of());
    }

    static Map<String, Object> grep() {
        return schema(grepProps(), List.of("pattern"));
    }

    static Map<String, Object> count() {
        return schema(countProps(), List.of());
    }

    static Map<String, Object> headTail() {
        return schema(headTailProps(), List.of("path"));
    }

    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        return Map.of("type", "object", "properties", properties, "required", required);
    }

    private static Map<String, Object> findProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put(
                "dirName",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Optional RootDir name. Defaults to the current process's temp RootDir."));
        p.put(
                "path",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Subdirectory inside the RootDir to walk. Default: the whole RootDir."));
        p.put(
                "pathGlob",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Glob pattern matched against the relative path under 'path', "
                                + "e.g. '**/*.md' or 'src/**/*.java'. Default: all files."));
        p.put(
                "minSizeBytes",
                Map.of("type", "integer", "description", "Skip files smaller than this. Default: no lower bound."));
        p.put(
                "maxSizeBytes",
                Map.of("type", "integer", "description", "Skip files larger than this. Default: no upper bound."));
        p.put(
                "modifiedAfter",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Only files modified after this ISO-8601 instant "
                                + "(e.g. '2026-01-01T00:00:00Z'). Default: no lower bound."));
        p.put(
                "modifiedBefore",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Only files modified before this ISO-8601 instant. Default: no upper bound."));
        p.put(
                "sortBy",
                Map.of(
                        "type",
                        "string",
                        "enum",
                        List.of("path", "mtime", "size"),
                        "description",
                        "Sort key. 'path' (default), 'mtime' (descending), 'size' (descending)."));
        p.put(
                "maxDepth",
                Map.of(
                        "type",
                        "integer",
                        "description",
                        "Recursion depth cap below 'path'. Default: "
                                + FileWalkDefaults.DEFAULT_MAX_DEPTH
                                + ". Use 1 to scan a flat directory."));
        p.put(
                "limit",
                Map.of(
                        "type",
                        "integer",
                        "description",
                        "Cap on entries returned. Default: " + FileWalkDefaults.DEFAULT_LIMIT + ", max: "
                                + RootDirSearch.FIND_MAX_LIMIT + "."));
        p.put(
                "includeGenerated",
                Map.of(
                        "type",
                        "boolean",
                        "description",
                        "Also walk dependency and build directories "
                                + "(node_modules, target, dist, .git, …), which are "
                                + "skipped by default."));
        return p;
    }

    private static Map<String, Object> grepProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put(
                "pattern",
                Map.of("type", "string", "description", "Java regular expression. Plain substrings are fine."));
        p.put(
                "dirName",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Optional RootDir name. Defaults to the current process's temp RootDir."));
        p.put(
                "path",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Subdirectory inside the RootDir to search (recursive). " + "Default: the whole RootDir."));
        p.put(
                "pathGlob",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Optional glob filter on file paths relative to 'path', "
                                + "e.g. '**/*.java'. Default: all files."));
        p.put("caseInsensitive", Map.of("type", "boolean", "description", "Match case-insensitively. Default: false."));
        p.put(
                "contextBefore",
                Map.of("type", "integer", "description", "Number of lines before each match. Default: 0."));
        p.put(
                "contextAfter",
                Map.of("type", "integer", "description", "Number of lines after each match. Default: 0."));
        p.put(
                "maxDepth",
                Map.of(
                        "type",
                        "integer",
                        "description",
                        "Recursion depth cap below 'path'. Default: "
                                + FileWalkDefaults.DEFAULT_MAX_DEPTH
                                + ". Use 1 to scan a flat directory."));
        p.put(
                "limit",
                Map.of(
                        "type",
                        "integer",
                        "description",
                        "Cap on total match rows returned. Default: " + FileWalkDefaults.DEFAULT_LIMIT + ", max: "
                                + RootDirSearch.GREP_MAX_LIMIT + "."));
        p.put(
                "includeGenerated",
                Map.of(
                        "type",
                        "boolean",
                        "description",
                        "Also search dependency and build directories "
                                + "(node_modules, target, dist, .git, …), which are "
                                + "skipped by default. Set true to search inside a "
                                + "dependency on purpose."));
        return p;
    }

    private static Map<String, Object> countProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put(
                "path",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "File or subdirectory inside the RootDir. Directories are "
                                + "walked recursively. Default: the whole RootDir."));
        p.put(
                "dirName",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Optional RootDir name. Defaults to the current process's temp RootDir."));
        p.put(
                "pathGlob",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Glob filter on file paths relative to 'path'. Default: all "
                                + "files. Ignored when 'path' names a single file."));
        p.put(
                "pattern",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Optional regex. When set, 'lines' counts only matching lines "
                                + "and 'chars'/'bytes' aggregate the matched line text."));
        p.put(
                "caseInsensitive",
                Map.of("type", "boolean", "description", "Match the regex case-insensitively. Default: false."));
        p.put(
                "maxDepth",
                Map.of(
                        "type",
                        "integer",
                        "description",
                        "Recursion depth cap when 'path' is a directory. Default: " + FileWalkDefaults.DEFAULT_MAX_DEPTH
                                + "."));
        p.put(
                "includeGenerated",
                Map.of(
                        "type",
                        "boolean",
                        "description",
                        "Also count dependency and build directories "
                                + "(node_modules, target, dist, .git, …), which are "
                                + "skipped by default."));
        return p;
    }

    private static Map<String, Object> headTailProps() {
        Map<String, Object> p = new LinkedHashMap<>();
        p.put("path", Map.of("type", "string", "description", "Relative path inside the RootDir."));
        p.put(
                "dirName",
                Map.of(
                        "type",
                        "string",
                        "description",
                        "Optional RootDir name. Defaults to the current process's temp RootDir."));
        p.put(
                "head",
                Map.of(
                        "type",
                        "integer",
                        "description",
                        "Lines from the top. 0 / omitted = none. Capped at " + RootDirSearch.HEAD_TAIL_MAX_LINES
                                + "."));
        p.put(
                "tail",
                Map.of(
                        "type",
                        "integer",
                        "description",
                        "Lines from the bottom. Capped at " + RootDirSearch.HEAD_TAIL_MAX_LINES + "."));
        return p;
    }
}
