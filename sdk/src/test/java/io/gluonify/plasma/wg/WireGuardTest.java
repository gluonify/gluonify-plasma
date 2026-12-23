package io.gluonify.plasma.wg;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class WireGuardTest {
    static final String KEY = "A".repeat(43) + "=";
    private static final String GUARD = "ip route replace unreachable 10.77.0.0/16 metric 9999";
    private static final String SHOW = "ip link show wg0";
    private static final String PEERS = "wg show wg0 peers";
    private static final String PORT = "wg show wg0 listen-port";
    private static final String ADDRESS = "ip -4 addr show dev wg0";
    private static final String BRING_UP = "ip link set wg0 mtu 1380 up";
    private static final String SET_KEY = "wg set wg0 private-key wg.key listen-port 51820";
    private static final String OWN_KEY = "wg pubkey";
    private static final String SHOWN_KEY = "wg show wg0 public-key";
    private static final String FLUSH = "ip -4 addr flush dev wg0";
    private static final String ADD = "ip addr add 10.77.0.2/16 dev wg0";
    private static final String RIGHT_ADDRESS = "    inet 10.77.0.2/16 scope global wg0\n";
    private static final String FLAGS_UP = "POINTOPOINT,NOARP,UP,LOWER_UP";
    private static final String FLAGS_DOWN = "POINTOPOINT,NOARP";

    @TempDir Path dir;

    /** The commands run, in order. */
    private final List<String> calls = new ArrayList<>();

    /** What the interface of the machine is, when it exists. */
    private String flags = FLAGS_UP;
    private String key = KEY;
    private String peers = "";
    private String linkFailure = "Device \"wg0\" does not exist.\n";
    private String mtu = "1380";
    private String listening = "51820";
    private String inet = RIGHT_ADDRESS;

    private String answer(final String line) {

        return switch (line) {
            case SHOW -> "7: wg0: <" + flags + "> mtu " + mtu + " qdisc noqueue state UNKNOWN mode DEFAULT group default qlen 1000\n    link/none\n";
            case OWN_KEY -> KEY + "\n";
            case SHOWN_KEY -> key + "\n";
            case PEERS -> peers;
            case PORT -> listening + "\n";
            case ADDRESS -> "7: wg0: <" + flags + "> mtu " + mtu + " qdisc noqueue state UNKNOWN group default qlen 1000\n" + inet;
            default -> "";
        };
    }

    /** Applies the wanted state, and gives the lines logged. */
    private List<String> logged(final WireGuard wg) throws Exception {

        final List<String> lines = new ArrayList<>();
        final Handler handler = new Handler() {

            @Override
            public void publish(final LogRecord entry) {

                lines.add(new SimpleFormatter().formatMessage(entry));
            }

            @Override
            public void flush() {

                // nothing is buffered
            }

            @Override
            public void close() {

                // nothing to release
            }
        };
        final Logger log = Logger.getLogger(WireGuard.class.getName());
        log.addHandler(handler);
        try {
            wg.apply("10.77.0.2", 51820, List.of());
        } finally {
            log.removeHandler(handler);
        }
        return lines;
    }

    private Path keyFile() {

        try {
            return Files.writeString(dir.resolve("wg.key"), "private\n");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** A machine where the commands starting with one of these fail. */
    private WireGuard machine(final String... failing) {

        return new WireGuard(keyFile(), (command, input) -> {
            final String line = String.join(" ", command).replace(dir + "/", "");
            calls.add(line);
            final boolean fails = List.of(failing).stream().anyMatch(line::startsWith);
            if (!fails) return new WireGuard.Result(0, answer(line));
            return line.equals(SHOW) ? new WireGuard.Result(1, linkFailure) : new WireGuard.Result(2, "RTNETLINK answers: Operation not permitted\n");
        });
    }

    @Test void theGuardRouteComesBeforeTheInterface() throws Exception {
        machine(SHOW).apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, "ip link add wg0 type wireguard", "wg set wg0 private-key wg.key listen-port 51820", "ip addr add 10.77.0.2/16 dev wg0",
                "ip link set wg0 mtu 1380 up"), calls);
    }

    @Test void anExistingInterfaceGetsTheGuardRouteAtEachCall() throws Exception {
        final WireGuard wg = machine();
        wg.apply("10.77.0.2", 51820, List.of());
        wg.apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, ADDRESS), calls, "created by an earlier version, or removed by hand");
    }

    @Test void anInterfaceUpAndRightIsOnlyRead() throws Exception {
        assertEquals(List.of(), logged(machine()), "no line at each call");
        assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, ADDRESS), calls);
    }

    @Test void anInterfaceDownIsBroughtUp() throws Exception {
        flags = FLAGS_DOWN;
        assertEquals(List.of("wg0 was down: repaired"), logged(machine()));
        assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, BRING_UP), calls);
    }

    @Test void aCarrierWithoutTheUpFlagIsDown() throws Exception {
        flags = "POINTOPOINT,NOARP,LOWER_UP";
        machine().apply("10.77.0.2", 51820, List.of());
        assertTrue(calls.contains(BRING_UP), calls.toString());
    }

    @Test void anotherAddressIsReplaced() throws Exception {
        inet = "    inet 10.77.0.9/16 scope global wg0\n    inet 10.77.0.2/16 scope global secondary wg0\n";
        assertEquals(List.of("wg0 had the address [10.77.0.9/16, 10.77.0.2/16] instead of 10.77.0.2/16: repaired"), logged(machine()));
        assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, FLUSH, ADD), calls, "removed first: the kernel removes the later ones with the first");
    }

    @Test void anotherListenPortIsReplaced() throws Exception {
        listening = "40000";
        assertEquals(List.of("wg0 had this machine's key and listened on port 40000 instead of 51820: repaired"), logged(machine()));
        assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, SET_KEY, ADDRESS), calls);
    }

    @Test void anotherPrivateKeyIsReplacedAndNeverLogged() throws Exception {
        for (String other : new String[] {"B".repeat(43) + "=", "(none)"}) {
            key = other;
            calls.clear();
            final List<String> lines = logged(machine());
            assertEquals(List.of("wg0 had another private key and listened on port 51820 instead of 51820: repaired"), lines);
            assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, SET_KEY, ADDRESS), calls);
        }
    }

    @Test void anotherMtuIsReplaced() throws Exception {
        for (String other : new String[] {"1420", "13800"}) {
            mtu = other;
            calls.clear();
            assertEquals(List.of("wg0 had another MTU than 1380: repaired"), logged(machine()));
            assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, BRING_UP), calls);
        }
    }

    @Test void thePublicKeyIsReadFromTheAnswerOfWg() throws Exception {
        assertEquals(KEY, machine().publicKey());
        final WireGuard failing = machine(OWN_KEY);
        assertTrue(assertThrows(IOException.class, failing::publicKey).getMessage().startsWith("wg pubkey: RTNETLINK"));
        final WireGuard silent = new WireGuard(keyFile(), (command, input) -> new WireGuard.Result(0, "nonsense"));
        assertEquals("wg pubkey: no public key in the answer", assertThrows(IOException.class, silent::publicKey).getMessage());
    }

    @Test void aContestedInterfaceIsLeftAloneAfterThreeRepairs() throws Exception {
        inet = "    inet 10.77.0.5/16 scope global wg0\n";
        key = "B".repeat(43) + "=";
        final WireGuard wg = machine();
        final List<String> lines = new ArrayList<>();
        for (int i = 0; i < 20; i++) lines.addAll(logged(wg));
        assertEquals(3, count(FLUSH));
        assertEquals(3, count(ADD));
        assertEquals(3, count(SET_KEY));
        assertEquals(7, lines.size(), "three repairs of two properties, then one error: " + lines);
        assertTrue(lines.get(6).startsWith("another program sets the private key or port, address of wg0"), lines.get(6));
        assertTrue(lines.get(6).contains("gluonify.strange.wireguard.shared=true"), lines.get(6));
        assertFalse(String.join("", lines).contains(key), "a key is never logged");
        inet = RIGHT_ADDRESS;
        key = KEY;
        assertEquals(List.of(), logged(wg));
        inet = "";
        assertEquals(List.of("wg0 had the address [] instead of 10.77.0.2/16: repaired"), logged(wg), "a right reading starts the repairs again");
    }

    @Test void aThirdRepairThatHoldsIsNotAContest() throws Exception {
        final WireGuard wg = machine();
        final List<String> lines = new ArrayList<>();
        flags = FLAGS_DOWN;
        for (int i = 0; i < 3; i++) lines.addAll(logged(wg));
        flags = FLAGS_UP;
        lines.addAll(logged(wg));
        assertEquals(List.of("wg0 was down: repaired", "wg0 was down: repaired", "wg0 was down: repaired"), lines);
    }

    @Test void onlyTheContestedPropertyIsLeftAlone() throws Exception {
        mtu = "1420";
        final WireGuard wg = machine();
        for (int i = 0; i < 20; i++) logged(wg);
        assertEquals(3, count(BRING_UP));
        listening = "40000";
        assertEquals(1, logged(wg).size());
        assertEquals(1, count(SET_KEY));
    }

    @Test void repairsWithARightReadingInBetweenNeverStop() throws Exception {
        final WireGuard wg = machine();
        for (int i = 0; i < 10; i++) {
            flags = FLAGS_DOWN;
            assertEquals(List.of("wg0 was down: repaired"), logged(wg));
            flags = FLAGS_UP;
            assertEquals(List.of(), logged(wg));
        }
    }

    @Test void aRepairThatFailsIsTriedAgain() throws Exception {
        inet = "";
        final WireGuard wg = machine("ip addr add");
        for (int i = 0; i < 5; i++) assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of()));
        assertEquals(5, count(ADD), "no other program: the cause is the failure, which the caller logs");
    }

    private long count(final String command) {

        return calls.stream().filter(command::equals).count();
    }

    @Test void anInterruptedCreationIsFinished() throws Exception {
        flags = FLAGS_DOWN;
        mtu = "1420";
        key = "(none)";
        listening = "0";
        inet = "";
        machine().apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, PEERS, OWN_KEY, SHOWN_KEY, PORT, SET_KEY, ADDRESS, FLUSH, ADD, BRING_UP), calls);
    }

    @Test void noTunnelWithoutTheGuardRoute() {
        final WireGuard wg = machine("ip route", SHOW);
        final List<WireGuard.Peer> peers = List.of(new WireGuard.Peer("n-1", KEY, "192.0.2.10:51820", "10.77.0.3"));
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, peers));
        assertEquals(List.of(GUARD, SHOW), calls, "neither interface nor peer");
        assertTrue(e.getMessage().startsWith("guard route of the mesh not installed: no tunnel is created"), e.getMessage());
        assertTrue(e.getMessage().endsWith(GUARD + " : RTNETLINK answers: Operation not permitted"), e.getMessage());
    }

    @Test void theGuardRouteCoversEveryMeshAddress() {
        assertEquals(GUARD, String.join(" ", WireGuard.guardCommand()), "bound to no interface: it survives wg0");
        for (long n : new long[] {1, 255, 65_533}) assertTrue(Overlay.address(n).startsWith(Overlay.SUBNET.replace("0.0/16", "")));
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

    private static String key(final int n) {

        return String.valueOf((char) ('C' + n)).repeat(43) + "=";
    }

    private static WireGuard.Peer peer(final int n, final String endpoint) {

        return new WireGuard.Peer("n-" + n, key(n), endpoint, "10.77.0." + (10 + n));
    }

    private static String removal(final int n) {

        return "wg set wg0 peer " + key(n) + " remove";
    }

    private List<String> set() {

        return calls.stream().filter(c -> c.contains("allowed-ips")).map(c -> c.substring(c.indexOf("peer ") + 5, c.indexOf("peer ") + 6)).toList();
    }

    @Test void aRevokedPeerIsRemovedEvenWithoutTheGuardRoute() {
        peers = key(0) + "\n" + key(1) + "\n";
        flags = FLAGS_DOWN;
        final WireGuard wg = machine("ip route");
        final List<WireGuard.Peer> wanted = List.of(peer(1, null), peer(2, null));
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, wanted));
        assertEquals(List.of(GUARD, SHOW, PEERS, removal(0)), calls, "not repaired, no peer added");
        assertTrue(e.getMessage().contains("an existing one is left as it was"), e.getMessage());
    }

    @Test void aFailedRepairStopsNeitherTheOtherRepairsNorThePeers() {
        peers = key(0) + "\n" + key(3) + "\n";
        listening = "40000";
        flags = FLAGS_DOWN;
        final WireGuard wg = machine("wg set wg0 private-key", removal(0));
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(1, null))));
        assertTrue(calls.containsAll(List.of(removal(0), removal(3), BRING_UP)), calls.toString());
        assertEquals(List.of("D"), set());
        assertTrue(e.getMessage().startsWith("wg set wg0 peer … remove : "), "the first failure: " + e.getMessage());
        assertFalse(e instanceof WireGuard.IncompleteMeshException);
    }

    @Test void anUnreadableInterfaceIsNotTakenForAbsent() {
        linkFailure = "Cannot open netlink socket: Address family not supported by protocol\n";
        peers = key(0);
        final WireGuard wg = machine(SHOW);
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(1, null))));
        assertEquals(List.of(GUARD, SHOW, PEERS, removal(0)), calls);
        assertEquals("ip link show wg0 : Cannot open netlink socket: Address family not supported by protocol", e.getMessage());
    }

    @Test void aFailingPeerDoesNotStopTheOthers() {
        final WireGuard wg = machine("wg set wg0 peer " + key(0));
        final IOException e = assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(0, "192.0.2.1:51820"), peer(1, "192.0.2.2:51820"))));
        assertEquals(List.of("C", "D"), set());
        assertTrue(e.getMessage().startsWith("peer n-0 of the mesh not set: "), e.getMessage());
        assertFalse(e.getMessage().contains(key(0)), "never a key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.1:51820", "[fd00::1]:51820", "fd00::1:51820", "[fe80::1%eth0]:51820", "node-1.example.org:51820", "node1:1", "1node.example:65535"})
    void anAddressOrAHostNameIsAnEndpoint(final String endpoint) throws Exception {

        machine().apply("10.77.0.2", 51820, List.of(peer(0, endpoint)));
        assertTrue(calls.get(calls.size() - 1).endsWith(" endpoint " + endpoint), calls.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"node 1:51820", "-node:51820", "node-:51820", "a..b:51820", "node_1:51820", ":51820", "node", "node:0", "node:65536", "node:http", "node:", "nœud:51820", "a;b:51820",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:51820"})
    void anotherEndpointIsRefusedBeforeAnyCommand(final String endpoint) {

        final WireGuard wg = machine();
        final List<WireGuard.Peer> wanted = List.of(peer(0, endpoint), peer(1, null));
        final IOException e = assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, wanted));
        assertEquals(List.of("D"), set());
        assertTrue(e.getMessage().startsWith("peer n-0 of the mesh not set: ") && e.getMessage().contains("its endpoint"), e.getMessage());
    }

    @Test void aHostNameIsBounded() {
        final WireGuard wg = machine();
        final String endpoint = "a.".repeat(127) + "a:51820";
        assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(0, endpoint))));
        assertEquals(List.of(), set());
    }

    @Test void aResolverThatDoesNotAnswerCostsOneWaitPerCall() {
        final List<String> tried = new ArrayList<>();
        final WireGuard wg = new WireGuard(keyFile(), (command, input) -> {
            final String line = String.join(" ", command);
            if (line.contains(".example:")) {
                tried.add(line.substring(line.indexOf("endpoint ") + 9));
                return WireGuard.execute(List.of("sleep", "30"), "", Duration.ofMillis(50));
            }
            if (line.contains("allowed-ips")) tried.add("other");
            return new WireGuard.Result(0, answer(line));
        });
        final List<WireGuard.Peer> wanted = List.of(peer(0, "a.example:1"), peer(1, "b.example:1"), peer(2, "192.0.2.1:1"));
        final Set<String> messages = new HashSet<>();
        for (int i = 0; i < 3; i++) messages.add(assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, wanted)).getMessage());
        assertEquals(List.of("other", "a.example:1", "other", "b.example:1", "other", "a.example:1"), tried, "the addresses first, the slow names in turn");
        assertEquals(Set.of("peer n-0 of the mesh not set: the name of its endpoint, or of another peer's, was not resolved in time (2 peers not set)"), messages,
                "one message, which the callers log once");
    }

    @Test void aCommandThatDoesNotEndIsStopped() {
        final long start = System.nanoTime();
        final IOException e = assertThrows(IOException.class, () -> WireGuard.execute(List.of("sleep", "30"), "", Duration.ofMillis(100)));
        assertEquals("sleep 30 : no end after 100 ms, stopped", e.getMessage());
        assertTrue(Duration.ofNanos(System.nanoTime() - start).toSeconds() < 20);
    }

    @Test void aCommandReadsItsInputAndDoesNotRetryNames() throws Exception {
        assertEquals(new WireGuard.Result(0, "in"), WireGuard.execute(List.of("cat"), "in", Duration.ofSeconds(20)));
        assertEquals(new WireGuard.Result(3, "0\n"), WireGuard.execute(List.of("sh", "-c", "echo $WG_ENDPOINT_RESOLUTION_RETRIES >&2; exit 3"), "ignored", Duration.ofSeconds(20)));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "192.168.1.5", "10.78.0.2", "10.77.0.2/16", "10.77.0.256", "10.77.00.2", "10.77.0", "10x77.0.2", "fd00::1"})
    void anAddressOutsideTheMeshIsRefusedBeforeAnyCommand(final String self) {

        final WireGuard wg = machine();
        assertThrows(IOException.class, () -> wg.apply(self, 51820, List.of()));
        assertEquals(List.of(), calls);
    }

    @Test void aPeerNeverGetsMoreThanItsMeshAddress() {
        final WireGuard wg = machine();
        final List<WireGuard.Peer> wanted = List.of(new WireGuard.Peer("n-0", key(0), null, "10.77.0.0/0,10.77.0.3"), peer(1, null));
        final IOException e = assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, wanted));
        assertEquals(List.of("D"), set());
        assertEquals("peer n-0 of the mesh not set: its mesh address is not an address of 10.77.0.0/16", e.getMessage());
    }
}
