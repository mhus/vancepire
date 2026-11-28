package de.mhus.vance.toolpack.mail;

import jakarta.mail.Address;
import jakarta.mail.FetchProfile;
import jakarta.mail.Flags;
import jakarta.mail.Folder;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Part;
import jakarta.mail.Session;
import jakarta.mail.Store;
import jakarta.mail.internet.MimeMultipart;
import jakarta.mail.search.AndTerm;
import jakarta.mail.search.FlagTerm;
import jakarta.mail.search.MessageIDTerm;
import jakarta.mail.search.ReceivedDateTerm;
import jakarta.mail.search.SearchTerm;
import java.io.IOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import lombok.extern.slf4j.Slf4j;
import org.jsoup.Jsoup;
import org.jsoup.nodes.Document;
import org.jsoup.nodes.Element;
import org.jsoup.nodes.Node;
import org.jsoup.nodes.TextNode;
import org.jsoup.select.NodeTraversor;
import org.jsoup.select.NodeVisitor;
import org.jspecify.annotations.Nullable;

/**
 * Thin Jakarta-Mail wrapper around a single IMAP store. Builds a fresh
 * {@link Store} per operation — IMAP servers are cheap to reconnect to
 * and connection lifetime across LLM turns is a hassle (timeouts,
 * folder-state, server-side session limits). Pool can be added later
 * if profiling shows it's worth it.
 *
 * <p>Read surface: {@link #listFolders}, {@link #listMessages},
 * {@link #getMessage}.
 *
 * <p>Write surface (only invoked when the pack's {@code readonly} flag
 * is false): {@link #setSeen}, {@link #setFlagged}, {@link #moveMessage},
 * {@link #deleteMessage}. Move and soft-delete use the standard
 * {@code COPY + \Deleted + EXPUNGE} pattern — works on every IMAP
 * server without depending on the MOVE extension (RFC 6851).
 */
@Slf4j
public final class ImapClient {

    private final ImapConfig config;

    public ImapClient(ImapConfig config) {
        this.config = config;
    }

    /**
     * Top-level folder names visible to the configured user. Hidden /
     * system folders (Trash, Spam, …) are returned verbatim — let the
     * caller filter if needed.
     */
    public List<String> listFolders() {
        return withStore(store -> {
            Folder root = store.getDefaultFolder();
            Folder[] folders = root.list("*");
            List<String> names = new ArrayList<>(folders.length);
            for (Folder f : folders) {
                names.add(f.getFullName());
            }
            return names;
        });
    }

    /**
     * Header summaries (no body) for messages in {@code folderName}.
     * {@code limit} caps the result; {@code unreadOnly} filters to
     * unseen-only; {@code since} restricts to messages received at or
     * after the given instant.
     */
    public List<Map<String, Object>> listMessages(
            @Nullable String folderName, int limit, boolean unreadOnly, @Nullable Instant since) {
        String fname = folderName == null || folderName.isBlank() ? config.defaultFolder() : folderName;
        int cap = Math.max(1, Math.min(limit, 500));
        return withStore(store -> {
            Folder folder = store.getFolder(fname);
            if (!folder.exists()) {
                throw new IllegalArgumentException("Folder not found: " + fname);
            }
            folder.open(Folder.READ_ONLY);
            try {
                SearchTerm term = buildSearchTerm(unreadOnly, since);
                Message[] msgs = term == null ? folder.getMessages() : folder.search(term);

                // Newest first — IMAP returns ascending by default.
                Message[] window = pickLast(msgs, cap);

                FetchProfile fp = new FetchProfile();
                fp.add(FetchProfile.Item.ENVELOPE);
                fp.add(FetchProfile.Item.FLAGS);
                folder.fetch(window, fp);

                List<Map<String, Object>> out = new ArrayList<>(window.length);
                for (Message m : window) {
                    out.add(headerSummary(m));
                }
                return out;
            } finally {
                try {
                    folder.close(false);
                } catch (MessagingException ignored) {
                    /* swallow */
                }
            }
        });
    }

    /**
     * Full envelope + body for one message, identified by 1-based folder
     * index OR by Message-ID header (when the value starts with
     * {@code <} or is non-numeric).
     */
    public Map<String, Object> getMessage(@Nullable String folderName, String messageRef) {
        if (messageRef == null || messageRef.isBlank()) {
            throw new IllegalArgumentException("messageRef is required");
        }
        String fname = folderName == null || folderName.isBlank() ? config.defaultFolder() : folderName;
        return withStore(store -> {
            Folder folder = store.getFolder(fname);
            if (!folder.exists()) {
                throw new IllegalArgumentException("Folder not found: " + fname);
            }
            folder.open(Folder.READ_ONLY);
            try {
                Message hit = resolveMessage(folder, messageRef);
                if (hit == null) {
                    throw new IllegalArgumentException("Message not found: " + messageRef);
                }
                Map<String, Object> out = new LinkedHashMap<>(headerSummary(hit));
                out.put("body", extractBody(hit));
                return out;
            } finally {
                try {
                    folder.close(false);
                } catch (MessagingException ignored) {
                    /* swallow */
                }
            }
        });
    }

    /**
     * Set or unset the {@code \Seen} flag on a single message. Returns
     * the updated header summary.
     */
    public Map<String, Object> setSeen(@Nullable String folderName, String messageRef, boolean seen) {
        return mutateOne(folderName, messageRef, (folder, msg) -> {
            msg.setFlag(Flags.Flag.SEEN, seen);
            return headerSummary(msg);
        });
    }

    /**
     * Set or unset the {@code \Flagged} flag (star/important) on a
     * single message. Returns the updated header summary.
     */
    public Map<String, Object> setFlagged(@Nullable String folderName, String messageRef, boolean flagged) {
        return mutateOne(folderName, messageRef, (folder, msg) -> {
            msg.setFlag(Flags.Flag.FLAGGED, flagged);
            return headerSummary(msg);
        });
    }

    /**
     * Move a message to {@code targetFolderName}. Uses the RFC-6851 IMAP
     * MOVE extension via {@link org.eclipse.angus.mail.imap.IMAPFolder#moveMessages}
     * when available (Zoho, Gmail, Dovecot, ...). Falls back to the
     * portable COPY + \Deleted + EXPUNGE sequence for stores that don't
     * support MOVE. {@code targetFolderName} must exist.
     *
     * <p>The fallback's {@code setFlag} step swallows
     * {@link jakarta.mail.MessageRemovedException} — some servers
     * implement {@code copyMessages} with an implicit move on the source
     * (effectively the MOVE extension under the hood, even when the
     * IMAP CAPABILITY response doesn't advertise it). When that
     * happens, the message is already gone after the copy, and the
     * "remove" step is a no-op rather than an error.
     */
    public Map<String, Object> moveMessage(@Nullable String folderName, String messageRef, String targetFolderName) {
        if (targetFolderName == null || targetFolderName.isBlank()) {
            throw new IllegalArgumentException("targetFolder is required");
        }
        String fname = folderName == null || folderName.isBlank() ? config.defaultFolder() : folderName;
        return withStore(store -> {
            Folder source = store.getFolder(fname);
            if (!source.exists()) {
                throw new IllegalArgumentException("Folder not found: " + fname);
            }
            Folder target = store.getFolder(targetFolderName);
            if (!target.exists()) {
                throw new IllegalArgumentException("Target folder not found: " + targetFolderName);
            }
            source.open(Folder.READ_WRITE);
            try {
                Message hit = resolveMessage(source, messageRef);
                if (hit == null) {
                    throw new IllegalArgumentException("Message not found: " + messageRef);
                }
                Map<String, Object> summary = new LinkedHashMap<>(headerSummary(hit));
                Message[] batch = new Message[] {hit};
                if (source instanceof org.eclipse.angus.mail.imap.IMAPFolder imapSource) {
                    // Atomic MOVE (RFC 6851) when the server advertises it
                    // — Zoho, Gmail, modern Dovecot etc. No expunge needed.
                    imapSource.moveMessages(batch, target);
                } else {
                    // Portable fallback: COPY then mark + expunge.
                    source.copyMessages(batch, target);
                    try {
                        hit.setFlag(Flags.Flag.DELETED, true);
                    } catch (jakarta.mail.MessageRemovedException alreadyGone) {
                        // Server's copyMessages already removed the source —
                        // treat as success.
                    }
                    try {
                        source.expunge();
                    } catch (MessagingException expungeIgnored) {
                        // Expunge failure is non-critical when DELETED is set
                        // (or when the server already moved the row).
                    }
                }
                summary.put("movedTo", targetFolderName);
                return summary;
            } finally {
                try {
                    source.close(true);
                } catch (MessagingException ignored) {
                    /* swallow */
                }
            }
        });
    }

    /**
     * Triage-optimised body view. Returns the envelope plus a
     * plain-text rendering of the body (HTML is stripped via jsoup —
     * {@code <style>}/{@code <script>} blocks gone, inline images
     * dropped, block tags broken with newlines). The text is truncated
     * to {@code maxBytesOverride} (or the pack's {@code bodyMaxBytes}
     * when negative) with a {@code [...truncated N chars]} marker.
     *
     * <p>Use this for "is this worth reading" decisions; use
     * {@link #getMessage} when you need the raw body (e.g. link
     * extraction, HTML-aware processing).
     */
    public Map<String, Object> previewMessage(@Nullable String folderName, String messageRef, int maxBytesOverride) {
        if (messageRef == null || messageRef.isBlank()) {
            throw new IllegalArgumentException("messageRef is required");
        }
        int limit = maxBytesOverride >= 0 ? maxBytesOverride : config.bodyMaxBytes();
        String fname = folderName == null || folderName.isBlank() ? config.defaultFolder() : folderName;
        return withStore(store -> {
            Folder folder = store.getFolder(fname);
            if (!folder.exists()) {
                throw new IllegalArgumentException("Folder not found: " + fname);
            }
            folder.open(Folder.READ_ONLY);
            try {
                Message hit = resolveMessage(folder, messageRef);
                if (hit == null) {
                    throw new IllegalArgumentException("Message not found: " + messageRef);
                }
                Map<String, Object> out = new LinkedHashMap<>(headerSummary(hit));
                String raw = extractBody(hit);
                boolean wasHtml = looksLikeHtml(hit, raw);
                String stripped = wasHtml ? htmlToText(raw) : raw;
                int originalLen = stripped.length();
                String capped = truncate(stripped, limit);
                out.put("body", capped);
                out.put("bodyOriginalChars", originalLen);
                out.put("bodyTruncated", capped.length() < originalLen);
                out.put("bodyStrippedFromHtml", wasHtml);
                return out;
            } finally {
                try {
                    folder.close(false);
                } catch (MessagingException ignored) {
                    /* swallow */
                }
            }
        });
    }

    /**
     * Delete a message. {@code hard=false} (default at the tool layer)
     * moves the message to the configured trash folder; {@code hard=true}
     * sets {@code \Deleted} on the source and expunges immediately
     * (irreversible).
     */
    public Map<String, Object> deleteMessage(@Nullable String folderName, String messageRef, boolean hard) {
        if (!hard) {
            return moveMessage(folderName, messageRef, config.trashFolder());
        }
        return mutateOne(folderName, messageRef, (folder, msg) -> {
            Map<String, Object> summary = new LinkedHashMap<>(headerSummary(msg));
            msg.setFlag(Flags.Flag.DELETED, true);
            folder.expunge();
            summary.put("deleted", true);
            return summary;
        });
    }

    // ──────────────────── Internals ────────────────────

    @FunctionalInterface
    private interface MessageOp<T> {
        T apply(Folder folder, Message msg) throws MessagingException, IOException;
    }

    private <T> T mutateOne(@Nullable String folderName, String messageRef, MessageOp<T> op) {
        if (messageRef == null || messageRef.isBlank()) {
            throw new IllegalArgumentException("messageRef is required");
        }
        String fname = folderName == null || folderName.isBlank() ? config.defaultFolder() : folderName;
        return withStore(store -> {
            Folder folder = store.getFolder(fname);
            if (!folder.exists()) {
                throw new IllegalArgumentException("Folder not found: " + fname);
            }
            folder.open(Folder.READ_WRITE);
            try {
                Message hit = resolveMessage(folder, messageRef);
                if (hit == null) {
                    throw new IllegalArgumentException("Message not found: " + messageRef);
                }
                return op.apply(folder, hit);
            } finally {
                try {
                    folder.close(true);
                } catch (MessagingException ignored) {
                    /* swallow */
                }
            }
        });
    }

    /** Resolve a message by numeric folder index (1-based) or by Message-ID. */
    private static @Nullable Message resolveMessage(Folder folder, String ref) throws MessagingException {
        // Numeric → 1-based folder index.
        try {
            int idx = Integer.parseInt(ref.trim());
            int count = folder.getMessageCount();
            if (idx < 1 || idx > count) return null;
            return folder.getMessage(idx);
        } catch (NumberFormatException ignored) {
            // fall through to Message-ID lookup
        }
        // Message-ID lookup via server-side SEARCH instead of iterating
        // folder.getMessages(). The manual scan would trip
        // MessageRemovedException on \Deleted-flagged-but-not-yet-expunged
        // rows that linger after a half-failed previous move. SEARCH is
        // also one IMAP round-trip vs. N FETCHes.
        Message[] hits = folder.search(new MessageIDTerm(ref.trim()));
        if (hits == null || hits.length == 0) return null;
        // Skip any expunged hits that may still appear in the search
        // result; pick the first live one.
        for (Message m : hits) {
            if (!m.isExpunged()) return m;
        }
        return null;
    }

    private static Map<String, Object> headerSummary(Message m) throws MessagingException {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("messageNumber", m.getMessageNumber());
        String[] ids = m.getHeader("Message-ID");
        row.put("messageId", ids != null && ids.length > 0 ? ids[0] : null);
        row.put("subject", m.getSubject());
        row.put("from", joinAddresses(m.getFrom()));
        row.put("to", joinAddresses(m.getRecipients(Message.RecipientType.TO)));
        Address[] cc = m.getRecipients(Message.RecipientType.CC);
        if (cc != null && cc.length > 0) row.put("cc", joinAddresses(cc));
        Date sent = m.getSentDate();
        if (sent != null) row.put("sentAt", sent.toInstant().toString());
        Date received = m.getReceivedDate();
        if (received != null) row.put("receivedAt", received.toInstant().toString());
        row.put("seen", m.isSet(Flags.Flag.SEEN));
        return row;
    }

    private static String joinAddresses(@Nullable Address[] addrs) {
        if (addrs == null || addrs.length == 0) return "";
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < addrs.length; i++) {
            if (i > 0) sb.append(", ");
            sb.append(addrs[i].toString());
        }
        return sb.toString();
    }

    /**
     * Best-effort body extraction. For multipart messages, the first
     * {@code text/plain} part wins; falls back to the first {@code text/html}.
     * Returns an empty string when no text part is present (e.g. pure
     * attachment messages).
     */
    private static String extractBody(Part part) throws MessagingException, IOException {
        if (part.isMimeType("text/plain")) {
            Object content = part.getContent();
            return content == null ? "" : content.toString();
        }
        if (part.isMimeType("multipart/*")) {
            MimeMultipart mp = (MimeMultipart) part.getContent();
            // Two passes: prefer text/plain, then text/html.
            for (int i = 0; i < mp.getCount(); i++) {
                Part sub = mp.getBodyPart(i);
                if (sub.isMimeType("text/plain")) return extractBody(sub);
            }
            for (int i = 0; i < mp.getCount(); i++) {
                Part sub = mp.getBodyPart(i);
                if (sub.isMimeType("text/html")) return extractBody(sub);
            }
        }
        if (part.isMimeType("text/html")) {
            Object content = part.getContent();
            return content == null ? "" : content.toString();
        }
        return "";
    }

    /**
     * Strip HTML to plain text. Drops {@code <style>}, {@code <script>}
     * and {@code <head>}; treats block-level elements + {@code <br>} as
     * line breaks; collapses runs of blank lines.
     */
    public static String htmlToText(String html) {
        if (html == null || html.isEmpty()) return "";
        Document doc = Jsoup.parse(html);
        doc.select("style, script, head, noscript").remove();
        FormattingVisitor v = new FormattingVisitor();
        NodeTraversor.traverse(v, doc.body() != null ? doc.body() : doc);
        String text = v.toString();
        // Collapse 3+ newlines to 2 (paragraph break), trim trailing whitespace
        return text.replaceAll("\\n{3,}", "\n\n").trim();
    }

    /** Cheap HTML probe — used when extractBody returned something but we
     *  didn't keep track of which mime-type it came from. */
    private static boolean looksLikeHtml(Message m, String body) {
        try {
            if (m.isMimeType("text/html")) return true;
            if (m.isMimeType("multipart/*")) {
                // extractBody preferred text/plain; if it returned something
                // that smells like HTML, it must've fallen through to html.
                String trimmed = body.stripLeading();
                return trimmed.startsWith("<")
                        && trimmed.length() > 4
                        && body.toLowerCase().contains("<html");
            }
        } catch (MessagingException ignored) {
            /* fall through */
        }
        return false;
    }

    /** Truncate to {@code limit} characters. {@code limit <= 0} disables the cap. */
    public static String truncate(String s, int limit) {
        if (s == null) return "";
        if (limit <= 0 || s.length() <= limit) return s;
        int dropped = s.length() - limit;
        return s.substring(0, limit) + "\n\n[...truncated " + dropped + " chars]";
    }

    /** Inserts paragraph/line breaks around block-level tags so the
     *  triage view keeps reading structure without inline tags. */
    private static class FormattingVisitor implements NodeVisitor {
        private static final java.util.Set<String> BLOCK_TAGS = java.util.Set.of(
                "p",
                "div",
                "h1",
                "h2",
                "h3",
                "h4",
                "h5",
                "h6",
                "li",
                "tr",
                "blockquote",
                "pre",
                "article",
                "section",
                "header",
                "footer",
                "table");
        private final StringBuilder out = new StringBuilder();

        @Override
        public void head(Node node, int depth) {
            if (node instanceof TextNode tn) {
                out.append(tn.text());
            } else if (node instanceof Element el) {
                String tag = el.tagName();
                if ("br".equals(tag)) out.append('\n');
                else if (BLOCK_TAGS.contains(tag)) {
                    if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                }
            }
        }

        @Override
        public void tail(Node node, int depth) {
            if (node instanceof Element el) {
                String tag = el.tagName();
                if (BLOCK_TAGS.contains(tag)) {
                    if (out.length() > 0 && out.charAt(out.length() - 1) != '\n') out.append('\n');
                    if ("p".equals(tag)
                            || "div".equals(tag)
                            || "blockquote".equals(tag)
                            || "tr".equals(tag)
                            || tag.startsWith("h")) {
                        out.append('\n');
                    }
                }
            }
        }

        @Override
        public String toString() {
            return out.toString();
        }
    }

    private static Message[] pickLast(Message[] msgs, int cap) {
        if (msgs.length <= cap) return msgs;
        return Arrays.copyOfRange(msgs, msgs.length - cap, msgs.length);
    }

    private static @Nullable SearchTerm buildSearchTerm(boolean unreadOnly, @Nullable Instant since) {
        SearchTerm unread = unreadOnly ? new FlagTerm(new Flags(Flags.Flag.SEEN), false) : null;
        SearchTerm dateTerm =
                since != null ? new ReceivedDateTerm(jakarta.mail.search.ComparisonTerm.GE, Date.from(since)) : null;
        if (unread == null) return dateTerm;
        if (dateTerm == null) return unread;
        return new AndTerm(unread, dateTerm);
    }

    @FunctionalInterface
    private interface StoreOp<T> {
        T apply(Store store) throws MessagingException, IOException;
    }

    private <T> T withStore(StoreOp<T> op) {
        Session session = Session.getInstance(buildProperties());
        try (Store store = session.getStore(config.protocol())) {
            store.connect(config.host(), config.port(), config.user(), config.password());
            try {
                return op.apply(store);
            } catch (MessagingException | IOException e) {
                throw new ImapException("IMAP operation failed on " + config.host() + ": " + describe(e), e);
            }
        } catch (MessagingException e) {
            throw new ImapException(
                    "IMAP connect/close failed on " + config.host()
                            + " port " + config.port() + " protocol " + config.protocol()
                            + ": " + describe(e),
                    e);
        }
    }

    /**
     * JavaMail's {@link MessagingException#getMessage()} is often
     * {@code null} for protocol-level errors. Falls back to the
     * exception class plus any wrapped cause, so the surfaced
     * {@code ImapException} actually tells the operator what broke
     * (otherwise the tool error reads "… failed: null").
     */
    private static String describe(Throwable e) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = e;
        while (cur != null) {
            if (sb.length() > 0) sb.append(" -> ");
            sb.append(cur.getClass().getSimpleName());
            String msg = cur.getMessage();
            if (msg != null && !msg.isBlank()) {
                sb.append("(").append(msg).append(")");
            }
            if (cur.getCause() == cur) break;
            cur = cur.getCause();
        }
        return sb.toString();
    }

    private Properties buildProperties() {
        Properties p = new Properties();
        String protocol = config.protocol();
        String prefix = "mail." + protocol + ".";
        p.put(prefix + "host", config.host());
        p.put(prefix + "port", String.valueOf(config.port()));
        p.put(prefix + "connectiontimeout", String.valueOf(config.timeoutSeconds() * 1000L));
        p.put(prefix + "timeout", String.valueOf(config.timeoutSeconds() * 1000L));
        p.put(prefix + "writetimeout", String.valueOf(config.timeoutSeconds() * 1000L));
        if (config.starttls()) {
            p.put("mail.imap.starttls.enable", "true");
            p.put("mail.imap.starttls.required", "true");
        }
        return p;
    }

    /** Wrapper so callers don't have to import jakarta.mail directly. */
    public static class ImapException extends RuntimeException {
        public ImapException(String msg, Throwable cause) {
            super(msg, cause);
        }
    }
}
