package de.mhus.vance.brain.prompt;

import de.mhus.vance.api.thinkprocess.ActiveInboxContext;
import de.mhus.vance.api.thinkprocess.BoundDocSelection;
import de.mhus.vance.api.thinkprocess.ProcessMode;
import de.mhus.vance.brain.ai.ModelInfo;
import de.mhus.vance.brain.ai.ModelSize;
import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/**
 * Builds the variable map handed to {@link PromptTemplateRenderer}.
 * Centralises the contract between Java callers (engines, recipe
 * loader) and template authors — the keys exposed here are the only
 * ones a recipe / engine prompt may rely on.
 *
 * <h2>Exposed variables</h2>
 * <ul>
 *   <li>{@code tier} — {@code "small"} / {@code "large"}, lowercase.
 *       Drives the primary size branch.</li>
 *   <li>{@code model} — resolved model name verbatim, e.g.
 *       {@code "claude-sonnet-4-6"}, {@code "gemini-2.5-flash"}.
 *       For regex matches via {@code matches} / {@code is matching()}.</li>
 *   <li>{@code provider} — lowercase provider key, e.g.
 *       {@code "anthropic"}, {@code "google"}, {@code "openai"}.</li>
 *   <li>{@code mode} — {@link ProcessMode} name, e.g. {@code "NORMAL"},
 *       {@code "EXPLORING"}, {@code "PLANNING"}, {@code "EXECUTING"}.</li>
 *   <li>{@code profile} — connection profile, e.g. {@code "foot"},
 *       {@code "web"}, {@code "default"}.</li>
 *   <li>{@code recipe} — current recipe name.</li>
 *   <li>{@code engine} — engine name backing the recipe.</li>
 *   <li>{@code lang} — chat language code, e.g. {@code "de"},
 *       {@code "en"}. Empty until the language-settings work lands
 *       (see {@code instructions/_todo-0.3.0.md}).</li>
 *   <li>{@code params} — the merged recipe params map (read-only),
 *       so templates can read e.g. {@code {{ params.maxIterations }}}.</li>
 *   <li>{@code runnerAvailable} — {@code true} when the project has a runner.
 *       Set by {@link #withRunner}; a property of the project.</li>
 *   <li>{@code has_tool} — map of the tool names in this turn's manifest,
 *       e.g. {@code {% if has_tool.doc_write %}}. Set by
 *       {@link #withAvailableTools}. Gates tool-specific prompt text on
 *       the tool being callable, because instructions that don't match
 *       the available tool set make the model invent calls.</li>
 * </ul>
 *
 * <p>Unset values default to empty strings via the renderer's lenient
 * mode — a template referencing {@code {{ lang }}} on a process where
 * {@code lang} hasn't been wired yet renders the empty string, not a
 * runtime error.
 *
 * <p>Builder is non-thread-safe and scoped to a single render. Calling
 * {@link #build()} more than once is fine — each call returns a fresh
 * immutable snapshot of the current state, so an engine can extract a
 * base context, render addon fragments against it, set
 * {@link #addonSections(String)} on the same builder and build again.
 */
public final class PromptContextBuilder {

    private static final System.Logger log = System.getLogger(PromptContextBuilder.class.getName());

    /**
     * What an identifier the brain issued looks like: a Mongo ObjectId, a UUID,
     * a generated message id. Used for the {@code activeInbox} ids, which are
     * the only client-supplied values in this map that a template renders into
     * a system-prompt sentence unwrapped.
     */
    private static final Pattern ID_SHAPE = Pattern.compile("[A-Za-z0-9_-]{1,64}");

    private final Map<String, Object> map = new LinkedHashMap<>();

    private PromptContextBuilder() {}

    public static PromptContextBuilder create() {
        return new PromptContextBuilder();
    }

    /**
     * Convenience factory used by engines: pulls
     * {@code recipe / mode / profile / params} from the process and
     * {@code tier / model / provider} from the resolved model. Caller
     * still adds {@code engine} (each engine has its own {@code NAME}
     * constant) and any tenant-specific extras like {@code lang}.
     *
     * <p>{@code modelInfo} may be {@code null} when the engine couldn't
     * resolve the model (e.g. catalog miss); the tier/model/provider
     * fields then stay unset and templates that reference them render
     * empty in lenient mode.
     */
    public static PromptContextBuilder forProcess(ThinkProcessDocument process, @Nullable ModelInfo modelInfo) {
        PromptContextBuilder b = new PromptContextBuilder();
        if (process != null) {
            b.recipe(process.getRecipeName());
            b.mode(process.getMode());
            b.profile(process.getConnectionProfile());
            b.params(process.getEngineParams());
        }
        if (modelInfo != null) {
            b.tier(modelInfo.size());
            b.model(modelInfo.modelName());
            b.provider(modelInfo.provider());
        }
        return b;
    }

    public PromptContextBuilder tier(@Nullable ModelSize size) {
        if (size != null) map.put("tier", size.name().toLowerCase());
        return this;
    }

    public PromptContextBuilder tier(@Nullable String tier) {
        if (tier != null && !tier.isBlank()) map.put("tier", tier.toLowerCase());
        return this;
    }

    public PromptContextBuilder model(@Nullable String model) {
        if (model != null && !model.isBlank()) map.put("model", model);
        return this;
    }

    public PromptContextBuilder provider(@Nullable String provider) {
        if (provider != null && !provider.isBlank()) {
            map.put("provider", provider.toLowerCase());
        }
        return this;
    }

    public PromptContextBuilder mode(@Nullable ProcessMode mode) {
        if (mode != null) map.put("mode", mode.name());
        return this;
    }

    public PromptContextBuilder mode(@Nullable String mode) {
        if (mode != null && !mode.isBlank()) map.put("mode", mode);
        return this;
    }

    public PromptContextBuilder profile(@Nullable String profile) {
        if (profile != null && !profile.isBlank()) map.put("profile", profile);
        return this;
    }

    public PromptContextBuilder recipe(@Nullable String recipe) {
        if (recipe != null && !recipe.isBlank()) map.put("recipe", recipe);
        return this;
    }

    public PromptContextBuilder engine(@Nullable String engine) {
        if (engine != null && !engine.isBlank()) map.put("engine", engine);
        return this;
    }

    public PromptContextBuilder lang(@Nullable String lang) {
        if (lang != null && !lang.isBlank()) map.put("lang", lang);
        return this;
    }

    /**
     * Voice-mode flag for the current turn — {@code true} when the
     * client expected a TTS-friendly reply for the most recent
     * USER_CHAT_INPUT in the drain-batch (speaker / talk-mode on).
     * Engines render a {@code {% if voiceMode %}} block in their
     * system prompt accordingly. See {@code specification/public/voice-mode.md}.
     *
     * <p>Per-turn, never persisted. Default {@code false} when the
     * setter is not called.
     */
    public PromptContextBuilder voiceMode(boolean voiceMode) {
        map.put("voiceMode", voiceMode);
        return this;
    }

    /**
     * Inbox hint for the current turn — which thread the reader has open beside
     * the chat, and which contribution they picked. Exposed as the Pebble
     * variable {@code activeInbox} with keys {@code threadId} and
     * {@code messageId}; guard with {@code {% if activeInbox is not null %}}
     * (a bare {@code {% if <map> %}} is rejected by Pebble).
     *
     * <p>Only ids travel — the thread is read with {@code thread_get}; the
     * wording lives in the prompt templates, where prompt wording belongs.
     *
     * <p>Per-turn, never persisted beyond the pending message.
     *
     * <p><b>Both values are checked against the id shape here, and this is the
     * only place that can.</b> They arrive from a client frame that reaches the
     * engine through {@code objectMapper.convertValue} — no bean validation runs
     * on that path, so the constraints on {@link ActiveInboxContext} are
     * documentation, not a gate. And unlike every other piece of foreign text in
     * a prompt, this one is not wrapped or marked: the template renders it as
     * part of a system-prompt sentence. In a multi-user session that means one
     * participant's frame would otherwise decide what the shared session's
     * system prompt says.
     *
     * <p>A value that is not id-shaped drops the whole hint rather than being
     * escaped or truncated: the ids exist to be handed to {@code thread_get},
     * and one that cannot be a thread id is not a reference we should resolve.
     * Absent is a state the templates already handle.
     */
    public PromptContextBuilder activeInbox(@Nullable ActiveInboxContext activeInbox) {
        if (activeInbox == null || !isIdShaped(activeInbox.getThreadId())) {
            if (activeInbox != null) {
                log.log(System.Logger.Level.TRACE, "activeInbox dropped — threadId is not id-shaped");
            }
            return this;
        }
        Map<String, Object> view = new LinkedHashMap<>();
        view.put("threadId", activeInbox.getThreadId());
        String messageId = activeInbox.getMessageId();
        if (messageId != null && !messageId.isBlank()) {
            // A bad messageId costs the message, not the thread: the reader does
            // have the thread open, and that half of the reference is still true.
            if (isIdShaped(messageId)) {
                view.put("messageId", messageId);
            } else {
                log.log(System.Logger.Level.TRACE, "activeInbox.messageId dropped — not id-shaped");
            }
        }
        map.put("activeInbox", view);
        return this;
    }

    /**
     * Whether {@code raw} could be an identifier the brain issued — a Mongo
     * ObjectId, a UUID, a generated message id. Deliberately a whitelist: the
     * question is not "does it contain something dangerous" (an unanswerable
     * question about prompt text) but "is it one of ours".
     */
    private static boolean isIdShaped(@Nullable String raw) {
        return raw != null && !raw.isBlank() && ID_SHAPE.matcher(raw).matches();
    }

    /**
     * Multi-user collaboration mode for the current turn — {@code true}
     * when the session has {@code allowMultipleClients} <em>and</em>
     * more than one client is currently bound (so the agent must
     * disambiguate participants and only respond when addressed). See
     * {@code planning/archive/multi-user-sessions.md} §5.
     *
     * <p>Per-turn — never persisted on the process. Default {@code false}.
     */
    public PromptContextBuilder collabActive(boolean collabActive) {
        map.put("collabActive", collabActive);
        return this;
    }

    /**
     * Display names of every participant currently bound to the
     * session — rendered into the prompt as the {@code participants}
     * variable when {@code collabActive} is true. Falls back to user
     * ids if the display name was not captured at register time.
     */
    public PromptContextBuilder participants(java.util.@Nullable List<String> participants) {
        if (participants != null && !participants.isEmpty()) {
            map.put("participants", java.util.List.copyOf(participants));
        }
        return this;
    }

    /**
     * Display name of the participant whose USER turn drove this
     * drain-batch — rendered into the prompt as
     * {@code mentionedBy}. Lets the agent address the right person
     * by name in its reply. {@code null} for autonomous wake paths
     * (Auto-Wakeup, tool results) and for legacy turns.
     */
    public PromptContextBuilder mentionedBy(@Nullable String displayName) {
        if (displayName != null && !displayName.isBlank()) {
            map.put("mentionedBy", displayName);
        }
        return this;
    }

    /**
     * Cortex-mode flag for the current turn — {@code true} when a
     * Cortex-view client is currently bound to this session (the
     * client-tool registry contains tools labelled {@code "cortex"}).
     * Engines render a {@code {% if cortexMode %}} block in their
     * system prompt to tell the LLM the {@code cortex_*} tools are
     * available. The document the user is working on arrives inlined
     * with the steer ({@code ProcessSteerRequest.boundDocumentId}), so
     * the prompt no longer carries a bound-doc path/mime.
     *
     * <p>Per-turn — never persisted on the process. Default
     * {@code false} when the setter is not called. See
     * {@link de.mhus.vance.brain.tools.client.CortexPromptResolver}.
     */
    public PromptContextBuilder cortexMode(boolean cortexMode) {
        map.put("cortexMode", cortexMode);
        return this;
    }

    /**
     * Per-turn Cortex "bound file" — the path of the document the user
     * bound to the chat, resolved fresh this turn from the id that rode
     * in with the steer (never persisted). Sets {@code {{ cortexBoundDocPath }}}
     * so the prompt can tell the model which file "this file" means; the
     * model reads the content on demand with {@code doc_read}. Unset when
     * nothing is bound.
     */
    public PromptContextBuilder cortexBoundDoc(@Nullable String path) {
        if (path != null && !path.isBlank()) map.put("cortexBoundDocPath", path);
        return this;
    }

    /**
     * Per-turn Cortex selection range inside the bound document
     * ({@code from}..{@code to} character offsets). Exposed as
     * {@code {{ cortexBoundDocSelection }}} (a {@code "from:to"} string)
     * so the prompt can tell the model a selection exists; the model
     * reads its text on demand via {@code doc_get_selection}. Unset when
     * nothing is selected.
     */
    public PromptContextBuilder cortexBoundDocSelection(@Nullable BoundDocSelection sel) {
        if (sel != null) map.put("cortexBoundDocSelection", sel.getFrom() + ":" + sel.getTo());
        return this;
    }

    /**
     * Pre-rendered profile-block append text — exposed to recipe
     * templates as {@code {{ profileAppend }}} so the author can place
     * it at any position in the prompt body. Normally set by
     * {@link de.mhus.vance.brain.thinkengine.SystemPrompts#compose}, not
     * by engines directly. See {@code planning/archive/prompt-inlining.md} §3.
     */
    public PromptContextBuilder profileAppend(@Nullable String profileAppend) {
        if (profileAppend != null) map.put("profileAppend", profileAppend);
        return this;
    }

    /**
     * Pre-rendered Markdown block holding all addon-supplied prompt
     * fragments that apply to the current engine — exposed to engine
     * default and recipe override templates as {@code {{ addonSections }}}.
     * Normally set by {@link de.mhus.vance.brain.thinkengine.SystemPrompts#compose}
     * from {@link AddonPromptFragmentRegistry} output; engines whose
     * render path bypasses {@code SystemPrompts.compose} may set the
     * value here directly.
     *
     * <p>When the template references the variable it controls the
     * position; otherwise {@code SystemPrompts.compose} auto-appends the
     * block at the end of the rendered engine default. See
     * {@code specification/public/prompts-and-manuals.md} for the addon-fragment
     * convention.
     */
    public PromptContextBuilder addonSections(@Nullable String addonSections) {
        if (addonSections != null) map.put("addonSections", addonSections);
        return this;
    }

    /**
     * Exposes {@code runnerAvailable}: the project has a runner, a second place
     * {@code file_*} / {@code exec_*} can run (select it with
     * {@code work_target_set(kind="RUNNER")}). Set only when {@code true}; unset is falsy in templates.
     */
    public PromptContextBuilder withRunner(boolean runnerAvailable) {
        if (runnerAvailable) map.put("runnerAvailable", Boolean.TRUE);
        return this;
    }

    private static final Pattern SAFE_TYPE = Pattern.compile("[a-z0-9_]+");

    /**
     * Exposes the tool names available to the LLM <em>this turn</em> as
     * {@code has_tool}, so a template can gate tool-specific text on the
     * tool actually being there:
     * {@code {% if has_tool.doc_write %} … {% endif %}}.
     *
     * <p><b>Why this exists.</b> A prompt paragraph that explains a tool
     * the current manifest does not contain is worse than wasted tokens —
     * instructions that do not match the available tool set make the model
     * invent calls and results, which is exactly what the
     * {@code anti-hallucination} and {@code phantom-tool-result} benchmark
     * categories measure. Recipes restrict tools and the tool-surface
     * budget demotes whole families to deferred, so "the tool is always
     * there" is not an assumption a shared prompt section may make.
     *
     * <p><b>Pass {@code primary()}, not {@code allowed()}.</b> The gate
     * answers "can the model call this right now": a deferred tool is
     * discoverable but not in the manifest, and text about it would be the
     * very mismatch this method exists to prevent.
     *
     * <p><b>A map, not a set.</b> Template bodies are untrusted documents
     * and run under a deny-all {@code MethodAccessValidator} — map lookup
     * is plain member access and always works, while a collection operator
     * is the more fragile construct to rely on. A missing key renders as
     * the empty string in lenient mode, which is falsy in Pebble, so
     * {@code has_tool.whatever} on an unset tool is a clean "no".
     *
     * <p>Names are filtered to {@code [a-z0-9_]} for the same reason
     * a tool name reaching the
     * context unchecked could otherwise shadow another variable.
     */
    public PromptContextBuilder withAvailableTools(@Nullable Set<String> toolNames) {
        if (toolNames == null || toolNames.isEmpty()) return this;
        Map<String, Object> flags = new LinkedHashMap<>();
        for (String raw : toolNames) {
            if (raw == null || raw.isBlank()) continue;
            String normalised = raw.toLowerCase(Locale.ROOT);
            if (!SAFE_TYPE.matcher(normalised).matches()) continue;
            flags.put(normalised, Boolean.TRUE);
        }
        if (!flags.isEmpty()) {
            map.put("has_tool", flags);
        }
        return this;
    }

    public PromptContextBuilder params(@Nullable Map<String, Object> params) {
        if (params != null && !params.isEmpty()) {
            // Defensive copy — recipe params can be mutated by other
            // consumers in the same turn (lane scheduler, progress
            // emitter), and we don't want a template render to see
            // half-updated state.
            map.put("params", new HashMap<>(params));
        }
        return this;
    }

    /**
     * Set a single top-level template variable. Engines call this for
     * one-off context values that aren't covered by the dedicated
     * setters above (e.g. Zaphod's {@code rounds} / {@code consensusReached}
     * for the synthesizer prompt). Overwrites if the key already
     * exists.
     */
    public PromptContextBuilder var(String key, @Nullable Object value) {
        map.put(key, value);
        return this;
    }

    public Map<String, Object> build() {
        return Map.copyOf(map);
    }

    /**
     * Read-only accessor used by {@link de.mhus.vance.brain.thinkengine.SystemPromptComposer}
     * to pull the {@code engine} name (and similar already-set values)
     * out of an in-progress builder without forcing the caller to pass
     * the engine name twice. Returns {@code null} when the key is
     * unset. Not part of the template-author contract — engines and
     * the composer are the only intended callers.
     */
    public @Nullable Object peek(String key) {
        return map.get(key);
    }
}
