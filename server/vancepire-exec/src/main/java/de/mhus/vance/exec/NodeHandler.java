package de.mhus.vance.exec;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.jspecify.annotations.Nullable;

/**
 * Node-backed RootDir — local {@code node_modules} plus optional
 * git-persisted {@code package.json} + {@code package-lock.json}.
 * On init the handler runs {@code npm init -y} (or restores from a
 * git clone) and an {@code npm install --ignore-scripts} pass when a
 * lockfile is present. Sources persist via {@link GitHandler}; the
 * {@code node_modules} directory is excluded by a default {@code
 * .gitignore} written at init.
 *
 * <p>Sister to {@link PythonHandler}. Same shape, same idempotency
 * rules. Hactar-generated scripts that {@code require()}
 * external libraries point at one of these via the
 * {@code @workspaceRoot} script-header tag (see
 * {@code specification/public/script-engine.md} §3.6).
 *
 * <h2>Security notes</h2>
 *
 * <p>{@code npm install} is invoked with {@code --ignore-scripts} so
 * a malicious package's {@code postinstall} hook cannot execute
 * arbitrary code at install time. The brain only ever <em>reads</em>
 * from {@code node_modules}; script execution happens inside the
 * GraalJS sandbox, which uses a scoped {@code FileSystem} that only
 * permits reads under {@code <rootDir>/node_modules/} (see
 * {@code GraaljsScriptExecutor}).
 *
 * <p>Every install path takes registry specs only ({@link NpmPackageSpec}),
 * places them after {@code --} so npm never reads one as an option, pins the
 * registry on the command line, and runs the operator-configured npm binary
 * (the configured npm path) — never one named in RootDir
 * metadata. A single install that pushes {@code node_modules} past
 * the node_modules size limit is rolled back.
 *
 * <p>Metadata schema:
 * <ul>
 *   <li>{@code nodePath} — node binary (informational, default {@code node})</li>
 *   <li>{@code packages} — list of npm package specs (e.g. {@code lodash},
 *       {@code axios@1.6}) installed into {@code node_modules} at init.
 *       Declarative alternative to shipping a {@code package.json} +
 *       lockfile, which for a compose arrive via a later import. Installed
 *       once on create/clear; a reused workspace keeps them.</li>
 *   <li>{@code repoUrl}, {@code branch}, {@code commit}, {@code public}
 *       — same keys as {@link GitHandler}</li>
 * </ul>
 */
@Slf4j
public class NodeHandler implements WorkspaceContentHandler {

    public static final String TYPE = "node";

    public static final String META_PACKAGES = "packages";
    public static final String META_NODE_PATH = "nodePath";
    public static final String DEFAULT_NODE_PATH = "node";

    public static final String NODE_MODULES_DIR = "node_modules";
    public static final String PACKAGE_JSON = "package.json";
    public static final String PACKAGE_LOCK_JSON = "package-lock.json";

    /** Default label that Brain-side tools (and the {@code @workspaceRoot}
     *  header tag) pass to {@link RootDirStore#createRootDir} when
     *  the caller wants the canonical per-project Node workspace.
     *  Underscore-prefix marks the folder as system-managed, so
     *  user-facing tooling won't list it alongside user content. */
    public static final String DEFAULT_LABEL = "_jsengine";

    private static final String DEFAULT_GITIGNORE = "node_modules/\n.npm/\n*.log\n";
    private static final long NPM_INIT_TIMEOUT_SECONDS = 60;
    private static final long NPM_INSTALL_TIMEOUT_SECONDS = 600;

    /**
     * npm settings, read per use: a caller keeps them in mutable configuration.
     *
     * @param npmPath  the {@code npm} binary
     * @param registry the registry every install is pinned to
     * @param maxBytes cap on {@code node_modules} after an install
     */
    public record Config(String npmPath, String registry, long maxBytes) {}

    private final GitHandler gitHandler;
    private final GitOperations git;
    private final Supplier<Config> config;
    /**
     * Provided by the brain. Absent in applications that never start npm (the
     * admin shell) — there a start fails with a clear message instead of spawning
     * an unsealed child.
     */
    private final Supplier<@Nullable ProcessLauncher> launcherSupplier;

    public NodeHandler(
            GitHandler gitHandler,
            GitOperations git,
            Supplier<Config> config,
            Supplier<@Nullable ProcessLauncher> launcherSupplier) {
        this.gitHandler = gitHandler;
        this.git = git;
        this.config = config;
        this.launcherSupplier = launcherSupplier;
    }

    /**
     * Boot-time presence check for npm. Logs warn (not error) if npm
     * isn't on PATH — script-engine's require pathway will fail-fast
     * with a clear message when it's actually used, and the handler
     * is still loadable by Spring (other code may instantiate it
     * without ever calling install).
     */
    public void verifyNpmAvailable() {
        ProcessLauncher launcher = launcherSupplier.get();
        if (launcher == null) {
            log.debug("NodeHandler: no ProcessLauncher in this application — npm check skipped");
            return;
        }
        try {
            Process p = launcher.start(ProcessSpec.of(List.of(npmPath(), "--version"), null));
            String output = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
            if (!p.waitFor(10, TimeUnit.SECONDS)) {
                p.destroyForcibly();
                log.warn("npm --version timed out — node workspaces will not work; "
                        + "install nodejs+npm on the brain server");
                return;
            }
            if (p.exitValue() != 0) {
                log.warn("npm --version exited {} — node workspaces will not work: {}", p.exitValue(), output);
                return;
            }
            log.info("NodeHandler ready: npm {} on PATH", output);
        } catch (IOException e) {
            log.warn(
                    "npm not found on PATH ({}). Node workspaces and "
                            + "script-engine require() will not work. Install "
                            + "nodejs+npm on the brain server (Dockerfile or host).",
                    e.getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public void init(RootDirHandle handle, RootDirSpec spec) {
        Map<String, Object> meta = HandlerSupport.mutableMetadata(handle.getDescriptor());
        String repoUrl = HandlerSupport.stringOr(meta, GitHandler.META_REPO_URL, null);

        if (!repoUrl.isBlank()) {
            gitHandler.init(handle, spec);
            meta = HandlerSupport.mutableMetadata(handle.getDescriptor());
        } else {
            initGitRepository(handle);
        }

        HandlerSupport.writeDefaultGitignore(handle.getPath(), DEFAULT_GITIGNORE);

        // Initialise package.json if neither the clone nor a previous
        // run left one — npm install needs it to exist.
        Path packageJson = handle.getPath().resolve(PACKAGE_JSON);
        if (!Files.isRegularFile(packageJson)) {
            npmInit(handle);
        }

        // Restore node_modules from the lockfile when the clone shipped
        // one. Mirrors PythonHandler's "auto-install if requirements
        // are present" rule.
        Path lockfile = handle.getPath().resolve(PACKAGE_LOCK_JSON);
        if (Files.isRegularFile(lockfile)) {
            npmCi(handle);
        }

        // Declarative package list from workspace options — installed once at
        // init (the reused-workspace path skips init and keeps them).
        List<String> packages = packageList(meta, META_PACKAGES);
        if (!packages.isEmpty()) {
            npmInstallPackages(handle, packages);
            enforceSizeLimit(handle);
        }

        handle.getDescriptor().setMetadata(meta);
        log.info(
                "node init: {} (repoUrl={}, lockfile={}, packages={})",
                handle.getDirName(),
                repoUrl == null ? "none" : repoUrl,
                Files.isRegularFile(lockfile) ? "ci'd" : "absent",
                packages.size());
    }

    private void initGitRepository(RootDirHandle handle) {
        try {
            git.init(handle.getPath());
        } catch (GitOperationException e) {
            throw new RootDirException(
                    "git init failed for node RootDir " + handle.getDirName() + ": " + e.getMessage(), e);
        }
    }

    @Override
    public void close(RootDirHandle handle) {
        // Folder + node_modules removal handled by service.
    }

    // ──────────────────── public install hooks ────────────────────

    /**
     * Run {@code npm install --save --ignore-scripts -- <spec>}. Only registry
     * specs are accepted ({@link NpmPackageSpec}); an install that pushes
     * {@code node_modules} past the node_modules size limit is
     * uninstalled again and reported as {@link RootDirQuotaExceededException}.
     *
     * @throws RootDirException on an invalid spec or a failed npm run
     */
    public void install(RootDirHandle handle, String packageSpec) {
        NpmPackageSpec spec = NpmPackageSpec.parse(packageSpec);
        runProcess(
                handle,
                new String[] {
                    npmPath(),
                    "install",
                    "--save",
                    "--ignore-scripts",
                    "--no-audit",
                    "--no-fund",
                    registryOption(),
                    "--",
                    spec.toArgument()
                },
                NPM_INSTALL_TIMEOUT_SECONDS,
                "npm install " + spec.toArgument(),
                true);
        try {
            enforceSizeLimit(handle);
        } catch (RootDirQuotaExceededException e) {
            uninstall(handle, spec.name());
            throw e;
        }
    }

    /**
     * Run {@code npm uninstall --save -- <name>}.
     *
     * @throws RootDirException when {@code packageName} is not a plain registry name
     */
    public void uninstall(RootDirHandle handle, String packageName) {
        NpmPackageSpec spec = NpmPackageSpec.parse(packageName);
        if (spec.range() != null) {
            throw new RootDirException("npm uninstall takes a package name, not a version: '" + packageName + "'");
        }
        runProcess(
                handle,
                new String[] {npmPath(), "uninstall", "--save", "--no-audit", "--no-fund", "--", spec.name()},
                NPM_INSTALL_TIMEOUT_SECONDS,
                "npm uninstall " + spec.name(),
                false);
    }

    /** {@code true} when {@code node_modules/<name>/package.json} exists. */
    public static boolean isInstalled(Path rootDir, String packageName) {
        return Files.isRegularFile(
                rootDir.resolve(NODE_MODULES_DIR).resolve(packageName).resolve(PACKAGE_JSON));
    }

    private String npmPath() {
        return config.get().npmPath();
    }

    private String registryOption() {
        return "--registry=" + config.get().registry();
    }

    private void enforceSizeLimit(RootDirHandle handle) {
        long max = config.get().maxBytes();
        long used = treeSize(handle.getPath().resolve(NODE_MODULES_DIR));
        if (used > max) {
            throw new RootDirQuotaExceededException("node_modules of " + handle.getDirName() + " would hold " + used
                    + " bytes, above the node_modules size limit (" + max + ")");
        }
    }

    /** Sum of regular-file sizes below {@code dir}; symlinks are not followed. */
    private static long treeSize(Path dir) {
        if (!Files.isDirectory(dir)) {
            return 0L;
        }
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(f -> Files.isRegularFile(f, LinkOption.NOFOLLOW_LINKS))
                    .mapToLong(NodeHandler::sizeOf)
                    .sum();
        } catch (IOException | UncheckedIOException e) {
            throw new RootDirException("cannot measure " + dir + ": " + e.getMessage(), e);
        }
    }

    private static long sizeOf(Path file) {
        try {
            return Files.size(file);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    // ──────────────────── Internals ────────────────────

    private void npmInit(RootDirHandle handle) {
        runProcess(handle, new String[] {npmPath(), "init", "-y"}, NPM_INIT_TIMEOUT_SECONDS, "npm init -y", false);
    }

    private void npmCi(RootDirHandle handle) {
        runProcess(
                handle,
                new String[] {npmPath(), "ci", "--ignore-scripts", "--no-audit", "--no-fund", registryOption()},
                NPM_INSTALL_TIMEOUT_SECONDS,
                "npm ci",
                true);
    }

    private void npmInstallPackages(RootDirHandle handle, List<String> packages) {
        String[] fixed = {
            npmPath(), "install", "--save", "--ignore-scripts", "--no-audit", "--no-fund", registryOption(), "--"
        };
        String[] command = new String[fixed.length + packages.size()];
        System.arraycopy(fixed, 0, command, 0, fixed.length);
        for (int i = 0; i < packages.size(); i++) {
            command[fixed.length + i] = packages.get(i);
        }
        runProcess(handle, command, NPM_INSTALL_TIMEOUT_SECONDS, "npm install " + String.join(" ", packages), true);
    }

    /**
     * Read a package list from metadata. Each entry must be a registry spec
     * ({@link NpmPackageSpec}) and is passed to npm as a separate argv token
     * after {@code --} (no shell).
     */
    private static List<String> packageList(Map<String, Object> meta, String key) {
        Object raw = meta.get(key);
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (Object o : list) {
            if (o == null) {
                continue;
            }
            String s = o.toString().trim();
            if (s.isEmpty()) {
                continue;
            }
            out.add(NpmPackageSpec.parse(s).toArgument());
        }
        return out;
    }

    private void runProcess(
            RootDirHandle handle, String[] command, long timeoutSeconds, String label, boolean network) {
        HandlerSupport.runProcess(launcherSupplier, handle, command, timeoutSeconds, label, network);
    }
}
