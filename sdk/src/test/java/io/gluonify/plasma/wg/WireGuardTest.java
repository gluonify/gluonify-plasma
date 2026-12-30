package io.gluonify.plasma.wg;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import java.util.logging.SimpleFormatter;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

class WireGuardTest {
    static final String KEY = "A".repeat(43) + "=";
    private static final String GUARD = "ip route replace unreachable 10.77.0.0/16 proto kernel metric 9999";
    /** The guard route as the versions before 2026-12-24 left it in the table of a machine. */
    private static final String OLD_GUARD = "unreachable 10.77.0.0/16 metric 9999";
    private static final String SHOW = "ip link show wg0";
    private static final String PEERS = "wg show wg0 peers";
    private static final String PORT = "wg show wg0 listen-port";
    private static final String ADDRESS = "ip -4 addr show dev wg0";
    private static final String ROUTE = "ip route show 10.77.0.0/16 dev wg0";
    private static final String ADD_ROUTE = "ip route add 10.77.0.0/16 dev wg0 proto kernel scope link src 10.77.0.2";
    private static final String KERNEL_ROUTE = "10.77.0.0/16 proto kernel scope link src 10.77.0.2 \n";
    private static final String ANY_ADDRESS = "ip addr show dev wg0";
    private static final String CREATE = "ip link add wg0 type wireguard";
    private static final String MARKED = "    alias gluonify-mesh\n";
    private static final String MARK = "ip link set dev wg0 alias gluonify-mesh";
    private static final String BRING_UP = "ip link set wg0 mtu 1380 up";
    private static final String SET_KEY = "wg set wg0 private-key wg.key listen-port 51820";
    private static final String OWN_KEY = "wg pubkey";
    private static final String SHOWN_KEY = "wg show wg0 public-key";
    private static final String FLUSH = "ip -4 addr flush dev wg0";
    private static final String ADD = "ip addr add 10.77.0.2/16 dev wg0";
    private static final String RIGHT_ADDRESS = "    inet 10.77.0.2/16 scope global wg0\n";
    private static final String FLAGS_UP = "POINTOPOINT,NOARP,UP,LOWER_UP";
    private static final String FLAGS_DOWN = "POINTOPOINT,NOARP";

    private static final String OTHER_KEY = "B".repeat(43) + "=";
    private static final String ADDRESSES_10_88 = "    inet 10.88.0.1/24 scope global wg0\n";
    /** All that may be run beside an interface that is not the mesh's: readings, and the guard route. */
    private static final Set<String> HARMLESS = Set.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, ANY_ADDRESS, PEERS);
    private static final String MESH_ADDRESS = "    inet 10.77.0.9/16 scope global wg0\n";

    @TempDir Path dir;

    /** The commands run, in order. */
    private final List<String> calls = new ArrayList<>();

    /** What the interface of the machine is, when it exists. */
    private String flags = FLAGS_UP;
    private String key = KEY;
    private int index = 7;
    private String inet6 = "";
    /** The line of the alias in the answers of ip; empty without one. */
    private String alias = MARKED;
    /** What another program does just after a command. */
    private Consumer<String> after = line -> { };
    private String peers = "";
    private long now;
    private String linkFailure = "Device \"wg0\" does not exist.\n";
    private String mtu = "1380";
    private String listening = "51820";
    private String inet = RIGHT_ADDRESS;
    /** The route of the range through the interface, as ip shows it. */
    private String route = KERNEL_ROUTE;

    private String answer(final String line) {

        return switch (line) {
            case SHOW -> index + ": wg0: <" + flags + "> mtu " + mtu + " qdisc noqueue state UNKNOWN mode DEFAULT group default qlen 1000\n    link/none\n" + alias;
            case OWN_KEY -> KEY + "\n";
            case SHOWN_KEY -> key + "\n";
            case PEERS -> peers;
            case PORT -> listening + "\n";
            case ADDRESS -> "7: wg0: <" + flags + "> mtu " + mtu + " qdisc noqueue state UNKNOWN group default qlen 1000\n" + inet;
            case ANY_ADDRESS -> inet + inet6;
            case ROUTE -> route;
            default -> "";
        };
    }

    /** Applies the wanted state, and gives the lines logged; a failure is the last one, prefixed by FAILED. */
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
        } catch (IOException e) {
            lines.add("FAILED " + e.getMessage());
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

        return new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command).replace(dir + "/", "");
            calls.add(line);
            final boolean fails = List.of(failing).stream().anyMatch(line::startsWith);
            final String shown = answer(line);
            after.accept(line);
            if (!fails) return new WireGuard.Result(0, shown);
            return line.equals(SHOW) ? new WireGuard.Result(1, linkFailure) : new WireGuard.Result(2, "RTNETLINK answers: Operation not permitted\n");
        }, () -> now);
    }

    @Test void theGuardRouteComesBeforeTheInterface() throws Exception {
        machine(SHOW).apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, CREATE, MARK, "wg set wg0 private-key wg.key listen-port 51820", "ip addr add 10.77.0.2/16 dev wg0",
                "ip link set wg0 mtu 1380 up"), calls);
    }

    @Test void anExistingInterfaceGetsTheGuardRouteAtEachCall() throws Exception {
        final WireGuard wg = machine();
        wg.apply("10.77.0.2", 51820, List.of());
        wg.apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, ROUTE, GUARD, SHOW, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, ROUTE), calls, "created by an earlier version, or removed by hand");
    }

    @Test void anInterfaceUpAndRightIsOnlyRead() throws Exception {
        assertEquals(List.of(), logged(machine()), "no line at each call");
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, ROUTE), calls);
    }

    @Test void anInterfaceDownIsBroughtUp() throws Exception {
        flags = FLAGS_DOWN;
        assertEquals(List.of("wg0 was down: repaired"), logged(machine()));
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, BRING_UP, ROUTE), calls);
    }

    @Test void aCarrierWithoutTheUpFlagIsDown() throws Exception {
        flags = "POINTOPOINT,NOARP,LOWER_UP";
        machine().apply("10.77.0.2", 51820, List.of());
        assertTrue(calls.contains(BRING_UP), calls.toString());
    }

    @Test void anotherAddressIsReplaced() throws Exception {
        inet = "    inet 10.77.0.9/16 scope global wg0\n    inet 10.77.0.2/16 scope global secondary wg0\n";
        assertEquals(List.of("wg0 had the address [10.77.0.9/16, 10.77.0.2/16] instead of 10.77.0.2/16: repaired"), logged(machine()));
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, FLUSH, ADD, ROUTE), calls, "removed first: the kernel removes the later ones with the first");
    }

    @Test void anotherListenPortIsReplaced() throws Exception {
        listening = "40000";
        assertEquals(List.of("wg0 listened on port 40000 instead of 51820: repaired"), logged(machine()));
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, SET_KEY, ADDRESS, ROUTE), calls);
    }

    @Test void anotherPrivateKeyIsReplacedAndNeverLogged() throws Exception {
        for (String other : new String[] {"B".repeat(43) + "=", "(none)"}) {
            key = other;
            calls.clear();
            final List<String> lines = logged(machine());
            assertEquals(List.of("wg0 had another private key and listened on port 51820: repaired"), lines);
            assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, ADDRESS, PORT, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, SET_KEY, ADDRESS, ROUTE), calls);
        }
    }

    @Test void anotherMtuIsReplaced() throws Exception {
        for (String other : new String[] {"1420", "13800"}) {
            mtu = other;
            calls.clear();
            assertEquals(List.of("wg0 had another MTU than 1380: repaired"), logged(machine()));
            assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, ADDRESS, BRING_UP, ROUTE), calls);
        }
    }

    @Test void thePublicKeyIsReadFromTheAnswerOfWg() throws Exception {
        assertEquals(KEY, machine().publicKey());
        final WireGuard failing = machine(OWN_KEY);
        assertTrue(assertThrows(IOException.class, failing::publicKey).getMessage().startsWith("wg pubkey: RTNETLINK"));
        final WireGuard silent = new WireGuard(keyFile(), (command, input, limit) -> new WireGuard.Result(0, "nonsense"), () -> 0);
        assertEquals("wg pubkey: no public key in the answer", assertThrows(IOException.class, silent::publicKey).getMessage());
    }

    @Test void aMissingRouteIsAddedLast() throws Exception {
        route = "";
        flags = FLAGS_DOWN;
        assertEquals(List.of("wg0 was down: repaired", "wg0 had no route for 10.77.0.0/16: repaired"), logged(machine()));
        assertEquals(List.of(BRING_UP, ROUTE, ADD_ROUTE), calls.subList(calls.size() - 3, calls.size()), "an interface that is down has none");
    }

    @Test void aRouteThatCannotBeAddedIsTriedAtEachCall() throws Exception {
        route = "";
        final WireGuard wg = machine("ip route add");
        final List<String> first = logged(wg);
        assertEquals(1, first.size());
        assertTrue(first.get(0).startsWith("FAILED " + ADD_ROUTE), first.get(0));
        for (int i = 0; i < 5; i++) assertEquals(first, logged(wg), "never put in the place of the route of another interface");
        assertEquals(6, count(ADD_ROUTE));
    }

    @Test void aContestedRouteIsAFailureAndIsAddedEveryFiveMinutesOnly() throws Exception {
        route = "";
        final WireGuard wg = machine();
        for (int i = 0; i < 3; i++) assertEquals(1, logged(wg).size());
        assertEquals(2, logged(wg).size(), "the contest, then the failure");
        final List<String> lost = logged(wg);
        assertEquals(1, lost.size());
        assertTrue(lost.get(0).startsWith("FAILED another program removes the route of 10.77.0.0/16 through wg0"), lost.get(0));
        assertEquals(3, count(ADD_ROUTE));
        now += WireGuard.PAUSE_MS;
        for (int i = 0; i < 5; i++) assertEquals(lost, logged(wg));
        assertEquals(4, count(ADD_ROUTE));
        route = KERNEL_ROUTE;
        assertEquals(List.of(), logged(wg));
    }

    @Test void theRouteIsNotLookedAtWithoutTheAddressOrTheInterface() throws Exception {
        route = "";
        flags = FLAGS_DOWN;
        logged(machine(BRING_UP));
        assertEquals(0, count(ROUTE), "still down");
        flags = FLAGS_UP;
        inet = "";
        final WireGuard wg = machine("ip addr add");
        logged(wg);
        assertEquals(0, count(ROUTE), "without the address");
        final WireGuard contested = machine();
        for (int i = 0; i < 4; i++) logged(contested);
        assertEquals(3, count(ROUTE), "nor while another program sets the address");
    }

    @Test void aContestedInterfaceIsRepairedEveryFiveMinutesOnly() throws Exception {
        inet = "    inet 10.77.0.5/16 scope global wg0\n";
        key = "B".repeat(43) + "=";
        final WireGuard wg = machine();
        final List<String> lines = new ArrayList<>();
        for (int i = 0; i < 20; i++) lines.addAll(logged(wg));
        assertEquals(List.of(3L, 3L, 3L), List.of(count(FLUSH), count(ADD), count(SET_KEY)));
        final List<String> failures = lines.stream().filter(l -> l.startsWith("FAILED")).toList();
        assertEquals(17, failures.size(), "the caller sees it at each call");
        assertEquals(1, Set.copyOf(failures).size(), "with one message, which it logs once");
        assertTrue(failures.get(0).contains("gluonify.strange.wireguard.shared=true"), failures.get(0));
        assertEquals(8, lines.size() - failures.size(), "three repairs of two properties, then one line for each: " + lines);
        assertFalse(String.join("", lines).contains(key), "a key is never logged");
        now += WireGuard.PAUSE_MS;
        for (int i = 0; i < 20; i++) assertEquals(List.of(failures.get(0)), logged(wg));
        assertEquals(List.of(4L, 4L, 4L), List.of(count(FLUSH), count(ADD), count(SET_KEY)), "one more");
    }

    /** One wg0 for two programs: what each one writes is what both read. */
    private WireGuard owner(final String ownKey, final String ownAddress) {

        return new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command);
            if (line.equals(OWN_KEY)) return new WireGuard.Result(0, ownKey);
            if (line.contains("private-key")) key = ownKey;
            if (line.equals(FLUSH)) inet = "";
            if (line.startsWith("ip addr add")) inet = "    inet " + ownAddress + "/16 scope global wg0\n";
            if (line.equals(BRING_UP)) flags = FLAGS_UP;
            return new WireGuard.Result(0, answer(line));
        }, () -> now);
    }

    @Test void theOwnerThatStaysAloneTakesTheInterfaceBackWithoutARestart() throws Exception {
        final String agentKey = "B".repeat(43) + "=";
        final WireGuard controlPlane = owner(KEY, "10.77.0.2");
        final WireGuard agent = owner(agentKey, "10.77.0.5");
        key = agentKey; // the first owner of an interface is the one that keeps it
        inet = "    inet 10.77.0.5/16 scope global wg0\n";
        int failures = 0;
        for (int i = 0; i < 100; i++) {
            now += 5_000;
            if (!attempt(controlPlane, "10.77.0.2")) failures++;
            attempt(agent, "10.77.0.5");
        }
        assertTrue(failures > 90, "the control-plane gave way: " + failures);
        assertEquals(agentKey, key);
        final List<Boolean> alone = new ArrayList<>();
        for (int i = 0; i < 70; i++) { // the agent is restarted with shared=true: it no longer touches the interface
            now += 5_000;
            alone.add(attempt(controlPlane, "10.77.0.2"));
        }
        assertEquals(KEY, key);
        assertTrue(inet.contains("10.77.0.2/16"), inet);
        assertTrue(alone.get(69));
        inet = "";
        assertEquals(List.of("wg0 had the address [] instead of 10.77.0.2/16: repaired"), logged(controlPlane), "back to normal repairs");
    }

    private static boolean attempt(final WireGuard wg, final String self) throws InterruptedException {

        try {
            wg.apply(self, 51820, List.of());
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    @Test void theEndOfAContestIsSaidOnceTheValueHolds() throws Exception {
        inet = "";
        final WireGuard wg = machine();
        for (int i = 0; i < 5; i++) logged(wg);
        inet = RIGHT_ADDRESS;
        assertEquals(List.of(), logged(wg));
        inet = "";
        assertTrue(logged(wg).get(0).startsWith("FAILED"), "right once: the other program had not run yet");
        inet = RIGHT_ADDRESS;
        final List<String> lines = new ArrayList<>();
        for (int i = 0; i < 5; i++) lines.addAll(logged(wg));
        assertEquals(List.of("the address of wg0 is no longer set by another program"), lines);
    }

    @Test void anInterfaceThatGoesDownAgainIsAlwaysBroughtUp() throws Exception {
        final WireGuard wg = machine();
        final List<String> lines = new ArrayList<>();
        flags = FLAGS_DOWN;
        for (int i = 0; i < 20; i++) lines.addAll(logged(wg));
        assertEquals(20, count(BRING_UP), "never a contest: nobody loses anything");
        assertEquals(List.of("wg0 was down: repaired", "wg0 was down: repaired", "wg0 was down: repaired",
                "wg0 goes down again after each repair: brought up at each call, no longer logged"), lines);
        flags = FLAGS_UP;
        assertEquals(List.of(), logged(wg));
        flags = FLAGS_DOWN;
        assertEquals(List.of("wg0 was down: repaired"), logged(wg));
    }

    @Test void aContestedMtuIsNoFailureAndLeavesTheOthersAlone() throws Exception {
        mtu = "1420";
        final WireGuard wg = machine();
        final List<String> lines = new ArrayList<>();
        for (int i = 0; i < 20; i++) lines.addAll(logged(wg));
        assertEquals(3, count(BRING_UP));
        assertEquals("the MTU of wg0 is set again by another program after each repair: one repair every 5 min until it holds", lines.get(3));
        assertEquals(4, lines.size(), lines.toString());
        listening = "40000";
        assertEquals(1, logged(wg).size());
        assertEquals(1, count(SET_KEY));
    }

    @Test void theGuardAloneIsOneCommand() throws Exception {
        WireGuard.guard((command, input, limit) -> {
            calls.add(String.join(" ", command));
            return new WireGuard.Result(0, "");
        });
        assertEquals(List.of(GUARD), calls);
        assertThrows(IOException.class, () -> WireGuard.guard((command, input, limit) -> new WireGuard.Result(2, "refused")));
    }

    /**
     * The main table of a machine, as the kernel keeps it: one line per range and metric, whatever the protocol, and a replacement changes that line where it is
     * (fib_table_insert: the protocol is not in the key). Every state is recorded.
     */
    private static WireGuard.Commands table(final List<String> routes, final List<List<String>> states) {

        final String replace = "ip route replace ";
        return (command, input, limit) -> {
            final String line = String.join(" ", command);
            if (line.startsWith(replace)) {
                final String route = line.substring(replace.length());
                final int at = routes.stream().map(WireGuardTest::rangeAndMetric).toList().indexOf(rangeAndMetric(route));
                if (at < 0) routes.add(route);
                else routes.set(at, route);
            }
            states.add(List.copyOf(routes));
            return new WireGuard.Result(0, "");
        };
    }

    private static String rangeAndMetric(final String route) {

        return route.replaceFirst(" proto \\S+", "");
    }

    @Test void theGuardRouteIsOneThatNetworkdLeavesInPlace() throws Exception {
        final List<String> routes = new ArrayList<>();
        WireGuard.guard(table(routes, new ArrayList<>()));
        routes.removeIf(r -> !r.contains(" proto kernel ")); // what systemd-networkd does at its start with the routes it does not know
        assertEquals(List.of(GUARD.substring("ip route replace ".length())), routes);
    }

    @Test void theRouteOfAnEarlierVersionIsChangedInPlace() throws Exception {
        final String other = "unreachable 10.90.0.0/16 metric 9999";
        final List<String> routes = new ArrayList<>(List.of(OLD_GUARD, other));
        final List<List<String>> states = new ArrayList<>();
        final WireGuard.Commands commands = table(routes, states);
        WireGuard.guard(commands);
        WireGuard.guard(commands);
        final List<String> wanted = List.of("unreachable 10.77.0.0/16 proto kernel metric 9999", other);
        assertEquals(List.of(wanted, wanted), states, "one command each time: no second line, and no moment without the route");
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

    @Test void aRepairThatFailsIsTriedAgain() {
        inet = "";
        final WireGuard wg = machine("ip addr add");
        for (int i = 0; i < 5; i++) assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of()));
        assertEquals(5, count(ADD), "no other program: the cause is the failure, which the caller logs");
    }

    private long count(final String command) {

        return calls.stream().filter(command::equals).count();
    }

    @Test void anInterruptedCreationIsFinishedAtOnceWhenItCarriesTheMark() throws Exception {
        emptyInterface();
        final WireGuard wg = machine();
        wg.apply("10.77.0.2", 51820, List.of());
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, ADDRESS, PORT, SHOWN_KEY, PEERS, ANY_ADDRESS, PEERS, SHOW, OWN_KEY, SHOWN_KEY, PORT, SET_KEY, ADDRESS, FLUSH, ADD, BRING_UP, ROUTE), calls);
    }

    @Test void noTunnelWithoutTheGuardRoute() {
        final WireGuard wg = machine("ip route", SHOW);
        final List<WireGuard.Peer> wanted = List.of(new WireGuard.Peer("n-1", KEY, "192.0.2.10:51820", "10.77.0.3"));
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, wanted));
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
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, removal(0)), calls, "not repaired, no peer added");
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
        assertEquals("wg set wg0 peer … remove : RTNETLINK answers: Operation not permitted; also: wg set wg0 private-key … listen-port 51820 : RTNETLINK answers: Operation not permitted (2 failures)", e.getMessage());
        assertFalse(e instanceof WireGuard.IncompleteMeshException);
    }

    @Test void anUnreadableInterfaceIsNotTakenForAbsent() {
        linkFailure = "Cannot open netlink socket: Address family not supported by protocol\n";
        peers = key(0);
        final WireGuard wg = machine(SHOW);
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(1, null))));
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, removal(0)), calls);
        assertEquals("ip link show wg0 : Cannot open netlink socket: Address family not supported by protocol", e.getMessage());
    }

    @Test void aFailingPeerDoesNotStopTheOthers() {
        final WireGuard wg = machine("wg set wg0 peer " + key(0));
        final IOException e = assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(0, "192.0.2.1:51820"), peer(1, "192.0.2.2:51820"))));
        assertEquals(List.of("C", "C", "D"), set(), "tried without its endpoint too");
        assertTrue(e.getMessage().startsWith("peer n-0 of the mesh not set: "), e.getMessage());
        assertFalse(e.getMessage().contains(key(0)), "never a key");
    }

    @ParameterizedTest
    @ValueSource(strings = {"192.0.2.1:51820", "[fd00::1]:51820", "fd00::1:51820", "[fe80::1%eth0]:51820", "node-1.example.org:51820", "node1:1", "1node.example:65535", "node_1.example.org.:51820"})
    void anAddressOrAHostNameIsAnEndpoint(final String endpoint) throws Exception {

        machine().apply("10.77.0.2", 51820, List.of(peer(0, endpoint)));
        assertTrue(calls.get(calls.size() - 1).endsWith(" endpoint " + endpoint), calls.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"node 1:51820", "-node:51820", "node-:51820", "a..b:51820", ".:51820", "--help:51820", "$(id):51820", "node..:51820", ":51820", "node", "node:0", "node:65536", "node:http", "node:", "nœud:51820", "a;b:51820",
            "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa:51820"})
    void anotherEndpointIsNeverGivenToACommand(final String endpoint) {

        final WireGuard wg = machine();
        final List<WireGuard.Peer> wanted = List.of(peer(0, endpoint), peer(1, null));
        final IOException e = assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, wanted));
        assertEquals(List.of("D", "C"), set(), "set all the same, without that endpoint");
        assertFalse(calls.stream().anyMatch(c -> c.contains("endpoint")), calls.toString());
        assertTrue(e.getMessage().startsWith("peer n-0 of the mesh set without its endpoint: ") && e.getMessage().contains("its endpoint"), e.getMessage());
    }

    @Test void aHostNameIsBounded() {
        final WireGuard wg = machine();
        final String endpoint = "a.".repeat(127) + "a:51820";
        assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(0, endpoint))));
        assertFalse(calls.stream().anyMatch(c -> c.contains("endpoint")), calls.toString());
    }

    @Test void aResolverThatDoesNotAnswerCostsOneWaitPerCall() {
        final List<String> tried = new ArrayList<>();
        final Set<String> without = new HashSet<>();
        final WireGuard wg = new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command);
            if (line.contains(".example:")) {
                tried.add(line.substring(line.indexOf("endpoint ") + 9));
                now += limit.toMillis();
                return WireGuard.execute(List.of("sleep", "30"), "", Duration.ofMillis(50));
            }
            if (line.endsWith("endpoint 192.0.2.1:1")) tried.add("other");
            if (line.endsWith("persistent-keepalive 25")) without.add(line.substring(line.indexOf("peer ") + 5, line.indexOf("peer ") + 6));
            return new WireGuard.Result(0, answer(line));
        }, () -> now);
        final List<WireGuard.Peer> wanted = List.of(peer(0, "a.example:1"), peer(1, "b.example:1"), peer(2, "192.0.2.1:1"));
        final Set<String> messages = new HashSet<>();
        for (int i = 0; i < 3; i++) messages.add(assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, wanted)).getMessage());
        assertEquals(List.of("other", "a.example:1", "other", "b.example:1", "other", "a.example:1"), tried, "the addresses first, the slow names in turn");
        assertEquals(Set.of("peer n-0 of the mesh set without its endpoint: the name of its endpoint was not resolved in time (2 peers have a failure)"), messages,
                "one message, which the callers log once");
        assertEquals(Set.of("C", "D"), without, "both can still open the tunnel from their side");
    }

    /** What the kernel does with a command that sets a peer: it is one of the interface from then on. */
    private void remember(final String line) {

        final int start = line.indexOf("peer ") + 5;
        if (line.contains("allowed-ips") && !peers.contains(line.substring(start, start + 44))) peers += line.substring(start, start + 44) + "\n";
    }

    /** The seconds a name takes: its digits, or 5, what a dead first DNS server costs; never for nowhere. */
    private static long millis(final String name) {

        final String seconds = name.replaceAll("\\D", "");
        if (name.equals("nowhere")) return Long.MAX_VALUE;
        return seconds.isEmpty() ? 5_000 : Long.parseLong(seconds) * 1_000;
    }

    /** The machine of a slow resolver ({@link #millis}); the names tried go to one list, those resolved to the other. */
    private WireGuard resolving(final List<String> tried, final List<String> resolved) {

        return new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command);
            calls.add(line);
            if (line.equals(SHOW) && flags.isEmpty()) return new WireGuard.Result(1, linkFailure);
            remember(line);
            if (!line.contains(".example:")) return new WireGuard.Result(0, answer(line));
            final String name = line.substring(line.indexOf("endpoint ") + 9, line.indexOf(".example:"));
            tried.add(name);
            final long taken = millis(name);
            now += Math.min(taken, limit.toMillis());
            if (taken > limit.toMillis()) throw new WireGuard.CommandTimeoutException("late");
            if (name.equals("unknown")) return new WireGuard.Result(1, "Name or service not known");
            resolved.add(name);
            return new WireGuard.Result(0, "");
        }, () -> now);
    }

    /** What a call says of the peers, or nothing. */
    private static String said(final WireGuard wg, final List<WireGuard.Peer> wanted) throws Exception {

        try {
            wg.apply("10.77.0.2", 51820, wanted);
            return "";
        } catch (WireGuard.IncompleteMeshException e) {
            return e.getMessage();
        }
    }

    private static List<WireGuard.Peer> named(final String... names) {

        return IntStream.range(0, names.length).mapToObj(i -> peer(i, names[i] + ".example:1")).toList();
    }

    @Test void theNamesOfACallShareOneBudgetAndTakeTurns() throws Exception {
        final List<String> tried = new ArrayList<>();
        final WireGuard wg = resolving(tried, new ArrayList<>()); // a dead first DNS server, a second one that answers
        final List<WireGuard.Peer> wanted = named("a", "b", "c", "d", "e", "f");
        peers = String.join("\n", wanted.stream().map(WireGuard.Peer::publicKey).toList());
        final List<String> said = new ArrayList<>();
        final List<List<String>> turns = new ArrayList<>();
        for (int i = 0; i < 6; i++) {
            final long start = now;
            tried.clear();
            calls.clear();
            said.add(said(wg, wanted));
            turns.add(List.copyOf(tried));
            assertTrue(now - start <= 12_000, "call " + i + " took " + (now - start) + " ms");
            assertEquals(6, set().size(), "each peer is set, those left without their endpoint, which the kernel keeps: " + calls);
            assertFalse(calls.stream().anyMatch(c -> c.endsWith("remove")), calls.toString());
        }
        assertEquals(List.of(List.of("a", "b"), List.of("c", "d"), List.of("e", "f"), List.of("a", "b"), List.of("c", "d"), List.of("e", "f")), turns, "a call starts with the names the last one left");
        final String late = " of the mesh set without its endpoint: the name of its endpoint waits for its turn, at one of the next calls";
        assertEquals(List.of("peer n-2" + late + " (4 peers have a failure)", "peer n-4" + late + " (2 peers have a failure)", "", "", "", ""), said,
                "a name left for the next call is no failure once it was resolved");
    }

    @ParameterizedTest
    @ValueSource(strings = {"a5 b8", "a8 b5", "a5 b8 c11", "a11 b8 c5", "a8 b11 c5", "a5 b5 c5 d8"})
    void aSlowerNameIsNotStarvedByTheOthers(final String all) throws Exception {

        final List<String> resolved = new ArrayList<>();
        final WireGuard wg = resolving(new ArrayList<>(), resolved);
        final String[] names = all.split(" ");
        final List<Set<String>> rounds = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            final long start = now;
            resolved.clear();
            final String said = said(wg, named(names));
            assertTrue(now - start <= 12_000, "call " + i + " took " + (now - start) + " ms");
            assertTrue(i < names.length - 1 || said.isEmpty(), "call " + i + ": " + said);
            rounds.add(Set.copyOf(resolved));
        }
        for (int i = 0; i + names.length <= rounds.size(); i++) {
            final Set<String> seen = new HashSet<>();
            rounds.subList(i, i + names.length).forEach(seen::addAll);
            assertEquals(Set.of(names), seen, "each name is resolved in as many calls as there are names, from call " + i + ": " + rounds);
        }
    }

    @Test void aPeerRemovedByAnotherProgramHasLostItsEndpoint() throws Exception {
        final WireGuard wg = resolving(new ArrayList<>(), new ArrayList<>());
        final List<WireGuard.Peer> wanted = named("a", "b", "c");
        said(wg, wanted);
        assertEquals("", said(wg, wanted));
        peers = ""; // b and c have the next turns, a waits
        assertTrue(said(wg, wanted).startsWith("peer n-0 of the mesh set without its endpoint: "), "no longer known by the kernel");
        assertEquals("", said(wg, wanted));
    }

    @Test void severalFailuresWithTheSameTextAreCounted() {
        peers = key(0) + "\n" + key(1) + "\n";
        final WireGuard wg = machine(removal(0), removal(1));
        final IOException e = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of()));
        assertEquals("wg set wg0 peer … remove : RTNETLINK answers: Operation not permitted (2 failures)", e.getMessage());
        assertEquals(1, e.getSuppressed().length, "the others are kept");
    }

    @Test void aNameThatIsNeverResolvedTakesItsTurnAndIsSaidWithOneMessage() throws Exception {
        final List<String> tried = new ArrayList<>();
        final WireGuard wg = resolving(tried, new ArrayList<>());
        final List<WireGuard.Peer> wanted = named("nowhere", "a", "b", "unknown");
        final List<String> said = new ArrayList<>();
        for (int i = 0; i < 8; i++) said.add(said(wg, wanted));
        assertEquals(List.of("nowhere", "a", "b", "unknown", "nowhere", "nowhere", "a", "b", "unknown", "nowhere", "nowhere", "a", "b"), tried,
                "cut after another name, it comes first at the next call; cut with the whole time, it goes last");
        assertEquals(1, Set.copyOf(said.subList(1, 8)).size(), "the same failures, tried in this call or not: " + said);
        assertTrue(said.get(7).startsWith("peer n-0 of the mesh set without its endpoint: ") && said.get(7).endsWith("(2 peers have a failure)"), said.get(7));
    }

    @Test void theReasonOfAFailureIsKeptWhileItsNameWaits() throws Exception {
        final WireGuard wg = resolving(new ArrayList<>(), new ArrayList<>());
        final List<WireGuard.Peer> wanted = named("unknown", "a", "b", "c");
        final List<String> said = new ArrayList<>();
        for (int i = 0; i < 4; i++) said.add(said(wg, wanted));
        assertTrue(said.get(1).endsWith("Name or service not known"), said.get(1));
        assertEquals(1, Set.copyOf(said.subList(1, 4)).size(), said.toString());
    }

    @Test void aPeerLeftForTheNextCallThatCannotBeSetIsSaid() throws Exception {
        final List<String> failing = new ArrayList<>();
        final WireGuard wg = new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command);
            if (line.contains(".example:")) now += 5_000;
            remember(line);
            return failing.stream().anyMatch(line::endsWith) ? new WireGuard.Result(1, "refused") : new WireGuard.Result(0, answer(line));
        }, () -> now);
        final List<WireGuard.Peer> wanted = named("a", "b", "c");
        said(wg, wanted);
        assertEquals("", said(wg, wanted), "c, then a: all were resolved");
        failing.add("persistent-keepalive 25");
        assertEquals("peer n-0 of the mesh not set: wg set wg0 peer … allowed-ips 10.77.0.10/32 persistent-keepalive 25 : refused", said(wg, wanted), "b and c resolved, a left");
    }

    @Test void aCreatedInterfaceKnowsNoEndpoint() throws Exception {
        final WireGuard wg = resolving(new ArrayList<>(), new ArrayList<>());
        final List<WireGuard.Peer> wanted = named("a", "b", "c");
        said(wg, wanted);
        assertEquals("", said(wg, wanted));
        flags = ""; // deleted by hand
        assertTrue(said(wg, wanted).startsWith("peer n-2 of the mesh set without its endpoint: "), "no longer known by the kernel");
    }

    @Test void onlyACommandThatResolvesANameMayWaitForASecondNameServer() throws Exception {
        final Map<String, Duration> limits = new HashMap<>();
        final WireGuard wg = new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command);
            limits.put(line.substring(line.lastIndexOf(' ') + 1), limit);
            return new WireGuard.Result(0, answer(line));
        }, () -> now);
        wg.apply("10.77.0.2", 51820, List.of(peer(0, "node.example:51820"), peer(1, "192.0.2.1:51820"), peer(2, null)));
        assertEquals(WireGuard.NAMES_BUDGET, limits.remove("node.example:51820"));
        assertEquals(Set.of(WireGuard.TIMEOUT), Set.copyOf(limits.values()), limits.toString());
        assertTrue(limits.keySet().containsAll(List.of("192.0.2.1:51820", "25", "wg0")), limits.toString());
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
    void withAnAddressOutsideTheMeshOnlyTheGuardAndTheRemovalsAreDone(final String self) {

        peers = key(0) + "\n" + key(1) + "\n";
        inet = "";
        final WireGuard wg = machine();
        final IOException e = assertThrows(IOException.class, () -> wg.apply(self, 51820, List.of(peer(1, null), peer(2, null))));
        assertTrue(e.getMessage().startsWith("mesh address of this machine refused"), e.getMessage());
        assertEquals(List.of(GUARD, SHOW, OWN_KEY, SHOWN_KEY, PEERS, SHOW, removal(0)), calls);
    }

    @Test void aPeerNeverGetsMoreThanItsMeshAddress() {
        final WireGuard wg = machine();
        final List<WireGuard.Peer> wanted = List.of(new WireGuard.Peer("n-0", key(0), null, "10.77.0.0/0,10.77.0.3"), peer(1, null));
        final IOException e = assertThrows(WireGuard.IncompleteMeshException.class, () -> wg.apply("10.77.0.2", 51820, wanted));
        assertEquals(List.of("D"), set());
        assertEquals("peer n-0 of the mesh not set: its mesh address is not an address of 10.77.0.0/16", e.getMessage());
    }

    /** The operator's own VPN of the laboratory: his key, port, address and peer. */
    private void operatorsVpn() {

        key = OTHER_KEY;
        listening = "51999";
        inet = ADDRESSES_10_88;
        peers = key(5) + "\n";
    }

    private void assertNothingTouched() {

        assertTrue(HARMLESS.containsAll(calls), calls.toString());
        assertEquals(GUARD, calls.get(0), "the guard route is still asked for");
    }

    @Test void anInterfaceThatIsNotTheMeshIsLeftAsItIs() {
        operatorsVpn();
        alias = "";
        final WireGuard wg = machine();
        final List<WireGuard.Peer> wanted = List.of(peer(1, "192.0.2.1:51820"));
        final Set<String> messages = new HashSet<>();
        for (int i = 0; i < 10; i++) {
            calls.clear();
            messages.add(assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, wanted)).getMessage());
            assertNothingTouched();
        }
        assertEquals(1, messages.size(), "one message, which the callers log once");
        final String message = messages.iterator().next();
        assertTrue(message.startsWith("this machine has an interface wg0 that is not the mesh's"), message);
        assertTrue(message.contains("ip link del wg0") && message.contains("rename it"), message);
        assertFalse(message.contains(OTHER_KEY) || message.contains(key(5)), "never a key");
    }

    @Test void aForeignInterfaceThatLooksLikeTheMeshInPartIsLeftAsItIs() {
        final String[][] foreign = { // key, port, addresses, peers
            {OTHER_KEY, "51999", MESH_ADDRESS, ""}, {OTHER_KEY, "51820", ADDRESSES_10_88, ""}, {OTHER_KEY, "51820", "    inet 10.88.0.1/16 scope global wg0\n", ""},
            {OTHER_KEY, "51820", "    inet 10.77.0.1/24 scope global wg0\n", ""},
            {OTHER_KEY, "51820", MESH_ADDRESS + ADDRESSES_10_88, ""}, {OTHER_KEY, "51820", "", ""}, {OTHER_KEY, "0", "", ""},
            {"(none)", "0", ADDRESSES_10_88, ""}, {"(none)", "51999", ADDRESSES_10_88, ""}, {"(none)", "0", MESH_ADDRESS, ""}, {"(none)", "0", "", key(5)}};
        for (String[] f : foreign) {
            key = f[0];
            listening = f[1];
            inet = f[2];
            peers = f[3];
            calls.clear();
            final WireGuard wg = machine();
            assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of()), String.join(" ", f));
            assertNothingTouched();
        }
    }

    @Test void theMeshComesByItselfOnceTheNameIsFree() throws Exception {
        operatorsVpn();
        final boolean[] there = {true};
        final WireGuard wg = new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command).replace(dir + "/", "");
            calls.add(line);
            return line.equals(SHOW) && !there[0] ? new WireGuard.Result(1, linkFailure) : new WireGuard.Result(0, answer(line));
        }, () -> now);
        assertFalse(attempt(wg, "10.77.0.2"));
        there[0] = false;
        calls.clear();
        assertTrue(attempt(wg, "10.77.0.2"));
        assertEquals(List.of(GUARD, SHOW, CREATE, MARK, SET_KEY, ADD, BRING_UP), calls);
    }

    @Test void aForeignInterfaceIsLeftAsItIsWithoutTheGuardRouteOrAnAddressToo() {
        operatorsVpn();
        final WireGuard unguarded = machine("ip route");
        final String message = assertThrows(IOException.class, () -> unguarded.apply("10.77.0.2", 51820, List.of())).getMessage();
        assertTrue(message.contains("guard route of the mesh not installed") && message.contains("not the mesh's"), message);
        final WireGuard wg = machine();
        assertThrows(IOException.class, () -> wg.apply(null, 51820, List.of()));
        assertNothingTouched();
    }

    @Test void anInterfaceOfTheMeshWithAFormerKeyIsRecognisedByItsAddressAndPort() throws Exception {
        key = OTHER_KEY; // the key file was lost, or the interface passes from the agent to the control-plane
        inet = "    inet 10.77.3.4/16 scope global wg0\n";
        peers = key(0);
        machine().apply("10.77.0.2", 51820, List.of(peer(1, null)));
        assertTrue(calls.containsAll(List.of(SET_KEY, FLUSH, ADD, removal(0))), calls.toString());
        assertEquals(List.of("D"), set());
    }

    @Test void aRecognisedInterfaceStaysTheMeshWhateverIsChangedOnIt() throws Exception {
        final WireGuard wg = machine();
        wg.apply("10.77.0.2", 51820, List.of());
        operatorsVpn();
        calls.clear();
        wg.apply("10.77.0.2", 51820, List.of());
        assertTrue(calls.containsAll(List.of(SET_KEY, FLUSH, ADD, removal(5))), "repaired as before: " + calls);
    }

    @Test void anotherInterfaceThatTakesTheNameWhileTheComponentRunsIsLookedAtAfresh() throws Exception {
        final WireGuard wg = machine();
        wg.apply("10.77.0.2", 51820, List.of());
        index = 8; // ip link del wg0, then the operator's own
        operatorsVpn();
        calls.clear();
        assertFalse(attempt(wg, "10.77.0.2"));
        assertNothingTouched();
    }

    @Test void anInterfaceThatCannotBeReadIsNotTakenForTheMesh() {
        operatorsVpn();
        for (String unreadable : new String[] {SHOWN_KEY, ADDRESS, OWN_KEY}) {
            calls.clear();
            final WireGuard wg = machine(unreadable);
            final String message = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of())).getMessage();
            assertTrue(message.startsWith("nothing says whether the interface wg0 of this machine is the mesh's") && message.contains("Operation not permitted"), message);
            assertNothingTouched();
        }
        linkFailure = "Cannot open netlink socket\n";
        calls.clear();
        final WireGuard blind = machine(SHOW);
        assertThrows(IOException.class, () -> blind.apply("10.77.0.2", 51820, List.of()));
        assertNothingTouched();
    }

    /** What `ip link add` leaves, whoever ran it. */
    private void emptyInterface() {

        flags = FLAGS_DOWN;
        mtu = "1420";
        key = "(none)";
        listening = "0";
        inet = "";
    }

    /** Texts of the alias line that are not the mark: none, another one, one that only contains it. */
    private static final List<String> OTHER_ALIASES = List.of("", "    alias office\n", "    alias gluonify-mesh-2\n", "    alias not gluonify-mesh\n");

    @Test void anEmptyInterfaceWithoutTheMarkIsNeverTaken() {
        emptyInterface();
        for (String other : OTHER_ALIASES) {
            alias = other;
            calls.clear();
            final WireGuard wg = machine();
            final Set<String> messages = new HashSet<>();
            for (int i = 0; i < 1_000; i++) { // his tool waits without end for the name of its endpoint
                messages.add(assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of())).getMessage());
                now += 5_000;
            }
            assertNothingTouched();
            assertEquals(1, messages.size(), "logged once by the callers");
            assertTrue(messages.iterator().next().contains("ip link del wg0"), messages.toString());
        }
    }

    /** The mesh's own interface emptied by hand while the agent is stopped, and left up: the kernel gives it a random port. */
    private void emptiedAndLeftUp() {

        emptyInterface();
        flags = FLAGS_UP;
        listening = "54803";
    }

    @Test void theMarkedInterfaceEmptiedAndLeftUpIsTakenWhateverItsPort() throws Exception {
        emptiedAndLeftUp();
        machine().apply("10.77.0.2", 51820, List.of(peer(1, null)));
        assertTrue(calls.containsAll(List.of(SET_KEY, ADD)), calls.toString());
        assertFalse(calls.contains(CREATE), calls.toString());
        assertEquals(List.of("D"), set());
    }

    @Test void anEmptyInterfaceLeftUpWithoutTheMarkIsNeverTaken() {
        emptiedAndLeftUp();
        for (String other : OTHER_ALIASES) {
            alias = other;
            calls.clear();
            assertFalse(attemptQuietly(machine()), other);
            assertNothingTouched();
        }
    }

    @Test void aMarkedInterfaceLeftUpWithAKeyAnAddressOrAPeerIsNotTaken() {
        emptiedAndLeftUp();
        key = OTHER_KEY;
        assertFalse(attemptQuietly(machine()), "a key that is not ours");
        key = "(none)";
        inet6 = "    inet6 fd00::1/64 scope global\n";
        assertFalse(attemptQuietly(machine()), "an IPv6 address");
        inet6 = "";
        peers = key(5);
        assertFalse(attemptQuietly(machine()), "a peer");
        assertNothingTouched();
    }

    @Test void anInterfaceSeenEmptyThenConfiguredByItsOwnerIsNeverTaken() {
        emptyInterface();
        alias = "";
        final WireGuard wg = machine();
        assertFalse(attemptQuietly(wg));
        operatorsVpn();
        assertFalse(attemptQuietly(wg));
        assertNothingTouched();
    }

    @Test void theMarkOnAnInterfaceThatIsNotEmptyProvesNothing() {
        operatorsVpn();
        assertFalse(attemptQuietly(machine()));
        emptyInterface();
        inet6 = "    inet6 fd00::1/64 scope global\n";
        assertFalse(attemptQuietly(machine()), "an IPv6 address");
        inet6 = "";
        peers = key(5);
        assertFalse(attemptQuietly(machine()), "a peer");
        assertNothingTouched();
    }

    @Test void anInterfaceOfAnEarlierVersionIsRecognisedAndMarkedOnce() throws Exception {
        for (String shown : new String[] {KEY, OTHER_KEY}) { // by its key; by its address and port
            key = shown;
            alias = "";
            calls.clear();
            after = line -> {
                if (line.equals(MARK)) alias = MARKED;
                if (line.equals(SET_KEY)) key = KEY;
            };
            final WireGuard wg = machine();
            wg.apply("10.77.0.2", 51820, List.of());
            wg.apply("10.77.0.2", 51820, List.of());
            assertEquals(1, count(MARK), calls.toString());
            assertTrue(calls.indexOf(MARK) > calls.indexOf(PEERS), "once it is recognised: " + calls);
        }
    }

    @Test void aMarkThatIsRefusedStopsNothingAndIsSaidOnce() throws Exception {
        alias = "";
        peers = key(0);
        final WireGuard wg = machine("ip link set dev wg0 alias");
        final List<String> lines = logged(wg);
        lines.addAll(logged(wg));
        assertEquals(1, lines.size(), lines.toString());
        assertTrue(lines.get(0).startsWith("wg0 could not be marked as the mesh's"), lines.get(0));
        assertTrue(calls.contains(removal(0)), calls.toString());
    }

    @Test void aCreationGoesOnWithoutTheMark() throws Exception {
        machine(SHOW, "ip link set dev wg0 alias").apply("10.77.0.2", 51820, List.of(peer(1, null)));
        assertEquals(List.of(GUARD, SHOW, CREATE, MARK, SET_KEY, ADD, BRING_UP), calls.subList(0, 7));
        assertEquals(List.of("D"), set());
    }

    @Test void anotherComponentOfAnEarlierVersionThatCreatesTheInterfaceIsRefusedForAMomentOnly() throws Exception {
        emptyInterface(); // its "ip link add", without a mark
        alias = "";
        final WireGuard wg = machine();
        assertFalse(attempt(wg, "10.77.0.2"));
        key = OTHER_KEY; // its "wg set"
        listening = "51820";
        assertFalse(attempt(wg, "10.77.0.2"));
        assertNothingTouched();
        inet = MESH_ADDRESS; // its "ip addr add"
        assertTrue(attempt(wg, "10.77.0.2"), "recognised by its address and port");
        assertTrue(calls.contains(MARK), calls.toString());
    }

    private static boolean attemptQuietly(final WireGuard wg) {

        try {
            return attempt(wg, "10.77.0.2");
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test void anEmptyInterfaceWhoseLinkCannotBeReadIsNotTaken() {
        emptyInterface();
        linkFailure = "Cannot open netlink socket\n";
        final WireGuard wg = machine(SHOW);
        final String message = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of())).getMessage();
        assertTrue(message.contains("nothing says whether the interface wg0"), message);
        assertNothingTouched();
    }

    @Test void aCreationThatFailedInThisProcessIsFinishedAtTheNextCall() {
        emptyInterface();
        final boolean[] state = {false, true}; // the interface is there; wg fails
        final WireGuard wg = new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command).replace(dir + "/", "");
            calls.add(line);
            if (line.equals(CREATE)) state[0] = true;
            if (line.equals(SHOW) && !state[0]) return new WireGuard.Result(1, linkFailure);
            return line.equals(SET_KEY) && state[1] ? new WireGuard.Result(1, "refused") : new WireGuard.Result(0, answer(line));
        }, () -> now);
        assertFalse(attemptQuietly(wg));
        state[1] = false;
        assertTrue(attemptQuietly(wg), "it carries the mark");
        assertEquals(1, count(CREATE));
        assertTrue(calls.contains(BRING_UP), calls.toString());
    }

    @Test void anInterfaceReplacedWhileItIsReadIsNotTouched() {
        after = line -> {
            if (line.equals(PEERS) && index == 7) {
                index = 8;
                operatorsVpn();
            }
        };
        final WireGuard wg = machine();
        final String message = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(1, null)))).getMessage();
        assertTrue(message.startsWith("the interface wg0 of this machine was removed or replaced"), message);
        assertFalse(attemptQuietly(wg), "looked at afresh");
        assertNothingTouched();
    }

    @Test void anInterfaceThatCanNoLongerBeReadBeforeTheFirstChangeIsNotTouched() {
        peers = key(5);
        final WireGuard wg = new WireGuard(keyFile(), (command, input, limit) -> {
            final String line = String.join(" ", command);
            calls.add(line);
            final boolean second = line.equals(SHOW) && count(SHOW) > 1;
            return second ? new WireGuard.Result(1, "Cannot open netlink socket") : new WireGuard.Result(0, answer(line));
        }, () -> now);
        assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(1, null))));
        assertNothingTouched();
    }

    @Test void withoutItsKeyFileTheMeshIsRecognisedByItsAddressAndRevokedPeersStillGo() throws Exception {
        peers = key(0) + "\n" + key(1) + "\n";
        final WireGuard wg = machine();
        Files.delete(dir.resolve("wg.key"));
        final String message = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of(peer(1, null)))).getMessage();
        assertTrue(message.contains("private key file " + dir.resolve("wg.key")), message);
        assertTrue(calls.contains(removal(0)), calls.toString());
        assertFalse(calls.contains(SET_KEY), calls.toString());
    }

    @Test void withoutTheKeyFileAForeignInterfaceIsLeftAsItIsAndTheFileIsNamed() throws Exception {
        operatorsVpn();
        final WireGuard wg = machine();
        Files.delete(dir.resolve("wg.key"));
        final String message = assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of())).getMessage();
        assertTrue(message.contains("private key file " + dir.resolve("wg.key")), message);
        assertNothingTouched();
    }

    @Test void withoutTheKeyFileABlankAnswerIsNotTheOwnKey() throws Exception {
        operatorsVpn();
        for (String blank : new String[] {"", " "}) {
            key = blank;
            calls.clear();
            final WireGuard wg = machine();
            Files.delete(dir.resolve("wg.key"));
            assertThrows(IOException.class, () -> wg.apply("10.77.0.2", 51820, List.of()));
            assertNothingTouched();
        }
    }
}
