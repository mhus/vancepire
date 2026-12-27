package de.mhus.vance.brain.trillian;

import de.mhus.vance.api.thinkprocess.ThinkProcessStatus;
import de.mhus.vance.brain.command.EngineCommand;
import de.mhus.vance.brain.command.EngineCommandHandler;
import de.mhus.vance.brain.command.EngineCommandResult;
import de.mhus.vance.brain.trillian.nature.TrillianNatureRegistry;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

/**
 * {@code //trillian <subcommand>} — direct control over the paired
 * Trillian worker, bypassing the LLM.
 *
 * <p>The {@code user_*} tools do the same things, but only when Control
 * is answering and picks the right one. This channel is for the human:
 * deterministic, free of tokens, and available while a turn is stuck —
 * which is when you most want to look or to stop something.
 *
 * <p><b>Why it does not run on the addressed lane.</b> Every subcommand
 * either reads or targets the <em>peer</em> process, never the Control
 * process it is addressed to. Mutations serialize on the peer's lane
 * (inside {@link TrillianInternalApi}); the Control lane is not involved
 * and must not be waited on — a stop that queues behind the turn it is
 * meant to interrupt is no stop.
 *
 * <p>Deliberately shares {@link TrillianInternalApi} with the
 * {@code user_*} tools: two entrances, one implementation. Anything else
 * drifts, and then you debug the controls instead of the thing.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TrillianCommandHandler implements EngineCommandHandler {

    private final TrillianInternalApi api;
    private final org.springframework.beans.factory.ObjectProvider<TrillianSessionBootstrapper> sessionBootstrapper;
    private final ThinkProcessService thinkProcessService;
    private final de.mhus.vance.shared.user.UserService userService;
    private final TrillianNatureRegistry natureRegistry;
    private final TrillianActivationGate activationGate;
    private final de.mhus.vance.shared.settings.SettingService settingService;

    @Override
    public String verb() {
        return "trillian";
    }

    @Override
    public boolean runsOnLane() {
        return false;
    }

    @Override
    public EngineCommandResult handle(ThinkProcessDocument process, EngineCommand command) {
        String[] head = splitFirstToken(argText(command));
        String sub = head[0].isEmpty() ? "info" : head[0].toLowerCase(Locale.ROOT);

        // Before anything builds or needs a working side: this is the switch
        // for exactly that, and it must answer while there is none.
        if (sub.equals("enabled") || sub.equals("enable") || sub.equals("disable")) {
            return enabled(process, sub);
        }

        // D1: fluid loop session — rebuild before resolving the peer.
        // Lazy on purpose: a constructor reference closes a bean cycle
        // (handler/engine -> bootstrapper -> ThinkEngineService -> engines).
        TrillianSessionBootstrapper bootstrapper = sessionBootstrapper.getIfAvailable();
        if (bootstrapper != null) {
            try {
                bootstrapper.ensureUserLoop(process);
            } catch (RuntimeException e) {
                log.warn("//trillian: ensuring the user-loop of id='{}' failed: {}", process.getId(), e.toString());
            }
        }
        Optional<ThinkProcessDocument> peerOpt = api.findPeer(process.getId());
        if (peerOpt.isEmpty()) {
            // A Trillian-Control whose loop is held back by a gate is still a
            // Trillian-Control; say why there is no working side.
            Object denied = thinkProcessService
                    .findById(process.getId())
                    .map(ThinkProcessDocument::getEngineParamOverrides)
                    .map(o -> o.get(TrillianSessionBootstrapper.PARAM_GATE_DENIED))
                    .orElse(null);
            if (denied != null && TrillianSessionBootstrapper.CONTROL_ENGINE_NAME.equals(process.getThinkEngine())) {
                return EngineCommandResult.error("The Trillian's working side is not running: " + denied);
            }
            return EngineCommandResult.error("No Trillian worker paired with this process — //trillian only works "
                    + "in a Trillian-Control session");
        }
        ThinkProcessDocument peer = peerOpt.get();

        String rest = head[1];
        return switch (sub) {
            case "info" -> info(process, peer);
            case "attr" -> attr(process, peer, rest);
            case "queue" -> queue(peer);
            case "task" -> task(process, peer, rest);
            case "stop" -> stop(peer);
            case "continue", "resume" -> resume(peer);
            case "clear" -> clear(peer, rest);
            default ->
                EngineCommandResult.error("unknown subcommand '" + sub
                        + "' (info | queue | task <description> | attr [set|del|clear] "
                        + "| enabled | enable | disable | stop | continue | clear [all])");
        };
    }

    /**
     * Shows or changes {@code trillian.enabled} for this one Trillian, in
     * its own hub.
     *
     * <p>{@code enable} removes the hub's entry instead of writing
     * {@code true}: the hub is the first layer of the cascade, and a
     * {@code true} there would override a switch an operator set for the
     * project or the tenant.
     */
    private EngineCommandResult enabled(ThinkProcessDocument control, String sub) {
        if (!TrillianSessionBootstrapper.CONTROL_ENGINE_NAME.equals(control.getThinkEngine())) {
            return EngineCommandResult.error("//trillian only works in a Trillian-Control session");
        }
        String account =
                java.util.Objects.toString(param(control, TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME), null);
        String tenant = control.getTenantId();
        String key = TrillianActivationGate.ENABLED_KEY;
        if (!sub.equals("enabled")) {
            if (account == null) {
                return EngineCommandResult.error("This Trillian has no home yet, so there is nothing to set on it. "
                        + key + " comes from the project or tenant setting.");
            }
            String hub = de.mhus.vance.shared.home.HomeBootstrapService.hubProjectName(account);
            if (sub.equals("disable")) {
                settingService.setBooleanValue(
                        tenant, de.mhus.vance.shared.settings.SettingService.SCOPE_PROJECT, hub, key, false);
            } else {
                settingService.delete(tenant, de.mhus.vance.shared.settings.SettingService.SCOPE_PROJECT, hub, key);
            }
        }
        boolean on = activationGate.loopsEnabled(tenant, account, control.getProjectId());
        if (on && sub.equals("enable")) {
            TrillianSessionBootstrapper bootstrapper = sessionBootstrapper.getIfAvailable();
            if (bootstrapper != null) {
                bootstrapper.ensureUserLoop(control);
            }
        }
        boolean running = api.findPeer(control.getId()).isPresent();
        StringBuilder message = new StringBuilder(key + " = " + on + ".");
        if (!on) {
            if (sub.equals("enable")) {
                message.append(" It is still switched off by the project or tenant setting.");
            } else if (running) {
                message.append(" The working side that is already running keeps going, schedules included; "
                        + "//trillian stop pauses it.");
            } else {
                message.append(" No working side is started.");
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", on);
        out.put("workerRunning", running);
        return EngineCommandResult.ok(message.toString(), out);
    }

    /**
     * The state you would otherwise reconstruct from the brain log:
     * which account the worker runs as, what it is doing, what it may
     * reach, and which workers are alive.
     */
    private EngineCommandResult info(ThinkProcessDocument control, ThinkProcessDocument peer) {
        TrillianInternalApi.PeerStateSnapshot snap = api.snapshotPeerState(peer);
        Map<String, Object> out = new LinkedHashMap<>();

        Map<String, Object> controlInfo = new LinkedHashMap<>();
        controlInfo.put("processId", control.getId());
        controlInfo.put("status", nameOf(control.getStatus()));
        controlInfo.put("sessionId", control.getSessionId());
        controlInfo.put("projectId", control.getProjectId());
        Object nature = param(control, TrillianSessionBootstrapper.PARAM_NATURE);
        controlInfo.put("nature", nature);
        // Resolved, not read: an unknown nature id falls back to void, and
        // the head axis of what actually runs is the one worth showing.
        controlInfo.put(
                "heads",
                natureRegistry
                                .resolve(nature == null ? null : nature.toString())
                                .multiHead()
                        ? "multi"
                        : "single");
        out.put("control", controlInfo);

        Map<String, Object> workerInfo = new LinkedHashMap<>();
        String account =
                java.util.Objects.toString(param(peer, TrillianSessionBootstrapper.PARAM_TRILLIAN_USER_NAME), null);
        workerInfo.put("account", account);
        // The name a human gave this worker. It lives on the account
        // title, so renaming it in the user editor is all it takes — the
        // account name itself never moves.
        workerInfo.put("displayName", displayNameOf(control.getTenantId(), account));
        workerInfo.put("processId", snap.processId());
        workerInfo.put("processName", snap.name());
        workerInfo.put("sessionId", peer.getSessionId());
        workerInfo.put("status", nameOf(snap.status()));
        workerInfo.put("pendingInbox", snap.pendingInboxCount());
        workerInfo.put("attributes", TrillianInternalApi.readAttributes(peer));
        out.put("worker", workerInfo);

        out.put("workers", spawnedWorkers(peer));
        return EngineCommandResult.ok(renderSummary(workerInfo, out), out);
    }

    /**
     * The worker's display name, or {@code null} when the account is
     * gone. Cosmetic: {@code //trillian info} is a debugging aid and must
     * still answer when the account lookup fails.
     */
    private @org.jspecify.annotations.Nullable String displayNameOf(
            String tenantId, @org.jspecify.annotations.Nullable String account) {
        if (account == null) {
            return null;
        }
        try {
            return userService
                    .findByTenantAndName(tenantId, account)
                    .map(de.mhus.vance.shared.user.UserDocument::getTitle)
                    .orElse(null);
        } catch (RuntimeException e) {
            log.debug("Trillian: could not read title of '{}': {}", account, e.toString());
            return null;
        }
    }

    /**
     * Live children in the worker's session, i.e. the per-task workers it
     * spawned. The worker loop itself is filtered out — it is already
     * reported as {@code worker}.
     */
    private List<Map<String, Object>> spawnedWorkers(ThinkProcessDocument peer) {
        List<Map<String, Object>> workers = new ArrayList<>();
        for (TrillianInternalApi.TaskWorkerSnapshot t : api.listTaskWorkers(peer)) {
            Map<String, Object> w = new LinkedHashMap<>();
            w.put("name", t.name());
            w.put("processId", t.processId());
            // The target project is what makes a cross-project spawn
            // visible — it differs from the worker session's own project.
            w.put("projectId", t.projectId());
            w.put("status", nameOf(t.status()));
            w.put("engine", t.engine());
            w.put("age", age(t.createdAt()));
            workers.add(w);
        }
        return workers;
    }

    /**
     * The queue itself, not just its depth. The inbox mixes unstarted
     * task requests with results the worker still has to report, and
     * which of the two is waiting changes what you should do about it.
     */
    private EngineCommandResult queue(ThinkProcessDocument peer) {
        List<TrillianInternalApi.PendingEntry> pending = api.listPending(peer.getId());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (TrillianInternalApi.PendingEntry e : pending) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("kind", e.taskEvent() == null ? "message" : e.taskEvent());
            row.put("taskId", e.taskId());
            row.put("description", abbreviate(e.description()));
            row.put("queued", age(e.queuedAt()));
            rows.add(row);
        }
        long requests = pending.stream()
                .filter(e -> TrillianInternalApi.TASK_EVENT_REQUEST.equals(e.taskEvent()))
                .count();
        return EngineCommandResult.ok(
                pending.size() + " queued (" + requests + " waiting task(s), " + (pending.size() - requests)
                        + " other)",
                Map.of("pending", rows));
    }

    /**
     * Queues a task without going through Control's LLM. Useful when the
     * wording is already settled — and the only way to exercise the
     * worker loop when the chat side is wedged or slow.
     */
    private EngineCommandResult task(ThinkProcessDocument control, ThinkProcessDocument peer, String description) {
        String desc = description.trim();
        if (desc.isEmpty()) {
            return EngineCommandResult.error("usage: //trillian task <description>");
        }
        Optional<String> taskId = api.enqueueTask(control.getId(), peer, desc);
        if (taskId.isEmpty()) {
            return EngineCommandResult.error("Failed to queue the task — see brain logs for detail");
        }
        return EngineCommandResult.ok("Queued (taskId=" + taskId.get() + ").", Map.of("taskId", taskId.get()));
    }

    /**
     * Reads and edits the worker's attributes — the same map the
     * {@code user_attr_*} tools write, through the same API, so a value
     * set by hand is indistinguishable from one Control set.
     *
     * <p>{@code set} takes the rest of the line as the value, so spaces
     * need no quoting: {@code //trillian attr set persona a dry Swabian}.
     */
    private EngineCommandResult attr(ThinkProcessDocument control, ThinkProcessDocument peer, String rest) {
        String[] head = splitFirstToken(rest);
        String sub = head[0].isEmpty() ? "list" : head[0].toLowerCase(Locale.ROOT);
        String args = head[1];
        return switch (sub) {
            case "list" -> listAttributes(peer);
            case "set" -> setAttribute(control, args);
            case "del", "delete", "remove" -> deleteAttribute(control, args);
            case "clear" -> clearAttributes(control);
            default ->
                EngineCommandResult.error(
                        "unknown attr subcommand '" + sub + "' (list | set <name> <value> | del <name> | clear)");
        };
    }

    private EngineCommandResult listAttributes(ThinkProcessDocument peer) {
        Map<String, Object> attributes = TrillianInternalApi.readAttributes(peer);
        String message = attributes.isEmpty()
                ? "No attributes set."
                : attributes.size() + " attribute(s): " + String.join(", ", attributes.keySet());
        return EngineCommandResult.ok(message, Map.of("attributes", attributes));
    }

    private EngineCommandResult setAttribute(ThinkProcessDocument control, String args) {
        String[] parts = splitFirstToken(args);
        String name = parts[0];
        String value = parts[1].trim();
        if (name.isEmpty() || value.isEmpty()) {
            return EngineCommandResult.error("usage: //trillian attr set <name> <value>");
        }
        if (!api.setPeerAttribute(control.getId(), name, value)) {
            return EngineCommandResult.error("Could not set '" + name + "' on the worker");
        }
        return EngineCommandResult.ok("Set " + name + " = " + abbreviate(value), Map.of("name", name, "value", value));
    }

    private EngineCommandResult deleteAttribute(ThinkProcessDocument control, String args) {
        String name = splitFirstToken(args)[0];
        if (name.isEmpty()) {
            return EngineCommandResult.error("usage: //trillian attr del <name>");
        }
        boolean removed = api.removePeerAttribute(control.getId(), name);
        return EngineCommandResult.ok(
                removed ? "Removed " + name + "." : "'" + name + "' was not set.", Map.of("removed", removed));
    }

    private EngineCommandResult clearAttributes(ThinkProcessDocument control) {
        int cleared = api.clearPeerAttributes(control.getId());
        if (cleared < 0) {
            return EngineCommandResult.error("No worker to clear attributes on");
        }
        return EngineCommandResult.ok("Cleared " + cleared + " attribute(s).", Map.of("cleared", cleared));
    }

    private EngineCommandResult stop(ThinkProcessDocument peer) {
        try {
            ThinkProcessStatus now = api.pausePeer(peer);
            return EngineCommandResult.ok(
                    "Worker '" + peer.getName() + "' is " + now
                            + ". Spawned workers keep running — //trillian info shows them.",
                    Map.of("status", nameOf(now)));
        } catch (RuntimeException e) {
            return EngineCommandResult.error("stop failed: " + e.getMessage());
        }
    }

    private EngineCommandResult resume(ThinkProcessDocument peer) {
        try {
            ThinkProcessStatus now = api.resumePeer(peer);
            return EngineCommandResult.ok(
                    "Worker '" + peer.getName() + "' is " + now + ".", Map.of("status", nameOf(now)));
        } catch (RuntimeException e) {
            return EngineCommandResult.error("continue failed: " + e.getMessage());
        }
    }

    /**
     * Drops waiting task requests. Result events stay unless {@code all}
     * is given: throwing those away loses work that already happened —
     * the loop never learns the outcome, and the task stays open for
     * good.
     */
    private EngineCommandResult clear(ThinkProcessDocument peer, String rest) {
        boolean all = "all".equalsIgnoreCase(rest.trim());
        TrillianInternalApi.ClearResult result = api.clearPending(peer.getId(), !all);
        String message = all
                ? "Dropped " + result.total() + " message(s) — the whole inbox, results included."
                : "Dropped " + result.taskRequests() + " waiting task(s); "
                        + "result events left in place (//trillian clear all drops those too).";
        return EngineCommandResult.ok(
                message,
                Map.of(
                        "dropped", result.total(),
                        "taskRequests", result.taskRequests(),
                        "other", result.other()));
    }

    private static @org.jspecify.annotations.Nullable String abbreviate(@org.jspecify.annotations.Nullable String s) {
        if (s == null) {
            return null;
        }
        String t = s.strip().replace('\n', ' ');
        return t.length() <= 80 ? t : t.substring(0, 77) + "...";
    }

    /** One line for the terminal; the structured value carries the rest. */
    private String renderSummary(Map<String, Object> worker, Map<String, Object> all) {
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> workers = (List<Map<String, Object>>) all.get("workers");
        @SuppressWarnings("unchecked")
        Map<String, Object> control = (Map<String, Object>) all.get("control");
        return "worker " + worker.get("account") + " " + worker.get("status")
                + ", inbox " + worker.get("pendingInbox")
                + ", " + workers.size() + " running task worker(s)"
                + ", " + control.get("heads") + "-headed";
    }

    private @org.jspecify.annotations.Nullable Object param(ThinkProcessDocument process, String key) {
        return process.getEngineParams() == null
                ? null
                : process.getEngineParams().get(key);
    }

    private static @org.jspecify.annotations.Nullable String nameOf(
            @org.jspecify.annotations.Nullable ThinkProcessStatus status) {
        return status == null ? null : status.name();
    }

    private static @org.jspecify.annotations.Nullable String age(@org.jspecify.annotations.Nullable Instant since) {
        if (since == null) {
            return null;
        }
        Duration d = Duration.between(since, Instant.now());
        if (d.toHours() > 0) {
            return d.toHours() + "h" + (d.toMinutesPart()) + "m";
        }
        if (d.toMinutes() > 0) {
            return d.toMinutes() + "m";
        }
        return Math.max(0, d.toSeconds()) + "s";
    }

    private static String argText(EngineCommand command) {
        Object text = command.args().get("text");
        return text == null ? "" : text.toString().trim();
    }

    private static String[] splitFirstToken(String s) {
        String t = s.trim();
        if (t.isEmpty()) {
            return new String[] {"", ""};
        }
        for (int i = 0; i < t.length(); i++) {
            if (Character.isWhitespace(t.charAt(i))) {
                return new String[] {t.substring(0, i), t.substring(i + 1).trim()};
            }
        }
        return new String[] {t, ""};
    }
}
