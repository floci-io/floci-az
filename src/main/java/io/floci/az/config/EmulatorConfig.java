package io.floci.az.config;

import io.smallrye.config.ConfigMapping;
import io.smallrye.config.WithDefault;
import io.smallrye.config.WithName;
import io.smallrye.config.WithParentName;

import java.util.List;
import java.util.Map;
import java.util.Optional;

@ConfigMapping(prefix = "floci-az")
public interface EmulatorConfig {

    @WithDefault("4577")
    int port();

    @WithDefault("http://localhost:4577")
    String baseUrl();

    /**
     * When set, overrides the hostname in base-url for URLs returned in API responses.
     */
    Optional<String> hostname();

    DnsConfig dns();

    /**
     * Returns the effective base URL, taking hostname into account.
     */
    default String effectiveBaseUrl() {
        return hostname()
                .map(h -> baseUrl().replaceFirst("://[^:/]+(:\\d+)?", "://" + h + "$1"))
                .orElse(baseUrl());
    }

    /**
     * Returns the HTTPS variant of base-url (http → https). Only meaningful when
     * {@code tls().enabled()} is true — the TlsProxyServer serves HTTPS on the same port.
     */
    default String baseUrlHttps() {
        return effectiveBaseUrl().replaceFirst("^http://", "https://");
    }

    TlsConfig tls();

    StorageConfig storage();

    ServicesConfig services();

    AuthConfig auth();

    DockerConfig docker();

    UiConfig ui();

    CloudConfig cloud();

    /**
     * Tenants the directory holds besides the default one ({@code services.entra.default-tenant-id}, which
     * always exists). An entry with the default tenant's id overrides its display name, domain or cloud.
     */
    List<TenantConfig> tenants();

    /**
     * Subscriptions the directory holds besides the default one ({@code services.arm.default-subscription-id},
     * which always exists). An entry with the default subscription's id overrides its tenant, name or state.
     */
    List<SubscriptionConfig> subscriptions();

    /**
     * {@code compat} (default), {@code azure} or {@code strict}: how closely floci-az follows Azure where Azure
     * differs from what floci-az has always answered. Each {@link #parityOverrides() override} defaults from it.
     */
    @WithDefault("compat")
    ParityLevel parity();

    /** Fine-grained switches, each defaulting from {@link #parity()}; read them through the resolvers below. */
    ParityOverridesConfig parityOverrides();

    /**
     * Whether {@code GET /subscriptions} also lists subscriptions registered on first use, and
     * {@code GET /subscriptions/{sub}} echoes the directory's id rather than the path's spelling. On from
     * {@code parity: azure}; {@code parity-overrides.subscription-listing} overrides it either way.
     */
    default boolean subscriptionListing() {
        return parityOverrides().subscriptionListing().orElse(parity().includes(ParityLevel.AZURE));
    }

    /**
     * Whether an ARM request naming a subscription the directory does not hold is refused with
     * {@code 404 SubscriptionNotFound} instead of registering it on first use. On from {@code parity: strict};
     * {@code parity-overrides.strict-subscriptions} overrides it either way.
     */
    default boolean strictSubscriptions() {
        return parityOverrides().strictSubscriptions().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether resource groups behave as Azure's where that differs from what floci-az has always answered: a
     * re-PUT is {@code 200} rather than {@code 201}, a {@code GET} of a missing group is
     * {@code 404 ResourceGroupNotFound}, a child PUT under a missing group creates the group once the child is
     * created, and groups are kept in the directory store, so they persist under the directory's storage mode.
     * On from {@code parity: azure}; {@code parity-overrides.resource-group-semantics} overrides it either way.
     * Tags, {@code managedBy}, {@code PATCH} and {@code HEAD} do not depend on it.
     */
    default boolean resourceGroupSemantics() {
        return parityOverrides().resourceGroupSemantics().orElse(parity().includes(ParityLevel.AZURE));
    }

    /**
     * Whether a resource-group {@code DELETE} is Azure's long-running operation: {@code 202} with a
     * {@code Location} to poll, every resource in the group deleted first, and {@code 404 ResourceGroupNotFound}
     * for a missing group; the generic resource listings then also show the resources that cascade sees. On from
     * {@code parity: azure}; {@code parity-overrides.resource-group-delete} overrides it either way.
     */
    default boolean resourceGroupDelete() {
        return parityOverrides().resourceGroupDelete().orElse(parity().includes(ParityLevel.AZURE));
    }

    /**
     * Whether a request for a resource under a resource group that does not exist (a PUT, a read, an action or
     * a delete) is refused with {@code 404 ResourceGroupNotFound}. On from {@code parity: strict};
     * {@code parity-overrides.strict-resource-groups} overrides it either way.
     */
    default boolean strictResourceGroups() {
        return parityOverrides().strictResourceGroups().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether resource providers start {@code NotRegistered} in each subscription, so a request for a resource
     * type of an unregistered namespace is refused with {@code 409 MissingSubscriptionRegistration} until the
     * namespace is registered. On from {@code parity: strict}; {@code parity-overrides.strict-providers}
     * overrides it either way.
     */
    default boolean strictProviders() {
        return parityOverrides().strictProviders().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether a PUT whose resource name breaks its type's naming rule is refused with {@code 400} before its
     * handler runs. On from {@code parity: strict}; {@code parity-overrides.strict-names} overrides it either way.
     */
    default boolean strictNames() {
        return parityOverrides().strictNames().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether an ARM request whose Bearer token is missing, not signed by the Entra signing key, expired, or issued
     * for another audience is refused with {@code 401}. On from {@code parity: strict} or
     * {@code entra.validate-tokens}; {@code parity-overrides.strict-tokens} overrides both either way.
     */
    default boolean strictTokens() {
        return parityOverrides().strictTokens()
            .orElse(parity().includes(ParityLevel.STRICT) || services().entra().validateTokens());
    }

    /**
     * Whether ARM locations are canonical, as Azure stores them: a PUT or PATCH body's {@code location} is
     * normalized for the subscription's cloud ({@code "East US"} becomes {@code eastus}) before its handler runs,
     * so it is stored and echoed that way and every name built from it (ACI and AKS FQDNs, the AKS node resource
     * group) uses it; a type that inherits its group's location gets it when the body names none, and a global
     * type gets {@code global}. On from {@code parity: azure}; {@code parity-overrides.location-normalize}
     * overrides it either way.
     */
    default boolean locationNormalize() {
        return parityOverrides().locationNormalize().orElse(parity().includes(ParityLevel.AZURE));
    }

    /**
     * Whether a resource PUT naming a location its subscription's cloud does not offer is refused with
     * {@code 400 NoRegisteredProviderFound}, Azure's answer. On from {@code parity: strict};
     * {@code parity-overrides.strict-locations} overrides it either way.
     */
    default boolean strictLocations() {
        return parityOverrides().strictLocations().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether ARM answers as the caller's tenant: the {@code tid} of a Bearer token is read, unverified, as a hint
     * of who is calling; {@code GET /subscriptions} lists that tenant's subscriptions (the default subscription when
     * it owns none), and a subscription seen for the first time is registered under it. {@code GET /tenants} keeps
     * listing every tenant, since every tenant is reachable from any identity in the emulator. On from {@code parity: azure}; {@code parity-overrides.tenant-scoping}
     * overrides it either way.
     */
    default boolean tenantScoping() {
        return parityOverrides().tenantScoping().orElse(parity().includes(ParityLevel.AZURE));
    }

    /**
     * Whether the data plane of a search service checks its caller: the service must exist, and an {@code api-key}
     * must be one of its admin keys. On from {@code parity: strict};
     * {@code parity-overrides.strict-search-keys} overrides it either way.
     */
    default boolean strictSearchKeys() {
        return parityOverrides().strictSearchKeys().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether the Blob, Queue and Table data planes refuse a Shared Key, Shared Key Lite or account SAS request that
     * none of the account's current keys signed, or a Shared Key request dated more than 15 minutes ago, and whether
     * the Queue and Table data planes refuse a SAS outside its start and expiry time. On from
     * {@code parity: strict}; {@code parity-overrides.strict-storage-keys} overrides it either way. The Blob service
     * checks every SAS it serves either way.
     */
    default boolean strictStorageKeys() {
        return parityOverrides().strictStorageKeys().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether a diagnostic setting is refused as Azure refuses it: a category the scope does not offer, retention
     * asked for, or a data sink another setting of the resource already uses for the same category. On from
     * {@code parity: strict}; {@code parity-overrides.strict-diagnostic-settings} overrides it either way.
     */
    default boolean strictDiagnosticSettings() {
        return parityOverrides().strictDiagnosticSettings().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * Whether the Blob, Queue and Table data planes refuse a request they cannot tie to a credential: an anonymous
     * request (Blob serves one only where the container's public access level allows the read; Queue and Table have
     * no public access), a Shared Key or account SAS no current account key signed, a service or user delegation SAS
     * whose signature does not match or that does not grant the operation, and a Bearer token this emulator's Entra
     * did not issue for storage. On from {@code parity: strict}; {@code parity-overrides.strict-storage-access}
     * overrides it either way.
     */
    default boolean strictStorageAccess() {
        return parityOverrides().strictStorageAccess().orElse(parity().includes(ParityLevel.STRICT));
    }

    /**
     * {@code floci-az.parity-overrides}: each switch is unset by default and then follows {@link #parity()}.
     * Later phases add their own switches here.
     */
    interface ParityOverridesConfig {
        /** Default: on from {@code parity: strict} or {@code entra.validate-tokens}. Read through {@link EmulatorConfig#strictTokens()}. */
        Optional<Boolean> strictTokens();

        /** Default: on from {@code parity: azure}. Read through {@link EmulatorConfig#subscriptionListing()}. */
        Optional<Boolean> subscriptionListing();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictSubscriptions()}. */
        Optional<Boolean> strictSubscriptions();

        /** Default: on from {@code parity: azure}. Read through {@link EmulatorConfig#resourceGroupSemantics()}. */
        Optional<Boolean> resourceGroupSemantics();

        /** Default: on from {@code parity: azure}. Read through {@link EmulatorConfig#resourceGroupDelete()}. */
        Optional<Boolean> resourceGroupDelete();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictResourceGroups()}. */
        Optional<Boolean> strictResourceGroups();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictProviders()}. */
        Optional<Boolean> strictProviders();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictNames()}. */
        Optional<Boolean> strictNames();

        /** Default: on from {@code parity: azure}. Read through {@link EmulatorConfig#locationNormalize()}. */
        Optional<Boolean> locationNormalize();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictLocations()}. */
        Optional<Boolean> strictLocations();

        /** Default: on from {@code parity: azure}. Read through {@link EmulatorConfig#tenantScoping()}. */
        Optional<Boolean> tenantScoping();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictSearchKeys()}. */
        Optional<Boolean> strictSearchKeys();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictStorageKeys()}. */
        Optional<Boolean> strictStorageKeys();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictDiagnosticSettings()}. */
        Optional<Boolean> strictDiagnosticSettings();

        /** Default: on from {@code parity: strict}. Read through {@link EmulatorConfig#strictStorageAccess()}. */
        Optional<Boolean> strictStorageAccess();
    }

    /** The cloud a tenant lives in when nothing else names one. */
    interface CloudConfig {
        /** A cloud name from the bundled catalog: {@code AzureCloud}, {@code AzureUSGovernment} or {@code AzureChinaCloud}. */
        @WithName("default")
        @WithDefault("AzureCloud")
        String defaultCloud();

        /**
         * Per-cloud settings keyed by catalog cloud name, compared case-insensitively:
         * {@code floci-az.cloud.AzureCloud.default-location}. Read through {@code CloudDefaults}.
         */
        @WithParentName
        Map<String, CloudSettings> clouds();
    }

    /** Settings for one cloud of the catalog. */
    interface CloudSettings {
        /** The location a resource or resource group gets when its request names none; the catalog's when absent. */
        Optional<String> defaultLocation();
    }

    /** One configured tenant; only {@code id} is required. */
    interface TenantConfig {
        String id();

        Optional<String> displayName();

        Optional<String> defaultDomain();

        /** The tenant's cloud; the default cloud when absent. */
        Optional<String> cloud();
    }

    /** One configured subscription; only {@code id} is required. */
    interface SubscriptionConfig {
        String id();

        /** The owning tenant, which must be the default tenant or a configured one; the default tenant when absent. */
        Optional<String> tenantId();

        Optional<String> displayName();

        /** {@code Enabled} (default), {@code Warned}, {@code PastDue}, {@code Disabled} or {@code Deleted}. */
        Optional<String> state();
    }

    interface StorageConfig {
        /** Supported modes: memory, persistent, hybrid, wal */
        @WithDefault("memory")
        String mode();

        @WithDefault("./data")
        String persistentPath();

        /** The path on the host machine where data is stored. Useful for Docker-in-Docker. */
        @WithDefault("${floci-az.storage.persistent-path}")
        String hostPersistentPath();

        /**
         * When {@code true}, named volumes are removed immediately after a child container stops
         * on resource delete. In {@code memory} storage mode volumes are always removed regardless
         * of this flag. Defaults to {@code false} to match real Azure behaviour (data survives delete).
         */
        @WithDefault("false")
        boolean pruneVolumesOnDelete();

        WalConfig wal();

        HybridConfig hybrid();

        ServicesStorageConfig services();
    }

    interface ServicesStorageConfig {
        ServiceStorageConfig blob();
        ServiceStorageConfig queue();
        ServiceStorageConfig table();
        ServiceStorageConfig appConfig();
        ServiceStorageConfig cosmos();
        ServiceStorageConfig keyVault();
        ServiceStorageConfig serviceBus();
        ServiceStorageConfig sql();
        ServiceStorageConfig monitor();
        ServiceStorageConfig containerApps();
        ServiceStorageConfig email();
        ServiceStorageConfig search();
        ServiceStorageConfig iothub();
        ServiceStorageConfig cognitiveServices();
        ServiceStorageConfig directory();
    }

    interface ServiceStorageConfig {
        /** When present, overrides the global storage mode for this service. */
        Optional<String> mode();

        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface WalConfig {
        @WithDefault("30000")
        long compactionIntervalMs();
    }

    interface HybridConfig {
        @WithDefault("5000")
        long flushIntervalMs();
    }

    interface EmailServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    /** Azure AI services and Azure OpenAI: Microsoft.CognitiveServices accounts and deployments on ARM. */
    interface CognitiveServicesServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    /**
     * Azure IoT Hub: Microsoft.Devices/IotHubs on ARM, and on each hub's host name its device identity registry,
     * device telemetry over HTTPS and message routing.
     */
    interface IotHubServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** Device telemetry over MQTT: an Artemis broker per hub. */
        IotHubMqttConfig mqtt();
    }

    /**
     * MQTT telemetry ingress. Off by default: each hub then runs its own Artemis container, which needs Docker and
     * about 300 MB.
     */
    interface IotHubMqttConfig {
        @WithDefault("false")
        boolean enabled();

        /**
         * The TLS port devices connect to, as they connect to {@code {hub}.azure-devices.net:8883}. Needs
         * {@code floci-az.tls.enabled}, whose CA devices trust. 0 picks a free port.
         */
        @WithDefault("8883")
        int port();

        /**
         * The broker image. IoT Hub uses only Artemis's plugin API, not the patched AMQP jars the Event Hubs and
         * Service Bus brokers depend on, so another Artemis version with the same layout works too.
         */
        @WithDefault("apache/artemis:2.57.0")
        String artemisImage();

        /**
         * How many bytes of telemetry a hub's broker holds before floci-az has taken them. A device that publishes
         * at QoS 1 into a full backlog is disconnected without a PUBACK, and so publishes again.
         */
        @WithDefault("10485760")
        long maxPendingBytes();
    }

    /** Azure AI Search: Microsoft.Search/searchServices on ARM, and its data plane. */
    interface SearchServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /** The Solr sidecar that runs the queries. */
        SearchEngineConfig engine();

        /** What turns the text and images of vector queries into vectors. */
        SearchVectorizerConfig vectorizer();
    }

    /**
     * The embedding model behind a vector query of kind {@code text}, {@code imageUrl} or {@code imageBinary}, in
     * place of the model the index's vectorizer names. A {@code customWebApi} vectorizer is always called at its own
     * URI, as Azure calls it.
     */
    interface SearchVectorizerConfig {
        /**
         * {@code mock}: a deterministic vector computed from the text or the image's bytes, sized to the field.
         * {@code proxy}: text goes to an OpenAI-compatible {@code /embeddings} endpoint; images stay on the mock.
         */
        @WithDefault("mock")
        String mode();

        /** The base URL of the OpenAI-compatible endpoint, {@code http://localhost:11434/v1} for Ollama. */
        Optional<String> proxyUrl();

        /** Sent as {@code Authorization: Bearer}, when set. */
        Optional<String> proxyApiKey();

        /** The model to ask for; when unset, the vectorizer's own {@code modelName} or deployment. */
        Optional<String> proxyModel();

        /** How long a call to an embedding endpoint or an image URL may take. */
        @WithDefault("30")
        int timeoutSeconds();

        /**
         * {@code false}: an {@code imageUrl} query, and each redirect it follows, may lead only to public addresses,
         * as Azure, fetching from the internet, reaches no private network. {@code true} lets it reach loopback and
         * private addresses too, for images served on the developer's machine or network.
         */
        @WithDefault("false")
        boolean allowPrivateImageUrls();
    }

    /**
     * The Solr container behind Azure AI Search queries. It is pulled and started only once a search service exists,
     * and removed when the last one is deleted.
     */
    interface SearchEngineConfig {
        /** {@code false}: Solr is never pulled or started, and the query endpoints answer 503. */
        @WithDefault("true")
        boolean enabled();

        @WithDefault("solr:10.1.0-slim")
        String image();

        /** Solr's JVM heap, as {@code SOLR_HEAP} takes it. */
        @WithDefault("256m")
        String heap();

        /** How long a query waits for the container to be pulled and started before it answers 503. */
        @WithDefault("120")
        int startTimeoutSeconds();
    }

    interface ServicesConfig {
        BlobServiceConfig      blob();
        QueueServiceConfig     queue();
        TableServiceConfig     table();
        FunctionsConfig        functions();
        AppConfigServiceConfig appConfig();
        SignalRConfig          signalr();
        CosmosServiceConfig    cosmos();
        KeyVaultConfig         keyVault();
        EventHubConfig         eventHub();
        SqlServiceConfig       sql();
        PostgresServiceConfig  postgres();
        MySqlServiceConfig     mysql();
        MariaDbServiceConfig   mariaDb();
        ServiceBusConfig       serviceBus();
        AksConfig              aks();
        AciConfig              aci();
        VmConfig               vm();
        ApimConfig             apim();
        RedisConfig            redis();
        AcrConfig              acr();
        MonitorConfig          monitor();
        EntraConfig            entra();
        GraphConfig            graph();
        ArmConfig              arm();
        NetworkConfig          network();
        EventGridConfig        eventGrid();
        ManagedIdentityConfig  managedIdentity();
        DeploymentsConfig      deployments();
        ContainerAppsConfig    containerApps();
        AppServiceConfig       appService();
        PolicyConfig           policy();
        AuthorizationConfig    authorization();
        ResourceGraphConfig    resourceGraph();
        ManagementGroupsConfig managementGroups();

        /** Shared Docker network for sidecar containers (Artemis, Redpanda, etc.). */
        Optional<String> dockerNetwork();

        // Added Email service configuration
        EmailServiceConfig email();

        SearchServiceConfig search();

        IotHubServiceConfig iothub();

        CognitiveServicesServiceConfig cognitiveServices();
    }

    /**
     * Microsoft.EventGrid — Custom Topics and webhook event subscriptions. HTTP-only:
     * events published to a topic endpoint are fanned out to subscriber webhooks.
     */
    interface EventGridConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Location of a topic whose PUT names none, also baked into its data-plane endpoint host. When absent, the
         * request cloud's default location ({@code floci-az.cloud.<name>.default-location}).
         */
        Optional<String> defaultRegion();

        /** Default maximum delivery attempts when a subscription omits its own retry policy. */
        @WithDefault("30")
        int maxDeliveryAttempts();
    }

    interface MonitorConfig {
        @WithDefault("true")
        boolean enabled();

        /** The subscription Activity Log served at {@code Microsoft.Insights/eventtypes/management/values}. */
        ActivityLogConfig activityLog();
    }

    interface ActivityLogConfig {
        /** Records every management-plane write, delete and action the ARM request gate sees. */
        @WithDefault("true")
        boolean enabled();

        /** Entries kept in memory; the oldest are dropped beyond it. */
        @WithDefault("10000")
        int capacity();

        /** Entries per page of the list operation; the next page follows the {@code nextLink}. */
        @WithDefault("1000")
        int pageSize();
    }

    interface SignalRConfig {
        @WithDefault("true")
        boolean enabled();

        /** Base64-encoded local development signing key, shared with the Azure SignalR SDK. */
        @WithDefault("bG9jYWwtc2lnbmFsci1kZXZlbG9wbWVudC1rZXk=")
        String accessKey();
    }

    /**
     * ARM (Azure Resource Manager) management plane — the entry point for all
     * {@code /providers/...}, {@code /subscriptions}, and resource-group calls.
     * Disabling it turns off every ARM-based service at once.
     */
    interface ArmConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * The subscription that always exists in the directory, listed first by {@code GET /subscriptions}
         * and so the one {@code az login} selects. Unless subscriptions are strict, any other id is
         * registered on first use, so clients configured with their own subscription keep working.
         */
        @WithDefault("00000000-0000-0000-0000-000000000001")
        String defaultSubscriptionId();
    }

    /** Microsoft.Network — virtual networks, subnets, NICs, public IPs, NSGs, and DNS zones. */
    interface NetworkConfig {
        @WithDefault("true")
        boolean enabled();
    }

    /** Microsoft.ManagedIdentity — user-assigned identities + IMDS/App Service token endpoints. */
    /** {@code floci-az.services.deployments}: ARM template deployments ({@code Microsoft.Resources/deployments}). */
    interface DeploymentsConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ManagedIdentityConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * ARM scope that seeds the system-assigned IMDS identity's principalId/clientId.
         * The emulator is not attached to a real Azure resource, so the "own" identity
         * scope is configurable; point it at a resource's scope to make IMDS tokens match
         * {@code GET {scope}/providers/Microsoft.ManagedIdentity/identities/default}.
         */
        @WithDefault("subscriptions/00000000-0000-0000-0000-000000000001")
        String systemAssignedScope();

        /**
         * Enables the App Service Managed Identity token endpoint (header {@code X-IDENTITY-HEADER},
         * path {@link #appServicePath()}). Used by azidentity/azure_identity credential chains in
         * App Service mode via the {@code IDENTITY_ENDPOINT}/{@code IDENTITY_HEADER} environment
         * variables.
         */
        @WithDefault("true")
        boolean appServiceEnabled();

        /** Data-plane token path for App Service Managed Identity, stored with no leading slash. */
        @WithDefault("msi/token")
        String appServicePath();

        /** Secret value that the {@code X-IDENTITY-HEADER} header must carry. */
        @WithDefault("floci-az-msi-secret")
        String appServiceHeaderSecret();
    }

    /**
     * Azure Policy under Microsoft.Authorization: policy definitions, set definitions, assignments and
     * exemptions, and the evaluation of assigned rules on resource writes.
     */
    interface PolicyConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * Evaluates assigned policy rules on every PUT and PATCH of a resource: {@code deny} refuses the
         * request with {@code RequestDisallowedByPolicy}, {@code append} amends it, {@code audit} is recorded.
         * Off, the control plane still stores policies but nothing is evaluated.
         */
        @WithDefault("true")
        boolean enforcement();

        /**
         * Serves {@code Microsoft.PolicyInsights}: the compliance states the evaluation records, their
         * query and summary operations, and on-demand compliance scans.
         */
        @WithDefault("true")
        boolean insights();
    }

    /**
     * Azure role-based access control under {@code Microsoft.Authorization}: Azure's built-in role definitions and
     * the role assignments clients create. Assignments are stored and answered as Azure does; nothing enforces them.
     */
    interface AuthorizationConfig {
        @WithDefault("true")
        boolean enabled();
    }

    /**
     * Azure Resource Graph: {@code POST /providers/Microsoft.ResourceGraph/resources} with a KQL subset over
     * the resources, resource containers and policy resources the emulator holds.
     */
    interface ResourceGraphConfig {
        @WithDefault("true")
        boolean enabled();
    }

    /** Azure Management Groups ({@code Microsoft.Management}): the tenant hierarchy of groups and subscriptions. */
    interface ManagementGroupsConfig {
        @WithDefault("true")
        boolean enabled();
    }

    /** Microsoft Entra ID (Azure AD) emulation — local OpenID Connect provider. */
    interface EntraConfig {
        @WithDefault("true")
        boolean enabled();

        /** Tenant id returned in the {@code tid} claim and used as the default issuer tenant. */
        @WithDefault("00000000-0000-0000-0000-000000000002")
        String defaultTenantId();

        /**
         * When set, overrides the token {@code iss} (issuer) value. Otherwise the issuer is
         * derived from the incoming request base URL as {@code {baseUrl}/{tenantId}/v2.0}.
         */
        Optional<String> issuer();

        /** Access token lifetime in seconds (reflected in {@code expires_in} / {@code exp}). */
        @WithDefault("3599")
        long tokenLifetimeSeconds();

        /**
         * Another way to turn on {@link EmulatorConfig#strictTokens()}, which checks tokens on ARM requests.
         * {@code parity-overrides.strict-tokens} wins when both are set.
         */
        @WithDefault("false")
        boolean validateTokens();

        /**
         * When {@code true}, the token endpoint checks the client against the directory: an
         * unregistered {@code client_id} gets AADSTS700016 and a wrong secret AADSTS7000215
         * (401 {@code invalid_client}). Default {@code false} accepts any client and secret.
         */
        @WithDefault("false")
        boolean validateClientCredentials();

        /** Require directory-backed passwords and account-status checks for password and refresh grants. */
        @WithDefault("false")
        boolean validateUserCredentials();

        /**
         * Directory holding the persisted RSA signing key. When empty, defaults to
         * {@code {storage.persistent-path}/entra}.
         */
        Optional<String> signingKeyPath();

        /** Optional JSON file adding apps, users, groups and memberships at startup. */
        Optional<String> seedFile();
    }

    /**
     * Microsoft Graph — a narrow slice at {@code /v1.0/...}: service principal discovery
     * (used by the azurerm provider) and group-membership management, backed by the same
     * directory data as {@link EntraConfig}.
     */
    interface GraphConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface ApimConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface AcrConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no registry container is started; registries transition immediately to
         * "Succeeded" with a cosmetic {@code {name}.azurecr.io} loginServer. Useful for tests without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        /** Docker image backing each registry (standard Docker Registry V2). */
        @WithDefault("registry:2")
        String defaultImage();

        /** Start of the host port range for registry instances. */
        @WithDefault("5000")
        int basePort();

        /** End of the host port range for registry instances. */
        @WithDefault("5099")
        int maxPort();
    }

    /** Microsoft.ContainerInstance — container groups (ACI). */
    interface AciConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no Docker container is started; container groups transition
         * immediately to {@code Succeeded} with a synthetic IP and a {@code Running} instance
         * view. Useful for tests without Docker.
         */
        @WithDefault("true")
        boolean mocked();

        /**
         * Start of the host port range for published container-group ports (non-mocked mode).
         * 7500-7599 is chosen clear of the other sidecar ranges: acr 5000-5099, amqp 5671-5674,
         * redis 6379-6399, aks 6443-7443, kafka 9093.
         */
        @WithDefault("7500")
        int basePort();

        /** End of the host port range for published container-group ports. */
        @WithDefault("7599")
        int maxPort();
    }

    interface VmConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no Docker container is started; virtual machines transition
         * immediately to {@code Succeeded} / {@code PowerState/running} and power actions are
         * pure state transitions. Useful for tests without Docker.
         */
        @WithDefault("true")
        boolean mocked();

        /** Default Docker image used when an imageReference cannot be resolved (non-mocked mode). */
        @WithDefault("ubuntu:22.04")
        String defaultImage();
    }

    interface RedisConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no Redis container is started; caches transition immediately to
         * "Succeeded" with {@code hostName=localhost}. Useful for tests without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        /** Docker image backing the cache. Valkey is a drop-in, RESP-compatible Redis fork. */
        @WithDefault("valkey/valkey:8-alpine")
        String defaultImage();

        /** Start of the host port range for Redis instances. */
        @WithDefault("6379")
        int basePort();

        /** End of the host port range for Redis instances. */
        @WithDefault("6399")
        int maxPort();

        /** Per-instance max memory, e.g. "256mb", "1gb". */
        @WithDefault("256mb")
        String maxMemory();

        /**
         * When {@code true}, each cache also serves TLS on the container's 6380, published on a
         * second host port from the range, and reports it as {@code sslPort}. Off by default, so
         * each cache takes one host port and the range fits twice as many caches.
         */
        @WithDefault("false")
        boolean tlsEnabled();
    }

    interface AksConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no k3s sidecar is started; clusters transition immediately to
         * "Succeeded" with a synthetic kubeconfig. Useful for tests without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        /** Docker image for the k3s container. */
        @WithDefault("rancher/k3s:v1.37.2-k3s1")
        String defaultImage();

        /** Start of the host port range for k3s API servers. */
        @WithDefault("6443")
        int apiServerBasePort();

        /** End of the host port range for k3s API servers. */
        @WithDefault("7443")
        int apiServerMaxPort();

        /** When {@code true}, k3s containers are left running when floci-az shuts down. */
        @WithDefault("false")
        boolean keepRunningOnShutdown();
    }

    /** Microsoft.App — managed environments and Docker-backed Container Apps. */
    interface ContainerAppsConfig {
        @WithDefault("true")
        boolean enabled();

        /** When true, preserve ARM state and revisions without starting application containers. */
        @WithDefault("true")
        boolean mocked();

        /** DNS suffix used for emulated environment, app, and revision FQDNs. */
        @WithDefault("azurecontainerapps.io")
        String dnsSuffix();

        /** Timeout for proxied ingress requests to application containers. */
        @WithDefault("60")
        int ingressTimeoutSeconds();
    }

    /** Microsoft.Web: hosting of App Service sites that run a container image ({@code DOCKER|<image>}). */
    interface AppServiceConfig {
        /** Serves sites on their {@code defaultHostName}; the Microsoft.Web ARM API answers either way. */
        @WithDefault("true")
        boolean enabled();

        /** When true, keep site ARM state without starting a site's container; its host answers 503. */
        @WithDefault("true")
        boolean mocked();

        /** How long a site's container has to accept TCP connections on its port after it starts. */
        @WithDefault("60")
        int startTimeoutSeconds();

        /** Timeout for a request proxied to a site's container; App Service's own front end allows 230 seconds. */
        @WithDefault("230")
        int requestTimeoutSeconds();

        /** Where packages deployed through a site's Kudu host ({@code /api/zipdeploy}, {@code /api/publish}) are kept. */
        @WithDefault("${user.home}/.floci-az/appservice")
        String codePath();
    }

    interface ServiceBusConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no Artemis sidecar is started; service responds to management
         * calls but AMQP data-plane is unavailable. Useful for tests without Docker.
         */
        @WithDefault("true")
        boolean mocked();

        /**
         * When {@code true}, the {@code default} namespace starts with the emulator instead of
         * on the first entity-management call, so the configured AMQP port is listening as soon
         * as floci-az is up. Lets orchestrators (Docker Compose health checks, .NET Aspire
         * hosting integrations) treat the Service Bus endpoint as deterministic without issuing
         * a management call first. In {@code mocked} mode the namespace is registered without a
         * broker.
         */
        @WithDefault("false")
        boolean startOnBoot();

        /**
         * Path to a declarative topology file in the official Service Bus emulator's
         * {@code Config.json} format, applied at startup. When unset, the official emulator's
         * mount path ({@code /ServiceBus_Emulator/ConfigFiles/Config.json}) is probed, so a
         * volume written for the official emulator (e.g. by .NET Aspire) works unchanged.
         */
        Optional<String> topologyFile();

        @WithDefault("5673")
        int amqpPort();

        @WithDefault("5674")
        int amqpTlsPort();

        @WithDefault("apache/artemis:2.57.0")
        String artemisImage();

        @WithDefault("10")
        int maxDeliveryCount();

        @WithDefault("60")
        long lockDurationSeconds();
    }

    interface EventHubConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no Artemis sidecar is started; service responds to management
         * calls but AMQP data-plane is unavailable. Useful for tests without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        @WithDefault("emulatorNs1")
        String defaultNamespace();

        /** Comma-separated "name:partitions" pairs, e.g. "eh1:4,eh2:2". */
        @WithDefault("eh1:4")
        String entities();

        @WithDefault("5672")
        int amqpPort();

        /** TLS AMQP port for uamqp / Python SDK clients that require TLS. */
        @WithDefault("5671")
        int amqpTlsPort();

        @WithDefault("false")
        boolean kafkaEnabled();

        @WithDefault("9093")
        int kafkaPort();

        @WithDefault("apache/artemis:2.57.0")
        String artemisImage();

        @WithDefault("redpandadata/redpanda:v26.3.1")
        String redpandaImage();

        /** Comma-separated consumer group names created on every event hub, e.g. "$Default,my-group". */
        @WithDefault("$Default,my-consumer-group")
        String consumerGroups();
    }

    interface BlobServiceConfig {
        @WithDefault("true")
        boolean enabled();

        @WithDefault("devstoreaccount1")
        List<String> hierarchicalNamespaceAccounts();
    }

    interface QueueServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface TableServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface DnsConfig {
        /**
         * Additional hostname suffixes resolved to floci-az's container IP by the
         * embedded DNS server. Used when function containers need to reach floci-az
         * via a custom domain name (e.g. "myhost.internal").
         */
        Optional<List<String>> extraSuffixes();

        /**
         * When {@code true} (default), the configured {@link #containerFallbackServers()} are
         * appended to the upstream list of floci-az's embedded DNS forwarder (after the
         * resolv.conf resolvers) and may be appended after floci-az's embedded DNS as secondary
         * resolvers for spawned function containers. This keeps public hostnames resolving even
         * when the resolv.conf resolver cannot answer — mirroring the
         * {@code docker run --dns <floci-az IP> --dns 8.8.8.8} workaround.
         *
         * <p>Disable (via {@code FLOCI_AZ_DNS_CONTAINER_FALLBACK_ENABLED=false}) in offline or
         * locked-down networks where the public resolvers are unreachable/blocked; no DNS query
         * then ever leaves for an external resolver.
         */
        @WithDefault("true")
        boolean containerFallbackEnabled();

        /**
         * Ordered list of public DNS resolvers used (when {@link #containerFallbackEnabled()})
         * as the fallback upstream for floci-az's embedded DNS forwarder and as the secondary
         * resolvers for spawned containers.
         *
         * <p>Via environment variable (comma-separated):
         * <pre>
         * FLOCI_AZ_DNS_CONTAINER_FALLBACK_SERVERS=1.1.1.1,1.0.0.1
         * </pre>
         */
        @WithDefault("8.8.8.8,8.8.4.4")
        List<String> containerFallbackServers();
    }

    interface AuthConfig {
        /**
         * Reserved; nothing reads it today. Every value, {@code strict} included, behaves like {@code dev}. Storage
         * account key signatures are checked through {@code parity-overrides.strict-storage-keys}.
         */
        @WithDefault("dev")
        String mode();

        /**
         * Base64 {@code key1} of each named storage account; an account with none has the development key. Its
         * {@code key2} is random, and {@code regenerateKey} replaces either one.
         */
        Map<String, String> storageAccountKeys();
    }

    interface AppConfigServiceConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface CosmosServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no Cosmos engine containers are started for any API
         * (mongodb/postgresql/cassandra/gremlin) — equivalent to {@code engines.startup=disabled}.
         * The in-process NoSQL/Table paths are unaffected. Useful for tests without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        @WithName("engines")
        CosmosEngineConfig engines();
    }

    interface CosmosEngineConfig {
        /** Startup mode: "on-demand" (default), "eager", or "disabled". */
        @WithDefault("on-demand")
        String startup();

        @WithDefault("nosql")
        String defaultApi();

        CosmosApiConfig nosql();
        CosmosApiConfig mongodb();
        CosmosApiConfig postgresql();
        CosmosApiConfig cassandra();
        CosmosApiConfig gremlin();
        CosmosApiConfig table();
    }

    interface CosmosApiConfig {
        /** Whether this API engine is enabled. */
        @WithDefault("false")
        boolean enabled();

        /** Docker image override (optional). */
        Optional<String> image();

        /** Host port override (optional). */
        Optional<Integer> port();
    }

    interface KeyVaultConfig {
        @WithDefault("true")
        boolean enabled();
    }

    interface SqlServiceConfig {
        /** Enable or disable the Azure SQL Database service. */
        @WithDefault("true")
        boolean enabled();

        /**
         * Legacy data-plane switch. Prefer {@code data-plane.provider}. When the provider is not
         * explicitly configured, {@code true} maps to {@link SqlDataPlaneProvider#NONE} and
         * {@code false} maps to {@link SqlDataPlaneProvider#MANAGED}.
         */
        @Deprecated
        Optional<Boolean> mocked();

        SqlDataPlaneConfig dataPlane();

        /**
         * Resolves the explicit provider, then the legacy {@code mocked} alias. When neither is
         * configured, an accepted EULA preserves the legacy managed data plane; otherwise the
         * service defaults to control-plane-only behavior.
         */
        default SqlDataPlaneProvider dataPlaneProvider() {
            Optional<SqlDataPlaneProvider> provider = dataPlane().provider();
            if (provider.isPresent()) {
                return provider.get();
            }

            Optional<Boolean> legacyMocked = mocked();
            if (legacyMocked.isPresent()) {
                return legacyMocked.get() ? SqlDataPlaneProvider.NONE : SqlDataPlaneProvider.MANAGED;
            }

            return "Y".equalsIgnoreCase(acceptEula())
                ? SqlDataPlaneProvider.MANAGED
                : SqlDataPlaneProvider.NONE;
        }

        /**
         * Must be set to "Y" to accept the Microsoft SQL Server EULA.
         * The service will return 503 until this is explicitly set.
         * Default is "N" (not accepted) — SmallRye Config treats empty string as null.
         */
        @WithDefault("N")
        String acceptEula();

        /** Docker image for the SQL Server container. */
        @WithDefault("mcr.microsoft.com/mssql/server:2025-CU11-ubuntu-24.04")
        String image();

        /**
         * SA (system administrator) password used when launching containers.
         * Must meet SQL Server complexity requirements (≥8 chars, upper+lower+digit+special).
         */
        @WithDefault("FlociAz_Strong123!")
        String saPassword();

        /**
         * Maximum seconds to wait for a SQL Server container to become ready.
         * SQL Server typically takes 10-20 s to initialise.
         */
        @WithDefault("60")
        int startupTimeoutSeconds();

        /** Default host port. 0 lets the OS pick a free port (recommended when running multiple servers). */
        @WithDefault("0")
        int defaultPort();
    }

    interface SqlDataPlaneConfig {
        /** Azure SQL data-plane provider: none, managed, or external. */
        Optional<SqlDataPlaneProvider> provider();
    }

    enum DockerEndpointMode {
        AUTO,
        PUBLISHED
    }

    enum SqlDataPlaneProvider {
        NONE,
        MANAGED,
        EXTERNAL
    }

    /**
     * Azure Database for PostgreSQL (Flexible Server) — {@code Microsoft.DBforPostgreSQL/flexibleServers}.
     *
     * <p>Unlike Azure SQL there is <em>no EULA</em>: the {@code postgres} image is
     * PostgreSQL-licensed. Each logical flexible server maps to one {@code postgres}
     * container; the application connects to it directly using the host/port that
     * floci-az allocates.
     */
    interface PostgresServiceConfig {
        /** Enable or disable the Azure Database for PostgreSQL service. */
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no PostgreSQL container is started; servers are created in state and
         * transition immediately to {@code state=Ready}. The data plane is unavailable (no live
         * connection endpoint). Useful for fast {@code plan}/CI runs without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        /** Docker image for the PostgreSQL container. 17 is the current stable major. */
        @WithDefault("postgres:17-alpine")
        String image();

        /**
         * Maximum seconds to wait for a PostgreSQL container to become ready.
         * PostgreSQL typically opens its port within a few seconds.
         */
        @WithDefault("60")
        int startupTimeoutSeconds();

        /** Default host port. 0 lets the OS pick a free port (recommended when running multiple servers). */
        @WithDefault("0")
        int defaultPort();
    }

    /**
     * Azure Database for MySQL (Flexible Server) — {@code Microsoft.DBforMySQL/flexibleServers}.
     */
    interface MySqlServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no MySQL container is started; servers are created in state and
         * transition immediately to {@code state=Ready}. Useful for fast CI runs without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        /** Docker image for the MySQL container. */
        @WithDefault("mysql:8.0")
        String image();

        /** Maximum seconds to wait for a MySQL container to become ready. */
        @WithDefault("60")
        int startupTimeoutSeconds();

        /** Default host port. 0 lets the OS pick a free port. */
        @WithDefault("0")
        int defaultPort();
    }

    /**
     * Azure Database for MariaDB — {@code Microsoft.DBforMariaDB/servers}.
     */
    interface MariaDbServiceConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no MariaDB container is started; servers are created in state and
         * transition immediately to {@code userVisibleState=Ready}. Useful for fast CI runs without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        /** Docker image for the MariaDB container. */
        @WithDefault("mariadb:10.11")
        String image();

        /** Maximum seconds to wait for a MariaDB container to become ready. */
        @WithDefault("60")
        int startupTimeoutSeconds();

        /** Default host port. 0 lets the OS pick a free port. */
        @WithDefault("0")
        int defaultPort();
    }

    interface FunctionsConfig {
        @WithDefault("true")
        boolean enabled();

        /**
         * When {@code true}, no Functions runtime container is started; the management plane
         * (deploy/list/get/delete) works from state and invocations return a synthetic 200 stub
         * instead of executing user code. Useful for tests without Docker.
         */
        @WithDefault("false")
        boolean mocked();

        @WithDefault("${user.home}/.floci-az/functions")
        String codePath();

        /** When true, each invocation gets a fresh container (no warm reuse). */
        @WithDefault("false")
        boolean ephemeral();

        /** Evict warm containers idle longer than this (seconds). 0 disables eviction. */
        @WithDefault("300")
        int containerIdleTimeoutSeconds();

        /** Overrides the hostname that function containers use to reach floci-az. */
        Optional<String> dockerHostOverride();
    }

    interface TlsConfig {
        /** Enable TLS/HTTPS. When true, both HTTP and HTTPS are served on the same public port. */
        @WithDefault("false")
        boolean enabled();

        /** Path to PEM certificate file. */
        Optional<String> certPath();

        /** Path to PEM private key file. */
        Optional<String> keyPath();

        /**
         * Path to the PEM certificate of a CA of your own (mkcert's {@code rootCA.pem}, say). With
         * {@link #caKeyPath()}, floci-az issues its server certificates from that CA instead of
         * generating one, so clients that already trust it need no extra step. Ignored when
         * {@link #certPath()} and {@link #keyPath()} are set. Env: FLOCI_AZ_TLS_CA_CERT_PATH
         */
        Optional<String> caCertPath();

        /**
         * Path to that CA's PEM private key (PKCS#1, PKCS#8 or SEC1). floci-az reads it and never
         * copies it. Env: FLOCI_AZ_TLS_CA_KEY_PATH
         */
        Optional<String> caKeyPath();

        /** Auto-generate a self-signed certificate when no cert-path/key-path or CA paths are provided. */
        @WithDefault("true")
        boolean selfSigned();

        /**
         * Answer for Azure's own public-cloud hosts ({@code management.azure.com} and the others in
         * {@code TlsConfigSource.PUBLIC_HOSTS}), in the self-signed certificate and the embedded DNS, for a client that
         * hardcodes them and cannot be pointed at a custom cloud, such as azd. Off by default: a CA a client trusts can
         * then sign Azure's real names, so it should only be trusted where that is intended. Read, like the other TLS
         * settings, from a system property or the environment only ({@code TlsConfigSource.publicHostsEnabled()}).
         */
        @WithDefault("false")
        boolean publicHosts();

        /**
         * Additional port the TLS proxy binds for HTTPS traffic, alongside the public
         * floci-az {@link EmulatorConfig#port()}.
         *
         * <p>Azure SDKs default to {@code https://} endpoints on the conventional 443 unless an
         * explicit port is configured. Binding 443 here (with the same HTTP/HTTPS protocol
         * detection used on the main port) lets clients that assume Azure lives on 443 reach
         * floci-az.
         *
         * <p>Default {@code 443}. Set to {@code 0} to disable the extra binding (e.g. when
         * floci-az runs unprivileged or another process owns 443). When equal to
         * {@link EmulatorConfig#port()} only a single listener is started.
         * Env: FLOCI_AZ_TLS_HTTPS_PORT
         */
        @WithDefault("443")
        int httpsPort();
    }

    /**
     * Configuration for Docker container management shared across all services.
     */
    interface DockerConfig {

        /** Maximum size of each container log file before rotation. */
        @WithDefault("10m")
        String logMaxSize();

        /** Maximum number of rotated log files to retain per container. */
        @WithDefault("3")
        String logMaxFile();

        /** Unix socket or TCP URL for the Docker daemon. */
        @WithDefault("unix:///var/run/docker.sock")
        String dockerHost();

        /**
         * How sidecar containers are addressed, both by floci-az's own connections to them and in
         * the host and port it reports to clients.
         *
         * <p>{@code auto}: the container's name or IP and internal port when floci-az runs in a
         * container, {@code localhost} and the published port otherwise. {@code published}: always
         * the Docker daemon's host and the published port. Use it when the daemon is remote
         * (docker-in-docker, kubedock, a daemon on another machine), since its container IPs and
         * names aren't reachable from floci-az or its clients.
         */
        @WithDefault("auto")
        DockerEndpointMode endpointMode();

        /**
         * Publishes every sidecar container port on {@code 127.0.0.1} instead of every interface, so a
         * sidecar such as a Service Bus broker or SQL Server is reachable only from the Docker host.
         * Applies only when the Docker daemon is local, like the IoT Hub broker's loopback ports; a
         * remote daemon's loopback is not reachable from floci-az, so there ports are published as
         * usual. Off by default, Docker's own behaviour.
         */
        @WithDefault("false")
        boolean publishLoopback();

        /** Path to a directory containing Docker's config.json. */
        Optional<String> dockerConfigPath();

        /**
         * Optional namespace inserted into emulator-managed child container and volume names.
         * Useful when multiple emulator processes share one Docker daemon.
         */
        Optional<String> resourceNamespace();

        /** Explicit credentials for private Docker registries. */
        @WithDefault("")
        List<RegistryCredential> registryCredentials();

        interface RegistryCredential {
            /** Registry hostname (e.g. myregistry.example.com). */
            String server();
            String username();
            String password();
        }
    }

    /**
     * The floci-ui web console sidecar. Nothing starts at boot: the first {@code GET /_floci/ui} pulls and
     * starts the container, which floci-az configures through the Floci Console Contract v2 environment.
     */
    interface UiConfig {

        /** When false, {@code /_floci/ui} reports the console as disabled and never touches Docker. */
        @WithDefault("true")
        boolean enabled();

        /** The console image. A {@code floci/floci-ui} image gets the built-in profile for its pre-v2 releases. */
        @WithDefault("floci/floci-ui:0.11.0")
        String image();

        /** The host port the console is published on. floci-aws's console defaults to the same port. */
        @WithDefault("4500")
        int port();

        /** The port the console listens on inside its container, passed to it as {@code PORT}. */
        @WithDefault("4500")
        int internalPort();

        /**
         * The URL the console uses to reach floci-az. Unset, floci-az derives it: its hostname-based base URL
         * when it runs in a container with {@code hostname} set, otherwise its address as seen from Docker.
         */
        Optional<String> endpoint();

        /** Leave the console container running when floci-az stops. */
        @WithDefault("false")
        boolean keepRunningOnShutdown();
    }
}
