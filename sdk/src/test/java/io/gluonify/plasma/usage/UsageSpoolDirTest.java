package io.gluonify.plasma.usage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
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
    void aNullFallbackIsReturnedAsIs() {

        assertNull(UsageSpool.defaultDir(Map.<String, String>of()::get, null));
    }

    @Test
    void theConvenienceReadsTheProcessEnvironment() {

        assertEquals(UsageSpool.defaultDir(System::getenv, FALLBACK), UsageSpool.defaultDir(FALLBACK));
    }
}
