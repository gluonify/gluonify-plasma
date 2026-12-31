package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.oidc.common.OidcRequestContextProperties;
import io.quarkus.oidc.common.OidcRequestFilter;
import io.quarkus.oidc.common.OidcResponseFilter;
import io.smallrye.mutiny.Uni;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpMethod;
import io.vertx.ext.web.client.HttpRequest;
import jakarta.inject.Inject;
import java.time.Duration;
import org.eclipse.microprofile.config.Config;

/**
 * Every read of one document of the provider, whoever caused it: one reader at a time, the document read and judged by the module, then handed to Quarkus as the
 * answer of its own request, turned into a {@code HEAD}. A failure at any step is a failed read for Quarkus.
 *
 * @author David CABILLIC
 */
abstract class ProviderReadFilter implements OidcRequestFilter, OidcResponseFilter {

    /** Name of the tenant among the properties Quarkus gives a filter; absent for another OIDC client of the application. */
    private static final String TENANT_ID = "tenant-id";

    private static final int OK = 200;

    /** The time of a read is cut in three: two parts for the document, and at least one for the {@code HEAD}, which has what the document leaves. */
    private static final int PARTS = 3;

    /** Not a parameter of the constructors, since those of the filters are public. */
    @Inject
    Config config;

    private final String document;

    private final ReadGate gate;

    private final ProviderReader reader;

    private final Duration timeout;

    /**
     * Only for the client proxy of a filter, a subclass made by the build. A bean built through it is never used: the fields left unset are the proxy's, which hands
     * every call to the real filter, built by the other constructor.
     */
    protected ProviderReadFilter() {

        this(null, null, null, Duration.ZERO);
    }

    /**
     * The filter of a document.
     *
     * @param document What it reads
     * @param gate     Admits the readers
     * @param reader   Reads the document
     * @param timeout  Longest time a read may take, body included
     */
    ProviderReadFilter(final String document, final ReadGate gate, final ProviderReader reader, final Duration timeout) {

        this.document = document;
        this.gate = gate;
        this.reader = reader;
        this.timeout = timeout;
    }

    /**
     * The time of the document.
     *
     * @param timeout Longest time a read may take
     * @return The part of it within which the document must be there
     */
    static Duration forDocument(final Duration timeout) {

        return timeout.dividedBy(PARTS).multipliedBy(PARTS - 1L);
    }

    /**
     * The time limit of the {@code HEAD}. Its client applies it twice, to the connection and again to the headers, so it is half of what is left.
     *
     * @param timeout Longest time a read may take
     * @param spent   Time the document took
     * @return Milliseconds, positive
     */
    static long forHead(final Duration timeout, final Duration spent) {

        return Math.max(1, timeout.minus(spent).toMillis() / 2);
    }

    @Override
    public Uni<Void> filter(final OidcRequestFilterContext context) {

        final String tenant = tenant(context.contextProperties());
        return tenant == null ? Uni.createFrom().voidItem() : Uni.createFrom().deferred(() -> read(tenant, context.request().getDelegate()));
    }

    private Uni<Void> read(final String tenant, final HttpRequest<Buffer> request) {

        if (!gate.enter(tenant, document)) {
            return Uni.createFrom().failure(refusal(tenant));
        }
        asked(tenant);
        final long start = System.nanoTime();
        return Uni.createFrom().completionStage(() -> reader.read(tenant, request, forDocument(timeout)).toCompletionStage()).invoke(body -> {
            check(tenant, body);
            request.method(HttpMethod.HEAD).followRedirects(false).timeout(forHead(timeout, Duration.ofNanos(System.nanoTime() - start)))
                .as(new KnownBody(body));
        }).onFailure().invoke(e -> gate.leave(tenant, document)).replaceWithVoid();
    }

    @Override
    public Uni<Void> filter(final OidcResponseFilterContext context) {

        final String tenant = tenant(context.requestProperties());
        if (tenant == null) {
            return Uni.createFrom().voidItem();
        }
        gate.leave(tenant, document);
        if (context.statusCode() != OK) {
            return Uni.createFrom().failure(new KeyReadException("the provider answers with the status " + context.statusCode() + " to a HEAD of its " + document));
        }
        accepted(tenant);
        return Uni.createFrom().voidItem();
    }

    /**
     * Why a second reader is refused, decided now: a moment later the read in progress may be over.
     *
     * @param tenant The tenant's name
     * @return The failure
     */
    abstract RuntimeException refusal(String tenant);

    /**
     * A read starts.
     *
     * @param tenant The tenant's name
     */
    abstract void asked(String tenant);

    /**
     * Judges a complete answer. Throws a {@link KeyReadException} when Quarkus must not see it.
     *
     * @param tenant The tenant's name
     * @param body   The answer
     */
    abstract void check(String tenant, Buffer body);

    /**
     * Quarkus takes the answer.
     *
     * @param tenant The tenant's name
     */
    abstract void accepted(String tenant);

    /** The tenant that reads, under the name the rest of the module looks for; null for another client. */
    private String tenant(final OidcRequestContextProperties properties) {

        final String name = properties.getString(TENANT_ID);
        return name == null ? null : OidcTenants.known(config, name);
    }
}
