package io.gluonify.plasma.fermion.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.gluonify.plasma.fermion.FermionMsg;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The client against the fake fermion when the application stops: its connection is closed and never reopened, its queue never replayed.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(FermionClientShutdownTest.OwnNode.class)
class FermionClientShutdownTest {

    private static final String NODE = "orders-7";

    /**
     * A node of its own, in an application of its own, so that the shutdown leaves the other tests' client connected.
     *
     * @author David CABILLIC
     */
    public static class OwnNode implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            return Map.of("gluonify.fermion.client.node-id", "7");
        }
    }

    @Inject
    FermionClient client;

    private static boolean nodeOpen() {

        return FakeFermionServer.OPEN.stream().anyMatch(c -> NODE.equals(c.pathParam("nodeId")));
    }

    private static boolean nodeSentAStart() {

        return FakeFermionServer.FRAMES.stream().anyMatch(f -> NODE.equals(f.nodeId()) && f.msg() instanceof FermionMsg.Start);
    }

    @Test
    void theShutdownClosesTheConnectionWhichIsNeverReopenedForAStartSubmittedAfter() {

        FakeFermionServer.accepting = true;
        Waits.until("client connected", () -> client.isConnected() && nodeOpen(), Duration.ofSeconds(20));
        final int sessions = FakeFermionServer.sessions;

        client.onStop(new ShutdownEvent());

        assertFalse(client.isConnected());
        Waits.until("the server sees the channel closed", () -> !nodeOpen(), Duration.ofSeconds(10));
        final Map<String, Object> payload = Map.of();
        assertThrows(FermionStoppedException.class, () -> client.startWorkflow("order-flow", "late", payload));
        assertEquals(0, client.pendingCount(), "not kept");
        Waits.holds("no reconnection over several reconnect intervals (1 s)", () -> sessions == FakeFermionServer.sessions && !nodeOpen(),
                Duration.ofMillis(2500));
        assertFalse(nodeSentAStart(), "nothing leaves any more");
    }
}
