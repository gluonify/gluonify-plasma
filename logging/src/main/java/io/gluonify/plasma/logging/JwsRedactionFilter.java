package io.gluonify.plasma.logging;

import io.quarkus.logging.LoggingFilter;
import java.util.Objects;
import java.util.logging.Filter;
import java.util.logging.LogRecord;
import java.util.logging.SimpleFormatter;
import org.jboss.logmanager.ExtLogRecord;

/**
 * Log filter that rewrites anything shaped like a JWT/JWS ({@code eyJ<header>.<payload>.<signature>}, base64url) in the formatted message
 * of a record and in what is printed of its exception (message, causes, suppressed exceptions), so that a bearer token never reaches a log
 * line: Quarkus OIDC's WARN "Token verification has failed" prints the whole refused token, and Vert.x Web logs at DEBUG an exception that
 * carries it. The record is rewritten, never the exception of the application: the record gets a redacted copy. It never drops a record.
 * Enabled on the console, file and syslog handlers by this module's {@code META-INF/microprofile-config.properties}.
 *
 * @author David CABILLIC
 */
@LoggingFilter(name = JwsRedactionFilter.NAME)
public final class JwsRedactionFilter implements Filter {

    /** Name of the filter in the handlers' {@code filter} configuration. */
    public static final String NAME = "gluonify-jws-redaction";

    /** What replaces a token in the message. */
    public static final String REDACTED = "<redacted JWS>";

    /** Most characters of a text with the beginning of a token that are scanned and written; the rest is left out, never written unscanned. */
    static final int SCANNED_MAX = 1 << 20;

    /** Formats the parameters of a plain {@code java.util.logging} record (MessageFormat style). */
    private static final SimpleFormatter PLAIN = new SimpleFormatter();

    /**
     * Rewrites the tokens of the record's formatted message and of its exception; the record is always logged.
     *
     * @param logRecord The record about to be written
     * @return {@code true}: the filter redacts, it never drops
     */
    @Override
    public boolean isLoggable(final LogRecord logRecord) {

        final String formatted = formatted(logRecord);
        final String redacted = redact(formatted);
        if (!Objects.equals(redacted, formatted)) {
            replaceMessage(logRecord, redacted);
        }
        final Throwable thrown = logRecord.getThrown();
        if (thrown != null) {
            final Throwable printable = RedactedThrowable.of(thrown);
            if (printable != thrown) {
                logRecord.setThrown(printable);
            }
        }
        return true;
    }

    /**
     * Replaces every JWT/JWS of a text. Past about a million characters, the rest of a text that has the beginning of a token is not scanned:
     * its length is written in its place.
     *
     * @param text Any text, {@code null} included
     * @return The text with each token replaced by {@link #REDACTED}, or {@code null} for {@code null}
     */
    public static String redact(final String text) {

        if (text == null || !text.contains("eyJ")) {
            return text;
        }
        if (text.length() <= SCANNED_MAX) {
            return JwsScanner.redact(text, REDACTED);
        }
        // cut where no token can be: the beginning of one, alone, would not be recognised
        int cut = SCANNED_MAX;
        while (cut > 0 && JwsScanner.isTokenChar(text.charAt(cut - 1))) {
            cut--;
        }
        return JwsScanner.redact(text.substring(0, cut), REDACTED) + "<" + (text.length() - cut) + " characters left out: text too long>";
    }

    // the message as the formatter would write it: parameters applied (printf or MessageFormat style)
    private static String formatted(final LogRecord logRecord) {

        return logRecord instanceof ExtLogRecord ext ? ext.getFormattedMessage() : PLAIN.formatMessage(logRecord);
    }

    // the redacted text becomes the message, with no parameter left to apply
    private static void replaceMessage(final LogRecord logRecord, final String message) {

        if (logRecord instanceof ExtLogRecord ext) {
            ext.setMessage(message, ExtLogRecord.FormatStyle.NO_FORMAT);
        } else {
            logRecord.setMessage(message);
        }
        logRecord.setParameters(null);
    }
}
