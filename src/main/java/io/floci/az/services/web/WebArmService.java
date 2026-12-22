package io.floci.az.services.web;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmProviderService;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResourceStore.Stored;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.GlobalNameRegistry;
import io.floci.az.core.arm.GlobalNameSource;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.services.functions.FunctionRuntime;
import io.floci.az.services.functions.FunctionsServiceHandler;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Microsoft.Web's management plane: sites and their {@code config/web}, which provision a Function App in
 * {@link FunctionsServiceHandler} when the site's {@code linuxFxVersion} names a code stack, or are run by
 * {@link WebSiteHostHandler} on their hostname when it names a container image, the site's other
 * {@code config/{name}} documents (app settings and connection strings, which a container site runs with, storage
 * mounts, logs and the rest), and App Service plans ({@code serverFarms}), which have no runtime behind them. Reached
 * through {@code ArmHandler}'s provider lane, inside the ARM request gate, which owns each site name
 * ({@link WebArmSurface}) before a PUT gets here.
 *
 * <p>Sites are one {@link ArmResourceStore} of the ARM documents responses return, over the {@value #STORE} backend,
 * keyed by canonical id, so a path that differs only in case addresses the one site and the casing of its first PUT
 * is what responses echo. The store follows the global storage mode. Sites were kept in memory before, so there are
 * no older entries to read.
 */
@ApplicationScoped
public class WebArmService implements ArmProviderService, StoreIndexSource, GlobalNameSource, Resettable {

    private static final Logger LOG = Logger.getLogger(WebArmService.class);

    /** The {@link StorageFactory} backend sites live in. */
    static final String STORE = "arm-web";

    private static final String NAMESPACE = "Microsoft.Web";
    static final String SITE_TYPE = NAMESPACE + "/sites";
    static final String SLOT_TYPE = NAMESPACE + "/sites/slots";
    static final String SERVER_FARM_TYPE = NAMESPACE + "/serverFarms";

    /** The Functions data-plane account a site's Function App is provisioned under. */
    private static final String DEFAULT_FUNCTIONS_ACCOUNT = "devstoreaccount1";

    /** The {@code CheckNameResourceTypes} values that name a site; the others name nothing floci-az stores. */
    private static final Set<String> SITE_NAME_TYPES = Set.of("site", "microsoft.web/sites");

    /**
     * A site, or one of its deployment slots, and any path under it, namespace and segments in any case: group 1 the
     * site name, group 2 the slot name, null for the site itself, group 3 the rest of the path ({@code /config/web},
     * {@code /slotsswap} and the like), empty for the site or the slot itself.
     */
    private static final Pattern APP_PATH = Pattern.compile(
        ".*/providers/Microsoft\\.Web/sites/([^/?]+)(?:/slots/([^/?]+))?((?:/[^/?]+)*?)/?([?].*)?",
        Pattern.CASE_INSENSITIVE);

    /** The production slot's name, as a swap's {@code targetSlot} and a {@code slotSwapStatus} spell it. */
    private static final String PRODUCTION = "production";

    /**
     * The {@code siteConfig} properties a swap leaves in each slot, among the settings Azure's swap does not move:
     * Always On, CORS, IP restrictions, the TLS version, virtual network integration, diagnostic logging, and the worker
     * count, a scale setting. The rest of {@code siteConfig}, the stack among it, moves with the content.
     */
    private static final Set<String> SLOT_SPECIFIC_SITE_CONFIG = Set.of("alwaysOn", "cors", "ipSecurityRestrictions",
        "ipSecurityRestrictionsDefaultAction", "scmIpSecurityRestrictions", "scmIpSecurityRestrictionsDefaultAction",
        "scmIpSecurityRestrictionsUseMain", "minTlsVersion", "scmMinTlsVersion", "minTlsCipherSuite",
        "vnetRouteAllEnabled", "vnetName", "httpLoggingEnabled", "detailedErrorLoggingEnabled",
        "requestTracingEnabled", "requestTracingExpirationTime", "logsDirectorySizeLimit", "numberOfWorkers");
    /** The suffix of the app settings a swap leaves in each slot whatever {@code slotConfigNames} says. */
    private static final String EXTENSION_VERSION_SUFFIX = "_EXTENSION_VERSION";
    /**
     * App settings of the diagnostic logs, which stay in their slot as the logs do: Azure keeps them out of a swap
     * though no {@code slotConfigNames} names them ("Which settings are swapped?").
     */
    private static final Set<String> LOG_RETENTION_SETTINGS =
        Set.of("WEBSITE_HTTPLOGGING_RETENTION_DAYS", "DIAGNOSTICS_AZUREBLOBRETENTIONDAYS");

    /**
     * How the App Service REST API (WebApps.json, 2024-11-01) serves each {@code sites/{name}/config/{configName}}
     * other than {@code web}: whether the document itself answers GET and DELETE besides PUT, and the method of its
     * {@code .../list} action, null when it has none. {@code authsettingsV2/list} is a GET in the spec, the others a
     * POST, because they return secrets. {@code backup} is the one config Azure answers 404 for until one is set,
     * which is how azurerm tells a site without a backup ({@code notFoundUntilSet}).
     */
    private record SiteConfigOps(String name, boolean get, boolean delete, String listMethod,
                                 boolean notFoundUntilSet) {
    }

    /** The {@link SiteConfigOps} by config name lowercased. Any other name answers ARM 404, as in Azure. */
    private static final Map<String, SiteConfigOps> SITE_CONFIGS = Map.ofEntries(
        siteConfig("appsettings", false, false, "POST", false),
        siteConfig("authsettings", false, false, "POST", false),
        siteConfig("authsettingsV2", true, false, "GET", false),
        siteConfig("azurestorageaccounts", false, false, "POST", false),
        siteConfig("backup", false, true, "POST", true),
        siteConfig("connectionstrings", false, false, "POST", false),
        siteConfig("logs", true, false, null, false),
        siteConfig("metadata", false, false, "POST", false),
        siteConfig("pushsettings", false, false, "POST", false),
        siteConfig("slotConfigNames", true, false, null, false));
    /** The site's list of the settings that stay in each slot across a swap; a slot has no such document of its own. */
    private static final String SLOT_CONFIG_NAMES = "slotConfigNames";

    /** The two policies the API defines, FTP and SCM (Kudu) basic auth, keyed lowercased. */
    private static final Map<String, String> PUBLISHING_POLICIES = Map.of("ftp", "ftp", "scm", "scm");

    /** Only an action, {@code POST .../config/publishingcredentials/list}: the API defines no GET or PUT for it. */
    private static final String PUBLISHING_CREDENTIALS = "publishingcredentials";

    /**
     * The stores of a site, or of a deployment slot, which keeps the same documents under {@code sites/slots}: the app
     * itself, its {@code config/{name}} documents, its basic publishing credentials policies, and the Kudu deployments
     * its Kudu host records (ARM serves no API for those). Each carries the ARM type its documents are given.
     */
    private record AppStores(String type, ArmResourceStore<Map<String, Object>> apps,
                             ArmResourceStore<Map<String, Object>> configs,
                             ArmResourceStore<Map<String, Object>> policies,
                             ArmResourceStore<Map<String, Object>> deployments) {

        static AppStores create(StorageFactory storageFactory, String type) {
            return new AppStores(type, store(storageFactory, type), store(storageFactory, type + "/config"),
                store(storageFactory, type + "/basicPublishingCredentialsPolicies"),
                store(storageFactory, type + "/deployments"));
        }

        private static ArmResourceStore<Map<String, Object>> store(StorageFactory storageFactory, String type) {
            return ArmResourceStore.create(storageFactory, STORE, type, documentType(), WebArmService::idOf,
                key -> false);
        }

        String configType() {
            return type + "/config";
        }

        void clear() {
            apps.clear();
            configs.clear();
            policies.clear();
            deployments.clear();
        }
    }

    /** Kudu's {@code DeployStatus} of a deployment that succeeded. */
    static final int DEPLOY_SUCCESS = 4;
    private static final String ALNUM = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789";

    /**
     * An App Service plan's own path, namespace and type in any case: group 1 the plan name. Any path under a plan
     * ({@code .../serverFarms/{name}/virtualNetworkConnections} and the like) does not match, so it answers ARM 404.
     */
    private static final Pattern SERVER_FARM_PATH = Pattern.compile(
        ".*/providers/Microsoft\\.Web/serverFarms/([^/?]+)/?([?].*)?", Pattern.CASE_INSENSITIVE);

    private final AppStores siteStores;
    private final AppStores slotStores;
    /** The production sites, {@code siteStores.apps()}. */
    private final ArmResourceStore<Map<String, Object>> sites;
    /** The deployment slots, {@code slotStores.apps()}. */
    private final ArmResourceStore<Map<String, Object>> slots;
    private final ArmResourceStore<Map<String, Object>> serverFarms;
    /**
     * Held across a site write and its Function App sync, so concurrent PUTs to one site cannot leave the site's
     * {@code linuxFxVersion} and its Function App's runtime from different requests. The store locks each call on its
     * own, and the sync runs outside it. A site DELETE takes it too, so it cannot remove a site, and let the gate
     * release its name, while a PUT to it is between its name check and its write. Slots, and a swap of two of them,
     * write under it too.
     */
    private final Object siteWrites = new Object();
    private final GlobalNameRegistry names;
    private final FunctionsServiceHandler functionsHandler;
    private final WebSiteRuntimeManager runtime;
    private final WebSitePackageStore packages;

    private final CloudDefaults defaults;

    @Inject
    public WebArmService(StorageFactory storageFactory, GlobalNameRegistry names,
                         FunctionsServiceHandler functionsHandler,
                         WebSiteRuntimeManager runtime,
                         WebSitePackageStore packages,
                         CloudDefaults defaults) {
        this.defaults = defaults;
        this.packages = packages;
        this.siteStores = AppStores.create(storageFactory, SITE_TYPE);
        this.slotStores = AppStores.create(storageFactory, SLOT_TYPE);
        this.sites = siteStores.apps();
        this.slots = slotStores.apps();
        this.serverFarms = ArmResourceStore.create(storageFactory, STORE, SERVER_FARM_TYPE, documentType(),
            WebArmService::idOf, key -> false);
        this.names = names;
        this.functionsHandler = functionsHandler;
        this.runtime = runtime;
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }

    private static String idOf(Map<String, Object> document) {
        return String.valueOf(document.get("id"));
    }

    @Override
    public Set<String> providerNamespaces() {
        return Set.of(NAMESPACE);
    }

    @Override
    public boolean servesSubscriptionPaths() {
        return true;
    }

    @Override
    public Response handleArm(AzureRequest req, String path, String method, String sub) {
        Optional<String> rg = ArmPaths.resourceGroup(path);
        return rg.isPresent()
            ? handleResourceGroupPath(req, path, method, sub, rg.get())
            : handleSubscriptionPath(req, path, method, sub);
    }

    // ── Subscription level ──────────────────────────────────────────────────

    private Response handleSubscriptionPath(AzureRequest req, String path, String method, String sub) {
        if (path.matches("subscriptions/[^/?]+/providers/(?i:Microsoft\\.Web)/sites([?].*)?")) {
            return list(new ArmScope(sub, null));
        }
        if (path.matches("subscriptions/[^/?]+/providers/(?i:Microsoft\\.Web/serverFarms)([?].*)?")) {
            return listServerFarms(method, new ArmScope(sub, null));
        }
        // ARM paths are case-insensitive; azurerm sends checknameavailability in lower case.
        if (path.toLowerCase(Locale.ROOT)
                .matches("subscriptions/[^/]+/providers/microsoft\\.web/checknameavailability([?].*)?")) {
            return checkNameAvailability(req);
        }
        return armNotFound(path);
    }

    /**
     * {@code CheckNameAvailability}: whether a site name is owned, answered from the name registry, in the
     * {@code ResourceNameAvailability} shape. Only a site's name ({@code Site}, {@code Microsoft.Web/sites}) is
     * looked up; any other type names nothing floci-az stores and is reported available, as before.
     */
    private Response checkNameAvailability(AzureRequest req) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        String name = ArmJson.string(body, "name", "");
        String type = ArmJson.string(body, "type", SITE_TYPE);
        boolean site = SITE_NAME_TYPES.contains(type.toLowerCase(Locale.ROOT));
        if (!site || names.owner(cloud(req), CloudSuffix.WEB, name).isEmpty()) {
            return Response.ok(Map.of("nameAvailable", true)).build();
        }
        return Response.ok(Map.of("nameAvailable", false, "reason", "AlreadyExists",
            "message", String.format(WebArmSurface.SITE_NAME_TAKEN, name))).build();
    }

    // ── Resource group level ────────────────────────────────────────────────

    /**
     * A site or one of its deployment slots ({@link #APP_PATH}), and the paths under either: its {@code config/web},
     * its other {@code config/{name}} documents, its basic publishing credentials policies, its {@code restart} and
     * {@code slotsswap} actions, and, for a site, the {@code slots} collection. Any other path under one is a child
     * floci-az does not serve, so it answers ARM 404 rather than writing, reading or deleting the parent: the gate
     * owns names for the declared types only, so a child PUT treated as the site's create would write a site whose
     * name another subscription owns, and provision its Function App over the owner's.
     */
    private Response handleResourceGroupPath(AzureRequest req, String path, String method, String sub, String rg) {
        if (path.matches(".*/providers/(?i:Microsoft\\.Web)/sites([?].*)?")) {
            return list(new ArmScope(sub, rg));
        }
        if (path.matches(".*/providers/(?i:Microsoft\\.Web/serverFarms)([?].*)?")) {
            return listServerFarms(method, new ArmScope(sub, rg));
        }
        Matcher serverFarm = SERVER_FARM_PATH.matcher(path);
        if (serverFarm.matches()) {
            return handleServerFarm(req, method, serverFarmId(sub, rg, serverFarm.group(1)));
        }
        Matcher app = APP_PATH.matcher(path);
        if (!app.matches()) {
            return armNotFound(path);
        }
        ArmResourceId siteId = siteId(sub, rg, app.group(1));
        ArmResourceId id = app.group(2) == null ? siteId : slotId(siteId, app.group(2));
        List<String> rest = app.group(3).isEmpty() ? List.of() : List.of(app.group(3).substring(1).split("/"));
        if (rest.isEmpty()) {
            return app.group(2) == null ? handleSite(req, method, id) : handleSlot(req, method, siteId, id);
        }
        String first = rest.getFirst().toLowerCase(Locale.ROOT);
        return switch (first) {
            case "config" -> handleAppConfig(req, path, method, id, rest);
            case "basicpublishingcredentialspolicies" -> rest.size() <= 2
                ? handlePublishingPolicy(req, method, id, rest.size() == 2 ? rest.get(1) : null)
                : armNotFound(path);
            case "restart" -> rest.size() == 1 ? restartSite(method, id) : armNotFound(path);
            case "slotsswap" -> rest.size() == 1 ? swap(req, method, siteId, id) : armNotFound(path);
            case "slots" -> rest.size() == 1 && app.group(2) == null ? listSlots(method, siteId) : armNotFound(path);
            default -> armNotFound(path);
        };
    }

    /**
     * {@code config/web}, which has its own handler because it syncs the Function App, or another
     * {@code config/{name}} or its {@code /list} action. {@code config/web/list} is unserved.
     */
    private Response handleAppConfig(AzureRequest req, String path, String method, ArmResourceId id,
                                     List<String> rest) {
        if (rest.size() == 2 && "web".equalsIgnoreCase(rest.get(1))) {
            return handleConfig(req, path, method, id);
        }
        boolean listAction = rest.size() == 3 && "list".equalsIgnoreCase(rest.get(2));
        if (rest.size() != 2 && !listAction) {
            return armNotFound(path);
        }
        return handleSiteConfig(req, method, id, rest.get(1), listAction);
    }

    private Response handleSite(AzureRequest req, String method, ArmResourceId id) {
        return switch (method) {
            case "PUT"    -> createOrUpdateSite(req, id);
            case "GET"    -> getSite(id);
            case "DELETE" -> deleteSite(req, id);
            default       -> Response.status(405).build();
        };
    }

    /** Deletes the site, and its slots with it, as Azure does. */
    private Response deleteSite(AzureRequest req, ArmResourceId id) {
        List<Stored<Map<String, Object>>> removedSlots;
        synchronized (siteWrites) {
            sites.delete(id);
            removeChildren(siteStores, id);
            removedSlots = slots.under(id);
            removedSlots.forEach(slot -> {
                slots.delete(slot.id());
                removeChildren(slotStores, slot.id());
            });
        }
        runtime.stop(id);
        packages.delete(id);
        removedSlots.forEach(slot -> releaseSlot(req, slot));
        return Response.ok().build();
    }

    private static void removeChildren(AppStores stores, ArmResourceId id) {
        stores.configs().under(id).forEach(config -> stores.configs().delete(config.id()));
        stores.policies().under(id).forEach(policy -> stores.policies().delete(policy.id()));
        stores.deployments().under(id).forEach(deployment -> stores.deployments().delete(deployment.id()));
    }

    /** Stops a deleted slot's container, drops its packages, and frees its host name. */
    private void releaseSlot(AzureRequest req, Stored<Map<String, Object>> slot) {
        ArmResourceId slotId = ArmResourceId.parse(idOf(slot.value())).orElseThrow();
        runtime.stop(slotId);
        packages.delete(slotId);
        names.release(cloud(req), CloudSuffix.WEB, hostLabel(slot.value()), slotId);
    }

    /**
     * {@code POST sites/{name}/restart}, or a slot's: stops the app's container, so its next request starts it again,
     * as {@code az webapp restart} restarts the site. A site that runs from a package URL fetches it again then. A
     * Function App's functions run in the Functions service's containers, which are stopped too.
     */
    private Response restartSite(String method, ArmResourceId id) {
        Optional<Stored<Map<String, Object>>> app = app(id);
        if (app.isEmpty()) {
            return armNotFound(appPath(id));
        }
        if (!"POST".equals(method)) {
            return Response.status(405).build();
        }
        runtime.stop(id);
        functionsHandler.restartApp(DEFAULT_FUNCTIONS_ACCOUNT, hostLabel(app.get().value()));
        LOG.infov("ARM: restarted {0}", appPath(id));
        return Response.ok().build();
    }

    // ── Deployment slots ────────────────────────────────────────────────────

    /** {@code GET sites/{name}/slots}: the site's deployment slots; another method answers 405. */
    private Response listSlots(String method, ArmResourceId siteId) {
        if (sites.get(siteId).isEmpty()) {
            return armNotFound(appPath(siteId));
        }
        if (!"GET".equals(method)) {
            return Response.status(405).build();
        }
        return Response.ok(Map.of("value", slots.under(siteId).stream().map(Stored::value).toList())).build();
    }

    private Response handleSlot(AzureRequest req, String method, ArmResourceId siteId, ArmResourceId slotId) {
        return switch (method) {
            case "PUT"    -> createOrUpdateSlot(req, siteId, slotId);
            case "GET"    -> slots.get(slotId)
                .map(stored -> Response.ok(stored.value()).build())
                .orElseGet(() -> armNotFound(appPath(slotId)));
            case "DELETE" -> deleteSlot(req, slotId);
            default       -> Response.status(405).build();
        };
    }

    /**
     * A slot is a site of its own under its parent's name: a PUT replaces it whole as a site PUT does, and its host,
     * {@code {site}-{slot}.azurewebsites.net}, is a site name in the same DNS namespace, so the slot holds that name
     * in the {@link GlobalNameRegistry} and a site or another slot that already holds it answers App Service's
     * conflict. A PUT for a site that does not exist answers ARM 404. A slot without a {@code kind} or a
     * {@code location} takes its site's.
     */
    private Response createOrUpdateSlot(AzureRequest req, ArmResourceId siteId, ArmResourceId slotId) {
        if (PRODUCTION.equalsIgnoreCase(slotId.name())) {
            // A swap's targetSlot names the site this way, so a slot of that name could not be swapped.
            return ArmErrors.error(400, "BadRequest", "The slot name '" + slotId.name() + "' is reserved for the "
                + "production site.");
        }
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Map<String, Object> properties = ArmJson.cast(body.get("properties"));
        Map<String, Object> requestedConfig = ArmJson.cast(properties.get("siteConfig"));
        String linuxFxVersion = ArmJson.string(requestedConfig, "linuxFxVersion", null);
        synchronized (siteWrites) {
            Optional<Stored<Map<String, Object>>> site = sites.get(siteId);
            if (site.isEmpty()) {
                return armNotFound(appPath(siteId));
            }
            Optional<Map<String, Object>> existing = slots.get(slotId).map(Stored::value);
            String siteName = nameOf(site.get().value());
            String slotName = existing.map(WebArmService::slotNameOf).orElse(slotId.name());
            String label = siteName + "-" + slotName;
            GlobalNameRegistry.Reservation reservation = names.reserve(cloud(req), CloudSuffix.WEB, label, slotId);
            if (reservation.outcome() == GlobalNameRegistry.Outcome.TAKEN) {
                return WebArmSurface.siteNameTaken(label);
            }
            boolean written = false;
            try {
                String kind = ArmJson.string(body, "kind", ArmJson.string(site.get().value(), "kind", null));
                try {
                    syncFunctionApp(label, kind, linuxFxVersion);
                } catch (IllegalArgumentException e) {
                    return invalidLinuxFxVersion(e);
                }
                String location = ArmJson.string(body, "location", String.valueOf(site.get().value().get("location")));
                Map<String, Object> siteConfig = new LinkedHashMap<>(requestedConfig);
                Object appSettings = siteConfig.remove("appSettings");
                Object connectionStrings = siteConfig.remove("connectionStrings");
                Map<String, Object> document = siteDocument(
                    existing.map(WebArmService::idOf).orElse(slotId.id()), siteName + "/" + slotName, label,
                    SLOT_TYPE, location, body.get("tags") instanceof Map<?, ?> tags ? ArmJson.cast(tags) : null, kind,
                    siteIdentity(req, body.get("identity"), existing.map(WebArmService::identityOf).orElse(null)),
                    properties, siteConfig, webSuffix(req), existing.map(WebArmService::swapStatusOf).orElse(null));
                Map<String, Object> stored = slots.createOrUpdate(slotId, ignored -> document).stored().value();
                storeSettingLists(ArmResourceId.parse(idOf(stored)).orElseThrow(), appSettings, connectionStrings);
                names.commit(cloud(req), CloudSuffix.WEB, label, slotId);
                written = true;
                LOG.infov("ARM: created slot {0}", stored.get("name"));
                return Response.ok(stored).build();
            } finally {
                if (!written && reservation.outcome() == GlobalNameRegistry.Outcome.RESERVED) {
                    names.releasePending(cloud(req), CloudSuffix.WEB, label, reservation.token());
                }
            }
        }
    }

    /** Deletes the slot, its children, its container and its packages, and frees its host name. */
    private Response deleteSlot(AzureRequest req, ArmResourceId slotId) {
        Optional<Stored<Map<String, Object>>> removed;
        synchronized (siteWrites) {
            removed = slots.delete(slotId);
            removed.ifPresent(slot -> removeChildren(slotStores, slot.id()));
        }
        if (removed.isEmpty()) {
            return armNotFound(appPath(slotId));
        }
        releaseSlot(req, removed.get());
        return Response.ok().build();
    }

    /**
     * {@code POST sites/{name}/slotsswap} swaps the production site with {@code targetSlot};
     * {@code POST sites/{name}/slots/{slot}/slotsswap} swaps that slot with {@code targetSlot}, which may be
     * {@code production}. What a swap moves, and what stays in each slot, follows Azure's list: the content (the Kudu
     * deployments and their packages), {@code siteConfig} other than {@link #SLOT_SPECIFIC_SITE_CONFIG}, and the app
     * settings, connection strings and storage mounts other than those {@code config/slotConfigNames} names, or app
     * settings ending in {@code _EXTENSION_VERSION}. Host names, publishing credentials, identity, {@code httpsOnly},
     * logging and auth settings stay. Both containers restart. The site records the swap in its
     * {@code slotSwapStatus}, which azurerm's {@code web_app_active_slot} reads back.
     *
     * <p>A Function App's slots are refused: the code its functions run lives in the Functions data plane, which a
     * swap here would not move.
     */
    private Response swap(AzureRequest req, String method, ArmResourceId siteId, ArmResourceId sourceId) {
        if (app(sourceId).isEmpty()) {
            return armNotFound(appPath(sourceId));
        }
        if (!"POST".equals(method)) {
            return Response.status(405).build();
        }
        String targetSlot = ArmJson.string(ArmJson.parseBodyLenient(req), "targetSlot", "").trim();
        if (targetSlot.isEmpty()) {
            return ArmErrors.error(400, "BadRequest", "The swap needs a targetSlot.");
        }
        ArmResourceId targetId = PRODUCTION.equalsIgnoreCase(targetSlot) ? siteId : slotId(siteId, targetSlot);
        if (targetId.canonicalKey().equals(sourceId.canonicalKey())) {
            return ArmErrors.error(400, "BadRequest", "A slot cannot be swapped with itself.");
        }
        // The site's own swap names the slot that comes into production its source, as azurerm's poller expects.
        // Before the locks: the lock map keeps an entry per id, which a missing target must not add.
        if (app(targetId).isEmpty()) {
            return armNotFound(appPath(targetId));
        }
        boolean fromProduction = !isSlot(sourceId);
        ArmResourceId source = fromProduction ? targetId : sourceId;
        ArmResourceId destination = fromProduction ? sourceId : targetId;
        List<ReentrantLock> locks = deploymentLocks(source, destination);
        if (locks.isEmpty()) {
            return ArmErrors.error(409, "Conflict", "A deployment to one of the slots is in progress; swap again when "
                + "it completes.");
        }
        try {
            synchronized (siteWrites) {
                return swapUnderLocks(req, siteId, source, destination);
            }
        } finally {
            locks.forEach(ReentrantLock::unlock);
        }
    }

    /** Both sides' deployment locks, taken in a fixed order; empty, holding neither, when a deployment holds one. */
    private List<ReentrantLock> deploymentLocks(ArmResourceId first, ArmResourceId second) {
        List<ReentrantLock> locks = new ArrayList<>();
        for (ArmResourceId id : first.canonicalKey().compareTo(second.canonicalKey()) < 0
                ? List.of(first, second) : List.of(second, first)) {
            ReentrantLock lock = packages.deploymentLock(id);
            if (!lock.tryLock()) {
                locks.forEach(ReentrantLock::unlock);
                return List.of();
            }
            locks.add(lock);
        }
        return locks;
    }

    private Response swapUnderLocks(AzureRequest req, ArmResourceId siteId, ArmResourceId source,
                                    ArmResourceId destination) {
        Optional<Stored<Map<String, Object>>> sourceApp = app(source);
        Optional<Stored<Map<String, Object>>> destinationApp = app(destination);
        if (sourceApp.isEmpty()) {
            return armNotFound(appPath(source));
        }
        if (destinationApp.isEmpty()) {
            return armNotFound(appPath(destination));
        }
        if (isFunctionApp(ArmJson.string(sourceApp.get().value(), "kind", null))
                || isFunctionApp(ArmJson.string(destinationApp.get().value(), "kind", null))) {
            return ArmErrors.error(400, "BadRequest", "floci-az does not swap a Function App's slots: the code its "
                + "functions run lives in the Functions data plane, which a swap would not move.");
        }
        try {
            packages.swap(source, destination);
        } catch (IOException e) {
            LOG.errorv(e, "Could not swap the packages of {0} and {1}", appPath(source), appPath(destination));
            return ArmErrors.error(500, "InternalServerError", "The slots' content could not be swapped: "
                + e.getMessage());
        }
        Map<String, Object> slotConfigNames = storedProperties(siteId, "slotConfigNames");
        Map<String, Object> sourceConfig = siteConfigOf(sourceApp.get().value());
        Map<String, Object> destinationConfig = siteConfigOf(destinationApp.get().value());
        Map<String, Object> status = swapStatus(slotNameOrProduction(source), slotNameOrProduction(destination));
        Map<String, Object> newSourceConfig = swappedConfig(sourceConfig, destinationConfig);
        Map<String, Object> newDestinationConfig = swappedConfig(destinationConfig, sourceConfig);
        // Each side's stack moved: the Function App record a code stack keeps follows it, as a config/web PUT's does.
        syncFunctionApp(hostLabel(sourceApp.get().value()), ArmJson.string(sourceApp.get().value(), "kind", null),
            ArmJson.string(newSourceConfig, "linuxFxVersion", null));
        syncFunctionApp(hostLabel(destinationApp.get().value()),
            ArmJson.string(destinationApp.get().value(), "kind", null),
            ArmJson.string(newDestinationConfig, "linuxFxVersion", null));
        swapSettings(source, destination, "appsettings", stickyNames(slotConfigNames, "appSettingNames"), true);
        swapSettings(source, destination, "connectionstrings", stickyNames(slotConfigNames, "connectionStringNames"), false);
        swapSettings(source, destination, "azurestorageaccounts", stickyNames(slotConfigNames, "azureStorageConfigNames"),
            false);
        swapDeployments(source, destination);
        // Last, so a poller that sees slotSwapStatus finds the settings and deployment records already swapped.
        writeSwapped(source, newSourceConfig, status);
        writeSwapped(destination, newDestinationConfig, status);
        runtime.stop(source);
        runtime.stop(destination);
        LOG.infov("ARM: swapped {0} with {1}", appPath(source), appPath(destination));
        return Response.ok().build();
    }

    /** The app's new {@code siteConfig}: the other side's, with this side's slot-specific settings kept. */
    static Map<String, Object> swappedConfig(Map<String, Object> own, Map<String, Object> other) {
        Map<String, Object> config = new LinkedHashMap<>(other);
        SLOT_SPECIFIC_SITE_CONFIG.forEach(key -> {
            config.remove(key);
            if (own.containsKey(key)) {
                config.put(key, own.get(key));
            }
        });
        return config;
    }

    /**
     * The app's new settings of one kind: the other side's that move, and this side's that stay, those
     * {@code sticky} names (case-insensitively, as App Service compares setting names) or, for app settings, those
     * ending in {@code _EXTENSION_VERSION}.
     */
    static Map<String, Object> swappedSettings(Map<String, Object> own, Map<String, Object> other,
                                               Set<String> sticky, boolean appSettings) {
        Map<String, Object> settings = new LinkedHashMap<>();
        other.forEach((name, value) -> {
            if (!staysInSlot(name, sticky, appSettings)) {
                settings.put(name, value);
            }
        });
        own.forEach((name, value) -> {
            if (staysInSlot(name, sticky, appSettings)) {
                settings.put(name, value);
            }
        });
        return settings;
    }

    private static boolean staysInSlot(String name, Set<String> sticky, boolean appSettings) {
        String upper = name.toUpperCase(Locale.ROOT);
        return sticky.contains(upper)
            || (appSettings && (upper.endsWith(EXTENSION_VERSION_SUFFIX) || LOG_RETENTION_SETTINGS.contains(upper)));
    }

    private void swapSettings(ArmResourceId source, ArmResourceId destination, String configName, Set<String> sticky,
                              boolean appSettings) {
        Map<String, Object> sourceSettings = storedProperties(source, configName);
        Map<String, Object> destinationSettings = storedProperties(destination, configName);
        putSiteConfig(source, configName, swappedSettings(sourceSettings, destinationSettings, sticky, appSettings));
        putSiteConfig(destination, configName,
            swappedSettings(destinationSettings, sourceSettings, sticky, appSettings));
    }

    /** Moves each side's Kudu deployment records to the other, as {@link WebSitePackageStore#swap} moved packages. */
    private void swapDeployments(ArmResourceId source, ArmResourceId destination) {
        List<Map<String, Object>> sourceRecords = deploymentRecords(source);
        List<Map<String, Object>> destinationRecords = deploymentRecords(destination);
        storesOf(source).deployments().under(source)
            .forEach(record -> storesOf(source).deployments().delete(record.id()));
        storesOf(destination).deployments().under(destination)
            .forEach(record -> storesOf(destination).deployments().delete(record.id()));
        sourceRecords.forEach(record -> writeDeployment(destination, record));
        destinationRecords.forEach(record -> writeDeployment(source, record));
    }

    private void writeSwapped(ArmResourceId id, Map<String, Object> siteConfig, Map<String, Object> status) {
        storesOf(id).apps().update(id, existing -> {
            Map<String, Object> swapped = withSiteConfig(existing, siteConfig);
            Map<String, Object> properties = ArmJson.cast(swapped.get("properties"));
            properties.put("slotSwapStatus", status);
            return swapped;
        });
    }

    private static Map<String, Object> swapStatus(String sourceSlot, String destinationSlot) {
        Map<String, Object> status = new LinkedHashMap<>();
        status.put("timestampUtc", Instant.now().toString());
        status.put("sourceSlotName", sourceSlot);
        status.put("destinationSlotName", destinationSlot);
        return status;
    }

    /** The {@code slotConfigNames} list {@code key}, uppercased for a case-insensitive lookup. */
    private static Set<String> stickyNames(Map<String, Object> slotConfigNames, String key) {
        if (!(slotConfigNames.get(key) instanceof List<?> list)) {
            return Set.of();
        }
        Set<String> names = new HashSet<>();
        list.forEach(name -> {
            if (name instanceof String text) {
                names.add(text.toUpperCase(Locale.ROOT));
            }
        });
        return names;
    }

    private static Map<String, Object> siteConfigOf(Map<String, Object> app) {
        Map<String, Object> properties = ArmJson.cast(app.get("properties"));
        return ArmJson.cast(properties.get("siteConfig"));
    }

    private static Map<String, Object> swapStatusOf(Map<String, Object> app) {
        Map<String, Object> properties = ArmJson.cast(app.get("properties"));
        return properties.get("slotSwapStatus") instanceof Map<?, ?> status ? ArmJson.cast(status) : null;
    }

    /** A slot document's own name: its {@code name} is {@code {site}/{slot}}, as in Azure. */
    private static String slotNameOf(Map<String, Object> slot) {
        String name = nameOf(slot);
        return name.substring(name.indexOf('/') + 1);
    }

    private static String slotNameOrProduction(ArmResourceId id) {
        return isSlot(id) ? id.name() : PRODUCTION;
    }

    /** The app's host name label: the site's name, or {@code {site}-{slot}} for a slot. */
    private static String hostLabel(Map<String, Object> app) {
        return nameOf(app).replace('/', '-');
    }

    static boolean isSlot(ArmResourceId id) {
        return SLOT_TYPE.equalsIgnoreCase(id.typePath());
    }

    private AppStores storesOf(ArmResourceId id) {
        return isSlot(id) ? slotStores : siteStores;
    }

    /** The site or the slot {@code id} names. */
    private Optional<Stored<Map<String, Object>>> app(ArmResourceId id) {
        return storesOf(id).apps().get(id);
    }

    /** The path an ARM 404 names: {@code sites/{name}}, or {@code sites/{name}/slots/{slot}}. */
    private static String appPath(ArmResourceId id) {
        return isSlot(id) ? "sites/" + id.parent().name() + "/slots/" + id.name() : "sites/" + id.name();
    }

    private static ArmResourceId slotId(ArmResourceId siteId, String slotName) {
        return ArmResourceId.parse(siteId.id() + "/slots/" + slotName).orElseThrow();
    }

    private static ArmResourceId siteId(String sub, String rg, String siteName) {
        return ArmResourceId.parse("/subscriptions/" + sub + "/resourceGroups/" + rg + "/providers/" + SITE_TYPE + "/"
            + siteName).orElseThrow();
    }

    private Response list(ArmScope scope) {
        return Response.ok(Map.of("value", documents(scope))).build();
    }

    private List<Map<String, Object>> documents(ArmScope scope) {
        return sites.list(scope).stream().map(Stored::value).toList();
    }

    private Response getSite(ArmResourceId id) {
        return sites.get(id)
            .map(stored -> Response.ok(stored.value()).build())
            .orElseGet(() -> armNotFound(appPath(id)));
    }

    /**
     * The name is reserved in the {@link GlobalNameRegistry} by the gate before this runs, so a name another resource
     * owns never gets here. A re-PUT keeps the id and name the site was created with, and provisions the Function
     * App under that name. A {@code linuxFxVersion} the
     * Functions runtime does not know is refused before anything is written.
     */
    private Response createOrUpdateSite(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Map<String, Object> properties = ArmJson.cast(body.get("properties"));
        Map<String, Object> siteConfig = ArmJson.cast(properties.get("siteConfig"));
        String linuxFxVersion = ArmJson.string(siteConfig, "linuxFxVersion", null);
        synchronized (siteWrites) {
            return writeSite(req, id, body, linuxFxVersion);
        }
    }

    /**
     * Holds the name again, inside {@link #siteWrites}, before the Function App sync and the write. The gate reserved
     * it before the lock, so a DELETE of this site may have released it since and another subscription's PUT may
     * hold it now: that PUT is then the one that owns the name and this one answers the gate's conflict, writing
     * nothing. A reservation made here is freed again when the sync refuses the {@code linuxFxVersion}.
     */
    private Response writeSite(AzureRequest req, ArmResourceId id, Map<String, Object> body, String linuxFxVersion) {
        String siteName = sites.get(id).map(stored -> nameOf(stored.value())).orElse(id.name());
        GlobalNameRegistry.Reservation reservation = names.reserve(cloud(req), CloudSuffix.WEB, siteName, id);
        if (reservation.outcome() == GlobalNameRegistry.Outcome.TAKEN) {
            return WebArmSurface.siteNameTaken(siteName);
        }
        try {
            syncFunctionApp(siteName, ArmJson.string(body, "kind", null), linuxFxVersion);
        } catch (IllegalArgumentException e) {
            names.releasePending(cloud(req), CloudSuffix.WEB, siteName, reservation.token());
            return invalidLinuxFxVersion(e);
        }
        String location = ArmJson.string(body, "location", defaults.defaultLocation(req.scope()));
        Map<String, Object> properties = ArmJson.cast(body.get("properties"));
        Map<String, Object> siteConfig = new LinkedHashMap<>(ArmJson.cast(properties.get("siteConfig")));
        Object appSettings = siteConfig.remove("appSettings");
        Object connectionStrings = siteConfig.remove("connectionStrings");
        Map<String, Object> written = sites.createOrUpdate(id, existing -> siteDocument(
            existing.map(WebArmService::idOf).orElse(id.id()),
            existing.map(WebArmService::nameOf).orElse(id.name()), existing.map(WebArmService::nameOf).orElse(id.name()),
            SITE_TYPE, location, body.get("tags") instanceof Map<?, ?> tags ? ArmJson.cast(tags) : null,
            ArmJson.string(body, "kind", null),
            siteIdentity(req, body.get("identity"), existing.map(WebArmService::identityOf).orElse(null)),
            properties, siteConfig, webSuffix(req), existing.map(WebArmService::swapStatusOf).orElse(null)))
            .stored().value();
        storeSettingLists(ArmResourceId.parse(idOf(written)).orElseThrow(), appSettings, connectionStrings);
        LOG.infov("ARM: created site {0}", written.get("name"));
        return Response.ok(written).build();
    }

    /** {@code sites/{name}/config/web}, or a slot's: its {@code siteConfig}, read or replaced. */
    private Response handleConfig(AzureRequest req, String path, String method, ArmResourceId id) {
        if ("GET".equals(method)) {
            return app(id)
                .map(site -> configResponse(path, storesOf(id).configType(), site.value()))
                .orElseGet(() -> armNotFound(appPath(id)));
        }
        if (!"PUT".equals(method)) {
            return app(id).isPresent() ? Response.status(405).build() : armNotFound(appPath(id));
        }
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Map<String, Object> config = body.containsKey("properties") ? ArmJson.cast(body.get("properties")) : body;
        synchronized (siteWrites) {
            return writeConfig(path, id, config);
        }
    }

    /** A PUT of {@code config/web} replaces the site's {@code siteConfig} whole, as in Azure, and keeps the rest. */
    private Response writeConfig(String path, ArmResourceId id, Map<String, Object> config) {
        String linuxFxVersion = ArmJson.string(config, "linuxFxVersion", null);
        Optional<Stored<Map<String, Object>>> site = app(id);
        if (site.isEmpty()) {
            return armNotFound(appPath(id));
        }
        try {
            syncFunctionApp(hostLabel(site.get().value()), ArmJson.string(site.get().value(), "kind", null),
                linuxFxVersion);
        } catch (IllegalArgumentException e) {
            return invalidLinuxFxVersion(e);
        }
        Map<String, Object> siteConfig = new LinkedHashMap<>(config);
        Object appSettings = siteConfig.remove("appSettings");
        Object connectionStrings = siteConfig.remove("connectionStrings");
        Optional<Stored<Map<String, Object>>> updated =
            storesOf(id).apps().update(id, existing -> withSiteConfig(existing, siteConfig));
        updated.ifPresent(stored ->
            storeSettingLists(ArmResourceId.parse(idOf(stored.value())).orElseThrow(), appSettings, connectionStrings));
        return updated
            .map(stored -> configResponse(path, storesOf(id).configType(), stored.value()))
            .orElseGet(() -> armNotFound(appPath(id)));
    }

    /**
     * {@code appSettings} and {@code connectionStrings} sent inside a {@code siteConfig} (a site PUT or a
     * {@code config/web} PUT) are stored as the site's {@code config/appsettings} and {@code config/connectionstrings},
     * which is where Azure reads them back from; a list the request leaves out keeps what is stored.
     */
    private void storeSettingLists(ArmResourceId siteId, Object appSettings, Object connectionStrings) {
        if (appSettings instanceof List<?> settings) {
            putSiteConfig(siteId, "appsettings", appSettingsProperties(settings));
        }
        if (connectionStrings instanceof List<?> strings) {
            putSiteConfig(siteId, "connectionstrings", connectionStringProperties(strings));
        }
    }

    private static Response configResponse(String path, String configType, Map<String, Object> site) {
        return Response.ok(Map.of("id", path, "name", "web",
            "type", configType,
            "properties", ArmJson.cast(site.get("properties")).get("siteConfig"))).build();
    }

    // ── Site config other than web (appsettings, azurestorageaccounts, logs, ...) ─────

    /**
     * {@code sites/{name}/config/{configName}}: stored ARM documents with no runtime behind them, served with the
     * methods the API defines for each ({@link #SITE_CONFIGS}); another method answers 405. A PUT replaces the
     * config's {@code properties} whole, as in Azure; a GET where the API has one, or the {@code .../list} action,
     * reads it back. A config never written reads back with empty {@code properties}, as Azure answers its defaults.
     * A config name or a {@code /list} the API does not define, or a site that does not exist, answers ARM 404. A
     * slot has the same documents, but for {@code slotConfigNames}, which belongs to the site and names the settings
     * that stay in every slot.
     */
    private Response handleSiteConfig(AzureRequest req, String method, ArmResourceId siteId, String requestedName,
                                      boolean listAction) {
        if (PUBLISHING_CREDENTIALS.equalsIgnoreCase(requestedName)) {
            return listPublishingCredentials(method, siteId, listAction, webSuffix(req));
        }
        SiteConfigOps ops = SITE_CONFIGS.get(requestedName.toLowerCase(Locale.ROOT));
        if (ops == null || (listAction && ops.listMethod() == null)
                || (isSlot(siteId) && SLOT_CONFIG_NAMES.equals(ops.name()))) {
            return armNotFound(appPath(siteId) + "/config/" + requestedName + (listAction ? "/list" : ""));
        }
        if (app(siteId).isEmpty()) {
            return armNotFound(appPath(siteId));
        }
        ArmResourceId id = siteConfigId(siteId, ops.name());
        if (listAction) {
            if (!ops.listMethod().equals(method)) {
                return Response.status(405).build();
            }
            if (ops.notFoundUntilSet() && storesOf(siteId).configs().get(id).isEmpty()) {
                return armNotFound(appPath(siteId) + "/config/" + ops.name());
            }
            return Response.ok(readSiteConfig(id, ops.name())).build();
        }
        return switch (method) {
            case "PUT" -> writeSiteConfig(req, siteId, id, ops.name());
            case "GET" -> ops.get() ? Response.ok(readSiteConfig(id, ops.name())).build()
                : Response.status(405).build();
            case "DELETE" -> {
                if (!ops.delete()) {
                    yield Response.status(405).build();
                }
                storesOf(siteId).configs().delete(id);
                yield Response.ok().build();
            }
            default -> Response.status(405).build();
        };
    }

    /** Holds {@link #siteWrites}, so a site DELETE cannot remove the site between the check and the write. */
    private Response writeSiteConfig(AzureRequest req, ArmResourceId siteId, ArmResourceId id, String configName) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Map<String, Object> properties = body.get("properties") instanceof Map<?, ?> requested
            ? ArmJson.cast(requested) : Map.of();
        synchronized (siteWrites) {
            if (app(siteId).isEmpty()) {
                return armNotFound(appPath(siteId));
            }
            Map<String, Object> written = storesOf(siteId).configs().createOrUpdate(id,
                existing -> siteConfigDocument(id.id(), storesOf(siteId).configType(), configName, properties))
                .stored().value();
            return Response.ok(written).build();
        }
    }

    /**
     * The site's deployment credentials, the {@code $sitename} user azurerm reads into {@code site_credential}, or a
     * slot's, the {@code $sitename__slotname} user. They are generated on the first list and kept, so every read
     * returns the same pair until the site or the slot is deleted.
     */
    private Response listPublishingCredentials(String method, ArmResourceId siteId, boolean listAction,
                                               String webSuffix) {
        if (!listAction) {
            return armNotFound(appPath(siteId) + "/config/" + PUBLISHING_CREDENTIALS);
        }
        if (!"POST".equals(method)) {
            return app(siteId).isPresent() ? Response.status(405).build() : armNotFound(appPath(siteId));
        }
        return publishingCredentials(siteId, webSuffix)
            .map(credentials -> Response.ok(credentials).build())
            .orElseGet(() -> armNotFound(appPath(siteId)));
    }

    /**
     * The site's or the slot's publishing credentials document, created on the first read; empty when it does not
     * exist.
     */
    private Optional<Map<String, Object>> publishingCredentials(ArmResourceId siteId, String webSuffix) {
        synchronized (siteWrites) {
            Optional<Stored<Map<String, Object>>> site = app(siteId);
            if (site.isEmpty()) {
                return Optional.empty();
            }
            String userName = "$" + nameOf(site.get().value()).replace("/", "__");
            String hostLabel = hostLabel(site.get().value());
            String type = storesOf(siteId).type() + "/" + PUBLISHING_CREDENTIALS;
            ArmResourceId id = siteConfigId(siteId, PUBLISHING_CREDENTIALS);
            return Optional.of(storesOf(siteId).configs().createOrUpdate(id,
                existing -> existing.orElseGet(() ->
                    publishingCredentialsDocument(id.id(), type, userName, hostLabel, webSuffix)))
                .stored().value());
        }
    }

    private static Map<String, Object> publishingCredentialsDocument(String id, String type, String userName,
                                                                     String hostLabel, String webSuffix) {
        String password = generatePassword();
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("name", userName);
        properties.put("publishingUserName", userName);
        properties.put("publishingPassword", password);
        properties.put("scmUri", "https://" + userName + ":" + password + "@" + hostLabel + ".scm." + webSuffix);

        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id);
        resource.put("name", PUBLISHING_CREDENTIALS);
        resource.put("type", type);
        resource.put("properties", properties);
        return resource;
    }

    private static String generatePassword() {
        // A SecureRandom per call, not a static field: a native image would otherwise build it into the image heap.
        SecureRandom random = new SecureRandom();
        StringBuilder password = new StringBuilder(60);
        for (int i = 0; i < 60; i++) {
            password.append(ALNUM.charAt(random.nextInt(ALNUM.length())));
        }
        return password.toString();
    }

    private static Map.Entry<String, SiteConfigOps> siteConfig(String name, boolean get, boolean delete,
                                                               String listMethod, boolean notFoundUntilSet) {
        return Map.entry(name.toLowerCase(Locale.ROOT),
            new SiteConfigOps(name, get, delete, listMethod, notFoundUntilSet));
    }

    // ── Basic publishing credentials policies (ftp, scm) ────────────────────

    /**
     * {@code sites/{name}/basicPublishingCredentialsPolicies[/{ftp|scm}]}: whether FTP and SCM basic auth are allowed,
     * which azurerm reads into {@code ftp_publish_basic_authentication_enabled} and
     * {@code webdeploy_publish_basic_authentication_enabled}. A policy never written reads back {@code allow: true},
     * Azure's default for a new site; a PUT sets it. The collection only lists; another policy name answers ARM 404.
     * A slot has policies of its own.
     */
    private Response handlePublishingPolicy(AzureRequest req, String method, ArmResourceId siteId,
                                            String requestedPolicy) {
        if (app(siteId).isEmpty()) {
            return armNotFound(appPath(siteId));
        }
        if (requestedPolicy == null) {
            return "GET".equals(method)
                ? Response.ok(Map.of("value", List.of(readPublishingPolicy(siteId, "ftp"),
                    readPublishingPolicy(siteId, "scm")))).build()
                : Response.status(405).build();
        }
        String policy = PUBLISHING_POLICIES.get(requestedPolicy.toLowerCase(Locale.ROOT));
        if (policy == null) {
            return armNotFound(appPath(siteId) + "/basicPublishingCredentialsPolicies/" + requestedPolicy);
        }
        return switch (method) {
            case "GET" -> Response.ok(readPublishingPolicy(siteId, policy)).build();
            case "PUT" -> writePublishingPolicy(req, siteId, policy);
            default -> Response.status(405).build();
        };
    }

    private Response writePublishingPolicy(AzureRequest req, ArmResourceId siteId, String policy) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        Map<String, Object> properties = body.get("properties") instanceof Map<?, ?> requested
            ? ArmJson.cast(requested) : Map.of();
        boolean allow = !Boolean.FALSE.equals(properties.get("allow"));
        ArmResourceId id = publishingPolicyId(siteId, policy);
        synchronized (siteWrites) {
            if (app(siteId).isEmpty()) {
                return armNotFound(appPath(siteId));
            }
            Map<String, Object> written = storesOf(siteId).policies().createOrUpdate(id,
                existing -> publishingPolicyDocument(id.id(), policyType(siteId), policy, allow)).stored().value();
            return Response.ok(written).build();
        }
    }

    private Map<String, Object> readPublishingPolicy(ArmResourceId siteId, String policy) {
        ArmResourceId id = publishingPolicyId(siteId, policy);
        return storesOf(siteId).policies().get(id).map(Stored::value)
            .orElseGet(() -> publishingPolicyDocument(id.id(), policyType(siteId), policy, true));
    }

    private static ArmResourceId publishingPolicyId(ArmResourceId siteId, String policy) {
        return ArmResourceId.parse(siteId.id() + "/basicPublishingCredentialsPolicies/" + policy).orElseThrow();
    }

    private String policyType(ArmResourceId siteId) {
        return storesOf(siteId).type() + "/basicPublishingCredentialsPolicies";
    }

    private static Map<String, Object> publishingPolicyDocument(String id, String type, String policy,
                                                                boolean allow) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("allow", allow);
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id);
        resource.put("name", policy);
        resource.put("type", type);
        resource.put("properties", properties);
        return resource;
    }

    /**
     * A site PUT carries its app settings and connection strings in {@code siteConfig}, as name/value lists; Azure
     * keeps them as the site's {@code config/appsettings} and {@code config/connectionstrings}, which is where
     * azurerm reads them back, and does not return them in {@code siteConfig}. A PUT that sends no list leaves them as
     * they were.
     */
    private void putSiteConfig(ArmResourceId siteId, String configName, Map<String, Object> properties) {
        ArmResourceId id = siteConfigId(siteId, configName);
        storesOf(siteId).configs().createOrUpdate(id,
            existing -> siteConfigDocument(id.id(), storesOf(siteId).configType(), configName, properties));
    }

    private static Map<String, Object> appSettingsProperties(List<?> settings) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (Object setting : settings) {
            Map<String, Object> pair = ArmJson.cast(setting);
            if (pair.get("name") instanceof String name) {
                properties.put(name, pair.get("value"));
            }
        }
        return properties;
    }

    private static Map<String, Object> connectionStringProperties(List<?> strings) {
        Map<String, Object> properties = new LinkedHashMap<>();
        for (Object entry : strings) {
            Map<String, Object> connection = ArmJson.cast(entry);
            if (connection.get("name") instanceof String name) {
                Map<String, Object> value = new LinkedHashMap<>();
                value.put("value", connection.get("connectionString"));
                value.put("type", connection.getOrDefault("type", "Custom"));
                properties.put(name, value);
            }
        }
        return properties;
    }

    private static ArmResourceId siteConfigId(ArmResourceId siteId, String configName) {
        return ArmResourceId.parse(siteId.id() + "/config/" + configName).orElseThrow();
    }

    /**
     * The stored config, or Azure's defaults for one never written: every logging switch off for {@code logs}, which
     * azurerm reads as no {@code logs} block only when all four sections are present, and empty {@code properties} for
     * the others.
     */
    private Map<String, Object> readSiteConfig(ArmResourceId id, String configName) {
        AppStores stores = storesOf(id.parent());
        return stores.configs().get(id).map(Stored::value)
            .orElseGet(() -> siteConfigDocument(id.id(), stores.configType(), configName,
                "logs".equals(configName) ? defaultLogsProperties() : Map.of()));
    }

    private static Map<String, Object> defaultLogsProperties() {
        Map<String, Object> applicationLogs = new LinkedHashMap<>();
        applicationLogs.put("fileSystem", Map.of("level", "Off"));
        applicationLogs.put("azureTableStorage", Map.of("level", "Off"));
        applicationLogs.put("azureBlobStorage", Map.of("level", "Off"));
        Map<String, Object> httpLogs = new LinkedHashMap<>();
        httpLogs.put("fileSystem", Map.of("retentionInMb", 35, "enabled", false));
        httpLogs.put("azureBlobStorage", Map.of("enabled", false));
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("applicationLogs", applicationLogs);
        properties.put("httpLogs", httpLogs);
        properties.put("failedRequestsTracing", Map.of("enabled", false));
        properties.put("detailedErrorMessages", Map.of("enabled", false));
        return properties;
    }

    private static Map<String, Object> siteConfigDocument(String id, String type, String configName,
                                                          Map<String, Object> properties) {
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id);
        resource.put("name", configName);
        resource.put("type", type);
        resource.put("properties", new LinkedHashMap<>(properties));
        return resource;
    }

    private static Response invalidLinuxFxVersion(IllegalArgumentException e) {
        return Response.status(400).entity(Map.of("error", Map.of(
            "code", "InvalidLinuxFxVersion", "message", e.getMessage()))).build();
    }

    /**
     * Provisions the site's Function App for a code stack ({@code Python|3.12} and the like), whatever the site's
     * {@code kind}: a web app's code stack runs on its hostname too, once a package is deployed through its Kudu host.
     * A container site ({@code DOCKER|<image>}) has none: {@link WebSiteHostHandler} runs its image instead, and
     * neither has a web app whose stack no Function App runs ({@code DOTNETCORE|8.0}, {@code PHP|8.3}). A Function
     * App's stack is still checked, as is the {@code Stack|version} form of every stack.
     */
    private void syncFunctionApp(String siteName, String kind, String linuxFxVersion) {
        if (linuxFxVersion == null || linuxFxVersion.isBlank() || WebSiteContainer.isContainerSite(linuxFxVersion)) {
            return;
        }
        String runtime = FunctionRuntime.runtimeFromLinuxFxVersion(linuxFxVersion);
        if (!isFunctionApp(kind) && !FunctionRuntime.isSupported(runtime)) {
            return;
        }
        functionsHandler.upsertApp(DEFAULT_FUNCTIONS_ACCOUNT, siteName, runtime, linuxFxVersion, null);
    }

    /**
     * A PUT replaces the site, or the slot, whole, as in Azure: its tags (none when the PUT sends none), {@code kind}
     * and {@code identity}, and the {@code properties} it sends, such as {@code serverFarmId}, {@code httpsOnly} or
     * {@code virtualNetworkSubnetId}, which azurerm reads back. {@code state} and {@code defaultHostName} are Azure's
     * own, as is the {@code slotSwapStatus} of the last swap, which a PUT keeps; {@code siteConfig} is kept as sent,
     * since {@code config/web} reads it back.
     *
     * @param name      the resource's {@code name}: the site's, or {@code {site}/{slot}} for a slot
     * @param hostLabel the first label of its host names: the site's name, or {@code {site}-{slot}} for a slot
     */
    private static Map<String, Object> siteDocument(String id, String name, String hostLabel, String type,
                                                    String location, Map<String, Object> tags, String kind,
                                                    Map<String, Object> identity,
                                                    Map<String, Object> requestedProperties,
                                                    Map<String, Object> siteConfig, String webSuffix,
                                                    Map<String, Object> slotSwapStatus) {
        Map<String, Object> properties = new LinkedHashMap<>(requestedProperties);
        String hostName = hostLabel.toLowerCase(Locale.ROOT) + "." + webSuffix;
        String scmHostName = hostLabel.toLowerCase(Locale.ROOT) + ".scm." + webSuffix;
        properties.put("state", "Running");
        properties.putIfAbsent("enabled", true);
        properties.put("defaultHostName", hostLabel + "." + webSuffix);
        properties.put("hostNames", List.of(hostName));
        properties.put("enabledHostNames", List.of(hostName, scmHostName));
        // Clients find the Kudu host here: azurerm's zip deploy and az webapp deploy take the Repository entry.
        properties.put("hostNameSslStates", List.of(hostNameSslState(hostName, "Standard"),
            hostNameSslState(scmHostName, "Repository")));
        properties.put("siteConfig", new LinkedHashMap<>(siteConfig));
        properties.remove("slotSwapStatus");
        if (slotSwapStatus != null) {
            properties.put("slotSwapStatus", slotSwapStatus);
        }

        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id);
        resource.put("name", name);
        resource.put("type", type);
        resource.put("location", location);
        // Azure's kind for a Linux site created without one, as azurerm's linux_web_app creates its sites.
        resource.put("kind", kind != null ? kind : "app,linux");
        if (identity != null) {
            resource.put("identity", identity);
        }
        if (tags != null) {
            resource.put("tags", tags);
        }
        resource.put("properties", properties);
        return resource;
    }

    private static Map<String, Object> hostNameSslState(String hostName, String hostType) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put("name", hostName);
        state.put("sslState", "Disabled");
        state.put("hostType", hostType);
        return state;
    }

    /** Whether a site of {@code kind} is a Function App: azurerm and az send {@code functionapp,linux} for one. */
    static boolean isFunctionApp(String kind) {
        return kind != null && kind.toLowerCase(Locale.ROOT).contains("functionapp");
    }

    /** The site as stored, with {@code config} as its whole {@code siteConfig}. */
    private static Map<String, Object> withSiteConfig(Map<String, Object> site, Map<String, Object> config) {
        Map<String, Object> properties = new LinkedHashMap<>(ArmJson.cast(site.get("properties")));
        properties.put("siteConfig", new LinkedHashMap<>(config));
        Map<String, Object> resource = new LinkedHashMap<>(site);
        resource.put("properties", properties);
        return resource;
    }

    /**
     * The identity to store: null for none, else the sent one, with a {@code principalId} and {@code tenantId} for a
     * system-assigned identity, as Azure creates a service principal for it. A re-PUT keeps the principal the site was
     * given, so role assignments made to it stay valid.
     */
    private static Map<String, Object> siteIdentity(AzureRequest req, Object sent, Map<String, Object> existing) {
        if (!(sent instanceof Map<?, ?> requested)) {
            return null;
        }
        Map<String, Object> body = ArmJson.cast(requested);
        String type = ArmJson.string(body, "type", "None");
        if ("None".equalsIgnoreCase(type)) {
            return null;
        }
        Map<String, Object> identity = new LinkedHashMap<>(body);
        if (type.toLowerCase(Locale.ROOT).contains("systemassigned")) {
            identity.put("principalId", existing != null && existing.get("principalId") instanceof String principal
                ? principal : UUID.randomUUID().toString());
            if (req.scope() != null && req.scope().tenantId() != null) {
                identity.put("tenantId", req.scope().tenantId());
            }
        }
        return identity;
    }

    private static Map<String, Object> identityOf(Map<String, Object> document) {
        return document.get("identity") instanceof Map<?, ?> identity ? ArmJson.cast(identity) : null;
    }

    private static String nameOf(Map<String, Object> document) {
        return String.valueOf(document.get("name"));
    }

    // ── App Service plans (serverFarms) ─────────────────────────────────────

    private Response handleServerFarm(AzureRequest req, String method, ArmResourceId id) {
        return switch (method) {
            case "PUT"    -> createOrUpdateServerFarm(req, id);
            case "PATCH"  -> patchServerFarm(req, id);
            case "GET"    -> serverFarms.get(id)
                .map(stored -> Response.ok(stored.value()).build())
                .orElseGet(() -> armNotFound("serverFarms/" + id.name()));
            case "DELETE" -> {
                serverFarms.delete(id);
                yield Response.ok().build();
            }
            default       -> Response.status(405).build();
        };
    }

    private static ArmResourceId serverFarmId(String sub, String rg, String planName) {
        return ArmResourceId.parse("/subscriptions/" + sub + "/resourceGroups/" + rg + "/providers/" + SERVER_FARM_TYPE
            + "/" + planName).orElseThrow();
    }

    /** A collection path only lists: a write to it answers 405 rather than a list that looks like success. */
    private Response listServerFarms(String method, ArmScope scope) {
        if (!"GET".equals(method)) {
            return Response.status(405).build();
        }
        return Response.ok(Map.of("value", serverFarmDocuments(scope))).build();
    }

    private List<Map<String, Object>> serverFarmDocuments(ArmScope scope) {
        return serverFarms.list(scope).stream().map(Stored::value).toList();
    }

    /**
     * A PUT replaces the plan whole, as in Azure; a re-PUT keeps the id and name the plan was created with. The
     * request's {@code sku} and {@code properties} are echoed, so a client reads back the tier, worker count and
     * {@code reserved} (Linux) flag it sent.
     */
    private Response createOrUpdateServerFarm(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        String location = ArmJson.string(body, "location", defaults.defaultLocation(req.scope()));
        Map<String, Object> written = serverFarms.createOrUpdate(id, existing -> serverFarmDocument(
            existing.map(WebArmService::idOf).orElse(id.id()),
            existing.map(WebArmService::nameOf).orElse(id.name()), location, body)).stored().value();
        LOG.infov("ARM: created App Service plan {0}", written.get("name"));
        return Response.ok(written).build();
    }

    /**
     * A PATCH changes only what it sends, as Azure's {@code App Service Plans - Update} does: {@code sku},
     * {@code kind} and {@code tags} are replaced when present, {@code properties} are merged key by key. A PATCH of a
     * plan that does not exist answers ARM 404 rather than creating it.
     */
    private Response patchServerFarm(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyLenient(req);
        return serverFarms.update(id, existing -> patchedServerFarm(existing, body))
            .map(stored -> Response.ok(stored.value()).build())
            .orElseGet(() -> armNotFound("serverFarms/" + id.name()));
    }

    private static Map<String, Object> patchedServerFarm(Map<String, Object> existing, Map<String, Object> body) {
        Map<String, Object> resource = new LinkedHashMap<>(existing);
        for (String key : List.of("sku", "tags")) {
            if (body.get(key) instanceof Map<?, ?> value) {
                resource.put(key, ArmJson.cast(value));
            }
        }
        if (body.get("kind") instanceof String kind) {
            resource.put("kind", kind);
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        if (existing.get("properties") instanceof Map<?, ?> current) {
            properties.putAll(ArmJson.cast(current));
        }
        if (body.get("properties") instanceof Map<?, ?> requested) {
            properties.putAll(ArmJson.cast(requested));
        }
        properties.put("provisioningState", "Succeeded");
        properties.put("status", "Ready");
        resource.put("properties", properties);
        return resource;
    }

    private static Map<String, Object> serverFarmDocument(String id, String planName, String location,
                                                          Map<String, Object> body) {
        Map<String, Object> properties = new LinkedHashMap<>();
        if (body.get("properties") instanceof Map<?, ?> requested) {
            properties.putAll(ArmJson.cast(requested));
        }
        properties.put("provisioningState", "Succeeded");
        properties.put("status", "Ready");
        properties.putIfAbsent("reserved", false);
        properties.putIfAbsent("perSiteScaling", false);
        properties.putIfAbsent("zoneRedundant", false);
        properties.putIfAbsent("maximumElasticWorkerCount", 1);
        // Not tracked: a plan does not count the sites whose serverFarmId points at it.
        properties.putIfAbsent("numberOfSites", 0);

        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id);
        resource.put("name", planName);
        resource.put("type", SERVER_FARM_TYPE);
        resource.put("location", location);
        resource.put("kind", ArmJson.string(body, "kind",
            Boolean.TRUE.equals(properties.get("reserved")) ? "linux" : "app"));
        if (body.get("sku") instanceof Map<?, ?> sku) {
            resource.put("sku", ArmJson.cast(sku));
        }
        if (body.get("tags") instanceof Map<?, ?> tags) {
            resource.put("tags", ArmJson.cast(tags));
        }
        resource.put("properties", properties);
        return resource;
    }

    // ── StoreIndexSource ────────────────────────────────────────────

    /** The full documents, as ArmHandler listed its own sites before, and the slots, which ARM lists as resources. */
    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        List<Map<String, Object>> entries = new ArrayList<>(documents(scope));
        entries.addAll(slots.list(scope).stream().map(Stored::value).toList());
        entries.addAll(serverFarmDocuments(scope));
        return entries;
    }

    // ── GlobalNameSource ────────────────────────────────────────────────────

    /** Each site's name, and each slot's {@code {site}-{slot}} host name, which shares the sites' DNS namespace. */
    @Override
    public List<Claim> globalNames() {
        List<Claim> claims = new ArrayList<>();
        for (ArmResourceStore<Map<String, Object>> apps : List.of(sites, slots)) {
            apps.all().forEach(stored -> claims.add(new Claim(CloudSuffix.WEB, hostLabel(stored.value()), stored.id())));
        }
        return claims;
    }

    @Override
    public boolean holds(CloudSuffix suffix, String name, ArmResourceId owner) {
        return suffix == CloudSuffix.WEB
            && app(owner).filter(stored -> name.equalsIgnoreCase(hostLabel(stored.value()))).isPresent();
    }

    // ── Hosting ─────────────────────────────────────────────────────────────

    /**
     * The site that owns {@code siteName} in {@code cloud}, or the slot whose {@code {site}-{slot}} host name it is, as
     * {@link WebSiteHostHandler} hosts it; empty when none does. A site's {@code enabled: false} stops it, as in Azure.
     */
    Optional<HostedSite> hostedSite(CloudProfile cloud, String siteName) {
        return names.owner(cloud, CloudSuffix.WEB, siteName)
            .flatMap(this::app)
            .map(stored -> hostedSite(ArmResourceId.parse(idOf(stored.value())).orElseThrow(), stored.value()));
    }

    private HostedSite hostedSite(ArmResourceId id, Map<String, Object> site) {
        Map<String, Object> properties = ArmJson.cast(site.get("properties"));
        Map<String, Object> siteConfig = ArmJson.cast(properties.get("siteConfig"));
        Map<String, String> appSettings = new LinkedHashMap<>();
        storedProperties(id, "appsettings").forEach((name, value) ->
            appSettings.put(name, value == null ? "" : String.valueOf(value)));
        Map<String, HostedSite.ConnectionString> connectionStrings = new LinkedHashMap<>();
        storedProperties(id, "connectionstrings").forEach((name, value) -> {
            Map<String, Object> connection = value instanceof Map<?, ?> entry ? ArmJson.cast(entry) : Map.of();
            connectionStrings.put(name, new HostedSite.ConnectionString(
                ArmJson.string(connection, "value", ""), ArmJson.string(connection, "type", "Custom")));
        });
        String activeDeployment = deploymentRecords(id).stream()
            .filter(record -> record.get("status") instanceof Number status && status.intValue() == DEPLOY_SUCCESS)
            .map(record -> String.valueOf(record.get("id")))
            .findFirst()
            .orElse(null);
        return new HostedSite(id, hostLabel(site), String.valueOf(site.get("location")),
            !Boolean.FALSE.equals(properties.get("enabled")), Boolean.TRUE.equals(properties.get("httpsOnly")),
            isFunctionApp(ArmJson.string(site, "kind", null)),
            ArmJson.string(siteConfig, "linuxFxVersion", null), ArmJson.string(siteConfig, "appCommandLine", null),
            appSettings, connectionStrings, activeDeployment);
    }

    // ── Kudu ────────────────────────────────────────────────────────────────

    /**
     * The {@code $site} (or {@code $site__slot}) user name and password the app's Kudu host accepts in Basic auth, as
     * its publishing credentials list them, created on the first read; empty when the app does not exist.
     */
    Optional<Map.Entry<String, String>> kuduCredentials(ArmResourceId siteId, String webSuffix) {
        return publishingCredentials(siteId, webSuffix).map(document -> {
            Map<String, Object> properties = ArmJson.cast(document.get("properties"));
            return Map.entry(ArmJson.string(properties, "publishingUserName", ""),
                ArmJson.string(properties, "publishingPassword", ""));
        });
    }

    /** Whether the site's {@code scm} policy allows Basic auth to its Kudu host, which it does until set otherwise. */
    boolean scmBasicAuthAllowed(ArmResourceId siteId) {
        Map<String, Object> properties = ArmJson.cast(readPublishingPolicy(siteId, "scm").get("properties"));
        return !Boolean.FALSE.equals(properties.get("allow"));
    }

    /**
     * Records a Kudu deployment of the site, replacing the record of the same id; refused, returning false, when the
     * site no longer exists, so a deployment racing the site's DELETE leaves nothing behind.
     */
    boolean putDeployment(ArmResourceId siteId, Map<String, Object> record) {
        synchronized (siteWrites) {
            if (app(siteId).isEmpty()) {
                return false;
            }
            writeDeployment(siteId, record);
            return true;
        }
    }

    private void writeDeployment(ArmResourceId siteId, Map<String, Object> record) {
        ArmResourceId id = ArmResourceId.parse(siteId.id() + "/deployments/" + record.get("id")).orElseThrow();
        Map<String, Object> resource = new LinkedHashMap<>();
        resource.put("id", id.id());
        resource.put("name", String.valueOf(record.get("id")));
        resource.put("type", storesOf(siteId).type() + "/deployments");
        resource.put("properties", new LinkedHashMap<>(record));
        storesOf(siteId).deployments().createOrUpdate(id, existing -> resource);
    }

    /** The site's or the slot's Kudu deployment records, the most recently received first. */
    List<Map<String, Object>> deploymentRecords(ArmResourceId siteId) {
        return storesOf(siteId).deployments().under(siteId).stream()
            .map(stored -> stored.value().get("properties"))
            .filter(Map.class::isInstance)
            .<Map<String, Object>>map(ArmJson::cast)
            .sorted(Comparator.comparing((Map<String, Object> record) ->
                String.valueOf(record.get("received_time"))).reversed())
            .toList();
    }

    private Map<String, Object> storedProperties(ArmResourceId siteId, String configName) {
        return storesOf(siteId).configs().get(siteConfigId(siteId, configName))
            .map(stored -> stored.value().get("properties"))
            .filter(Map.class::isInstance)
            .map(ArmJson::cast)
            .orElseGet(Map::of);
    }

    @Override
    public void clear() {
        siteStores.clear();
        slotStores.clear();
        serverFarms.clear();
        packages.clear();
        // After the sites are gone: a request that held a site's lock through the sweep then finds no site to start.
        runtime.stopAll();
    }

    /** The cloud the request's subscription belongs to, as the routing filter resolved it; public without a scope. */
    private static CloudProfile cloud(AzureRequest req) {
        return req.scope() == null ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD) : req.scope().cloud();
    }

    /** The App Service DNS suffix of the request's cloud ({@code azurewebsites.net} in the public cloud). */
    private static String webSuffix(AzureRequest req) {
        return cloud(req).suffix(CloudSuffix.WEB)
            .or(() -> CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD).suffix(CloudSuffix.WEB))
            .orElseThrow();
    }

    private static Response armNotFound(String path) {
        return ArmErrors.notFound("Resource not found: " + path);
    }
}
