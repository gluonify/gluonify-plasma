package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.oidc.common.OidcRequestContextProperties;
import io.quarkus.oidc.common.OidcRequestFilter;
import io.quarkus.oidc.common.OidcResponseFilter;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import java.time.Duration;

/**
 * Every read of one document of the provider, whoever caused it: one reader at a time, bounded in time and in size, its end told to the {@link ReadGate}.
 *
 * @author David CABILLIC
 */
abstract class ProviderReadFilter implements OidcRequestFilter, OidcResponseFilter {

    /** Name of the tenant among the properties Quarkus gives a filter. */
    private static final String TENANT_ID = "tenant-id";

    private static final int OK = 200;

    /** First status that is an error: a redirection is followed by Quarkus. */
    private static final int ERROR = 400;

    private static final int PARTS = 3;

    private final String document;

    private final ReadGate gate;

    private final Vertx vertx;

    /** The share of the time of each part of a read. */
    private final Duration part;

    /**
     * The filter of a document.
     *
     * @param document What it reads
     * @param gate     Admits the readers
     * @param vertx    Gives the timer of the body
     * @param timeout  Longest time a read may take, body included
     */
    ProviderReadFilter(final String document, final ReadGate gate, final Vertx vertx, final Duration timeout) {

        this.document = document;
        this.gate = gate;
        this.vertx = vertx;
        this.part = timeout.dividedBy(PARTS);
    }

    /**
     * Refuses a second reader, and bounds the read: a third of the time to connect, a third for the response's headers (the time-out of Vert.x, which ends
     * there), a third for the body.
     */
    @Override
    public void filter(final OidcRequestContext context) {

        final String tenant = tenant(context.contextProperties());
        if (!gate.enter(tenant, document)) {
            throw new KeysUnavailableException();
        }
        asked(tenant);
        context.request().getDelegate().timeout(Math.max(1, part.toMillis())).as(new BoundedBody(vertx, part, () -> gate.leave(tenant, document)));
    }

    /** Refuses an error and an unusable answer. */
    @Override
    public void filter(final OidcResponseContext context) {

        final String tenant = tenant(context.requestProperties());
        gate.leave(tenant, document);
        if (context.statusCode() >= ERROR) {
            throw new KeyReadException("the provider answers " + context.statusCode() + " for its " + document);
        }
        if (context.statusCode() == OK) {
            answered(tenant, context.responseBody());
        }
    }

    /**
     * A read starts.
     *
     * @param tenant The tenant's name
     */
    abstract void asked(String tenant);

    /**
     * A complete answer, status 200. Throws a {@link KeyReadException} when it is not usable.
     *
     * @param tenant The tenant's name
     * @param body   The answer, null when it is empty
     */
    abstract void answered(String tenant, Buffer body);

    private static String tenant(final OidcRequestContextProperties properties) {

        return properties.getString(TENANT_ID);
    }
}
