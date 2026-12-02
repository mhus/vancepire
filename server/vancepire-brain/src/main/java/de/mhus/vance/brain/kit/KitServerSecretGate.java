package de.mhus.vance.brain.kit;

import de.mhus.vance.api.kit.KitSecretEncoding;
import de.mhus.vance.api.kit.KitSourceDto;
import de.mhus.vance.api.kit.KitSourceType;
import de.mhus.vance.shared.kit.KitException;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;

/**
 * Refuses a kit layer that ships a credential encrypted with this server's key
 * ({@link KitSecretEncoding#SERVER}) from a source other than a project of this
 * deployment — anywhere else the value could never be opened again.
 *
 * <h2>Per layer, and hard</h2>
 * Per layer for the reason {@link KitSignatureGate} is: a kit's inherits come
 * from their own sources. Every layer passes through
 * {@link KitSourceLoaders#loadFrom} on its own.
 *
 * <p>Hard, because a skipped credential is invisible: the install reports
 * success, the setting is simply absent, and the first symptom is an opaque 401
 * days later. A refusal names the file.
 */
@Service
@Slf4j
public class KitServerSecretGate {

    /**
     * Let a loaded layer through, or refuse it.
     *
     * @param kitRoot directory holding {@code kit.yaml}
     * @param config the source this layer came from
     * @throws KitException when the layer ships a server-encrypted credential
     *         and its source is not a project
     */
    public void enforce(Path kitRoot, KitSourceDto config) {
        Path settingsRoot = kitRoot.resolve(KitInstaller.SETTINGS_DIR);
        if (!Files.isDirectory(settingsRoot)) return;

        List<String> serverEncrypted = new ArrayList<>();
        try (Stream<Path> files = Files.list(settingsRoot)) {
            for (Path file : files.sorted().toList()) {
                String filename = file.getFileName().toString();
                if (!filename.endsWith(KitInstaller.SETTING_FILE_SUFFIX)) continue;
                if (!Files.isRegularFile(file)) continue;
                String yaml;
                try {
                    yaml = Files.readString(file, StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new KitException("failed to read " + filename, e);
                }
                // Parsing rather than grepping for the word: `plain` inside a
                // description would match, and a file this gate misread in
                // either direction is worse than one it cannot read at all.
                KitSecretEncoding encoding;
                try {
                    encoding = KitYamlMapper.parseSetting(yaml, filename).encoding();
                } catch (KitException e) {
                    // A malformed setting file is not this gate's call to make,
                    // and making it here refused installs that used to work:
                    // the gate runs per layer, but `KitResolver.mergeLayer`
                    // copies with REPLACE_EXISTING, so a stale file in a base
                    // kit that the top layer overrides never reaches anything
                    // that applies it. `KitInstaller` parses the *merged* tree
                    // with the same parser, so a malformed file that does get
                    // applied still stops the install — one layer later, and
                    // only when it matters. Nothing is smuggled past us either:
                    // a file we cannot read is a file the installer cannot read.
                    log.debug(
                            "KitServerSecretGate: {} does not parse — leaving it to the"
                                    + " installer, which sees the merged tree ({})",
                            filename,
                            e.getMessage());
                    continue;
                }
                if (encoding == KitSecretEncoding.SERVER) {
                    serverEncrypted.add(filename);
                }
            }
        } catch (IOException e) {
            throw new KitException("failed to list " + settingsRoot, e);
        }
        // The refusal is not about exposure but about a kit that would be
        // undecryptable the moment it travelled: committed to git, it installs
        // everywhere as a credential nothing can open.
        if (!serverEncrypted.isEmpty() && config.getType() != KitSourceType.PROJECT) {
            throw new KitException("kit source '" + config.getId() + "' is of type "
                    + config.getType() + " and may not deliver a credential encrypted with"
                    + " this server's key: " + serverEncrypted + " declare"
                    + " `encoding: server`. Only a PROJECT source may, because both ends of"
                    + " that transfer are this same installation — anywhere else the value"
                    + " could never be opened again. Re-encrypt with a vault password and"
                    + " declare `encoding: vault` instead.");
        }
    }
}
