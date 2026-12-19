package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The durable spool folder of an instance ({@link UsageSpool#DIR_VARIABLE}, {@link UsageSpool#defaultDir(java.util.function.UnaryOperator, Path)}):
 * the variable when it names an absolute folder, the service's own default otherwise.
 *
 * @author David CABILLIC
 */
class UsageSpoolDirTest {

    static final Path FALLBACK = Path.of("usage-spool");

    static final Path DURABLE = Path.of("/var/lib/gluonify-usage/gluonify-app-shop");

    /** The variable's name is the contract Strange's process runtime sets. */
    @Test
    void theVariableIsTheContractName() {

        assertEquals(DURABLE, UsageSpool.defaultDir(Map.of("GLUONIFY_USAGE_SPOOL_DIR", DURABLE.toString())::get, FALLBACK));
    }

    @Test
    void anAbsoluteFolderInTheVariableIsUsed() {

        assertEquals(DURABLE, UsageSpool.defaultDir(Map.of(UsageSpool.DIR_VARIABLE, DURABLE.toString())::get, FALLBACK));
    }

    @Test
    void withoutTheVariableTheServiceKeepsItsDefault() {

        assertEquals(FALLBACK, UsageSpool.defaultDir(Map.<String, String>of()::get, FALLBACK));
    }

    @Test
    void aBlankRelativeOrMalformedValueIsIgnored() {

        for (final String value : new String[]{"", "   ", "usage", "./usage", "../var/lib/x", "/var/lib/\0x"}) {
            assertEquals(FALLBACK, UsageSpool.defaultDir(Map.of(UsageSpool.DIR_VARIABLE, value)::get, FALLBACK), "value [" + value + "]");
        }
    }

    @Test
    void theFolderIsNormalised() {

        assertEquals(DURABLE, UsageSpool.defaultDir(Map.of(UsageSpool.DIR_VARIABLE, "/var/lib/gluonify-usage/./x/../gluonify-app-shop")::get, FALLBACK));
    }

    @Test
    void aValueThatIsNotAnAbsoluteFolderIsWarnedOnceWithoutTheValue() {

        final java.util.logging.Logger log = java.util.logging.Logger.getLogger(UsageSpool.class.getName());
        final List<java.util.logging.LogRecord> records = new java.util.concurrent.CopyOnWriteArrayList<>();
        final java.util.logging.Handler handler = new java.util.logging.Handler() {

            @Override
            public void publish(final java.util.logging.LogRecord r) {

                records.add(r);
            }

            @Override
            public void flush() {

                // nothing buffered
            }

            @Override
            public void close() {

                // nothing to release
            }
        };
        log.addHandler(handler);
        try {
            UsageSpool.WARNED.set(false);
            UsageSpool.defaultDir(Map.of(UsageSpool.DIR_VARIABLE, "  ")::get, FALLBACK);
            assertEquals(List.of(), records, "a blank value is as unset: silent");
            UsageSpool.defaultDir(Map.of(UsageSpool.DIR_VARIABLE, "relative-spool")::get, FALLBACK);
            UsageSpool.defaultDir(Map.of(UsageSpool.DIR_VARIABLE, "other-relative")::get, FALLBACK);
            assertEquals(1, records.size(), "once per process");
            assertEquals(java.util.logging.Level.WARNING, records.get(0).getLevel());
            assertEquals(UsageSpool.NOT_ABSOLUTE, records.get(0).getMessage());
            UsageSpool.defaultDir(Map.of(UsageSpool.DIR_VARIABLE, DURABLE.toString())::get, FALLBACK);
            assertEquals(1, records.size(), "a good value is silent");
        } finally {
            log.removeHandler(handler);
        }
    }

    @Test
    void aNullFallbackIsReturnedAsIs() {

        assertNull(UsageSpool.defaultDir(Map.<String, String>of()::get, null));
    }

    @Test
    void theConvenienceReadsTheProcessEnvironment() {

        assertEquals(UsageSpool.defaultDir(System::getenv, FALLBACK), UsageSpool.defaultDir(FALLBACK));
    }
}
