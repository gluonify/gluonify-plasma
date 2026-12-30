package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.tls.TlsConfiguration;
import io.quarkus.tls.TlsConfigurationRegistry;
import io.vertx.core.Future;
import io.vertx.core.Promise;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.ClientSSLOptions;
import io.vertx.ext.web.client.HttpRequest;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import org.eclipse.microprofile.config.Config;

/**
 * Reads a document of the provider in place of Quarkus, whose own client cannot be stopped once the headers are there: a server that sent them and then nothing
 * kept one of its five connections for good. Here one time covers the whole exchange, from the connection to the last byte, and past it the request is reset,
 * which closes its connection. An attempt to connect ends by itself, at most about twice that time after its start (TCP then TLS, each with the time of the read): the
 * client has five connections for each address, which abandoned attempts would otherwise hold for up to a minute. No redirection is followed: the keys of another host are not the provider's. One client for all tenants, never blocking.
 *
 * @author David CABILLIC
 */
@ApplicationScoped
public class ProviderReader {

    /** Largest answer accepted, 256 KiB: a set of keys or a discovery document is a few kilobytes. */
    static final int MAX_BYTES = 256 * 1024;

    /** Suffix of the property that names a tenant's TLS configuration. */
    static final String TLS_NAME = ".tls.tls-configuration-name";

    private static final String HTTPS = "HTTPS";

    /** The registry's word for a host name that is not verified. */
    private static final String NOT_VERIFIED = "NONE";

    private static final int OK = 200;

    private final Vertx vertx;

    private final TlsConfigurationRegistry registry;

    private final Config config;

    private final HttpClient client;

    /**
     * The reader of the application.
     *
     * @param vertx    Gives the client and the timer
     * @param registry The TLS configurations of the application
     * @param config   Names the one of each tenant, and gives the longest time of a read
     */
    @Inject
    public ProviderReader(final Vertx vertx, final TlsConfigurationRegistry registry, final Config config) {

        this.vertx = vertx;
        this.registry = registry;
        this.config = config;
        this.client = vertx.createHttpClient(options(config.getOptionalValue(KeySetFilter.READ_TIMEOUT, Duration.class)
            .orElseGet(() -> Duration.parse("PT" + KeySetFilter.READ_TIMEOUT_DEFAULT))));
    }

    /**
     * The options of the client: a TCP connection is attempted for as long as a document may take, not for the minute of Vert.x.
     *
     * @param timeout Longest time a read may take, its {@code HEAD} included
     * @return The options
     */
    static HttpClientOptions options(final Duration timeout) {

        return new HttpClientOptions().setConnectTimeout(Math.clamp(ProviderReadFilter.forDocument(timeout).toMillis(), 1, Integer.MAX_VALUE));
    }

    @PreDestroy
    void close() {

        client.close();
    }

    /**
     * Reads what Quarkus is about to ask for.
     *
     * @param tenant The tenant's name
     * @param asked  The request of Quarkus, not sent
     * @param budget Time for the whole exchange
     * @return The body of an answer with the status 200, else a {@link KeyReadException}
     */
    Future<Buffer> read(final String tenant, final HttpRequest<Buffer> asked, final Duration budget) {

        final RequestOptions options = new RequestOptions().setMethod(HttpMethod.GET).setHost(asked.host()).setPort(asked.port()).setURI(asked.uri())
            .setHeaders(asked.headers()).setFollowRedirects(false);
        if (Boolean.TRUE.equals(asked.ssl())) {
            options.setSsl(true).setSslOptions(tls(tenant).setSslHandshakeTimeoutUnit(TimeUnit.MILLISECONDS).setSslHandshakeTimeout(Math.max(1, budget.toMillis())));
        }
        final Promise<Buffer> answer = Promise.promise();
        final long timer = vertx.setTimer(Math.max(1, budget.toMillis()), id -> answer.tryFail(new KeyReadException("the provider has not answered in time")));
        final Future<HttpClientRequest> request = client.request(options);
        answer.future().onComplete(end -> {
            vertx.cancelTimer(timer);
            if (end.failed()) {
                request.onSuccess(HttpClientRequest::reset);
            }
        });
        request.compose(HttpClientRequest::send).onSuccess(response -> receive(response, answer)).onFailure(e -> answer.tryFail(failed(e)));
        return answer.future();
    }

    private static void receive(final HttpClientResponse response, final Promise<Buffer> answer) {

        response.exceptionHandler(e -> answer.tryFail(failed(e)));
        if (response.statusCode() != OK) {
            answer.tryFail(new KeyReadException("the provider answers with the status " + response.statusCode()));
            return;
        }
        final Buffer body = Buffer.buffer();
        response.endHandler(end -> answer.tryComplete(body)).handler(piece -> {
            if (body.length() + piece.length() > MAX_BYTES) {
                answer.tryFail(new KeyReadException("the provider's answer is over " + MAX_BYTES + " bytes"));
            }
            else {
                body.appendBuffer(piece);
            }
        });
    }

    private static KeyReadException failed(final Throwable cause) {

        return new KeyReadException("the exchange with the provider failed (" + cause.getClass().getSimpleName() + ")", cause);
    }

    /** What Quarkus gives its own client: the TLS configuration the tenant names, else the authorities of the JVM. */
    private ClientSSLOptions tls(final String tenant) {

        final Optional<String> name = config.getOptionalValue(OidcTenants.prefix(config, tenant) + TLS_NAME, String.class);
        final ClientSSLOptions options = TlsConfiguration.from(registry, name).map(TlsConfiguration::getClientSSLOptions).map(ClientSSLOptions::copy)
            .orElseGet(ClientSSLOptions::new);
        final String verification = options.getHostnameVerificationAlgorithm();
        if (verification == null) {
            options.setHostnameVerificationAlgorithm(HTTPS);
        }
        else if (NOT_VERIFIED.equals(verification)) {
            options.setHostnameVerificationAlgorithm("");
        }
        return options;
    }
}
