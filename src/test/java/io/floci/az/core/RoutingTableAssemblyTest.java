package io.floci.az.core;

import io.floci.az.core.ServiceRoutes.SuffixRoute;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Equivalence net for A5: the tables {@link AzureRoutingFilter} now assembles from each handler's
 * {@link ServiceRoutes} must match, entry for entry, the hand-maintained tables that lived inside the
 * filter after A4. The A4 tables are reproduced here verbatim as the golden — this is the whole safety
 * argument for deleting them from the filter.
 *
 * <p>Ordering is asserted as an <em>invariant</em> rather than a literal sequence, because handler
 * discovery order is arbitrary: what matters is that account suffixes match longest-first
 * ({@code -cosmos-table} must beat {@code -table}) and that the guarded Managed Identity provider is
 * tried before the broader providers.</p>
 */
@QuarkusTest
@DisplayName("AzureRoutingFilter — tables assembled from handlers match expected routes")
class RoutingTableAssemblyTest {

    @Inject
    AzureRoutingFilter filter;

    @Inject
    ArmRouter armRouter;

    /** A4's HOST_ROUTES plus routes introduced by later services. */
    private static final Set<Map.Entry<String, String>> GOLDEN_HOST_ROUTES = Set.of(
        Map.entry(".oic.prod-aks.azure.com", "aks"),
        Map.entry(".vault.azure.net", "keyvault"),
        Map.entry(".managedhsm.azure.net", "keyvault"),
        Map.entry(".communication.azure.com", "email"),
        Map.entry(".search.windows.net", "search"),
        Map.entry(".azure-devices.net", "iothub"),
        // A hub in the US Government cloud answers its own cloud's hostName.
        Map.entry(".azure-devices.us", "iothub"),
        Map.entry(".blob.core.windows.net", "blob"),
        Map.entry(".dfs.core.windows.net", "blob"),
        Map.entry(".queue.core.windows.net", "queue"),
        Map.entry(".table.core.windows.net", "table"),
        Map.entry(".servicebus.windows.net", "servicebus"),
        Map.entry(".service.signalr.net", "signalr"),
        Map.entry(".azurecontainerapps.io", "containerapps"),
        // A site answers on its own cloud's defaultHostName; China's App Service suffix is unsettled.
        Map.entry(".azurewebsites.net", "appservice"),
        Map.entry(".azurewebsites.us", "appservice"),
        Map.entry(".azurecr.io", "acr")
    );

    /** A4's ACCOUNT_SUFFIX_ROUTES, verbatim (pre-sort). */
    private static final Set<Map.Entry<String, String>> GOLDEN_ACCOUNT_ROUTES = Set.of(
        Map.entry("-cosmos-mongo", "cosmos-mongo"),
        Map.entry("-cosmos-table", "cosmos-table"),
        Map.entry("-cosmos-cassandra", "cosmos-cassandra"),
        Map.entry("-cosmos-gremlin", "cosmos-gremlin"),
        Map.entry("-cosmos-postgresql", "cosmos-postgresql"),
        Map.entry("-cosmos-nosql", "cosmos-nosql"),
        Map.entry("-cosmos", "cosmos"),
        Map.entry("-queue", "queue"),
        Map.entry("-table", "table"),
        Map.entry("-functions", "functions"),
        Map.entry("-appconfig", "appconfig"),
        Map.entry("-keyvault", "keyvault"),
        Map.entry("-managedhsm", "keyvault"),
        Map.entry("-eventgrid", "eventgrid"),
        Map.entry("-eventhub", "eventhub"),
        Map.entry("-sql", "sql"),
        Map.entry("-postgres", "postgres"),
        Map.entry("-mysql", "mysql"),
        Map.entry("-mariadb", "mariadb"),
        Map.entry("-servicebus", "servicebus"),
        Map.entry("-signalr", "signalr"),
        Map.entry("-apim", "apim"),
        Map.entry("-email", "email"),
        Map.entry("-search", "search")
    );

    /**
     * A4's PROVIDER_ROUTES plus later services, minus {@code Microsoft.EventGrid}: A6 moved Event Grid's control plane out
     * of the filter's provider lane into the ArmHandler lane (it implements {@code ArmProviderService}),
     * so it is no longer a filter provider route. {@code Microsoft.Authorization} was added later for
     * the guarded Azure Policy route and again for the guarded role (RBAC) route, {@code Microsoft.ResourceGraph} for the tenant-rooted Resource Graph
     * query endpoint, {@code Microsoft.Management} for management groups, and {@code Microsoft.Resources} a second time
     * for the guarded tags-at-scope route. Every other entry is unchanged from A4.
     */
    private static final Set<Map.Entry<String, String>> GOLDEN_PROVIDER_ROUTES = Set.of(
        Map.entry("/providers/Microsoft.ManagedIdentity/", "managedidentity"),
        Map.entry("/providers/Microsoft.Authorization/", "policy"),
        Map.entry("/providers/Microsoft.Authorization/", "rbac"),
        Map.entry("/providers/Microsoft.BotService/", "bot-service"),
        Map.entry("/providers/Microsoft.ResourceGraph/", "resourcegraph"),
        Map.entry("/providers/Microsoft.Management/", "managementgroups"),
        Map.entry("/providers/Microsoft.PolicyInsights/", "policyinsights"),
        Map.entry("/providers/Microsoft.ContainerService/", "aks"),
        Map.entry("/providers/Microsoft.ContainerRegistry/", "acr"),
        Map.entry("/providers/Microsoft.ContainerInstance/", "aci"),
        Map.entry("/providers/Microsoft.Sql/", "sql"),
        Map.entry("/providers/Microsoft.SqlVirtualMachine/", "vm"),
        Map.entry("/providers/Microsoft.DBforPostgreSQL/", "postgres"),
        Map.entry("/providers/Microsoft.DBforMySQL/", "mysql"),
        Map.entry("/providers/Microsoft.DBforMariaDB/", "mariadb"),
        Map.entry("/providers/Microsoft.Compute/", "vm"),
        Map.entry("/providers/Microsoft.Cache/", "redis"),
        Map.entry("/providers/Microsoft.Communication/", "email"),
        Map.entry("/providers/Microsoft.Search/", "search"),
        Map.entry("/providers/Microsoft.Devices/", "iothub"),
        Map.entry("/providers/Microsoft.DataFactory/", "datafactory"),
        Map.entry("/providers/Microsoft.RecoveryServices/", "recoveryservices"),
        Map.entry("/providers/Microsoft.DocumentDB/", "cosmos"),
        Map.entry("/providers/Microsoft.ServiceBus/", "servicebus"),
        Map.entry("/providers/Microsoft.EventHub/", "eventhub"),
        Map.entry("/providers/Microsoft.App/", "containerapps"),
        Map.entry("/providers/Microsoft.Resources/", "deployments"),
        Map.entry("/providers/Microsoft.Resources/", "arm")
    );

    private static Set<Map.Entry<String, String>> asEntries(List<SuffixRoute> routes) {
        return routes.stream()
                .map(route -> Map.entry(route.suffix(), route.serviceType()))
                .collect(Collectors.toSet());
    }

    @Test
    void hostRoutesMatchA4() {
        assertEquals(GOLDEN_HOST_ROUTES, asEntries(filter.hostRoutes()));
        assertEquals(GOLDEN_HOST_ROUTES.size(), filter.hostRoutes().size(), "no duplicate host suffixes");
    }

    @Test
    void accountSuffixRoutesMatchA4() {
        assertEquals(GOLDEN_ACCOUNT_ROUTES, asEntries(filter.accountSuffixRoutes()));
        assertEquals(GOLDEN_ACCOUNT_ROUTES.size(), filter.accountSuffixRoutes().size(), "no duplicate account suffixes");
    }

    @Test
    void providerRoutesMatchA4() {
        assertEquals(GOLDEN_PROVIDER_ROUTES, Set.copyOf(armRouter.providerRoutesInMatchOrder()));
    }

    /**
     * ARM resolves a provider namespace however a client spells it, so every provider route must claim the
     * lowercased and uppercased spellings of its namespace exactly as it claims the declared one. The type
     * segment is a policy or a role type for Microsoft.Authorization (Policy and RBAC share the namespace) and
     * deployments or tags for Microsoft.Resources, whose guards
     * claim only those.
     */
    @Test
    void aProviderNamespaceInAnyCaseReachesTheSameHandler() {
        for (Map.Entry<String, String> route : armRouter.providerRoutesInMatchOrder()) {
            String marker = route.getKey();
            String namespace = marker.substring("/providers/".length(), marker.length() - 1);
            String type = switch (namespace) {
                case "Microsoft.Authorization" -> "rbac".equals(route.getValue()) ? "roleAssignments" : "policyAssignments";
                case "Microsoft.Resources" -> "arm".equals(route.getValue()) ? "tags" : "deployments";
                default -> "widgets";
            };
            List<String> declared = armRouter.claimingServiceTypes(resourcePath(namespace, type));
            assertTrue(declared.contains(route.getValue()), marker + " must claim its own spelling, got " + declared);
            for (String spelling : List.of(namespace.toLowerCase(Locale.ROOT), namespace.toUpperCase(Locale.ROOT))) {
                assertEquals(declared, armRouter.claimingServiceTypes(resourcePath(spelling, type)),
                    "the " + spelling + " spelling of " + namespace + " must reach the same handler");
            }
        }
    }

    private static String resourcePath(String namespace, String type) {
        // The tags resource has one name, and its guard claims only that one.
        String name = "tags".equals(type) ? "default" : "name";
        return "/subscriptions/sub/resourceGroups/rg/providers/" + namespace + "/" + type + "/" + name;
    }

    /**
     * The load-bearing ordering invariant. A shorter suffix must never be tried before a longer one, or
     * {@code devstoreaccount1-cosmos-table} would resolve to {@code table} instead of {@code cosmos-table}.
     */
    @Test
    void accountSuffixesAreMatchedLongestFirst() {
        List<SuffixRoute> routes = filter.accountSuffixRoutes();
        for (int i = 1; i < routes.size(); i++) {
            int previous = routes.get(i - 1).suffix().length();
            int current = routes.get(i).suffix().length();
            assertTrue(previous >= current,
                "account suffixes must be longest-first, but " + routes.get(i - 1).suffix()
                    + " (" + previous + ") precedes " + routes.get(i).suffix() + " (" + current + ")");
        }
        int cosmosTable = indexOfSuffix(routes, "-cosmos-table");
        int table = indexOfSuffix(routes, "-table");
        assertTrue(cosmosTable < table, "-cosmos-table must be tried before -table");
    }

    /**
     * The guarded routes (Managed Identity, Azure Policy, RBAC) must be tried before the broader providers: a
     * path may carry both a Compute/ContainerService segment and a trailing ManagedIdentity or
     * Authorization segment. Handler discovery order is arbitrary, so ArmRouter's guarded-first sort is
     * what guarantees this.
     */
    @Test
    void guardedProvidersAreTriedBeforeUnguardedOnes() {
        List<Map.Entry<String, String>> providers = armRouter.providerRoutesInMatchOrder();
        assertEquals(Set.of("managedidentity", "policy", "rbac"),
            Set.of(providers.get(0).getValue(), providers.get(1).getValue(), providers.get(2).getValue()),
            "the guarded Managed Identity, Azure Policy and RBAC routes must sort first, got " + providers);
    }

    /**
     * Two handlers claiming the same suffix would otherwise resolve by CDI discovery order — a
     * nondeterministic wiring bug. Startup must fail loudly instead.
     */
    @Test
    void duplicateSuffixClaimedByTwoHandlersFailsFast() {
        List<SuffixRoute> clashing = List.of(
            new SuffixRoute("-queue", "queue"),
            new SuffixRoute("-queue", "someOtherService")
        );
        IllegalStateException failure = Assertions.assertThrows(
            IllegalStateException.class,
            () -> AzureRoutingFilter.rejectDuplicateSuffixes("account", clashing));
        assertTrue(failure.getMessage().contains("-queue"), failure.getMessage());
        assertTrue(failure.getMessage().contains("someOtherService"), failure.getMessage());
    }

    /** The happy path must not throw — otherwise the guard above would be vacuous. */
    @Test
    void distinctSuffixesPassTheDuplicateCheck() {
        AzureRoutingFilter.rejectDuplicateSuffixes("account",
            List.of(new SuffixRoute("-queue", "queue"), new SuffixRoute("-table", "table")));
    }

    /**
     * The provider counterpart of the suffix guard. Two handlers claiming the same {@code Microsoft.X}
     * namespace must fail loudly at startup rather than resolve silently by sort order — otherwise the
     * ARM provider table reintroduces the exact nondeterminism the suffix guards remove.
     */
    @Test
    void duplicateProviderNamespaceFailsFast() {
        var always = ServiceRoutes.ProviderRoute.ALWAYS;
        List<ArmRouter.ResolvedProvider> clashing = List.of(
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Cache/", "redis", always),
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Cache/", "someOtherService", always)
        );
        IllegalStateException failure = Assertions.assertThrows(
            IllegalStateException.class,
            () -> ArmRouter.rejectDuplicateProviders(clashing));
        assertTrue(failure.getMessage().contains("Microsoft.Cache"), failure.getMessage());
        assertTrue(failure.getMessage().contains("someOtherService"), failure.getMessage());
    }

    /** Distinct provider namespaces must pass — otherwise the guard above would be vacuous. */
    @Test
    void distinctProvidersPassTheDuplicateCheck() {
        var always = ServiceRoutes.ProviderRoute.ALWAYS;
        ArmRouter.rejectDuplicateProviders(List.of(
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Cache/", "redis", always),
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Sql/", "sql", always)));
    }

    /** Guarded routes may share a namespace, each claiming its own types; an unguarded one beside them may not. */
    @Test
    void onlyGuardedRoutesMayShareANamespace() {
        Predicate<String> policyTypes = path -> path.contains("/policy");
        Predicate<String> roleTypes = path -> path.contains("/role");
        ArmRouter.rejectDuplicateProviders(List.of(
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Authorization/", "policy", policyTypes),
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Authorization/", "rbac", roleTypes)));
        Assertions.assertThrows(IllegalStateException.class, () -> ArmRouter.rejectDuplicateProviders(List.of(
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Authorization/", "policy", policyTypes),
            new ArmRouter.ResolvedProvider("/providers/Microsoft.Authorization/", "other",
                ServiceRoutes.ProviderRoute.ALWAYS))));
    }

    private static int indexOfSuffix(List<SuffixRoute> routes, String suffix) {
        for (int i = 0; i < routes.size(); i++) {
            if (routes.get(i).suffix().equals(suffix)) {
                return i;
            }
        }
        throw new AssertionError("suffix not present in assembled table: " + suffix);
    }
}
