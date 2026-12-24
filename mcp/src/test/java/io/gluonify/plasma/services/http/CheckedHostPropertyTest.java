package io.gluonify.plasma.services.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.net.URI;
import org.junit.jupiter.api.Test;

/**
 * {@link CheckedHost} in a JVM started without the property it needs. Here because the JDK reads the property once per JVM, and that of the tests of
 * {@code services} has it.
 *
 * @author David CABILLIC
 */
class CheckedHostPropertyTest {

    @Test
    void theRefusalNamesThePropertyThatIsMissing() throws Exception {

        final URI address = URI.create("https://images.example/");
        final CheckedHost host = CheckedHost.of(address, name -> new InetAddress[] {InetAddress.getLoopbackAddress()}, a -> true);
        final RequestRefusedException e = assertThrows(RequestRefusedException.class, () -> host.request(address));
        assertEquals("a checked host needs a JVM started with -Djdk.httpclient.allowRestrictedHeaders=host", e.getMessage());
    }
}
