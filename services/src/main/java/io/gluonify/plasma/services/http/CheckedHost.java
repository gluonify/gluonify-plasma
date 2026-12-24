package io.gluonify.plasma.services.http;

import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedTrustManager;

/**
 * A host given by a customer, resolved once, all of its addresses checked ({@link PublicAddress}), and called at the address that was checked. A plain
 * {@link HttpClient} resolves the name again when it connects: a name that changes in between would lead it to an internal address (DNS rebinding).
 *
 * <p>A host with several addresses is refused when ONE of them is not public; the first one is called, in the order of the resolver, and there is no second try
 * at the next. The resolution is not covered by the timeout of the request: the system's resolver has its own.
 *
 * <p>{@link #client} and {@link #request} go together: the request is sent to the address itself, with the name in the {@code Host} header, and the client
 * asks for the certificate of the name. The JDK lets nobody set {@code Host} unless the JVM starts with {@code -D}{@value #HOST_PROPERTY}{@code =host}: without
 * it {@link #request} is refused, never sent under another name.
 *
 * @author David CABILLIC
 */
public final class CheckedHost {

    /** The system property the JVM needs, with the value {@code host}, before its first HTTP client. */
    public static final String HOST_PROPERTY = "jdk.httpclient.allowRestrictedHeaders";

    private static final Pattern NUMERIC = Pattern.compile("[0-9.]+|\\[.*");

    /** In a host of digits and dots: the JDK reads 0177.0.0.1 as 177.0.0.1, other programs (curl, git) as 127.0.0.1. */
    private static final Pattern LEADING_ZERO = Pattern.compile("(?:^|\\.)0[0-9]");

    private final String host;
    private final List<InetAddress> addresses;

    private CheckedHost(final String host, final List<InetAddress> addresses) {

        this.host = host;
        this.addresses = addresses;
    }

    /** Name resolution, replaceable in the tests of a service. */
    @FunctionalInterface
    public interface Resolver {

        /**
         * The addresses of a host.
         *
         * @param host the name
         * @return its addresses
         * @throws UnknownHostException the name has none
         */
        InetAddress[] resolve(String host) throws UnknownHostException;
    }

    /**
     * Resolves and checks the host of an address, with the resolver of the system.
     *
     * @param address an absolute http or https address
     * @return the host
     * @throws RequestRefusedException the address is malformed or carries credentials; {@link HostRefusedException} when the host is not public
     * @throws UnknownHostException    the host has no address (the message does not name it)
     */
    public static CheckedHost of(final URI address) throws RequestRefusedException, UnknownHostException {

        return of(address, InetAddress::getAllByName, PublicAddress::isPublic);
    }

    /**
     * Resolves and checks the host of an address.
     *
     * @param address  an absolute http or https address
     * @param resolver resolves the name
     * @param accepted the addresses accepted: {@code PublicAddress::isPublic}, except in the tests of a service that call a server on the loopback
     * @return the host
     * @throws RequestRefusedException the address is malformed or carries credentials; {@link HostRefusedException} when an address is not accepted
     * @throws UnknownHostException    the host has no address (the message does not name it)
     */
    public static CheckedHost of(final URI address, final Resolver resolver, final Predicate<InetAddress> accepted)
            throws RequestRefusedException, UnknownHostException {

        final String host = hostOf(address);
        final List<InetAddress> addresses = resolve(host, resolver);
        if (!addresses.stream().allMatch(accepted)) {
            throw new HostRefusedException();
        }
        return new CheckedHost(host, addresses);
    }

    private static String hostOf(final URI address) throws RequestRefusedException {

        final String scheme = address.getScheme();
        final String host = address.getHost();
        final boolean web = "https".equalsIgnoreCase(scheme) || "http".equalsIgnoreCase(scheme);
        // a zone identifier names an interface of this machine; a final dot is a valid name that no certificate and no server name carries
        if (!web || host == null || address.getRawUserInfo() != null || host.indexOf('%') >= 0 || host.endsWith(".")) {
            throw new RequestRefusedException("the address must be http or https, with a host and without credentials");
        }
        if (NUMERIC.matcher(host).matches() && LEADING_ZERO.matcher(host).find()) {
            throw new RequestRefusedException("a number of the address starts with a zero");
        }
        return host.toLowerCase(Locale.ROOT);
    }

    private static List<InetAddress> resolve(final String host, final Resolver resolver) throws UnknownHostException {

        final InetAddress[] found;
        try {
            found = resolver.resolve(host);
        }
        catch (final UnknownHostException e) {
            throw unknown(); // the resolver's own exception names the host
        }
        if (found == null || found.length == 0) {
            throw unknown();
        }
        return List.of(found);
    }

    private static UnknownHostException unknown() {

        return new UnknownHostException("the host has no address");
    }

    /**
     * The addresses found, all of them accepted; the first is the one that is called.
     *
     * @return the addresses, at least one
     */
    public List<InetAddress> addresses() {

        return addresses;
    }

    /**
     * A client for this host only: HTTP/1.1, no redirection (each one would need its own check), the certificate of the host's name asked and verified against
     * the authorities of the JDK. Its TLS context is its own: a context shared between hosts resumes the session of one for another at the same address, and
     * the name is then not verified.
     *
     * <p>Each client has its own threads, so one per call adds up: make one for all the calls to this host, then close it. {@code HttpClient} can be closed since
     * Java 21 only (try-with-resources, or {@code close()}); on Java 17 its threads end when it is garbage collected.
     *
     * @param connectTimeout the longest connection
     * @return the client
     */
    public HttpClient client(final Duration connectTimeout) {

        return client(connectTimeout, null);
    }

    /** The same with the authorities of a key store (tests), or those of the JDK when null. */
    HttpClient client(final Duration connectTimeout, final KeyStore authorities) {

        final boolean literal = NUMERIC.matcher(host).matches();
        final HttpClient.Builder client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).followRedirects(HttpClient.Redirect.NEVER)
                .connectTimeout(connectTimeout).sslContext(context(authorities, literal ? null : host));
        if (!literal) {
            final SSLParameters named = new SSLParameters();
            named.setServerNames(List.of(new SNIHostName(host)));
            client.sslParameters(named);
        }
        return client.build();
    }

    /** A new TLS context; with a name, a certificate that is not the name's is refused. */
    private static SSLContext context(final KeyStore authorities, final String name) {

        try {
            final TrustManagerFactory factory = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(authorities);
            final X509ExtendedTrustManager jdk = (X509ExtendedTrustManager) factory.getTrustManagers()[0];
            final SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, new TrustManager[] {name == null ? jdk : new NamedTrust(jdk, name)}, null);
            return context;
        }
        catch (final GeneralSecurityException e) {
            throw new IllegalStateException("no TLS in this JDK", e);
        }
    }

    /**
     * Starts a request to the checked address, under the name of the host. For the {@link #client} of the same object.
     *
     * @param address an address on this host
     * @return the builder of the request
     * @throws RequestRefusedException another host, or the JVM was not started with {@link #HOST_PROPERTY}
     */
    public HttpRequest.Builder request(final URI address) throws RequestRefusedException {

        if (!hostOf(address).equals(host)) {
            throw new RequestRefusedException("the address is on another host than the one checked");
        }
        final String port = address.getPort() < 0 ? "" : ":" + address.getPort();
        final String query = address.getRawQuery() == null ? "" : "?" + address.getRawQuery();
        final String target = address.getScheme() + "://" + literal(addresses.get(0)) + port + address.getRawPath() + query;
        return named(BoundedExchange.request("the checked address", target), host + port);
    }

    /** Sets the {@code Host} header: a host read from a URI is always a valid value, so a refusal is the JDK's restriction. */
    static HttpRequest.Builder named(final HttpRequest.Builder request, final String name) throws RequestRefusedException {

        try {
            return BoundedExchange.header(request, "Host", name);
        }
        catch (final RequestRefusedException e) {
            throw withoutProperty();
        }
    }

    private static RequestRefusedException withoutProperty() {

        return new RequestRefusedException("a checked host needs a JVM started with -D" + HOST_PROPERTY + "=host");
    }

    private static String literal(final InetAddress address) {

        return address instanceof Inet6Address ? "[" + address.getHostAddress() + "]" : address.getHostAddress();
    }
}
