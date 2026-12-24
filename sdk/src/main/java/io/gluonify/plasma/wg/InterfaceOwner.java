package io.gluonify.plasma.wg;

import java.io.IOException;
import java.util.List;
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

    private static final String DEV = "dev";
    /**
     * Alias of the interfaces that the mesh creates or recognises. It only tells whose an empty interface is: a creation interrupted before the key was set, or another
     * program's interface that is not configured yet ({@code wg-quick} waits without end for the names of its endpoints). Beside a configuration it proves nothing.
     */
    private static final String ALIAS = "gluonify-mesh";
    /** Marks the interface. */
    static final List<String> MARK = List.of("ip", "link", "set", DEV, Overlay.INTERFACE, "alias", ALIAS);
    private static final String SHOW = "show";
    /** Prefix length of the mesh range, with its slash. */
    static final String PREFIX = Overlay.SUBNET.substring(Overlay.SUBNET.indexOf('/'));
    /** Reads the IPv4 addresses of the interface. */
    static final List<String> SHOW_IPV4 = List.of("ip", "-4", "addr", SHOW, DEV, Overlay.INTERFACE);
    private static final List<String> SHOW_ADDRESSES = List.of("ip", "addr", SHOW, DEV, Overlay.INTERFACE);

    private static final String PUBLIC_KEY = "public-key";
    private static final String LISTEN_PORT = "listen-port";
    /** What {@code wg} prints for an interface without a private key. */
    private static final String NO_KEY = "(none)";
    /** The number the kernel gives to an interface. One deleted and made again gets another, unless its creator asks for a number or the counter has gone all the way round. */
    private static final Pattern LINK_INDEX = Pattern.compile("^(\\d+): " + Overlay.INTERFACE + "[:@]");
    /** The line of the alias in the output of {@code ip link show}, when it is exactly the mark. */
    private static final Pattern ALIAS_LINE = Pattern.compile("^\\s+alias " + ALIAS + "\\s*$", Pattern.MULTILINE);
    /** An IPv4 address with its prefix length in the output of {@code ip addr show}. */
    private static final Pattern INET = Pattern.compile("\\binet (\\S+)");
    /** An address of either family. */
    private static final Pattern ANY_INET = Pattern.compile("\\binet6? ");
    private static final String OCTET = "(?:[1-9]?\\d|1\\d\\d|2[0-4]\\d|25[0-5])";
    /** An address of the mesh, in canonical form. */
    private static final Pattern MESH = Pattern.compile(Pattern.quote(Overlay.SUBNET.replace("0.0" + PREFIX, "")) + OCTET + "\\." + OCTET);

    private final Reading reading;
    private final OwnKey ownKey;
    /** Index of the interface already recognised by this process; empty when there is none. */
    private String recognised = "";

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

    InterfaceOwner(final Reading reading, final OwnKey ownKey) {

        this.reading = reading;
        this.ownKey = ownKey;
    }

    /**
     * Whether the interface is the mesh's. One recognised before stays so, whatever another program has changed on it since.
     *
     * @param link output of {@code ip link show}; empty when it could not be read
     * @param port listen port of the mesh
     * @return true if the interface may be changed
     * @throws IOException if the interface cannot be read, or if only the key file could tell and it cannot be read: nothing is known then
     * @throws InterruptedException if a command is interrupted
     */
    boolean isMesh(final String link, final int port) throws IOException, InterruptedException {

        final String index = index(link);
        if (!index.isEmpty() && index.equals(recognised)) return true;
        final boolean mesh = configuredByTheMesh(port) || unfinished(link);
        if (mesh) recognised = index;
        return mesh;
    }

    /** By its key; else by its addresses and its port, which stay when the key file is lost or when the interface passes from the agent to the control-plane. */
    private boolean configuredByTheMesh(final int port) throws IOException, InterruptedException {

        String own = "";
        IOException unreadable = null;
        try {
            own = ownKey.read();
        } catch (IOException e) {
            unreadable = e; // the addresses and the port may still tell
        }
        final String key = reading.of(property(PUBLIC_KEY)).strip();
        if (!own.isEmpty() && own.equals(key)) return true; // empty: the key file could not be read
        final List<String> addresses = addresses(reading.of(SHOW_IPV4));
        final String listening = reading.of(property(LISTEN_PORT)).strip();
        if (!addresses.isEmpty() && listening.equals(String.valueOf(port)) && addresses.stream().allMatch(InterfaceOwner::meshAddress)) return true;
        if (unreadable != null) throw unreadable;
        return false;
    }

    /**
     * Whether it is a creation of the mesh that was interrupted before the key was set: the mark, and nothing else, neither key, peer nor address, IPv6 included. The listen
     * port does not count: the kernel gives a random one to an interface that is up.
     */
    private boolean unfinished(final String link) throws IOException, InterruptedException {

        if (!link.isEmpty() && !marked(link)) return false;
        final boolean empty = NO_KEY.equals(reading.of(property(PUBLIC_KEY)).strip())
                && reading.of(property("peers")).isBlank() && !ANY_INET.matcher(reading.of(SHOW_ADDRESSES)).find();
        if (empty && link.isEmpty()) throw new IOException("it is empty, and its alias could not be read");
        return empty;
    }

    // ---------- pure functions

    /** The index in the output of {@code ip link show}; empty when it is not there. */
    static String index(final String link) {

        final Matcher shown = LINK_INDEX.matcher(link);
        return shown.find() ? shown.group(1) : "";
    }

    /** Whether the output of {@code ip link show} has the mark. */
    static boolean marked(final String link) {

        return ALIAS_LINE.matcher(link).find();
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
