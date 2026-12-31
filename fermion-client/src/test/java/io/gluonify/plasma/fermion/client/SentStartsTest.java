package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * What is kept of the starts sent on a connection, and for how long they are in doubt.
 *
 * @author David CABILLIC
 */
class SentStartsTest {

    private static final int MANY = 1_000;

    private final AtomicLong now = new AtomicLong();

    private final SentStarts starts = new SentStarts(now::get);

    private static WrittenStart start(final String correlationId, final long size) {

        return new WrittenStart(correlationId, "w", "x", size);
    }

    private static List<String> ids(final SentStarts.Sent sent) {

        return sent.starts().stream().map(WrittenStart::correlationId).toList();
    }

    @Test
    void theStartsKeptAreBoundedInBytes() {

        starts.opened("c-1");
        starts.sent(start("s-1", SentStarts.KEPT_BYTES - 10), MANY);
        starts.sent(start("s-2", 11), MANY);
        starts.sent(start("s-3", 10), MANY);
        final SentStarts.Sent sent = starts.take("c-1");
        assertEquals(List.of("s-1", "s-3"), ids(sent), "one that still fits is kept");
        assertEquals(new SentStarts.Named(1, "s-2"), sent.beyond());
        assertEquals(new SentStarts.Named(3, "s-1, s-2, s-3"), sent.unknown(), "each may be lost, kept or not");
    }

    @Test
    void aStartLargerThanTheBoundIsKeptAlone() {

        starts.opened("c-1");
        starts.sent(start("s-large", SentStarts.KEPT_BYTES + 1), MANY);
        starts.sent(start("s-2", 1), MANY);
        assertEquals(List.of("s-large"), ids(starts.take("c-1")));
    }

    @Test
    void theBytesAreCountedForEachConnection() {

        starts.opened("c-1");
        starts.sent(start("s-1", SentStarts.KEPT_BYTES), MANY);
        starts.heard("c-1");
        starts.sent(start("s-2", SentStarts.KEPT_BYTES), MANY);
        assertEquals(List.of("s-2"), ids(starts.take("c-1")));
    }

    @Test
    void aStartIsInDoubtUntilTheConnectionHasOutlivedIt() {

        starts.opened("c-1");
        starts.sent(start("s-1", 1), MANY);
        now.addAndGet(1);
        starts.sent(start("s-2", 1), MANY);
        now.addAndGet(SentStarts.DOUBT.toNanos() - 1);
        starts.closed("c-1");
        starts.closed("another");
        now.addAndGet(MANY);
        starts.closed("c-1");
        final SentStarts.Sent before = starts.opened("c-2");
        assertEquals(new SentStarts.Named(1, "s-2"), before.unknown());
        assertEquals(new SentStarts.Named(1, "s-1"), before.outlived());
        final SentStarts.Sent late = starts.take("c-1");
        assertEquals(List.of("s-1", "s-2"), ids(late), "still there for a refusal read late");
        assertEquals(new SentStarts.Named(0, ""), late.unknown(), "named once");
        assertEquals(new SentStarts.Named(0, ""), late.outlived());
    }

    @Test
    void aStartNamedAlreadyIsKeptOnlyForARefusal() {

        starts.opened("c-1");
        starts.doubted(start("s-1", 1), 1);
        starts.doubted(start("s-2", 1), 1);
        final SentStarts.Sent sent = starts.take("c-1");
        assertEquals(List.of("s-1"), ids(sent));
        assertEquals(new SentStarts.Named(1, "s-2"), sent.beyond());
        assertEquals(new SentStarts.Named(0, ""), sent.unknown());
    }
}
