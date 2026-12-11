package io.floci.az.services.web;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.MediaTypes;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;

/**
 * A site's Kudu (SCM) host, {@code {site}.scm.azurewebsites.net}: the deployment API that azurerm's
 * {@code zip_deploy_file} and {@code az webapp deploy} use to publish a code site's package. It serves
 * {@code POST /api/zipdeploy}, {@code POST /api/publish?type=zip} (OneDeploy), and the deployment records they leave,
 * {@code GET /api/deployments}, {@code /api/deployments/latest}, {@code /api/deployments/{id}} and its
 * {@code /log}, in Kudu's own JSON shape.
 *
 * <p>A request authenticates as Kudu's does: Basic auth with the site's publishing credentials ({@code $site} and
 * the password {@code config/publishingcredentials/list} returns), unless the site's {@code scm} basic publishing
 * credentials policy disallows it, or any bearer token, which floci-az accepts everywhere.
 *
 * <p>A deployment is complete when its request is: the package is checked and stored before the response, so an
 * asynchronous deploy answers 202 with a record that already reads {@code status} 4 (Success) or 3 (Failed). The site
 * runs the new package from its next request, which restarts its container. A site whose
 * {@code WEBSITE_RUN_FROM_PACKAGE} names a URL runs that URL's package, so a deployment to it answers 409, as in Kudu.
 */
@ApplicationScoped
public class WebSiteKuduService {

    private static final Logger LOG = Logger.getLogger(WebSiteKuduService.class);

    /** Kudu's {@code DeployStatus}: what each record's {@code status} holds. */
    static final int STATUS_FAILED = 3;
    static final int STATUS_SUCCESS = WebArmService.DEPLOY_SUCCESS;

    /** Kudu's timestamps, with the seven fractional digits .NET writes, so they also sort as text. */
    private static final DateTimeFormatter TIMESTAMP =
        DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss.SSSSSSS'Z'").withZone(ZoneOffset.UTC);

    private final WebArmService sites;
    private final WebSitePackageStore packages;
    /** One deployment at a time per site, as in Kudu, which answers a second one 409. */
    private final Map<String, ReentrantLock> deploying = new ConcurrentHashMap<>();

    @Inject
    public WebSiteKuduService(WebArmService sites, WebSitePackageStore packages) {
        this.sites = sites;
        this.packages = packages;
    }

    /** Serves a request to {@code site}'s Kudu host; {@code webSuffix} is its cloud's App Service suffix. */
    public Response handle(AzureRequest request, HostedSite site, String webSuffix) {
        Optional<Response> refused = authenticate(request, site, webSuffix);
        if (refused.isPresent()) {
            return refused.get();
        }
        String path = path(request);
        String method = request.method();
        String baseUrl = baseUrl(request, site, webSuffix);
        boolean deployPath = "api/zipdeploy".equals(path) || "api/publish".equals(path);
        if ("POST".equals(method) && deployPath && site.functionApp()) {
            return kuduError(400, "floci-az deploys a Function App's package through the Functions data plane, not "
                + "its Kudu host.");
        }
        if ("POST".equals(method) && deployPath && WebSiteContainer.runFromPackageUrl(site.appSettings()) != null) {
            // KuduLite's answer, word for word: the site runs the URL's package, so a deployment would never run.
            return Response.status(409).type("text/plain; charset=utf-8")
                .entity("Run-From-Zip is set to a remote URL using WEBSITE_RUN_FROM_PACKAGE or WEBSITE_USE_ZIP app "
                    + "setting. Deployment is not supported in this configuration.")
                .build();
        }
        if ("POST".equals(method) && "api/zipdeploy".equals(path)) {
            return deploy(request, site, baseUrl, "ZipDeploy", flag(request, "isAsync"));
        }
        if ("POST".equals(method) && "api/publish".equals(path)) {
            String type = request.queryParams() == null ? null : request.queryParams().get("type");
            if (type != null && !"zip".equalsIgnoreCase(type)) {
                return kuduError(400, "floci-az deploys only zip packages through OneDeploy, not type '" + type
                    + "'.");
            }
            return deploy(request, site, baseUrl, "OneDeploy", flag(request, "async"));
        }
        if (!"GET".equals(method)) {
            return deployPath ? Response.status(405).build() : notFound(path);
        }
        return switch (path) {
            case "" -> json(200, Map.of("name", site.name(), "status", "Running"));
            case "api/deployments", "deployments" -> {
                List<Map<String, Object>> records = sites.deploymentRecords(site.id());
                String active = activeId(records);
                yield json(200, records.stream().map(record -> view(baseUrl, record, active)).toList());
            }
            default -> getDeployment(site, baseUrl, path);
        };
    }

    private Response getDeployment(HostedSite site, String baseUrl, String path) {
        String[] segments = path.split("/");
        if (segments.length < 3 || segments.length > 4 || !"api".equals(segments[0])
            || !"deployments".equals(segments[1]) || (segments.length == 4 && !"log".equals(segments[3]))) {
            return notFound(path);
        }
        List<Map<String, Object>> records = sites.deploymentRecords(site.id());
        Optional<Map<String, Object>> record = "latest".equalsIgnoreCase(segments[2])
            ? records.stream().findFirst()
            : records.stream().filter(candidate -> segments[2].equalsIgnoreCase(String.valueOf(candidate.get("id"))))
                .findFirst();
        if (record.isEmpty()) {
            return notFound(path);
        }
        if (segments.length == 4) {
            return json(200, logEntries(record.get()));
        }
        return json(200, view(baseUrl, record.get(), activeId(records)));
    }

    /**
     * Stores the request's zip as a new deployment of the site and records how it went. A body that is not a zip,
     * or names a path outside {@code wwwroot}, leaves a failed record and answers 400, as Kudu fails such a deploy.
     */
    private Response deploy(AzureRequest request, HostedSite site, String baseUrl, String deployer,
                            boolean async) {
        ReentrantLock lock = deploying.computeIfAbsent(site.id().id().toLowerCase(Locale.ROOT),
            ignored -> new ReentrantLock());
        if (!lock.tryLock()) {
            return kuduError(409, "There is a deployment currently in progress. Please try again when it completes.");
        }
        try {
            String id = UUID.randomUUID().toString().replace("-", "");
            Instant received = Instant.now();
            String message;
            int status;
            try {
                packages.save(site.id(), id, request.bodyStream());
                status = STATUS_SUCCESS;
                message = "Created via a push deployment";
            } catch (WebSitePackageStore.InvalidPackageException e) {
                status = STATUS_FAILED;
                message = e.getMessage();
            } catch (IOException e) {
                LOG.errorv(e, "Could not store the package deployed to App Service site {0}", site.name());
                return kuduError(500, "The package could not be stored: " + e.getMessage());
            }
            Map<String, Object> record = record(id, site, deployer, status, message, received, Instant.now());
            String previous = activeId(sites.deploymentRecords(site.id()));
            if (!sites.putDeployment(site.id(), record)) {
                // Only this deployment's package: a site created again under the id may have packages of its own.
                packages.remove(site.id(), id);
                return kuduError(404, "The site was deleted during the deployment.");
            }
            if (status == STATUS_SUCCESS) {
                // A container copies its package when it is created, so older ones are not needed from now on. The
                // one this deployment replaces stays until the next, as a start that chose it may still copy it.
                packages.retainOnly(site.id(), previous == null ? List.of(id) : List.of(id, previous));
            }
            LOG.infov("Kudu: {0} deployment {1} of site {2}", status == STATUS_SUCCESS ? "completed" : "failed", id,
                site.name());
            if (status == STATUS_FAILED) {
                return kuduError(400, message);
            }
            if (async) {
                return Response.status(202)
                    .header(HttpHeaders.LOCATION, baseUrl + "/api/deployments/latest")
                    .build();
            }
            return Response.ok().build();
        } finally {
            lock.unlock();
        }
    }

    private static Map<String, Object> record(String id, HostedSite site, String deployer, int status,
                                              String message, Instant received, Instant end) {
        Map<String, Object> record = new LinkedHashMap<>();
        record.put("id", id);
        record.put("status", status);
        record.put("status_text", status == STATUS_SUCCESS ? "" : "Failed");
        record.put("author_email", "N/A");
        record.put("author", "N/A");
        record.put("deployer", deployer);
        record.put("message", message);
        record.put("progress", "");
        record.put("received_time", TIMESTAMP.format(received));
        record.put("start_time", TIMESTAMP.format(received));
        record.put("end_time", TIMESTAMP.format(end));
        record.put("last_success_end_time", status == STATUS_SUCCESS ? TIMESTAMP.format(end) : null);
        record.put("complete", true);
        record.put("site_name", site.name());
        return record;
    }

    /** A record as Kudu returns it: with whether it is the active deployment, and its URLs on this host. */
    private static Map<String, Object> view(String baseUrl, Map<String, Object> record, String activeId) {
        Map<String, Object> view = new LinkedHashMap<>(record);
        String id = String.valueOf(record.get("id"));
        String url = baseUrl + "/api/deployments/" + id;
        view.put("active", id.equals(activeId));
        view.put("is_temp", false);
        view.put("is_readonly", false);
        view.put("url", url);
        view.put("log_url", url + "/log");
        view.put("provisioningState", record.get("status") instanceof Number status
            && status.intValue() == STATUS_SUCCESS ? "Succeeded" : "Failed");
        return view;
    }

    /** The newest successful deployment's id among {@code records}, newest first; null when none succeeded. */
    private static String activeId(List<Map<String, Object>> records) {
        return records.stream()
            .filter(record -> record.get("status") instanceof Number status && status.intValue() == STATUS_SUCCESS)
            .map(record -> String.valueOf(record.get("id")))
            .findFirst()
            .orElse(null);
    }

    private static List<Map<String, Object>> logEntries(Map<String, Object> record) {
        Map<String, Object> entry = new LinkedHashMap<>();
        entry.put("log_time", record.get("end_time"));
        entry.put("id", record.get("id"));
        entry.put("message", record.get("message"));
        entry.put("type", record.get("status") instanceof Number status && status.intValue() == STATUS_FAILED ? 2 : 0);
        entry.put("details_url", null);
        return List.of(entry);
    }

    /**
     * Empty when the request may go on, else the 401 Kudu answers: for no credentials, a Basic pair that is not the
     * site's, or Basic auth to a site whose {@code scm} policy disallows it.
     */
    private Optional<Response> authenticate(AzureRequest request, HostedSite site, String webSuffix) {
        String authorization = request.headers() == null ? null
            : request.headers().getHeaderString(HttpHeaders.AUTHORIZATION);
        if (authorization != null && authorization.regionMatches(true, 0, "Bearer ", 0, 7)
            && !authorization.substring(7).isBlank()) {
            return Optional.empty();
        }
        if (authorization != null && authorization.regionMatches(true, 0, "Basic ", 0, 6)
            && sites.scmBasicAuthAllowed(site.id())
            && basicMatches(authorization.substring(6).trim(), site, webSuffix)) {
            return Optional.empty();
        }
        return Optional.of(Response.status(401)
            .header(HttpHeaders.WWW_AUTHENTICATE, "Basic realm=\"site\"")
            .type(MediaTypes.APPLICATION_JSON_UTF8)
            .entity(Map.of("Message", "Authorization has been denied for this request."))
            .build());
    }

    private boolean basicMatches(String encoded, HostedSite site, String webSuffix) {
        String decoded;
        try {
            decoded = new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            return false;
        }
        int colon = decoded.indexOf(':');
        if (colon < 0) {
            return false;
        }
        String user = decoded.substring(0, colon);
        byte[] password = decoded.substring(colon + 1).getBytes(StandardCharsets.UTF_8);
        return sites.kuduCredentials(site.id(), webSuffix)
            .filter(credentials -> credentials.getKey().equalsIgnoreCase(user)
                && MessageDigest.isEqual(credentials.getValue().getBytes(StandardCharsets.UTF_8), password))
            .isPresent();
    }

    /** The request's path, lowercased, without its leading or trailing slash. */
    private static String path(AzureRequest request) {
        String path = request.rawPath() == null ? "" : request.rawPath();
        while (path.startsWith("/")) {
            path = path.substring(1);
        }
        while (path.endsWith("/")) {
            path = path.substring(0, path.length() - 1);
        }
        return path.toLowerCase(Locale.ROOT);
    }

    private static boolean flag(AzureRequest request, String name) {
        return request.queryParams() != null && request.queryParams().entrySet().stream()
            .anyMatch(entry -> entry.getKey().equalsIgnoreCase(name) && "true".equalsIgnoreCase(entry.getValue()));
    }

    /** This Kudu host's URL, as the client addressed it, which deployment records link from. */
    private static String baseUrl(AzureRequest request, HostedSite site, String webSuffix) {
        String authority = request.authority() != null ? request.authority() : request.host();
        if (authority == null || authority.isBlank()) {
            authority = site.name().toLowerCase(Locale.ROOT) + ".scm." + webSuffix;
        }
        return (request.secure() ? "https://" : "http://") + authority;
    }

    private static Response json(int status, Object entity) {
        return Response.status(status).type(MediaTypes.APPLICATION_JSON_UTF8).entity(entity).build();
    }

    private static Response kuduError(int status, String message) {
        return json(status, Map.of("Message", message));
    }

    private static Response notFound(String path) {
        return kuduError(404, "No route registered for '/" + path + "'");
    }
}
