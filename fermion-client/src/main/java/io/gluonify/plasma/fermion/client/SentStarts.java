package io.gluonify.plasma.fermion.client;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;

/**
 * The {@code Start}s sent on a connection since fermion last said something on it, for the connection held now and the one before: they are sent
 * again if that connection turns out never to have been signed in, and only then. Bounded in count and in bytes ({@link #KEPT_BYTES}): past a bound only
 * the first {@link #NAMED} names are kept. The names of those in doubt are bounded too ({@link #DOUBTFUL}). Thread-safe; nothing is sent under its lock.
 *
 * @author David CABILLIC
 */
final class SentStarts {

    /** How many {@code correlationId}s a log line names; the others are counted. */
    static final int NAMED = 100;

    /** Bound on the total UTF-8 size of the starts kept for one connection (16 MiB, the default of {@code result-queue-bytes}); the first is kept whatever its size. */
    static final long KEPT_BYTES = 16L << 20;

    /** Bound on the ids kept of the starts in doubt: past it the oldest are only counted. */
    static final int DOUBTFUL = 10_000;

    /** How many starts were sent since the client started: the rank of the last one. */
    private long rank;

    private Sent current = new Sent(null, 0);

    private Sent former = new Sent(null, 0);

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
            final int more = count - first.size();
            if (more == 0) {
                return new Named(count, names);
            }
            return new Named(count, (names.isEmpty() ? "" : names + " and ") + more + " more");
        }
    }

    /**
     * A start no ping sent after it was answered for yet.
     *
     * @param id   its instance
     * @param rank its rank among those sent
     * @author David CABILLIC
     */
    private record Doubtful(WrittenStart.Id id, long rank) {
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

        /** The first of those not kept, {@link #DOUBTFUL} at most. */
        private final List<WrittenStart.Id> notKeptIds = new ArrayList<>();

        private final Deque<Doubtful> doubtful = new ArrayDeque<>();

        private Names old = new Names();

        private long bytes;

        /** The rank of the last start sent. */
        private long last;

        /** The rank up to which a ping was answered. */
        private long answered;

        private Sent(final String connection, final long rank) {

            this.connection = connection;
            this.last = rank;
            this.answered = rank;
        }

        private void keep(final WrittenStart start, final int bound) {

            if (kept.size() < bound && (kept.isEmpty() || bytes + start.size() <= KEPT_BYTES)) {
                kept.add(start);
                bytes += start.size();
            }
            else {
                notKept.add(start.correlationId());
                if (notKeptIds.size() < DOUBTFUL) {
                    notKeptIds.add(start.id());
                }
            }
        }

        private void doubt(final WrittenStart.Id id, final long itsRank) {

            last = itsRank;
            doubtful.addLast(new Doubtful(id, itsRank));
            if (doubtful.size() > DOUBTFUL) {
                doubtful.removeFirst();
            }
        }

        private void answered(final long upTo) {

            if (upTo <= answered) {
                return;
            }
            final int before = old.count;
            while (!doubtful.isEmpty() && doubtful.peekFirst().rank() <= upTo) {
                old.add(doubtful.removeFirst().id().correlationId());
            }
            old.count = before + (int) (upTo - answered);
            answered = upTo;
        }

        /** The names to say now, which are not said again. */
        private Sent told() {

            final Sent said = new Sent(connection, answered);
            said.last = last;
            said.doubtful.addAll(doubtful);
            said.old = old;
            doubtful.clear();
            answered = last;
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

        /** Their ids, {@link #DOUBTFUL} at most. */
        List<WrittenStart.Id> beyondIds() {

            return notKeptIds;
        }

        /** Those not named yet that fermion may not have read. */
        Named unknown() {

            final Names names = new Names();
            doubtful.forEach(start -> names.add(start.id().correlationId()));
            names.count = (int) (last - answered);
            return names.named();
        }

        /** Their ids, the last {@link #DOUBTFUL}. */
        List<WrittenStart.Id> unknownIds() {

            return doubtful.stream().map(Doubtful::id).toList();
        }

        /** Those not named yet a ping sent after them was answered for: their connection still worked, so they probably arrived. */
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
        current = new Sent(connection, rank);
        return former.told();
    }

    /**
     * No other connection will open.
     *
     * @return the names of the starts of the last one
     */
    synchronized Sent stopped() {

        return current.told();
    }

    /**
     * A start was sent on the connection held now.
     *
     * @param start the start
     * @param bound how many are kept
     */
    synchronized void sent(final WrittenStart start, final int bound) {

        rank++;
        current.keep(start, bound);
        current.doubt(start.id(), rank);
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
     * What a ping sent now answers for.
     *
     * @return the rank of the last start sent
     */
    synchronized long mark() {

        return rank;
    }

    /**
     * A ping was answered: the connection still worked after the starts sent before it.
     *
     * @param connection the connection it came on
     * @param mark       the {@link #mark()} when the ping was sent
     */
    synchronized void answered(final String connection, final long mark) {

        if (connection.equals(current.connection)) {
            current.answered(Math.min(mark, current.last));
        }
    }

    /**
     * How many ids are kept of the starts in doubt on the connection held now.
     *
     * @return the count, {@link #DOUBTFUL} at most
     */
    synchronized int idsInDoubt() {

        return current.doubtful.size();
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
            current = new Sent(connection, rank);
        }
        else if (connection.equals(former.connection)) {
            taken = former;
            former = new Sent(null, rank);
        }
        else {
            taken = new Sent(null, rank);
        }
        return taken;
    }
}
