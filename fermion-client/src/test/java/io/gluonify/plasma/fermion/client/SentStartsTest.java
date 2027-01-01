package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * What is kept of the starts sent on a connection, and until when they are in doubt.
 *
 * @author David CABILLIC
 */
class SentStartsTest {

    private static final int MANY = 1_000;

    private final SentStarts starts = new SentStarts();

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
    void aStartIsInDoubtUntilAPingSentAfterItIsAnswered() {

        starts.opened("c-1");
        starts.sent(start("s-1", 1), MANY);
        final long ping = starts.mark();
        starts.sent(start("s-2", 1), MANY);
        starts.answered("another", starts.mark());
        starts.answered("c-1", ping);
        starts.answered("c-1", ping);
        final SentStarts.Sent before = starts.opened("c-2");
        assertEquals(new SentStarts.Named(1, "s-2"), before.unknown());
        assertEquals(new SentStarts.Named(1, "s-1"), before.outlived());
        final SentStarts.Sent late = starts.take("c-1");
        assertEquals(List.of("s-1", "s-2"), ids(late), "still there for a refusal read late");
        assertEquals(new SentStarts.Named(0, ""), late.unknown(), "named once");
        assertEquals(new SentStarts.Named(0, ""), late.outlived());
    }

    @Test
    void anAnswerToAnEarlierPingSaysNothingOfTheStartsThatFollowAWordOfFermion() {

        starts.opened("c-1");
        starts.sent(start("s-1", 1), MANY);
        final long ping = starts.mark();
        starts.heard("c-1");
        starts.sent(start("s-2", 1), MANY);
        starts.answered("c-1", ping);
        assertEquals(new SentStarts.Named(1, "s-2"), starts.take("c-1").unknown());
    }

    @Test
    void theIdsInDoubtAreBoundedAndTheOthersCounted() {

        starts.opened("c-1");
        final int count = SentStarts.DOUBTFUL + 50;
        for (int i = 1; i <= count; i++) {
            starts.sent(start("s-" + i, 1), 1);
        }
        final long ping = starts.mark();
        starts.sent(start("s-last", 1), 1);
        assertEquals(SentStarts.DOUBTFUL, starts.idsInDoubt());
        starts.answered("c-1", 10);
        starts.answered("c-1", ping);
        assertEquals(1, starts.idsInDoubt());
        final SentStarts.Sent sent = starts.take("c-1");
        assertEquals(new SentStarts.Named(1, "s-last"), sent.unknown());
        assertEquals(count, sent.outlived().count(), "those whose id is no longer kept too");
        assertTrue(sent.outlived().names().startsWith("s-52, s-53, "));
        assertTrue(sent.outlived().names().endsWith(", s-151 and " + (count - SentStarts.NAMED) + " more"));
    }

    @Test
    void theIdsNotKeptAreBounded() {

        starts.opened("c-1");
        for (int i = 0; i <= 1 + UnansweredStarts.LIMIT; i++) {
            starts.sent(start("s-" + i, 1), 1);
        }
        final SentStarts.Sent sent = starts.take("c-1");
        assertEquals(1 + UnansweredStarts.LIMIT, sent.beyond().count());
        assertEquals(UnansweredStarts.LIMIT, sent.beyondIds().size());
    }

    @Test
    void theCountOfTheStartsInDoubtIsWhole() {

        starts.opened("c-1");
        final int count = SentStarts.DOUBTFUL + 50;
        for (int i = 1; i <= count; i++) {
            starts.sent(start("s-" + i, 1), 1);
        }
        assertEquals(count, starts.take("c-1").unknown().count());
        starts.sent(start("s-old", 1), 1);
        for (int i = 1; i <= SentStarts.DOUBTFUL; i++) {
            starts.sent(start("r-" + i, 1), 1);
        }
        starts.answered("c-1", count + 1);
        assertEquals(new SentStarts.Named(1, "1 more"), starts.take("c-1").outlived(), "its id was let go");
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
