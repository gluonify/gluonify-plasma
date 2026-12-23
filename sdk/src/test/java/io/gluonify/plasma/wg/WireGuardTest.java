package io.gluonify.plasma.wg;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

class WireGuardTest {
    static final String KEY = "A".repeat(43) + "=";
    private static final String GUARD = "ip route replace unreachable 10.77.0.0/16 metric 9999";
    private static final String SHOW = "ip link show wg0";
    private static final String PEERS = "wg show wg0 peers";

    /** The commands run, in order. */
    private final List<String> calls = new ArrayList<>();

    /** A machine where the commands starting with one of these fail. */
    private WireGuard machine(final String... failing) {

        return new WireGuard(Path.of("wg.key"), command -> {
            final String line = String.join(" ", command);
            calls.add(line);
            final boolean fails = List.of(failing).stream().anyMatch(line::startsWith);
            return new WireGuard.Result(fails ? 2 : 0, fails ? "RTNETLINK answers: Operation not permitted\n" : "");
        });
    }

    @Test void theGuardRouteComesBeforeTheInterface() throws Exception {
        machine(SHOW).apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, "ip link add wg0 type wireguard", "wg set wg0 private-key wg.key listen-port 51820", "ip addr add 10.77.0.2/16 dev wg0",
                "ip link set wg0 mtu 1380 up", PEERS), calls);
    }

    @Test void anExistingInterfaceGetsTheGuardRouteAtEachCall() throws Exception {
        final WireGuard wg = machine();
        wg.apply("10.77.0.2", 51820, List.of());
        wg.apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, PEERS, GUARD, SHOW, PEERS), calls, "created by an earlier version, or removed by hand");
    }

    @Test void noTunnelWithoutTheGuardRoute() {
        final WireGuard wg = machine("ip route", SHOW);
        final List<WireGuard.Peer> peers = List.of(new WireGuard.Peer("n-1", KEY, "192.0.2.10:51820", "10.77.0.3"));
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, peers));
        assertEquals(List.of(GUARD), calls, "neither interface nor peer");
        assertTrue(e.getMessage().startsWith("guard route of the mesh not installed, tunnel not configured"), e.getMessage());
        assertTrue(e.getMessage().endsWith(GUARD + " : RTNETLINK answers: Operation not permitted"), e.getMessage());
    }

    @Test void theGuardRouteCoversTheRangeOfTheInterface() throws Exception {
        assertEquals(List.of("ip", "route", "replace", "unreachable", "10.99.0.0/16", "metric", "9999"), WireGuard.guardCommand("10.99.3.4"));
        assertFalse(WireGuard.guardCommand("10.77.0.2").contains("dev"), "bound to no interface: it survives wg0");
        for (String self : new String[] {null, "", "10.77.0.2/16", "fd00::1", "10.77.0"}) {
            assertThrows(IOException.class, () -> WireGuard.guardCommand(self), "range unknown: " + self);
        }
    }

    @Test void aFailedCommandDoesNotShowTheKeyFile() {
        final WireGuard wg = machine(SHOW, "wg set");
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of()));
        assertFalse(e.getMessage().contains("wg.key"), e.getMessage());
        assertFalse(calls.contains("ip link set wg0 mtu 1380 up"), "the interface does not come up");
    }

    @Test void meshAddresses() {
        assertEquals("10.77.0.1", Overlay.address(1));
        assertEquals("10.77.0.255", Overlay.address(255));
        assertEquals("10.77.1.0", Overlay.address(256));
        assertEquals("10.77.255.253", Overlay.address(65_533));
        assertThrows(IllegalStateException.class, () -> Overlay.address(0));
        assertThrows(IllegalStateException.class, () -> Overlay.address(65_534));
        assertTrue(Overlay.contains("10.77.3.4"));
        assertFalse(Overlay.contains("10.200.0.4"));
        assertFalse(Overlay.contains(null));
    }

    @Test void publicKeys() {
        assertTrue(Overlay.validKey(KEY));
        assertFalse(Overlay.validKey("courte"));
        assertFalse(Overlay.validKey(null));
        assertFalse(Overlay.validKey("A".repeat(44)));
    }

    @Test void interfaceCreation() {
        var c = WireGuard.createCommands("10.77.0.2", "/var/lib/gluonify/wg.key", 51820);
        assertEquals(List.of("ip", "link", "add", "wg0", "type", "wireguard"), c.get(0));
        assertEquals(List.of("wg", "set", "wg0", "private-key", "/var/lib/gluonify/wg.key", "listen-port", "51820"), c.get(1));
        assertEquals(List.of("ip", "addr", "add", "10.77.0.2/16", "dev", "wg0"), c.get(2));
        assertEquals(List.of("ip", "link", "set", "wg0", "mtu", "1380", "up"), c.get(3));
    }

    @Test void aPeerOnlyRoutesItsAddress() {
        var p = new WireGuard.Peer("n-1", KEY, "192.0.2.10:51820", "10.77.0.3");
        assertEquals(List.of("wg", "set", "wg0", "peer", KEY, "allowed-ips", "10.77.0.3/32", "persistent-keepalive", "25", "endpoint", "192.0.2.10:51820"), WireGuard.peerCommand(p));
        assertFalse(WireGuard.peerCommand(new WireGuard.Peer("n-2", KEY, null, "10.77.0.4")).contains("endpoint"), "peer without a known endpoint: it will introduce itself");
    }
}
