package io.gluonify.plasma.wg;

import java.io.IOException;
import java.util.List;
import java.util.function.LongSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Tells whether the interface that has the name of the mesh is the mesh's, or one that the operator of the machine gave the same name. It only reads.
 *
 * <p>The guard route is no sign of it: the component has just installed it, and the versions before 2026-12-23 had none.
 *
 * @author David CABILLIC
 */
final class InterfaceOwner {

    /**
     * How long an interface must stay empty before it is taken for the mesh's. A tool such as {@code wg-quick} creates the interface, then gives it its configuration with
     * {@code wg}, which first resolves the names of the endpoints and tries again for minutes when no DNS server answers, as at a boot: the interface is empty meanwhile.
     */
    static final long EMPTY_MS = 900_000;
    private static final String SHOW = "show";
    /** Prefix length of the mesh range, with its slash. */
    static final String PREFIX = Overlay.SUBNET.substring(Overlay.SUBNET.indexOf('/'));
    /** Reads the IPv4 addresses of the interface. */
    static final List<String> SHOW_IPV4 = List.of("ip", "-4", "addr", SHOW, "dev", Overlay.INTERFACE);
    private static final List<String> SHOW_ADDRESSES = List.of("ip", "addr", SHOW, "dev", Overlay.INTERFACE);

    /** What {@code wg} prints for an interface without a private key. */
    private static final String NO_KEY = "(none)";
    /** The number the kernel gives to an interface. One deleted and made again gets another, unless its creator asks for a number or the counter has gone all the way round. */
    private static final Pattern LINK_INDEX = Pattern.compile("^(\\d+): " + Overlay.INTERFACE + "[:@]");
    /** An IPv4 address with its prefix length in the output of {@code ip addr show}. */
    private static final Pattern INET = Pattern.compile("\\binet (\\S+)");
    /** An address of either family. */
    private static final Pattern ANY_INET = Pattern.compile("\\binet6? ");
    private static final String OCTET = "(?:[1-9]?\\d|1\\d\\d|2[0-4]\\d|25[0-5])";
    /** An address of the mesh, in canonical form. */
    private static final Pattern MESH = Pattern.compile(Pattern.quote(Overlay.SUBNET.replace("0.0" + PREFIX, "")) + OCTET + "\\." + OCTET);

    private final Reading reading;
    private final OwnKey ownKey;
    private final LongSupplier clock;
    /** Index of the interface already recognised, or created, by this process; empty when there is none. */
    private String recognised = "";
    /** Index of the interface that the last call found empty; empty when there is none. */
    private String emptyIndex = "";
    /** When it was first found so. */
    private long emptySince;

    /** What an interface is. */
    enum Verdict {

        /** The mesh's: it may be changed. */
        MESH,
        /** Not the mesh's. */
        FOREIGN,
        /** Without any configuration, and not since long enough: an interrupted creation, or an interface that its owner is about to configure. */
        EMPTY
    }

    /** Runs a command that reads the machine. */
    @FunctionalInterface
    interface Reading {

        /**
         * Runs the command.
         *
         * @param command the command and its arguments
         * @return its output
         * @throws IOException if it fails
         * @throws InterruptedException if it is interrupted
         */
        String of(List<String> command) throws IOException, InterruptedException;
    }

    /** Gives the public key of this component. */
    @FunctionalInterface
    interface OwnKey {

        /**
         * Derives the key from the key file.
         *
         * @return the public key
         * @throws IOException if the key file cannot be read
         * @throws InterruptedException if the command is interrupted
         */
        String read() throws IOException, InterruptedException;
    }

    /** The owner of the interface, with a clock in milliseconds. */
    InterfaceOwner(final Reading reading, final OwnKey ownKey, final LongSupplier clock) {

        this.reading = reading;
        this.ownKey = ownKey;
        this.clock = clock;
    }

    /**
     * What the interface is. One recognised before stays the mesh's, whatever another program has changed on it since.
     *
     * @param link output of {@code ip link show}; empty when it could not be read
     * @param port listen port of the mesh
     * @return what it is
     * @throws IOException if the interface cannot be read, or if only the key file could tell and it cannot be read: nothing is known then
     * @throws InterruptedException if a command is interrupted
     */
    Verdict verdict(final String link, final int port) throws IOException, InterruptedException {

        final String index = index(link);
        if (!index.isEmpty() && index.equals(recognised)) return Verdict.MESH;
        final String before = emptyIndex;
        emptyIndex = "";
        final Verdict seen = look(port);
        if (seen == Verdict.FOREIGN || seen == Verdict.EMPTY && !emptyForLong(index, before)) return seen;
        recognised = index;
        return Verdict.MESH;
    }

    /**
     * Remembers the interface that this process has just created.
     *
     * @param link output of {@code ip link show}; empty when it could not be read
     */
    void created(final String link) {

        recognised = index(link);
    }

    private boolean emptyForLong(final String index, final String before) {

        if (index.isEmpty()) return false;
        if (!index.equals(before)) emptySince = clock.getAsLong();
        emptyIndex = index;
        return clock.getAsLong() - emptySince >= EMPTY_MS;
    }

    /** By its key; else by its addresses and its port, which stay when the key file is lost or when the interface passes from the agent to the control-plane. */
    private Verdict look(final int port) throws IOException, InterruptedException {

        String own = "";
        IOException unreadable = null;
        try {
            own = ownKey.read();
        } catch (IOException e) {
            unreadable = e; // the addresses and the port may still tell
        }
        final String key = reading.of(property("public-key")).strip();
        if (!own.isEmpty() && own.equals(key)) return Verdict.MESH; // empty: the key file could not be read
        final List<String> addresses = addresses(reading.of(SHOW_IPV4));
        final String listening = reading.of(property("listen-port")).strip();
        if (!addresses.isEmpty() && listening.equals(String.valueOf(port)) && addresses.stream().allMatch(InterfaceOwner::meshAddress)) return Verdict.MESH;
        if (unreadable != null) throw unreadable;
        return NO_KEY.equals(key) && "0".equals(listening) && bare() ? Verdict.EMPTY : Verdict.FOREIGN;
    }

    /** Neither a peer nor an address, IPv6 included. */
    private boolean bare() throws IOException, InterruptedException {

        return reading.of(property("peers")).isBlank() && !ANY_INET.matcher(reading.of(SHOW_ADDRESSES)).find();
    }

    // ---------- pure functions

    /** The index in the output of {@code ip link show}; empty when it is not there. */
    static String index(final String link) {

        final Matcher shown = LINK_INDEX.matcher(link);
        return shown.find() ? shown.group(1) : "";
    }

    /** The command that reads a property of the interface. */
    static List<String> property(final String name) {

        return List.of("wg", SHOW, Overlay.INTERFACE, name);
    }

    /** The IPv4 addresses, with their prefix length, in the output of {@link #SHOW_IPV4}. */
    static List<String> addresses(final String output) {

        return INET.matcher(output).results().map(m -> m.group(1)).toList();
    }

    /** Whether an address, without a prefix length, is one of the mesh. */
    static boolean inMesh(final String address) {

        return address != null && MESH.matcher(address).matches();
    }

    /** Whether an address with its prefix length is one that the mesh gives to the interface. */
    private static boolean meshAddress(final String address) {

        return address.endsWith(PREFIX) && inMesh(address.substring(0, address.length() - PREFIX.length()));
    }
}
