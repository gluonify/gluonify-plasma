package io.gluonify.plasma.gdown;

import io.gluonify.plasma.GdownBolt;
import io.gluonify.plasma.services.Endpoint;
import io.gluonify.plasma.services.GluonifyServices;
import io.gluonify.plasma.services.GluonifyTls;
import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.function.Supplier;
import java.util.function.UnaryOperator;
import org.neo4j.driver.AuthToken;
import org.neo4j.driver.AuthTokenManager;
import org.neo4j.driver.AuthTokenManagers;
import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Config;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;

/**
 * A Neo4j driver connected to the platform's gDown without configuration: the Bolt address the platform injects ({@code GLUONIFY_GDOWN_BOLT_URL}, else port 7687 of the
 * service address), the application's credential, and the platform's internal root ({@code GLUONIFY_CA_FILE}) added to the certificates the driver trusts. Outside the
 * platform the resolution of {@code gluonify-plasma-services} applies: an override ({@code GLUONIFY_SERVICE_GDOWN_URL}, {@code GLUONIFY_GDOWN_TOKEN}) or the developer's
 * zone after {@code gluonify login}.
 *
 * <p>The credential: on the platform, an application with a dedicated database ({@code gdownDatabase}) presents its confined account ({@code GLUONIFY_GDOWN_USER} and
 * {@code GLUONIFY_GDOWN_PASSWORD}, Bolt {@code basic}), whose home database is that database, so a session that names no database lands in it; {@link #database()}
 * names it for an application that prefers to say so. Otherwise the application's token, re-read before it expires, as a bearer token, or none without a token. The
 * password is never part of a message or of a {@code toString}.
 *
 * <p>TLS is mandatory towards the platform: a plain {@code bolt://} or {@code neo4j://} address is accepted only towards a loopback, private or link-local host (a
 * gDown of the developer's machine), refused otherwise. A {@code +s} or {@code +ssc} scheme means encryption with the platform's root when it is present, else the
 * system's authorities; a certificate is never trusted blindly.
 *
 * @author David CABILLIC
 */
public final class GdownDriver {

    /** The service name in {@code uses} and in the resolution. */
    public static final String SERVICE = "gdown";

    /** How long a token handed to the driver is used before it is read again. */
    static final Duration TOKEN_LIFETIME = Duration.ofMinutes(5);

    /** The application's dedicated database, set by the platform with {@code gdownDatabase}. */
    static final String DATABASE_ENV = "GLUONIFY_GDOWN_DATABASE";

    /** The confined account of the dedicated database (the database's name). */
    static final String ACCOUNT_USER_ENV = "GLUONIFY_GDOWN_USER";

    /** The confined account's secret (a generated secret of the platform). */
    static final String ACCOUNT_SECRET_ENV = "GLUONIFY_GDOWN_PASSWORD";

    private static final Set<String> PLAIN_SCHEMES = Set.of("bolt", "neo4j");

    private static final Set<String> ENCRYPTED_SCHEMES = Set.of("bolt+s", "bolt+ssc", "neo4j+s", "neo4j+ssc");

    private GdownDriver() {
    }

    /**
     * The driver of the process: platform, override or developer workstation. It connects lazily, as every Neo4j driver.
     *
     * @return The driver; the caller closes it
     * @throws io.gluonify.plasma.services.GluonifyServicesException When no gDown can be resolved
     * @throws IllegalArgumentException When the Bolt address is plain towards a public host, or has an unknown scheme
     */
    public static Driver create() {

        return create(GluonifyServices.defaults(), System::getenv);
    }

    /**
     * A driver for a given resolution and environment (tests, embedded uses).
     *
     * @param services    The service resolution
     * @param environment Reads a variable
     * @return The driver; the caller closes it
     * @throws io.gluonify.plasma.services.GluonifyServicesException When no gDown can be resolved
     * @throws IllegalArgumentException When the Bolt address is plain towards a public host, or has an unknown scheme
     */
    public static Driver create(final GluonifyServices services, final UnaryOperator<String> environment) {

        final Settings s = settings(services, environment);
        final Config config = config(s.encrypted(), s.caFile());
        if (s.account() != null) {
            return GraphDatabase.driver(s.uri(), s.account().token(), config);
        }
        final String first = s.tokens().get();
        if (first == null || first.isBlank()) {
            return GraphDatabase.driver(s.uri(), AuthTokens.none(), config);
        }
        return GraphDatabase.driver(s.uri(), auth(s.tokens()), config);
    }

    /**
     * The application's dedicated database ({@code GLUONIFY_GDOWN_DATABASE}), for {@code SessionConfig.forDatabase}: a session that names no database already lands
     * in it on the platform (the home database of the confined account).
     *
     * @return The database, empty without a dedicated database
     */
    public static Optional<String> database() {

        return database(System::getenv);
    }

    /**
     * The application's dedicated database in a given environment.
     *
     * @param environment Reads a variable
     * @return The database, stripped; empty when the variable is absent or blank
     */
    public static Optional<String> database(final UnaryOperator<String> environment) {

        final String db = environment.apply(DATABASE_ENV);
        return db == null || db.isBlank() ? Optional.empty() : Optional.of(db.strip());
    }

    /**
     * What a driver is built from: the Bolt address without its security suffix, whether the connection is encrypted, the root to trust, the token source and the
     * confined account.
     *
     * @param uri       The address, scheme {@code bolt} or {@code neo4j}
     * @param encrypted True for TLS
     * @param caFile    The platform's root, or empty
     * @param tokens    The token source (the resolution's), {@code null} or blank for none
     * @param account   The confined account presented instead of the token, {@code null} for none
     */
    record Settings(URI uri, boolean encrypted, Optional<Path> caFile, Supplier<String> tokens, Account account) {
    }

    /**
     * The confined account of an application's dedicated database, presented as Bolt {@code basic}.
     *
     * @param user     The account
     * @param password Its secret, never shown
     */
    record Account(String user, String password) {

        /**
         * The Bolt credential.
         *
         * @return The {@code basic} token of the account
         */
        AuthToken token() {

            return AuthTokens.basic(user, password);
        }

        @Override
        public String toString() {

            return "Account[user=" + user + ", password=(hidden)]";
        }
    }

    /**
     * The settings of the process environment.
     *
     * @param services    The service resolution
     * @param environment Reads a variable
     * @return The settings
     */
    static Settings settings(final GluonifyServices services, final UnaryOperator<String> environment) {

        final Endpoint endpoint = services.resolve(SERVICE);
        final String bolt = environment.apply(GdownBolt.URL_ENV);
        final URI given = bolt == null || bolt.isBlank() ? boltOf(endpoint.url()) : URI.create(bolt.strip());
        final String scheme = given.getScheme() == null ? "" : given.getScheme().toLowerCase(Locale.ROOT);
        final boolean encrypted;
        if (ENCRYPTED_SCHEMES.contains(scheme)) {
            encrypted = true;
        } else if (PLAIN_SCHEMES.contains(scheme)) {
            if (!local(given.getHost())) {
                throw new IllegalArgumentException("A plain " + scheme + ":// address towards " + given.getHost() + " is refused: gDown Bolt is TLS only outside the local machine (use "
                        + scheme + "+s://)");
            }
            encrypted = false;
        } else {
            throw new IllegalArgumentException("The Bolt address " + given + " has no known scheme (bolt, bolt+s, neo4j, neo4j+s)");
        }
        final URI uri = URI.create(scheme.substring(0, scheme.indexOf('+') < 0 ? scheme.length() : scheme.indexOf('+')) + given.toString().substring(scheme.length()));
        final Optional<Path> ca = endpoint.caFile() != null ? Optional.of(endpoint.caFile()) : GluonifyTls.caFile(environment);
        return new Settings(uri, encrypted, ca, endpoint.tokens(), account(endpoint, environment).orElse(null));
    }

    /**
     * The confined account the platform gives an application with a dedicated database: only on the platform, and only when both the account and its secret are set
     * (a blank secret is never sent). An override or the developer's zone keeps its bearer token.
     *
     * @param endpoint    The resolution of the service
     * @param environment Reads a variable
     * @return The account, empty otherwise
     */
    static Optional<Account> account(final Endpoint endpoint, final UnaryOperator<String> environment) {

        if (endpoint.source() != Endpoint.Source.PLATFORM) {
            return Optional.empty();
        }
        final String user = environment.apply(ACCOUNT_USER_ENV);
        final String secret = environment.apply(ACCOUNT_SECRET_ENV);
        if (user == null || user.isBlank() || secret == null || secret.isBlank()) {
            return Optional.empty();
        }
        return Optional.of(new Account(user.strip(), secret));
    }

    /** The Bolt address of a service address: its host, the Bolt port, encrypted. */
    private static URI boltOf(final URI service) {

        return URI.create("bolt+s://" + service.getHost() + ":" + GdownBolt.PORT);
    }

    /**
     * Whether a host is the local machine, or on a private or link-local network: a plain connection may go there.
     *
     * @param host The host, {@code null} for none
     * @return True when the host resolves to such an address
     */
    static boolean local(final String host) {

        if (host == null || host.isBlank()) {
            return false;
        }
        try {
            final InetAddress a = InetAddress.getByName(host);
            return a.isLoopbackAddress() || a.isSiteLocalAddress() || a.isLinkLocalAddress();
        } catch (final UnknownHostException e) {
            return false;
        }
    }

    /**
     * The driver configuration: encrypted with the platform's root (the system's authorities otherwise), or plain.
     *
     * @param encrypted True for TLS
     * @param caFile    The platform's root, or empty
     * @return The configuration
     */
    static Config config(final boolean encrypted, final Optional<Path> caFile) {

        final Config.ConfigBuilder b = Config.builder();
        if (!encrypted) {
            return b.withoutEncryption().build();
        }
        b.withEncryption();
        if (caFile.isPresent()) {
            b.withTrustStrategy(Config.TrustStrategy.trustCustomCertificateSignedBy(caFile.get().toFile()).withHostnameVerification());
        } else {
            b.withTrustStrategy(Config.TrustStrategy.trustSystemCertificates().withHostnameVerification());
        }
        return b.build();
    }

    /**
     * The token manager: the token of the resolution, as a bearer token, read again every {@link #TOKEN_LIFETIME} (the node agent renews the token file).
     *
     * @param tokens The token source
     * @return The manager
     */
    static AuthTokenManager auth(final Supplier<String> tokens) {

        return AuthTokenManagers.bearer(() -> {
            final String token = tokens.get();
            final String bearer = token == null ? "" : token.strip();
            return AuthTokens.bearer(bearer).expiringAt(System.currentTimeMillis() + TOKEN_LIFETIME.toMillis());
        });
    }
}
