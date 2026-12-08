package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.services.web.WebSiteRuntimeManager.Launch;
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
 * {@link WebSiteRuntimeManager} starts on the first request: a web app's custom container
 * ({@code DOCKER|<image>}), or its code stack running the package last deployed through its Kudu host
 * ({@code {site}.scm.azurewebsites.net}), which {@link WebSiteKuduService} serves. A Function App's functions are
 * invoked through the Functions data plane, as before.
 *
 * <p>The site's ARM API stays in {@link WebArmService}, on ARM's provider lane; this handler serves hosts only.
 */
@ApplicationScoped
public class WebSiteHostHandler implements AzureServiceHandler {

    private static final Logger LOG = Logger.getLogger(WebSiteHostHandler.class);

    /** The label a site's Kudu host adds after its name: {@code {site}.scm.azurewebsites.net}. */
    private static final String SCM_LABEL = ".scm";

    /** The App Service host suffix of every cloud the catalog settles one for. */
    private static final List<String> HOST_SUFFIXES = CloudCatalog.all().stream()
        .flatMap(cloud -> cloud.suffix(CloudSuffix.WEB).stream())
        .distinct()
        .toList();

    private final EmulatorConfig config;
    private final WebArmService sites;
    private final WebSiteRuntimeManager runtime;
    private final WebSiteProxy proxy;
    private final WebSiteKuduService kudu;

    @Inject
    public WebSiteHostHandler(EmulatorConfig config, WebArmService sites, WebSiteRuntimeManager runtime,
                              WebSiteProxy proxy, WebSiteKuduService kudu) {
        this.config = config;
        this.sites = sites;
        this.runtime = runtime;
        this.proxy = proxy;
        this.kudu = kudu;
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
     * A site's Kudu host ({@code {site}.scm.azurewebsites.net}) is served by {@link WebSiteKuduService}. A host that
     * names no site, or names one through any other sub-domain, answers App Service's 404 page.
     */
    @Override
    public Response handle(AzureRequest request) {
        String siteName = request.accountName();
        if (siteName != null && siteName.toLowerCase(Locale.ROOT).endsWith(SCM_LABEL)) {
            String target = siteName.substring(0, siteName.length() - SCM_LABEL.length());
            return validSiteName(target)
                ? locate(request.host(), target)
                    .map(found -> kudu.handle(request, found.site(), webSuffix(found.cloud())))
                    .orElseGet(WebSiteHostHandler::siteNotFound)
                : siteNotFound();
        }
        return serve(request, true);
    }

    private static boolean validSiteName(String siteName) {
        return siteName != null && !siteName.isBlank() && !siteName.contains(".");
    }

    private Response serve(AzureRequest request, boolean retry) {
        String siteName = request.accountName();
        if (!validSiteName(siteName)) {
            return siteNotFound();
        }
        Optional<Located> found = locate(request.host(), siteName);
        if (found.isEmpty()) {
            return siteNotFound();
        }
        HostedSite site = found.get().site();
        if (site.httpsOnly() && !request.secure() && config.tls().enabled()) {
            return redirectToHttps(request);
        }
        Plan plan = plan(found.get());
        if (plan.refusal() != null) {
            // A site that was stopped, or no longer names an image, stops the container it ran before.
            runtime.stop(site.id());
            return plan.refusal();
        }
        Optional<EndpointInfo> endpoint;
        try {
            endpoint = runtime.endpoint(site.id(), () -> locate(request.host(), siteName)
                .filter(current -> current.site().id().id().equalsIgnoreCase(site.id().id()))
                .map(this::plan)
                .map(Plan::launch));
        } catch (RuntimeException e) {
            LOG.errorv(e, "App Service site {0} failed to start", site.name());
            return errorPage(503, "503 Service Unavailable", "The site's container failed to start: "
                + e.getMessage());
        }
        if (endpoint.isEmpty()) {
            // The site was deleted, stopped or changed while this request waited for it: answer as the site is now.
            return retry ? serve(request, false) : errorPage(503, "503 Service Unavailable",
                "The site changed while its container was starting.");
        }
        return proxy.proxy(request, endpoint.get());
    }

    /**
     * The container the site runs, or the page its host answers instead: 403 for a stopped site, App Service's
     * placeholder page for a code site nothing was deployed to, 503 for a Function App, a site that names no image
     * and no code stack floci-az runs, an invalid {@code WEBSITES_PORT}, or mocked mode.
     */
    private Plan plan(Located located) {
        HostedSite site = located.site();
        if (!site.running()) {
            return Plan.refused(errorPage(403, "Error 403 - This web app is stopped.",
                "The web app you have attempted to reach is currently stopped."));
        }
        if (site.functionApp() && !WebSiteContainer.isContainerSite(site.linuxFxVersion())) {
            return Plan.refused(errorPage(503, "503 Service Unavailable", "This site is a Function App: floci-az "
                + "invokes its functions through the Functions data plane, not on its hostname."));
        }
        String hostName = site.name().toLowerCase(Locale.ROOT) + "." + webSuffix(located.cloud());
        WebSiteContainer container;
        try {
            container = WebSiteContainer.of(site, hostName);
        } catch (WebSiteContainer.NoContentException e) {
            return Plan.refused(hostingStartPage(hostName));
        } catch (IllegalArgumentException e) {
            return Plan.refused(errorPage(503, "503 Service Unavailable", e.getMessage()));
        }
        if (config.services().appService().mocked()) {
            return Plan.refused(errorPage(503, "503 Service Unavailable", "App Service is in mocked mode; set "
                + "floci-az.services.app-service.mocked=false to run the site's container."));
        }
        return new Plan(null, new Launch(site, container));
    }

    /**
     * The site that owns {@code siteName} on {@code host}: in the cloud a production host belongs to
     * ({@code azurewebsites.us} is the US Government cloud's) or, on an emulator hostname, which names no cloud, in the
     * first cloud with a site of that name, the public cloud first.
     */
    private Optional<Located> locate(String host, String siteName) {
        for (CloudProfile cloud : cloudsOf(host)) {
            Optional<HostedSite> site = sites.hostedSite(cloud, siteName);
            if (site.isPresent()) {
                return Optional.of(new Located(cloud, site.get()));
            }
        }
        return Optional.empty();
    }

    private static String webSuffix(CloudProfile cloud) {
        return cloud.suffix(CloudSuffix.WEB).orElseGet(HOST_SUFFIXES::getFirst);
    }

    private static List<CloudProfile> cloudsOf(String host) {
        String lower = host == null ? "" : host.toLowerCase(Locale.ROOT);
        return CloudCatalog.all().stream()
            .filter(cloud -> cloud.suffix(CloudSuffix.WEB).filter(suffix -> lower.endsWith("." + suffix)).isPresent())
            .findFirst()
            .map(List::of)
            .orElseGet(CloudCatalog::all);
    }

    /** A site with {@code httpsOnly} answers a plain HTTP request with a 301 to the same URL over HTTPS, as in Azure. */
    private static Response redirectToHttps(AzureRequest request) {
        String authority = request.authority() == null ? request.host() : request.authority();
        String path = request.rawPath() == null ? "" : request.rawPath();
        String query = request.rawQuery() == null || request.rawQuery().isEmpty() ? "" : "?" + request.rawQuery();
        return Response.status(301).header("Location", "https://" + authority + "/" + path + query).build();
    }

    /** The page a code site answers until a package is deployed to it, as App Service serves its hostingstart page. */
    private static Response hostingStartPage(String hostName) {
        String html = "<!DOCTYPE html><html><head><title>Microsoft Azure App Service - Welcome</title></head><body>"
            + "<h1>Your web app is running and waiting for your content</h1><p>Deploy your code to "
            + escape(hostName) + " through its Kudu host, " + escape(hostName.replaceFirst("\\.", ".scm."))
            + ", with zip deploy.</p></body></html>";
        return Response.ok(html).type("text/html; charset=utf-8").build();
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

    /** A site found on a host, and the cloud it was found in. */
    private record Located(CloudProfile cloud, HostedSite site) {
    }

    /** What a request to a site does: answer {@code refusal}, or reach the container {@code launch} describes. */
    private record Plan(Response refusal, Launch launch) {

        static Plan refused(Response refusal) {
            return new Plan(refusal, null);
        }
    }
}
