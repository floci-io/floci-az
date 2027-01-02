package io.floci.az.core;

import io.quarkus.test.junit.QuarkusTest;
import org.hamcrest.Matchers;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Characterization test for {@link AzureRoutingFilter}: pins the path/host → serviceType routing
 * decisions that the A4 decomposition must preserve byte-for-byte. Written against the pre-refactor
 * filter; must stay green through the refactor.
 *
 * <p>Signals used to observe the routing decision without coupling to handler internals:
 * <ul>
 *   <li>Key Vault answers a bodiless probe with {@code 401 WWW-Authenticate: Bearer} (challenge) —
 *       distinctive to the keyvault route.</li>
 *   <li>A disabled-by-default Cosmos engine reaches the terminal dispatch, which emits
 *       {@code 503 "The <serviceType> service is disabled..."} — the body echoes the resolved
 *       serviceType, so it pins each {@code -cosmos-*} suffix AND the longest-first ordering
 *       (a mis-order would echo {@code table}/{@code cosmos} instead of {@code cosmos-table}).</li>
 *   <li>Blob/Queue list roots return XML {@code <EnumerationResults>}.</li>
 *   <li>The Azure Stack / Graph anti-routes return 404.</li>
 * </ul>
 */
@QuarkusTest
@DisplayName("AzureRoutingFilter — routing characterization (A4 safety net)")
class AzureRoutingFilterTest {

    // ── Anti-routes: deliberate 404s (uncovered elsewhere) ──────────────────────

    // The filter returns null for metadata/endpoints (not routed to any service handler) so
    // go-azure-sdk does not detect Azure Stack; the downstream fallthrough currently answers 200.
    // Characterizes the filter's null-return decision, which A4 must preserve.

    @Test
    void metadataEndpointsIsAntiRouted() {
        given().when().get("/metadata/endpoints").then().statusCode(200);
    }

    // v1.0/* is a real route (GraphServiceHandler, "graph" service type) rather than an anti-route;
    // servicePrincipals is the one endpoint it implements, so it still answers 200.
    @Test
    void graphV1RoutesToGraphHandler() {
        given().when().get("/v1.0/servicePrincipals").then().statusCode(200);
    }

    @Test
    void botConnectorRoutesAreDisabledByDefault() {
        given().when().get("/v3/.well-known/openid-configuration").then().statusCode(503)
                .body(containsString("ServiceDisabled"));
        given().when().get("/v3/keys").then().statusCode(503)
                .body(containsString("ServiceDisabled"));
        given().when().post("/v3/conversations").then().statusCode(503)
                .body(containsString("ServiceDisabled"));
    }

    // ── Host-suffix routing ─────────────────────────────────────────────────────

    @Test
    void hostVaultAzureNetRoutesToKeyVault() {
        given().header("Host", "myvault.vault.azure.net")
                .when().get("/secrets/foo?api-version=7.4")
                .then().statusCode(401)
                .header("WWW-Authenticate", containsString("Bearer"));
    }

    @Test
    void hostBlobCoreWindowsNetRoutesToBlob() {
        given().header("Host", "acct.blob.core.windows.net")
                .when().get("/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    @Test
    void hostDfsCoreWindowsNetRoutesToBlob() {
        // DFS maps to the blob handler (not a distinct dfs type) — quirk to preserve.
        given().header("Host", "acct.dfs.core.windows.net")
                .when().get("/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    @Test
    void hostQueueCoreWindowsNetRoutesToQueue() {
        given().header("Host", "acct.queue.core.windows.net")
                .when().get("/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    // ── Account-name suffix routing (the 20-branch chain → table) ────────────────

    @Test
    void keyvaultSuffixRoutesToKeyVault() {
        given().when().get("/devstoreaccount1-keyvault/secrets/foo?api-version=7.4")
                .then().statusCode(401)
                .header("WWW-Authenticate", containsString("Bearer"));
    }

    @Test
    void managedhsmSuffixRoutesToKeyVault() {
        given().when().get("/devstoreaccount1-managedhsm/secrets/foo?api-version=7.4")
                .then().statusCode(401)
                .header("WWW-Authenticate", containsString("Bearer"));
    }

    @Test
    void managedhsmSuffixActivatesHsmFlavor() {
        given().when().get("/devstoreaccount1-managedhsm/secrets/foo?api-version=7.4")
                .then().statusCode(401)
                .header("WWW-Authenticate", containsString("resource=\"https://managedhsm.azure.net\""));
    }

    @Test
    void clientSuppliedAccountSuffixHeaderIsIgnored() {
        // A client-crafted x-floci-account-suffix must not flip an ordinary vault request to HSM flavor.
        given().header("x-floci-account-suffix", "-managedhsm")
                .when().get("/devstoreaccount1-keyvault/secrets/foo?api-version=7.4")
                .then().statusCode(401)
                .header("WWW-Authenticate", containsString("resource=\"https://vault.azure.net\""));
    }

    @Test
    void clientSuppliedSuffixHeaderIgnoredOnHostRoute() {
        // The host-based route does NOT overwrite the suffix header, so only the strip protects it.
        given().header("Host", "myvault.vault.azure.net")
                .header("x-floci-account-suffix", "-managedhsm")
                .when().get("/secrets/foo?api-version=7.4")
                .then().statusCode(401)
                .header("WWW-Authenticate", containsString("resource=\"https://vault.azure.net\""));
    }

    // NOTE: a mixed-case variant of the spoof header is intentionally not pinned here. RESTEasy's
    // header map is already case-insensitive at the current Quarkus version, so a test asserting
    // "X-Floci-Account-Suffix" is stripped cannot distinguish the case-insensitive strip loop in
    // AzureRoutingFilter from a plain single-key remove. That loop is defense-in-depth (kept), and
    // its behavior is already covered by the two suffix-spoofing tests above.

    @Test
    void blobDefaultAccountRoutesToBlob() {
        given().when().get("/devstoreaccount1/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    @Test
    void serviceBusSignalsDoNotOverridePathStyleBlobRouting() {
        given().queryParam("restype", "container").queryParam("api-version", "2021-05")
                .when().put("/routingstorage/subscriptions")
                .then().statusCode(201);
        given().header("x-ms-blob-type", "BlockBlob").body("storage payload")
                .queryParam("api-version", "2021-05")
                .when().put("/routingstorage/subscriptions/blob")
                .then().statusCode(201);

        given().queryParam("api-version", "2021-05")
                .when().get("/routingstorage/subscriptions/blob")
                .then()
                .statusCode(200)
                .body(containsString("storage payload"));
    }

    @Test
    void serviceBusSignalsDoNotOverridePathStyleQueueRouting() {
        given().queryParam("restype", "queue").queryParam("api-version", "2021-05")
                .when().put("/routingqueue/subscriptions")
                .then().statusCode(201);

        given().contentType("application/xml")
                .body("<QueueMessage><MessageText>storage payload</MessageText></QueueMessage>")
                .when().post("/routingqueue/subscriptions/messages")
                .then().statusCode(201);
        given().when().get("/routingqueue/subscriptions/messages")
                .then()
                .statusCode(200)
                .body(containsString("storage payload"));
    }

    @Test
    void queueSuffixRoutesToQueue() {
        given().when().get("/devstoreaccount1-queue/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    @Test
    void serviceBusSdkSignalOverridesEntityNameAccountSuffix() {
        given().header("User-Agent", "azsdk-net-Messaging.ServiceBus/7.20.1")
                .queryParam("api-version", "2021-05")
                .when().get("/orders-queue")
                .then()
                .statusCode(404)
                .contentType("application/atom+xml")
                .body(containsString("<Code>404</Code>"));
    }

    /**
     * The six {@code -cosmos-*} engine suffixes (disabled by default) each echo their exact
     * serviceType in the terminal 503 — pinning the suffix map and the mandatory longest-first
     * ordering in one shot.
     */
    @Test
    void cosmosEngineSuffixesResolveToExactServiceType() {
        assertDisabledEcho("devstoreaccount1-cosmos-mongo/dbs", "cosmos-mongo");
        assertDisabledEcho("devstoreaccount1-cosmos-table/dbs", "cosmos-table");
        assertDisabledEcho("devstoreaccount1-cosmos-cassandra/dbs", "cosmos-cassandra");
        assertDisabledEcho("devstoreaccount1-cosmos-gremlin/dbs", "cosmos-gremlin");
        assertDisabledEcho("devstoreaccount1-cosmos-postgresql/dbs", "cosmos-postgresql");
        assertDisabledEcho("devstoreaccount1-cosmos-nosql/dbs", "cosmos-nosql");
    }

    private static void assertDisabledEcho(String path, String expectedServiceType) {
        given().when().get("/" + path)
                .then().statusCode(503)
                .body(containsString("The " + expectedServiceType + " service is disabled"));
    }

    // ── Key Vault data-plane paths at the ARM base URL ──────────────────────────

    /**
     * The azurerm v3 provider sends Key Vault data-plane calls to the ARM base URL rather than to
     * {@code *.vault.azure.net}. Every KV collection must be recognised both as a bare name (a list
     * call) and as a prefix (an item call).
     *
     * <p>Bare {@code deletedsecrets}/{@code deletedcertificates}/{@code deletedkeys} were NOT matched
     * before the routing-table rewrite: the prefix ladder tested {@code startsWith("deletedsecrets/")}
     * without the corresponding {@code equals}, so the list-deleted-secrets call fell through to the
     * account-suffix terminal and was served by the blob handler with account name
     * {@code deletedsecrets}. These cases pin the fix.</p>
     */
    @Test
    void keyVaultCollectionsAtArmBaseRouteToKeyVault() {
        for (String collection : new String[] {
                "secrets", "certificates", "keys", "deletedsecrets", "deletedcertificates", "deletedkeys", "rng"}) {
            assertKeyVaultChallenge("/" + collection + "?api-version=7.4");
            assertKeyVaultChallenge("/" + collection + "/foo?api-version=7.4");
        }
    }

    /** A path that merely starts with a collection name is not a Key Vault path. */
    @Test
    void collectionNamePrefixIsNotAKeyVaultRoute() {
        given().when().get("/secretsaccount/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    private static void assertKeyVaultChallenge(String path) {
        given().when().get(path)
                .then().statusCode(401)
                .header("WWW-Authenticate", containsString("Bearer"));
    }

    // ── ARM provider-namespace routing ──────────────────────────────────────────

    @Test
    void managedIdentityProviderRoutesToManagedIdentity() {
        // Bare identity path resolves; a valid GET of a missing identity → 404 ResourceNotFound.
        given().when().get("/subscriptions/s/resourceGroups/rg"
                        + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/none?api-version=2024-11-30")
                .then().statusCode(404)
                .body(containsString("ResourceNotFound"));
    }

    @Test
    void managedIdentityNestedProviderFallsThroughToArm() {
        // A role assignment scoped to an identity has a LATER /providers/ segment: the managed-identity
        // guard must let it fall through to RBAC, not capture it as an identity. Deleting an assignment that
        // does not exist is 204 (RoleAssignments_Delete).
        given().when().delete("/subscriptions/s/resourceGroups/rg"
                        + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/id1"
                        + "/providers/Microsoft.Authorization/roleAssignments/"
                        + "11111111-1111-1111-1111-111111111111?api-version=2022-04-01")
                .then().statusCode(204);
    }

    // ── Host-style addressing on emulator hostnames (#267) ──────────────────────
    //
    // Real Azure and Azurite address storage host-style: the account is the first host label and the
    // container is the first path segment ({account}.{service}.{host}). Without these routes, a
    // host-style request has its container consumed as the account and Create Container answers 501 —
    // which blocks the Azure Functions host's AzureWebJobsStorage bootstrap.

    @Test
    void hostStyleBlobCreateContainerOnEmulatorHost() {
        // The exact #267 reproduction: PUT /awjh?restype=container, Host: devstoreaccount1.blob.localhost.
        given().header("Host", "devstoreaccount1.blob.localhost:4577")
                .queryParam("restype", "container")
                .when().put("/hoststyle-awjh")
                .then().statusCode(201);
    }

    @Test
    void hostStyleAndPathStyleShareTheAccountNamespace() {
        // A blob written host-style (docker-alias-shaped hostname) must be readable path-style:
        // both addressings resolve to the same account.
        given().header("Host", "devstoreaccount1.blob.floci-az")
                .queryParam("restype", "container")
                .when().put("/hoststyle-shared")
                .then().statusCode(201);
        given().header("Host", "devstoreaccount1.blob.floci-az")
                .header("x-ms-blob-type", "BlockBlob").body("host-style payload")
                .when().put("/hoststyle-shared/blob1")
                .then().statusCode(201);

        given().when().get("/devstoreaccount1/hoststyle-shared/blob1")
                .then().statusCode(200)
                .body(containsString("host-style payload"));
    }

    @Test
    void hostStyleQueueListOnEmulatorHost() {
        given().header("Host", "devstoreaccount1.queue.localhost:4577")
                .when().get("/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    @Test
    void hostStyleTableCreateOnEmulatorHost() {
        given().header("Host", "devstoreaccount1.table.localhost:4577")
                .contentType("application/json")
                .body("{\"TableName\":\"hostStyleTbl\"}")
                .when().post("/Tables")
                .then().statusCode(201);
    }

    @Test
    void hostTableCoreWindowsNetRoutesToTable() {
        given().header("Host", "acct.table.core.windows.net")
                .contentType("application/json")
                .body("{\"TableName\":\"hostSuffixTbl\"}")
                .when().post("/Tables")
                .then().statusCode(201);
    }

    @Test
    void hostStyleAddressingIsCaseInsensitive() {
        // Hostnames are case-insensitive (RFC 4343): a mixed-case Host must still route host-style,
        // and the account label must land in the lowercase account namespace.
        given().header("Host", "DevStoreAccount1.BLOB.Localhost:4577")
                .queryParam("restype", "container")
                .when().put("/hoststyle-case")
                .then().statusCode(201);

        given().when().get("/devstoreaccount1/?comp=list")
                .then().statusCode(200)
                .body(containsString("hoststyle-case"));
    }

    @Test
    void dottedHostWithoutServiceMarkerStaysPathStyle() {
        // A multi-label Host that carries no service marker (an emulator served at an FQDN) must keep
        // path-style resolution: the first path segment is the account, not a container.
        given().header("Host", "floci-az.mycorp.local:4577")
                .when().get("/devstoreaccount1/?comp=list")
                .then().statusCode(200)
                .body(containsString("EnumerationResults"));
    }

    @Test
    void policyProviderRoutesToPolicyAtEveryScope() {
        // Tenant-rooted built-in listing: no segment precedes "providers/", yet the guarded policy
        // route must still claim it (empty, since no built-ins are seeded).
        given().when().get("/providers/Microsoft.Authorization/policyDefinitions?api-version=2025-03-01")
                .then().statusCode(200)
                .body(containsString("\"value\":[]"));
        // Subscription-rooted: a missing definition is the policy 404, not the generic ARM 404.
        given().when().get("/subscriptions/s/providers/Microsoft.Authorization/policyDefinitions/none"
                        + "?api-version=2025-03-01")
                .then().statusCode(404)
                .body(containsString("PolicyDefinitionNotFound"));
    }

    @Test
    void resourceGraphQueriesRouteToResourceGraph() {
        // Resource Graph is tenant-rooted and POST-only: the provider route claims the query endpoint ...
        given().contentType("application/json").body("{\"query\": \"resources | count\"}")
                .when().post("/providers/Microsoft.ResourceGraph/resources?api-version=2024-04-01")
                .then().statusCode(200)
                .body(containsString("\"totalRecords\""));
        // ... and answers its own 404 for a resource type the namespace does not have.
        given().when().get("/providers/Microsoft.ResourceGraph/operations?api-version=2024-04-01")
                .then().statusCode(404)
                .body(containsString("InvalidResourceType"));
    }

    @Test
    void managementGroupsRouteToTheirHandlerAndPolicyKeepsItsManagementGroupScope() {
        given().when().get("/providers/Microsoft.Management/managementGroups?api-version=2023-04-01")
                .then().statusCode(200)
                .body(containsString("Tenant Root Group"));
        // A policy definition at management-group scope is still the policy handler's: the last
        // Microsoft.Authorization segment decides, not the Microsoft.Management prefix.
        given().when().get("/providers/Microsoft.Management/managementGroups/mg/providers/Microsoft.Authorization/policyDefinitions/none"
                        + "?api-version=2025-03-01")
                .then().statusCode(404)
                .body(containsString("PolicyDefinitionNotFound"));
    }

    @Test
    void policyGuardLeavesOtherAuthorizationResourcesToArm() {
        // Role assignments share the Microsoft.Authorization namespace but are not policy resources:
        // the policy guard must not capture them; RBAC answers the missing assignment.
        given().when().get("/subscriptions/s/providers/Microsoft.Authorization/roleAssignments/"
                        + "11111111-1111-1111-1111-111111111111?api-version=2022-04-01")
                .then().statusCode(404)
                .body(Matchers.not(containsString("Policy")));
    }

    @Test
    void aPathKeepsWhatFollowsASemicolon() {
        // JAX-RS would take it for matrix parameters.
        assertEquals("/a;b;c/d;e", AzureRoutingFilter.wholePath("/a;b%3Bc/d;e", "/a;c/d"));
        assertEquals("/a+b;c d", AzureRoutingFilter.wholePath("/a+b;c%20d", "/a+b"));
        assertEquals("/a b", AzureRoutingFilter.wholePath("/a%20b", "/a b"));
        assertEquals("/a", AzureRoutingFilter.wholePath("/a;%zz", "/a"));
    }
}
