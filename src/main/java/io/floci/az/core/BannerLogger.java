package io.floci.az.core;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.config.ParityLevel;
import io.floci.az.services.cosmos.engine.CosmosApi;
import io.floci.az.services.cosmos.engine.CosmosEngineRegistry;
import io.quarkus.runtime.StartupEvent;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.event.Observes;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

@ApplicationScoped
public class BannerLogger {

    private static final Logger LOGGER = Logger.getLogger(BannerLogger.class);

    private final EmulatorConfig config;
    private final CosmosEngineRegistry cosmosEngineRegistry;

    @Inject
    public BannerLogger(EmulatorConfig config, CosmosEngineRegistry cosmosEngineRegistry) {
        this.config = config;
        this.cosmosEngineRegistry = cosmosEngineRegistry;
    }

    void onStart(@Observes StartupEvent ev) {
        LOGGER.info("=== FLOCI - AZ Starting ===");
        LOGGER.infof("Storage mode: %s", config.storage().mode());
        LOGGER.info(parityLine(config) + parityHint(config));
        
        StringBuilder sb = new StringBuilder("\nEnabled Services:\n");
        if (config.services().blob().enabled()) {
            sb.append(serviceStatus("blob", true, getStorageMode("blob")));
        }
        if (config.services().queue().enabled()) {
            sb.append(serviceStatus("queue", true, getStorageMode("queue")));
        }
        if (config.services().table().enabled()) {
            sb.append(serviceStatus("table", true, getStorageMode("table")));
        }
        if (config.services().functions().enabled()) {
            String functionsInfo = config.services().functions().mocked()
                    ? "mocked  (no docker)"
                    : config.docker().dockerHost();
            sb.append(serviceStatusDocker("functions", true, functionsInfo));
        }
        if (config.services().appConfig().enabled()) {
            sb.append(serviceStatus("appconfig", true, getStorageMode("appconfig")));
        }
        if (config.services().botService().enabled()) {
            sb.append(serviceStatus("bot-service", true, getStorageMode("bot-service") + " (ARM and Teams Connector)"));
        }
        if (config.services().signalr().enabled()) {
            sb.append(serviceStatus("signalr", true, "live WebSocket connections"));
        }
        if (config.services().cosmos().enabled()) {
            sb.append(serviceStatus("cosmos", true, getStorageMode("cosmos")));
            // Cosmos engine sub-APIs — in mocked mode no engine containers are started.
            EmulatorConfig.CosmosEngineConfig cosmosEngines = config.services().cosmos().engines();
            String startupMode = config.services().cosmos().mocked() ? "mocked" : cosmosEngines.startup();
            for (CosmosApi api : CosmosApi.values()) {
                if (config.services().cosmos().mocked()) {
                    break;
                }
                EmulatorConfig.CosmosApiConfig apiCfg = resolveCosmosApiConfig(cosmosEngines, api);
                if (apiCfg.enabled()) {
                    boolean embedded = cosmosEngineRegistry.resolve(api)
                            .map(p -> p.engine().isEmbedded()).orElse(false);
                    String image = apiCfg.image().orElseGet(() ->
                        cosmosEngineRegistry.resolve(api)
                            .map(p -> p.engine().defaultImage())
                            .orElse("?"));
                    if (embedded) {
                        sb.append(String.format("     %-10s [enabled ] mode:embedded\n",
                            api.name().toLowerCase()));
                    } else {
                        sb.append(String.format("     %-10s [enabled ] startup:%-10s image:%s\n",
                            api.name().toLowerCase(), startupMode, image));
                    }
                }
            }
        }
        if (config.services().keyVault().enabled()) {
            sb.append(serviceStatus("keyvault", true, getStorageMode("keyvault")));
        }
        if (config.services().sql().enabled()) {
            String provider = config.services().sql().dataPlaneProvider().name()
                .toLowerCase(Locale.ROOT);
            sb.append(String.format("   %-9s [%s]  data-plane: %-8s storage: %s\n",
                "sql", "enabled ", provider, getStorageMode("sql")));
        }
        if (config.services().postgres().enabled()) {
            sb.append(serviceStatusDocker("postgres", true, config.services().postgres().mocked()
                    ? "mocked  (no docker)"
                    : "image:" + config.services().postgres().image()));
        }
        if (config.services().mysql().enabled()) {
            sb.append(serviceStatusDocker("mysql", true, config.services().mysql().mocked()
                    ? "mocked  (no docker)"
                    : "image:" + config.services().mysql().image()));
        }
        if (config.services().mariaDb().enabled()) {
            sb.append(serviceStatusDocker("mariadb", true, config.services().mariaDb().mocked()
                    ? "mocked  (no docker)"
                    : "image:" + config.services().mariaDb().image()));
        }
        if (config.services().eventHub().enabled()) {
            String amqpInfo = "amqp:" + config.services().eventHub().amqpPort()
                    + "  ns:" + config.services().eventHub().defaultNamespace();
            if (config.services().eventHub().kafkaEnabled()) {
                amqpInfo += "  kafka:" + config.services().eventHub().kafkaPort();
            }
            sb.append(serviceStatusDocker("eventhub", true, amqpInfo));
        }
        if (config.services().serviceBus().enabled()) {
            String amqpInfo = "amqp:" + config.services().serviceBus().amqpPort()
                    + "  (on-demand)  storage:" + getStorageMode("servicebus");
            sb.append(serviceStatusDocker("servicebus", true, amqpInfo));
        }
        if (config.services().aks().enabled()) {
            String aksInfo = config.services().aks().mocked()
                    ? "mocked  (no k3s)"
                    : "k3s:" + config.services().aks().defaultImage()
                            + "  ports:" + config.services().aks().apiServerBasePort()
                            + "-" + config.services().aks().apiServerMaxPort();
            sb.append(serviceStatusDocker("aks", true, aksInfo));
        }
        if (config.services().aci().enabled()) {
            String aciInfo = config.services().aci().mocked()
                    ? "mocked  (no docker)"
                    : "containers  ports:" + config.services().aci().basePort()
                            + "-" + config.services().aci().maxPort();
            sb.append(serviceStatusDocker("aci", true, aciInfo));
        }
        if (config.services().containerApps().enabled()) {
            String containerAppsInfo = config.services().containerApps().mocked()
                    ? "mocked  (no docker)"
                    : "revisions  dns:" + config.services().containerApps().dnsSuffix();
            containerAppsInfo += "  storage:" + getStorageMode("containerapps");
            sb.append(serviceStatusDocker("containerapps", true, containerAppsInfo));
        }
        if (config.services().appService().enabled()) {
            sb.append(serviceStatusDocker("appservice", true, config.services().appService().mocked()
                    ? "mocked  (no docker)"
                    : "DOCKER| sites on their defaultHostName"));
        }
        if (config.services().vm().enabled()) {
            String vmInfo = config.services().vm().mocked()
                    ? "mocked  (no docker)"
                    : "image:" + config.services().vm().defaultImage();
            sb.append(serviceStatusDocker("vm", true, vmInfo));
        }
        if (config.services().redis().enabled()) {
            String redisInfo = config.services().redis().mocked()
                    ? "mocked  (no docker)"
                    : "image:" + config.services().redis().defaultImage()
                            + "  ports:" + config.services().redis().basePort()
                            + "-" + config.services().redis().maxPort()
                            + (config.services().redis().tlsEnabled() ? "  tls:on" : "");
            sb.append(serviceStatusDocker("redis", true, redisInfo));
        }
        if (config.services().acr().enabled()) {
            String acrInfo = config.services().acr().mocked()
                    ? "mocked  (no registry)"
                    : "registry:" + config.services().acr().defaultImage()
                            + "  ports:" + config.services().acr().basePort()
                            + "-" + config.services().acr().maxPort();
            sb.append(serviceStatusDocker("acr", true, acrInfo));
        }
        if (config.services().entra().enabled()) {
            String entraInfo = "oidc  tenant:" + config.services().entra().defaultTenantId()
                    + "  validate-tokens:" + config.services().entra().validateTokens()
                    + "  validate-client-credentials:" + config.services().entra().validateClientCredentials()
                    + "  validate-user-credentials:" + config.services().entra().validateUserCredentials();
            sb.append(String.format("   %-9s [%s]  %s\n", "entra", "enabled ", entraInfo));
        }
        if (config.services().graph().enabled()) {
            sb.append(String.format("   %-9s [%s]  %s\n", "graph", "enabled ",
                    "Microsoft Graph slice (/v1.0/servicePrincipals, users/getMemberGroups, groups/members)"));
        }
        sb.append(String.format("   %-9s [%s]  %s\n", "arm",
                config.services().arm().enabled() ? "enabled " : "disabled",
                "management plane (/providers, /subscriptions, resource groups)  subscription:"
                        + config.services().arm().defaultSubscriptionId()
                        + "  cloud:" + config.cloud().defaultCloud()
                        + "  directory storage: " + getStorageMode("directory")));
        sb.append(String.format("   %-9s [%s]  %s\n", "network",
                config.services().network().enabled() ? "enabled " : "disabled",
                "Microsoft.Network (vnet, subnet, nic, public-ip, nsg, dns)"));
        sb.append(String.format("   %-9s [%s]  %s\n", "deploy",
                config.services().deployments().enabled() ? "enabled " : "disabled",
                "Microsoft.Resources/deployments (ARM templates, resource-group and subscription scope)"));
        sb.append(String.format("   %-9s [%s]  %s\n", "managedid",
                config.services().managedIdentity().enabled() ? "enabled " : "disabled",
                "Microsoft.ManagedIdentity (user-assigned identities + IMDS token endpoint)"));
        if (config.services().apim().enabled()) {
            sb.append(String.format("   %-9s [%s]  %s\n", "apim", "enabled ",
                    "Microsoft.ApiManagement (services, apis, products, subscriptions) + /{account}-apim/ gateway"));
        }
        sb.append(String.format("   %-9s [%s]  %s\n", "policy",
                config.services().policy().enabled() ? "enabled " : "disabled",
                "Microsoft.Authorization policy (definitions, set definitions, assignments, exemptions"
                        + (config.services().policy().enforcement() ? ", rule evaluation on writes" : ", no evaluation")
                        + (config.services().policy().insights() ? ", PolicyInsights compliance)" : ")")));
        sb.append(String.format("   %-9s [%s]  %s\n", "rbac",
                config.services().authorization().enabled() ? "enabled " : "disabled",
                "Microsoft.Authorization roles (built-in role definitions, role assignments stored, not enforced)"));
        sb.append(String.format("   %-9s [%s]  %s\n", "graph-rg",
                config.services().resourceGraph().enabled() ? "enabled " : "disabled",
                "Microsoft.ResourceGraph (KQL queries over resources, resource containers, policy resources)"));
        sb.append(String.format("   %-9s [%s]  %s\n", "mgmtgrps",
                config.services().managementGroups().enabled() ? "enabled " : "disabled",
                "Microsoft.Management (management groups, descendants, subscription membership, entities)"));
        if (config.services().eventGrid().enabled()) {
            sb.append(serviceStatus("eventgrid", true, getStorageMode("eventgrid")));
        }
        if (config.services().monitor().enabled()) {
            sb.append(serviceStatus("monitor", true, getStorageMode("monitor")));
        }
        if (config.services().email().enabled()) {
            sb.append(serviceStatus("email", true, getStorageMode("email")));
        }
        if (config.services().search().enabled()) {
            sb.append(serviceStatus("search", true, getStorageMode("search")));
            EmulatorConfig.SearchEngineConfig searchEngine = config.services().search().engine();
            sb.append(searchEngine.enabled()
                    ? String.format("     %-10s [enabled ] startup:%-10s image:%s\n", "queries", "on-service",
                            searchEngine.image())
                    : String.format("     %-10s [disabled]\n", "queries"));
            sb.append(String.format("     %-10s [enabled ] mode:%s\n", "vectorizer",
                    config.services().search().vectorizer().mode()));
        }
        if (config.services().iothub().enabled()) {
            sb.append(config.services().iothub().mqtt().enabled()
                    ? serviceStatusDocker("iothub", true, "mqtt:" + config.services().iothub().mqtt().port()
                            + "  (broker per hub)  storage:" + getStorageMode("iothub"))
                    : serviceStatus("iothub", true, getStorageMode("iothub")));
        }
        if (config.services().cognitiveServices().enabled()) {
            sb.append(serviceStatus("cognitive", true, getStorageMode("cognitiveservices")));
        }
        if (config.services().dataFactory().enabled()) {
            sb.append(serviceStatus("datafactory", true, getStorageMode("datafactory")));
        }
        if (config.services().recoveryServices().enabled()) {
            sb.append(serviceStatus("recoveryservices", true, getStorageMode("recoveryservices")));
        }
        LOGGER.info(sb.toString());
        LOGGER.info(webConsoleLine(config));
        LOGGER.info(tlsLine(config));
        LOGGER.info("=== Local Azure Emulator Ready ===");
    }

    public static final String TLS_TRUST_DOCS = "https://floci.io/floci-az/terraform/#2-trust-the-certificate";

    /**
     * Whether HTTPS is served and, for the generated certificate, where its CA is and how to trust it:
     * a client that does not trust it (the azurerm provider, for one) fails with an x509 error that
     * names neither floci-az nor the fix.
     */
    public static String tlsLine(EmulatorConfig config) {
        if (!config.tls().enabled()) {
            return "TLS: off (FLOCI_AZ_TLS_ENABLED=true serves HTTPS on the same port; Terraform needs it)";
        }
        boolean userCertificate = config.tls().certPath().filter(path -> !path.isBlank()).isPresent()
                && config.tls().keyPath().filter(path -> !path.isBlank()).isPresent();
        if (userCertificate) {
            return "TLS: on, certificate " + config.tls().certPath().orElseThrow();
        }
        Optional<String> userCa = config.tls().caCertPath().filter(path -> !path.isBlank());
        if (userCa.isPresent()) {
            return "TLS: on, certificate issued by your CA " + userCa.get();
        }
        return "TLS: on, self-signed. Clients must trust the CA at " + config.effectiveBaseUrl()
                + "/_floci/tls-cert, see " + TLS_TRUST_DOCS;
    }

    /**
     * {@code parity: <level>}, followed by every override set to a value its level would not give it, so the
     * banner shows exactly where a run departs from its level.
     */
    public static String parityLine(EmulatorConfig config) {
        ParityLevel level = config.parity();
        Map<String, Boolean> overrides = new LinkedHashMap<>();
        overrides.put("subscription-listing", config.subscriptionListing());
        overrides.put("strict-subscriptions", config.strictSubscriptions());
        overrides.put("resource-group-semantics", config.resourceGroupSemantics());
        overrides.put("resource-group-delete", config.resourceGroupDelete());
        overrides.put("strict-resource-groups", config.strictResourceGroups());
        overrides.put("strict-providers", config.strictProviders());
        overrides.put("location-normalize", config.locationNormalize());
        overrides.put("strict-locations", config.strictLocations());
        overrides.put("strict-names", config.strictNames());
        overrides.put("strict-tokens", config.strictTokens());
        overrides.put("tenant-scoping", config.tenantScoping());
        overrides.put("strict-search-keys", config.strictSearchKeys());
        overrides.put("strict-storage-keys", config.strictStorageKeys());
        overrides.put("strict-diagnostic-settings", config.strictDiagnosticSettings());
        overrides.put("strict-storage-access", config.strictStorageAccess());
        overrides.put("strict-keyvault-access", config.strictKeyVaultAccess());
        Map<String, Boolean> levelDefaults = Map.ofEntries(
                Map.entry("subscription-listing", level.includes(ParityLevel.AZURE)),
                Map.entry("strict-subscriptions", level.includes(ParityLevel.STRICT)),
                Map.entry("resource-group-semantics", level.includes(ParityLevel.AZURE)),
                Map.entry("resource-group-delete", level.includes(ParityLevel.AZURE)),
                Map.entry("strict-resource-groups", level.includes(ParityLevel.STRICT)),
                Map.entry("strict-providers", level.includes(ParityLevel.STRICT)),
                Map.entry("location-normalize", level.includes(ParityLevel.AZURE)),
                Map.entry("strict-locations", level.includes(ParityLevel.STRICT)),
                Map.entry("strict-names", level.includes(ParityLevel.STRICT)),
                Map.entry("strict-tokens", level.includes(ParityLevel.STRICT)),
                Map.entry("tenant-scoping", level.includes(ParityLevel.AZURE)),
                Map.entry("strict-search-keys", level.includes(ParityLevel.STRICT)),
                Map.entry("strict-storage-keys", level.includes(ParityLevel.STRICT)),
                Map.entry("strict-diagnostic-settings", level.includes(ParityLevel.STRICT)),
                Map.entry("strict-storage-access", level.includes(ParityLevel.STRICT)),
                Map.entry("strict-keyvault-access", level.includes(ParityLevel.STRICT)));
        StringBuilder line = new StringBuilder("parity: ").append(level.name().toLowerCase(Locale.ROOT));
        overrides.forEach((name, value) -> {
            if (!value.equals(levelDefaults.get(name))) {
                line.append("  ").append(name).append(':').append(value);
            }
        });
        return line.toString();
    }

    /**
     * Appended to the banner line at the default level, naming the variable that changes it: a mistyped
     * variable is silently ignored, so the line that shows the level also shows how to set it.
     */
    public static String parityHint(EmulatorConfig config) {
        return config.parity() == ParityLevel.COMPAT
                ? "  (set FLOCI_AZ_PARITY=azure for Azure's ARM answers, strict to add its refusals)" : "";
    }

    /** Where the web console is, which starts only when that page is first opened. */
    public static String webConsoleLine(EmulatorConfig config) {
        if (!config.ui().enabled()) {
            return "Web console: disabled";
        }
        return "Web console: open " + config.effectiveBaseUrl() + "/_floci/ui (starts " + config.ui().image()
                + " on demand, host port " + config.ui().port() + ")";
    }

    private String getStorageMode(String service) {
        return switch (service) {
            case "blob"      -> config.storage().services().blob().mode().orElse(config.storage().mode());
            case "queue"     -> config.storage().services().queue().mode().orElse(config.storage().mode());
            case "table"     -> config.storage().services().table().mode().orElse(config.storage().mode());
            case "appconfig" -> config.storage().services().appConfig().mode().orElse(config.storage().mode());
            case "cosmos"    -> config.storage().services().cosmos().mode().orElse(config.storage().mode());
            case "keyvault"  -> config.storage().services().keyVault().mode().orElse(config.storage().mode());
            case "servicebus" -> config.storage().services().serviceBus().mode().orElse(config.storage().mode());
            case "sql"       -> config.storage().services().sql().mode().orElse(config.storage().mode());
            case "containerapps" -> config.storage().services().containerApps().mode().orElse(config.storage().mode());
            case "monitor"   -> config.storage().services().monitor().mode().orElse(config.storage().mode());
            case "email"     -> config.storage().services().email().mode().orElse(config.storage().mode());
            case "search"    -> config.storage().services().search().mode().orElse(config.storage().mode());
            case "iothub"    -> config.storage().services().iothub().mode().orElse(config.storage().mode());
            case "cognitiveservices" -> config.storage().services().cognitiveServices().mode()
                    .orElse(config.storage().mode());
            case "datafactory" -> config.storage().services().dataFactory().mode().orElse(config.storage().mode());
            case "recoveryservices" -> config.storage().services().recoveryServices().mode()
                    .orElse(config.storage().mode());
            case "bot-service" -> config.storage().services().botService().mode().orElse(config.storage().mode());
            case "directory" -> config.storage().services().directory().mode().orElse(config.storage().mode());
            default          -> config.storage().mode();
        };
    }

    private static String serviceStatus(String name, boolean enabled, String storageMode) {
        String status = enabled ? "enabled " : "disabled";
        return String.format("   %-9s [%s]  storage: %s\n", name, status, storageMode);
    }

    private static String serviceStatusDocker(String name, boolean enabled, String dockerHost) {
        String status = enabled ? "enabled " : "disabled";
        return String.format("   %-9s [%s]  docker: %s\n", name, status, dockerHost);
    }

    private static EmulatorConfig.CosmosApiConfig resolveCosmosApiConfig(
            EmulatorConfig.CosmosEngineConfig cosmosEngines, CosmosApi api) {
        return switch (api) {
            case NOSQL       -> cosmosEngines.nosql();
            case MONGODB     -> cosmosEngines.mongodb();
            case POSTGRESQL  -> cosmosEngines.postgresql();
            case CASSANDRA   -> cosmosEngines.cassandra();
            case GREMLIN     -> cosmosEngines.gremlin();
            case TABLE       -> cosmosEngines.table();
        };
    }
}
