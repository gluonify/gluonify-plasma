package io.gluonify.plasma.usage;

import java.nio.file.Path;
import java.util.Objects;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * The batch at the head of an emitter's spool that the calorimeter keeps answering "later": batches go oldest first and a pass stops at the first
 * answer meaning "later", so every newer batch waits behind it until it passes or the spool's age or size bound drops it (counted as
 * {@code dropped}). Once the same batch has been held for {@link #WARN_AFTER_MS} (15 min), one WARN per {@link #WARN_EVERY_MS} (1 h) names its
 * age, its record count and the last answer (status, {@code code}, {@code Retry-After}), never the body nor the address. Not thread-safe: used under
 * the emitter's monitor.
 *
 * @author David CABILLIC
 */
final class HeldBatch {

    /** How long one batch is held before the first WARN. */
    static final long WARN_AFTER_MS = 15 * 60_000L;

    /** The shortest time between two WARNs about the batch held. */
    static final long WARN_EVERY_MS = 60 * 60_000L;

    /** A code from the calorimeter's error body that may be logged as is (the SDK's own transport reads no other). */
    private static final Pattern SAFE_CODE = Pattern.compile("[A-Za-z0-9._-]{1,64}+");

    /** What the WARN says of an answer without a code or {@code Retry-After}. */
    private static final String NONE = "none";

    private static final Logger LOG = Logger.getLogger(UsageEmitter.class.getName());

    /** The file of the batch held, or null for a batch in memory. */
    private Path file;

    /** The write date of the batch held; meaningful while {@link #since} is not negative. */
    private long at;

    /** When the batch held got its first "later", or {@code -1} when no batch is held. */
    private long since = -1;

    /** When the last WARN about the batch held was logged, or {@code -1} for none yet. */
    private long warned = -1;

    /**
     * The calorimeter answered "later" to {@code batch}: a new batch held starts its count; the same one logs a WARN once held for
     * {@link #WARN_AFTER_MS}, then at most once per {@link #WARN_EVERY_MS}.
     *
     * @param batch the batch the pass stopped at
     * @param reply the answer
     * @param now   the time of the answer
     */
    void refused(final UsageSpool.Batch batch, final UsageEmitter.Reply reply, final long now) {

        if (!holds(batch)) {
            file = batch.file();
            at = batch.at();
            since = now;
            warned = -1;
            return;
        }
        final long held = now - since;
        if (held >= WARN_AFTER_MS && (warned < 0 || now - warned >= WARN_EVERY_MS)) {
            warned = now;
            final int records = batch.lines().size();
            LOG.warning(() -> String.format("usage: the oldest pending batch (%d records) has been answered \"later\" for %d min (status %d, code %s,"
                    + " Retry-After %s): the newer batches wait behind it until it passes or the spool's bounds drop it, counted as dropped",
                    records, held / 60_000L, reply.status(), code(reply), retryAfter(reply)));
        }
    }

    /**
     * {@code batch} was sent or dropped: if it was the batch held, nothing is held any more.
     *
     * @param batch the batch done with
     */
    void passed(final UsageSpool.Batch batch) {

        if (holds(batch)) {
            since = -1;
        }
    }

    /** Whether {@code batch} is the batch held (same file and write date; a batch in memory by its date). */
    private boolean holds(final UsageSpool.Batch batch) {

        return since >= 0 && at == batch.at() && Objects.equals(file, batch.file());
    }

    /** The answer's code when it is a short plain name, {@code none} without one, {@code other} for anything else (never logged as is). */
    private static String code(final UsageEmitter.Reply reply) {

        final String code = reply.code();
        if (code == null) {
            return NONE;
        }
        return SAFE_CODE.matcher(code).matches() ? code : "other";
    }

    /** The answer's {@code Retry-After} in seconds, or {@code none}. */
    private static String retryAfter(final UsageEmitter.Reply reply) {

        return reply.retryAfterMs() < 0 ? NONE : reply.retryAfterMs() / 1000 + " s";
    }
}
