package io.gluonify.plasma.logging;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import org.jboss.logmanager.ExtLogRecord;
import org.jboss.logmanager.formatters.PatternFormatter;
import org.junit.jupiter.api.Test;

/**
 * {@link JwsRedactionFilter} on the exception of a record: what the handlers' own formatter prints of it (message, causes, suppressed
 * exceptions) carries no token and keeps its stack traces, and the exception of the application is not touched.
 *
 * @author David CABILLIC
 */
class JwsRedactionThrownTest {

    private static final String CLEAN = "Unhandled exception in router";

    private final JwsRedactionFilter filter = new JwsRedactionFilter();

    @Test
    void aTokenInTheMessageOfTheExceptionIsRedacted() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final String printed = printed(new IllegalStateException("Invalid signature for " + token));
        assertFalse(printed.contains(token), printed);
        assertTrue(printed.contains("java.lang.IllegalStateException: Invalid signature for " + JwsRedactionFilter.REDACTED), printed);
    }

    @Test
    void anUnsignedTokenInTheMessageOfTheExceptionIsRedacted() {

        final String signed = JwsRedactionFilterTest.sampleJws();
        final String unsigned = signed.substring(0, signed.lastIndexOf('.') + 1);
        final String printed = printed(new IllegalStateException("refused " + unsigned));
        assertFalse(printed.contains(unsigned), printed);
        assertTrue(printed.contains("refused " + JwsRedactionFilter.REDACTED), printed);
    }

    @Test
    void aTokenInBothTheMessageAndTheExceptionIsRedactedTwice() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final ExtLogRecord logRecord = ext(new IllegalStateException("bad " + token));
        logRecord.setMessage("refused " + token, ExtLogRecord.FormatStyle.NO_FORMAT);
        assertTrue(filter.isLoggable(logRecord));
        final String printed = format(logRecord);
        assertFalse(printed.contains(token), printed);
        assertTrue(printed.contains("refused " + JwsRedactionFilter.REDACTED + ": java.lang.IllegalStateException: bad " + JwsRedactionFilter.REDACTED), printed);
    }

    @Test
    void aTokenInACauseTwoLevelsDownIsRedacted() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final String printed = printed(new IllegalStateException("401", new IOException("wrapper", new IllegalArgumentException("bad " + token))));
        assertFalse(printed.contains(token), printed);
        assertTrue(printed.contains("Caused by: java.io.IOException: wrapper"), printed);
        assertTrue(printed.contains("Caused by: java.lang.IllegalArgumentException: bad " + JwsRedactionFilter.REDACTED), printed);
    }

    @Test
    void aTokenInASuppressedExceptionIsRedacted() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final IllegalStateException thrown = new IllegalStateException("401");
        thrown.addSuppressed(new IOException("close", new IOException("while reading " + token)));
        final String printed = printed(thrown);
        assertFalse(printed.contains(token), printed);
        assertTrue(printed.contains("Suppressed: java.io.IOException: close"), printed);
        assertTrue(printed.contains("while reading " + JwsRedactionFilter.REDACTED), printed);
    }

    @Test
    void onlyTheTokensChangeInWhatIsPrinted() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final IllegalStateException thrown = new IllegalStateException("a " + token, new IOException("b " + token));
        thrown.addSuppressed(new IOException("c"));
        final String expected = format(ext(thrown)).replace(token, JwsRedactionFilter.REDACTED);
        assertEquals(expected, printed(thrown), "every frame, cause and suppressed exception is still there");
        final ExtLogRecord logRecord = ext(thrown);
        filter.isLoggable(logRecord);
        assertEquals(jdk(thrown).replace(token, JwsRedactionFilter.REDACTED), jdk(logRecord.getThrown()), "printStackTrace says the same");
    }

    @Test
    void theExceptionOfTheApplicationIsNotTouched() {

        final String message = "bad " + JwsRedactionFilterTest.sampleJws();
        final IOException cause = new IOException(message);
        final IllegalStateException thrown = new IllegalStateException(message, cause);
        final StackTraceElement[] frames = thrown.getStackTrace();
        final ExtLogRecord logRecord = ext(thrown);
        assertTrue(filter.isLoggable(logRecord));
        assertNotSame(thrown, logRecord.getThrown(), "the record carries a redacted copy");
        assertEquals("bad " + JwsRedactionFilter.REDACTED, logRecord.getThrown().getMessage());
        assertEquals(message, thrown.getMessage());
        assertSame(cause, thrown.getCause());
        assertEquals(message, cause.getMessage());
        assertArrayEquals(frames, thrown.getStackTrace());
    }

    @Test
    void anExceptionWithoutTokenStaysTheSameObject() {

        final IllegalStateException thrown = new IllegalStateException("eyJ alone", new IOException());
        thrown.addSuppressed(new IOException("c"));
        final ExtLogRecord logRecord = ext(thrown);
        assertTrue(filter.isLoggable(logRecord));
        assertSame(thrown, logRecord.getThrown());
    }

    @Test
    void aPlainRecordIsRedactedToo() {

        final LogRecord logRecord = new LogRecord(Level.FINE, CLEAN);
        logRecord.setThrown(new IllegalStateException("bad " + JwsRedactionFilterTest.sampleJws()));
        assertTrue(filter.isLoggable(logRecord));
        assertEquals("java.lang.IllegalStateException: bad " + JwsRedactionFilter.REDACTED, logRecord.getThrown().toString());
    }

    @Test
    void aCycleOfCausesEnds() {

        final IOException cause = new IOException("b " + JwsRedactionFilterTest.sampleJws());
        final IllegalStateException thrown = new IllegalStateException("a", cause);
        cause.initCause(thrown);
        final String printed = printed(thrown);
        assertTrue(printed.contains("b " + JwsRedactionFilter.REDACTED), printed);
        assertTrue(printed.contains("CIRCULAR REFERENCE"), printed);
    }

    @Test
    void aTokenOnlyInWhatTheExceptionSaysOfItselfIsRedacted() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final String printed = printed(new Talkative("clean", "refused " + token));
        assertFalse(printed.contains(token), printed);
        assertTrue(printed.contains("refused " + JwsRedactionFilter.REDACTED), printed);
    }

    @Test
    void aTokenOnlyInTheMessageIsRedactedForAFormatterThatReadsIt() {

        final ExtLogRecord logRecord = ext(new Talkative("bad " + JwsRedactionFilterTest.sampleJws(), "clean"));
        filter.isLoggable(logRecord);
        assertEquals("bad " + JwsRedactionFilter.REDACTED, logRecord.getThrown().getMessage());
        assertEquals("clean", logRecord.getThrown().toString());
    }

    @Test
    void aTokenThatBeginsBeforeTheMessageIsRedacted() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final int signature = token.lastIndexOf('.') + 1;
        for (final int cut : new int[] {signature, signature + 2}) {
            final String printed = printed(new Talkative(token.substring(cut), "refused " + token));
            assertEquals("Unhandled exception in router: refused " + JwsRedactionFilter.REDACTED, printed.lines().findFirst().orElseThrow());
        }
    }

    @Test
    void aTokenBeforeTheMessageIsRedacted() {

        final String printed = printed(new Talkative("clean", JwsRedactionFilterTest.sampleJws() + ": clean"));
        assertEquals("Unhandled exception in router: " + JwsRedactionFilter.REDACTED + ": clean", printed.lines().findFirst().orElseThrow());
    }

    @Test
    void anExceptionThatCannotBeReadDoesNotBreakTheCaller() {

        final Talkative thrown = new Talkative("clean", null);
        final ExtLogRecord logRecord = ext(thrown);
        assertTrue(filter.isLoggable(logRecord), "the call that logs goes on");
        final String printed = format(logRecord);
        assertTrue(printed.contains(Talkative.class.getName() + ": <unreadable exception>"), printed);
        assertTrue(printed.contains("at " + JwsRedactionThrownTest.class.getName()), printed);
    }

    @Test
    void oneUnreadableCauseLeavesTheRestReadable() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final IllegalStateException thrown = new IllegalStateException("401 for " + token, new Talkative("clean", null, new IOException("root cause")));
        thrown.addSuppressed(new IOException("close"));
        final String printed = printed(thrown);
        assertFalse(printed.contains(token), printed);
        assertTrue(printed.contains("java.lang.IllegalStateException: 401 for " + JwsRedactionFilter.REDACTED), printed);
        assertTrue(printed.contains("Caused by: " + Talkative.class.getName() + ": <unreadable exception>"), printed);
        assertTrue(printed.contains("Caused by: java.io.IOException: root cause"), printed);
        assertTrue(printed.contains("Suppressed: java.io.IOException: close"), printed);
    }

    @Test
    void anUnreadableMessageLeavesTheTextThatIsPrinted() {

        final Hostile thrown = new Hostile(() -> {
            throw new IllegalStateException("no message");
        }, () -> null);
        final ExtLogRecord logRecord = ext(thrown);
        assertTrue(filter.isLoggable(logRecord));
        assertSame(thrown, logRecord.getThrown(), "nothing that is printed fails or has a token");
    }

    @Test
    void anUnreadableCauseIsSaid() {

        final String printed = printed(new Hostile(() -> "clean", () -> {
            throw new IllegalStateException("no cause");
        }));
        assertTrue(printed.contains(": hostile"), printed);
        assertTrue(printed.contains("Caused by: <unreadable exception>"), printed);
    }

    @Test
    void anExceptionThatIsItsOwnCauseIsPrintedAsBefore() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final Hostile[] self = new Hostile[1];
        self[0] = new Hostile(() -> "clean", () -> self[0]);
        self[0].addSuppressed(new IOException("bad " + token));
        final String expected = format(ext(self[0])).replace(token, JwsRedactionFilter.REDACTED);
        assertEquals(expected, printed(self[0]));
    }

    @Test
    void unreadableFramesAreLeftOut() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final IOException thrown = new IOException("bad " + token) {

            private static final long serialVersionUID = 1L;

            @Override
            public StackTraceElement[] getStackTrace() {

                throw new IllegalStateException("no frames");
            }
        };
        final String printed = printed(thrown);
        assertTrue(printed.contains("bad " + JwsRedactionFilter.REDACTED), printed);
        assertFalse(printed.contains("\tat "), printed);
    }

    @Test
    void anErrorOfTheExceptionDoesNotReachTheCaller() {

        final Hostile cause = new Hostile(() -> {
            throw new LinkageError("no message");
        }, () -> {
            throw new AssertionError("no cause");
        });
        final String printed = printed(new IllegalStateException("401", cause));
        assertTrue(printed.contains("java.lang.IllegalStateException: 401"), printed);
        assertTrue(printed.contains("Caused by: <unreadable exception>"), printed);
    }

    @Test
    void anErrorOfTheVirtualMachineIsNotHidden() {

        final ExtLogRecord logRecord = ext(new Hostile(() -> {
            throw new OutOfMemoryError("sample");
        }, () -> null));
        assertThrows(OutOfMemoryError.class, () -> filter.isLoggable(logRecord));
    }

    @Test
    void anEndlessChainOfCausesEnds() {

        final AtomicInteger read = new AtomicInteger();
        final ExtLogRecord logRecord = ext(endless(read));
        assertTrue(filter.isLoggable(logRecord));
        assertEquals(RedactedThrowable.COPIED_MAX, read.get(), "each exception copied is asked once for its cause");
        final String printed = format(logRecord);
        assertTrue(printed.contains("Caused by: <more exceptions, left out>"), printed.substring(printed.length() - 200));
    }

    @Test
    void aTokenPastTheLastExceptionReadIsNotPrinted() {

        final String token = JwsRedactionFilterTest.sampleJws();
        final String within = printed(chain(RedactedThrowable.COPIED_MAX, token));
        assertTrue(within.contains("deepest " + JwsRedactionFilter.REDACTED), "the last one that is read");
        assertFalse(within.contains("left out"), "nothing is missing");
        final String past = printed(chain(RedactedThrowable.COPIED_MAX + 1, token));
        assertFalse(past.contains(token) || past.contains("deepest"), "left out, never printed unread");
        assertTrue(past.contains("<more exceptions, left out>"), "and it is said");
    }

    @Test
    void anExceptionAlreadyReadIsNotPastTheBound() {

        final IOException deepest = new IOException("bad " + JwsRedactionFilterTest.sampleJws());
        Throwable thrown = deepest;
        for (int i = 1; i < RedactedThrowable.COPIED_MAX; i++) {
            thrown = new IOException("level", thrown);
        }
        deepest.initCause(thrown);
        final String printed = printed(thrown);
        assertTrue(printed.contains("CIRCULAR REFERENCE"), "the cycle is printed as such");
        assertFalse(printed.contains("left out"), "nothing is missing");
    }

    @Test
    void theSuppressedExceptionsPastTheBoundAreSaidEvenWithoutToken() {

        final IllegalStateException thrown = new IllegalStateException("401");
        for (int i = 0; i < RedactedThrowable.COPIED_MAX; i++) {
            thrown.addSuppressed(new IOException("number " + i));
        }
        final String printed = printed(thrown);
        assertTrue(printed.contains("number " + (RedactedThrowable.COPIED_MAX - 2)), "the last one that is read");
        assertFalse(printed.contains("number " + (RedactedThrowable.COPIED_MAX - 1)), "left out");
        assertTrue(printed.contains("Suppressed: <more exceptions, left out>"), "and it is said");
    }

    @Test
    void whatIsLeftOutIsSaidOncePerRecord() {

        final IllegalStateException thrown = new IllegalStateException("401", new IOException("cause", new IOException("deeper")));
        for (int i = 0; i < 3 * RedactedThrowable.COPIED_MAX; i++) {
            thrown.addSuppressed(new IOException("number " + i, new IOException("its cause")));
        }
        final String printed = printed(thrown);
        assertEquals(1, printed.split(RedactedThrowable.LEFT_OUT, -1).length - 1, "times it is said");
    }

    // so many exceptions, each the cause of the one before; the last one has the token
    private static Throwable chain(final int length, final String token) {

        Throwable thrown = new IOException("deepest " + token);
        for (int i = 1; i < length; i++) {
            thrown = new IOException("level", thrown);
        }
        return thrown;
    }

    // the cause is a new exception each time it is asked for; the test gives up long after the bound
    private static Hostile endless(final AtomicInteger read) {

        return new Hostile(() -> "clean", () -> {
            if (read.incrementAndGet() > 100_000) {
                throw new InternalError("endless");
            }
            return endless(read);
        });
    }

    // what the console and file handlers write: the filter, then the formatter
    private String printed(final Throwable thrown) {

        final ExtLogRecord logRecord = ext(thrown);
        assertTrue(filter.isLoggable(logRecord));
        assertEquals(CLEAN, logRecord.getMessage());
        return format(logRecord);
    }

    private static String format(final ExtLogRecord logRecord) {

        return new PatternFormatter("%s%e%n").format(logRecord);
    }

    private static String jdk(final Throwable thrown) {

        final StringWriter text = new StringWriter();
        thrown.printStackTrace(new PrintWriter(text));
        return text.toString();
    }

    private static ExtLogRecord ext(final Throwable thrown) {

        final ExtLogRecord logRecord = new ExtLogRecord(org.jboss.logmanager.Level.DEBUG, CLEAN, ExtLogRecord.FormatStyle.NO_FORMAT,
                JwsRedactionThrownTest.class.getName());
        logRecord.setThrown(thrown);
        return logRecord;
    }

    /** An exception whose own text is not made of its message; without a text, reading it fails. */
    private static final class Talkative extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String text;

        Talkative(final String message, final String text) {

            this(message, text, null);
        }

        Talkative(final String message, final String text, final Throwable cause) {

            super(message, cause);
            this.text = text;
        }

        @Override
        public String toString() {

            if (text == null) {
                throw new IllegalStateException("no text");
            }
            return text;
        }
    }

    /** An exception whose message and cause are what the test decides, failures included. */
    private static final class Hostile extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final transient Supplier<String> message;

        private final transient Supplier<Throwable> cause;

        Hostile(final Supplier<String> message, final Supplier<Throwable> cause) {

            super("hostile");
            this.message = message;
            this.cause = cause;
        }

        @Override
        public String getMessage() {

            return message.get();
        }

        @Override
        public synchronized Throwable getCause() {

            return cause.get();
        }

        @Override
        public String toString() {

            return getClass().getName() + ": hostile";
        }
    }
}
