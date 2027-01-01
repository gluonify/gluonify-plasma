package io.gluonify.plasma.fermion.client;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.stream.Stream;

/**
 * The starts given to the connection held now that fermion did not answer for: when it ends, the application is told that they may have started
 * ({@link StartReports}). A frame about another execution shows that fermion accepted the connection, not that it read the starts sent just before: those are
 * followed until the connection shows that it still works {@link #OUTLIVED} after them, and one whose send failed until the end. The same rule as the Python kit's. Bounded to {@link #LIMIT} each
 * side of the last frame, the oldest let go. Thread-safe; nothing is sent under its lock.
 *
 * @author David CABILLIC
 */
final class UnansweredStarts {

    /** Bound on the starts followed since fermion's last frame, and on those followed since before it. */
    static final int LIMIT = 10_000;

    /**
     * How long after its send a start counts as arrived, once fermion spoke and when the other side still gives a sign of life. The same as the
     * Python kit's, which derives it from its ping settings: 20 s, 20 s and 10 s, plus 5 s. No setting of this client shortens it.
     */
    static final Duration OUTLIVED = Duration.ofSeconds(55);

    private final LongSupplier clock;

    private final Deque<Entry> since = new ArrayDeque<>();

    /** Those fermion spoke after, by instance. */
    private final Map<String, Entry> before = new LinkedHashMap<>();

    private String connection;

    private boolean closed;

    /**
     * None yet.
     *
     * @param clock nanoseconds, from any origin
     */
    UnansweredStarts(final LongSupplier clock) {

        this.clock = clock;
    }

    /**
     * A start given to the connection. Its fields are guarded by the lock of the whole.
     *
     * @author David CABILLIC
     */
    static final class Entry {

        private final WrittenStart.Id id;

        private long sentAt;

        /** Its send ended well: not while it is under way, nor when it failed. */
        private boolean sent;

        private Entry(final WrittenStart.Id id) {

            this.id = id;
        }
    }

    /**
     * A new connection.
     *
     * @param opened its identifier
     * @return the starts of the one before that are in doubt
     */
    synchronized List<WrittenStart.Id> opened(final String opened) {

        final List<WrittenStart.Id> left = drain();
        connection = opened;
        closed = false;
        return left;
    }

    /**
     * A start is about to be sent: fermion may answer before its send ends.
     *
     * @param id the start
     * @return the entry, for {@link #sent} or {@link #neverLeft}; neither when its send fails
     */
    synchronized Entry sending(final WrittenStart.Id id) {

        final Entry entry = new Entry(id);
        since.addLast(entry);
        if (since.size() > LIMIT) {
            since.removeFirst();
        }
        return entry;
    }

    /**
     * Its send ended well.
     *
     * @param entry the start
     */
    synchronized void sent(final Entry entry) {

        entry.sentAt = clock.getAsLong();
        entry.sent = true;
    }

    /**
     * Its connection had closed before: nothing left.
     *
     * @param entry the start
     */
    synchronized void neverLeft(final Entry entry) {

        since.remove(entry);
        before.remove(entry.id.correlationId(), entry);
    }

    /**
     * Fermion said something about an execution: it answered for the start that bears its name, and for no other.
     *
     * @param from          the connection it came on
     * @param correlationId the instance, {@code null} for none
     */
    synchronized void heard(final String from, final String correlationId) {

        if (!from.equals(connection)) {
            return;
        }
        for (final Entry entry : since) { // in the order of their sends, an instance sent again included
            before.remove(entry.id.correlationId());
            before.put(entry.id.correlationId(), entry);
        }
        since.clear();
        before.remove(correlationId);
        dropOutlived();
        final Iterator<Entry> oldest = before.values().iterator();
        for (int over = before.size() - LIMIT; over > 0; over--) {
            oldest.next();
            oldest.remove();
        }
    }

    /**
     * The other side answered a ping: the network still worked. Through an ingress, which answers it itself, this says nothing of fermion, so a start it did not
     * speak after stays in doubt.
     *
     * @param from the connection it came on
     */
    synchronized void alive(final String from) {

        if (from.equals(connection)) {
            dropOutlived();
        }
    }

    /** Called on a sign of life only: a network that died may be noticed long after, and the time that went by then proves nothing. */
    private void dropOutlived() {

        final long now = clock.getAsLong();
        final Iterator<Entry> oldest = before.values().iterator();
        while (oldest.hasNext()) {
            final Entry entry = oldest.next();
            if (entry.sent && now - entry.sentAt < OUTLIVED.toNanos()) {
                return; // those after it left later
            }
            if (entry.sent) {
                oldest.remove();
            }
        }
    }

    /**
     * A connection closed, or fermion ends it.
     *
     * @param ended its identifier
     * @return whether starts are to be settled: once for a connection, never for a former one
     */
    synchronized boolean closed(final String ended) {

        if (closed || !ended.equals(connection)) {
            return false;
        }
        closed = true;
        return !since.isEmpty() || !before.isEmpty();
    }

    /**
     * Takes the starts of a connection that ended.
     *
     * @param ended its identifier
     * @return those in doubt, none for a former connection or one already settled
     */
    synchronized List<WrittenStart.Id> take(final String ended) {

        return ended.equals(connection) ? drain() : List.of();
    }

    /**
     * Takes the starts of the last connection, which the stop of the application ends.
     *
     * @return those in doubt
     */
    synchronized List<WrittenStart.Id> stopped() {

        return drain();
    }

    private List<WrittenStart.Id> drain() {

        final List<WrittenStart.Id> left = Stream.concat(before.values().stream(), since.stream()).map(entry -> entry.id).toList();
        before.clear();
        since.clear();
        return left;
    }
}
