package io.floci.az.services.aks;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.arm.StoreIndexSource;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.cloud.ScopeContext;
import io.floci.az.services.aks.AksModels.AgentPoolProfile;
import io.floci.az.services.aks.AksModels.ManagedCluster;
import io.floci.az.services.managedidentity.ArmIdentities;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageFactory;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.InputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * HTTP handler for Azure Kubernetes Service (AKS) management-plane requests.
 *
 * <h2>Routing</h2>
 * <p>All requests use ARM paths:</p>
 * <pre>
 *   GET    subscriptions/{sub}/providers/Microsoft.ContainerService/managedClusters
 *   GET    subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ContainerService/managedClusters
 *   GET    subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ContainerService/managedClusters/{name}
 *   PUT    subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ContainerService/managedClusters/{name}
 *   DELETE subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ContainerService/managedClusters/{name}
 *   GET    subscriptions/{sub}/providers/Microsoft.ContainerService/locations/{loc}/operations/{opId}        (LRO status)
 *   GET    subscriptions/{sub}/providers/Microsoft.ContainerService/locations/{loc}/operationresults/{opId}  (LRO result)
 *   POST   subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ContainerService/managedClusters/{name}/listClusterAdminCredential
 *   POST   subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ContainerService/managedClusters/{name}/listClusterUserCredential
 * </pre>
 *
 * <h2>Mocked mode</h2>
 * <p>When {@code floci-az.services.aks.mocked=true} (default), no k3s container is started.
 * Clusters transition immediately to "Succeeded" with a synthetic kubeconfig pointing at localhost.</p>
 */
@ApplicationScoped
public class AksHandler implements AzureServiceHandler, Resettable, StoreIndexSource {

    private static final Logger LOG = Logger.getLogger(AksHandler.class);

    private static final ObjectMapper MAPPER = CoreJackson.isoDateMapper();

    private static final String TYPE = "Microsoft.ContainerService/managedClusters";
    private static final String PROVIDER_PREFIX = "/providers/Microsoft.ContainerService/";
    private static final String UPGRADE_CHANNEL = "upgradeChannel";
    private static final String NODE_OS_UPGRADE_CHANNEL = "nodeOSUpgradeChannel";
    /** The legacy cluster upgrade channel that also fixes the node OS channel at NodeImage. */
    private static final String LEGACY_NODE_IMAGE_CHANNEL = "node-image";

    private final EmulatorConfig config;
    private final AksClusterManager clusterManager;
    private final CloudDefaults defaults;
    private final ArmIdentities identities;
    /**
     * Every cluster, keyed by its canonical id. Before the store, clusters were kept under raw-case
     * {@code sub/rg/name}; those entries are read as they are and move to their canonical key on their next write.
     */
    private final ArmResourceStore<ManagedCluster> store;
    /**
     * Regional OIDC issuer host. The AKS cloud suffix is the API host ({@code azmk8s.io}); the catalog
     * has no per-cloud issuer suffix, so every cluster publishes this one host and clients follow the
     * returned {@code issuerURL}.
     */
    private static final String OIDC_HOST = ".oic.prod-aks.azure.com"; // cloud-literal: no per-cloud OIDC issuer suffix; clients follow issuerURL
    @Inject AksOidcKeyProvider oidcKeys;
    private final ScheduledExecutorService poller = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "aks-readiness-poller");
        t.setDaemon(true);
        return t;
    });

    @Inject
    public AksHandler(EmulatorConfig config,
                      AksClusterManager clusterManager,
                      StorageFactory storageFactory,
                      CloudDefaults defaults,
                      ArmIdentities identities) {
        this.config = config;
        this.defaults = defaults;
        this.identities = identities;
        this.clusterManager = clusterManager;
        this.store = ArmResourceStore.create(storageFactory, "aks", ManagedCluster.class, ManagedCluster::armId,
                key -> true);
    }

    @PostConstruct
    public void init() {
        dropShadowedClusters();
        if (!config.services().aks().mocked()) {
            startReadinessPoller();
        }
    }

    /**
     * Old raw-case keys could hold one cluster under several casings, each with a k3s container of its own (named
     * from the record's {@code instanceId}). The store serves one of them; the others are removed here, with their
     * containers, before anything could drop them and leave the containers running.
     */
    void dropShadowedClusters() {
        for (ArmResourceStore.Stored<ManagedCluster> shadowed : store.removeShadowedLegacy()) {
            ManagedCluster cluster = shadowed.value();
            LOG.infov("AKS cluster {0}: dropping the duplicate stored under {1}/{2}", cluster.getName(),
                    cluster.getSubscriptionId(), cluster.getResourceGroup());
            if (!config.services().aks().mocked()) {
                try {
                    clusterManager.removeCluster(cluster);
                } catch (Exception e) {
                    LOG.warnv("Could not remove the k3s container of duplicate AKS cluster {0}: {1}. Remove container"
                            + " {2} (id {3}) and volume {2} by hand", cluster.getName(), e.getMessage(),
                            clusterManager.containerName(cluster), cluster.getContainerId());
                }
            }
        }
    }

    @PreDestroy
    public void shutdown() {
        poller.shutdownNow();
        if (!config.services().aks().mocked()) {
            scanAll().forEach(cluster -> {
                try {
                    clusterManager.stopCluster(cluster);
                } catch (Exception e) {
                    LOG.warnv("Error stopping AKS cluster {0}: {1}", cluster.getName(), e.getMessage());
                }
            });
        }
    }

    @Override
    public String getServiceType() { return "aks"; }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().aks().enabled();
    }

    @Override
    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .host(OIDC_HOST)
                .provider("Microsoft.ContainerService")
                .build();
    }

    private Response oidcResponse(AzureRequest req) {
        if (!"GET".equals(req.method())) {
            return methodNotAllowed();
        }
        String path = "/" + req.resourcePath().replaceFirst("^/", "");
        for (ManagedCluster cluster : scanAll()) {
            String issuer = cluster.issuerUrl();
            if (issuer == null) continue;
            URI uri = URI.create(issuer);
            if (!req.host().equalsIgnoreCase(uri.getHost())) continue;
            if (path.equals(uri.getPath() + "openid/v1/jwks")) {
                return Response.ok(oidcKeys.jwks(), "application/json").build();
            }
            if (path.equals(uri.getPath() + ".well-known/openid-configuration")) {
                return Response.ok(Map.of(
                        "issuer", issuer, "jwks_uri", issuer + "openid/v1/jwks",
                        "response_types_supported", List.of("id_token"),
                        "subject_types_supported", List.of("public"),
                        "id_token_signing_alg_values_supported", List.of("RS256"),
                        "claims_supported", List.of("iss", "sub", "aud", "exp", "iat", "nbf", "kubernetes.io")),
                        "application/json").build();
            }
        }
        return Response.status(404).build();
    }

    /**
     * Why the PUT's {@code oidcIssuerProfile}, {@code securityProfile} or {@code securityProfile.workloadIdentity} is
     * not one a client could read back: a profile that is not an object, or an {@code enabled} flag that is not a
     * boolean. A missing or null value counts as left out.
     */
    private static Optional<String> malformedOidcProfiles(JsonNode props) {
        for (String name : List.of("oidcIssuerProfile", "securityProfile", "securityProfile.workloadIdentity")) {
            JsonNode profile = props.at("/" + name.replace('.', '/'));
            if (profile.isMissingNode() || profile.isNull()) continue;
            if (!profile.isObject()) {
                return Optional.of("The property 'properties." + name + "' must be an object.");
            }
            if (!name.equals("securityProfile") && profile.has("enabled") && !profile.path("enabled").isBoolean()) {
                return Optional.of("The property 'properties." + name + ".enabled' must be a boolean.");
            }
        }
        return Optional.empty();
    }

    private void updateOidcProfiles(ManagedCluster cluster, JsonNode props, AzureRequest req) {
        Map<String, Object> profile = withSentMembers(cluster.getOidcIssuerProfile(), props.path("oidcIssuerProfile"));
        profile.putIfAbsent("enabled", false);
        profile.remove("issuerURL");
        if (Boolean.TRUE.equals(profile.get("enabled"))) {
            String issuer = cluster.issuerUrl();
            if (issuer == null) {
                issuer = oidcIssuerUrl(cluster, req);
            }
            profile.put("issuerURL", issuer);
        }
        cluster.setOidcIssuerProfile(profile);
        if (props.path("securityProfile").isObject()) {
            cluster.setSecurityProfile(mergedSecurityProfile(cluster.getSecurityProfile(), props.path("securityProfile")));
        }
    }

    /**
     * The issuer URL for a cluster whose OIDC issuer is on but has no URL yet. The id is chosen once,
     * the first time the issuer is enabled, and kept on the cluster so a later update (including one
     * that turns the issuer off and on again) rebuilds the same URL. A deleted cluster is a new record
     * and gets a new id.
     */
    private String oidcIssuerUrl(ManagedCluster cluster, AzureRequest req) {
        String issuerId = cluster.getOidcIssuerId();
        if (issuerId == null) {
            issuerId = UUID.randomUUID().toString();
            cluster.setOidcIssuerId(issuerId);
        }
        URI base = URI.create(RequestUrls.resolveBaseUrl(req, config));
        String port = base.getPort() < 0 ? "" : ":" + base.getPort();
        String tenant = req.scope() != null && req.scope().tenantId() != null
                ? req.scope().tenantId() : config.services().entra().defaultTenantId();
        String host = cluster.getLocation() + OIDC_HOST;
        String issuer = base.getScheme() + "://" + host + port + "/" + tenant + "/" + issuerId + "/";
        if (!host.equalsIgnoreCase(URI.create(issuer).getHost())) {
            throw new IllegalArgumentException("Invalid location for the OIDC issuer");
        }
        return issuer;
    }

    /** Whether {@code issuer} is the {@code issuerURL} of an OIDC-enabled cluster this emulator serves. */
    public boolean servesOidcIssuer(String issuer) {
        if (issuer == null || issuer.isBlank()) {
            return false;
        }
        for (ManagedCluster cluster : scanAll()) {
            if (issuer.equals(cluster.issuerUrl())) {
                return true;
            }
        }
        return false;
    }

    /**
     * {@code securityProfile} with the sent members applied. {@code workloadIdentity} is merged member
     * by member, so a PUT that sends {@code workloadIdentity: {}} keeps the stored {@code enabled}, and
     * one that sends {@code workloadIdentity: null} keeps the stored profile.
     */
    private static Map<String, Object> mergedSecurityProfile(Map<String, Object> stored, JsonNode sent) {
        Map<String, Object> profile = withSentMembers(stored, sent);
        JsonNode sentIdentity = sent.path("workloadIdentity");
        if (sentIdentity.isObject()) {
            profile.put("workloadIdentity", withSentMembers(workloadIdentity(stored), sentIdentity));
        } else if (sentIdentity.isNull() && workloadIdentity(stored) != null) {
            profile.put("workloadIdentity", workloadIdentity(stored));
        }
        return profile;
    }

    private static Map<String, Object> workloadIdentity(Map<String, Object> securityProfile) {
        if (securityProfile == null || !(securityProfile.get("workloadIdentity") instanceof Map<?, ?> stored)) {
            return null;
        }
        Map<String, Object> copy = new LinkedHashMap<>();
        stored.forEach((key, value) -> copy.put(String.valueOf(key), value));
        return copy;
    }

    @Override
    public Response handle(AzureRequest req) {
        if (req.host() != null && req.host().endsWith(OIDC_HOST)) {
            return oidcResponse(req);
        }
        String fullPath = req.resourcePath();
        String method = req.method();

        LOG.debugf("AksHandler: %s %s", method, fullPath);

        // Extract the path segment after "Microsoft.ContainerService/"
        String tail = extractAksPath(fullPath);

        // ── LRO status monitors handed out by DELETE ────────────────────────
        // locations/{loc}/operations/{opId} and locations/{loc}/operationresults/{opId}
        if ("GET".equals(method) && tail.matches("(?i)locations/[^/]+/operations/[^/]+")) {
            return operationStatusResponse(segment(tail, 3));
        }
        if ("GET".equals(method) && tail.matches("(?i)locations/[^/]+/operationresults/[^/]+")) {
            return Response.noContent().build();
        }

        // ── LIST all clusters in subscription ──────────────────────────────
        // subscriptions/{sub}/providers/Microsoft.ContainerService/managedClusters
        if (tail.equalsIgnoreCase("managedClusters") && !ArmPaths.containsIgnoreCase(fullPath, "/resourceGroups/")) {
            return handleListSubscription(fullPath);
        }

        // ── LIST clusters in resource group ────────────────────────────────
        // subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ContainerService/managedClusters
        if (tail.equalsIgnoreCase("managedClusters") && "GET".equals(method)) {
            return handleListByResourceGroup(fullPath);
        }

        // ── Credential endpoints ────────────────────────────────────────────
        // managedClusters/{name}/listClusterAdminCredential
        // managedClusters/{name}/listClusterUserCredential
        if (tail.matches("(?i:managedClusters)/[^/]+/listCluster(?:Admin|User)Credential") && "POST".equals(method)) {
            String clusterName = segment(tail, 1);
            String sub = extractSubscriptionId(fullPath);
            String rg = extractResourceGroup(fullPath);
            String credentialName = tail.endsWith("listClusterUserCredential") ? "clusterUser" : "clusterAdmin";
            return handleListCredentials(sub, rg, clusterName, credentialName);
        }

        // ── Agent pool list ─────────────────────────────────────────────────
        if (tail.matches("(?i:managedClusters)/[^/]+/(?i:agentPools)") && "GET".equals(method)) {
            String clusterName = segment(tail, 1);
            String sub = extractSubscriptionId(fullPath);
            String rg = extractResourceGroup(fullPath);
            return handleListAgentPools(sub, rg, clusterName);
        }

        // ── Agent pool CRUD ─────────────────────────────────────────────────
        if (tail.matches("(?i:managedClusters)/[^/]+/(?i:agentPools)/[^/]+")) {
            String clusterName = segment(tail, 1);
            String poolName = segment(tail, 3);
            String sub = extractSubscriptionId(fullPath);
            String rg = extractResourceGroup(fullPath);
            return handleAgentPool(method, sub, rg, clusterName, poolName, req);
        }

        // ── Single cluster CRUD ─────────────────────────────────────────────
        if (tail.matches("(?i:managedClusters)/[^/]+")) {
            String clusterName = segment(tail, 1);
            String sub = extractSubscriptionId(fullPath);
            String rg = extractResourceGroup(fullPath);
            return switch (method) {
                case "GET"    -> handleGet(sub, rg, clusterName);
                case "PUT"    -> handleCreateOrUpdate(sub, rg, clusterName, req);
                case "DELETE" -> handleDelete(req, sub, rg, clusterName);
                case "PATCH"  -> handleUpdateTags(sub, rg, clusterName, req);
                default       -> methodNotAllowed();
            };
        }

        return notFound("Unknown AKS path: " + tail);
    }

    // ── CRUD operations ────────────────────────────────────────────────────────

    private Response handleCreateOrUpdate(String sub, String rg, String clusterName, AzureRequest req) {
        try {
            JsonNode body = readBody(req.bodyStream());
            Response invalid = invalidSku(body.path("sku"));
            if (invalid != null) {
                return invalid;
            }
            Object sentIdentity = plain(body.path("identity"));
            Optional<String> malformedIdentity = ArmIdentities.malformed(sentIdentity, "a managed cluster")
                    .or(() -> unsupportedIdentity(sentIdentity));
            if (malformedIdentity.isPresent()) {
                return badRequest(malformedIdentity.get());
            }
            Optional<String> malformedProperties = malformedSupportPlanOrUpgradeProfile(body.path("properties"))
                    .or(() -> malformedOidcProfiles(body.path("properties")))
                    .or(() -> malformedLocalAccountsAadOrNodeProvisioning(body.path("properties")))
                    .or(() -> malformedPoolTags(body.path("properties").path("agentPoolProfiles")));
            if (malformedProperties.isPresent()) {
                return badRequest(malformedProperties.get());
            }
            String location = body.path("location").asString(defaults.defaultLocation(req.scope()));
            JsonNode props = body.path("properties");
            String k8sVersion = props.path("kubernetesVersion").asString("1.29");
            String dnsPrefix = props.path("dnsPrefix").asString(clusterName + "-dns");
            Map<String, String> tags = parseTags(body.path("tags"));

            Optional<ManagedCluster> existing = getCluster(clusterId(sub, rg, clusterName));
            Map<String, Object> autoUpgradeProfile = updatedAutoUpgradeProfile(
                    existing.map(ManagedCluster::getAutoUpgradeProfile).orElse(null), props.path("autoUpgradeProfile"));
            Optional<String> lockedChannel = lockedNodeOsChannel(autoUpgradeProfile, props.path("autoUpgradeProfile"));
            if (lockedChannel.isPresent()) {
                return badRequest(lockedChannel.get());
            }

            List<AgentPoolProfile> pools = new ArrayList<>();
            JsonNode poolsNode = props.path("agentPoolProfiles");
            if (poolsNode.isArray() && !poolsNode.isEmpty()) {
                for (JsonNode p : poolsNode) {
                    AgentPoolProfile pool = new AgentPoolProfile();
                    pool.setName(p.path("name").asString("nodepool1"));
                    pool.setCount(p.path("count").asInt(1));
                    pool.setVmSize(p.path("vmSize").asString("Standard_DS2_v2"));
                    pool.setOsType(p.path("osType").asString("Linux"));
                    pool.setMode(p.path("mode").asString("System"));
                    // A pool's type is fixed when it is created: one the PUT leaves out keeps the stored type.
                    pool.setType(p.path("type").asString(storedPoolType(existing, pool.getName())));
                    Optional<AgentPoolProfile> previous = storedPool(existing, pool.getName());
                    if (hasValue(p, "osDiskSizeGB")) {
                        pool.setOsDiskSizeGB(p.path("osDiskSizeGB").asInt());
                    } else {
                        previous.ifPresent(value -> pool.setOsDiskSizeGB(value.getOsDiskSizeGB()));
                    }
                    pool.setUpgradeSettings(hasValue(p, "upgradeSettings")
                            ? upgradeSettings(p.path("upgradeSettings"))
                            : previous.map(AgentPoolProfile::getUpgradeSettings).orElse(null));
                    pool.setTags(hasValue(p, "tags")
                            ? parseTags(p.path("tags"))
                            : previous.map(AgentPoolProfile::getTags).orElse(null));
                    pool.setProvisioningState("Succeeded");
                    pools.add(pool);
                }
            }
            // The gate checks an agentPools/{name} URL; pools embedded in the cluster body get the same rule here.
            if (config.strictNames()) {
                for (AgentPoolProfile pool : pools) {
                    if (!AksArmSurface.AGENT_POOL_NAME.accepts(pool.getName())) {
                        return ArmErrors.error(400, AksArmSurface.AGENT_POOL_NAME.code(),
                                AksArmSurface.AGENT_POOL_NAME.message(pool.getName()));
                    }
                }
            }
            if (pools.isEmpty()) {
                // A cluster PUT that leaves the list out keeps the stored pools; only a create gets the default pool.
                List<AgentPoolProfile> stored = existing.map(ManagedCluster::getAgentPoolProfiles).orElse(null);
                if (stored != null && !stored.isEmpty()) {
                    pools.addAll(stored);
                } else {
                    pools.add(AgentPoolProfile.defaultPool());
                }
            }

            boolean isNew = existing.isEmpty();
            ManagedCluster cluster;
            if (isNew) {
                cluster = new ManagedCluster();
                cluster.setInstanceId(UUID.randomUUID().toString().replace("-", "").substring(0, 8));
                cluster.setSubscriptionId(sub);
                cluster.setResourceGroup(rg);
                cluster.setName(clusterName);
                cluster.setCreatedAt(Instant.now());
            } else {
                cluster = existing.get();
            }

            String previousIssuer = cluster.issuerUrl();
            boolean previouslyFailed = "Failed".equals(cluster.getProvisioningState());
            if (!isNew && !body.has("location")) {
                location = cluster.getLocation();
            }
            cluster.setLocation(location);
            updateOidcProfiles(cluster, props, req);
            cluster.setKubernetesVersion(k8sVersion);
            cluster.setDnsPrefix(dnsPrefix);
            cluster.setFqdn(dnsPrefix + ".hcp." + location + ".azmk8s.io");
            cluster.setAgentPoolProfiles(pools);
            cluster.setTags(tags);
            // The SKU Azure returns on every read: a PUT keeps the stored name or tier it leaves out, and a new
            // cluster gets Base / Free for them.
            JsonNode sku = body.path("sku");
            cluster.setSkuName(sku.path("name").asString(
                    Objects.requireNonNullElse(cluster.getSkuName(), ManagedCluster.DEFAULT_SKU_NAME)));
            cluster.setSkuTier(sku.path("tier").asString(
                    Objects.requireNonNullElse(cluster.getSkuTier(), ManagedCluster.DEFAULT_SKU_TIER)));
            // A PUT without an identity keeps the cluster's, and its principal with it; None removes it.
            if (sentIdentity != null) {
                cluster.setIdentity(identities.resolve(sentIdentity, cluster.getIdentity(), req.scope()));
            }
            // The support plan and the auto-upgrade profile follow the SKU: a PUT keeps what it leaves out, and a
            // new cluster gets Azure's defaults (KubernetesOfficial, a NodeImage node OS channel).
            cluster.setSupportPlan(Objects.requireNonNullElse(nonBlankString(props.path("supportPlan")),
                    Objects.requireNonNullElse(cluster.getSupportPlan(), ManagedCluster.DEFAULT_SUPPORT_PLAN)));
            cluster.setAutoUpgradeProfile(autoUpgradeProfile);
            // Local accounts, the Entra ID profile and node provisioning are kept like the support plan: a PUT keeps
            // what it leaves out. Only node provisioning has a default on a new cluster (Manual, Auto node pools).
            if (props.path("disableLocalAccounts").isBoolean()) {
                cluster.setDisableLocalAccounts(props.path("disableLocalAccounts").asBoolean());
            }
            cluster.setAadProfile(updatedAadProfile(cluster.getAadProfile(), props.path("aadProfile"), req.scope()));
            cluster.setNodeProvisioningProfile(updatedNodeProvisioningProfile(cluster.getNodeProvisioningProfile(),
                    props.path("nodeProvisioningProfile")));
            // A PUT without a networkProfile object keeps the cluster's: most of it can't change after creation.
            // One that sends the object keeps the stored settings it leaves out, so the create-time defaults never
            // replace what the cluster has.
            if (props.path("networkProfile").isObject() || cluster.getNetworkProfile() == null) {
                cluster.setNetworkProfile(networkProfile(
                        MAPPER.valueToTree(updatedProfile(cluster.getNetworkProfile(), props.path("networkProfile"))),
                        ipv6Seed(cluster)));
            }

            if (config.services().aks().mocked()) {
                cluster.setProvisioningState("Succeeded");
                cluster.setEndpoint("https://localhost:" + config.services().aks().apiServerBasePort());
                cluster.setKubeconfig(mockKubeconfig(cluster));
            } else {
                cluster.setProvisioningState("Creating");
                // A cluster whose last start failed has no API server left, so a retried PUT starts it again even
                // when the issuer is unchanged; otherwise it would stay Creating with nothing to become ready.
                if (isNew || previouslyFailed || !Objects.equals(previousIssuer, cluster.issuerUrl())) {
                    cluster.setKubeconfig(null);
                    cluster.setCaData(null);
                    try {
                        clusterManager.startCluster(cluster);
                    } catch (Exception e) {
                        LOG.errorf(e, "Failed to start k3s container for AKS cluster %s", clusterName);
                        cluster.setProvisioningState("Failed");
                    }
                }
            }

            store.put(cluster);

            int status = isNew ? 201 : 200;
            return Response.status(status)
                    .entity(toArmResponse(cluster))
                    .type("application/json")
                    .build();
        } catch (Exception e) {
            LOG.errorf(e, "Error creating/updating AKS cluster %s", clusterName);
            return badRequest("Invalid request: " + e.getMessage());
        }
    }

    private Response handleGet(String sub, String rg, String clusterName) {
        return getCluster(clusterId(sub, rg, clusterName))
                .map(c -> Response.ok(toArmResponse(c)).type("application/json").build())
                .orElseGet(() -> notFound("Managed cluster '" + clusterName + "' not found."));
    }

    /**
     * ManagedClusters_Delete is a long-running operation (final-state-via azure-async-operation)
     * declaring only 202, with Azure-AsyncOperation, Location and Retry-After, and 204 when the
     * cluster does not exist. The cluster is removed before answering, so the status monitor
     * already reports Succeeded on the first poll.
     */
    private Response handleDelete(AzureRequest req, String sub, String rg, String clusterName) {
        ArmResourceId id = clusterId(sub, rg, clusterName);
        Optional<ManagedCluster> found = getCluster(id);
        if (found.isEmpty()) {
            return Response.noContent().build();
        }
        ManagedCluster cluster = found.get();
        cluster.setProvisioningState("Deleting");
        if (!config.services().aks().mocked()) {
            try {
                clusterManager.removeCluster(cluster);
            } catch (Exception e) {
                LOG.warnv("Error removing k3s container for cluster {0}: {1}", clusterName, e.getMessage());
            }
        }
        store.delete(id);
        return acceptedDelete(req, sub, cluster.getLocation());
    }

    private Response acceptedDelete(AzureRequest req, String sub, String location) {
        String loc = (location == null || location.isBlank()) ? defaultLocation(req) : location;
        String operationId = UUID.randomUUID().toString();
        // Built from the caller's own scheme and host, like the ACI monitors: a client that reached
        // us over TLS refuses to send credentials to a downgraded http:// poll URL.
        String locationBase = RequestUrls.resolveBaseUrl(req, config) + "/subscriptions/" + sub
                + PROVIDER_PREFIX + "locations/" + loc;
        String apiVersion = req.queryParams() == null ? null : req.queryParams().get("api-version");
        String query = apiVersion == null || apiVersion.isBlank() ? "" : "?api-version=" + apiVersion;
        return Response.status(202)
                .header("Azure-AsyncOperation", locationBase + "/operations/" + operationId + query)
                .header("Location", locationBase + "/operationresults/" + operationId + query)
                .header("Retry-After", "1")
                .build();
    }

    /** The default location of the cloud the request resolved to, for a cluster stored without one. */
    private String defaultLocation(AzureRequest req) {
        return defaults.defaultLocation(req.scope());
    }

    private static Response operationStatusResponse(String operationId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("name", operationId);
        body.put("status", "Succeeded");
        return Response.ok(body).type("application/json").build();
    }

    private Response handleUpdateTags(String sub, String rg, String clusterName, AzureRequest req) {
        Optional<ManagedCluster> found = getCluster(clusterId(sub, rg, clusterName));
        if (found.isEmpty()) {
            return notFound("Managed cluster '" + clusterName + "' not found.");
        }
        try {
            JsonNode body = readBody(req.bodyStream());
            ManagedCluster cluster = found.get();
            cluster.setTags(parseTags(body.path("tags")));
            store.put(cluster);
            return Response.ok(toArmResponse(cluster)).type("application/json").build();
        } catch (Exception e) {
            return badRequest("Invalid request: " + e.getMessage());
        }
    }

    private Response handleListByResourceGroup(String fullPath) {
        return list(new ArmScope(extractSubscriptionId(fullPath), extractResourceGroup(fullPath)));
    }

    private Response handleListSubscription(String fullPath) {
        return list(new ArmScope(extractSubscriptionId(fullPath), null));
    }

    private Response list(ArmScope scope) {
        List<Map<String, Object>> items = new ArrayList<>();
        store.list(scope).forEach(stored -> items.add(toArmResponse(stored.value())));
        return Response.ok(Map.of("value", items)).type("application/json").build();
    }

    /**
     * Answers {@code listClusterAdminCredential} and {@code listClusterUserCredential}. The two differ in the
     * kubeconfig's name, {@code clusterAdmin} or {@code clusterUser}, and azurerm keeps only the entry with the name it
     * asked for, so a user credential named {@code clusterAdmin} leaves {@code kube_config} empty.
     */
    private Response handleListCredentials(String sub, String rg, String clusterName, String credentialName) {
        Optional<ManagedCluster> found = getCluster(clusterId(sub, rg, clusterName));
        if (found.isEmpty()) {
            return notFound("Managed cluster '" + clusterName + "' not found.");
        }
        ManagedCluster cluster = found.get();
        String kubeconfig = cluster.getKubeconfig();
        if (kubeconfig == null || kubeconfig.isBlank()) {
            if (!config.services().aks().mocked()) {
                return credentialsNotAvailable(cluster);
            }
            kubeconfig = mockKubeconfig(cluster);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("kubeconfigs", List.of(Map.of(
                "name", credentialName,
                "value", kubeconfig)));
        return Response.ok(result).type("application/json").build();
    }

    /**
     * Real mode only: the k3s kubeconfig has not been extracted, because the cluster is still
     * {@code Creating}, it {@code Failed}, or extraction failed. Answering with a synthetic
     * kubeconfig would hand the caller a server and token that do not work, so report the
     * cluster state instead, with the code AKS uses for operations its current state forbids.
     */
    private static Response credentialsNotAvailable(ManagedCluster cluster) {
        return ArmErrors.error(409, "OperationNotAllowed",
                "Managed cluster '" + cluster.getName() + "' is in Provisioning State("
                        + cluster.getProvisioningState() + "), listing credentials cannot be performed"
                        + " because the cluster has no kubeconfig yet.");
    }

    private Response handleListAgentPools(String sub, String rg, String clusterName) {
        Optional<ManagedCluster> found = getCluster(clusterId(sub, rg, clusterName));
        if (found.isEmpty()) {
            return notFound("Managed cluster '" + clusterName + "' not found.");
        }
        List<Map<String, Object>> pools = new ArrayList<>();
        List<AgentPoolProfile> profiles = found.get().getAgentPoolProfiles();
        if (profiles != null) {
            for (AgentPoolProfile p : profiles) {
                pools.add(toAgentPoolArmResponse(sub, rg, clusterName, p));
            }
        }
        return Response.ok(Map.of("value", pools)).type("application/json").build();
    }

    private Response handleAgentPool(String method, String sub, String rg,
                                      String clusterName, String poolName, AzureRequest req) {
        Optional<ManagedCluster> found = getCluster(clusterId(sub, rg, clusterName));
        if (found.isEmpty()) {
            return notFound("Managed cluster '" + clusterName + "' not found.");
        }
        ManagedCluster cluster = found.get();
        List<AgentPoolProfile> pools = cluster.getAgentPoolProfiles();
        if (pools == null) {
            pools = new ArrayList<>();
            cluster.setAgentPoolProfiles(pools);
        }

        if ("GET".equals(method)) {
            return pools.stream()
                    .filter(p -> poolName.equals(p.getName()))
                    .findFirst()
                    .map(p -> Response.ok(toAgentPoolArmResponse(sub, rg, clusterName, p))
                            .type("application/json").build())
                    .orElseGet(() -> notFound("Agent pool '" + poolName + "' not found."));
        }

        if ("PUT".equals(method)) {
            try {
                JsonNode body = readBody(req.bodyStream());
                JsonNode props = body.path("properties");
                Optional<String> malformedTags = malformedTags(props.path("tags"), "properties.tags");
                if (malformedTags.isPresent()) {
                    return badRequest(malformedTags.get());
                }
                List<AgentPoolProfile> finalPools = pools;
                AgentPoolProfile pool = pools.stream()
                        .filter(p -> poolName.equals(p.getName()))
                        .findFirst()
                        .orElseGet(() -> {
                            AgentPoolProfile np = new AgentPoolProfile();
                            np.setName(poolName);
                            finalPools.add(np);
                            return np;
                        });
                pool.setCount(props.path("count").asInt(pool.getCount() > 0 ? pool.getCount() : 1));
                pool.setVmSize(props.path("vmSize").asString(
                        pool.getVmSize() != null ? pool.getVmSize() : "Standard_DS2_v2"));
                pool.setOsType(props.path("osType").asString(
                        pool.getOsType() != null ? pool.getOsType() : "Linux"));
                pool.setMode(props.path("mode").asString(
                        pool.getMode() != null ? pool.getMode() : "System"));
                pool.setType(props.path("type").asString(pool.getType()));
                if (hasValue(props, "osDiskSizeGB")) {
                    pool.setOsDiskSizeGB(props.path("osDiskSizeGB").asInt());
                }
                if (hasValue(props, "upgradeSettings")) {
                    pool.setUpgradeSettings(upgradeSettings(props.path("upgradeSettings")));
                }
                if (hasValue(props, "tags")) {
                    pool.setTags(parseTags(props.path("tags")));
                }
                pool.setProvisioningState("Succeeded");
                store.put(cluster);
                return Response.ok(toAgentPoolArmResponse(sub, rg, clusterName, pool))
                        .type("application/json").build();
            } catch (Exception e) {
                return badRequest("Invalid request: " + e.getMessage());
            }
        }

        if ("DELETE".equals(method)) {
            // AgentPools_Delete (2025-10-01) is a long-running operation declaring 202 with the monitor headers, and
            // 204 when the pool does not exist. A bare 202 is what the Java ARM poller reads as a failed operation.
            boolean removed = pools.removeIf(p -> poolName.equals(p.getName()));
            if (!removed) {
                return Response.noContent().build();
            }
            store.put(cluster);
            return acceptedDelete(req, sub, cluster.getLocation());
        }

        return methodNotAllowed();
    }

    // ── Readiness poller ───────────────────────────────────────────────────────

    private void startReadinessPoller() {
        poller.scheduleAtFixedRate(() -> {
            try {
                scanAll().forEach(cluster -> {
                    if ("Creating".equals(cluster.getProvisioningState())) {
                        if (clusterManager.isReady(cluster)) {
                            LOG.infov("AKS cluster {0} is now ready", cluster.getName());
                            clusterManager.finalizeCluster(cluster);
                            // Only over the same instance: a DELETE while the cluster started must not be undone.
                            // Only the fields readiness owns go onto the stored record: the rest of this snapshot
                            // predates isReady and finalizeCluster, and a PUT or PATCH made since then must stay.
                            store.update(clusterId(cluster), current -> {
                                if (!cluster.getInstanceId().equals(current.getInstanceId())
                                        || !Objects.equals(cluster.getContainerId(), current.getContainerId())) {
                                    return current;
                                }
                                current.setKubeconfig(cluster.getKubeconfig());
                                current.setCaData(cluster.getCaData());
                                current.setProvisioningState("Succeeded");
                                return current;
                            });
                        }
                    }
                });
            } catch (Exception e) {
                LOG.error("Error in AKS readiness poller", e);
            }
        }, 2, 3, TimeUnit.SECONDS);
    }

    // ── Storage helpers ────────────────────────────────────────────────────────

    Optional<ManagedCluster> getCluster(ArmResourceId id) {
        return store.get(id).map(ArmResourceStore.Stored::value);
    }

    private List<ManagedCluster> scanAll() {
        return store.all().stream().map(ArmResourceStore.Stored::value).toList();
    }

    private static ArmResourceId clusterId(String sub, String rg, String clusterName) {
        return ArmResourceId.parse(String.format(
                "/subscriptions/%s/resourceGroups/%s/providers/Microsoft.ContainerService/managedClusters/%s",
                sub, rg, clusterName)).orElseThrow();
    }

    private static ArmResourceId clusterId(ManagedCluster cluster) {
        return ArmResourceId.parse(cluster.armId()).orElseThrow();
    }

    // ── ARM response builders ──────────────────────────────────────────────────

    private Map<String, Object> toArmResponse(ManagedCluster cluster) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("provisioningState", cluster.getProvisioningState());
        props.put("kubernetesVersion", cluster.getKubernetesVersion());
        props.put("currentKubernetesVersion", cluster.getKubernetesVersion());
        props.put("dnsPrefix", cluster.getDnsPrefix());
        props.put("fqdn", cluster.getFqdn());
        props.put("enableRBAC", true);
        // A cluster stored before these were kept gets Azure's defaults.
        props.put("supportPlan",
                Objects.requireNonNullElse(cluster.getSupportPlan(), ManagedCluster.DEFAULT_SUPPORT_PLAN));
        props.put("autoUpgradeProfile", cluster.getAutoUpgradeProfile() != null
                ? cluster.getAutoUpgradeProfile()
                : Map.of("nodeOSUpgradeChannel", ManagedCluster.DEFAULT_NODE_OS_UPGRADE_CHANNEL));
        if (cluster.getDisableLocalAccounts() != null) {
            props.put("disableLocalAccounts", cluster.getDisableLocalAccounts());
        }
        props.put("oidcIssuerProfile", cluster.getOidcIssuerProfile() == null
                ? Map.of("enabled", false) : cluster.getOidcIssuerProfile());
        if (cluster.getSecurityProfile() != null) {
            props.put("securityProfile", cluster.getSecurityProfile());
        }
        if (cluster.getAadProfile() != null) {
            props.put("aadProfile", cluster.getAadProfile());
        }
        props.put("nodeProvisioningProfile", cluster.getNodeProvisioningProfile() != null
                ? cluster.getNodeProvisioningProfile()
                : updatedNodeProvisioningProfile(null, MAPPER.createObjectNode()));
        props.put("nodeResourceGroup",
                "MC_" + cluster.getResourceGroup() + "_" + cluster.getName() + "_" + cluster.getLocation());

        if (cluster.getAgentPoolProfiles() != null) {
            List<Map<String, Object>> poolsOut = new ArrayList<>();
            for (AgentPoolProfile p : cluster.getAgentPoolProfiles()) {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("name", p.getName());
                pm.put("count", p.getCount());
                pm.put("vmSize", p.getVmSize());
                pm.put("osType", p.getOsType());
                pm.put("mode", p.getMode());
                pm.put("type", p.getType());
                pm.put("provisioningState", p.getProvisioningState());
                if (p.getOsDiskSizeGB() != null) {
                    pm.put("osDiskSizeGB", p.getOsDiskSizeGB());
                }
                if (p.getUpgradeSettings() != null) {
                    pm.put("upgradeSettings", p.getUpgradeSettings());
                }
                if (p.getTags() != null && !p.getTags().isEmpty()) {
                    pm.put("tags", p.getTags());
                }
                poolsOut.add(pm);
            }
            props.put("agentPoolProfiles", poolsOut);
        }
        // A cluster stored before networkProfile was kept gets Azure's defaults.
        props.put("networkProfile", cluster.getNetworkProfile() != null
                ? cluster.getNetworkProfile()
                : networkProfile(MAPPER.createObjectNode(), ipv6Seed(cluster)));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", cluster.armId());
        out.put("name", cluster.getName());
        out.put("type", TYPE);
        out.put("location", cluster.getLocation());
        if (cluster.getTags() != null && !cluster.getTags().isEmpty()) {
            out.put("tags", cluster.getTags());
        }
        // A cluster stored before the SKU was kept gets Azure's defaults.
        Map<String, Object> sku = new LinkedHashMap<>();
        sku.put("name", Objects.requireNonNullElse(cluster.getSkuName(), ManagedCluster.DEFAULT_SKU_NAME));
        sku.put("tier", Objects.requireNonNullElse(cluster.getSkuTier(), ManagedCluster.DEFAULT_SKU_TIER));
        out.put("sku", sku);
        if (cluster.getIdentity() != null) {
            out.put("identity", cluster.getIdentity());
        }
        out.put("properties", props);
        return out;
    }

    private Map<String, Object> toAgentPoolArmResponse(String sub, String rg,
                                                         String clusterName, AgentPoolProfile pool) {
        String id = String.format(
                "/subscriptions/%s/resourceGroups/%s/providers/Microsoft.ContainerService" +
                "/managedClusters/%s/agentPools/%s",
                sub, rg, clusterName, pool.getName());
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("count", pool.getCount());
        props.put("vmSize", pool.getVmSize());
        props.put("osType", pool.getOsType());
        props.put("mode", pool.getMode());
        props.put("type", pool.getType());
        props.put("provisioningState", pool.getProvisioningState());
        if (pool.getOsDiskSizeGB() != null) {
            props.put("osDiskSizeGB", pool.getOsDiskSizeGB());
        }
        if (pool.getUpgradeSettings() != null) {
            props.put("upgradeSettings", pool.getUpgradeSettings());
        }
        if (pool.getTags() != null && !pool.getTags().isEmpty()) {
            props.put("tags", pool.getTags());
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("name", pool.getName());
        out.put("type", "Microsoft.ContainerService/managedClusters/agentPools");
        out.put("properties", props);
        return out;
    }

    /** The stored type of the cluster's pool {@code name}, or Azure's default for a new pool. */
    private static String storedPoolType(Optional<ManagedCluster> cluster, String name) {
        return storedPool(cluster, name)
                .map(AgentPoolProfile::getType)
                .orElse(AgentPoolProfile.DEFAULT_TYPE);
    }

    private static Optional<AgentPoolProfile> storedPool(Optional<ManagedCluster> cluster, String name) {
        return cluster.map(ManagedCluster::getAgentPoolProfiles).orElse(List.of()).stream()
                .filter(pool -> pool.getName().equals(name))
                .findFirst();
    }

    /**
     * True when the field carries a value. An explicit JSON null counts as absent, so it takes the
     * same path as an omitted field and keeps what the pool stored.
     */
    private static boolean hasValue(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value != null && !value.isNull();
    }

    /** The requested rolling-upgrade settings as Azure echoes them, or null when they are not an object. */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> upgradeSettings(JsonNode requested) {
        return requested != null && requested.isObject()
                ? new LinkedHashMap<>(MAPPER.convertValue(requested, Map.class))
                : null;
    }

    /**
     * The {@code networkProfile} Azure returns for the one a request sent: the request's settings, with the defaults
     * the ManagedClusters spec declares ({@code podCidr}, {@code serviceCidr}, {@code dnsServiceIP},
     * {@code outboundType}) and those its examples show for a request that leaves them out (a {@code standard} load
     * balancer, IPv4). Pods take addresses from {@code podCidr} only with kubenet or Azure CNI Overlay; plain Azure
     * CNI gives them VNet addresses, so it gets no pod CIDR.
     *
     * <p>The spec declares no plugin default. A create that names no plugin gets Azure CNI Overlay with the Azure
     * dataplane, as the AKS help documents ({@code --network-plugin} "Defaults to azure") and as every
     * {@code az aks create} recording since February 2025 returns (earlier ones returned {@code kubenet}). The
     * recordings also show an {@code azure} plugin getting the {@code azure} dataplane when it names none, and a
     * cluster without a network policy getting {@code none}, or {@code cilium} on the cilium dataplane.
     *
     * <p>Each CIDR comes as a pair, {@code podCidr}/{@code podCidrs} and {@code serviceCidr}/{@code serviceCidrs},
     * which Azure keeps in step (the DualStackNetworking example). An empty list counts as absent (azurerm sends
     * {@code []} for an unset one), either form fills in the other, and the default applies only when neither is
     * sent. {@code dnsServiceIP} defaults to {@code 10.0.0.10} only inside the default service range.
     *
     * <p>A dual-stack cluster ({@code ipFamilies} naming IPv6) gets an IPv6 range beside each IPv4 default, in the
     * order of {@code ipFamilies}: a unique local {@code /64} for pods and {@code /108} for services, the shape the
     * {@code test_aks_create_dualstack_with_default_network} recording returns. Azure picks them at random per
     * cluster; here they come from {@code ipv6Seed}, so they stay the same across reads.
     */
    @SuppressWarnings("unchecked")
    static Map<String, Object> networkProfile(JsonNode requested, String ipv6Seed) {
        Map<String, Object> profile = requested != null && requested.isObject()
                ? new LinkedHashMap<>(MAPPER.convertValue(requested, Map.class))
                : new LinkedHashMap<>();
        if (!(profile.get("networkPlugin") instanceof String s && !s.isBlank())) {
            profile.put("networkPlugin", "azure");
            profile.putIfAbsent("networkPluginMode", "overlay");
        }
        String plugin = (String) profile.get("networkPlugin");
        if ("azure".equalsIgnoreCase(plugin)) {
            profile.putIfAbsent("networkDataplane", "azure");
        }
        boolean cilium = "cilium".equalsIgnoreCase(String.valueOf(profile.get("networkDataplane")));
        profile.putIfAbsent("networkPolicy", cilium ? "cilium" : "none");
        boolean overlay = "overlay".equalsIgnoreCase(String.valueOf(profile.get("networkPluginMode")));
        boolean podRange = "kubenet".equalsIgnoreCase(plugin) || overlay;
        List<?> families = profile.get("ipFamilies") instanceof List<?> l && !l.isEmpty() ? l : List.of("IPv4");
        profile.put("ipFamilies", families);
        byte[] seed = sha256(ipv6Seed == null ? "" : ipv6Seed);
        cidrPair(profile, "podCidr", "podCidrs",
                podRange ? byFamily(families, DEFAULT_POD_CIDR, uniqueLocal(seed, 0) + "/64") : null);
        boolean defaultServiceRange = cidrPair(profile, "serviceCidr", "serviceCidrs",
                byFamily(families, DEFAULT_SERVICE_CIDR, uniqueLocal(seed, 8) + "/108"));
        if (defaultServiceRange && DEFAULT_SERVICE_CIDR.equals(profile.get("serviceCidr"))) {
            profile.putIfAbsent("dnsServiceIP", DEFAULT_DNS_SERVICE_IP);
        }
        profile.putIfAbsent("outboundType", "loadBalancer");
        profile.putIfAbsent("loadBalancerSku", "standard");
        return profile;
    }

    /**
     * Settings that go together: a request that sends one of them replaces the stored values of the others, so a new
     * plugin doesn't keep the old one's mode or dataplane, nor a new range the old one's list or DNS address.
     */
    private static final List<List<String>> NETWORK_SETTING_GROUPS = List.of(
            List.of("networkPlugin", "networkPluginMode", "networkDataplane"),
            List.of("podCidr", "podCidrs"),
            List.of("serviceCidr", "serviceCidrs", "dnsServiceIP"));

    /**
     * The profile to normalize for a PUT: the stored one ({@code null} for a new cluster) with the settings the
     * request sends. A {@code null}, blank or empty value counts as not sent (azurerm sends {@code []} for an unset
     * list).
     */
    private static Map<String, Object> updatedProfile(Map<String, Object> stored, JsonNode request) {
        Map<String, Object> sent = new LinkedHashMap<>();
        request.properties().forEach(field -> {
            JsonNode value = field.getValue();
            boolean unset = value.isNull() || value.isString() && value.asString().isBlank()
                    || value.isArray() && value.isEmpty();
            if (!unset) {
                sent.put(field.getKey(), MAPPER.convertValue(value, Object.class));
            }
        });
        Map<String, Object> profile = stored != null ? new LinkedHashMap<>(stored) : new LinkedHashMap<>();
        for (List<String> group : NETWORK_SETTING_GROUPS) {
            if (group.stream().anyMatch(sent::containsKey)) {
                group.forEach(profile::remove);
            }
        }
        profile.putAll(sent);
        return profile;
    }

    /** What makes a cluster's IPv6 ranges its own: its instance id, or its name for one stored without one. */
    private static String ipv6Seed(ManagedCluster cluster) {
        return cluster.getInstanceId() != null ? cluster.getInstanceId() : cluster.getName();
    }

    /** The default range for each family in {@code families}, in that order: {@code ipv4}, or {@code ipv6}. */
    private static List<String> byFamily(List<?> families, String ipv4, String ipv6) {
        List<String> ranges = new ArrayList<>();
        for (Object family : families) {
            String range = "IPv6".equalsIgnoreCase(String.valueOf(family)) ? ipv6 : ipv4;
            if (!ranges.contains(range)) {
                ranges.add(range);
            }
        }
        return ranges;
    }

    /** A unique local (RFC 4193, {@code fd00::/8}) /64 prefix from {@code seed}'s bytes 
     * {@code [offset, offset + 7)}. */
    private static String uniqueLocal(byte[] seed, int offset) {
        StringBuilder prefix = new StringBuilder("fd").append(String.format("%02x", seed[offset] & 0xff));
        for (int i = 1; i < 7; i += 2) {
            prefix.append(':').append(Integer.toHexString(((seed[offset + i] & 0xff) << 8) | (seed[offset + i + 1] & 0xff)));
        }
        return prefix.append("::").toString();
    }

    private static byte[] sha256(String value) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private static final String DEFAULT_POD_CIDR = "10.244.0.0/16";
    private static final String DEFAULT_SERVICE_CIDR = "10.0.0.0/16";
    private static final String DEFAULT_DNS_SERVICE_IP = "10.0.0.10";

    /**
     * Keeps {@code single} and {@code list} in step: a list without the single value gives it its first entry, a
     * single value without a (non-empty) list becomes the list, and with neither, {@code fallback} fills the list and
     * its first entry the single value, when there is one. Returns whether {@code fallback} was used.
     */
    private static boolean cidrPair(Map<String, Object> profile, String single, String list, List<String> fallback) {
        String value = profile.get(single) instanceof String s && !s.isBlank() ? s : null;
        List<?> values = profile.get(list) instanceof List<?> l && !l.isEmpty() ? l : null;
        if (value == null && values != null) {
            profile.put(single, values.getFirst());
        } else if (value != null && values == null) {
            profile.put(list, List.of(value));
        } else if (value == null) {
            if (fallback == null) {
                return false;
            }
            profile.put(single, fallback.getFirst());
            profile.put(list, fallback);
            return true;
        }
        return false;
    }

    // ── Mock kubeconfig ────────────────────────────────────────────────────────

    private static String mockKubeconfig(ManagedCluster cluster) {
        String endpoint = cluster.getEndpoint() != null
                ? cluster.getEndpoint()
                : "https://localhost:6443";
        String yaml = String.format("""
                apiVersion: v1
                clusters:
                - cluster:
                    server: %s
                    insecure-skip-tls-verify: true
                  name: %s
                contexts:
                - context:
                    cluster: %s
                    user: clusterAdmin_%s
                  name: %s
                current-context: %s
                kind: Config
                preferences: {}
                users:
                - name: clusterAdmin_%s
                  user:
                    token: floci-az-mock-token
                """,
                endpoint, cluster.getName(), cluster.getName(),
                cluster.getName(), cluster.getName(), cluster.getName(),
                cluster.getName());
        return Base64.getEncoder().encodeToString(yaml.getBytes(StandardCharsets.UTF_8));
    }

    // ── Path parsing helpers ───────────────────────────────────────────────────

    private static String extractAksPath(String fullPath) {
        if (fullPath == null) { return ""; }
        return ArmPaths.afterProvider(fullPath, "Microsoft.ContainerService", fullPath);
    }

    private static String extractSubscriptionId(String fullPath) {
        return ArmPaths.segmentAfter(fullPath, "subscriptions", "default");
    }

    private static String extractResourceGroup(String fullPath) {
        return ArmPaths.resourceGroup(fullPath, "default");
    }

    private static String segment(String path, int index) {
        String[] parts = path.split("/");
        return index < parts.length ? parts[index] : "";
    }

    private static Map<String, String> parseTags(JsonNode tagsNode) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (tagsNode != null && tagsNode.isObject()) {
            tagsNode.properties().iterator().forEachRemaining(e -> tags.put(e.getKey(), e.getValue().asString()));
        }
        return tags;
    }

    private JsonNode readBody(InputStream stream) {
        try {
            if (stream == null || stream.available() == 0) { return MAPPER.createObjectNode(); }
            return MAPPER.readTree(stream);
        } catch (Exception e) {
            return MAPPER.createObjectNode();
        }
    }

    // ── Standard error responses ───────────────────────────────────────────────

    private static Response notFound(String message) {
        return ArmErrors.notFound(message);
    }

    /**
     * A {@code 400} when the request's {@code sku} is sent but isn't an object, or one of its members is sent but
     * isn't a non-empty string; else null. A missing or {@code null} sku or member counts as left out.
     */
    private static Response invalidSku(JsonNode sku) {
        if (sku.isMissingNode() || sku.isNull()) {
            return null;
        }
        if (!sku.isObject()) {
            return badRequest("The property 'sku' must be an object.");
        }
        for (String member : List.of("name", "tier")) {
            JsonNode value = sku.path(member);
            if (!value.isMissingNode() && !value.isNull() && (!value.isString() || value.asString().isBlank())) {
                return badRequest("The property 'sku." + member + "' must be a non-empty string.");
            }
        }
        return null;
    }

    /** {@code node} as plain maps, lists and values; {@code null} when it is missing or JSON null. */
    private static Object plain(JsonNode node) {
        return node.isMissingNode() || node.isNull() ? null : MAPPER.convertValue(node, Object.class);
    }

    /** The node's text when it is a non-blank string, else {@code null} (left out). */
    private static String nonBlankString(JsonNode node) {
        return node.isString() && !node.asString().isBlank() ? node.asString() : null;
    }

    /**
     * The auto-upgrade profile to store: the members {@code sent} names over the {@code stored} profile (a null member
     * removes it), with Azure's {@code nodeOSUpgradeChannel} default when neither has one. A PUT that sends no object
     * keeps the stored profile. {@code upgradeChannel} is never filled in: Azure leaves it out when it was not sent.
     */
    private static Map<String, Object> updatedAutoUpgradeProfile(Map<String, Object> stored, JsonNode sent) {
        if (!sent.isObject() && stored != null) {
            return stored;
        }
        Map<String, Object> profile = withSentMembers(stored, sent);
        profile.putIfAbsent(NODE_OS_UPGRADE_CHANNEL, ManagedCluster.DEFAULT_NODE_OS_UPGRADE_CHANNEL);
        // The legacy node-image cluster channel sets the node OS channel to NodeImage.
        if (LEGACY_NODE_IMAGE_CHANNEL.equals(profile.get(UPGRADE_CHANNEL))) {
            profile.put(NODE_OS_UPGRADE_CHANNEL, ManagedCluster.DEFAULT_NODE_OS_UPGRADE_CHANNEL);
        }
        return profile;
    }

    /**
     * Why the PUT cannot set its node OS channel: it asks for one other than NodeImage while the legacy
     * {@code node-image} cluster channel stays selected, which Azure does not allow.
     */
    private static Optional<String> lockedNodeOsChannel(Map<String, Object> profile, JsonNode sent) {
        JsonNode channel = sent.path(NODE_OS_UPGRADE_CHANNEL);
        if (LEGACY_NODE_IMAGE_CHANNEL.equals(profile.get(UPGRADE_CHANNEL)) && channel.isString()
                && !ManagedCluster.DEFAULT_NODE_OS_UPGRADE_CHANNEL.equals(channel.asString())) {
            return Optional.of("The node OS upgrade channel '" + channel.asString() + "' cannot be set while the "
                    + "cluster upgrade channel is 'node-image': that channel keeps the node OS channel at 'NodeImage'.");
        }
        return Optional.empty();
    }

    /**
     * The Entra ID profile to store: the members {@code sent} names over the {@code stored} profile, with the request's
     * tenant when neither names one, as Azure uses the deployment subscription's. A PUT that sends no object keeps the
     * stored profile, or none. The legacy {@code serverAppSecret} is not kept: Azure never returns it.
     */
    private static Map<String, Object> updatedAadProfile(Map<String, Object> stored, JsonNode sent,
                                                         ScopeContext scope) {
        if (!sent.isObject()) {
            return stored;
        }
        Map<String, Object> profile = withSentMembers(stored, sent);
        profile.remove("serverAppSecret");
        if (!profile.containsKey("tenantID") && scope != null && scope.tenantId() != null) {
            profile.put("tenantID", scope.tenantId());
        }
        return profile;
    }

    /**
     * The node provisioning profile to store: the members {@code sent} names over the {@code stored} profile, with
     * Azure's defaults for any neither has ({@code mode} Manual, {@code defaultNodePools} Auto). A PUT that sends no
     * object keeps the stored profile.
     */
    private static Map<String, Object> updatedNodeProvisioningProfile(Map<String, Object> stored, JsonNode sent) {
        if (!sent.isObject() && stored != null) {
            return stored;
        }
        Map<String, Object> profile = withSentMembers(stored, sent);
        profile.putIfAbsent("mode", ManagedCluster.DEFAULT_NODE_PROVISIONING_MODE);
        profile.putIfAbsent("defaultNodePools", ManagedCluster.DEFAULT_NODE_PROVISIONING_NODE_POOLS);
        return profile;
    }

    /** A copy of {@code stored} (empty when null) with the members {@code sent} names; a null member removes it. */
    private static Map<String, Object> withSentMembers(Map<String, Object> stored, JsonNode sent) {
        Map<String, Object> profile = stored != null ? new LinkedHashMap<>(stored) : new LinkedHashMap<>();
        if (sent.isObject()) {
            for (Map.Entry<String, JsonNode> member : sent.properties()) {
                if (member.getValue().isNull()) {
                    profile.remove(member.getKey());
                } else {
                    profile.put(member.getKey(), MAPPER.convertValue(member.getValue(), Object.class));
                }
            }
        }
        return profile;
    }

    /**
     * Why a managed cluster cannot take the identity block {@link ArmIdentities#malformed} accepted: AKS has no
     * combined {@code SystemAssigned, UserAssigned} type, {@code userAssignedIdentities} must be an object of objects,
     * and a cluster's control plane takes one user-assigned identity at most.
     */
    private static Optional<String> unsupportedIdentity(Object sent) {
        if (!(sent instanceof Map<?, ?> identity)) {
            return Optional.empty();
        }
        if (ArmIdentities.type(identity.get("type")).filter(ArmIdentities.SYSTEM_AND_USER_ASSIGNED::equals)
                .isPresent()) {
            return Optional.of("The identity type '" + identity.get("type") + "' is not supported for a managed "
                    + "cluster: it must be one of None, SystemAssigned, UserAssigned.");
        }
        Object assigned = identity.get("userAssignedIdentities");
        if (assigned == null) {
            return Optional.empty();
        }
        if (!(assigned instanceof Map<?, ?> entries)) {
            return Optional.of("The property 'identity.userAssignedIdentities' must be an object.");
        }
        long kept = 0;
        for (Object value : entries.values()) {
            if (value == null) {
                continue;
            }
            if (!(value instanceof Map<?, ?>)) {
                return Optional.of("Each entry of 'identity.userAssignedIdentities' must be an object or null.");
            }
            kept++;
        }
        if (kept > 1) {
            return Optional.of("Only one user assigned identity is allowed for a managed cluster.");
        }
        return Optional.empty();
    }

    /**
     * Why the PUT's {@code supportPlan} or {@code autoUpgradeProfile} is not one a client could read back: a plan or
     * channel that is sent but is not a non-empty string, or a profile that is not an object. A missing or null value
     * counts as left out. The values themselves are not checked against the enums, which the spec declares
     * extensible ({@code modelAsString}).
     */
    private static Optional<String> malformedSupportPlanOrUpgradeProfile(JsonNode props) {
        if (!isNonBlankStringOrAbsent(props.path("supportPlan"))) {
            return Optional.of("The property 'properties.supportPlan' must be a non-empty string.");
        }
        JsonNode profile = props.path("autoUpgradeProfile");
        if (profile.isMissingNode() || profile.isNull()) {
            return Optional.empty();
        }
        if (!profile.isObject()) {
            return Optional.of("The property 'properties.autoUpgradeProfile' must be an object.");
        }
        for (String member : List.of(UPGRADE_CHANNEL, NODE_OS_UPGRADE_CHANNEL)) {
            if (!isNonBlankStringOrAbsent(profile.path(member))) {
                return Optional.of("The property 'properties.autoUpgradeProfile." + member
                        + "' must be a non-empty string.");
            }
        }
        return Optional.empty();
    }

    /**
     * Why the PUT's {@code disableLocalAccounts}, {@code aadProfile} or {@code nodeProvisioningProfile} is not one a
     * client could read back: a flag that is sent but is not a boolean, a profile that is not an object, or a member of
     * the wrong type. A missing or null value counts as left out. The node provisioning values are not checked against
     * their enums, which the spec declares extensible.
     */
    private static Optional<String> malformedLocalAccountsAadOrNodeProvisioning(JsonNode props) {
        if (!isBooleanOrAbsent(props.path("disableLocalAccounts"))) {
            return Optional.of("The property 'properties.disableLocalAccounts' must be a boolean.");
        }
        Optional<String> malformedAad = malformedAadProfile(props.path("aadProfile"));
        if (malformedAad.isPresent()) {
            return malformedAad;
        }
        JsonNode profile = props.path("nodeProvisioningProfile");
        if (profile.isMissingNode() || profile.isNull()) {
            return Optional.empty();
        }
        if (!profile.isObject()) {
            return Optional.of("The property 'properties.nodeProvisioningProfile' must be an object.");
        }
        for (String member : List.of("mode", "defaultNodePools")) {
            if (!isNonBlankStringOrAbsent(profile.path(member))) {
                return Optional.of("The property 'properties.nodeProvisioningProfile." + member
                        + "' must be a non-empty string.");
            }
        }
        return Optional.empty();
    }

    private static Optional<String> malformedPoolTags(JsonNode pools) {
        for (int i = 0; i < pools.size(); i++) {
            Optional<String> malformed = malformedTags(pools.path(i).path("tags"),
                    "properties.agentPoolProfiles[" + i + "].tags");
            if (malformed.isPresent()) {
                return malformed;
            }
        }
        return Optional.empty();
    }

    /** Why {@code tags} cannot be stored: anything but an object of strings. Absent and null are fine. */
    private static Optional<String> malformedTags(JsonNode tags, String path) {
        if (tags.isMissingNode() || tags.isNull()) {
            return Optional.empty();
        }
        if (!tags.isObject()) {
            return Optional.of("The property '" + path + "' must be an object.");
        }
        return tags.valueStream().allMatch(JsonNode::isString)
                ? Optional.empty()
                : Optional.of("Every value of '" + path + "' must be a string.");
    }

    private static Optional<String> malformedAadProfile(JsonNode profile) {
        if (profile.isMissingNode() || profile.isNull()) {
            return Optional.empty();
        }
        if (!profile.isObject()) {
            return Optional.of("The property 'properties.aadProfile' must be an object.");
        }
        for (String member : List.of("managed", "enableAzureRBAC")) {
            if (!isBooleanOrAbsent(profile.path(member))) {
                return Optional.of("The property 'properties.aadProfile." + member + "' must be a boolean.");
            }
        }
        if (!isNonBlankStringOrAbsent(profile.path("tenantID"))) {
            return Optional.of("The property 'properties.aadProfile.tenantID' must be a non-empty string.");
        }
        JsonNode groups = profile.path("adminGroupObjectIDs");
        if (groups.isMissingNode() || groups.isNull()) {
            return Optional.empty();
        }
        if (!groups.isArray()) {
            return Optional.of("The property 'properties.aadProfile.adminGroupObjectIDs' must be an array.");
        }
        for (JsonNode group : groups) {
            if (nonBlankString(group) == null) {
                return Optional.of("Each entry of 'properties.aadProfile.adminGroupObjectIDs' must be a non-empty "
                        + "string.");
            }
        }
        return Optional.empty();
    }

    private static boolean isNonBlankStringOrAbsent(JsonNode value) {
        return value.isMissingNode() || value.isNull() || (value.isString() && !value.asString().isBlank());
    }

    private static boolean isBooleanOrAbsent(JsonNode value) {
        return value.isMissingNode() || value.isNull() || value.isBoolean();
    }

    private static Response badRequest(String message) {
        return ArmErrors.error(400, "InvalidRequest", message);
    }

    private static Response methodNotAllowed() {
        return Response.status(405).entity(Map.of("error", "Method not allowed"))
                .type("application/json").build();
    }

    /**
     * Removes every cluster's k3s container and data volume, then wipes all AKS data. Used by
     * {@code POST /_floci/state/reset}: a record dropped without its container leaves the container running, and nothing
     * removes it later. {@code keepRunningOnShutdown} does not apply, since no record is left to reach it.
     */
    public void clear() {
        if (!config.services().aks().mocked()) {
            scanAll().forEach(cluster -> {
                try {
                    clusterManager.removeCluster(cluster);
                } catch (Exception e) {
                    LOG.warnv("Error removing k3s container for AKS cluster {0} during reset: {1}", cluster.getName(),
                            e.getMessage());
                }
            });
        }
        store.clear();
    }

    // ── StoreIndexSource ────────────────────────────────────────────────

    @Override
    public boolean indexEnabled() {
        return config.services().aks().enabled();
    }


    @Override
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return store.list(scope).stream()
                .map(ArmResourceStore.Stored::value)
                .map(cluster -> ArmResources.indexEntry(cluster.armId(), cluster.getName(), TYPE,
                        cluster.getLocation(), cluster.getTags()))
                .toList();
    }
}
