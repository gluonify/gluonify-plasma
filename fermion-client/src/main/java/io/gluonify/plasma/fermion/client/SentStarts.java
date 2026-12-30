package io.gluonify.plasma.fermion.client;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The {@code Start}s sent on a connection since fermion last said something on it, for the connection held now and the one before: they are sent
 * again if that connection turns out never to have been signed in, and only then. Bounded: past the bound only the first {@link #NAMED} names are kept.
 * Thread-safe; nothing is sent under its lock.
 *
 * @author David CABILLIC
 */
final class SentStarts {

    /** How many {@code correlationId}s a log line names; the others are counted. */
    static final int NAMED = 100;

    private Sent current = new Sent(null);

    private Sent former = new Sent(null);

    /**
     * The starts sent on one connection. Once taken, it belongs to the taker.
     *
     * @author David CABILLIC
     */
    static final class Sent {

        private final String connection;

        private final List<WrittenStart> kept = new ArrayList<>();

        private final List<String> beyondNames = new ArrayList<>();

        private int beyondCount;

        private boolean told;

        private WrittenStart failedSend;

        private Sent(final String connection) {

            this.connection = connection;
        }

        /** The first ones, oldest first. */
        List<WrittenStart> starts() {

            return kept;
        }

        /** Those sent past the bound, not kept. */
        Named beyond() {

            return Named.of(beyondCount, beyondNames.stream());
        }

        /** Those not named yet: every one, or none when the next connection has opened since. */
        Named untold() {

            return told ? Named.of(0, Stream.empty()) : Named.of(kept.size() + beyondCount, Stream.concat(kept.stream().map(WrittenStart::correlationId), beyondNames.stream()));
        }

        /** The one whose send failed, {@code null} for none: fermion may have received it, though it is still queued. */
        WrittenStart failed() {

            return failedSend;
        }
    }

    /**
     * Some starts, for a log line.
     *
     * @param count how many
     * @param names the {@code correlationId}s of the first {@link #NAMED}
     * @author David CABILLIC
     */
    record Named(int count, String names) {

        private static Named of(final int count, final Stream<String> ids) {

            final String names = ids.limit(NAMED).collect(Collectors.joining(", "));
            return new Named(count, count > NAMED ? names + " and " + (count - NAMED) + " more" : names);
        }
    }

    /**
     * A new connection.
     *
     * @param connection its identifier
     * @return the starts of the one before, on which fermion had said nothing since; they are kept, for a refusal read late
     */
    synchronized Named opened(final String connection) {

        former = current;
        current = new Sent(connection);
        final Named names = former.untold();
        former.told = true;
        return names;
    }

    /**
     * A start was sent on the connection held now: the oldest queued, hence the one whose send had failed, if any.
     *
     * @param start the start
     * @param bound how many are kept
     */
    synchronized void sent(final WrittenStart start, final int bound) {

        current.failedSend = null;
        if (current.kept.size() < bound) {
            current.kept.add(start);
        }
        else {
            current.beyondCount++;
            if (current.beyondNames.size() < NAMED) {
                current.beyondNames.add(start.correlationId());
            }
        }
    }

    /**
     * The send of a start failed on the connection held now; it stays queued.
     *
     * @param start the start
     */
    synchronized void failed(final WrittenStart start) {

        current.failedSend = start;
    }

    /**
     * Fermion said something on a connection: it took what was sent there. The start whose send failed is still queued, so it is still followed.
     *
     * @param connection its identifier
     */
    synchronized void heard(final String connection) {

        final WrittenStart queued = take(connection).failedSend;
        if (connection.equals(current.connection)) {
            current.failedSend = queued;
        }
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
