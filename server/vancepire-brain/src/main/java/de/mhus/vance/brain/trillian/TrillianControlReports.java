package de.mhus.vance.brain.trillian;

import de.mhus.vance.shared.thinkprocess.ThinkProcessDocument;
import de.mhus.vance.shared.thinkprocess.ThinkProcessService;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.Map;
import lombok.RequiredArgsConstructor;
import org.apache.commons.lang3.StringUtils;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

/**
 * The working side speaking up on its own: a report to Control that answers no task, for what a schedule, a goal or
 * a self-check turned up. Switched on by the recipe param {@code controlReport}.
 *
 * <p>What is worth reporting is said in the prompt. The code only stops a runaway loop, because every report costs a
 * Control turn: a generous cap per wake-up or new task, and never the same text twice in a row.
 */
@Component
@RequiredArgsConstructor
public class TrillianControlReports {

    public static final String PARAM_ENABLED = "controlReport";

    /** Loop engine param holding the two marks below. */
    static final String PARAM_STATE = "controlReports";

    static final String KEY_SENT = "sentThisRound";

    static final int MAX_PER_ROUND = 5;
    static final String KEY_LAST = "lastDigest";

    static final int MAX_CHARS = 1500;

    private final ThinkProcessService thinkProcessService;
    private final TrillianInternalApi api;

    public static boolean isEnabled(ThinkProcessDocument loop) {
        Map<String, Object> params = loop.getEngineParams();
        return params != null && Boolean.parseBoolean(String.valueOf(params.get(PARAM_ENABLED)));
    }

    /** A wake-up or a new task arrived: the count of reports starts again. */
    public void newRound(ThinkProcessDocument loop) {
        if (isEnabled(loop)) {
            thinkProcessService.setEngineParamEntry(loop.getId(), PARAM_STATE, KEY_SENT, null);
        }
    }

    /** Why nothing was sent, or {@code null} when the report is on its way to Control. */
    public @Nullable String report(String loopProcessId, String text) {
        ThinkProcessDocument loop = thinkProcessService.findById(loopProcessId).orElse(null);
        if (loop == null || !isEnabled(loop)) {
            return "Reports to Control are switched off for this Trillian.";
        }
        Map<?, ?> state = loop.getEngineParams().get(PARAM_STATE) instanceof Map<?, ?> m ? m : Map.of();
        int sent = state.get(KEY_SENT) instanceof Number n ? n.intValue() : 0;
        if (sent >= MAX_PER_ROUND) {
            return "Too many reports in this round. Keep the rest for the next one.";
        }
        String report = StringUtils.abbreviate(text.strip(), MAX_CHARS);
        String digest = digest(report);
        if (digest.equals(state.get(KEY_LAST))) {
            return "Control already has exactly this report.";
        }
        if (api.report(loopProcessId, report).isEmpty()) {
            return "The report could not be delivered to Control.";
        }
        thinkProcessService.setEngineParamEntry(loopProcessId, PARAM_STATE, KEY_SENT, sent + 1);
        thinkProcessService.setEngineParamEntry(loopProcessId, PARAM_STATE, KEY_LAST, digest);
        return null;
    }

    private static String digest(String text) {
        String normal = StringUtils.normalizeSpace(text).toLowerCase(Locale.ROOT);
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256").digest(normal.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
