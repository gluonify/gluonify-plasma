package io.gluonify.plasma.fermion.client;

import io.gluonify.plasma.fermion.FermionMsg;
import java.util.ArrayList;
import java.util.List;

/**
 * The {@code Start}s sent on a connection before fermion said anything on it, for the connection held now and the one before: they are sent
 * again if that connection turns out never to have been signed in, and only then. Bounded: past the bound they are counted, not kept.
 * Thread-safe; nothing is sent under its lock.
 *
 * @author David CABILLIC
 */
final class SentStarts {

    private static final Sent NONE = new Sent(null, List.of(), 0);

    private Sent current = NONE;

    private Sent former = NONE;

    /**
     * The starts sent on one connection.
     *
     * @param connection its identifier
     * @param starts     the first ones, oldest first
     * @param beyond     how many more were sent
     * @author David CABILLIC
     */
    record Sent(String connection, List<FermionMsg.Start> starts, int beyond) {

        private boolean on(final String id) {

            return id.equals(connection);
        }
    }

    /**
     * A new connection.
     *
     * @param connection its identifier
     */
    synchronized void opened(final String connection) {

        former = current;
        current = new Sent(connection, List.of(), 0);
    }

    /**
     * A start was sent on the connection held now.
     *
     * @param start the start
     * @param bound how many are kept
     */
    synchronized void sent(final FermionMsg.Start start, final int bound) {

        if (current.starts().size() >= bound) {
            current = new Sent(current.connection(), current.starts(), current.beyond() + 1);
            return;
        }
        final List<FermionMsg.Start> starts = new ArrayList<>(current.starts());
        starts.add(start);
        current = new Sent(current.connection(), List.copyOf(starts), current.beyond());
    }

    /**
     * Takes what was sent on a connection: fermion spoke on it, or ended it.
     *
     * @param connection its identifier
     * @return the starts, none for a connection already taken or older
     */
    synchronized Sent take(final String connection) {

        if (current.on(connection)) {
            final Sent taken = current;
            current = new Sent(connection, List.of(), 0);
            return taken;
        }
        if (former.on(connection)) {
            final Sent taken = former;
            former = NONE;
            return taken;
        }
        return NONE;
    }
}
