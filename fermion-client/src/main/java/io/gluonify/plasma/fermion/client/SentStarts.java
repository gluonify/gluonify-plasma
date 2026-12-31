package io.gluonify.plasma.fermion.client;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * The {@code Start}s sent on a connection since fermion last said something on it, for the connection held now and the one before: they are sent
 * again if that connection turns out never to have been signed in, and only then. Bounded in count and in bytes ({@link #KEPT_BYTES}): past a bound only
 * the first {@link #NAMED} names are kept. Thread-safe; nothing is sent under its lock.
 *
 * @author David CABILLIC
 */
final class SentStarts {

    /** How many {@code correlationId}s a log line names; the others are counted. */
    static final int NAMED = 100;

    /** Bound on the total UTF-8 size of the starts kept for one connection (16 MiB, the default of {@code result-queue-bytes}); the first is kept whatever its size. */
    static final long KEPT_BYTES = 16L << 20;

    /**
     * How long the connection must live after a start for a cut not to put it in doubt: longer than for a result, since nobody sends a lost start again, and
     * a dead connection is only seen at the next ping (10 s by default, and as much to give up on it).
     */
    static final Duration DOUBT = Duration.ofSeconds(30);

    private final LongSupplier clock;

    private Sent current = new Sent(null);

    private Sent former = new Sent(null);

    /**
     * None yet.
     *
     * @param clock nanoseconds, from any origin
     */
    SentStarts(final LongSupplier clock) {

        this.clock = clock;
    }

    /**
     * Some starts, for a log line.
     *
     * @param count how many
     * @param names the {@code correlationId}s of the first {@link #NAMED}
     * @author David CABILLIC
     */
    record Named(int count, String names) {
    }

    /** Names being gathered: the first ones, and how many in all. */
    private static final class Names {

        private final List<String> first = new ArrayList<>();

        private int count;

        private void add(final String name) {

            count++;
            if (first.size() < NAMED) {
                first.add(name);
            }
        }

        private Named named() {

            final String names = String.join(", ", first);
            return new Named(count, count > NAMED ? names + " and " + (count - NAMED) + " more" : names);
        }
    }

    /**
     * A start the connection has not outlived yet.
     *
     * @param correlationId its instance
     * @param at            when it was sent
     * @author David CABILLIC
     */
    private record Doubtful(String correlationId, long at) {
    }

    /**
     * The starts sent on one connection. Once taken, it belongs to the taker.
     *
     * @author David CABILLIC
     */
    static final class Sent {

        private final String connection;

        private final List<WrittenStart> kept = new ArrayList<>();

        private final Names notKept = new Names();

        private final Deque<Doubtful> doubtful = new ArrayDeque<>();

        private Names old = new Names();

        private long bytes;

        private Long closedAt;

        private Sent(final String connection) {

            this.connection = connection;
        }

        private void keep(final WrittenStart start, final int bound) {

            if (kept.size() < bound && (kept.isEmpty() || bytes + start.size() <= KEPT_BYTES)) {
                kept.add(start);
                bytes += start.size();
            }
            else {
                notKept.add(start.correlationId());
            }
        }

        private void age(final long now) {

            while (!doubtful.isEmpty() && now - doubtful.peekFirst().at() >= DOUBT.toNanos()) {
                old.add(doubtful.removeFirst().correlationId());
            }
        }

        /** The names to say now, which are not said again. */
        private Sent told() {

            final Sent said = new Sent(connection);
            said.doubtful.addAll(doubtful);
            said.old = old;
            doubtful.clear();
            old = new Names();
            return said;
        }

        /** The first ones, oldest first. */
        List<WrittenStart> starts() {

            return kept;
        }

        /** Those sent past a bound, not kept. */
        Named beyond() {

            return notKept.named();
        }

        /** Those not named yet that fermion may not have read. */
        Named unknown() {

            final Names names = new Names();
            doubtful.forEach(start -> names.add(start.correlationId()));
            return names.named();
        }

        /** Those not named yet whose connection lived on for {@link #DOUBT}: fermion very probably read them. */
        Named outlived() {

            return old.named();
        }
    }

    /**
     * A new connection.
     *
     * @param connection its identifier
     * @return the names of the starts of the one before, on which fermion had said nothing since; the starts are kept, for a refusal read late
     */
    synchronized Sent opened(final String connection) {

        former = current;
        current = new Sent(connection);
        ageAtItsEnd(former);
        return former.told();
    }

    /**
     * A start was sent on the connection held now.
     *
     * @param start the start
     * @param bound how many are kept
     */
    synchronized void sent(final WrittenStart start, final int bound) {

        final long now = clock.getAsLong();
        current.age(now);
        current.keep(start, bound);
        current.doubtful.addLast(new Doubtful(start.correlationId(), now));
    }

    /**
     * The send of a start failed on the connection held now, after fermion may have received it: the log names it already.
     *
     * @param start the start
     * @param bound how many are kept
     */
    synchronized void doubted(final WrittenStart start, final int bound) {

        current.keep(start, bound);
    }

    /**
     * A connection closed, or fermion ends it: a start does not outlive it after that, however late this is settled.
     *
     * @param connection its identifier
     */
    synchronized void closed(final String connection) {

        if (current.closedAt == null && connection.equals(current.connection)) {
            current.closedAt = clock.getAsLong();
        }
    }

    private void ageAtItsEnd(final Sent ended) {

        ended.age(ended.closedAt == null ? clock.getAsLong() : ended.closedAt);
    }

    /**
     * Fermion said something on a connection: it took what was sent there.
     *
     * @param connection its identifier
     */
    synchronized void heard(final String connection) {

        take(connection);
    }

    /**
     * Takes what was sent on a connection that ended.
     *
     * @param connection its identifier
     * @return the starts, none for a connection already taken or older
     */
    synchronized Sent take(final String connection) {

        final Sent taken;
        if (connection.equals(current.connection)) {
            taken = current;
            current = new Sent(connection);
            ageAtItsEnd(taken);
        }
        else if (connection.equals(former.connection)) {
            taken = former;
            former = new Sent(null);
        }
        else {
            taken = new Sent(null);
        }
        return taken;
    }
}
