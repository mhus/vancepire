package de.mhus.vance.modellab;

import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Locates workbench-relative inputs. The lab reads real Vance artefacts —
 * engine prompts, the dumped tool surface — instead of carrying its own
 * copies, which would silently drift from what the brain actually sends.
 */
public final class RepoPaths {

    private RepoPaths() {
    }

    /** Workbench root, found by walking up until {@code pnpm-workspace.yaml} appears. */
    public static Path workbenchRoot() {
        Path p = Path.of("").toAbsolutePath();
        while (p != null) {
            if (Files.isRegularFile(p.resolve("pnpm-workspace.yaml"))) {
                return p;
            }
            p = p.getParent();
        }
        throw new IllegalStateException(
                "workbench root not found above " + Path.of("").toAbsolutePath());
    }

    /** A bundled engine prompt, e.g. {@code arthur-prompt.md}. */
    public static Path enginePrompt(String fileName) {
        Path p = workbenchRoot().resolve(
                "server/vancepire-brain/src/main/resources/vance-defaults/_vance/prompts")
                .resolve(fileName);
        if (!Files.isRegularFile(p)) {
            throw new IllegalStateException("engine prompt not found: " + p);
        }
        return p;
    }

    /**
     * The tool-surface dump.
     *
     * <p>Order: the path in {@code vance.lab.tool-surface} (the module POM
     * points it at the fresh dump under {@code qa/ai-test/target/}), then the
     * checked-in fixture under {@code qa/model-lab/fixtures/}. A fresh dump
     * therefore wins when one exists, and the fixture is the standing
     * fallback — the dump is a build artefact, so {@code mvn install} wipes
     * {@code target/} and a lab run right afterwards would otherwise fail on
     * a file that was there an hour earlier. Refresh the fixture with
     * {@code scripts/qa.sh ToolSurfaceDumpE2ETest} followed by a copy when the tool
     * surface changes materially.
     *
     * <p>The choice is printed: every token number in a lab report scales
     * with the number of tools in this file, so "which surface was measured"
     * is part of the measurement, not a detail.
     */
    public static Path toolSurfaceDump() {
        String configured = System.getProperty("vance.lab.tool-surface");
        if (configured != null && !configured.isBlank()
                && Files.isRegularFile(Path.of(configured))) {
            return announce("fresh dump", Path.of(configured));
        }
        Path fixture = workbenchRoot().resolve("qa/model-lab/fixtures/tool-surface.json");
        if (Files.isRegularFile(fixture)) {
            return announce("checked-in fixture", fixture);
        }
        Path fresh = workbenchRoot().resolve(
                "qa/ai-test/target/tool-surface/tool-surface.json");
        if (Files.isRegularFile(fresh)) {
            return announce("fresh dump", fresh);
        }
        throw new IllegalStateException(
                "tool-surface dump missing: " + fixture + " (and " + fresh + ")\n"
                        + "Produce it with:  scripts/qa.sh ToolSurfaceDumpE2ETest\n"
                        + "then:             cp qa/ai-test/target/tool-surface/"
                        + "tool-surface.json qa/model-lab/fixtures/");
    }

    private static Path announce(String source, Path path) {
        System.out.printf("[lab] tool surface: %s — %s%n", source, path);
        return path;
    }

    public static Path reportDir() {
        String configured = System.getProperty("vance.lab.report-dir");
        return configured != null && !configured.isBlank()
                ? Path.of(configured)
                : workbenchRoot().resolve("qa/model-lab/reports");
    }
}
