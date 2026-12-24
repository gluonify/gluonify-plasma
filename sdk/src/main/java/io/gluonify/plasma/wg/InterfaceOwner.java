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

    /** What {@code wg} prints for an interface without a private key. */
    private static final String NO_KEY = "(none)";
    /** The number the kernel gives to an interface, never the same one for an interface deleted and made again. */
    private static final Pattern INDEX = Pattern.compile("^(\\d+): " + Overlay.INTERFACE + "[:@]");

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
     * @throws IOException if the interface or the key file cannot be read: nothing is known then
     * @throws InterruptedException if a command is interrupted
     */
    boolean isMesh(final String link, final int port) throws IOException, InterruptedException {

        final Matcher shown = INDEX.matcher(link);
        final String index = shown.find() ? shown.group(1) : "";
        if (!index.isEmpty() && index.equals(recognised)) return true;
        final boolean mesh = looksLikeTheMesh(port);
        if (mesh) recognised = index;
        return mesh;
    }

    /**
     * By its key; else by its addresses and its port, which stay when the key file is lost or when the interface passes from the agent to the control-plane; else because
     * it is empty: a creation interrupted after its first command.
     */
    private boolean looksLikeTheMesh(final int port) throws IOException, InterruptedException {

        final String own = ownKey.read();
        final String key = reading.of(WireGuard.reading("public-key")).strip();
        if (own.equals(key)) return true;
        final List<String> addresses = WireGuard.addresses(reading.of(WireGuard.SHOW_ADDRESSES));
        final String listening = reading.of(WireGuard.reading("listen-port")).strip();
        if (addresses.isEmpty()) return NO_KEY.equals(key) && "0".equals(listening) && reading.of(WireGuard.reading("peers")).isBlank();
        return listening.equals(String.valueOf(port)) && addresses.stream().allMatch(WireGuard::meshAddress);
    }
}
