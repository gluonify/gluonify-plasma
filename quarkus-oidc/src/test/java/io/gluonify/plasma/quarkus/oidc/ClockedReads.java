package io.gluonify.plasma.quarkus.oidc;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Alternative;
import java.time.Duration;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The reads of an application whose clock only moves when the test says so.
 *
 * @author David CABILLIC
 */
@Alternative
@ApplicationScoped
public class ClockedReads extends KeyReads {

    private static final AtomicLong NOW = new AtomicLong();

    /** The reads, on the test's clock. */
    public ClockedReads() {

        super(NOW::get);
    }

    /** Lets this time pass. */
    static void pass(final Duration time) {

        NOW.addAndGet(time.toNanos());
    }
}
