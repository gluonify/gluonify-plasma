package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The SDK's send timeout ({@link UsageEmitter#SEND_TIMEOUT}) and the transports that use it: {@link UsageEmitter#http(String, java.nio.file.Path)}
 * and {@link UsageEmitter#fromEnvironment(java.util.function.UnaryOperator)}.
 *
 * @author David CABILLIC
 */
class UsageEmitterSendTimeoutTest {

    static final String RECORDS = "/v1/usage/records";

    HttpServer server;

    final List<String> paths = new CopyOnWriteArrayList<>();

    @AfterEach
    void stop() {

        if (server != null) {
            server.stop(0);
        }
    }

    String start() throws IOException {

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/", ex -> {
            ex.getRequestBody().readAllBytes();
            paths.add(ex.getRequestURI().getPath());
            ex.sendResponseHeaders(202, -1);
            ex.close();
        });
        server.start();
        return "http://127.0.0.1:" + server.getAddress().getPort();
    }

    /** Above the calorimeter's late wait (15 s by default, about 38 s contended). */
    @Test
    void theSendTimeoutIsSixtySeconds() {

        assertEquals(Duration.ofSeconds(60), UsageEmitter.SEND_TIMEOUT);
    }

    @Test
    void theHttpTransportWithoutATimeoutPostsToTheUsageRoute() throws Exception {

        final String base = start();
        assertEquals(202, UsageEmitter.http(base, null).post("{\"records\":[]}"));
        assertEquals(List.of(RECORDS), paths);
    }

    @Test
    void theEnvironmentTransportWithoutATimeoutFollowsTheAddress() throws Exception {

        final String base = start();
        assertNull(UsageEmitter.fromEnvironment(Map.<String, String>of()::get).get(), "no address");
        final Supplier<UsageEmitter.Transport> supplier = UsageEmitter.fromEnvironment(Map.of("GLUONIFY_SERVICE_CALORIMETER_URL", base)::get);
        final UsageEmitter.Transport transport = supplier.get();
        assertNotNull(transport);
        assertEquals(202, transport.post("{}"));
        assertEquals(List.of(RECORDS), paths);
    }
}
