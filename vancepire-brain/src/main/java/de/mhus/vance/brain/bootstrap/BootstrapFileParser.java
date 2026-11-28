package de.mhus.vance.brain.bootstrap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.yaml.snakeyaml.LoaderOptions;
import org.yaml.snakeyaml.Yaml;
import org.yaml.snakeyaml.constructor.SafeConstructor;

/**
 * Reads the bootstrap file. Strict on purpose: an unknown key or a missing value
 * is an error, because a silently ignored typo leaves an installation nobody can
 * log in to.
 */
final class BootstrapFileParser {

    private BootstrapFileParser() {}

    /** @throws IllegalArgumentException naming the offending path in the file */
    static BootstrapFile parse(String yaml) {
        Object loaded = new Yaml(new SafeConstructor(new LoaderOptions())).load(yaml);
        Map<String, Object> root = map(loaded, "(file)", Set.of("tenants"));
        Map<String, Object> tenants = map(root.get("tenants"), "tenants", null);
        if (tenants.isEmpty()) {
            throw new IllegalArgumentException("tenants: at least one tenant is required");
        }
        List<BootstrapFile.Tenant> result = new ArrayList<>();
        tenants.forEach((name, body) -> result.add(tenant(name, body)));
        return new BootstrapFile(List.copyOf(result));
    }

    private static BootstrapFile.Tenant tenant(String name, @Nullable Object body) {
        String path = "tenants." + name;
        Map<String, Object> map =
                map(body, path, Set.of("title", "admin", "settings", "runner", "tenantKeysFile", "projects"));
        return new BootstrapFile.Tenant(
                name,
                text(map, "title", path),
                map.containsKey("admin") ? admin(map.get("admin"), path + ".admin") : null,
                settings(map.get("settings"), path + ".settings"),
                map.containsKey("runner") ? runner(map.get("runner"), path + ".runner") : null,
                text(map, "tenantKeysFile", path),
                projects(map.get("projects"), path + ".projects"));
    }

    private static BootstrapFile.Admin admin(@Nullable Object body, String path) {
        Map<String, Object> map =
                map(body, path, Set.of("username", "title", "email", "password", "passwordEnv", "resetPassword"));
        String password = text(map, "password", path);
        String passwordEnv = text(map, "passwordEnv", path);
        exactlyOne(password, "password", passwordEnv, "passwordEnv", path);
        Object reset = map.get("resetPassword");
        if (reset != null && !(reset instanceof Boolean)) {
            throw new IllegalArgumentException(path + ".resetPassword: true or false expected");
        }
        return new BootstrapFile.Admin(
                required(map, "username", path),
                text(map, "title", path),
                text(map, "email", path),
                password,
                passwordEnv,
                Boolean.TRUE.equals(reset));
    }

    private static Map<String, Map<?, ?>> settings(@Nullable Object body, String path) {
        if (body == null) {
            return Map.of();
        }
        Map<String, Map<?, ?>> result = new LinkedHashMap<>();
        map(body, path, null).forEach((key, spec) -> {
            if (!(spec instanceof Map<?, ?> m)) {
                throw new IllegalArgumentException(path + "." + key + ": a {type, value} map is expected");
            }
            result.put(key, m);
        });
        return result;
    }

    private static List<BootstrapFile.Project> projects(@Nullable Object body, String path) {
        if (body == null) {
            return List.of();
        }
        List<BootstrapFile.Project> result = new ArrayList<>();
        map(body, path, null).forEach((name, value) -> {
            String projectPath = path + "." + name;
            Map<String, Object> map = value == null ? Map.of() : map(value, projectPath, Set.of("title", "runner"));
            result.add(new BootstrapFile.Project(
                    name,
                    text(map, "title", projectPath),
                    map.containsKey("runner") ? runner(map.get("runner"), projectPath + ".runner") : null));
        });
        return List.copyOf(result);
    }

    private static BootstrapFile.Runner runner(@Nullable Object body, String path) {
        Map<String, Object> map = map(body, path, Set.of("id", "url", "recipient", "recipientFile"));
        String recipient = text(map, "recipient", path);
        String recipientFile = text(map, "recipientFile", path);
        exactlyOne(recipient, "recipient", recipientFile, "recipientFile", path);
        return new BootstrapFile.Runner(
                required(map, "id", path), required(map, "url", path), recipient, recipientFile);
    }

    private static void exactlyOne(
            @Nullable String first, String firstKey, @Nullable String second, String secondKey, String path) {
        if ((first == null) == (second == null)) {
            throw new IllegalArgumentException(
                    path + ": exactly one of '" + firstKey + "' and '" + secondKey + "' is required");
        }
    }

    private static Map<String, Object> map(@Nullable Object value, String path, @Nullable Set<String> allowed) {
        if (!(value instanceof Map<?, ?> raw)) {
            throw new IllegalArgumentException(path + ": a map is expected");
        }
        Map<String, Object> result = new LinkedHashMap<>();
        raw.forEach((key, entry) -> {
            String name = String.valueOf(key);
            if (allowed != null && !allowed.contains(name)) {
                throw new IllegalArgumentException(path + ": unknown key '" + name + "'");
            }
            result.put(name, entry);
        });
        return result;
    }

    private static @Nullable String text(Map<String, Object> map, String key, String path) {
        Object value = map.get(key);
        if (value == null) {
            return null;
        }
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            throw new IllegalArgumentException(path + "." + key + ": a single value is expected");
        }
        return StringUtils.trimToNull(value.toString());
    }

    private static String required(Map<String, Object> map, String key, String path) {
        String value = text(map, key, path);
        if (value == null) {
            throw new IllegalArgumentException(path + "." + key + " is required");
        }
        return value;
    }
}
