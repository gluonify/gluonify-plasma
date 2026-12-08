package io.gluonify.plasma.gdown;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * A Bolt server of the local machine that answers just enough for a driver to send its credential: the handshake (version 5.0, whose {@code HELLO} carries the
 * authentication), then a {@code FAILURE} {@code Neo.ClientError.Security.Unauthorized}, as gDown answers a wrong credential. It keeps the first {@code HELLO} it
 * received, to check which credential the driver presented.
 *
 * @author David CABILLIC
 */
final class FakeBolt implements AutoCloseable {

    private static final String UNAUTHORIZED = "Neo.ClientError.Security.Unauthorized";

    private final ServerSocket server;

    private final CompletableFuture<String> hello = new CompletableFuture<>();

    /**
     * Opens the server on a free loopback port and serves it in a daemon thread.
     *
     * @throws IOException When no port can be opened
     */
    FakeBolt() throws IOException {

        server = new ServerSocket(0, 4, InetAddress.getLoopbackAddress());
        final Thread t = new Thread(this::serve, "fake-bolt");
        t.setDaemon(true);
        t.start();
    }

    /**
     * The port it listens on.
     *
     * @return The port
     */
    int port() {

        return server.getLocalPort();
    }

    /**
     * The first {@code HELLO} received, its bytes read as ISO-8859-1 (the strings of the message stay readable).
     *
     * @return The message
     * @throws Exception When none arrived within ten seconds
     */
    String hello() throws Exception {

        return hello.get(10, TimeUnit.SECONDS);
    }

    private void serve() {

        while (!server.isClosed()) {
            try (Socket s = server.accept()) {
                s.setSoTimeout(10_000);
                answer(s);
            } catch (final IOException e) {
                hello.completeExceptionally(e);
            }
        }
    }

    private void answer(final Socket s) throws IOException {

        final DataInputStream in = new DataInputStream(s.getInputStream());
        final OutputStream out = s.getOutputStream();
        in.readFully(new byte[20]); // magic and four proposed versions
        out.write(new byte[] {0, 0, 0, 5});
        out.flush();
        hello.complete(message(in));
        out.write(failure());
        out.flush();
    }

    /** One chunked message: chunks of a two-byte size, ended by an empty chunk. */
    private static String message(final DataInputStream in) throws IOException {

        final ByteArrayOutputStream m = new ByteArrayOutputStream();
        for (int size = in.readUnsignedShort(); size > 0; size = in.readUnsignedShort()) {
            final byte[] chunk = new byte[size];
            in.readFully(chunk);
            m.write(chunk);
        }
        return m.toString(StandardCharsets.ISO_8859_1);
    }

    /** {@code FAILURE {code, message}} in one chunk. */
    private static byte[] failure() {

        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0xB1); // a structure of one field
        body.write(0x7F); // FAILURE
        body.write(0xA2); // a map of two entries
        string(body, "code");
        string(body, UNAUTHORIZED);
        string(body, "message");
        string(body, "The client is unauthorized due to authentication failure.");
        final byte[] b = body.toByteArray();
        final ByteArrayOutputStream chunk = new ByteArrayOutputStream();
        chunk.write(b.length >> 8);
        chunk.write(b.length & 0xFF);
        chunk.writeBytes(b);
        chunk.write(0);
        chunk.write(0);
        return chunk.toByteArray();
    }

    /** A PackStream string shorter than 256 bytes. */
    private static void string(final ByteArrayOutputStream out, final String value) {

        final byte[] b = value.getBytes(StandardCharsets.UTF_8);
        if (b.length < 16) {
            out.write(0x80 | b.length);
        } else {
            out.write(0xD0);
            out.write(b.length);
        }
        out.writeBytes(b);
    }

    @Override
    public void close() throws IOException {

        server.close();
    }
}
