package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * What is known of the reads of the keys.
 *
 * @author David CABILLIC
 */
class KeyReadsTest {

    private static final String TENANT = "Default";

    private static final String OTHER = "portal";

    private final KeyReads reads = new KeyReads();

    @Test
    void aServiceIsColdUntilTheFirstGoodReadOfAnyTenant() {

        assertFalse(reads.cold(), "not started");
        reads.await(Set.of(TENANT, OTHER));
        assertTrue(reads.cold());
        reads.asked(TENANT);
        assertTrue(reads.cold(), "the read failed");
        reads.usable(OTHER);
        assertFalse(reads.cold(), "one tenant read");
        reads.asked(OTHER);
        assertFalse(reads.cold(), "a later failure changes nothing");
    }

    @Test
    void aServiceWithATenantThatOnlyARequestReadsIsNeverCold() {

        reads.await(Set.of());
        assertFalse(reads.cold());
    }
}
