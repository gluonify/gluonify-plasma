package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Which starts are in doubt when a connection ends.
 *
 * @author David CABILLIC
 */
class UnansweredStartsTest {

    private static final String CONNECTION = "c-1";

    /** What the README promises. */
    private static final int TEN_THOUSAND = 10_000;

    private final AtomicLong now = new AtomicLong();

    private final UnansweredStarts starts = new UnansweredStarts(now::get);

    @BeforeEach
    void open() {

        starts.opened(CONNECTION);
    }

    private UnansweredStarts.Entry sending(final String correlationId) {

        return starts.sending(new WrittenStart.Id(correlationId));
    }

    private void send(final String correlationId) {

        starts.sent(sending(correlationId));
    }

    private List<String> left() {

        return starts.take(CONNECTION).stream().map(WrittenStart.Id::correlationId).toList();
    }

    @Test
    void aStartCountsAsArrivedWhenTheConnectionWorksFiftyFiveSecondsAfterItOnceFermionSpoke() {

        send("s-1");
        now.addAndGet(1);
        send("s-2");
        starts.heard(CONNECTION, "other");
        now.addAndGet(Duration.ofSeconds(55).toNanos() - 1);
        starts.alive("former");
        starts.alive(CONNECTION);
        assertEquals(List.of("s-2"), left());
        send("s-3");
        now.addAndGet(Duration.ofHours(1).toNanos());
        starts.alive(CONNECTION);
        assertEquals(List.of("s-3"), left(), "never while fermion says nothing");
    }

    @Test
    void theAnswerToAPingOfAFormerConnectionSaysNothing() {

        send("s-1");
        starts.heard(CONNECTION, "other");
        now.addAndGet(Duration.ofHours(1).toNanos());
        starts.alive("former");
        assertEquals(List.of("s-1"), left());
    }

    @Test
    void timeAloneDoesNotShowThatAStartArrived() {

        send("s-1");
        starts.heard(CONNECTION, "other");
        now.addAndGet(Duration.ofHours(1).toNanos());
        starts.closed(CONNECTION);
        assertEquals(List.of("s-1"), left(), "the network may have died just after it");
    }

    @Test
    void anotherAnswerAlsoShowsThatTheConnectionWorks() {

        send("s-1");
        final UnansweredStarts.Entry failed = sending("s-2");
        send("s-3");
        starts.heard(CONNECTION, "other");
        now.addAndGet(Duration.ofSeconds(55).toNanos());
        starts.heard(CONNECTION, "other");
        assertEquals(List.of("s-2"), left(), "its send failed: " + failed);
    }

    @Test
    void aStartStillBeingSentIsInDoubtHoweverLong() {

        final UnansweredStarts.Entry slow = sending("s-1");
        starts.heard(CONNECTION, "other");
        now.addAndGet(Duration.ofHours(1).toNanos());
        starts.heard(CONNECTION, null);
        starts.sent(slow);
        assertEquals(List.of("s-1"), left(), "fifty-five seconds from the end of its send");
    }

    @Test
    void oneThatNeverLeftIsForgotten() {

        final UnansweredStarts.Entry first = sending("s-1");
        starts.neverLeft(first);
        final UnansweredStarts.Entry second = sending("s-2");
        starts.heard(CONNECTION, "other");
        starts.neverLeft(second);
        assertEquals(List.of(), left());
    }

    @Test
    void anotherConnectionSaysNothing() {

        send("s-1");
        starts.heard("former", "s-1");
        assertFalse(starts.closed("former"));
        assertEquals(List.of(), starts.take("former"));
        assertEquals(List.of("s-1"), left());
    }

    @Test
    void aConnectionIsToBeSettledOnce() {

        send("s-1");
        assertTrue(starts.closed(CONNECTION));
        assertFalse(starts.closed(CONNECTION));
        starts.opened("c-2");
        assertFalse(starts.closed("c-2"), "nothing was sent on it");
        starts.opened("c-3");
        send("s-2");
        starts.heard("c-3", "other");
        assertTrue(starts.closed("c-3"));
    }

    @Test
    void theStartsFollowedAreBoundedTheOldestLetGo() {

        for (int i = 0; i <= TEN_THOUSAND; i++) {
            send("s-" + i);
        }
        starts.heard(CONNECTION, "other");
        send("s-last");
        starts.heard(CONNECTION, "other");
        final List<String> left = left();
        assertEquals(TEN_THOUSAND, left.size());
        assertEquals("s-2", left.getFirst());
        assertEquals("s-last", left.getLast());
    }
}
