package io.gluonify.plasma.quarkus.oidc;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.common.MapBackedConfigSource;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * The shared default of {@code quarkus.oidc[.<tenant>].token.forced-jwk-refresh-interval}, {@value #INTERVAL} instead of Quarkus' ten minutes, for every tenant.
 * Every read of a key set, the periodic one included, is refused by Quarkus until that interval has passed since the previous one: at ten minutes the periodic
 * read would be skipped or would delay a new key, and one forged token naming an unknown key just before a rotation would have the new tokens refused for ten
 * minutes. And the level ERROR for Quarkus' category of refused tokens, as every service of the platform sets it: at WARN it prints each refused token, so two
 * lines for each periodic read, whose token is always refused. Low ordinal: any value of the service or of its operator wins.
 *
 * @author David CABILLIC
 */
public final class ForcedIntervalConfigSourceFactory implements ConfigSourceFactory {

    /** The default. */
    static final String INTERVAL = "10S";

    /** Level of the category where Quarkus prints the tokens it refuses. */
    static final String REFUSED_TOKENS_LEVEL = "quarkus.log.category.\"io.quarkus.oidc.runtime.OidcProvider\".level";

    private static final int ORDINAL = 100;

    @Override
    public Iterable<ConfigSource> getConfigSources(final ConfigSourceContext context) {

        return List.of(new MapBackedConfigSource("gluonify-oidc-keys", properties(context::iterateNames), ORDINAL) {

            private static final long serialVersionUID = 1L;
        });
    }

    /**
     * The defaults of a configuration's tenants.
     *
     * @param names The configuration's property names
     * @return One property per tenant, and the level of the category that logs the refused tokens
     */
    static Map<String, String> properties(final Iterable<String> names) {

        final Map<String, String> out = new TreeMap<>(Map.of(REFUSED_TOKENS_LEVEL, "ERROR"));
        OidcTenants.of(names).values().forEach(prefix -> out.put(prefix + OidcTenants.FORCED_INTERVAL, INTERVAL));
        return out;
    }
}
