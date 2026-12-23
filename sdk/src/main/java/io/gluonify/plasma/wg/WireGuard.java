package io.gluonify.plasma.wg;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Management of a machine's WireGuard interface (Linux kernel, {@code ip} and {@code wg} tools of wireguard-tools): local key, interface, address, peers. Idempotent:
 * {@link #apply} brings the interface back to the desired state (up, address, listen port, peers added, updated, removed) without recreating it. The commands are built by pure functions (tested).
 *
 * <p>Beside the interface, a guard route makes the mesh range unreachable outside the tunnel: without it, the kernel sends the packets of an open connection to a mesh
 * address through the default gateway, in clear, as soon as the interface goes down. Nothing here removes it: another component of the machine may use the mesh, so
 * only the uninstaller does.
 *
 * @author David CABILLIC
 */
public final class WireGuard {
    private static final Logger LOG = Logger.getLogger(WireGuard.class.getName());
    private static final String LINK = "link";
    private static final String ADDR = "addr";
    private static final String SHOW = "show";
    private static final String REPAIRED = ": repaired";
    private static final String DEV = "dev";
    private static final String SET = "set";
    /** Metric of the guard route: any value above 0, the metric of the route the kernel adds with the interface's address, which must win while the tunnel is up. */
    private static final String GUARD_METRIC = "9999";
    /**
     * Repairs in a row of one property, without reading it right in between, after which it is left as it is: another program puts its own value back, and two
     * programs that correct each other every few seconds cut the tunnel for both.
     */
    private static final int MAX_REPAIRS = 3;
    /** MTU of the interface: 1500 less the 80 bytes of WireGuard over IPv6, and a margin for the paths below 1500 (VXLAN, cloud networks). */
    private static final String MTU = "1380";
    private static final Pattern MTU_SHOWN = Pattern.compile("\\bmtu " + MTU + "\\b");
    /** The administrative state in the flags of {@code ip link show}: {@code <POINTOPOINT,NOARP,UP,LOWER_UP>}. */
    private static final Pattern UP = Pattern.compile("[<,]UP[,>]");
    /** An IPv4 address with its prefix length in the output of {@code ip addr show}. */
    private static final Pattern INET = Pattern.compile("\\binet (\\S+)");

    /** The last command of a creation, and the repair of an interface that is down or has another MTU. */
    private static final List<String> UP_COMMAND = List.of("ip", LINK, SET, Overlay.INTERFACE, "mtu", MTU, "up");

    /** A mesh peer: public key, underlying endpoint (host:UDP port) and address in the mesh. */
    public record Peer(String id, String publicKey, String endpoint, String overlay) {}

    /**
     * Outcome of a command.
     *
     * @param status exit status
     * @param output standard output and error
     */
    record Result(int status, String output) {}

    /** Runs a command of the machine; replaced in the tests. */
    @FunctionalInterface
    interface Commands {

        /**
         * Runs a command to its end.
         *
         * @param command the command and its arguments
         * @param input its standard input
         * @return its outcome
         * @throws IOException if it cannot be started
         * @throws InterruptedException if the wait is interrupted
         */
        Result execute(List<String> command, String input) throws IOException, InterruptedException;
    }

    /** A command of a repair. */
    @FunctionalInterface
    private interface Action {

        void run() throws IOException, InterruptedException;
    }

    /** A property of the interface: repaired when it is wrong, until another program is seen to put its own value back each time. */
    private static final class Property {

        private final String name;
        /** Repairs done since the property was last read right. */
        private int repairs;
        /** Read wrong again after the last repair allowed. */
        private boolean contested;

        Property(final String name) {

            this.name = name;
        }

        /** Repairs the property if it is wrong, and logs it, unless it is contested. */
        void settle(final boolean right, final Action action, final Supplier<String> what) throws IOException, InterruptedException {

            if (right) {
                repairs = 0;
                contested = false;
            } else if (repairs >= MAX_REPAIRS) {
                contested = true;
            } else {
                action.run();
                repairs++;
                LOG.warning(what);
            }
        }
    }

    private final Path keyFile;
    private final Commands commands;
    private final Property tunnel = new Property("private key or port");
    private final Property address = new Property("address");
    private final Property state = new Property("state or MTU");
    /** The line about a contested interface was written; once until every property is read right again. */
    private boolean reported;

    /**
     * The WireGuard interface of this machine.
     *
     * @param keyFile file of the private key, created on the first use
     */
    public WireGuard(final Path keyFile) {

        this(keyFile, WireGuard::execute);
    }

    WireGuard(final Path keyFile, final Commands commands) {

        this.keyFile = keyFile;
        this.commands = commands;
    }

    /** Public key of this machine; the private key is created on the first call (0600) and never leaves the file. */
    public synchronized String publicKey() throws IOException, InterruptedException {
        if (!Files.exists(keyFile)) {
            Files.createDirectories(keyFile.toAbsolutePath().getParent());
            String priv = run(List.of("wg", "genkey")).strip();
            Path tmp = Files.createTempFile(keyFile.toAbsolutePath().getParent(), "wg-", ".tmp", java.nio.file.attribute.PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            Files.writeString(tmp, priv + "\n", StandardCharsets.UTF_8);
            Files.move(tmp, keyFile, java.nio.file.StandardCopyOption.ATOMIC_MOVE);
        }
        return derivedKey();
    }

    /** The public key of the key file, which must exist. */
    private String derivedKey() throws IOException, InterruptedException {

        final Result result = commands.execute(List.of("wg", "pubkey"), Files.readString(keyFile, StandardCharsets.UTF_8));
        final String key = result.output().strip();
        if (result.status() != 0) throw new IOException("wg pubkey: " + key);
        if (!Overlay.validKey(key)) throw new IOException("wg pubkey: no public key in the answer");
        return key;
    }

    /**
     * Brings the interface to: address {@code self}, listen port, and exactly these peers. The guard route comes first, at each call: a machine whose interface was
     * created by an earlier version gets it too, and a route removed by hand comes back. An existing interface that is down, or whose private key, listen port, address or
     * MTU is not the wanted one, is repaired; each repair is logged. A property that is wrong again after three repairs in a row is left as it is, with one ERROR: another
     * program of the machine sets it.
     *
     * @param self mesh address of this machine
     * @param port UDP listen port
     * @param peers the peers wanted
     * @throws IOException if a command fails; when it is the guard route, neither the interface nor its peers are touched
     * @throws InterruptedException if a command is interrupted
     */
    public synchronized void apply(final String self, final int port, final List<Peer> peers) throws IOException, InterruptedException {

        guardFirst();
        final Result link = commands.execute(List.of("ip", LINK, SHOW, Overlay.INTERFACE), "");
        if (link.status() == 0) {
            repair(link.output(), self, port);
        } else {
            for (List<String> c : createCommands(self, keyFile.toString(), port)) run(c);
        }
        Set<String> have = new HashSet<>(List.of(run(List.of("wg", SHOW, Overlay.INTERFACE, "peers")).split("\\s+")));
        Set<String> want = new HashSet<>();
        for (Peer p : peers) {
            if (!Overlay.validKey(p.publicKey()) || p.overlay() == null) continue;
            want.add(p.publicKey());
            run(peerCommand(p));
        }
        for (String k : have) if (!k.isBlank() && !want.contains(k)) run(List.of("wg", SET, Overlay.INTERFACE, "peer", k, "remove"));
    }

    /**
     * Installs the guard route: the whole mesh range, unreachable by any other way than the interface. Called by a component of a machine with WireGuard at its start,
     * before it dials or listens: after a reboot the interface only comes with the first {@link #apply}, whereas mesh addresses may be used at once. Idempotent;
     * {@link #apply} does it too.
     *
     * @throws IOException if the route cannot be installed
     * @throws InterruptedException if the command is interrupted
     */
    public static void guard() throws IOException, InterruptedException {

        run(WireGuard::execute, guardCommand());
    }

    /** The guard route before the interface; no tunnel without it. */
    private void guardFirst() throws IOException, InterruptedException {

        try {
            run(guardCommand());
        } catch (IOException e) {
            throw new IOException("guard route of the mesh not installed, tunnel not configured (without it, mesh traffic would leave in clear when "
                    + Overlay.INTERFACE + " goes down): " + e.getMessage(), e);
        }
    }

    /** Brings an existing interface back to its private key, its listen port, its address and its state; the state last, as at the creation. */
    private void repair(final String link, final String self, final int port) throws IOException, InterruptedException {

        final boolean ownKey = derivedKey().equals(run(List.of("wg", SHOW, Overlay.INTERFACE, "public-key")).strip());
        final String listening = run(List.of("wg", SHOW, Overlay.INTERFACE, "listen-port")).strip();
        tunnel.settle(ownKey && listening.equals(String.valueOf(port)), () -> run(keyCommand(keyFile.toString(), port)), () -> Overlay.INTERFACE + " had "
                + (ownKey ? "this machine's key" : "another private key") + " and listened on port " + listening + " instead of " + port + REPAIRED);
        final List<String> addresses = INET.matcher(run(List.of("ip", "-4", ADDR, SHOW, DEV, Overlay.INTERFACE))).results().map(m -> m.group(1)).toList();
        address.settle(addresses.equals(List.of(self + "/16")), () -> {
            run(List.of("ip", "-4", ADDR, "flush", DEV, Overlay.INTERFACE)); // before the addition: removing a first address also removes the later ones of its range
            run(addressCommand(self));
        }, () -> Overlay.INTERFACE + " had the address " + addresses + " instead of " + self + "/16" + REPAIRED);
        final boolean up = UP.matcher(link).find();
        state.settle(up && MTU_SHOWN.matcher(link).find(), () -> run(UP_COMMAND),
                () -> Overlay.INTERFACE + (up ? " had another MTU than " + MTU : " was down") + REPAIRED);
        reportContest();
    }

    private void reportContest() {

        final List<String> contested = Stream.of(tunnel, address, state).filter(p -> p.contested).map(p -> p.name).toList();
        if (!contested.isEmpty() && !reported) {
            LOG.severe(() -> "another program sets the " + String.join(", ", contested) + " of " + Overlay.INTERFACE + " again after each repair: left as it is, the mesh of this"
                    + " machine may not work. Likely cause: the control-plane and the agent of this machine each manage the interface; set"
                    + " gluonify.strange.wireguard.shared=true (GLUONIFY_STRANGE_WIREGUARD_SHARED) for the agent and restart it. Repairs resume once the interface is read"
                    + " right, or at a restart of this process");
        }
        reported = !contested.isEmpty();
    }

    // ---------- pure functions (tested)

    /**
     * The guard route: the range the interface routes, unreachable by any other way. Not bound to the interface, so it stays when the interface goes down or is deleted;
     * {@code replace} makes it idempotent and shareable by two components of a machine. {@code unreachable} rather than {@code blackhole}: a new connection fails at
     * once with "No route to host" (a blackhole gives "Invalid argument"), and forwarded traffic is answered by an ICMP error instead of silence.
     */
    static List<String> guardCommand() {

        return List.of("ip", "route", "replace", "unreachable", Overlay.SUBNET, "metric", GUARD_METRIC);
    }

    static List<List<String>> createCommands(final String self, final String keyFile, final int port) {
        return List.of(
                List.of("ip", LINK, "add", Overlay.INTERFACE, "type", "wireguard"),
                keyCommand(keyFile, port),
                addressCommand(self),
                UP_COMMAND);
    }

    private static List<String> keyCommand(final String keyFile, final int port) {

        return List.of("wg", SET, Overlay.INTERFACE, "private-key", keyFile, "listen-port", String.valueOf(port));
    }

    private static List<String> addressCommand(final String self) {

        return List.of("ip", ADDR, "add", self + "/16", DEV, Overlay.INTERFACE);
    }

    /** A peer: only its mesh address is routed to it ({@code allowed-ips} as /32), keepalive to traverse NATs. */
    static List<String> peerCommand(final Peer p) {
        List<String> c = new ArrayList<>(List.of("wg", SET, Overlay.INTERFACE, "peer", p.publicKey(), "allowed-ips", p.overlay() + "/32", "persistent-keepalive", "25"));
        if (p.endpoint() != null && !p.endpoint().isBlank()) {
            c.add("endpoint");
            c.add(p.endpoint());
        }
        return c;
    }

    private String run(final List<String> cmd) throws IOException, InterruptedException {

        return run(commands, cmd);
    }

    private static String run(final Commands commands, final List<String> cmd) throws IOException, InterruptedException {

        final Result result = commands.execute(cmd, "");
        if (result.status() != 0) throw new IOException(String.join(" ", cmd).replaceAll("private-key \\S+", "private-key …") + " : " + result.output().trim());
        return result.output();
    }

    private static Result execute(final List<String> cmd, final String input) throws IOException, InterruptedException {

        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        try (OutputStream in = p.getOutputStream()) {
            in.write(input.getBytes(StandardCharsets.UTF_8));
        }
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(p.waitFor(), out);
    }
}
