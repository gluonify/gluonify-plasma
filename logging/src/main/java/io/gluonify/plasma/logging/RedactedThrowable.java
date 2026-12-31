package io.gluonify.plasma.logging;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.function.Supplier;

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

    /** What stands for the exceptions past the bound. */
    static final String LEFT_OUT = "<more exceptions, left out>";

    /** Most exceptions of a record that are read and printed; a class whose cause is a new exception each time would never end. */
    static final int COPIED_MAX = 1000;

    private static final long serialVersionUID = 1L;

    /** Stands, among the exceptions copied, for all those past the bound; never printed itself. */
    private static final Throwable MORE = new RedactedThrowable(LEFT_OUT, LEFT_OUT, true);

    /** Says that a cause could not be read; never printed itself. */
    private static final Throwable UNREADABLE_CAUSE = new RedactedThrowable(UNREADABLE, UNREADABLE, true);

    /** The redacted text of the original, as its {@code toString()} gave it. */
    private final String text;

    /** Whether this must be printed in place of the original: a token was in it or in its cause, or a part that is printed was not read. */
    private boolean needed;

    /** The copy of the original's cause; not the one of {@link Throwable}, which refuses an exception that is its own cause. */
    private RedactedThrowable cause;

    private RedactedThrowable(final String message, final String text, final boolean needed) {

        super(message);
        this.text = text;
        this.needed = needed;
    }

    /**
     * The exception to print in place of another.
     *
     * @param thrown The exception of a record, which is only read
     * @return {@code thrown} itself when nothing in it, its causes and its suppressed exceptions is shaped like a token or fails when it is
     *         read, and all of them were read; otherwise a redacted copy of the whole, where only what was not read is missing
     */
    static Throwable of(final Throwable thrown) {

        // each exception is visited once, whatever the depth and the cycles; the stack traces, which are costly, are copied only if needed
        final Map<Throwable, RedactedThrowable> copies = new IdentityHashMap<>();
        final Deque<Throwable> pending = new ArrayDeque<>();
        final RedactedThrowable root = copy(thrown, copies, pending);
        boolean needed = false;
        while (!pending.isEmpty()) {
            final Throwable original = pending.remove();
            final RedactedThrowable copy = copies.get(original);
            copy.copyCause(original, copies, pending);
            needed |= copy.needed;
            for (final Throwable suppressed : original.getSuppressed()) {
                final RedactedThrowable suppressedCopy = copy(suppressed, copies, pending);
                if (suppressedCopy != null) {
                    copy.addSuppressed(suppressedCopy);
                    needed |= suppressedCopy.needed;
                }
            }
        }
        if (!needed) {
            return thrown;
        }
        copies.forEach((original, copy) -> read(() -> {
            copy.setStackTrace(original.getStackTrace());
            return copy;
        }, null));
        return root;
    }

    // the copy of an exception, the same one each time it is met; past the bound, what says that there are more the first time,
    // then null: it is said once per record
    private static RedactedThrowable copy(final Throwable original, final Map<Throwable, RedactedThrowable> copies, final Deque<Throwable> pending) {

        if (copies.size() >= COPIED_MAX && !copies.containsKey(original)) {
            final RedactedThrowable leftOut = new RedactedThrowable(LEFT_OUT, LEFT_OUT, true);
            return copies.putIfAbsent(MORE, leftOut) == null ? leftOut : null;
        }
        return copies.computeIfAbsent(original, o -> {
            pending.add(o);
            final String message = read(o::getMessage, UNREADABLE);
            final String text = read(o::toString, null);
            final String redactedMessage = JwsRedactionFilter.redact(message);
            if (text == null) {
                return new RedactedThrowable(redactedMessage, o.getClass().getName() + ": " + UNREADABLE, true);
            }
            final String redactedText = redactedText(text, message, redactedMessage);
            return new RedactedThrowable(redactedMessage, redactedText, !Objects.equals(message, redactedMessage) || !text.equals(redactedText));
        });
    }

    private void copyCause(final Throwable original, final Map<Throwable, RedactedThrowable> copies, final Deque<Throwable> pending) {

        final Throwable read = read(original::getCause, UNREADABLE_CAUSE);
        if (read == UNREADABLE_CAUSE) {
            needed = true;
            cause = new RedactedThrowable(UNREADABLE, UNREADABLE, true);
        } else if (read != null) {
            cause = copy(read, copies, pending);
            needed |= cause != null && cause.needed;
        }
    }

    // a part of an exception, or what stands for it when the exception's own method fails: the call that logs must go on,
    // unless the virtual machine itself fails
    private static <T> T read(final Supplier<T> part, final T otherwise) {

        try {
            return part.get();
        }
        catch (final VirtualMachineError e) {
            throw e;
        }
        catch (final Throwable _) {
            return otherwise;
        }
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
    public synchronized Throwable getCause() {

        return cause;
    }

    @Override
    public String toString() {

        return text;
    }
}
