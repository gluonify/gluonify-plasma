package io.gluonify.plasma.wg;

import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.function.Supplier;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Management of a machine's WireGuard interface (Linux kernel, {@code ip} and {@code wg} tools of wireguard-tools): local key, interface, address, peers. Idempotent:
 * {@link #apply} brings the interface back to the desired state (up, address, listen port, peers added, updated, removed) without recreating it. The commands are built by pure functions (tested).
 *
 * <p>An existing interface of that name that is not the mesh's ({@link InterfaceOwner}) is not touched, and the mesh does not come up.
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
    private static final String ROUTE = "route";
    private static final String ADD = "add";
    private static final String SHOW = "show";
    private static final String REPAIRED = ": repaired";
    private static final String PEER = "peer";
    private static final String ENDPOINT = "endpoint";
    private static final int PAUSE_MINUTES = 5;
    private static final String CONTEST_FAILURE = "another program sets the private key, the port or the address of " + Overlay.INTERFACE + " again after each repair: the mesh of this"
            + " machine does not work. Likely cause: the control-plane and the agent of this machine each manage the interface; set gluonify.strange.wireguard.shared=true"
            + " (GLUONIFY_STRANGE_WIREGUARD_SHARED) for the agent and restart it alone. One repair is tried every " + PAUSE_MINUTES + " min";
    private static final String FOREIGN = "this machine has an interface " + Overlay.INTERFACE + " that is not the mesh's (neither its key, nor its addresses and its port): another VPN, perhaps"
            + " not configured yet, or a leftover. It is left as it is, and this machine has no mesh. The mesh needs that name, which no setting changes: rename it, or remove it if it is a"
            + " leftover (ip link del " + Overlay.INTERFACE + "). The mesh then comes up by itself";
    private static final String UNKNOWN_OWNER = "nothing says whether the interface " + Overlay.INTERFACE + " of this machine is the mesh's: it is left as it is, peers to remove included, and"
            + " this machine has no mesh until that can be told. If it is not the mesh's, rename it or remove it. Cause: ";
    private static final String REPLACED = "the interface " + Overlay.INTERFACE + " of this machine was removed or replaced while it was read: nothing is changed on it, and the next call looks"
            + " at it again";
    private static final String ROUTE_LOST = "another program removes the route of " + Overlay.SUBNET + " through " + Overlay.INTERFACE + " again after each repair: the guard route"
            + " refuses the traffic of the mesh meanwhile. One repair is tried every " + PAUSE_MINUTES + " min";
    private static final String UNRESOLVED = "the name of its endpoint was not resolved in time";
    private static final String WAITING = "the name of its endpoint waits for its turn, at one of the next calls";
    private static final String NO_FAILURE = "";
    private static final String DEV = "dev";
    private static final String SET = "set";
    /** Metric of the guard route: any value above 0, the metric of the route the kernel adds with the interface's address, which must win while the tunnel is up. */
    private static final String GUARD_METRIC = "9999";
    /**
     * Origin of the guard route, and of the mesh's own, which the kernel writes itself. By default {@code ip} writes {@code boot}, and systemd-networkd, where it manages the interfaces, removes at each of its starts the routes
     * of that origin that it did not set itself. It leaves those of the kernel.
     */
    private static final String GUARD_PROTOCOL = "kernel";
    /**
     * Repairs in a row of one property, without reading it right in between, after which the next ones are spaced ({@link #PAUSE_MS}): another program puts its own value back, and two
     * programs that correct each other every few seconds cut the tunnel for both.
     */
    private static final int MAX_REPAIRS = 3;
    /** Time between two repairs of a contested property: long beside the cut of a few seconds that each one costs when the other program is still there. */
    static final long PAUSE_MS = PAUSE_MINUTES * 60_000L;
    /** Longest wait for a command, which is then destroyed: they all answer in milliseconds. */
    static final Duration TIMEOUT = Duration.ofSeconds(5);
    /**
     * Longest wait for the names of the endpoints, all those of one call together: the caller's cycle also carries the heartbeat of the machine, which is declared dead after 30 s
     * without one. The C library waits 5 s for a first DNS server that is dead before it asks the second one, for each name: two names have the time for it, and the next
     * call starts with the others. By itself {@code wg} would try again for more than a minute ({@link #NO_RETRY}).
     */
    static final Duration NAMES_BUDGET = Duration.ofSeconds(12);
    /** What must be left of {@link #NAMES_BUDGET} to try one more name: the 5 s of a dead first DNS server and 1 s for the answer of the second. With less it waits for the next call. */
    static final Duration NAME_MINIMUM = Duration.ofSeconds(6);
    /** Variable of {@code wg}: how many times it tries again a name that cannot be resolved for now (15 by default). The next call of {@link #apply} is the retry. */
    private static final String NO_RETRY = "WG_ENDPOINT_RESOLUTION_RETRIES";
    /** What {@code ip} says of an interface that is not there; another failure tells nothing about it. */
    private static final String ABSENT = "does not exist";
    /** MTU of the interface: 1500 less the 80 bytes of WireGuard over IPv6, and a margin for the paths below 1500 (VXLAN, cloud networks). */
    private static final String MTU = "1380";
    private static final Pattern MTU_SHOWN = Pattern.compile("\\bmtu " + MTU + "\\b");
    /** The administrative state in the flags of {@code ip link show}: {@code <POINTOPOINT,NOARP,UP,LOWER_UP>}. */
    private static final Pattern UP = Pattern.compile("[<,]UP[,>]");

    private static final String OCTET = "(?:[1-9]?\\d|1\\d\\d|2[0-4]\\d|25[0-5])";
    private static final Pattern IPV4 = Pattern.compile(OCTET + "(?:\\." + OCTET + "){3}");
    /** The characters of an IPv6 address, with its zone and with or without brackets: it is not resolved, {@code wg} refuses it at once when it is wrong. */
    private static final Pattern IPV6 = Pattern.compile("\\[?[0-9A-Fa-f.]*:[0-9A-Fa-f:.]*:[0-9A-Fa-f.]*(?:%[\\w.-]{1,15})?]?");
    /** A host name as the DNS resolves it: labels of 1 to 63 letters, digits, underscores and inner hyphens, with or without the final dot. Never an option, never a space. */
    private static final String LABEL = "\\w(?:[\\w-]{0,61}\\w)?";
    private static final Pattern HOST_NAME = Pattern.compile(LABEL + "(?:\\." + LABEL + ")*+\\.?");
    private static final int MAX_HOST = 254;
    private static final Pattern PORT = Pattern.compile("\\d{1,5}");
    private static final int MAX_PORT = 65_535;

    private static final List<String> SHOW_LINK = List.of("ip", LINK, SHOW, Overlay.INTERFACE);

    /** The last command of a creation, and the repair of an interface that is down or has another MTU. */
    private static final List<String> UP_COMMAND = List.of("ip", LINK, SET, Overlay.INTERFACE, "mtu", MTU, "up");

    /** The route of the mesh through the interface, which the kernel adds with the address; empty when it is not there. The guard route has no interface: it is not shown. */
    private static final List<String> SHOW_ROUTE = List.of("ip", ROUTE, SHOW, Overlay.SUBNET, DEV, Overlay.INTERFACE);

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
         * @param limit how long it may take
         * @return its outcome
         * @throws IOException if it cannot be started
         * @throws InterruptedException if the wait is interrupted
         */
        Result execute(List<String> command, String input, Duration limit) throws IOException, InterruptedException;
    }

    /** A command of a repair. */
    @FunctionalInterface
    private interface Action {

        void run() throws IOException, InterruptedException;
    }

    /**
     * A property of the interface, repaired when it is wrong. When another program is seen to put its own value back each time, the property is contested: one repair every
     * {@link #PAUSE_MS} only, so that the other program does not lose the tunnel every few seconds and so that this one takes over once it is alone.
     */
    private final class Property {

        private final String name;
        /** Repairs done since the property was last right. */
        private int repairs;
        /** Readings in a row that were right. */
        private int right;
        private boolean contested;
        /** When a contested property may be repaired again. */
        private long retryAt;

        Property(final String name) {

            this.name = name;
        }

        /** Takes a reading of the property, and repairs it if it is wrong, with one line per repair as long as it is not contested. */
        void settle(final boolean ok, final Action action, final Supplier<String> what) throws IOException, InterruptedException {

            right = ok ? right + 1 : 0;
            if (ok) {
                calm();
            } else if (repairs < MAX_REPAIRS) {
                action.run();
                repairs++;
                LOG.warning(what);
            } else if (!contested) {
                contested = true;
                retryAt = clock.getAsLong() + PAUSE_MS;
                LOG.warning(() -> "the " + name + " of " + Overlay.INTERFACE + " is set again by another program after each repair: one repair every " + PAUSE_MINUTES
                        + " min until it holds");
            } else if (clock.getAsLong() >= retryAt) {
                retryAt = clock.getAsLong() + PAUSE_MS;
                action.run();
            }
        }

        /** A contested property must be right several times in a row: between two calls of this program, the other one may not have run yet. */
        private void calm() {

            if (contested && right < MAX_REPAIRS) return;
            if (contested) LOG.info(() -> "the " + name + " of " + Overlay.INTERFACE + " is no longer set by another program");
            contested = false;
            repairs = 0;
        }

        /** Whether the property was wrong at the last reading and is left so for now. */
        boolean lost() {

            return contested && right == 0;
        }
    }

    /**
     * The interface is right, but some peers could not be set, or only without their endpoint: the traffic with the others is carried.
     */
    public static final class IncompleteMeshException extends IOException {

        private static final long serialVersionUID = 1L;

        IncompleteMeshException(final String message) {

            super(message);
        }
    }

    /** A command that did not end in time. */
    static final class CommandTimeoutException extends IOException {

        private static final long serialVersionUID = 1L;

        CommandTimeoutException(final String message) {

            super(message);
        }
    }

    /** The failures of a call, thrown once everything that can still be done was done. */
    private static final class Failures {

        private final List<IOException> all = new ArrayList<>();

        /** Runs an action, and tells whether it succeeded. */
        boolean attempt(final Action action) throws InterruptedException {

            try {
                action.run();
                return true;
            } catch (IOException e) {
                add(e);
                return false;
            }
        }

        void add(final IOException failure) {

            all.add(failure);
        }

        /** Throws the only failure as it is, or several as one whose message has them all, the same line once, and their number. */
        void raise() throws IOException {

            if (all.isEmpty()) return;
            final IOException first = all.get(0);
            if (all.size() == 1) throw first;
            final String messages = all.stream().map(Throwable::getMessage).distinct().collect(Collectors.joining("; also: "));
            final IOException several = new IOException(messages + " (" + all.size() + " failures)", first);
            all.stream().skip(1).forEach(several::addSuppressed);
            throw several;
        }
    }

    /** The time for the names of one call. */
    private static final class Names {

        private final long end;
        /** Whether a name was tried: the first one has the whole time, so that it is not resolved is its own doing. */
        private boolean used;
        /** Names left for the next call. */
        private int waiting;

        Names(final long end) {

            this.end = end;
        }
    }

    /** Whether the interface is there; unknown when {@code ip} failed for another reason. */
    private enum Presence { PRESENT, ABSENT, UNKNOWN }

    /** What {@code ip link show} says of the interface. */
    private record Link(Presence presence, String output) {}

    private final Path keyFile;
    private final Commands commands;
    /** The peers whose endpoint's name had its turn, the latest last, each with why it failed, or {@link #NO_FAILURE}: the kernel then has its endpoint. */
    private final Map<Peer, String> tried = new LinkedHashMap<>();
    private final LongSupplier clock;
    private final InterfaceOwner owner;
    private final Property tunnel = new Property("private key or port");
    private final Property address = new Property("address");
    private final Property frame = new Property("MTU");
    private final Property meshRoute = new Property(ROUTE);
    /** Whether this process has said that the interface could not be marked. */
    private boolean unmarkedSaid;
    /** Calls in a row that found the interface down. */
    private int downs;

    /**
     * The WireGuard interface of this machine.
     *
     * @param keyFile file of the private key, created on the first use
     */
    public WireGuard(final Path keyFile) {

        this(keyFile, WireGuard::execute, () -> System.nanoTime() / 1_000_000);
    }

    /** The same with the commands and a clock in milliseconds. */
    WireGuard(final Path keyFile, final Commands commands, final LongSupplier clock) {

        this.keyFile = keyFile;
        this.commands = commands;
        this.clock = clock;
        this.owner = new InterfaceOwner(this::run, this::ownKey);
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

        final Result result = commands.execute(List.of("wg", "pubkey"), Files.readString(keyFile, StandardCharsets.UTF_8), TIMEOUT);
        final String key = result.output().strip();
        if (result.status() != 0) throw new IOException("wg pubkey: " + key);
        if (!Overlay.validKey(key)) throw new IOException("wg pubkey: no public key in the answer");
        return key;
    }

    /** The same, with a failure that names the file. */
    private String ownKey() throws IOException, InterruptedException {

        try {
            return derivedKey();
        } catch (IOException e) {
            throw new IOException("the private key file " + keyFile + " of this machine cannot be used (" + e + ")", e);
        }
    }

    /**
     * Brings the interface to: address {@code self}, listen port, and exactly these peers. An existing interface that is not the mesh's, or that cannot be read, is left as it
     * is, peers included: only the guard route is installed, and the call fails until the name is free. The guard route comes first, at each call: a machine whose interface was
     * created by an earlier version gets it too, and a route removed by hand comes back. An existing interface that is down, or whose private key, listen port, address or
     * MTU is not the wanted one, is repaired, as is the route of the range through it when it is missing; each repair is logged. A property that is wrong again after
     * three repairs in a row is set by another program of the machine: it is then repaired every five minutes only, and the call fails as long as it is the key, the port,
     * the address or the route.
     *
     * <p>A failure does not stop the rest. The peers that must go are removed first and whatever fails, guard route included: a revoked machine must not stay a peer because
     * something else is broken, and a removal opens no way in clear (the packets for that peer then have no destination inside the interface). Without the guard
     * route the interface is neither created, repaired nor given a peer: a repair takes the address away for an instant, when only that route keeps the traffic in.
     *
     * <p>The names of the endpoints are resolved within 12 s for all of them. Those that have no time left wait for the next call, which starts with them; meanwhile their peers
     * keep the endpoint they have, and this is a failure only for a name that was not resolved at its last turn, or had none yet.
     *
     * @param self mesh address of this machine, within {@link Overlay#SUBNET}: with another one, only the guard route is installed and the peers that must go are removed
     * @param port UDP listen port
     * @param peers the peers wanted
     * @throws IncompleteMeshException if the interface is right but a peer could not be set as described; the others are
     * @throws IOException for another failure, or several in one, once the rest was done; the same failures give the same message, which the caller logs once
     * @throws InterruptedException if a command is interrupted
     */
    public synchronized void apply(final String self, final int port, final List<Peer> peers) throws IOException, InterruptedException {

        final Failures failures = new Failures();
        final boolean known = InterfaceOwner.inMesh(self);
        if (!known) failures.add(new IOException("mesh address of this machine refused, not an address of " + Overlay.SUBNET + ": only the guard route and the removals are done"));
        final boolean guarded = failures.attempt(this::guardFirst) && known;
        final Link link = readLink(failures);
        final boolean ready;
        tried.keySet().retainAll(peers);
        if (link.presence() == Presence.ABSENT) {
            tried.clear(); // the endpoints went with the interface
            ready = guarded && failures.attempt(() -> create(self, port));
        } else if (!isMesh(failures, link, port)) {
            ready = false;
        } else {
            final List<String> others = others(failures, peers);
            final boolean same = stillThere(failures, link);
            if (same) remove(failures, others);
            ready = same && guarded && link.presence() == Presence.PRESENT;
            if (ready) repair(failures, link.output(), self, port);
        }
        if (ready) setPeers(failures, peers.stream().filter(WireGuard::usable).toList());
        failures.raise();
    }

    private Link readLink(final Failures failures) throws InterruptedException {

        try {
            final Result result = commands.execute(SHOW_LINK, "", TIMEOUT);
            if (result.status() == 0) return new Link(Presence.PRESENT, result.output());
            if (result.output().contains(ABSENT)) return new Link(Presence.ABSENT, "");
            throw new IOException(described(SHOW_LINK) + " : " + result.output().trim());
        } catch (IOException e) {
            failures.add(e);
            return new Link(Presence.UNKNOWN, "");
        }
    }

    /** Whether the existing interface may be changed; when not, the failure says why. */
    private boolean isMesh(final Failures failures, final Link link, final int port) throws InterruptedException {

        try {
            if (owner.isMesh(link.output(), port)) return true;
            failures.add(new IOException(FOREIGN));
        } catch (IOException e) {
            failures.add(new IOException(UNKNOWN_OWNER + e.getMessage(), e));
        }
        return false;
    }

    private void create(final String self, final int port) throws IOException, InterruptedException {

        final List<List<String>> all = createCommands(self, keyFile.toString(), port);
        run(all.get(0));
        mark(); // at once: until the key is set, nothing else tells whose it is
        for (List<String> c : all.subList(1, all.size())) run(c);
    }

    /**
     * Marks the interface as the mesh's, so that a later run recognises it even empty. A failure stops nothing: the interface is recognised by its key as soon as it has one,
     * and without the right to change interfaces the commands that follow fail and say so.
     */
    private void mark() throws InterruptedException {

        try {
            run(InterfaceOwner.MARK);
        } catch (IOException e) {
            if (!unmarkedSaid) {
                LOG.warning(() -> Overlay.INTERFACE + " could not be marked as the mesh's: " + e.getMessage() + ". The mesh works without it; but if its creation is interrupted before the key"
                        + " is set, it has to be removed by hand (ip link del " + Overlay.INTERFACE + ")");
            }
            unmarkedSaid = true;
        }
    }

    private static boolean usable(final Peer p) {

        return Overlay.validKey(p.publicKey()) && p.overlay() != null;
    }

    /** The keys of the peers that must go. */
    private List<String> others(final Failures failures, final List<Peer> peers) throws InterruptedException {

        final Set<String> want = peers.stream().filter(WireGuard::usable).map(Peer::publicKey).collect(Collectors.toSet());
        final List<String> others = new ArrayList<>();
        failures.attempt(() -> {
            final List<String> present = List.of(run(InterfaceOwner.property("peers")).split("\\s+"));
            tried.replaceAll((p, outcome) -> outcome.equals(NO_FAILURE) && !present.contains(p.publicKey()) ? WAITING : outcome); // removed by another program, endpoint included
            present.stream().filter(k -> !k.isBlank() && !want.contains(k)).forEach(others::add);
        });
        return others;
    }

    private void remove(final Failures failures, final List<String> keys) throws InterruptedException {

        for (String k : keys) failures.attempt(() -> run(List.of("wg", SET, Overlay.INTERFACE, PEER, k, "remove")));
    }

    /**
     * Whether the interface is still the one that was looked at, just before the first change: the commands take a name, and another interface may have it by now. What
     * remains is the time of the changes themselves. An interface whose link could not be read was recognised by its key or its address: there is no index to compare.
     */
    private boolean stillThere(final Failures failures, final Link link) throws InterruptedException {

        if (link.presence() == Presence.UNKNOWN) return true;
        final Link now = readLink(failures);
        if (now.presence() == Presence.UNKNOWN) return false; // the failure is told
        if (now.presence() == Presence.PRESENT && InterfaceOwner.index(now.output()).equals(InterfaceOwner.index(link.output()))) return true;
        failures.add(new IOException(REPLACED));
        return false;
    }

    /**
     * Sets each peer. Those without a name to resolve come first; then the names, within {@link #NAMES_BUDGET} for all of them, those never tried first and then the one whose turn
     * was the longest ago. The first one has the whole time and always uses its turn; a later one that is cut keeps its place, and is the first of the next call: whatever the time
     * each takes, every name has the whole time at least once in as many calls as there are names. A peer whose endpoint is refused, not resolved or left for the next call is set without it: it can
     * still open the tunnel from its side, and an endpoint already known is kept.
     */
    private void setPeers(final Failures failures, final List<Peer> peers) throws InterruptedException {

        final Map<String, String> failed = new HashMap<>();
        for (Peer p : peers) {
            if (!named(p.endpoint())) failed.put(p.publicKey(), setAddressed(p));
        }
        final List<Peer> turns = List.copyOf(tried.keySet());
        final Names names = new Names(clock.getAsLong() + NAMES_BUDGET.toMillis());
        for (Peer p : peers.stream().filter(p -> named(p.endpoint())).sorted(Comparator.comparingInt(turns::indexOf)).toList()) {
            failed.put(p.publicKey(), setNamed(p, names));
        }
        if (names.waiting > 0) LOG.log(Level.FINE, "names of endpoints left for the next call: {0}", names.waiting);
        failed.values().removeIf(NO_FAILURE::equals);
        addFailed(failures, peers, failed);
    }

    /** Sets a peer that has no name to resolve; gives what to say of it, or {@link #NO_FAILURE}. */
    private String setAddressed(final Peer p) throws InterruptedException {

        try {
            run(checked(p));
            return NO_FAILURE;
        } catch (IOException e) {
            return withoutEndpoint(p, e.getMessage());
        }
    }

    /**
     * Sets a peer whose endpoint has a name, if enough time is left; gives what to say of it, or {@link #NO_FAILURE}. A name left for the next call keeps the outcome of its last
     * turn, so that the same failures give the same message whichever names had their turn.
     */
    private String setNamed(final Peer p, final Names names) throws InterruptedException {

        final List<String> command;
        try {
            command = checked(p);
        } catch (IOException e) {
            return withoutEndpoint(p, e.getMessage());
        }
        final long left = names.end - clock.getAsLong();
        final boolean first = !names.used;
        final String outcome = left < NAME_MINIMUM.toMillis() ? WAITING : resolve(command, Duration.ofMillis(left));
        names.used = true;
        if (outcome.equals(WAITING) || outcome.equals(UNRESOLVED) && !first) {
            names.waiting++;
            return withoutEndpoint(p, tried.getOrDefault(p, WAITING));
        }
        tried.remove(p); // its place: it goes to the end
        tried.put(p, outcome);
        return outcome.equals(NO_FAILURE) ? outcome : withoutEndpoint(p, outcome);
    }

    /** Runs the command of a peer whose endpoint has a name; gives why it failed, or {@link #NO_FAILURE}. */
    private String resolve(final List<String> command, final Duration limit) throws InterruptedException {

        try {
            run(commands, command, limit);
            return NO_FAILURE;
        } catch (CommandTimeoutException e) {
            LOG.log(Level.FINE, "the name of an endpoint is not resolved in time", e);
            return UNRESOLVED;
        } catch (IOException e) {
            return e.getMessage();
        }
    }

    /** Sets a peer without its endpoint, which failed for this reason, or only waits for its turn ({@link #NO_FAILURE}); gives what to say of the peer. */
    private String withoutEndpoint(final Peer p, final String reason) throws InterruptedException {

        final String peer = PEER + " " + p.id() + " of the mesh ";
        if (p.endpoint() == null || p.endpoint().isBlank() || !InterfaceOwner.inMesh(p.overlay())) return peer + "not set: " + reason;
        final boolean waiting = reason.equals(NO_FAILURE);
        try {
            run(peerCommand(new Peer(p.id(), p.publicKey(), null, p.overlay())));
            return waiting ? NO_FAILURE : peer + "set without its endpoint: " + reason;
        } catch (IOException e) {
            LOG.log(Level.FINE, "the peer fails without its endpoint too: the first reason is the one to tell", e);
            return peer + "not set: " + (waiting ? e.getMessage() : reason);
        }
    }

    /** One failure for all these peers: the first in the order of the caller, so that the same failures always give the same message. */
    private static void addFailed(final Failures failures, final List<Peer> peers, final Map<String, String> failed) {

        final String others = failed.size() > 1 ? " (" + failed.size() + " peers have a failure)" : "";
        peers.stream().map(p -> failed.get(p.publicKey())).filter(Objects::nonNull).findFirst().ifPresent(m -> failures.add(new IncompleteMeshException(m + others)));
    }

    /** Whether {@code wg} has a name to resolve. */
    private static boolean named(final String endpoint) {

        if (endpoint == null || endpoint.isBlank()) return false;
        final String host = endpoint.substring(0, Math.max(0, endpoint.lastIndexOf(':')));
        return host.length() > MAX_HOST || !IPV4.matcher(host).matches() && !IPV6.matcher(host).matches();
    }

    /** The command of a peer whose mesh address and endpoint can be given to {@code wg}: the endpoint comes from what another machine declared, and is not quoted in the refusal. */
    private static List<String> checked(final Peer p) throws IOException {

        if (!InterfaceOwner.inMesh(p.overlay())) throw new IOException("its mesh address is not an address of " + Overlay.SUBNET);
        final String endpoint = p.endpoint();
        if (endpoint != null && !endpoint.isBlank()) {
            final int colon = endpoint.lastIndexOf(':');
            final String host = endpoint.substring(0, Math.max(0, colon));
            final String port = endpoint.substring(colon + 1);
            if (!PORT.matcher(port).matches() || Integer.parseInt(port) < 1 || Integer.parseInt(port) > MAX_PORT) throw new IOException("the port of its endpoint is not one");
            if (named(endpoint) && (host.length() > MAX_HOST || !HOST_NAME.matcher(host).matches())) {
                throw new IOException("its endpoint is neither an IP address nor a host name");
            }
        }
        return peerCommand(p);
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

        guard(WireGuard::execute);
    }

    static void guard(final Commands commands) throws IOException, InterruptedException {

        run(commands, guardCommand());
    }

    /** The guard route before the interface; no tunnel without it. */
    private void guardFirst() throws IOException, InterruptedException {

        try {
            run(guardCommand());
        } catch (IOException e) {
            throw new IOException("guard route of the mesh not installed: no tunnel is created, an existing one is left as it was, less the peers to remove (without the route,"
                    + " mesh traffic would leave in clear when " + Overlay.INTERFACE + " goes down): " + e.getMessage(), e);
        }
    }

    /** Marks an existing interface of the mesh, and brings it back to its private key, its listen port, its address and its state; the state last, as at the creation. Each is tried whatever the others do. */
    private void repair(final Failures failures, final String link, final String self, final int port) throws InterruptedException {

        if (!InterfaceOwner.marked(link)) mark();
        failures.attempt(() -> repairTunnel(port));
        final boolean addressed = failures.attempt(() -> repairAddress(self)) && !address.lost();
        final boolean up = failures.attempt(() -> repairState(link));
        if (addressed && up) failures.attempt(() -> repairRoute(self)); // the kernel refuses it without the address, or on an interface that is down
        if (tunnel.lost() || address.lost()) failures.add(new IOException(CONTEST_FAILURE));
    }

    /**
     * A down interface is brought up at each call: that is never a contest. No component of the platform takes it down, and bringing it up takes nothing from another program,
     * whereas a key or an address written again is taken from the one that wrote it. Only the lines are limited.
     */
    private void repairState(final String link) throws IOException, InterruptedException {

        if (UP.matcher(link).find()) {
            downs = 0;
            frame.settle(MTU_SHOWN.matcher(link).find(), () -> run(UP_COMMAND), () -> Overlay.INTERFACE + " had another MTU than " + MTU + REPAIRED);
            return;
        }
        run(UP_COMMAND);
        downs++;
        if (downs <= MAX_REPAIRS) LOG.warning(Overlay.INTERFACE + " was down" + REPAIRED);
        else if (downs == MAX_REPAIRS + 1) LOG.warning(Overlay.INTERFACE + " goes down again after each repair: brought up at each call, no longer logged");
    }

    private void repairTunnel(final int port) throws IOException, InterruptedException {

        final boolean ownKey = ownKey().equals(run(InterfaceOwner.property("public-key")).strip());
        final String listening = run(InterfaceOwner.property("listen-port")).strip();
        tunnel.settle(ownKey && listening.equals(String.valueOf(port)), () -> run(keyCommand(keyFile.toString(), port)), () -> Overlay.INTERFACE
                + (ownKey ? "" : " had another private key and") + " listened on port " + listening + (ownKey ? " instead of " + port : "") + REPAIRED);
    }

    private void repairAddress(final String self) throws IOException, InterruptedException {

        final List<String> addresses = InterfaceOwner.addresses(run(InterfaceOwner.SHOW_IPV4));
        address.settle(addresses.equals(List.of(self + InterfaceOwner.PREFIX)), () -> {
            run(List.of("ip", "-4", ADDR, "flush", DEV, Overlay.INTERFACE)); // before the addition: removing a first address also removes the later ones of its range
            run(addressCommand(self));
        }, () -> Overlay.INTERFACE + " had the address " + addresses + " instead of " + self + InterfaceOwner.PREFIX + REPAIRED);
    }

    /**
     * The route the kernel adds with the address, gone when somebody deleted it or when the address was given without it ({@code noprefixroute}): the guard route then refuses
     * all the traffic of the mesh. It is added, never put in the place of another: a route of the same range and the same metric (0) through another interface makes the call
     * fail and say so. One with another metric stays in the table, and the mesh's wins over it.
     */
    private void repairRoute(final String self) throws IOException, InterruptedException {

        meshRoute.settle(!run(SHOW_ROUTE).isBlank(), () -> run(routeCommand(self)), () -> Overlay.INTERFACE + " had no route for " + Overlay.SUBNET + REPAIRED);
        if (meshRoute.lost()) throw new IOException(ROUTE_LOST);
    }

    // ---------- pure functions (tested)

    /**
     * The guard route: the range the interface routes, unreachable by any other way. Not bound to the interface, so it stays when the interface goes down or is deleted;
     * {@code replace} makes it idempotent and shareable by two components of a machine. {@code unreachable} rather than {@code blackhole}: a new connection fails at
     * once with "No route to host" (a blackhole gives "Invalid argument"), and forwarded traffic is answered by an ICMP error instead of silence.
     *
     * <p>The protocol ({@link #GUARD_PROTOCOL}) is not in the key of a route (range, TOS, metric, table): the route of an earlier version, without it, is changed in place,
     * never doubled. A removal names no protocol, so that it takes either one.
     */
    static List<String> guardCommand() {

        return List.of("ip", ROUTE, "replace", "unreachable", Overlay.SUBNET, "proto", GUARD_PROTOCOL, "metric", GUARD_METRIC);
    }

    static List<List<String>> createCommands(final String self, final String keyFile, final int port) {
        return List.of(
                List.of("ip", LINK, ADD, Overlay.INTERFACE, "type", "wireguard"),
                keyCommand(keyFile, port),
                addressCommand(self),
                UP_COMMAND);
    }

    private static List<String> keyCommand(final String keyFile, final int port) {

        return List.of("wg", SET, Overlay.INTERFACE, "private-key", keyFile, "listen-port", String.valueOf(port));
    }

    private static List<String> addressCommand(final String self) {

        return List.of("ip", ADDR, ADD, self + InterfaceOwner.PREFIX, DEV, Overlay.INTERFACE);
    }

    /** The route as the kernel writes it. */
    private static List<String> routeCommand(final String self) {

        return List.of("ip", ROUTE, ADD, Overlay.SUBNET, DEV, Overlay.INTERFACE, "proto", GUARD_PROTOCOL, "scope", LINK, "src", self);
    }

    /** A peer: only its mesh address is routed to it ({@code allowed-ips} as /32), keepalive to traverse NATs. */
    static List<String> peerCommand(final Peer p) {
        List<String> c = new ArrayList<>(List.of("wg", SET, Overlay.INTERFACE, PEER, p.publicKey(), "allowed-ips", p.overlay() + "/32", "persistent-keepalive", "25"));
        if (p.endpoint() != null && !p.endpoint().isBlank()) {
            c.add(ENDPOINT);
            c.add(p.endpoint());
        }
        return c;
    }

    private String run(final List<String> cmd) throws IOException, InterruptedException {

        return run(commands, cmd);
    }

    private static String run(final Commands commands, final List<String> cmd) throws IOException, InterruptedException {

        return run(commands, cmd, TIMEOUT);
    }

    private static String run(final Commands commands, final List<String> cmd, final Duration limit) throws IOException, InterruptedException {

        final Result result = commands.execute(cmd, "", limit);
        if (result.status() != 0) throw new IOException(described(cmd) + " : " + result.output().trim());
        return result.output();
    }

    /** The command for a message: neither the path of the private key nor the key of a peer. */
    private static String described(final List<String> cmd) {

        return String.join(" ", cmd).replaceAll("(private-key|peer) \\S+", "$1 …");
    }

    /** Runs a command; its output is read by a thread of its own, so that a command that says nothing and does not end is still destroyed in time. */
    static Result execute(final List<String> cmd, final String input, final Duration timeout) throws IOException, InterruptedException {

        final ProcessBuilder builder = new ProcessBuilder(cmd).redirectErrorStream(true);
        builder.environment().put(NO_RETRY, "0");
        final Process p = builder.start();
        try {
            final FutureTask<byte[]> output = new FutureTask<>(() -> p.getInputStream().readAllBytes());
            final Thread reader = new Thread(output, "wireguard-command");
            reader.setDaemon(true);
            reader.start();
            give(p, input);
            if (!p.waitFor(timeout.toMillis(), TimeUnit.MILLISECONDS)) throw late(cmd, timeout);
            return new Result(p.exitValue(), new String(output.get(timeout.toMillis(), TimeUnit.MILLISECONDS), StandardCharsets.UTF_8));
        } catch (ExecutionException e) {
            throw new IOException(described(cmd) + " : output not read", e);
        } catch (TimeoutException e) {
            throw late(cmd, timeout);
        } finally {
            p.destroyForcibly();
        }
    }

    private static CommandTimeoutException late(final List<String> cmd, final Duration timeout) {

        return new CommandTimeoutException(described(cmd) + " : no end after " + timeout.toMillis() + " ms, stopped");
    }

    private static void give(final Process p, final String input) {

        try (OutputStream in = p.getOutputStream()) {
            in.write(input.getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            LOG.log(Level.FINE, "input not read by the command, whose status tells the rest", e);
        }
    }
}
