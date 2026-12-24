package io.gluonify.plasma.quarkus.oidc;

import io.smallrye.config.ConfigSourceContext;
import io.smallrye.config.ConfigSourceFactory;
import io.smallrye.config.common.MapBackedConfigSource;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import org.eclipse.microprofile.config.spi.ConfigSource;

/**
 * One clock for the reads of the keys. Quarkus counts {@code quarkus.oidc[.<tenant>].token.forced-jwk-refresh-interval} from the start of a read, {@link ReadGate}
 * from its end: a request between the two used up the interval of Quarkus without a read. So the value of the service or of its operator, else {@value #INTERVAL}
 * instead of Quarkus' ten minutes, goes to the gate, and Quarkus receives {@value #NONE}, above every other source. At ten minutes one forged token naming an
 * unknown key just before a rotation would have the new tokens refused for as long.
 *
 * <p>And, below every other source, the level ERROR for Quarkus' category of refused tokens, as every service of the platform sets it: at WARN it prints each
 * refused token, so two lines for each periodic read, whose token is always refused.
 *
 * @author David CABILLIC
 */
public final class ForcedIntervalConfigSourceFactory implements ConfigSourceFactory {

    /** The default. */
    static final String INTERVAL = "10S";

    /**
     * What Quarkus receives, so that the gate alone decides. Quarkus compares the wall clock with its last read plus this value: with a small one, a clock set
     * back by an hour would stop the reads for an hour, without a word. More than a century below zero, no step matters.
     */
    static final String NONE = "-PT1000000H";

    /** Level of the category where Quarkus prints the tokens it refuses. */
    static final String REFUSED_TOKENS_LEVEL = "quarkus.log.category.\"io.quarkus.oidc.runtime.OidcProvider\".level";

    private static final int LOWEST = 100;

    private static final int HIGHEST = 1000;

    @Override
    public Iterable<ConfigSource> getConfigSources(final ConfigSourceContext context) {

        final Map<String, String> intervals = intervals(context::iterateNames, name -> context.getValue(name).getRawValue());
        return List.of(new Source("gluonify-oidc-intervals", intervals, HIGHEST), new Source("gluonify-oidc-log", Map.of(REFUSED_TOKENS_LEVEL, "ERROR"), LOWEST));
    }

    /**
     * The intervals of a configuration's tenants.
     *
     * @param names    The configuration's property names
     * @param settings Reads a property as it is written, null when absent: an expression is resolved when the value is used, so at the start and not at the build
     * @return For each tenant what the gate reads and what Quarkus reads
     */
    static Map<String, String> intervals(final Iterable<String> names, final UnaryOperator<String> settings) {

        final Map<String, String> out = new TreeMap<>();
        for (final String prefix : OidcTenants.of(names).values()) {
            final String forced = settings.apply(prefix + OidcTenants.FORCED_INTERVAL);
            out.put(ReadGate.INTERVAL_OF + prefix, forced == null || NONE.equals(forced) ? recorded(prefix, settings) : forced);
            out.put(prefix + OidcTenants.FORCED_INTERVAL, NONE);
        }
        return out;
    }

    /**
     * A build records what this source gives it as the application's own values, and a native executable has nothing else: NONE is then nobody's setting, and the
     * service's own is in the gate's property.
     */
    private static String recorded(final String prefix, final UnaryOperator<String> settings) {

        final String interval = settings.apply(ReadGate.INTERVAL_OF + prefix);
        return interval == null ? INTERVAL : interval;
    }

    /** Properties of the module. */
    private static final class Source extends MapBackedConfigSource {

        private static final long serialVersionUID = 1L;

        private Source(final String name, final Map<String, String> properties, final int ordinal) {

            super(name, properties, ordinal);
        }
    }
}
