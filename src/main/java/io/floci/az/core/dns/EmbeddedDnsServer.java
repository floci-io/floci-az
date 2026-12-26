package io.floci.az.core.dns;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.tls.TlsConfigSource;
import io.floci.core.dns.DnsServer;
import io.floci.core.dns.DnsUpstreams;
import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.docker.ContainerDetector;
import io.quarkus.runtime.Startup;
import io.vertx.core.Vertx;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.net.InetAddress;
import java.util.List;
import java.util.Optional;
import java.util.SequencedSet;

/**
 * Runs floci-core's embedded DNS server inside the floci-az container. It is injected into every
 * spawned Azure Functions container as their DNS resolver.
 *
 * Resolves *.{floci-az hostname} (and any configured extra-suffixes) to floci-az's own
 * Docker network IP so virtual-hosted Azure Storage URLs work from inside function
 * containers without requiring wildcard Docker aliases.
 *
 * All other queries are forwarded to the upstream resolvers read from /etc/resolv.conf
 * (Docker's embedded DNS at 127.0.0.11), falling back to the configured public resolvers
 * (floci-az.dns.container-fallback-servers) so public hostnames still resolve when the
 * resolv.conf resolver does not answer.
 *
 * Only starts when floci-az detects it is running inside Docker. No-op on the host.
 */
@ApplicationScoped
@Startup
public class EmbeddedDnsServer {

    private static final Logger LOG = Logger.getLogger(EmbeddedDnsServer.class);

    private DnsServer server;

    @Inject
    public EmbeddedDnsServer(EmulatorConfig config, ContainerDetector containerDetector, Vertx vertx) {
        if (!containerDetector.isRunningInContainer()) {
            return;
        }
        try {
            server = new DnsServer(vertx, ownNames(config, TlsConfigSource.publicHostsEnabled()),
                    upstreams(DnsUpstreams.resolvConfNameservers(), config.dns().containerFallbackServers(),
                            config.dns().containerFallbackEnabled()));
            server.listenForContainers(InetAddress.getLocalHost().getHostAddress());
        } catch (Exception e) {
            LOG.warnv("Failed to initialize embedded DNS server: {0}", e.getMessage());
        }
    }

    public Optional<String> getServerIp() {
        return server == null ? Optional.empty() : server.containerAddress();
    }

    /** The names answered with floci-az's address: the configured suffixes and, when enabled, Azure's own hosts. */
    static EmulatorNamesResolver ownNames(EmulatorConfig config, boolean publicHosts) {
        SequencedSet<String> suffixes = EmulatorNamesResolver.configuredSuffixes(config);
        if (publicHosts) {
            suffixes.addAll(TlsConfigSource.PUBLIC_HOSTS);
        }
        return new EmulatorNamesResolver(suffixes);
    }

    /**
     * With {@code fallbackEnabled} off (offline or locked-down networks) the public fallbacks are left out, so no
     * query leaves for an external resolver.
     */
    static List<String> upstreams(List<String> resolvConf, List<String> fallbacks, boolean fallbackEnabled) {
        return DnsUpstreams.compose(resolvConf, fallbackEnabled ? fallbacks : List.of());
    }
}
