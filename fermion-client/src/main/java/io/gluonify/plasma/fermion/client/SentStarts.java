package io.gluonify.plasma.fermion.client;

import java.util.ArrayList;
import java.util.List;

/**
 * The {@code Start}s sent on a connection since fermion last said something on it, for the connection held now and the one before: they are sent
 * again if that connection turns out never to have been signed in, and only then. Bounded: past the bound they are counted, not kept.
 * Thread-safe; nothing is sent under its lock.
 *
 * @author David CABILLIC
 */
final class SentStarts {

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

        private int beyondCount;

        private WrittenStart failedSend;

        private Sent(final String connection) {

            this.connection = connection;
        }

        /** The first ones, oldest first. */
        List<WrittenStart> starts() {

            return kept;
        }

        /** How many more were sent. */
        int beyond() {

            return beyondCount;
        }

        /** The one whose send failed, {@code null} for none: fermion may have received it, though it is still queued. */
        WrittenStart failed() {

            return failedSend;
        }
    }

    /**
     * A new connection.
     *
     * @param connection its identifier
     */
    synchronized void opened(final String connection) {

        former = current;
        current = new Sent(connection);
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
