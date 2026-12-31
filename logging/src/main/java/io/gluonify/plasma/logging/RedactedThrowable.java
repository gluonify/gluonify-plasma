package io.gluonify.plasma.logging;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;

/**
 * What a log handler prints of an exception, without its tokens: the text and the message redacted, the stack trace, the causes and the
 * suppressed exceptions as they were. A copy, because the exception belongs to the application, which may still answer with it, compare it
 * or give it to another reader. It prints as the original does: {@link #toString()} is the original's text, class name included.
 *
 * @author David CABILLIC
 */
final class RedactedThrowable extends Throwable {

    /** What stands for the text of an exception that fails when it is read. */
    static final String UNREADABLE = "<unreadable exception>";

    private static final long serialVersionUID = 1L;

    /** The redacted text of the original, as its {@code toString()} gave it. */
    private final String text;

    /** Whether this text or message differs from the original's. */
    private final boolean changed;

    private RedactedThrowable(final String message, final String text, final boolean changed) {

        super(message);
        this.text = text;
        this.changed = changed;
    }

    /**
     * The exception to print in place of another.
     *
     * @param thrown The exception of a record, which is only read
     * @return {@code thrown} itself when nothing in it, its causes and its suppressed exceptions is shaped like a token; otherwise a
     *         redacted copy of the whole
     */
    static Throwable of(final Throwable thrown) {

        try {
            return copyIfNeeded(thrown);
        }
        catch (final RuntimeException _) {
            // an exception class whose own methods fail: the call that logs must go on, and what could not be read is not vouched for
            final RedactedThrowable unreadable = new RedactedThrowable(UNREADABLE, thrown.getClass().getName() + ": " + UNREADABLE, true);
            unreadable.setStackTrace(thrown.getStackTrace());
            return unreadable;
        }
    }

    // each exception is visited once, whatever the depth and the cycles; the stack traces, which are costly, are copied only if needed
    private static Throwable copyIfNeeded(final Throwable thrown) {

        final Map<Throwable, RedactedThrowable> copies = new IdentityHashMap<>();
        final Deque<Throwable> pending = new ArrayDeque<>();
        final RedactedThrowable root = copy(thrown, copies, pending);
        boolean redacted = false;
        while (!pending.isEmpty()) {
            final Throwable original = pending.remove();
            final RedactedThrowable copy = copies.get(original);
            redacted |= copy.changed;
            final Throwable cause = original.getCause();
            if (cause != null) {
                copy.initCause(copy(cause, copies, pending));
            }
            for (final Throwable suppressed : original.getSuppressed()) {
                copy.addSuppressed(copy(suppressed, copies, pending));
            }
        }
        if (!redacted) {
            return thrown;
        }
        copies.forEach((original, copy) -> copy.setStackTrace(original.getStackTrace()));
        return root;
    }

    // the copy of an exception, the same one each time it is met
    private static RedactedThrowable copy(final Throwable original, final Map<Throwable, RedactedThrowable> copies, final Deque<Throwable> pending) {

        return copies.computeIfAbsent(original, o -> {
            pending.add(o);
            final String message = o.getMessage();
            final String text = o.toString();
            final String redactedMessage = JwsRedactionFilter.redact(message);
            final String redactedText = redactedText(text, message, redactedMessage);
            return new RedactedThrowable(redactedMessage, redactedText, !Objects.equals(message, redactedMessage) || !Objects.equals(text, redactedText));
        });
    }

    // the text of an exception nearly always ends with its message, which has been scanned: only what precedes it is left to scan
    private static String redactedText(final String text, final String message, final String redactedMessage) {

        final int prefix = message == null ? 0 : text.length() - message.length();
        if (prefix > 0 && text.endsWith(message) && !JwsScanner.isTokenChar(text.charAt(prefix - 1))) {
            return JwsRedactionFilter.redact(text.substring(0, prefix)) + redactedMessage;
        }
        return JwsRedactionFilter.redact(text);
    }

    /** No stack trace of its own: the original's is set. */
    @Override
    public synchronized Throwable fillInStackTrace() {

        return this;
    }

    @Override
    public String toString() {

        return text;
    }
}
