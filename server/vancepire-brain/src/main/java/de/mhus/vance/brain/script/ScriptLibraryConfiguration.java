package de.mhus.vance.brain.script;

import de.mhus.vance.exec.GitHandler;
import de.mhus.vance.exec.GitOperations;
import de.mhus.vance.exec.NodeHandler;
import de.mhus.vance.exec.ProcessLauncher;
import de.mhus.vance.exec.RootDirStore;
import java.nio.file.Path;
import java.util.List;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/** The library store behind {@code @requires}: a {@link RootDirStore} that holds Node folders only. */
@Configuration
@EnableConfigurationProperties(ScriptLibraryProperties.class)
class ScriptLibraryConfiguration {

    /** {@code verifyNpmAvailable} logs once at boot if npm is not on the PATH. */
    @Bean(initMethod = "verifyNpmAvailable")
    NodeHandler scriptLibraryNodeHandler(
            GitOperations git, ScriptLibraryProperties properties, ObjectProvider<ProcessLauncher> launcher) {
        return new NodeHandler(
                new GitHandler(git),
                git,
                () -> new NodeHandler.Config(
                        properties.getNpmPath(), properties.getRegistry(), properties.getMaxBytes()),
                launcher::getIfAvailable);
    }

    @Bean
    RootDirStore scriptLibraryStore(ScriptLibraryProperties properties, NodeHandler scriptLibraryNodeHandler) {
        return new RootDirStore(
                () -> new RootDirStore.Settings(
                        Path.of(properties.getRoot()),
                        properties.getSoftLimitPercent(),
                        properties.getHardLimitPercent()),
                List.of(scriptLibraryNodeHandler));
    }
}
