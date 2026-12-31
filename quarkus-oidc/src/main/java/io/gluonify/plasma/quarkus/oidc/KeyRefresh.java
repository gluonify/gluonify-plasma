package io.gluonify.plasma.quarkus.oidc;

import io.quarkus.arc.Arc;
import io.quarkus.arc.properties.IfBuildProperty;
import io.quarkus.oidc.Tenant;
import io.quarkus.oidc.TenantIdentityProvider;
import io.quarkus.runtime.ShutdownEvent;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import java.time.Duration;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.eclipse.microprofile.config.Config;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;

/**
 * Reads the signing keys of the service's OIDC tenants again every five minutes ({@value OidcTenants#REFRESH_INTERVAL}), from the start of the application to its
 * end, so that a key withdrawn by the provider is refused although every token names a known key. Absent from a build without OIDC ({@code quarkus.oidc.enabled=false}).
 *
 * @author David CABILLIC
 */
@ApplicationScoped
@IfBuildProperty(name = "quarkus.oidc.enabled", stringValue = "true", enableIfMissing = true)
public class KeyRefresh {

    /** The periodic read of a tenant that is not ready reads two documents; each is bounded by itself, this only keeps a surprise from stopping the others. */
    private static final int DOCUMENTS = 3;

    private static final Logger LOG = Logger.getLogger(KeyRefresh.class);

    /** Quarkus makes a tenant's provider only for an injection point that names it: these two are the named tenants of the platform's own services. */
    @Inject
    @Tenant("on-behalf-of")
    TenantIdentityProvider onBehalfOf;

    @Inject
    @Tenant("portal")
    TenantIdentityProvider portal;

    @Inject
    TenantIdentityProvider defaultTenant;

    @Inject
    KeyReads reads;

    @Inject
    ReadGate gate;

    @Inject
    Config config;

    @ConfigProperty(name = OidcTenants.REFRESH_INTERVAL, defaultValue = "5M")
    Duration interval;

    @ConfigProperty(name = KeySetFilter.READ_TIMEOUT, defaultValue = KeySetFilter.READ_TIMEOUT_DEFAULT)
    Duration timeout;

    private KeyRefresher refresher;

    void onStart(@Observes final StartupEvent event) {

        gate.start();
        final Duration time = KeyRefresher.capped(interval);
        if (!time.equals(interval)) {
            LOG.warnf("%s (%s) is too long for keys trusted %d minutes: %s applies", OidcTenants.REFRESH_INTERVAL, interval, KeyReads.LONGEST.toMinutes(), time);
        }
        OidcTenants.withoutIssuer(config).forEach((name, problem) -> LOG.warnf("OIDC tenant %s: %s", name, problem));
        final Map<String, TenantIdentityProvider> refreshed = new TreeMap<>();
        final Map<String, String> active = OidcTenants.of(config.getPropertyNames());
        active.values().removeIf(prefix -> !OidcTenants.active(config, prefix));
        active.forEach((name, prefix) -> {
            final Optional<TenantIdentityProvider> provider = provider(name);
            provider.ifPresent(p -> refreshed.put(name, p));
            OidcTenants.problem(config, prefix, provider.isPresent(), time).ifPresent(problem -> LOG.warnf("OIDC tenant %s: %s", name, problem));
        });
        reads.started(refreshed.keySet(), refreshed.size() == active.size());
        if (!refreshed.isEmpty()) {
            refresher = new KeyRefresher(refreshed, reads, gate, time, timeout.multipliedBy(DOCUMENTS));
            refresher.start();
        }
    }

    void onStop(@Observes final ShutdownEvent event) {

        if (refresher != null) {
            refresher.close();
        }
    }

    /** The provider of a tenant, a bean named after it when something injects it: the two above, or a class of the application. */
    private Optional<TenantIdentityProvider> provider(final String name) {

        return OidcTenants.DEFAULT.equals(name) ? Optional.of(defaultTenant)
            : Optional.ofNullable(Arc.container().<TenantIdentityProvider>instance(name).get());
    }
}
