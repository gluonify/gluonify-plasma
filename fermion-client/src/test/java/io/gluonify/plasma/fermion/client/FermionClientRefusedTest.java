package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.gluonify.plasma.fermion.FermionMsg;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

/**
 * A connection fermion refuses (its token) after the client has sent its frames: nothing answers an accepted {@code auth}, so the results went out on it, and fermion
 * took none of them.
 *
 * @author David CABILLIC
 */
class FermionClientRefusedTest {

    private static final String SUCCESS = "t-success";

    private static final String FAILURE = "t-failure";

    private final ObjectMapper mapper = JsonMapper.builder().build();

    private final PlainFermionFixtures.Link[] next = new PlainFermionFixtures.Link[1];

    private final FermionClient client =
            PlainFermionFixtures.client(Map.of("url", Optional.of("ws://localhost:1")), next, new CopyOnWriteArrayList<>(), mapper, () -> "tok");

    private final FermionClientEndpoint endpoint = new FermionClientEndpoint();

    @BeforeEach
    void wire() {

        endpoint.client = client;
        endpoint.mapper = mapper;
    }

    private void end(final String taskId) {

        final FermionMsg.Command command = new FermionMsg.Command("c-" + taskId, null, "A", Map.of(), "S", taskId);
        final FermionMsg.Result result = SUCCESS.equals(taskId) ? FermionMsg.Result.ok(command, Map.of()) : FermionMsg.Result.failure(command, "disk is gone", "STORAGE");
        client.sendResult(result, mapper.writeValueAsString(result));
    }

    private PlainFermionFixtures.Link connect(final String id) {

        final PlainFermionFixtures.Link link = new PlainFermionFixtures.Link(id);
        next[0] = link;
        client.connect();
        return link;
    }

    private void lose(final PlainFermionFixtures.Link link) {

        link.open = false;
        client.connectionLost(link.connection());
    }

    private void hear(final FermionMsg message) {

        assertNull(endpoint.onMessage(mapper.writeValueAsString(message)));
    }

    private List<String> results(final PlainFermionFixtures.Link link) {

        return link.sent.stream().map(frame -> mapper.readValue(frame, FermionMsg.class)).filter(FermionMsg.Result.class::isInstance)
                .map(frame -> ((FermionMsg.Result) frame).taskId()).toList();
    }

    @Test
    void theResultsSentOnARefusedConnectionAreSentAgainOnTheNextOne() {

        end(SUCCESS);
        end(FAILURE);
        for (int refusals = 0; refusals < 2; refusals++) {
            final PlainFermionFixtures.Link refused = connect("refused-" + refusals);
            assertEquals(List.of(SUCCESS, FAILURE), results(refused));
            hear(new FermionMsg.Error(null, "invalid token"));
            assertEquals(2, client.queuedResultCount(), "fermion took nothing");
            assertNotNull(client.successOf(SUCCESS), "still known: a resend does not run the task again");
            lose(refused);
        }
        final PlainFermionFixtures.Link accepted = connect("accepted");
        assertEquals(List.of(SUCCESS, FAILURE), results(accepted));
        assertEquals(0, client.queuedResultCount());
    }

    @Test
    void aResultThatEndsBetweenTheRefusalAndTheCloseWaits() {

        final PlainFermionFixtures.Link refused = connect("refused");
        hear(new FermionMsg.Error("", "invalid token"));
        end(FAILURE);
        assertEquals(List.of(), results(refused), "nobody would hear it");
        client.reconnect();
        assertEquals(List.of(), results(refused), "nor after a ping that is still answered");
        lose(refused);
        assertEquals(List.of(FAILURE), results(connect("accepted")));
    }

    @Test
    void whatWasSentBeforeFermionSpokeIsDeliveredOnceItDoes() {

        final PlainFermionFixtures.Link link = connect("accepted");
        end(SUCCESS);
        end(FAILURE);
        hear(new FermionMsg.Error("c-other", "workflow missing"));
        hear(new FermionMsg.Error(null, "closed after an error"));
        assertEquals(0, client.queuedResultCount(), "delivered: this is not a refusal of the connection");
        assertNotNull(client.successOf(SUCCESS));
        lose(link);
        assertEquals(List.of(), results(connect("next")), "nothing twice");
    }

    @Test
    void aConnectionThatEndsWithoutARefusalHasTakenItsResults() {

        final PlainFermionFixtures.Link link = connect("silent");
        end(SUCCESS);
        lose(link);
        assertEquals(List.of(), results(connect("next")));
        assertNotNull(client.successOf(SUCCESS), "remembered, for a resend");
    }

    @Test
    void aCancelForgetsAResultSentBeforeFermionSpoke() {

        final PlainFermionFixtures.Link link = connect("refused");
        end(SUCCESS);
        client.cancelQueued(new FermionMsg.Cancel("c-" + SUCCESS, "S", "A", "deleted", false, SUCCESS));
        assertNull(client.successOf(SUCCESS));
        hear(new FermionMsg.Error(null, "invalid token"));
        assertEquals(0, client.queuedResultCount());
        assertTrue(link.sent.size() > 0);
    }
}
