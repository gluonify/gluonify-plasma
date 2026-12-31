package io.gluonify.plasma.logging;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.jboss.logging.Logger;
import org.junit.jupiter.api.Test;

/**
 * A Quarkus application that logs an exception at DEBUG: the file its own handler writes has the stack trace and no token.
 *
 * @author David CABILLIC
 */
@QuarkusTest
@TestProfile(JwsRedactionFileTest.FileLog.class)
class JwsRedactionFileTest {

    private static final Path LOG = Path.of("target", "jws-redaction-file.log");

    private static final String CATEGORY = "io.vertx.ext.web.RoutingContext";

    /** The file handler on, the category of Vert.x Web at DEBUG. */
    public static class FileLog implements QuarkusTestProfile {

        @Override
        public Map<String, String> getConfigOverrides() {

            return Map.of("quarkus.log.file.enabled", "true", "quarkus.log.file.path", LOG.toString(), "quarkus.log.category.\"" + CATEGORY + "\".level", "DEBUG");
        }
    }

    @Test
    void theFileHasTheStackTraceWithoutTheToken() throws IOException {

        final String token = JwsRedactionFilterTest.sampleJws();
        Logger.getLogger(CATEGORY).debug("RoutingContext failure (401)", new IllegalStateException("401", new IOException("Invalid signature: " + token)));
        final String written = Files.readString(LOG);
        assertTrue(written.contains("RoutingContext failure (401)"), written);
        assertTrue(written.contains("Caused by: java.io.IOException: Invalid signature: " + JwsRedactionFilter.REDACTED), written);
        assertTrue(written.contains("at " + JwsRedactionFileTest.class.getName()), written);
        assertFalse(written.contains(token), written);
    }
}
