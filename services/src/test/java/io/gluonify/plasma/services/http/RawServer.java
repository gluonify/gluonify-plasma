package io.gluonify.plasma.services.http;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * A server on the loopback that sends exactly the bytes it is given, then holds or trickles its answer until the client goes away: what a service that stalls
 * in the middle of a body does. It tells when the client's connection was closed.
 *
 * @author David CABILLIC
 */
final class RawServer implements AutoCloseable {

    /** What an answer does once its first bytes are sent. */
    enum Then {

        /** The connection is closed: the answer is complete, or broken. */
        CLOSE,

        /** Nothing more comes. */
        STALL,

        /** One byte every 50 ms. */
        TRICKLE
    }

    private final ServerSocket socket;
    private final ExecutorService threads = Executors.newCachedThreadPool();
    private final CountDownLatch received = new CountDownLatch(1);
    private final Semaphore released = new Semaphore(0);
    private final List<String> requests = new CopyOnWriteArrayList<>();
    private final byte[] head;
    private final Then then;

    RawServer(final String head, final Then then) throws IOException {

        this.head = head.getBytes(StandardCharsets.ISO_8859_1);
        this.then = then;
        socket = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
        threads.execute(this::accept);
    }

    String address() {

        return "http://127.0.0.1:" + socket.getLocalPort() + "/v1/x";
    }

    /** The head of each request received. */
    List<String> requests() {

        return requests;
    }

    /** Open once a request has come. */
    CountDownLatch received() {

        return received;
    }

    /** Whether that many connections were closed by the client within 10 s. */
    boolean released(final int connections) throws InterruptedException {

        return released.tryAcquire(connections, 10, TimeUnit.SECONDS);
    }

    private void accept() {

        try {
            while (true) {
                final Socket client = socket.accept();
                threads.execute(() -> answer(client));
            }
        }
        catch (final IOException e) {
            // the server was closed: the end of the test
        }
    }

    private void answer(final Socket client) {

        try (client) {
            final InputStream in = client.getInputStream();
            final StringBuilder request = new StringBuilder();
            while (request.indexOf("\r\n\r\n") < 0) {
                request.append((char) in.read());
            }
            requests.add(request.toString());
            received.countDown();
            final OutputStream out = client.getOutputStream();
            out.write(head);
            out.flush();
            if (then == Then.CLOSE) {
                return;
            }
            hold(client, in, out);
            released.release();
        }
        catch (final IOException e) {
            released.release();
        }
    }

    /** Returns, or fails, when the client has closed its side. */
    private void hold(final Socket client, final InputStream in, final OutputStream out) throws IOException {

        client.setSoTimeout(50);
        while (true) {
            try {
                if (in.read() < 0) {
                    return;
                }
            }
            catch (final SocketTimeoutException e) {
                if (then == Then.TRICKLE) {
                    out.write('x');
                    out.flush();
                }
            }
        }
    }

    @Override
    public void close() throws IOException {

        socket.close();
        threads.shutdownNow();
    }
}
