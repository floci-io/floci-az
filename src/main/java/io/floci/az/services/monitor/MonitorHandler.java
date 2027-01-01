package io.floci.az.services.monitor;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmProviderService;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.kql.KqlException;
import io.floci.az.core.kql.KqlTable;
import io.floci.az.core.kql.TypedKql;
import io.floci.az.services.monitor.MonitorModels.BillingFeatures;
import io.floci.az.services.monitor.MonitorModels.DeletedWorkspace;
import io.floci.az.services.monitor.MonitorModels.MonitorResource;
import io.floci.az.services.monitor.activitylog.ActivityLogEndpoint;
import io.floci.az.services.monitor.activitylog.ActivityLogEvent;
import io.floci.az.services.monitor.activitylog.ActivityLogScope;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import io.quarkus.runtime.configuration.MemorySize;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.Response;
import org.eclipse.microprofile.config.inject.ConfigProperty;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.DateTimeException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.GZIPInputStream;

@ApplicationScoped
public class MonitorHandler implements AzureServiceHandler, Resettable, ArmProviderService,
        StoreIndexSource {

    private static final Logger LOG = Logger.getLogger(MonitorHandler.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();

    private static final Pattern WORKSPACE_PATTERN = Pattern.compile(
        "subscriptions/([^/]+)/resourceGroups/([^/]+)/providers/Microsoft\\.OperationalInsights/workspaces/([^/?]+)", Pattern.CASE_INSENSITIVE);

    private static final Pattern WORKSPACE_KEYS_ACTION = Pattern.compile(
        "/workspaces/[^/]+/(sharedKeys|listKeys)$", Pattern.CASE_INSENSITIVE);

    private static final Pattern DCE_PATTERN = Pattern.compile(
        "subscriptions/([^/]+)/resourceGroups/([^/]+)/providers/Microsoft\\.Insights/dataCollectionEndpoints/([^/?]+)", Pattern.CASE_INSENSITIVE);

    private static final Pattern DCR_PATTERN = Pattern.compile(
        "subscriptions/([^/]+)/resourceGroups/([^/]+)/providers/Microsoft\\.Insights/dataCollectionRules/([^/?]+)", Pattern.CASE_INSENSITIVE);

    /**
     * An Application Insights component ({@code Components_*}), or its billing features with
     * {@code /currentbillingfeatures} ({@code ComponentCurrentBillingFeatures_*}): group 1 the component's path,
     * group 2 the billing features segment. Any other path under a component answers 404.
     */
    private static final Pattern COMPONENT_PATTERN = Pattern.compile(
        "(subscriptions/[^/]+/resourceGroups/[^/]+/providers/Microsoft\\.Insights/components/[^/?]+)"
            + "(/currentbillingfeatures)?/?(?:\\?.*)?",
        Pattern.CASE_INSENSITIVE);

    /**
     * The workspaces, data collection endpoints and rules, components, metric alerts, action groups and Log Analytics
     * solutions a resource group or subscription lists.
     */
    private static final Pattern COLLECTION_PATTERN = Pattern.compile(
        "subscriptions/([^/]+)(?:/resourceGroups/([^/]+))?/providers/"
            + "(Microsoft\\.OperationalInsights/workspaces|Microsoft\\.Insights/dataCollectionEndpoints"
            + "|Microsoft\\.Insights/dataCollectionRules|Microsoft\\.Insights/components"
            + "|Microsoft\\.Insights/metricAlerts|Microsoft\\.Insights/actionGroups"
            + "|Microsoft\\.OperationsManagement/solutions)/?(?:\\?.*)?",
        Pattern.CASE_INSENSITIVE);

    /** {@code DeletedWorkspaces_List} and {@code DeletedWorkspaces_ListByResourceGroup}. */
    private static final Pattern DELETED_WORKSPACES_PATTERN = Pattern.compile(
        "subscriptions/([^/]+)(?:/resourceGroups/([^/]+))?/providers/Microsoft\\.OperationalInsights/deletedWorkspaces/?"
            + "(?:\\?.*)?",
        Pattern.CASE_INSENSITIVE);

    static final String WORKSPACE_TYPE = "Microsoft.OperationalInsights/workspaces";

    /** The type path of a deleted workspace's record key: the workspace id with this type for its own. */
    static final String DELETED_WORKSPACE_TYPE = "Microsoft.OperationalInsights/deletedWorkspaces";

    /** How long a workspace deleted without {@code force} stays recoverable (the {@code Workspaces_Delete} doc). */
    static final Duration SOFT_DELETE_RETENTION = Duration.ofDays(14);
    static final String DCE_TYPE = "Microsoft.Insights/dataCollectionEndpoints";
    static final String DCR_TYPE = "Microsoft.Insights/dataCollectionRules";
    static final String COMPONENT_TYPE = "Microsoft.Insights/components";

    /** The type path of a component's billing features record key: the component id with this segment appended. */
    static final String BILLING_FEATURES_TYPE = "Microsoft.Insights/components/currentbillingfeatures";
    private static final String BILLING_FEATURES = "currentbillingfeatures";

    /**
     * Before the stores, the handler kept lookups from a workspace's customerId and a rule's immutableId to their
     * keys. Nothing reads them now; deleting the resource removes its old lookup with it.
     */
    private static final String LEGACY_WORKSPACE_LOOKUP = "workspaceId/";
    private static final String LEGACY_RULE_LOOKUP = "dcrId/";

    /**
     * The {@code monitor} backend holds the ARM resources, each type in its own store over canonical keys, and the
     * ingested log records under {@code {customerId}/{stream}/{time}/{uuid}}. Before the stores, the resources were
     * kept under {@code workspace/}, {@code dce/} and {@code dcr/} plus the raw-case {@code sub/rg/name}, and under
     * {@code diag/} plus the lowercased resource URI and setting name; those entries are read as they are and move to
     * their canonical key on their next write.
     */
    private final StorageBackend<String, StoredObject> store;
    private final ArmResourceStore<MonitorResource> workspaces;
    private final ArmResourceStore<DeletedWorkspace> deletedWorkspaces;
    private final ArmResourceStore<MonitorResource> endpoints;
    private final ArmResourceStore<MonitorResource> rules;
    private final ArmResourceStore<MonitorResource> diagnosticSettings;
    private final ArmResourceStore<Map<String, Object>> components;
    private final ArmResourceStore<BillingFeatures> billingFeatures;
    private final MonitorMetricAlerts metricAlerts;
    private final MonitorActionGroups actionGroups;
    private final MonitorSolutions solutions;

    /**
     * Held by a component PUT and DELETE and by a billing features PUT. A billing PUT checks that its component
     * exists and writes in one hold, so a DELETE between the two cannot leave billing features without a component,
     * which a component created again under the same name would then answer with instead of the defaults.
     */
    private final Object componentWrites = new Object();
    private final EmulatorConfig config;
    private final long maxDecodedBodyBytes;
    /**
     * Rule ids by immutableId and workspace ids by customerId, the names the ingestion and query URLs carry. Built
     * from the stores on first use, so they cover what an earlier run wrote, and kept on every write after that, so
     * neither path walks the backend, which also holds every ingested record. Null until first needed.
     */
    private Map<String, ArmResourceId> rulesByImmutableId;
    private Map<String, ArmResourceId> workspacesByCustomerId;

    private final ActivityLogEndpoint activityLog;
    private final ActivityLogExport export;
    private final ActivityLogStorageExport storageExport;
    /** Diagnostic settings by the canonical key of their scope; null until first needed, and after a write. */
    private Map<String, List<MonitorResource>> settingsByScope;
    private final Object settingsByScopeLock = new Object();
    private final CloudDefaults defaults;

    @Inject
    public MonitorHandler(StorageFactory factory, EmulatorConfig config,
                          @ConfigProperty(name = "quarkus.http.limits.max-body-size", defaultValue = "2G")
                          MemorySize maxBodySize,
                          CloudDefaults defaults, ActivityLogEndpoint activityLog, ActivityLogExport export,
                          ActivityLogStorageExport storageExport) {
        this.export = export;
        this.storageExport = storageExport;
        this.defaults = defaults;
        this.activityLog = activityLog;
        this.store = factory.create("monitor");
        this.workspaces = ArmResourceStore.create(factory, "monitor", WORKSPACE_TYPE, MonitorResource.class,
            MonitorResource::id, key -> key.startsWith("workspace/"));
        this.deletedWorkspaces = ArmResourceStore.create(factory, "monitor", DELETED_WORKSPACE_TYPE,
            DeletedWorkspace.class, DeletedWorkspace::id, key -> false);
        this.endpoints = ArmResourceStore.create(factory, "monitor", DCE_TYPE, MonitorResource.class,
            MonitorResource::id, key -> key.startsWith("dce/"));
        this.rules = ArmResourceStore.create(factory, "monitor", DCR_TYPE, MonitorResource.class,
            MonitorResource::id, key -> key.startsWith("dcr/"));
        this.diagnosticSettings = ArmResourceStore.create(factory, "monitor", DiagnosticSettings.TYPE,
            MonitorResource.class, MonitorResource::id, key -> key.startsWith("diag/"));
        this.components = ArmResourceStore.create(factory, "monitor", COMPONENT_TYPE, documentType(),
            document -> String.valueOf(document.get("id")), key -> false);
        this.billingFeatures = ArmResourceStore.create(factory, "monitor", BILLING_FEATURES_TYPE,
            BillingFeatures.class, BillingFeatures::id, key -> false);
        this.metricAlerts = new MonitorMetricAlerts(factory);
        this.actionGroups = new MonitorActionGroups(factory);
        this.solutions = new MonitorSolutions(factory, config,
            id -> workspaces.get(id).map(ArmResourceStore.Stored::value));
        this.config = config;
        this.maxDecodedBodyBytes = maxBodySize.asLongValue();
    }

    @Override
    public String getServiceType() {
        return "monitor";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().monitor().enabled();
    }

    @Override
    public Response handle(AzureRequest request) {
        String path = request.resourcePath();
        String method = request.method().toUpperCase();

        LOG.debugf("MonitorHandler %s /%s", method, path);

        if (path.startsWith("dataCollectionRules/")) {
            return handleIngestion(request);
        } else if (path.startsWith("v1/workspaces/")) {
            return handleQuery(request);
        }

        Optional<ActivityLogScope> activityLogScope = ActivityLogScope.outsideSubscriptions(path);
        if (activityLogScope.isPresent()) {
            if (!config.services().monitor().activityLog().enabled()) {
                return Response.status(404).entity("Provider resource not found").build();
            }
            return activityLog.list(request, activityLogScope.get());
        }

        // ARM-plane calls routed via AzureRoutingFilter with serviceType=monitor
        if (isDiagnosticSettingsPath(path)) {
            return handleDiagnosticSettingsArm(request, path, method.toUpperCase());
        }

        return Response.status(404).entity("Not Found").build();
    }

    @Override
    public Set<String> providerNamespaces() {
        return Set.of("Microsoft.OperationalInsights", "Microsoft.Insights", MonitorSolutions.NAMESPACE);
    }

    /**
     * Its subscription-wide workspace, data collection endpoint and rule lists, the Activity Log, and a
     * subscription's diagnostic settings.
     */
    @Override
    public boolean servesSubscriptionPaths() {
        return true;
    }

    @Override
    public Response handleArm(AzureRequest req, String path, String method, String sub) {
        LOG.debugf("MonitorHandler ARM-plane %s /%s", method, path);

        if (ActivityLogEndpoint.matches(path)) {
            if (!config.services().monitor().activityLog().enabled()) {
                return Response.status(404).entity("Provider resource not found").build();
            }
            return activityLog.list(req, ActivityLogScope.subscription(sub));
        }
        Matcher collection = COLLECTION_PATTERN.matcher(path);
        if (collection.matches()) {
            return "GET".equals(method)
                ? listCollection(collection.group(3), new ArmScope(collection.group(1), collection.group(2)))
                : Response.status(405).build();
        }
        // azurerm reads this list before every workspace create, and only acts on an LACluster sku.
        Matcher deletedList = DELETED_WORKSPACES_PATTERN.matcher(path);
        if (deletedList.matches()) {
            return "GET".equals(method)
                ? Response.ok(Map.of("value", listDeletedWorkspaces(new ArmScope(deletedList.group(1),
                    deletedList.group(2))))).type(MediaType.APPLICATION_JSON).build()
                : Response.status(405).build();
        }
        // Every workspace, endpoint and rule lives in a resource group: a subscription-level path only lists.
        if (req.scope() != null && req.scope().resourceGroup() == null && !isDiagnosticSettingsPath(path)) {
            return ArmErrors.notFound("Resource not found: " + path);
        }
        if (ArmPaths.hasProviderType(path, "Microsoft.OperationalInsights", "workspaces")) {
            return handleWorkspaceArm(req, path, method);
        } else if (ArmPaths.hasProviderType(path, "Microsoft.Insights", "dataCollectionEndpoints")) {
            return handleDceArm(req, path, method);
        } else if (ArmPaths.hasProviderType(path, "Microsoft.Insights", "dataCollectionRules")) {
            return handleDcrArm(req, path, method);
        } else if (ArmPaths.hasProviderType(path, "Microsoft.Insights", "components")) {
            return handleComponentArm(req, path, method);
        } else if (ArmPaths.hasProviderType(path, "Microsoft.Insights", "metricAlerts")) {
            return metricAlerts.handle(req, path, method);
        } else if (ArmPaths.hasProviderType(path, "Microsoft.Insights", "actionGroups")) {
            return actionGroups.handle(req, path, method);
        } else if (ArmPaths.hasProviderType(path, MonitorSolutions.NAMESPACE, "solutions")) {
            return solutions.handle(req, path, method);
        } else if (isDiagnosticSettingsPath(path)) {
            return handleDiagnosticSettingsArm(req, path, method.toUpperCase());
        }
        return ArmErrors.notFound("Resource not found: " + path);
    }

    /**
     * The workspaces, data collection endpoints, rules, components, metric alerts, action groups or Log Analytics
     * solutions in a resource group, or a whole subscription.
     */
    private Response listCollection(String type, ArmScope scope) {
        List<?> value;
        if (COMPONENT_TYPE.equalsIgnoreCase(type)) {
            value = components.list(scope).stream().map(ArmResourceStore.Stored::value).toList();
        } else if (MonitorMetricAlerts.TYPE.equalsIgnoreCase(type)) {
            value = metricAlerts.list(scope);
        } else if (MonitorActionGroups.TYPE.equalsIgnoreCase(type)) {
            value = actionGroups.list(scope);
        } else if (MonitorSolutions.TYPE.equalsIgnoreCase(type)) {
            value = solutions.list(scope);
        } else {
            value = storeOf(type).list(scope).stream().map(ArmResourceStore.Stored::value).toList();
        }
        return Response.ok(Map.of("value", value)).type(MediaType.APPLICATION_JSON).build();
    }

    private ArmResourceStore<MonitorResource> storeOf(String type) {
        if (WORKSPACE_TYPE.equalsIgnoreCase(type)) {
            return workspaces;
        }
        return DCE_TYPE.equalsIgnoreCase(type) ? endpoints : rules;
    }


    @Override
    public boolean indexEnabled() {
        return config.services().monitor().enabled();
    }

    @Override
    public boolean armEnabled() {
        return config.services().monitor().enabled();
    }

    /** ARM's {@code 404 ResourceNotFound} for a missing workspace, endpoint or rule, with Azure's message. */
    private static Response resourceNotFound(ArmResourceId id, String type) {
        return ArmErrors.notFound("The Resource '" + type + "/" + id.name() + "' under resource group '"
            + id.resourceGroup() + "' was not found. For more details please go to https://aka.ms/ARMResourceNotFoundFix");
    }

    /** Joined the index with the resource-group cascade; listed only under {@code resource-group-delete}. */
    @Override
    public boolean inDefaultListing() {
        return false;
    }

    /**
     * Workspaces, data collection endpoints and rules, components, metric alerts, action groups and Log Analytics
     * solutions in a subscription, or in one of its resource groups. Diagnostic settings are extension resources and are not listed.
     */
    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        Stream<Map<String, Object>> monitorResources = Stream.of(workspaces, endpoints, rules)
                .flatMap(resources -> resources.list(scope).stream())
                .map(ArmResourceStore.Stored::value)
                .map(resource -> ArmResources.indexEntry(resource.id(), resource.name(), resource.type(),
                    resource.location(), null));
        Stream<Map<String, Object>> componentEntries = components.list(scope).stream()
                .map(ArmResourceStore.Stored::value)
                .map(ArmResources::indexEntry);
        return Stream.of(monitorResources, componentEntries, metricAlerts.indexEntries(scope).stream(),
                actionGroups.indexEntries(scope).stream(), solutions.indexEntries(scope).stream())
            .flatMap(entries -> entries)
            .toList();
    }

    /**
     * Returns true when the path addresses Azure diagnostic settings or their categories, extension resources of a
     * resource or a subscription ({@code /providers/microsoft.insights/diagnosticSettings[/{name}]},
     * {@code .../diagnosticSettingsCategories}). The check is case-insensitive to match both the az CLI and SDKs.
     */
    public static boolean isDiagnosticSettingsPath(String path) {
        return DiagnosticSettings.matches(path);
    }

    /** The id of the resource {@code matched} addresses: the matched part of the path, in the client's casing. */
    private static ArmResourceId resourceId(String matched) {
        return ArmResourceId.parse("/" + matched).orElseThrow();
    }

    @SuppressWarnings("unchecked")
    private static Class<Map<String, Object>> documentType() {
        return (Class<Map<String, Object>>) (Class<?>) Map.class;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> bodyProperties(Map<String, Object> body) {
        return body.get("properties") instanceof Map<?, ?> props
            ? new LinkedHashMap<>((Map<String, Object>) props) : new LinkedHashMap<>();
    }

    /** The tags a PUT carries, or null when it carries none: a PUT replaces the resource, so they are then cleared. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> bodyTags(Map<String, Object> body) {
        return body.get("tags") instanceof Map<?, ?> tags ? new LinkedHashMap<>((Map<String, Object>) tags) : null;
    }

    private static String bodyLocation(Map<String, Object> body, String defaultLocation) {
        return (String) body.getOrDefault("location", defaultLocation);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    // -------------------------------------------------------------------------
    // Workspace ARM CRUD
    // -------------------------------------------------------------------------

    private Response handleWorkspaceArm(AzureRequest req, String path, String method) {
        Matcher m = WORKSPACE_PATTERN.matcher(path);
        if (!m.find()) {
            return Response.status(400).entity("Invalid workspace path").build();
        }
        ArmResourceId id = resourceId(m.group(0));

        if (WORKSPACE_KEYS_ACTION.matcher(path).find()) {
            return "POST".equals(method) ? sharedKeys(id) : Response.status(405).build();
        }

        if ("PUT".equals(method)) {
            Map<String, Object> body = parseBody(req);
            Map<String, Object> props = bodyProperties(body);
            MonitorResource workspace;
            synchronized (this) {
                Optional<MonitorResource> recovered = workspaces.get(id).isEmpty()
                    ? recoverDeletedWorkspace(id) : Optional.empty();
                workspace = workspaces.createOrUpdate(id, stored -> {
                    Optional<MonitorResource> existing = stored.or(() -> recovered);
                    // customerId is read-only: Azure generates it, so one the request sends is ignored, and a
                    // redeploy or a recovery keeps the one the workspace was created with
                    String customerId = existing.map(ws -> ws.property("customerId"))
                        .filter(existingId -> !isBlank(existingId))
                        .orElseGet(() -> UUID.randomUUID().toString());
                    Map<String, Object> newProps = new LinkedHashMap<>(props);
                    newProps.put("provisioningState", "Succeeded");
                    newProps.put("customerId", customerId);
                    return new MonitorResource(existing.map(MonitorResource::id).orElse(id.id()),
                        existing.map(MonitorResource::name).orElse(id.name()), WORKSPACE_TYPE, bodyLocation(body, defaults.defaultLocation(req.scope())),
                        bodyTags(body), newProps);
                }).stored().value();
                workspaceIndex().put(workspace.property("customerId"), id);
            }
            return Response.status(201).entity(workspace).type(MediaType.APPLICATION_JSON).build();
        } else if ("GET".equals(method)) {
            Optional<ArmResourceStore.Stored<MonitorResource>> workspace = workspaces.get(id);
            if (workspace.isEmpty()) {
                return resourceNotFound(id, WORKSPACE_TYPE);
            }
            return Response.ok(workspace.get().value()).type(MediaType.APPLICATION_JSON).build();
        } else if ("DELETE".equals(method)) {
            boolean force = isForce(req);
            synchronized (this) {
                workspaces.delete(id).map(ArmResourceStore.Stored::value).ifPresent(workspace -> {
                    String customerId = workspace.property("customerId");
                    if (customerId != null) {
                        workspaceIndex().remove(customerId);
                        store.delete(LEGACY_WORKSPACE_LOOKUP + customerId);
                    }
                    if (!force) {
                        deletedWorkspaces.put(new DeletedWorkspace(deletedWorkspaceId(id).id(), Instant.now(),
                            workspace));
                        LOG.infov("Monitor: workspace {0} is soft-deleted", workspace.name());
                    }
                });
            }
            return Response.ok().build();
        }
        return Response.status(405).build();
    }

    /**
     * {@code Workspaces_Delete}'s {@code force}: true removes the workspace and releases its name; otherwise it stays
     * recoverable for {@link #SOFT_DELETE_RETENTION}. A resource-group delete sends no flag, and soft-deletes.
     */
    private static boolean isForce(AzureRequest req) {
        if (req.queryParams() == null) {
            return false;
        }
        return req.queryParams().entrySet().stream()
            .anyMatch(entry -> "force".equalsIgnoreCase(entry.getKey()) && "true".equalsIgnoreCase(entry.getValue()));
    }

    /** The record key of the deleted workspace {@code id}: the same path with {@code deletedWorkspaces}. */
    private static ArmResourceId deletedWorkspaceId(ArmResourceId id) {
        return ArmResourceId.parse("/subscriptions/" + id.subscriptionId() + "/resourceGroups/" + id.resourceGroup()
            + "/providers/" + DELETED_WORKSPACE_TYPE + "/" + id.name()).orElseThrow();
    }

    /** {@code DeletedWorkspaces_List} and {@code _ListByResourceGroup}: the workspaces still recoverable. */
    private List<MonitorResource> listDeletedWorkspaces(ArmScope scope) {
        dropExpiredDeletedWorkspaces();
        return deletedWorkspaces.list(scope).stream().map(stored -> stored.value().workspace()).toList();
    }

    /**
     * Takes the deleted workspace {@code id} out of the deleted records, for a PUT that recreates it: "To recover the
     * workspace, create it again with the same name, in the same subscription, resource group and location."
     */
    private Optional<MonitorResource> recoverDeletedWorkspace(ArmResourceId id) {
        dropExpiredDeletedWorkspaces();
        Optional<MonitorResource> recovered = deletedWorkspaces.delete(deletedWorkspaceId(id))
            .map(stored -> stored.value().workspace());
        recovered.ifPresent(workspace -> LOG.infov("Monitor: workspace {0} is recovered", workspace.name()));
        return recovered;
    }

    private void dropExpiredDeletedWorkspaces() {
        Instant cutoff = Instant.now().minus(SOFT_DELETE_RETENTION);
        deletedWorkspaces.deleteIf(deleted -> deleted.deletedAt().isBefore(cutoff));
    }

    /** The workspace's shared keys, derived from its customer id so they hold for the workspace's life. */
    private Response sharedKeys(ArmResourceId id) {
        Optional<ArmResourceStore.Stored<MonitorResource>> workspace = workspaces.get(id);
        if (workspace.isEmpty()) {
            return resourceNotFound(id, WORKSPACE_TYPE);
        }
        String customerId = workspace.get().value().property("customerId");
        Map<String, Object> keys = new LinkedHashMap<>();
        keys.put("primarySharedKey", sharedKey("primary", customerId));
        keys.put("secondarySharedKey", sharedKey("secondary", customerId));
        return Response.ok(keys).type(MediaType.APPLICATION_JSON).build();
    }

    private static String sharedKey(String slot, String customerId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-512")
                .digest((slot + ":" + customerId).getBytes(StandardCharsets.UTF_8));
            return Base64.getEncoder().encodeToString(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-512 unavailable", e);
        }
    }

    // -------------------------------------------------------------------------
    // Data Collection Endpoints (DCE) ARM CRUD
    // -------------------------------------------------------------------------

    private Response handleDceArm(AzureRequest req, String path, String method) {
        Matcher m = DCE_PATTERN.matcher(path);
        if (!m.find()) {
            return Response.status(400).entity("Invalid DCE path").build();
        }
        ArmResourceId id = resourceId(m.group(0));

        if ("PUT".equals(method)) {
            Map<String, Object> body = parseBody(req);
            String ingestUrl = config.effectiveBaseUrl();
            MonitorResource dce = endpoints.createOrUpdate(id, existing -> {
                Map<String, Object> props = new LinkedHashMap<>();
                props.put("provisioningState", "Succeeded");
                props.put("logsIngestion", Map.of("endpoint", ingestUrl));
                props.put("configurationAccess", Map.of("endpoint", ingestUrl));
                return new MonitorResource(existing.map(MonitorResource::id).orElse(id.id()),
                    existing.map(MonitorResource::name).orElse(id.name()), DCE_TYPE, bodyLocation(body, defaults.defaultLocation(req.scope())),
                    bodyTags(body), props);
            }).stored().value();
            return Response.status(201).entity(dce).type(MediaType.APPLICATION_JSON).build();
        } else if ("GET".equals(method)) {
            Optional<ArmResourceStore.Stored<MonitorResource>> dce = endpoints.get(id);
            if (dce.isEmpty()) {
                return resourceNotFound(id, DCE_TYPE);
            }
            return Response.ok(dce.get().value()).type(MediaType.APPLICATION_JSON).build();
        } else if ("DELETE".equals(method)) {
            endpoints.delete(id);
            return Response.ok().build();
        }
        return Response.status(405).build();
    }

    // -------------------------------------------------------------------------
    // Application Insights components ARM CRUD
    // -------------------------------------------------------------------------

    /**
     * {@code Microsoft.Insights/components/{name}}: an Application Insights component as an ARM document, with no
     * telemetry behind it. A PUT replaces the component's {@code kind}, {@code tags} and writable {@code properties}
     * with the ones it sends, and adds the read-only ones Azure fills in. {@code AppId}, {@code InstrumentationKey} and
     * {@code CreationDate} are generated by the first PUT and kept by every later one. PATCH replaces the tags only
     * ({@code Components_UpdateTags}). {@code .../currentbillingfeatures} is the component's billing features.
     */
    private Response handleComponentArm(AzureRequest req, String path, String method) {
        Matcher m = COMPONENT_PATTERN.matcher(path);
        if (!m.matches()) {
            return ArmErrors.notFound("Resource not found: " + path);
        }
        ArmResourceId id = resourceId(m.group(1));
        if (m.group(2) != null) {
            return handleBillingFeatures(req, method, id);
        }

        if ("PUT".equals(method)) {
            Map<String, Object> body = parseBody(req);
            Map<String, Object> component;
            synchronized (componentWrites) {
                component = components.createOrUpdate(id,
                    existing -> componentDocument(req, id, body, existing.orElse(null))).stored().value();
            }
            return Response.ok(component).type(MediaType.APPLICATION_JSON).build();
        } else if ("GET".equals(method)) {
            return components.get(id)
                .map(component -> Response.ok(component.value()).type(MediaType.APPLICATION_JSON).build())
                .orElseGet(() -> resourceNotFound(id, COMPONENT_TYPE));
        } else if ("PATCH".equals(method)) {
            Map<String, Object> body = parseBody(req);
            return components.update(id, existing -> withTags(existing, bodyTags(body)))
                .map(component -> Response.ok(component.value()).type(MediaType.APPLICATION_JSON).build())
                .orElseGet(() -> resourceNotFound(id, COMPONENT_TYPE));
        } else if ("DELETE".equals(method)) {
            synchronized (componentWrites) {
                if (components.delete(id).isEmpty()) {
                    return Response.noContent().build();
                }
                billingFeatures.delete(billingFeaturesId(id));
            }
            return Response.ok().build();
        }
        return Response.status(405).build();
    }

    /**
     * The component a PUT stores. The writable properties are the request's, with the defaults the 2020-02-02 API
     * gives ({@code Application_Type: web}, {@code Flow_Type: Bluefield}, {@code Request_Source: rest},
     * {@code IngestionMode: LogAnalytics}, public network access {@code Enabled}) and the 90-day retention Azure
     * answers with when none is sent. {@code ConnectionString} carries the instrumentation key and application id
     * only: floci-az receives no telemetry, so it names no ingestion endpoint, and the SDKs accept the key alone.
     */
    private Map<String, Object> componentDocument(AzureRequest req, ArmResourceId id, Map<String, Object> body,
                                                  Map<String, Object> existing) {
        Map<String, Object> kept = existing == null ? Map.of() : ArmJson.cast(existing.get("properties"));
        String name = existing == null ? id.name() : String.valueOf(existing.get("name"));
        String instrumentationKey = ArmJson.string(kept, "InstrumentationKey", UUID.randomUUID().toString());
        String appId = ArmJson.string(kept, "AppId", UUID.randomUUID().toString());

        Map<String, Object> properties = bodyProperties(body);
        properties.putIfAbsent("Application_Type", "web");
        properties.putIfAbsent("Flow_Type", "Bluefield");
        properties.putIfAbsent("Request_Source", "rest");
        properties.putIfAbsent("RetentionInDays", 90);
        properties.putIfAbsent("IngestionMode", "LogAnalytics");
        properties.putIfAbsent("publicNetworkAccessForIngestion", "Enabled");
        properties.putIfAbsent("publicNetworkAccessForQuery", "Enabled");
        properties.put("ApplicationId", name);
        properties.put("AppId", appId);
        properties.put("InstrumentationKey", instrumentationKey);
        properties.put("ConnectionString", "InstrumentationKey=" + instrumentationKey + ";ApplicationId=" + appId);
        properties.put("CreationDate", ArmJson.string(kept, "CreationDate", Instant.now().toString()));
        if (req.scope() != null && req.scope().tenantId() != null) {
            properties.put("TenantId", req.scope().tenantId());
        }
        properties.put("provisioningState", "Succeeded");

        Map<String, Object> component = new LinkedHashMap<>();
        component.put("id", existing == null ? id.id() : String.valueOf(existing.get("id")));
        component.put("name", name);
        component.put("type", COMPONENT_TYPE);
        component.put("location", bodyLocation(body, defaults.defaultLocation(req.scope())));
        component.put("kind", ArmJson.string(body, "kind", String.valueOf(properties.get("Application_Type"))));
        Map<String, Object> tags = bodyTags(body);
        if (tags != null) {
            component.put("tags", tags);
        }
        component.put("properties", properties);
        return component;
    }

    /** The component with {@code tags} for its tags, or unchanged when the PATCH sends none. */
    private static Map<String, Object> withTags(Map<String, Object> component, Map<String, Object> tags) {
        if (tags == null) {
            return component;
        }
        Map<String, Object> updated = new LinkedHashMap<>(component);
        updated.put("tags", tags);
        return updated;
    }

    /**
     * {@code .../components/{name}/currentbillingfeatures} (2015-05-01): GET answers the stored features, or the
     * defaults of a new component; PUT replaces the writable ones ({@code CurrentBillingFeatures} and the cap,
     * warning threshold and notification switches of {@code DataVolumeCap}) and keeps the read-only
     * {@code ResetTime} and {@code MaxHistoryCap}. A component that does not exist answers 404.
     */
    private Response handleBillingFeatures(AzureRequest req, String method, ArmResourceId componentId) {
        ArmResourceId id = billingFeaturesId(componentId);
        if ("GET".equals(method)) {
            if (components.get(componentId).isEmpty()) {
                return resourceNotFound(componentId, COMPONENT_TYPE);
            }
            return Response.ok(currentBillingFeatures(id)).type(MediaType.APPLICATION_JSON).build();
        } else if ("PUT".equals(method)) {
            Map<String, Object> body = parseBody(req);
            Map<String, Object> features;
            synchronized (componentWrites) {
                if (components.get(componentId).isEmpty()) {
                    return resourceNotFound(componentId, COMPONENT_TYPE);
                }
                features = billingFeaturesDocument(body, currentBillingFeatures(id));
                billingFeatures.put(new BillingFeatures(id.id(), features));
            }
            return Response.ok(features).type(MediaType.APPLICATION_JSON).build();
        }
        return Response.status(405).build();
    }

    /** The stored billing features under {@code id}, or the defaults of a new component. */
    private Map<String, Object> currentBillingFeatures(ArmResourceId id) {
        return billingFeatures.get(id).map(stored -> stored.value().features())
            .orElseGet(MonitorHandler::defaultBillingFeatures);
    }

    private static ArmResourceId billingFeaturesId(ArmResourceId componentId) {
        return ArmResourceId.parse(componentId.id() + "/" + BILLING_FEATURES).orElseThrow();
    }

    /**
     * A new component's billing features: the Basic plan with a 100 GB daily cap (azurerm's
     * {@code daily_data_cap_in_gb} default), warning at 90% and notifications on, as the API's example answers.
     */
    private static Map<String, Object> defaultBillingFeatures() {
        Map<String, Object> cap = new LinkedHashMap<>();
        cap.put("Cap", 100.0);
        cap.put("ResetTime", 0);
        cap.put("WarningThreshold", 90);
        cap.put("StopSendNotificationWhenHitThreshold", false);
        cap.put("StopSendNotificationWhenHitCap", false);
        cap.put("MaxHistoryCap", 100.0);
        Map<String, Object> features = new LinkedHashMap<>();
        features.put("CurrentBillingFeatures", List.of("Basic"));
        features.put("DataVolumeCap", cap);
        return features;
    }

    /** The billing features a PUT of {@code body} leaves: its writable fields over the defaults, the read-only kept. */
    private static Map<String, Object> billingFeaturesDocument(Map<String, Object> body, Map<String, Object> current) {
        Map<String, Object> features = defaultBillingFeatures();
        if (body.get("CurrentBillingFeatures") instanceof List<?> plans) {
            features.put("CurrentBillingFeatures", List.copyOf(plans));
        }
        Map<String, Object> cap = new LinkedHashMap<>(ArmJson.cast(features.get("DataVolumeCap")));
        Map<String, Object> sent = ArmJson.cast(body.get("DataVolumeCap"));
        for (String writable : List.of("Cap", "WarningThreshold", "StopSendNotificationWhenHitThreshold",
                "StopSendNotificationWhenHitCap")) {
            if (sent.containsKey(writable)) {
                cap.put(writable, sent.get(writable));
            }
        }
        Map<String, Object> currentCap = ArmJson.cast(current.get("DataVolumeCap"));
        for (String readOnly : List.of("ResetTime", "MaxHistoryCap")) {
            if (currentCap.containsKey(readOnly)) {
                cap.put(readOnly, currentCap.get(readOnly));
            }
        }
        features.put("DataVolumeCap", cap);
        return features;
    }

    // -------------------------------------------------------------------------
    // Data Collection Rules (DCR) ARM CRUD
    // -------------------------------------------------------------------------

    private Response handleDcrArm(AzureRequest req, String path, String method) {
        Matcher m = DCR_PATTERN.matcher(path);
        if (!m.find()) {
            return Response.status(400).entity("Invalid DCR path").build();
        }
        ArmResourceId id = resourceId(m.group(0));

        if ("PUT".equals(method)) {
            Map<String, Object> body = parseBody(req);
            Map<String, Object> props = bodyProperties(body);
            MonitorResource dcr;
            synchronized (this) {
                dcr = rules.createOrUpdate(id, existing -> {
                    // immutableId is read-only, and the ingestion URL carries it: a redeploy keeps it
                    String immutableId = existing.map(rule -> rule.property("immutableId"))
                        .orElse(props.get("immutableId") instanceof String text ? text : null);
                    if (isBlank(immutableId)) {
                        immutableId = "dcr-" + UUID.randomUUID().toString().replace("-", "").substring(0, 16);
                    }
                    Map<String, Object> newProps = new LinkedHashMap<>(props);
                    newProps.put("provisioningState", "Succeeded");
                    newProps.put("immutableId", immutableId);
                    return new MonitorResource(existing.map(MonitorResource::id).orElse(id.id()),
                        existing.map(MonitorResource::name).orElse(id.name()), DCR_TYPE, bodyLocation(body, defaults.defaultLocation(req.scope())),
                        bodyTags(body), newProps);
                }).stored().value();
                ruleIndex().put(dcr.property("immutableId"), id);
            }
            return Response.status(201).entity(dcr).type(MediaType.APPLICATION_JSON).build();
        } else if ("GET".equals(method)) {
            Optional<ArmResourceStore.Stored<MonitorResource>> dcr = rules.get(id);
            if (dcr.isEmpty()) {
                return resourceNotFound(id, DCR_TYPE);
            }
            return Response.ok(dcr.get().value()).type(MediaType.APPLICATION_JSON).build();
        } else if ("DELETE".equals(method)) {
            synchronized (this) {
                rules.delete(id).map(ArmResourceStore.Stored::value)
                    .map(rule -> rule.property("immutableId"))
                    .ifPresent(immutableId -> {
                        ruleIndex().remove(immutableId);
                        store.delete(LEGACY_RULE_LOOKUP + immutableId);
                    });
            }
            return Response.ok().build();
        }
        return Response.status(405).build();
    }

    // -------------------------------------------------------------------------
    // Logs Ingestion API
    // -------------------------------------------------------------------------

    /**
     * The Logs Ingestion API declares an optional {@code Content-Encoding} header whose only value is
     * {@code gzip}, and both the Java and Python {@code LogsIngestionClient} compress every upload.
     * A gzipped body is held to the same size limit as a plain one once decoded, so a small
     * compressed upload cannot expand past what the HTTP layer would accept.
     */
    static InputStream decodedBody(InputStream body, String contentEncoding, long maxDecodedBytes)
            throws IOException {
        if (body == null) {
            return InputStream.nullInputStream();
        }
        if (contentEncoding != null && contentEncoding.trim().equalsIgnoreCase("gzip")) {
            return new DecodedSizeLimit(new GZIPInputStream(body), maxDecodedBytes);
        }
        return body;
    }

    /** Thrown when a decoded body passes {@link #decodedBody}'s limit. */
    static final class DecodedBodyTooLargeException extends IOException {
        DecodedBodyTooLargeException(long limit) {
            super("decoded request body exceeds " + limit + " bytes");
        }
    }

    private static final class DecodedSizeLimit extends FilterInputStream {
        private final long limit;
        private long count;

        DecodedSizeLimit(InputStream in, long limit) {
            super(in);
            this.limit = limit;
        }

        @Override
        public int read() throws IOException {
            int b = super.read();
            if (b >= 0) {
                counted(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = super.read(buffer, offset, length);
            if (n > 0) {
                counted(n);
            }
            return n;
        }

        @Override
        public long skip(long n) throws IOException {
            long skipped = super.skip(n);
            counted(skipped);
            return skipped;
        }

        private void counted(long n) throws IOException {
            count += n;
            if (count > limit) {
                throw new DecodedBodyTooLargeException(limit);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private Response handleIngestion(AzureRequest req) {
        String path = req.resourcePath();
        String[] parts = path.split("/");
        if (parts.length < 4) {
            return Response.status(400).entity("Invalid ingestion path").build();
        }
        String dcrId = parts[1];
        String stream = parts[3];

        // The ingestion URL names the rule by its immutableId
        Optional<MonitorResource> rule = indexed(ruleIndex(), dcrId).flatMap(rules::get)
            .map(ArmResourceStore.Stored::value)
            .filter(candidate -> dcrId.equals(candidate.property("immutableId")));
        if (rule.isEmpty()) {
            return Response.status(404).entity("DCR not found with immutableId: " + dcrId).build();
        }

        Map<String, Object> props = rule.get().properties();
        if (props == null) {
            return Response.status(400).entity("DCR has no properties").build();
        }

        // Find workspace resource ID from destinations
        Map<String, Object> destinations = (Map<String, Object>) props.get("destinations");
        if (destinations == null) {
            return Response.status(400).entity("DCR has no destinations").build();
        }
        List<Map<String, Object>> logAnalytics = (List<Map<String, Object>>) destinations.get("logAnalytics");
        if (logAnalytics == null || logAnalytics.isEmpty()) {
            return Response.status(400).entity("DCR has no Log Analytics destinations").build();
        }
        String workspaceResourceId = (String) logAnalytics.get(0).get("workspaceResourceId");
        if (workspaceResourceId == null) {
            return Response.status(400).entity("DCR has no workspaceResourceId").build();
        }

        // Get workspace ID (customerId) from the workspace resource ID, which compares case-insensitively
        Optional<MonitorResource> workspace = ArmResourceId.parse(workspaceResourceId)
            .filter(id -> WORKSPACE_TYPE.equalsIgnoreCase(id.typePath()))
            .flatMap(workspaces::get)
            .map(ArmResourceStore.Stored::value);
        if (workspace.isEmpty()) {
            return Response.status(404).entity("Workspace not found: " + workspaceResourceId).build();
        }
        String workspaceId = workspace.get().property("customerId");
        if (workspaceId == null) {
            workspaceId = workspace.get().name();
        }

        // Parse log records array from body stream; the ingestion clients gzip every upload
        List<Map<String, Object>> records;
        String encoding = req.headers() == null ? null : req.headers().getHeaderString("Content-Encoding");
        try (InputStream body = decodedBody(req.bodyStream(), encoding, maxDecodedBodyBytes)) {
            records = MAPPER.readValue(body, new TypeReference<List<Map<String, Object>>>() {});
        } catch (DecodedBodyTooLargeException e) {
            return Response.status(413).entity("Failed to parse request body as log records: " + e.getMessage()).build();
        } catch (IOException | JacksonException e) {
            return Response.status(400).entity("Failed to parse request body as log records: " + e.getMessage()).build();
        }

        Instant now = Instant.now();
        for (Map<String, Object> record : records) {
            Object timeObj = record.get("TimeGenerated");
            if (timeObj == null) {
                for (Map.Entry<String, Object> entry : record.entrySet()) {
                    if (entry.getKey().equalsIgnoreCase("TimeGenerated")) {
                        timeObj = entry.getValue();
                        break;
                    }
                }
            }

            Instant recordTime = now;
            if (timeObj != null) {
                try {
                    recordTime = Instant.parse(timeObj.toString());
                } catch (Exception e) {
                    // fallback to now
                }
            } else {
                record.put("TimeGenerated", now.toString());
            }

            writeRecord(workspaceId, stream, record, recordTime);
        }

        return Response.noContent().build();
    }

    /** Keeps one log record of a workspace's table, under {@code {workspaceId}/{stream}/{time}/{id}}. */
    private void writeRecord(String workspaceId, String stream, Map<String, Object> record, Instant recordTime) {
        String recordKey = String.format("%s/%s/%s/%s", workspaceId, stream, recordTime.toString(), UUID.randomUUID().toString());
        store.put(recordKey, new StoredObject(recordKey, toBytes(record), Map.of(), recordTime, ""));
    }

    // -------------------------------------------------------------------------
    // Activity Log export
    // -------------------------------------------------------------------------

    /**
     * Exports an Activity Log entry, as it is recorded, through every diagnostic setting of its subscription that takes
     * its category: an {@code AzureActivity} row in the setting's Log Analytics workspace, and a line of the hourly
     * blob in its storage account. Azure delivers within minutes; the emulator delivers at once.
     */
    void onActivityLogEntry(@Observes ActivityLogEvent event) {
        if (!config.services().monitor().enabled()) {
            return;
        }
        long durationMs = export.durationMs(event);
        if (event.subscriptionId() == null) {
            return;
        }
        List<MonitorResource> settings = settingsOfScope("/subscriptions/" + event.subscriptionId()).stream()
            .filter(setting -> ActivityLogExport.exports(setting, event))
            .toList();
        if (settings.isEmpty()) {
            return;
        }
        ActivityLogExport.Exported exported = export.export(event, durationMs);
        // Azure exports apart from the operation: one destination failing neither fails it nor skips the others.
        for (MonitorResource setting : settings) {
            String storageAccountId = setting.property("storageAccountId");
            if (storageAccountId != null) {
                try {
                    storageExport.deliver(storageAccountId, exported);
                } catch (RuntimeException e) {
                    LOG.warnv(e, "Monitor: the Activity Log entry {0} was not exported to {1}", event.eventDataId(),
                        storageAccountId);
                }
            }
            String workspaceResourceId = setting.property("workspaceId");
            if (workspaceResourceId == null) {
                continue;
            }
            try {
                ArmResourceId.parse(workspaceResourceId)
                    .filter(id -> WORKSPACE_TYPE.equalsIgnoreCase(id.typePath()))
                    .flatMap(workspaces::get)
                    .map(ArmResourceStore.Stored::value)
                    .ifPresent(workspace -> {
                        String customerId = workspace.property("customerId") != null
                            ? workspace.property("customerId") : workspace.name();
                        writeRecord(customerId, ActivityLogExport.TABLE,
                            ActivityLogExport.azureActivityRow(exported, customerId), event.submissionTimestamp());
                    });
            } catch (RuntimeException e) {
                LOG.warnv(e, "Monitor: the Activity Log entry {0} was not exported to {1}", event.eventDataId(),
                    workspaceResourceId);
            }
        }
    }

    /**
     * The diagnostic settings of one scope, such as a subscription, from an index by scope built on first use and
     * dropped on every write of a setting, so the export does not walk the store, log records included, per entry.
     */
    private List<MonitorResource> settingsOfScope(String scope) {
        String key = ArmResourceId.parse(scope).map(ArmResourceId::canonicalKey).orElse(null);
        if (key == null) {
            return List.of();
        }
        synchronized (settingsByScopeLock) {
            if (settingsByScope == null) {
                Map<String, List<MonitorResource>> index = new HashMap<>();
                for (ArmResourceStore.Stored<MonitorResource> stored : diagnosticSettings.all()) {
                    if (stored.id().scope() != null) {
                        index.computeIfAbsent(stored.id().scope().canonicalKey(), k -> new ArrayList<>())
                            .add(stored.value());
                    }
                }
                settingsByScope = index;
            }
            return settingsByScope.getOrDefault(key, List.of());
        }
    }

    private void dropSettingsIndex() {
        synchronized (settingsByScopeLock) {
            settingsByScope = null;
        }
    }

    // -------------------------------------------------------------------------
    // Log Query API
    // -------------------------------------------------------------------------

    private Response handleQuery(AzureRequest req) {
        String path = req.resourcePath();
        String[] parts = path.split("/");
        if (parts.length < 4) {
            return Response.status(400).entity("Invalid query path").build();
        }
        Optional<String> customerId = liveCustomerId(parts[2]);
        if (customerId.isEmpty()) {
            return workspaceNotFound();
        }
        String workspaceId = customerId.get();

        Map<String, Object> body = parseBody(req);
        Map<String, String> params = req.queryParams() == null ? Map.of() : req.queryParams();
        String query = body.get("query") instanceof String text ? text : params.get("query");
        if (query == null || query.isBlank()) {
            return badQuery(null, null, "The request names no query");
        }
        Object more = body.get("workspaces");
        if (params.containsKey("workspaces") || (more != null && !List.of().equals(more))) {
            return badQuery(null, null, "A query over additional workspaces is not supported");
        }
        if (body.get("timespan") != null && !(body.get("timespan") instanceof String)) {
            return badQuery(null, null, "The timespan is not valid: it must be a string");
        }
        Instant now = Instant.now();
        QueryTimespan timespan;
        try {
            timespan = QueryTimespan.parse(params.get("timespan"), now)
                .and(QueryTimespan.parse((String) body.get("timespan"), now));
        } catch (DateTimeException | ArithmeticException e) {
            return badQuery(null, null, "The timespan is not valid: " + e.getMessage());
        }
        List<MonitorResource> senders = indexed(workspaceIndex(), workspaceId).map(this::rulesSendingTo)
            .orElse(List.of());

        TypedKql.Result result;
        try {
            result = TypedKql.run(query, new LogTables(store, senders, workspaceId, timespan), now);
        } catch (KqlException e) {
            return e.isSemantic() ? badQuery("SemanticError", "A semantic error occurred.", e.getMessage())
                : badQuery("SyntaxError", "Syntax Error", e.getMessage());
        }

        List<Map<String, String>> columns = new ArrayList<>();
        for (KqlTable.Column column : result.columns()) {
            Map<String, String> described = new LinkedHashMap<>();
            described.put("name", column.name());
            described.put("type", column.type().label());
            columns.add(described);
        }
        Map<String, Object> table = new LinkedHashMap<>();
        table.put("name", "PrimaryResult");
        table.put("columns", columns);
        table.put("rows", result.rows());
        return Response.ok(Map.of("tables", List.of(table))).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * The query API's {@code 400 BadArgumentError}. A bad query has {@code code} and {@code message} for its kind, and
     * {@code detail} one level deeper, where Azure says what is wrong in the query.
     */
    private static Response badQuery(String code, String message, String detail) {
        Map<String, Object> inner = new LinkedHashMap<>();
        inner.put("code", code == null ? "BadArgumentError" : code);
        inner.put("message", message == null ? detail : message);
        if (code != null) {
            Map<String, Object> cause = new LinkedHashMap<>();
            cause.put("code", code);
            cause.put("message", detail);
            inner.put("innererror", cause);
        }
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", "The request had some invalid properties");
        error.put("code", "BadArgumentError");
        error.put("innererror", inner);
        return Response.status(400).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    /**
     * The customerId, under which its records are kept, of the live workspace the query path names by its customerId
     * or by its name. A deleted workspace has none: "At deletion: The workspace becomes inaccessible." An exact
     * name is matched before a customerId in another case, so that a workspace named after another workspace's
     * customerId in capitals answers with its own records.
     */
    private Optional<String> liveCustomerId(String requested) {
        if (indexed(workspaceIndex(), requested).isPresent()) {
            return Optional.of(requested);
        }
        Optional<String> byName = workspaces.all().stream().map(ArmResourceStore.Stored::value)
            .filter(ws -> requested.equals(ws.name()))
            .map(ws -> ws.property("customerId"))
            .filter(id -> id != null)
            .findFirst();
        if (byName.isPresent()) {
            return byName;
        }
        synchronized (this) {
            return workspaceIndex().keySet().stream().filter(requested::equalsIgnoreCase).findFirst();
        }
    }

    /** The query API's {@code 404 WorkspaceNotFoundError}, as Azure answers a workspace it does not have. */
    private static Response workspaceNotFound() {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("message", "The workspace could not be found");
        error.put("code", "WorkspaceNotFoundError");
        error.put("correlationId", UUID.randomUUID().toString());
        return Response.status(404).entity(Map.of("error", error)).type(MediaType.APPLICATION_JSON).build();
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private byte[] toBytes(Object val) {
        try {
            return MAPPER.writeValueAsBytes(val);
        } catch (JacksonException e) {
            return new byte[0];
        }
    }

    private Map<String, Object> parseBody(AzureRequest req) {
        return ArmJson.parseBodyStrict(req);
    }

    // -------------------------------------------------------------------------
    // Diagnostic Settings ARM CRUD
    // -------------------------------------------------------------------------
    // Azure diagnostic settings are an extension resource on any resource:
    //   {resourceUri}/providers/microsoft.insights/diagnosticSettings[/{name}]
    // DSF uses them to route database audit logs to Event Hubs.
    // -------------------------------------------------------------------------

    private Response handleDiagnosticSettingsArm(AzureRequest req, String path, String method) {
        Map<String, Object> body = "PUT".equals(method) ? parseBody(req) : Map.of();
        try {
            return new DiagnosticSettings(diagnosticSettings, config.strictDiagnosticSettings()).handle(path, method, body);
        } finally {
            if (!"GET".equals(method)) {
                dropSettingsIndex();
            }
        }
    }

    public synchronized void clear() {
        workspaces.clear();
        deletedWorkspaces.clear();
        endpoints.clear();
        rules.clear();
        diagnosticSettings.clear();
        components.clear();
        billingFeatures.clear();
        metricAlerts.clear();
        actionGroups.clear();
        solutions.clear();
        store.clear();
        rulesByImmutableId = null;
        workspacesByCustomerId = null;
        dropSettingsIndex();
    }

    private synchronized Map<String, ArmResourceId> ruleIndex() {
        if (rulesByImmutableId == null) {
            rulesByImmutableId = index(rules, "immutableId");
        }
        return rulesByImmutableId;
    }

    private synchronized List<ArmResourceId> ruleIds() {
        return List.copyOf(ruleIndex().values());
    }

    /** In the order of their ids, because the first rule that declares a column gives its type. */
    private List<MonitorResource> rulesSendingTo(ArmResourceId workspace) {
        return ruleIds().stream().sorted(Comparator.comparing(ArmResourceId::canonicalKey))
            .flatMap(id -> rules.get(id).stream()).map(ArmResourceStore.Stored::value)
            .filter(rule -> LogTables.sendsTo(rule, workspace)).toList();
    }

    private synchronized Map<String, ArmResourceId> workspaceIndex() {
        if (workspacesByCustomerId == null) {
            workspacesByCustomerId = index(workspaces, "customerId");
        }
        return workspacesByCustomerId;
    }

    private static Map<String, ArmResourceId> index(ArmResourceStore<MonitorResource> resources, String property) {
        Map<String, ArmResourceId> index = new HashMap<>();
        for (ArmResourceStore.Stored<MonitorResource> resource : resources.all()) {
            String key = resource.value().property(property);
            if (key != null) {
                index.put(key, resource.id());
            }
        }
        return index;
    }

    private synchronized Optional<ArmResourceId> indexed(Map<String, ArmResourceId> index, String key) {
        return Optional.ofNullable(index.get(key));
    }
}
