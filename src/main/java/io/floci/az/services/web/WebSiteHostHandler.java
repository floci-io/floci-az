package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * App Service's front end: a request to a site's {@code defaultHostName} ({@code {site}.azurewebsites.net}, or
 * {@code {site}.azurewebsites.localhost} on an emulator hostname) is served by the site's container, which
 * {@link WebSiteRuntimeManager} starts on the first request. Only a site whose {@code linuxFxVersion} names an image
 * ({@code DOCKER|<image>}) runs; a code site's Function App is invoked through the Functions data plane, as before.
 *
 * <p>The site's ARM API stays in {@link WebArmService}, on ARM's provider lane; this handler serves hosts only.
 */
@ApplicationScoped
public class WebSiteHostHandler implements AzureServiceHandler {

    private static final Logger LOG = Logger.getLogger(WebSiteHostHandler.class);

    /** The App Service host suffix of every cloud the catalog settles one for. */
    private static final List<String> HOST_SUFFIXES = CloudCatalog.all().stream()
        .flatMap(cloud -> cloud.suffix(CloudSuffix.WEB).stream())
        .distinct()
        .toList();

    private final EmulatorConfig config;
    private final WebArmService sites;
    private final WebSiteRuntimeManager runtime;
    private final WebSiteProxy proxy;

    @Inject
    public WebSiteHostHandler(EmulatorConfig config, WebArmService sites, WebSiteRuntimeManager runtime,
                              WebSiteProxy proxy) {
        this.config = config;
        this.sites = sites;
        this.runtime = runtime;
        this.proxy = proxy;
    }

    @Override
    public String getServiceType() {
        return "appservice";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().appService().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        ServiceRoutes.Builder routes = ServiceRoutes.builder();
        HOST_SUFFIXES.forEach(suffix -> routes.host("." + suffix));
        return routes.build();
    }

    /**
     * A host that names no site, or names one through a sub-domain such as {@code {site}.scm.azurewebsites.net} (Kudu,
     * which floci-az does not serve), answers App Service's 404 page.
     */
    @Override
    public Response handle(AzureRequest request) {
        String siteName = request.accountName();
        if (siteName == null || siteName.isBlank() || siteName.contains(".")) {
            return siteNotFound();
        }
        CloudProfile cloud = cloudOf(request.host());
        Optional<HostedSite> found = sites.hostedSite(cloud, siteName);
        if (found.isEmpty()) {
            return siteNotFound();
        }
        HostedSite site = found.get();
        if (!site.running()) {
            return errorPage(403, "Error 403 - This web app is stopped.",
                "The web app you have attempted to reach is currently stopped.");
        }
        String hostName = siteName.toLowerCase(Locale.ROOT) + "." + cloud.suffix(CloudSuffix.WEB)
            .orElseGet(() -> HOST_SUFFIXES.getFirst());
        Optional<WebSiteContainer> container;
        try {
            container = WebSiteContainer.of(site, hostName);
        } catch (IllegalArgumentException e) {
            return errorPage(503, "503 Service Unavailable", e.getMessage());
        }
        if (container.isEmpty()) {
            return errorPage(503, "503 Service Unavailable", "floci-az runs only App Service sites whose "
                + "linuxFxVersion names a container image (DOCKER|<image>); this site's is '"
                + site.linuxFxVersion() + "'.");
        }
        if (config.services().appService().mocked()) {
            return errorPage(503, "503 Service Unavailable", "App Service is in mocked mode; set "
                + "floci-az.services.app-service.mocked=false to run the site's container.");
        }
        EndpointInfo endpoint;
        try {
            endpoint = runtime.endpoint(site, container.get());
        } catch (RuntimeException e) {
            LOG.errorv(e, "App Service site {0} failed to start", site.name());
            return errorPage(503, "503 Service Unavailable", "The site's container failed to start: "
                + e.getMessage());
        }
        return proxy.proxy(request, endpoint);
    }

    /**
     * The cloud a production host belongs to ({@code azurewebsites.us} is the US Government cloud's); the public
     * cloud for an emulator hostname, which names none.
     */
    private static CloudProfile cloudOf(String host) {
        String lower = host == null ? "" : host.toLowerCase(Locale.ROOT);
        return CloudCatalog.all().stream()
            .filter(cloud -> cloud.suffix(CloudSuffix.WEB).filter(suffix -> lower.endsWith("." + suffix)).isPresent())
            .findFirst()
            .orElseGet(() -> CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD));
    }

    private static Response siteNotFound() {
        return errorPage(404, "404 Web Site not found.",
            "The web site you have attempted to reach is not available in this Microsoft Azure App Service region.");
    }

    /** A plain HTML page, the shape App Service's front end answers its own errors in. */
    static Response errorPage(int status, String title, String message) {
        String html = "<!DOCTYPE html><html><head><title>" + escape(title) + "</title></head><body><h1>"
            + escape(title) + "</h1><p>" + escape(message) + "</p></body></html>";
        return Response.status(status).type("text/html; charset=utf-8").entity(html).build();
    }

    private static String escape(String text) {
        return text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
