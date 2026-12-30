package io.gluonify.plasma.quarkus.oidc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.Key;
import java.time.Duration;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/**
 * What is known of the reads of the keys.
 *
 * @author David CABILLIC
 */
class KeyReadsTest {

    private static final String TENANT = "Default";

    private static final String OTHER = "portal";

    private static final Key KEY = new SecretKeySpec(new byte[] {1}, "test");

    private final AtomicLong now = new AtomicLong(Long.MAX_VALUE - 1);

    private final KeyReads reads = new KeyReads(now::get);

    private void read(final String tenant) {

        reads.asked(tenant);
        reads.answered(tenant, Set.of(KEY));
        reads.usable(tenant);
    }

    @Test
    void aServiceIsColdUntilTheFirstGoodReadOfAnyTenant() {

        assertFalse(reads.cold(), "not started");
        reads.started(Set.of(TENANT, OTHER), true);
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

        reads.started(Set.of(TENANT), false);
        assertFalse(reads.cold());
        reads.started(Set.of(), true);
        assertFalse(reads.cold(), "no tenant at all");
    }

    @Test
    void aKeyIsTrustedOneHourAfterTheLastGoodReadThatHeldIt() {

        reads.started(Set.of(TENANT), true);
        assertFalse(reads.tooOld(KEY), "not from a provider");
        read(TENANT);
        now.addAndGet(Duration.ofHours(1).toNanos() - 1);
        assertFalse(reads.tooOld(KEY));
        reads.asked(TENANT);
        reads.answered(TENANT, Set.of(KEY));
        now.incrementAndGet();
        assertTrue(reads.tooOld(KEY), "an answer Quarkus did not take is not a good read");
        reads.usable(TENANT);
        assertFalse(reads.tooOld(KEY), "read again");
        now.addAndGet(Duration.ofHours(1).toNanos());
        reads.answered(TENANT, Set.of());
        reads.usable(TENANT);
        assertTrue(reads.tooOld(KEY), "a good read without this key does not make it younger");
    }

    @Test
    void aKeyOfAnAnswerReplacedBeforeItWasTakenHasAnAgeToo() {

        reads.started(Set.of(TENANT), true);
        reads.answered(TENANT, Set.of(KEY));
        reads.answered(TENANT, Set.of());
        reads.usable(TENANT);
        assertFalse(reads.tooOld(KEY));
        now.addAndGet(Duration.ofHours(1).toNanos());
        assertTrue(reads.tooOld(KEY), "two reads crossed: Quarkus may hold this key");
    }

    @Test
    void theFirstAnswerOfAnotherTenantIsNotAGoodReadEither() {

        reads.started(Set.of(TENANT, OTHER), true);
        read(TENANT);
        now.addAndGet(Duration.ofHours(1).toNanos());
        reads.asked(OTHER);
        reads.answered(OTHER, Set.of(KEY));
        assertTrue(reads.tooOld(KEY), "this read has not ended well: one hour from the last one that did");
        reads.usable(OTHER);
        assertFalse(reads.tooOld(KEY));
    }

    @Test
    void aKeyNoGoodReadEverHeldIsTrustedOneHourFromItsFirstAnswer() {

        reads.started(Set.of(TENANT, OTHER), true);
        reads.answered(TENANT, Set.of(KEY));
        now.addAndGet(Duration.ofHours(1).toNanos());
        reads.answered(TENANT, Set.of(KEY));
        reads.answered(OTHER, Set.of(KEY));
        assertTrue(reads.tooOld(KEY), "a later answer does not start the hour again");
    }

    @Test
    void twoTenantsOfOneProviderReadTheKeyForEachOther() {

        reads.started(Set.of(TENANT, OTHER), true);
        read(TENANT);
        now.addAndGet(Duration.ofHours(1).toNanos());
        read(OTHER);
        assertFalse(reads.tooOld(KEY));
    }

    @Test
    void theKeyOfATenantThatIsNotReadPeriodicallyHasNoAge() {

        reads.started(Set.of(TENANT), false);
        read(OTHER);
        now.addAndGet(Duration.ofHours(2).toNanos());
        assertFalse(reads.tooOld(KEY), "nobody tried to read it: the provider may be well");
    }
}
