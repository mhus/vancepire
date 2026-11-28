package de.mhus.vance.brain.script;

import de.mhus.vance.exec.NodeHandler;
import de.mhus.vance.exec.NpmPackageSpec;
import de.mhus.vance.exec.RootDirException;
import de.mhus.vance.exec.RootDirHandle;
import de.mhus.vance.exec.RootDirSpec;
import de.mhus.vance.exec.RootDirStore;
import de.mhus.vance.toolpack.ToolException;
import de.mhus.vance.toolpack.ToolInvocationContext;
import java.nio.file.Path;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.stereotype.Service;

/**
 * Makes a script's {@code @requires} packages available before it runs: provisions the labelled
 * Node folder in the brain's library store when absent and installs every package that is not in
 * its {@code node_modules} yet. The store does not survive a server change
 * ({@code planning/multi-tenant-isolation.md} §4.6); this puts it back on first use, also for runs
 * without an agent (triggers, workflows).
 *
 * <p>Installs go through {@link NodeHandler#install}: registry specs only, fixed npm binary and
 * registry, size cap. A package that is present counts as satisfied — its version is not compared
 * against the range.
 */
@Service
public class ScriptLibraryProvisioner {

    /** The folder outlives whatever created it; the library is per project, not per run. */
    private static final String CREATOR = "script-libraries";

    private final RootDirStore store;
    private final NodeHandler nodeHandler;

    public ScriptLibraryProvisioner(
            @Qualifier("scriptLibraryStore") RootDirStore store,
            @Qualifier("scriptLibraryNodeHandler") NodeHandler nodeHandler) {
        this.store = store;
        this.nodeHandler = nodeHandler;
    }

    /**
     * Returns the folder for {@code label} with all {@code requires} installed. Serialised per
     * folder, so two runs never drive npm in the same place at once.
     *
     * @throws ToolException on an invalid spec, a failed install, an exceeded size cap or a scope
     *     that cannot provision a folder
     */
    public Path ensure(ToolInvocationContext ctx, String label, Set<String> requires) {
        String projectId = ctx.projectId();
        if (StringUtils.isBlank(projectId)) {
            throw new ToolException("Script libraries need a project-scoped invocation context");
        }
        return store.withLabelLock(ctx.tenantId(), projectId, label, () -> {
            try {
                RootDirHandle handle = existing(ctx.tenantId(), projectId, label);
                if (handle == null) {
                    handle = store.createRootDir(RootDirSpec.builder()
                            .tenantId(ctx.tenantId())
                            .projectId(projectId)
                            .type(NodeHandler.TYPE)
                            .creatorProcessId(CREATOR)
                            .labelHint(label)
                            .deleteOnCreatorClose(false)
                            .build());
                }
                for (String raw : requires) {
                    NpmPackageSpec spec = NpmPackageSpec.parse(raw);
                    if (!NodeHandler.isInstalled(handle.getPath(), spec.name())) {
                        nodeHandler.install(handle, spec.toArgument());
                    }
                }
                return handle.getPath().toAbsolutePath().normalize();
            } catch (RootDirException e) {
                throw new ToolException(e.getMessage(), e);
            }
        });
    }

    private @Nullable RootDirHandle existing(String tenantId, String projectId, String label) {
        for (RootDirHandle h : store.listRootDirs(tenantId, projectId)) {
            String existingLabel =
                    h.getDescriptor() == null ? null : h.getDescriptor().getLabel();
            if (NodeHandler.TYPE.equals(h.getType()) && label.equals(existingLabel)) {
                return h;
            }
        }
        return null;
    }
}
