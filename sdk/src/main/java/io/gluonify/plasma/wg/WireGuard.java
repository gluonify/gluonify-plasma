package io.gluonify.plasma.wg;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Management of a machine's WireGuard interface (Linux kernel, {@code ip} and {@code wg} tools of wireguard-tools): local key, interface, address, peers. Idempotent:
 * {@link #apply} brings the interface back to the desired state (peers added, updated, removed) without recreating it. The commands are built by pure functions (tested).
 *
 * <p>Beside the interface, a guard route makes the mesh range unreachable outside the tunnel: without it, the kernel sends the packets of an open connection to a mesh
 * address through the default gateway, in clear, as soon as the interface goes down. Nothing here removes it: another component of the machine may use the mesh, so
 * only the uninstaller does.
 *
 * @author David CABILLIC
 */
public final class WireGuard {
    private static final String LINK = "link";
    private static final String SET = "set";
    /** Metric of the guard route: any value above 0, the metric of the route the kernel adds with the interface's address, which must win while the tunnel is up. */
    private static final String GUARD_METRIC = "9999";
    /** An IPv4 mesh address; the group is the network part of its /16, the prefix length given to the interface. */
    private static final Pattern MESH_ADDRESS = Pattern.compile("(\\d{1,3}\\.\\d{1,3})\\.\\d{1,3}\\.\\d{1,3}");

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
         * @return its outcome
         * @throws IOException if it cannot be started
         * @throws InterruptedException if the wait is interrupted
         */
        Result execute(List<String> command) throws IOException, InterruptedException;
    }

    private final Path keyFile;
    private final Commands commands;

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
        Process p = new ProcessBuilder("wg", "pubkey").redirectErrorStream(true).start();
        p.getOutputStream().write(Files.readString(keyFile, StandardCharsets.UTF_8).getBytes(StandardCharsets.UTF_8));
        p.getOutputStream().close();
        String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        if (p.waitFor() != 0 || !Overlay.validKey(out)) throw new IOException("wg pubkey: " + out);
        return out;
    }

    /**
     * Brings the interface to: address {@code self}, listen port, and exactly these peers. The guard route comes first, at each call: a machine whose interface was
     * created by an earlier version gets it too, and a route removed by hand comes back.
     *
     * @param self mesh address of this machine
     * @param port UDP listen port
     * @param peers the peers wanted
     * @throws IOException if a command fails; when it is the guard route, neither the interface nor its peers are touched
     * @throws InterruptedException if a command is interrupted
     */
    public synchronized void apply(final String self, final int port, final List<Peer> peers) throws IOException, InterruptedException {

        guard(self);
        if (commands.execute(List.of("ip", LINK, "show", Overlay.INTERFACE)).status() != 0) {
            for (List<String> c : createCommands(self, keyFile.toString(), port)) run(c);
        }
        Set<String> have = new HashSet<>(List.of(run(List.of("wg", "show", Overlay.INTERFACE, "peers")).split("\\s+")));
        Set<String> want = new HashSet<>();
        for (Peer p : peers) {
            if (!Overlay.validKey(p.publicKey()) || p.overlay() == null) continue;
            want.add(p.publicKey());
            run(peerCommand(p));
        }
        for (String k : have) if (!k.isBlank() && !want.contains(k)) run(List.of("wg", SET, Overlay.INTERFACE, "peer", k, "remove"));
    }

    /** Installs the guard route; no tunnel without it. */
    private void guard(final String self) throws IOException, InterruptedException {

        final List<String> command = guardCommand(self);
        try {
            run(command);
        } catch (IOException e) {
            throw new IOException("guard route of the mesh not installed, tunnel not configured (without it, mesh traffic would leave in clear when "
                    + Overlay.INTERFACE + " goes down): " + e.getMessage(), e);
        }
    }

    // ---------- pure functions (tested)

    /**
     * The guard route: the range the interface routes, unreachable by any other way. Not bound to the interface, so it stays when the interface goes down or is deleted;
     * {@code replace} makes it idempotent and shareable by two components of a machine. {@code unreachable} rather than {@code blackhole}: a new connection fails at
     * once with "No route to host" (a blackhole gives "Invalid argument"), and forwarded traffic is answered by an ICMP error instead of silence.
     *
     * @param self mesh address of this machine
     * @return the command
     * @throws IOException if {@code self} is not an IPv4 address: the range to protect is unknown
     */
    static List<String> guardCommand(final String self) throws IOException {

        final Matcher address = MESH_ADDRESS.matcher(String.valueOf(self));
        if (!address.matches()) throw new IOException("invalid mesh address: " + self);
        return List.of("ip", "route", "replace", "unreachable", address.group(1) + ".0.0/16", "metric", GUARD_METRIC);
    }

    static List<List<String>> createCommands(final String self, final String keyFile, final int port) {
        return List.of(
                List.of("ip", LINK, "add", Overlay.INTERFACE, "type", "wireguard"),
                List.of("wg", SET, Overlay.INTERFACE, "private-key", keyFile, "listen-port", String.valueOf(port)),
                List.of("ip", "addr", "add", self + "/16", "dev", Overlay.INTERFACE),
                List.of("ip", LINK, SET, Overlay.INTERFACE, "mtu", "1380", "up"));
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

        final Result result = commands.execute(cmd);
        if (result.status() != 0) throw new IOException(String.join(" ", cmd).replaceAll("private-key \\S+", "private-key …") + " : " + result.output().trim());
        return result.output();
    }

    private static Result execute(final List<String> cmd) throws IOException, InterruptedException {

        final Process p = new ProcessBuilder(cmd).redirectErrorStream(true).start();
        final String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new Result(p.waitFor(), out);
    }
}
