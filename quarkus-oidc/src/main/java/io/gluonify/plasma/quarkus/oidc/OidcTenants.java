package io.gluonify.plasma.quarkus.oidc;

import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.eclipse.microprofile.config.Config;

/**
 * The OIDC tenants a configuration names, and the properties the module reads or supplies for each.
 *
 * @author David CABILLIC
 */
final class OidcTenants {

    /** Name Quarkus gives the tenant without a name. */
    static final String DEFAULT = "Default";

    /** Property suffix of a tenant's shortest time between two reads of its key set. */
    static final String FORCED_INTERVAL = ".token.forced-jwk-refresh-interval";

    /** Property of the time between two reads of a tenant's keys. */
    static final String REFRESH_INTERVAL = "gluonify.oidc.key-refresh-interval";

    /** Property suffix of a tenant's provider. */
    private static final String AUTH_SERVER = ".auth-server-url";

    /** Property suffix of the issuer a tenant's tokens must name, {@code any} for no check. */
    private static final String ISSUER = ".token.issuer";

    private static final String DEFAULT_PREFIX = "quarkus.oidc";

    /** Another name for the default tenant. Quarkus refuses to start when a named tenant is given one. */
    private static final String DEFAULT_NAME = DEFAULT_PREFIX + ".tenant-id";

    /** Property suffix of the key a tenant without a provider verifies its tokens with. */
    private static final String PUBLIC_KEY = ".public-key";

    /** {@code quarkus.oidc.<name>.auth-server-url}, or its public key, the name quoted or not. */
    private static final Pattern NAMED = Pattern.compile("(quarkus\\.oidc\\.(?:\"([^\"]++)\"|([A-Za-z0-9_-]++)))(\\.auth-server-url|\\.public-key)");

    private OidcTenants() {
    }

    /**
     * The tenants of a configuration: the default one, always (Quarkus may read its address from the environment alone), and the named ones.
     *
     * @param names The configuration's property names
     * @return The property prefix of each tenant ({@code quarkus.oidc.portal}) by its name
     */
    static Map<String, String> of(final Iterable<String> names) {

        return with(AUTH_SERVER, names);
    }

    /** The default tenant, and those named by a property with this suffix. */
    private static Map<String, String> with(final String suffix, final Iterable<String> names) {

        final Map<String, String> out = new TreeMap<>();
        out.put(DEFAULT, DEFAULT_PREFIX);
        for (final String name : names) {
            final Matcher m = NAMED.matcher(name);
            if (m.matches() && suffix.equals(m.group(4))) {
                out.put(m.group(m.group(2) == null ? 3 : 2), m.group(1));
            }
        }
        return out;
    }

    /**
     * The name by which this module knows a tenant.
     *
     * @param config The configuration
     * @param tenant The name Quarkus gives it
     * @return {@link #DEFAULT} for the default tenant whatever the configuration calls it, else the same
     */
    static String known(final Config config, final String tenant) {

        return config.getOptionalValue(DEFAULT_NAME, String.class).filter(tenant::equals).isPresent() ? DEFAULT : tenant;
    }

    /**
     * The property prefix of a tenant.
     *
     * @param config The configuration
     * @param tenant The tenant's name
     * @return Its prefix, the default tenant's when the configuration does not name it
     */
    static String prefix(final Config config, final String tenant) {

        return of(config.getPropertyNames()).getOrDefault(tenant, DEFAULT_PREFIX);
    }

    /**
     * Whether the service uses a tenant.
     *
     * @param config The configuration
     * @param prefix The tenant's property prefix
     * @return True when it has a provider and is not disabled
     */
    static boolean active(final Config config, final String prefix) {

        return config.getOptionalValue(prefix + AUTH_SERVER, String.class).isPresent() && enabled(config, prefix);
    }

    private static boolean enabled(final Config config, final String prefix) {

        return config.getOptionalValue(prefix + ".tenant-enabled", Boolean.class).orElse(true);
    }

    /**
     * Whether Quarkus takes the issuer of a tenant's tokens from the discovery document. A tenant made by code is not told apart from one that names its issuer:
     * nothing here knows its settings.
     *
     * @param config The configuration
     * @param tenant The tenant's name
     * @return True when the configuration gives the tenant's provider and not its issuer
     */
    static boolean announced(final Config config, final String tenant) {

        final String prefix = of(config.getPropertyNames()).get(tenant);
        return prefix != null && config.getOptionalValue(prefix + AUTH_SERVER, String.class).isPresent()
            && config.getOptionalValue(prefix + ISSUER, String.class).isEmpty();
    }

    /**
     * Whether Quarkus would verify a tenant's tokens with the keys of its provider and accept any issuer: it reads no discovery document, and the configuration does
     * not name the issuer. A tenant that only introspects its tokens verifies none.
     *
     * @param config The configuration
     * @param tenant The tenant's name
     * @return True when its key set must not be used
     */
    static boolean anyIssuer(final Config config, final String tenant) {

        if (!announced(config, tenant)) {
            return false;
        }
        final String prefix = prefix(config, tenant);
        return !config.getOptionalValue(prefix + ".discovery-enabled", Boolean.class).orElse(true)
            && config.getOptionalValue(prefix + ".jwks-path", String.class).isPresent()
            && !config.getOptionalValue(prefix + ".token.require-jwt-introspection-only", Boolean.class).orElse(false);
    }

    /**
     * The tenants for which no issuer can be checked, for the log.
     *
     * @param config The configuration
     * @return What follows and what to set, by the tenant's name
     */
    static Map<String, String> withoutIssuer(final Config config) {

        final Map<String, String> out = new TreeMap<>();
        of(config.getPropertyNames()).forEach((name, prefix) -> {
            if (enabled(config, prefix) && anyIssuer(config, name)) {
                out.put(name, "discovery-enabled=false and no issuer to check: its tokens are answered 503 until " + prefix + ISSUER + " is set");
            }
        });
        with(PUBLIC_KEY, config.getPropertyNames()).forEach((name, prefix) -> {
            if (enabled(config, prefix) && localKey(config, prefix)) {
                out.put(name, "public-key and no issuer to check: tokens of any issuer signed by that key are accepted until " + prefix + ISSUER + " is set");
            }
        });
        return out;
    }

    /** Whether a tenant verifies its tokens with a key of the configuration, whoever their issuer is. */
    private static boolean localKey(final Config config, final String prefix) {

        return config.getOptionalValue(prefix + PUBLIC_KEY, String.class).isPresent() && config.getOptionalValue(prefix + AUTH_SERVER, String.class).isEmpty()
            && config.getOptionalValue(prefix + ISSUER, String.class).isEmpty();
    }

    /**
     * What keeps a tenant's withdrawn keys accepted longer than announced, for the log.
     *
     * @param config   The configuration
     * @param prefix   The tenant's property prefix
     * @param injected Whether Quarkus made the tenant's provider
     * @param interval Time between two reads of its keys
     * @return The problem, empty when there is none
     */
    static Optional<String> problem(final Config config, final String prefix, final boolean injected, final Duration interval) {

        if (!injected) {
            return Optional.of("its keys are not read again periodically: inject its TenantIdentityProvider (@Tenant) somewhere in the application");
        }
        if (!config.getOptionalValue(prefix + ".jwks.resolve-early", Boolean.class).orElse(true)) {
            return Optional.of("with jwks.resolve-early=false the periodic read does not drop a withdrawn key");
        }
        if (config.getOptionalValue(prefix + ".proxy.proxy-configuration-name", String.class).isPresent()) {
            return Optional.of("the module reads its keys without the proxy of quarkus.oidc");
        }
        return config.getOptionalValue(ReadGate.INTERVAL_OF + prefix, Duration.class).flatMap(forced -> tooLong(forced, interval));
    }

    private static Optional<String> tooLong(final Duration forced, final Duration interval) {

        final Duration applied = ReadGate.capped(forced);
        final boolean capped = !applied.equals(forced);
        final String property = "its token.forced-jwk-refresh-interval (" + forced + (capped ? ", too long: " + applied + " applies)" : ")");
        if (applied.compareTo(interval) >= 0) {
            return Optional.of(property + " is not below " + REFRESH_INTERVAL + " (" + interval + "): reads are skipped");
        }
        return capped ? Optional.of(property + " would leave no time to read the keys before they are too old to be trusted") : Optional.empty();
    }
}
