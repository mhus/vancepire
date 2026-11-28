package de.mhus.vance.modellab;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

import org.jspecify.annotations.Nullable;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Single-shot prompt measurement against an Ollama-compatible endpoint.
 *
 * <p>Measures how many tokens a given message list plus tool manifest costs,
 * by reading {@code prompt_eval_count} from a request that generates exactly
 * one token ({@code num_predict=1}) — generation cost is irrelevant here, the
 * prompt is the subject.
 *
 * <p><b>Cache defeat.</b> Ollama does not re-evaluate a cached prompt prefix,
 * so a repeated measurement would report only the delta and understate the
 * true prompt size. Every request therefore carries a unique nonce at the very
 * front, which invalidates the shared prefix. The counter is <b>static</b>: a
 * per-instance one restarts at 1 for every {@code @Test} method, and several
 * of them measure the same payload (the 286-tool no-system scenario appears in
 * four), so the second run would hit the cache it was meant to defeat. The
 * cache lives in the server and does not care which JVM object asked.
 *
 * <p><b>The nonce must not add a message.</b> It is prepended to the content of
 * the existing first message rather than sent as its own {@code system}
 * message. An extra system message is not neutral: muse-glimmer renders the
 * whole tool manifest once per system message, so a nonce-as-system-message
 * doubles the measured tool cost — the instrument would manufacture the very
 * effect it is measuring. That cost a full round of wrong conclusions before it
 * was caught; see {@code planning/archive/model-context-inflation-lab.md}.
 */
public final class OllamaProbe {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** Unique per JVM, not per probe — see the class comment on cache defeat. */
    private static final AtomicLong NONCE = new AtomicLong();

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final String baseUrl;
    private final int numCtx;

    public OllamaProbe(String baseUrl, int numCtx) {
        this.baseUrl = baseUrl;
        this.numCtx = numCtx;
    }

    /** Outcome of one measurement — either a token count or the provider's refusal. */
    public record Result(int promptTokens, long millis, @Nullable String error) {
        public boolean ok() {
            return error == null;
        }
    }

    public Result measure(String model, List<Map<String, Object>> messages,
            @Nullable List<Map<String, Object>> tools) {
        String tag = "lab-nonce-" + NONCE.incrementAndGet() + "\n";
        List<Map<String, Object>> withNonce = new ArrayList<>();
        if (messages.isEmpty()) {
            withNonce.add(Map.of("role", "user", "content", tag));
        } else {
            Map<String, Object> first = new LinkedHashMap<>(messages.getFirst());
            Object content = first.get("content");
            first.put("content", tag + (content instanceof String s ? s : ""));
            withNonce.add(first);
            withNonce.addAll(messages.subList(1, messages.size()));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", withNonce);
        body.put("stream", false);
        body.put("think", false);
        body.put("options", Map.of("temperature", 0.0, "num_ctx", numCtx, "num_predict", 1));
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
        }

        long t0 = System.nanoTime();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/chat"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMinutes(15))
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (res.statusCode() != 200) {
                return new Result(-1, ms, "HTTP " + res.statusCode() + ": " + trim(res.body()));
            }
            JsonNode json = MAPPER.readTree(res.body());
            JsonNode err = json.get("error");
            if (err != null && !err.isNull()) {
                return new Result(-1, ms, trim(err.asString()));
            }
            JsonNode count = json.get("prompt_eval_count");
            if (count == null || count.isNull()) {
                return new Result(-1, ms, "no prompt_eval_count in response");
            }
            return new Result(count.asInt(), ms, null);
        } catch (Exception e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            return new Result(-1, ms, e.getClass().getSimpleName() + ": " + trim(e.getMessage()));
        }
    }

    /** A generated reply — what the model actually said, or the refusal. */
    public record Reply(String content, long millis, @Nullable String error) {
        public boolean ok() {
            return error == null;
        }
    }

    /**
     * Sends the messages and returns the generated text.
     *
     * <p>Separate from {@link #measure} because the two ask different
     * questions: {@code measure} wants the prompt token count and caps
     * generation at one token, this one needs the answer and therefore
     * has to let the model finish. Same cache-defeat nonce, same
     * temperature 0.
     */
    public Reply ask(String model, List<Map<String, Object>> messages, int maxTokens) {
        return askWithTools(model, messages, List.of(), maxTokens);
    }

    /**
     * As {@link #ask}, with a tool manifest attached. Separate entry
     * point because a manifest changes what is being measured: it is
     * the largest single block of the request and the thing an
     * adherence sweep varies.
     */
    public Reply askWithTools(String model, List<Map<String, Object>> messages,
            @Nullable List<Map<String, Object>> tools, int maxTokens) {
        String tag = "lab-nonce-" + NONCE.incrementAndGet() + "\n";
        List<Map<String, Object>> withNonce = new ArrayList<>();
        Map<String, Object> first = new LinkedHashMap<>(messages.getFirst());
        Object content = first.get("content");
        first.put("content", tag + (content instanceof String s ? s : ""));
        withNonce.add(first);
        withNonce.addAll(messages.subList(1, messages.size()));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("model", model);
        body.put("messages", withNonce);
        body.put("stream", false);
        // No `think: false` here, unlike measure(). Two reasons, both
        // learned the hard way: gpt-oss IGNORES the flag and reasons
        // anyway (measured: 1503 characters of thinking with the flag
        // set), and the reasoning is drawn from the SAME num_predict
        // budget as the answer. A budget that fits the answer but not
        // the reasoning yields an empty `content` — which a caller
        // counting "did it follow the rule" reads as a refusal. A whole
        // dilution sweep was scored that way before the replies were
        // printed. Give this method a budget with room for both.
        body.put("options",
                Map.of("temperature", 0.0, "num_ctx", numCtx, "num_predict", maxTokens));
        if (tools != null && !tools.isEmpty()) {
            body.put("tools", tools);
        }

        long t0 = System.nanoTime();
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(baseUrl + "/api/chat"))
                    .header("Content-Type", "application/json")
                    .timeout(Duration.ofMinutes(15))
                    .POST(HttpRequest.BodyPublishers.ofString(MAPPER.writeValueAsString(body)))
                    .build();
            HttpResponse<String> res = http.send(req, HttpResponse.BodyHandlers.ofString());
            long ms = (System.nanoTime() - t0) / 1_000_000;
            if (res.statusCode() != 200) {
                return new Reply("", ms, "HTTP " + res.statusCode() + ": " + trim(res.body()));
            }
            JsonNode json = MAPPER.readTree(res.body());
            JsonNode err = json.get("error");
            if (err != null && !err.isNull()) {
                return new Reply("", ms, trim(err.asString()));
            }
            JsonNode msg = json.path("message").path("content");
            String answer = msg.isNull() || msg.isMissingNode() ? "" : msg.asString("");
            if (answer.isEmpty()) {
                // Empty content with a non-empty thinking channel means the
                // budget ran out mid-reasoning. Report it as an error rather
                // than as "the model said nothing", so a caller cannot score
                // an exhausted budget as a failed instruction.
                JsonNode thinking = json.path("message").path("thinking");
                if (!thinking.isNull() && !thinking.isMissingNode()
                        && !thinking.asString("").isEmpty()) {
                    return new Reply("", ms, "budget exhausted while reasoning ("
                            + thinking.asString("").length() + " chars of thinking, "
                            + "no answer) — raise num_predict");
                }
            }
            return new Reply(answer, ms, null);
        } catch (Exception e) {
            long ms = (System.nanoTime() - t0) / 1_000_000;
            return new Reply("", ms, e.getClass().getSimpleName() + ": " + trim(e.getMessage()));
        }
    }

    private static String trim(@Nullable String s) {
        if (s == null) {
            return "";
        }
        String flat = s.replaceAll("\\s+", " ").trim();
        return flat.length() > 180 ? flat.substring(0, 180) + "…" : flat;
    }
}
