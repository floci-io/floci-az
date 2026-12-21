package io.floci.az.services.aks;

import io.floci.az.testing.NoDockerProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Quarkus-level tests for {@link AksHandler}.
 *
 * <p>Always runs in mocked mode (no k3s container) regardless of the default in application.yml.
 * Covers ARM path routing, CRUD, credentials, and agent pools.
 */
@QuarkusTest
@TestProfile(NoDockerProfile.class)
@DisplayName("AksHandler — routing and CRUD (mocked mode)")
@SuppressWarnings("unused")
class AksHandlerTest {

    private static final String SUB  = "test-sub-aks";
    private static final String RG   = "test-rg-aks";
    private static final String BASE =
            "/subscriptions/" + SUB + "/resourceGroups/" + RG
            + "/providers/Microsoft.ContainerService";

    @Test
    void workloadIdentityAndIssuerSurviveUpdatesAndDiscoveryTracksEnablement() {
        String path = BASE + "/managedClusters/oidc?api-version=2024-04-01";
        given().contentType("application/json").body("{}").put(path).then().statusCode(201)
                .body("properties.oidcIssuerProfile.enabled", is(false))
                .body("properties", not(hasKey("securityProfile")));
        String issuer = given().contentType("application/json").body("""
                {"location":"eastus","properties":{
                  "oidcIssuerProfile":{"enabled":true,"issuerURL":"ignored"},
                  "securityProfile":{"workloadIdentity":{"enabled":true}}}}
                """).put(path).then().statusCode(200)
                .body("properties.securityProfile.workloadIdentity.enabled", is(true))
                .body("properties.oidcIssuerProfile.enabled", is(true))
                .extract().path("properties.oidcIssuerProfile.issuerURL");
        URI uri = URI.create(issuer);
        org.junit.jupiter.api.Assertions.assertEquals("eastus.oic.prod-aks.azure.com", uri.getHost());
        given().contentType("application/json").body("{}").put(path).then().statusCode(200);
        given().get(path).then().statusCode(200)
                .body("properties.oidcIssuerProfile.issuerURL", is(issuer))
                .body("properties.securityProfile.workloadIdentity.enabled", is(true));
        String discovery = uri.getPath() + ".well-known/openid-configuration";
        given().header("Host", uri.getAuthority()).get(discovery).then().statusCode(200)
                .body("issuer", is(issuer)).body("jwks_uri", is(issuer + "openid/v1/jwks"))
                .body("id_token_signing_alg_values_supported", contains("RS256"));
        given().header("Host", uri.getAuthority()).get(uri.getPath() + "openid/v1/jwks").then()
                .statusCode(200).body("keys[0].kty", is("RSA")).body("keys[0].n", not(emptyOrNullString()));
        given().contentType("application/json").body("""
                {"properties":{"oidcIssuerProfile":{"enabled":false}}}
                """).put(path).then().statusCode(200).body("properties.oidcIssuerProfile", not(hasKey("issuerURL")));
        given().header("Host", uri.getAuthority()).get(discovery).then().statusCode(404);
    }

    @Test
    void emptyWorkloadIdentityObjectKeepsStoredMembers() {
        String path = BASE + "/managedClusters/wi-merge?api-version=2024-04-01";
        given().contentType("application/json").body("""
                {"location":"eastus","properties":{"securityProfile":{"workloadIdentity":{"enabled":true}}}}
                """).put(path).then().statusCode(201)
                .body("properties.securityProfile.workloadIdentity.enabled", is(true));
        given().contentType("application/json").body("""
                {"location":"eastus","properties":{"securityProfile":{"workloadIdentity":{}}}}
                """).put(path).then().statusCode(200)
                .body("properties.securityProfile.workloadIdentity.enabled", is(true));
        given().contentType("application/json").body("""
                {"location":"eastus","properties":{"securityProfile":{"workloadIdentity":{"enabled":false}}}}
                """).put(path).then().statusCode(200)
                .body("properties.securityProfile.workloadIdentity.enabled", is(false));
    }

    @Test
    void nullOidcAndSecurityProfilesKeepStoredProfiles() {
        String path = BASE + "/managedClusters/oidc-null?api-version=2024-04-01";
        String issuer = given().contentType("application/json").body("""
                {"location":"eastus","properties":{
                  "oidcIssuerProfile":{"enabled":true},
                  "securityProfile":{"workloadIdentity":{"enabled":true}}}}
                """).put(path).then().statusCode(201)
                .extract().path("properties.oidcIssuerProfile.issuerURL");
        for (String props : List.of("\"oidcIssuerProfile\":null,\"securityProfile\":null",
                "\"securityProfile\":{\"workloadIdentity\":null}")) {
            given().contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{" + props + "}}")
                    .put(path).then().statusCode(200);
            given().get(path).then().statusCode(200)
                    .body("properties.oidcIssuerProfile.enabled", is(true))
                    .body("properties.oidcIssuerProfile.issuerURL", is(issuer))
                    .body("properties.securityProfile.workloadIdentity.enabled", is(true));
        }
    }

    @Test
    void recreatedClusterGetsANewOidcIssuer() {
        String path = BASE + "/managedClusters/issuer-id?api-version=2024-04-01";
        String body = """
                {"location":"eastus","properties":{"oidcIssuerProfile":{"enabled":true}}}
                """;
        String first = given().contentType("application/json").body(body).put(path).then().statusCode(201)
                .extract().path("properties.oidcIssuerProfile.issuerURL");
        given().contentType("application/json").body(body).put(path).then().statusCode(200)
                .body("properties.oidcIssuerProfile.issuerURL", is(first));
        given().contentType("application/json").body("""
                {"location":"eastus","properties":{"oidcIssuerProfile":{"enabled":false}}}
                """).put(path).then().statusCode(200)
                .body("properties.oidcIssuerProfile", not(hasKey("issuerURL")));
        given().contentType("application/json").body(body).put(path).then().statusCode(200)
                .body("properties.oidcIssuerProfile.issuerURL", is(first));
        given().delete(path).then().statusCode(202);
        String second = given().contentType("application/json").body(body).put(path).then().statusCode(201)
                .extract().path("properties.oidcIssuerProfile.issuerURL");
        assertNotEquals(first, second);
    }

    @Test
    void malformedWorkloadIdentityProfilesAreRejected() {
        for (String member : List.of("\"oidcIssuerProfile\":[]", "\"oidcIssuerProfile\":{\"enabled\":1}",
                "\"securityProfile\":true", "\"securityProfile\":{\"workloadIdentity\":false}",
                "\"securityProfile\":{\"workloadIdentity\":{\"enabled\":\"yes\"}}")) {
            given().contentType("application/json").body("{\"properties\":{" + member + "}}")
                    .put(BASE + "/managedClusters/invalid?api-version=2024-04-01").then().statusCode(400);
        }
    }

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    // ── GET unknown cluster → 404 ─────────────────────────────────────────────

    @Test
    @DisplayName("GET unknown cluster returns 404")
    void getUnknownClusterReturns404() {
        given()
            .when().get(BASE + "/managedClusters/no-such-cluster?api-version=2024-04-01")
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
    }

    // ── CREATE cluster (mocked → 201, provisioningState=Succeeded) ───────────

    @Test
    @DisplayName("PUT cluster creates cluster and returns 201 with Succeeded state")
    void createClusterReturns201() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "eastus",
                  "properties": {
                    "kubernetesVersion": "1.29",
                    "dnsPrefix": "my-aks-dns",
                    "agentPoolProfiles": [
                      {"name": "nodepool1", "count": 2, "vmSize": "Standard_DS2_v2",
                       "osType": "Linux", "mode": "System"}
                    ]
                  }
                }
                """)
            .when().put(BASE + "/managedClusters/my-cluster?api-version=2024-04-01")
            .then().statusCode(201)
            .body("name", equalTo("my-cluster"))
            .body("type", equalTo("Microsoft.ContainerService/managedClusters"))
            .body("location", equalTo("eastus"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.kubernetesVersion", equalTo("1.29"))
            .body("properties.dnsPrefix", equalTo("my-aks-dns"))
            .body("properties.agentPoolProfiles", hasSize(1))
            .body("properties.agentPoolProfiles[0].name", equalTo("nodepool1"))
            .body("properties.agentPoolProfiles[0].count", equalTo(2))
            .body("id", containsString("/managedClusters/my-cluster"));
    }

    @Test
    @DisplayName("Cluster and agent-pool responses keep osDiskSizeGB and upgradeSettings")
    void agentPoolResponsesKeepDiskAndUpgradeSettings() {
        given()
            .contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"dnsPrefix":"pool-settings",
                 "agentPoolProfiles":[{"name":"system","count":1,"vmSize":"Standard_D2as_v4",
                   "mode":"System","osDiskSizeGB":64,"upgradeSettings":{"maxSurge":"10%"}}]}}
                """)
            .when().put(BASE + "/managedClusters/pool-settings?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.agentPoolProfiles[0].osDiskSizeGB", equalTo(64))
            .body("properties.agentPoolProfiles[0].upgradeSettings.maxSurge", equalTo("10%"));

        given()
            .when().get(BASE + "/managedClusters/pool-settings/agentPools/system?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.osDiskSizeGB", equalTo(64))
            .body("properties.upgradeSettings.maxSurge", equalTo("10%"));

        given()
            .contentType("application/json")
            .body("{\"properties\":{\"count\":2,\"osDiskSizeGB\":128,\"upgradeSettings\":{\"maxUnavailable\":\"0\"}}}")
            .when().put(BASE + "/managedClusters/pool-settings/agentPools/system?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.count", equalTo(2))
            .body("properties.osDiskSizeGB", equalTo(128))
            .body("properties.upgradeSettings.maxUnavailable", equalTo("0"));

        // A cluster PUT that leaves both fields out keeps what the pool already has.
        given()
            .contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"dnsPrefix":"pool-settings",
                 "agentPoolProfiles":[{"name":"system","count":1,"vmSize":"Standard_D2as_v4","mode":"System"}]}}
                """)
            .when().put(BASE + "/managedClusters/pool-settings?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.agentPoolProfiles[0].osDiskSizeGB", equalTo(128))
            .body("properties.agentPoolProfiles[0].upgradeSettings.maxUnavailable", equalTo("0"));

        // The agent-pool PUT keeps them too when its properties omit them.
        given()
            .contentType("application/json")
            .body("{\"properties\":{\"count\":3}}")
            .when().put(BASE + "/managedClusters/pool-settings/agentPools/system?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.count", equalTo(3))
            .body("properties.osDiskSizeGB", equalTo(128))
            .body("properties.upgradeSettings.maxUnavailable", equalTo("0"));
    }

    @Test
    @DisplayName("Cluster PUT without agentPoolProfiles keeps the stored pools and their settings")
    void clusterPutWithoutAgentPoolsKeepsStoredPools() {
        given()
            .contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"dnsPrefix":"keep-pools",
                 "agentPoolProfiles":[{"name":"system","count":1,"vmSize":"Standard_D2as_v4",
                   "mode":"System","osDiskSizeGB":64,"upgradeSettings":{"maxSurge":"10%"}}]}}
                """)
            .when().put(BASE + "/managedClusters/keep-pools?api-version=2025-07-01")
            .then().statusCode(201);

        // A cluster-only PUT leaves agentPoolProfiles out: the stored list must stay.
        given()
            .contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"dnsPrefix":"keep-pools","kubernetesVersion":"1.30"}}
                """)
            .when().put(BASE + "/managedClusters/keep-pools?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.kubernetesVersion", equalTo("1.30"))
            .body("properties.agentPoolProfiles", hasSize(1))
            .body("properties.agentPoolProfiles[0].name", equalTo("system"))
            .body("properties.agentPoolProfiles[0].osDiskSizeGB", equalTo(64))
            .body("properties.agentPoolProfiles[0].upgradeSettings.maxSurge", equalTo("10%"));

        given()
            .when().get(BASE + "/managedClusters/keep-pools/agentPools/system?api-version=2025-07-01")
            .then().statusCode(200)
            .body("name", equalTo("system"))
            .body("properties.osDiskSizeGB", equalTo(64))
            .body("properties.upgradeSettings.maxSurge", equalTo("10%"));
    }

    @Test
    @DisplayName("Explicit null on pool fields behaves like an omitted field")
    void explicitNullPoolFieldsKeepStoredValues() {
        given()
            .contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"dnsPrefix":"null-pools",
                 "agentPoolProfiles":[{"name":"system","count":1,"vmSize":"Standard_D2as_v4",
                   "mode":"System","osDiskSizeGB":64,"upgradeSettings":{"maxSurge":"10%"}}]}}
                """)
            .when().put(BASE + "/managedClusters/null-pools?api-version=2025-07-01")
            .then().statusCode(201);

        // A pool listed with explicit nulls keeps what it stored.
        given()
            .contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"dnsPrefix":"null-pools",
                 "agentPoolProfiles":[{"name":"system","count":1,"vmSize":"Standard_D2as_v4",
                   "mode":"System","osDiskSizeGB":null,"upgradeSettings":null}]}}
                """)
            .when().put(BASE + "/managedClusters/null-pools?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.agentPoolProfiles[0].osDiskSizeGB", equalTo(64))
            .body("properties.agentPoolProfiles[0].upgradeSettings.maxSurge", equalTo("10%"));

        // The agent-pool PUT takes the same path for null.
        given()
            .contentType("application/json")
            .body("{\"properties\":{\"count\":2,\"osDiskSizeGB\":null,\"upgradeSettings\":null}}")
            .when().put(BASE + "/managedClusters/null-pools/agentPools/system?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.count", equalTo(2))
            .body("properties.osDiskSizeGB", equalTo(64))
            .body("properties.upgradeSettings.maxSurge", equalTo("10%"));

        // On a new pool, null leaves the fields unset, exactly like omission.
        given()
            .contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"dnsPrefix":"null-new",
                 "agentPoolProfiles":[{"name":"fresh","count":1,"osDiskSizeGB":null,"upgradeSettings":null}]}}
                """)
            .when().put(BASE + "/managedClusters/null-new?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.agentPoolProfiles[0].osDiskSizeGB", nullValue())
            .body("properties.agentPoolProfiles[0].upgradeSettings", nullValue());
    }

    @Test
    @DisplayName("Pool tags are returned on the cluster and the agent pool, apart from the cluster's own tags")
    void poolTagsAreReturnedOnBothReads() {
        putCluster("pool-tags", """
                {"location":"eastus","tags":{"scope":"cluster"},"properties":{"dnsPrefix":"pool-tags",
                 "agentPoolProfiles":[{"name":"system","count":1,"mode":"System","tags":{"scope":"pool"}},
                   {"name":"plain","count":1,"mode":"User"}]}}
                """, 201);

        given()
            .when().get(BASE + "/managedClusters/pool-tags?api-version=2025-07-01")
            .then().statusCode(200)
            .body("tags", equalTo(Map.of("scope", "cluster")))
            .body("properties.agentPoolProfiles[0].tags", equalTo(Map.of("scope", "pool")))
            .body("properties.agentPoolProfiles[1]", not(hasKey("tags")));
        agentPool("pool-tags", "system").body("properties.tags", equalTo(Map.of("scope", "pool")));
        agentPool("pool-tags", "plain").body("properties", not(hasKey("tags")));
    }

    @Test
    @DisplayName("A cluster PUT keeps the pool tags it omits or sends as null, replaces those it sends, clears on {}")
    void clusterPutUpdatesPoolTags() {
        String body = """
                {"location":"eastus","properties":{"dnsPrefix":"tags-cluster",
                 "agentPoolProfiles":[{"name":"system","count":1,"mode":"System"%s}]}}
                """;
        putCluster("tags-cluster", body.formatted(",\"tags\":{\"a\":\"1\",\"b\":\"2\"}"), 201);

        putCluster("tags-cluster", body.formatted(""), 200)
            .body("properties.agentPoolProfiles[0].tags", equalTo(Map.of("a", "1", "b", "2")));
        putCluster("tags-cluster", body.formatted(",\"tags\":null"), 200)
            .body("properties.agentPoolProfiles[0].tags", equalTo(Map.of("a", "1", "b", "2")));
        putCluster("tags-cluster", body.formatted(",\"tags\":{\"a\":\"3\"}"), 200)
            .body("properties.agentPoolProfiles[0].tags", equalTo(Map.of("a", "3")));
        putCluster("tags-cluster", body.formatted(",\"tags\":{}"), 200)
            .body("properties.agentPoolProfiles[0]", not(hasKey("tags")));
        agentPool("tags-cluster", "system").body("properties", not(hasKey("tags")));
    }

    @Test
    @DisplayName("An agent-pool PUT keeps the tags it omits or sends as null, replaces those it sends, clears on {}")
    void agentPoolPutUpdatesTags() {
        putCluster("tags-pool", """
                {"location":"eastus","properties":{"dnsPrefix":"tags-pool"}}
                """, 201);

        putAgentPool("tags-pool", "{\"properties\":{\"count\":1,\"tags\":{\"a\":\"1\",\"b\":\"2\"}}}")
            .body("properties.tags", equalTo(Map.of("a", "1", "b", "2")));
        putAgentPool("tags-pool", "{\"properties\":{\"count\":2}}")
            .body("properties.tags", equalTo(Map.of("a", "1", "b", "2")));
        putAgentPool("tags-pool", "{\"properties\":{\"count\":2,\"tags\":null}}")
            .body("properties.tags", equalTo(Map.of("a", "1", "b", "2")));
        putAgentPool("tags-pool", "{\"properties\":{\"count\":2,\"tags\":{\"a\":\"3\"}}}")
            .body("properties.tags", equalTo(Map.of("a", "3")));
        given()
            .when().get(BASE + "/managedClusters/tags-pool?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.agentPoolProfiles.find { it.name == 'extra' }.tags", equalTo(Map.of("a", "3")));
        putAgentPool("tags-pool", "{\"properties\":{\"count\":2,\"tags\":{}}}")
            .body("properties", not(hasKey("tags")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"a\"", "[]", "1", "{\"a\":1}", "{\"a\":\"9\",\"b\":null}"})
    @DisplayName("Malformed pool tags are refused on both PUT routes and leave the stored pool as it was")
    void malformedPoolTagsAreRefused(String tags) {
        putCluster("tags-bad", """
                {"location":"eastus","properties":{"dnsPrefix":"tags-bad",
                 "agentPoolProfiles":[{"name":"first","count":1,"mode":"System"},
                   {"name":"extra","count":1,"mode":"User","tags":{"a":"1"}}]}}
                """, 201);

        putCluster("tags-bad", """
                {"location":"eastus","properties":{"dnsPrefix":"tags-bad",
                 "agentPoolProfiles":[{"name":"first","count":1,"mode":"System"},
                   {"name":"extra","count":5,"mode":"User","tags":%s}]}}
                """.formatted(tags), 400)
            .body("error.message", containsString("properties.agentPoolProfiles[1].tags"));
        putAgentPool("tags-bad", "extra", "{\"properties\":{\"count\":5,\"tags\":" + tags + "}}", 400)
            .body("error.message", containsString("'properties.tags'"));
        agentPool("tags-bad", "extra")
            .body("properties.count", equalTo(1))
            .body("properties.tags", equalTo(Map.of("a", "1")));

        // A refused create must not leave a pool behind.
        putAgentPool("tags-bad", "fresh", "{\"properties\":{\"count\":1,\"tags\":" + tags + "}}", 400);
        given()
            .when().get(BASE + "/managedClusters/tags-bad?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.agentPoolProfiles.name", contains("first", "extra"));
    }

    private static ValidatableResponse putCluster(String cluster, String body, int status) {
        return given()
            .contentType("application/json")
            .body(body)
            .when().put(BASE + "/managedClusters/" + cluster + "?api-version=2025-07-01")
            .then().statusCode(status);
    }

    private static ValidatableResponse putAgentPool(String cluster, String body) {
        return putAgentPool(cluster, "extra", body, 200);
    }

    private static ValidatableResponse putAgentPool(String cluster, String pool, String body, int status) {
        return given()
            .contentType("application/json")
            .body(body)
            .when().put(BASE + "/managedClusters/" + cluster + "/agentPools/" + pool + "?api-version=2025-07-01")
            .then().statusCode(status);
    }

    private static ValidatableResponse agentPool(String cluster, String pool) {
        return given()
            .when().get(BASE + "/managedClusters/" + cluster + "/agentPools/" + pool + "?api-version=2025-07-01")
            .then().statusCode(200);
    }

    // ── GET cluster after create ───────────────────────────────────────────────

    @Test
    @DisplayName("GET cluster after create returns 200")
    void getClusterAfterCreate() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"westus\",\"properties\":{\"kubernetesVersion\":\"1.30\"}}")
            .put(BASE + "/managedClusters/get-test?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .when().get(BASE + "/managedClusters/get-test?api-version=2024-04-01")
            .then().statusCode(200)
            .body("name", equalTo("get-test"))
            .body("location", equalTo("westus"))
            .body("properties.kubernetesVersion", equalTo("1.30"))
            .body("properties.provisioningState", equalTo("Succeeded"));
    }

    // ── DELETE cluster ─────────────────────────────────────────────────────────

    @Test
    @DisplayName("DELETE cluster returns 202 and subsequent GET returns 404")
    void deleteClusterReturns202() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(BASE + "/managedClusters/del-cluster?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .when().delete(BASE + "/managedClusters/del-cluster?api-version=2024-04-01")
            .then().statusCode(202);

        given()
            .when().get(BASE + "/managedClusters/del-cluster?api-version=2024-04-01")
            .then().statusCode(404);
    }

    @Test
    @DisplayName("DELETE cluster hands out LRO monitors that report Succeeded")
    void deletingAClusterReturnsPollableAsyncOperationHeaders() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"westus2\",\"properties\":{}}")
            .put(BASE + "/managedClusters/lro-cluster?api-version=2025-10-01")
            .then().statusCode(201);

        Response deleted = given()
            .when().delete(BASE + "/managedClusters/lro-cluster?api-version=2025-10-01");
        deleted.then()
            .statusCode(202)
            .header("Retry-After", "1")
            .header("Azure-AsyncOperation", allOf(
                containsString("/subscriptions/" + SUB
                        + "/providers/Microsoft.ContainerService/locations/westus2/operations/"),
                endsWith("?api-version=2025-10-01")))
            .header("Location", allOf(
                containsString("/subscriptions/" + SUB
                        + "/providers/Microsoft.ContainerService/locations/westus2/operationresults/"),
                endsWith("?api-version=2025-10-01")));

        given()
            .when().get(pathOf(deleted.header("Azure-AsyncOperation")))
            .then()
            .statusCode(200)
            .body("status", equalTo("Succeeded"));

        given()
            .when().get(pathOf(deleted.header("Location")))
            .then()
            .statusCode(204);

        given()
            .when().get(BASE + "/managedClusters/lro-cluster?api-version=2025-10-01")
            .then().statusCode(404);
    }

    @Test
    @DisplayName("DELETE of a cluster that does not exist returns 204")
    void deletingAMissingClusterReturnsNoContent() {
        given()
            .when().delete(BASE + "/managedClusters/never-created?api-version=2025-10-01")
            .then()
            .statusCode(204)
            .header("Azure-AsyncOperation", nullValue());
    }

    @Test
    @DisplayName("DELETE agentPool hands out LRO monitors, and a missing pool returns 204")
    void deletingAnAgentPoolReturnsPollableAsyncOperationHeaders() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "westus2",
                  "properties": {
                    "agentPoolProfiles": [
                      {"name": "sys", "count": 1, "vmSize": "Standard_D2s_v3", "osType": "Linux", "mode": "System"},
                      {"name": "user", "count": 1, "vmSize": "Standard_D2s_v3", "osType": "Linux", "mode": "User"}
                    ]
                  }
                }
                """)
            .put(BASE + "/managedClusters/pool-lro?api-version=2025-10-01")
            .then().statusCode(201);

        Response deleted = given()
            .when().delete(BASE + "/managedClusters/pool-lro/agentPools/user?api-version=2025-10-01");
        deleted.then()
            .statusCode(202)
            .header("Retry-After", "1")
            .header("Azure-AsyncOperation", allOf(
                containsString("/subscriptions/" + SUB
                        + "/providers/Microsoft.ContainerService/locations/westus2/operations/"),
                endsWith("?api-version=2025-10-01")))
            .header("Location", containsString("/locations/westus2/operationresults/"));

        given()
            .when().get(pathOf(deleted.header("Azure-AsyncOperation")))
            .then().statusCode(200).body("status", equalTo("Succeeded"));
        given()
            .when().get(BASE + "/managedClusters/pool-lro/agentPools/user?api-version=2025-10-01")
            .then().statusCode(404);

        given()
            .when().delete(BASE + "/managedClusters/pool-lro/agentPools/user?api-version=2025-10-01")
            .then().statusCode(204).header("Azure-AsyncOperation", nullValue());
    }

    private static String pathOf(String url) {
        URI uri = URI.create(url);
        return uri.getRawPath() + "?" + uri.getRawQuery();
    }

    // ── LIST by resource group ─────────────────────────────────────────────────

    @Test
    @DisplayName("LIST clusters by resource group returns value array")
    void listByResourceGroup() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(BASE + "/managedClusters/list-a?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(BASE + "/managedClusters/list-b?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .when().get(BASE + "/managedClusters?api-version=2024-04-01")
            .then().statusCode(200)
            .body("value", hasSize(greaterThanOrEqualTo(2)));
    }

    // ── LIST by subscription ───────────────────────────────────────────────────

    @Test
    @DisplayName("LIST clusters by subscription returns value array")
    void listBySubscription() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(BASE + "/managedClusters/sub-cluster?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .when().get("/subscriptions/" + SUB
                        + "/providers/Microsoft.ContainerService/managedClusters?api-version=2024-04-01")
            .then().statusCode(200)
            .body("value", hasSize(greaterThanOrEqualTo(1)));
    }

    // ── PATCH tags ────────────────────────────────────────────────────────────

    @Test
    @DisplayName("PATCH tags updates cluster tags")
    void patchTags() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(BASE + "/managedClusters/tag-cluster?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .body("{\"tags\":{\"env\":\"test\"}}")
            .when().patch(BASE + "/managedClusters/tag-cluster?api-version=2024-04-01")
            .then().statusCode(200)
            .body("tags.env", equalTo("test"));
    }

    // ── listClusterAdminCredential ─────────────────────────────────────────────

    @Test
    @DisplayName("listClusterAdminCredential returns base64 kubeconfig")
    void listAdminCredential() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(BASE + "/managedClusters/cred-cluster?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .when().post(BASE + "/managedClusters/cred-cluster/listClusterAdminCredential"
                         + "?api-version=2024-04-01")
            .then().statusCode(200)
            .body("kubeconfigs", hasSize(1))
            .body("kubeconfigs[0].name", equalTo("clusterAdmin"))
            .body("kubeconfigs[0].value", notNullValue());
    }

    @Test
    @DisplayName("listClusterUserCredential names its kubeconfig clusterUser, the name azurerm reads kube_config from")
    void listUserCredentialIsNamedClusterUser() {
        given()
            .contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{}}")
            .put(BASE + "/managedClusters/user-cred-cluster?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .when().post(BASE + "/managedClusters/user-cred-cluster/listClusterUserCredential"
                         + "?api-version=2024-04-01")
            .then().statusCode(200)
            .body("kubeconfigs", hasSize(1))
            .body("kubeconfigs[0].name", equalTo("clusterUser"))
            .body("kubeconfigs[0].value", notNullValue());
    }

    // ── Agent pool list ────────────────────────────────────────────────────────

    // ── Agent pool type and networkProfile round-trip (azurerm diffs on both) ──

    @Test
    @DisplayName("Agent pools report their type, VirtualMachineScaleSets by default, on the cluster and the pool")
    void agentPoolTypeRoundTrips() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "eastus",
                  "properties": {
                    "dnsPrefix": "typed",
                    "agentPoolProfiles": [
                      {"name": "system", "count": 1, "vmSize": "Standard_D2as_v4", "mode": "System"},
                      {"name": "user", "count": 1, "vmSize": "Standard_D2as_v4", "mode": "User",
                       "type": "VirtualMachines"}
                    ]
                  }
                }
                """)
            .when().put(BASE + "/managedClusters/typed?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.agentPoolProfiles[0].type", equalTo("VirtualMachineScaleSets"))
            .body("properties.agentPoolProfiles[1].type", equalTo("VirtualMachines"));

        given().when().get(BASE + "/managedClusters/typed?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.agentPoolProfiles.type", contains("VirtualMachineScaleSets", "VirtualMachines"));

        given().when().get(BASE + "/managedClusters/typed/agentPools/system?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.type", equalTo("VirtualMachineScaleSets"));

        // A pool added on its own keeps the type it was created with.
        given()
            .contentType("application/json")
            .body("""
                {"properties": {"count": 1, "vmSize": "Standard_D2as_v4", "mode": "User"}}
                """)
            .when().put(BASE + "/managedClusters/typed/agentPools/extra?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.type", equalTo("VirtualMachineScaleSets"));
    }

    @Test
    @DisplayName("networkProfile echoes the request with Azure's defaults filled in")
    void networkProfileRoundTripsWithDefaults() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "eastus",
                  "properties": {
                    "dnsPrefix": "overlay",
                    "agentPoolProfiles": [{"name": "system", "count": 1, "vmSize": "Standard_D2as_v4", "mode": "System"}],
                    "networkProfile": {"networkPlugin": "azure", "networkPluginMode": "overlay", "loadBalancerSku": "standard"}
                  }
                }
                """)
            .when().put(BASE + "/managedClusters/overlay?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.networkPlugin", equalTo("azure"))
            .body("properties.networkProfile.networkPluginMode", equalTo("overlay"))
            .body("properties.networkProfile.loadBalancerSku", equalTo("standard"));

        given().when().get(BASE + "/managedClusters/overlay?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.networkProfile.networkPlugin", equalTo("azure"))
            .body("properties.networkProfile.networkPluginMode", equalTo("overlay"))
            .body("properties.networkProfile.loadBalancerSku", equalTo("standard"))
            .body("properties.networkProfile.outboundType", equalTo("loadBalancer"))
            .body("properties.networkProfile.podCidr", equalTo("10.244.0.0/16"))
            .body("properties.networkProfile.serviceCidr", equalTo("10.0.0.0/16"))
            .body("properties.networkProfile.dnsServiceIP", equalTo("10.0.0.10"))
            .body("properties.networkProfile.ipFamilies", contains("IPv4"));

        // An update without networkProfile keeps the stored one.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "overlay",
                  "agentPoolProfiles": [{"name": "system", "count": 2, "vmSize": "Standard_D2as_v4", "mode": "System"}]}}
                """)
            .when().put(BASE + "/managedClusters/overlay?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.networkProfile.networkPluginMode", equalTo("overlay"));
    }

    @Test
    @DisplayName("A cluster created without networkProfile gets Azure CNI Overlay; plain Azure CNI gets no pod CIDR")
    void networkProfileDefaults() {
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "plain"}}
                """)
            .when().put(BASE + "/managedClusters/plain?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.networkPlugin", equalTo("azure"))
            .body("properties.networkProfile.networkPluginMode", equalTo("overlay"))
            .body("properties.networkProfile.networkDataplane", equalTo("azure"))
            .body("properties.networkProfile.networkPolicy", equalTo("none"))
            .body("properties.networkProfile.podCidr", equalTo("10.244.0.0/16"))
            .body("properties.networkProfile.outboundType", equalTo("loadBalancer"))
            .body("properties.networkProfile.loadBalancerSku", equalTo("standard"));

        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "cni",
                  "networkProfile": {"networkPlugin": "azure", "serviceCidr": "10.1.0.0/16", "dnsServiceIP": "10.1.0.10"}}}
                """)
            .when().put(BASE + "/managedClusters/cni?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.networkPlugin", equalTo("azure"))
            .body("properties.networkProfile", not(hasKey("networkPluginMode")))
            .body("properties.networkProfile.networkDataplane", equalTo("azure"))
            .body("properties.networkProfile.podCidr", nullValue())
            .body("properties.networkProfile.serviceCidr", equalTo("10.1.0.0/16"))
            .body("properties.networkProfile.serviceCidrs", contains("10.1.0.0/16"))
            .body("properties.networkProfile.dnsServiceIP", equalTo("10.1.0.10"));
    }

    @Test
    @DisplayName("networkProfile fills in the dataplane and network policy Azure returns for the plugin sent")
    void networkProfilePluginDefaults() {
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "kn",
                  "networkProfile": {"networkPlugin": "kubenet"}}}
                """)
            .when().put(BASE + "/managedClusters/kn?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.networkPlugin", equalTo("kubenet"))
            .body("properties.networkProfile", not(hasKey("networkPluginMode")))
            .body("properties.networkProfile", not(hasKey("networkDataplane")))
            .body("properties.networkProfile.networkPolicy", equalTo("none"))
            .body("properties.networkProfile.podCidr", equalTo("10.244.0.0/16"));

        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "cilium",
                  "networkProfile": {"networkPlugin": "azure", "networkPluginMode": "overlay",
                    "networkDataplane": "cilium"}}}
                """)
            .when().put(BASE + "/managedClusters/cilium?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.networkDataplane", equalTo("cilium"))
            .body("properties.networkProfile.networkPolicy", equalTo("cilium"));

        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "calico",
                  "networkProfile": {"networkPlugin": "azure", "networkPolicy": "calico"}}}
                """)
            .when().put(BASE + "/managedClusters/calico?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.networkPolicy", equalTo("calico"));
    }

    @Test
    @DisplayName("networkProfile keeps each CIDR and its list in step, and treats an empty list as unset")
    void networkProfileCidrPairs() {
        // azurerm sends empty lists for CIDRs it leaves unset.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "empty",
                  "networkProfile": {"networkPlugin": "kubenet", "podCidrs": [], "serviceCidrs": []}}}
                """)
            .when().put(BASE + "/managedClusters/empty?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.podCidr", equalTo("10.244.0.0/16"))
            .body("properties.networkProfile.podCidrs", contains("10.244.0.0/16"))
            .body("properties.networkProfile.serviceCidr", equalTo("10.0.0.0/16"))
            .body("properties.networkProfile.serviceCidrs", contains("10.0.0.0/16"))
            .body("properties.networkProfile.dnsServiceIP", equalTo("10.0.0.10"));

        // Lists alone give the single values, and a custom service range gets no default DNS address.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "lists",
                  "networkProfile": {"podCidrs": ["10.200.0.0/16"], "serviceCidrs": ["10.2.0.0/16"]}}}
                """)
            .when().put(BASE + "/managedClusters/lists?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.podCidr", equalTo("10.200.0.0/16"))
            .body("properties.networkProfile.podCidrs", contains("10.200.0.0/16"))
            .body("properties.networkProfile.serviceCidr", equalTo("10.2.0.0/16"))
            .body("properties.networkProfile.serviceCidrs", contains("10.2.0.0/16"))
            .body("properties.networkProfile", not(hasKey("dnsServiceIP")));

        // A single service range without a DNS address gets none either.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "svc",
                  "networkProfile": {"serviceCidr": "10.3.0.0/16"}}}
                """)
            .when().put(BASE + "/managedClusters/svc?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.serviceCidrs", contains("10.3.0.0/16"))
            .body("properties.networkProfile", not(hasKey("dnsServiceIP")));
    }

    @Test
    @DisplayName("A cluster PUT keeps the stored networkProfile and pool types it leaves out")
    void clusterUpdateKeepsCreateTimeSettings() {
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "keep",
                  "networkProfile": {"networkPlugin": "azure", "serviceCidr": "10.1.0.0/16", "dnsServiceIP": "10.1.0.10"},
                  "agentPoolProfiles": [
                    {"name": "system", "count": 1, "vmSize": "Standard_D2as_v4", "mode": "System",
                     "type": "VirtualMachines"}
                  ]}}
                """)
            .when().put(BASE + "/managedClusters/keep?api-version=2025-07-01")
            .then().statusCode(201);

        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "keep", "networkProfile": null,
                  "agentPoolProfiles": [
                    {"name": "system", "count": 2, "vmSize": "Standard_D2as_v4", "mode": "System"}
                  ]}}
                """)
            .when().put(BASE + "/managedClusters/keep?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.networkProfile.networkPlugin", equalTo("azure"))
            .body("properties.networkProfile.serviceCidr", equalTo("10.1.0.0/16"))
            .body("properties.agentPoolProfiles[0].count", equalTo(2))
            .body("properties.agentPoolProfiles[0].type", equalTo("VirtualMachines"));
    }

    @Test
    @DisplayName("A cluster PUT keeps the stored network settings its networkProfile leaves out")
    void partialNetworkProfileUpdateKeepsStoredSettings() {
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "partial",
                  "networkProfile": {"networkPlugin": "kubenet", "podCidr": "10.10.0.0/16"}}}
                """)
            .when().put(BASE + "/managedClusters/partial?api-version=2025-07-01")
            .then().statusCode(201);

        // No plugin and no pod range sent: the cluster stays kubenet on its own range.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "partial",
                  "networkProfile": {"networkPolicy": "calico", "podCidrs": []}}}
                """)
            .when().put(BASE + "/managedClusters/partial?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.networkProfile.networkPlugin", equalTo("kubenet"))
            .body("properties.networkProfile", not(hasKey("networkPluginMode")))
            .body("properties.networkProfile.networkPolicy", equalTo("calico"))
            .body("properties.networkProfile.podCidr", equalTo("10.10.0.0/16"))
            .body("properties.networkProfile.podCidrs", contains("10.10.0.0/16"));

        // A new pod range replaces the stored list with it.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "partial",
                  "networkProfile": {"podCidr": "10.20.0.0/16"}}}
                """)
            .when().put(BASE + "/managedClusters/partial?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.networkProfile.networkPlugin", equalTo("kubenet"))
            .body("properties.networkProfile.podCidrs", contains("10.20.0.0/16"));

        // A new plugin brings its own mode and dataplane rather than the stored plugin's.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "partial",
                  "networkProfile": {"networkPlugin": "azure", "networkPluginMode": "overlay"}}}
                """)
            .when().put(BASE + "/managedClusters/partial?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.networkProfile.networkPluginMode", equalTo("overlay"))
            .body("properties.networkProfile.networkDataplane", equalTo("azure"))
            .body("properties.networkProfile.podCidr", equalTo("10.20.0.0/16"));
    }

    @Test
    @DisplayName("A dual-stack cluster gets an IPv6 range beside each IPv4 default, stable per cluster")
    void dualStackDefaults() {
        String ula64 = "fd[0-9a-f]{2}(:[0-9a-f]{1,4}){3}::/64";
        String ula108 = "fd[0-9a-f]{2}(:[0-9a-f]{1,4}){3}::/108";
        String podV6 = given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "dual",
                  "networkProfile": {"ipFamilies": ["IPv4", "IPv6"]}}}
                """)
            .when().put(BASE + "/managedClusters/dual?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.ipFamilies", contains("IPv4", "IPv6"))
            .body("properties.networkProfile.podCidr", equalTo("10.244.0.0/16"))
            .body("properties.networkProfile.podCidrs[0]", equalTo("10.244.0.0/16"))
            .body("properties.networkProfile.podCidrs[1]", matchesPattern(ula64))
            .body("properties.networkProfile.serviceCidr", equalTo("10.0.0.0/16"))
            .body("properties.networkProfile.serviceCidrs[1]", matchesPattern(ula108))
            .body("properties.networkProfile.dnsServiceIP", equalTo("10.0.0.10"))
            .extract().path("properties.networkProfile.podCidrs[1]");

        given().when().get(BASE + "/managedClusters/dual?api-version=2025-07-01")
            .then().statusCode(200)
            .body("properties.networkProfile.podCidrs[1]", equalTo(podV6));

        // Another cluster gets ranges of its own, and IPv6 first puts the IPv6 range first.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "dual6",
                  "networkProfile": {"ipFamilies": ["IPv6", "IPv4"]}}}
                """)
            .when().put(BASE + "/managedClusters/dual6?api-version=2025-07-01")
            .then().statusCode(201)
            .body("properties.networkProfile.podCidr", matchesPattern(ula64))
            .body("properties.networkProfile.podCidr", not(equalTo(podV6)))
            .body("properties.networkProfile.podCidrs[1]", equalTo("10.244.0.0/16"))
            .body("properties.networkProfile", not(hasKey("dnsServiceIP")));
    }

    // ── SKU (azurerm's kubernetes cluster data source fails without one) ──────

    @Test
    @DisplayName("A cluster created without a SKU reports Base / Free on every read")
    void skuDefaultsToBaseFree() {
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "nosku"}}
                """)
            .when().put(BASE + "/managedClusters/nosku?api-version=2025-07-01")
            .then().statusCode(201)
            .body("sku.name", equalTo("Base"))
            .body("sku.tier", equalTo("Free"));

        given().when().get(BASE + "/managedClusters/nosku?api-version=2025-07-01")
            .then().statusCode(200)
            .body("sku.name", equalTo("Base"))
            .body("sku.tier", equalTo("Free"));

        given().when().get(BASE + "/managedClusters?api-version=2025-07-01")
            .then().statusCode(200)
            .body("value.find { it.name == 'nosku' }.sku.name", equalTo("Base"))
            .body("value.find { it.name == 'nosku' }.sku.tier", equalTo("Free"));
    }

    @Test
    @DisplayName("The SKU a PUT sends is returned, and an update keeps the name or tier it leaves out")
    void skuRoundTripsAndUpdatesKeepIt() {
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "sku": {"name": "Automatic", "tier": "Standard"},
                 "properties": {"dnsPrefix": "std"}}
                """)
            .when().put(BASE + "/managedClusters/std?api-version=2025-07-01")
            .then().statusCode(201)
            .body("sku.name", equalTo("Automatic"))
            .body("sku.tier", equalTo("Standard"));

        // An update without a SKU keeps the stored one, not the create-time default.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "properties": {"dnsPrefix": "std"}}
                """)
            .when().put(BASE + "/managedClusters/std?api-version=2025-07-01")
            .then().statusCode(200)
            .body("sku.name", equalTo("Automatic"))
            .body("sku.tier", equalTo("Standard"));

        // An update that only sends the tier keeps the stored name.
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "sku": {"tier": "Premium"}, "properties": {"dnsPrefix": "std"}}
                """)
            .when().put(BASE + "/managedClusters/std?api-version=2025-07-01")
            .then().statusCode(200)
            .body("sku.name", equalTo("Automatic"))
            .body("sku.tier", equalTo("Premium"));

        // A tags PATCH leaves the SKU alone.
        given()
            .contentType("application/json")
            .body("{\"tags\":{\"env\":\"test\"}}")
            .when().patch(BASE + "/managedClusters/std?api-version=2025-07-01")
            .then().statusCode(200)
            .body("sku.tier", equalTo("Premium"));

        given().when().get(BASE + "/managedClusters/std?api-version=2025-07-01")
            .then().statusCode(200)
            .body("sku.name", equalTo("Automatic"))
            .body("sku.tier", equalTo("Premium"));
    }

    @Test
    @DisplayName("PUT managedCluster rejects a malformed sku and keeps the stored one")
    void malformedSkuIsRejected() {
        given()
            .contentType("application/json")
            .body("""
                {"location": "eastus", "sku": {"name": "Base", "tier": "Standard"},
                 "properties": {"dnsPrefix": "bad"}}
                """)
            .when().put(BASE + "/managedClusters/bad-sku?api-version=2025-07-01")
            .then().statusCode(201);

        for (String sku : List.of("\"Standard\"", "[]", "{\"tier\": true}", "{\"tier\": 1}",
                "{\"tier\": \"  \"}", "{\"name\": {}}", "{\"name\": \"\"}")) {
            given()
                .contentType("application/json")
                .body("{\"location\": \"eastus\", \"sku\": " + sku + ", \"properties\": {\"dnsPrefix\": \"bad\"}}")
                .when().put(BASE + "/managedClusters/bad-sku?api-version=2025-07-01")
                .then().statusCode(400)
                .body("error.code", equalTo("InvalidRequest"))
                .body("error.message", containsString("'sku"));
        }

        // A null sku, or a null sku member, counts as left out.
        for (String sku : List.of("null", "{\"name\": null, \"tier\": null}")) {
            given()
                .contentType("application/json")
                .body("{\"location\": \"eastus\", \"sku\": " + sku + ", \"properties\": {\"dnsPrefix\": \"bad\"}}")
                .when().put(BASE + "/managedClusters/bad-sku?api-version=2025-07-01")
                .then().statusCode(200)
                .body("sku.name", equalTo("Base"))
                .body("sku.tier", equalTo("Standard"));
        }

        given().when().get(BASE + "/managedClusters/bad-sku?api-version=2025-07-01")
            .then().statusCode(200)
            .body("sku.name", equalTo("Base"))
            .body("sku.tier", equalTo("Standard"));
    }

    private static final String GUID = "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}";

    private static Response putCluster(String name, String body) {
        return given()
            .contentType("application/json")
            .body(body)
            .when().put(BASE + "/managedClusters/" + name + "?api-version=2025-10-01");
    }

    @Test
    @DisplayName("A system-assigned identity gets a principal and the tenant, returned on every read")
    void systemAssignedIdentityGetsPrincipalAndTenant() {
        String principal = putCluster("sys-id", """
                {"location": "eastus", "identity": {"type": "SystemAssigned"}, "properties": {"dnsPrefix": "sys"}}
                """)
            .then().statusCode(201)
            .body("identity.type", equalTo("SystemAssigned"))
            .body("identity.principalId", matchesPattern(GUID))
            .body("identity.tenantId", matchesPattern(GUID))
            .body("identity", not(hasKey("userAssignedIdentities")))
            .extract().path("identity.principalId");

        given().when().get(BASE + "/managedClusters/sys-id?api-version=2025-10-01")
            .then().statusCode(200)
            .body("identity.principalId", equalTo(principal));
        given().when().get(BASE + "/managedClusters?api-version=2025-10-01")
            .then().statusCode(200)
            .body("value.find { it.name == 'sys-id' }.identity.principalId", equalTo(principal));
    }

    @Test
    @DisplayName("The system-assigned principal survives updates, a tags PATCH and a PUT without identity")
    void identityPrincipalSurvivesUpdates() {
        String identity = "{\"location\": \"eastus\", \"identity\": {\"type\": \"SystemAssigned\"}, "
                + "\"properties\": {\"dnsPrefix\": \"keep\"}}";
        String principal = putCluster("keep-id", identity).then().statusCode(201)
            .extract().path("identity.principalId");

        putCluster("keep-id", identity).then().statusCode(200)
            .body("identity.principalId", equalTo(principal));

        given()
            .contentType("application/json")
            .body("{\"tags\":{\"env\":\"test\"}}")
            .when().patch(BASE + "/managedClusters/keep-id?api-version=2025-10-01")
            .then().statusCode(200)
            .body("identity.principalId", equalTo(principal));

        putCluster("keep-id", """
                {"location": "eastus", "properties": {"dnsPrefix": "keep"}}
                """)
            .then().statusCode(200)
            .body("identity.type", equalTo("SystemAssigned"))
            .body("identity.principalId", equalTo(principal));
    }

    @Test
    @DisplayName("A user-assigned identity entry carries the identity's principal and client ids")
    void userAssignedIdentityEntriesGetPrincipalAndClientIds() {
        String uai = "/subscriptions/" + SUB + "/resourceGroups/" + RG
                + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/aks-uai";
        Response created = given()
            .contentType("application/json")
            .body("{\"location\": \"eastus\"}")
            .when().put(uai + "?api-version=2023-01-31");
        created.then().statusCode(anyOf(is(200), is(201)));
        String principal = created.path("properties.principalId");
        String client = created.path("properties.clientId");

        putCluster("uai", "{\"location\": \"eastus\", \"identity\": {\"type\": \"UserAssigned\", "
                + "\"userAssignedIdentities\": {\"" + uai + "\": {}}}, \"properties\": {\"dnsPrefix\": \"uai\"}}")
            .then().statusCode(201)
            .body("identity.type", equalTo("UserAssigned"))
            .body("identity", not(hasKey("principalId")))
            .body("identity", not(hasKey("tenantId")))
            .body("identity.userAssignedIdentities.'" + uai + "'.principalId", equalTo(principal))
            .body("identity.userAssignedIdentities.'" + uai + "'.clientId", equalTo(client));
    }

    @Test
    @DisplayName("An identity of type None removes the cluster's identity")
    void identityNoneRemovesIt() {
        putCluster("none-id", """
                {"location": "eastus", "identity": {"type": "SystemAssigned"}, "properties": {"dnsPrefix": "none"}}
                """)
            .then().statusCode(201)
            .body("identity.type", equalTo("SystemAssigned"));

        putCluster("none-id", """
                {"location": "eastus", "identity": {"type": "None"}, "properties": {"dnsPrefix": "none"}}
                """)
            .then().statusCode(200)
            .body("$", not(hasKey("identity")));

        given().when().get(BASE + "/managedClusters/none-id?api-version=2025-10-01")
            .then().statusCode(200)
            .body("$", not(hasKey("identity")));
    }

    @Test
    @DisplayName("A malformed identity is refused and the stored identity is kept")
    void malformedIdentityTypeIsRejected() {
        String principal = putCluster("bad-id", """
                {"location": "eastus", "identity": {"type": "SystemAssigned"}, "properties": {"dnsPrefix": "bad"}}
                """)
            .then().statusCode(201)
            .extract().path("identity.principalId");

        for (String identity : List.of("\"SystemAssigned\"", "{\"type\": \"SystemAsigned\"}")) {
            putCluster("bad-id", "{\"location\": \"eastus\", \"identity\": " + identity
                    + ", \"properties\": {\"dnsPrefix\": \"bad\"}}")
                .then().statusCode(400)
                .body("error.code", equalTo("InvalidRequest"))
                .body("error.message", containsString("identity"));
        }

        given().when().get(BASE + "/managedClusters/bad-id?api-version=2025-10-01")
            .then().statusCode(200)
            .body("identity.principalId", equalTo(principal));
    }

    @Test
    @DisplayName("A cluster created without a support plan reports KubernetesOfficial on every read")
    void supportPlanDefaultsToKubernetesOfficial() {
        putCluster("plan-default", """
                {"location": "eastus", "properties": {"dnsPrefix": "plan"}}
                """)
            .then().statusCode(201)
            .body("properties.supportPlan", equalTo("KubernetesOfficial"));

        given().when().get(BASE + "/managedClusters/plan-default?api-version=2025-10-01")
            .then().statusCode(200)
            .body("properties.supportPlan", equalTo("KubernetesOfficial"));
    }

    @Test
    @DisplayName("The support plan a PUT sends is returned, and an update that leaves it out keeps it")
    void supportPlanRoundTripsAndUpdatesKeepIt() {
        putCluster("plan-lts", """
                {"location": "eastus", "properties": {"dnsPrefix": "lts", "supportPlan": "AKSLongTermSupport"}}
                """)
            .then().statusCode(201)
            .body("properties.supportPlan", equalTo("AKSLongTermSupport"));

        // Left out, or sent as null, keeps the stored plan rather than the create-time default.
        for (String props : List.of("{\"dnsPrefix\": \"lts\"}", "{\"dnsPrefix\": \"lts\", \"supportPlan\": null}")) {
            putCluster("plan-lts", "{\"location\": \"eastus\", \"properties\": " + props + "}")
                .then().statusCode(200)
                .body("properties.supportPlan", equalTo("AKSLongTermSupport"));
        }
    }

    @Test
    @DisplayName("A cluster created without an auto-upgrade profile reports the NodeImage node OS channel only")
    void nodeOsUpgradeChannelDefaultsToNodeImage() {
        putCluster("os-default", """
                {"location": "eastus", "properties": {"dnsPrefix": "os"}}
                """)
            .then().statusCode(201)
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("NodeImage"))
            .body("properties.autoUpgradeProfile", not(hasKey("upgradeChannel")));

        // A profile that names only the upgrade channel still gets the node OS default.
        putCluster("os-default", """
                {"location": "eastus", "properties": {"dnsPrefix": "os", "autoUpgradeProfile": {"upgradeChannel": "none"}}}
                """)
            .then().statusCode(200)
            .body("properties.autoUpgradeProfile.upgradeChannel", equalTo("none"))
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("NodeImage"));
    }

    @Test
    @DisplayName("The auto-upgrade profile a PUT sends is returned, and an update that leaves it out keeps it")
    void autoUpgradeProfileRoundTrips() {
        putCluster("os-sent", """
                {"location": "eastus", "properties": {"dnsPrefix": "sent",
                 "autoUpgradeProfile": {"upgradeChannel": "stable", "nodeOSUpgradeChannel": "SecurityPatch"}}}
                """)
            .then().statusCode(201)
            .body("properties.autoUpgradeProfile.upgradeChannel", equalTo("stable"))
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("SecurityPatch"));

        putCluster("os-sent", """
                {"location": "eastus", "properties": {"dnsPrefix": "sent"}}
                """)
            .then().statusCode(200)
            .body("properties.autoUpgradeProfile.upgradeChannel", equalTo("stable"))
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("SecurityPatch"));

        // A profile that names one member keeps the other.
        putCluster("os-sent", """
                {"location": "eastus", "properties": {"dnsPrefix": "sent",
                 "autoUpgradeProfile": {"nodeOSUpgradeChannel": "Unmanaged"}}}
                """)
            .then().statusCode(200)
            .body("properties.autoUpgradeProfile.upgradeChannel", equalTo("stable"))
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("Unmanaged"));
    }

    @Test
    @DisplayName("A malformed support plan or auto-upgrade profile is refused and the stored values are kept")
    void malformedSupportPlanOrUpgradeProfileIsRejected() {
        putCluster("bad-props", """
                {"location": "eastus", "properties": {"dnsPrefix": "bad", "supportPlan": "AKSLongTermSupport",
                 "autoUpgradeProfile": {"upgradeChannel": "stable", "nodeOSUpgradeChannel": "SecurityPatch"}}}
                """)
            .then().statusCode(201);

        for (String props : List.of("\"supportPlan\": 5", "\"supportPlan\": \" \"", "\"supportPlan\": {}",
                "\"autoUpgradeProfile\": \"stable\"", "\"autoUpgradeProfile\": []",
                "\"autoUpgradeProfile\": {\"nodeOSUpgradeChannel\": {}}",
                "\"autoUpgradeProfile\": {\"nodeOSUpgradeChannel\": 1}",
                "\"autoUpgradeProfile\": {\"upgradeChannel\": \"\"}")) {
            putCluster("bad-props", "{\"location\": \"eastus\", \"properties\": {\"dnsPrefix\": \"bad\", " + props + "}}")
                .then().statusCode(400)
                .body("error.code", equalTo("InvalidRequest"));
        }

        given().when().get(BASE + "/managedClusters/bad-props?api-version=2025-10-01")
            .then().statusCode(200)
            .body("properties.supportPlan", equalTo("AKSLongTermSupport"))
            .body("properties.autoUpgradeProfile.upgradeChannel", equalTo("stable"))
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("SecurityPatch"));
    }

    @Test
    @DisplayName("A managed cluster refuses the combined identity type, a malformed assignment map and two identities")
    void unsupportedIdentityIsRejected() {
        String principal = putCluster("one-id", """
                {"location": "eastus", "identity": {"type": "SystemAssigned"}, "properties": {"dnsPrefix": "one"}}
                """)
            .then().statusCode(201)
            .extract().path("identity.principalId");

        String uai = "/subscriptions/" + SUB + "/resourceGroups/" + RG
                + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/";
        for (String name : List.of("first", "second")) {
            given()
                .contentType("application/json")
                .body("{\"location\": \"eastus\"}")
                .when().put(uai + name + "?api-version=2023-01-31")
                .then().statusCode(anyOf(is(200), is(201)));
        }

        for (String identity : List.of(
                "{\"type\": \"SystemAssigned, UserAssigned\", \"userAssignedIdentities\": {\"" + uai + "first\": {}}}",
                "{\"type\": \"UserAssigned\", \"userAssignedIdentities\": [\"" + uai + "first\"]}",
                "{\"type\": \"UserAssigned\", \"userAssignedIdentities\": {\"" + uai + "first\": \"x\"}}",
                "{\"type\": \"UserAssigned\", \"userAssignedIdentities\": {\"" + uai + "first\": {}, \""
                        + uai + "second\": {}}}")) {
            putCluster("one-id", "{\"location\": \"eastus\", \"identity\": " + identity
                    + ", \"properties\": {\"dnsPrefix\": \"one\"}}")
                .then().statusCode(400)
                .body("error.code", equalTo("InvalidRequest"));
        }

        given().when().get(BASE + "/managedClusters/one-id?api-version=2025-10-01")
            .then().statusCode(200)
            .body("identity.type", equalTo("SystemAssigned"))
            .body("identity.principalId", equalTo(principal));
    }

    @Test
    @DisplayName("The legacy node-image cluster channel sets the node OS channel to NodeImage and keeps it there")
    void legacyNodeImageChannelFixesTheNodeOsChannel() {
        putCluster("legacy", """
                {"location": "eastus", "properties": {"dnsPrefix": "legacy",
                 "autoUpgradeProfile": {"nodeOSUpgradeChannel": "SecurityPatch"}}}
                """)
            .then().statusCode(201)
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("SecurityPatch"));

        // Selecting node-image moves the stored SecurityPatch channel to NodeImage.
        putCluster("legacy", """
                {"location": "eastus", "properties": {"dnsPrefix": "legacy",
                 "autoUpgradeProfile": {"upgradeChannel": "node-image"}}}
                """)
            .then().statusCode(200)
            .body("properties.autoUpgradeProfile.upgradeChannel", equalTo("node-image"))
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("NodeImage"));

        // While node-image stays selected the node OS channel cannot move.
        putCluster("legacy", """
                {"location": "eastus", "properties": {"dnsPrefix": "legacy",
                 "autoUpgradeProfile": {"nodeOSUpgradeChannel": "Unmanaged"}}}
                """)
            .then().statusCode(400)
            .body("error.code", equalTo("InvalidRequest"));

        // Leaving node-image frees it again.
        putCluster("legacy", """
                {"location": "eastus", "properties": {"dnsPrefix": "legacy",
                 "autoUpgradeProfile": {"upgradeChannel": "stable", "nodeOSUpgradeChannel": "Unmanaged"}}}
                """)
            .then().statusCode(200)
            .body("properties.autoUpgradeProfile.upgradeChannel", equalTo("stable"))
            .body("properties.autoUpgradeProfile.nodeOSUpgradeChannel", equalTo("Unmanaged"));
    }

    @Test
    @DisplayName("An AKS Automatic cluster keeps disableLocalAccounts, aadProfile and nodeProvisioningProfile")
    void localAccountsAadAndNodeProvisioningRoundTrips() {
        putCluster("automatic", """
                {"location": "eastus", "sku": {"name": "Automatic", "tier": "Standard"},
                 "properties": {"dnsPrefix": "automatic", "nodeProvisioningProfile": {"mode": "Auto"},
                  "disableLocalAccounts": true, "aadProfile": {"managed": true, "enableAzureRBAC": true}}}
                """)
            .then().statusCode(201)
            .body("properties.disableLocalAccounts", equalTo(true))
            .body("properties.aadProfile.managed", equalTo(true))
            .body("properties.aadProfile.enableAzureRBAC", equalTo(true))
            .body("properties.aadProfile.tenantID", matchesPattern(GUID))
            .body("properties.nodeProvisioningProfile.mode", equalTo("Auto"))
            .body("properties.nodeProvisioningProfile.defaultNodePools", equalTo("Auto"));

        // Left out, or sent as null, keeps the stored values.
        for (String props : List.of("{\"dnsPrefix\": \"automatic\"}", "{\"dnsPrefix\": \"automatic\", "
                + "\"disableLocalAccounts\": null, \"aadProfile\": null, \"nodeProvisioningProfile\": null}")) {
            putCluster("automatic", "{\"location\": \"eastus\", \"properties\": " + props + "}")
                .then().statusCode(200)
                .body("properties.disableLocalAccounts", equalTo(true))
                .body("properties.aadProfile.enableAzureRBAC", equalTo(true))
                .body("properties.nodeProvisioningProfile.mode", equalTo("Auto"));
        }

        given().when().get(BASE + "/managedClusters/automatic?api-version=2025-10-01")
            .then().statusCode(200)
            .body("properties.disableLocalAccounts", equalTo(true))
            .body("properties.aadProfile.managed", equalTo(true))
            .body("properties.nodeProvisioningProfile.mode", equalTo("Auto"));
    }

    @Test
    @DisplayName("A cluster created without a node provisioning profile reports Manual, and no aadProfile")
    void nodeProvisioningDefaultsToManual() {
        putCluster("manual", """
                {"location": "eastus", "properties": {"dnsPrefix": "manual"}}
                """)
            .then().statusCode(201)
            .body("properties.nodeProvisioningProfile.mode", equalTo("Manual"))
            .body("properties.nodeProvisioningProfile.defaultNodePools", equalTo("Auto"))
            .body("properties", not(hasKey("disableLocalAccounts")))
            .body("properties", not(hasKey("aadProfile")));

        // A profile that names one member keeps the other.
        putCluster("manual", """
                {"location": "eastus", "properties": {"dnsPrefix": "manual",
                 "nodeProvisioningProfile": {"defaultNodePools": "None"}}}
                """)
            .then().statusCode(200)
            .body("properties.nodeProvisioningProfile.mode", equalTo("Manual"))
            .body("properties.nodeProvisioningProfile.defaultNodePools", equalTo("None"));
    }

    @Test
    @DisplayName("The aadProfile keeps the tenant and admin groups it is sent, and never returns the legacy secret")
    void aadProfileKeepsSentTenantAndGroups() {
        String tenant = "00000000-0000-0000-0000-000000000003";
        putCluster("aad", "{\"location\": \"eastus\", \"properties\": {\"dnsPrefix\": \"aad\", \"aadProfile\": "
                + "{\"managed\": true, \"tenantID\": \"" + tenant + "\", \"serverAppSecret\": \"s3cret\", "
                + "\"adminGroupObjectIDs\": [\"00000000-0000-0000-0000-000000000001\"]}}}")
            .then().statusCode(201)
            .body("properties.aadProfile.tenantID", equalTo(tenant))
            .body("properties.aadProfile.adminGroupObjectIDs", contains("00000000-0000-0000-0000-000000000001"))
            .body("properties.aadProfile", not(hasKey("serverAppSecret")));

        putCluster("aad", """
                {"location": "eastus", "properties": {"dnsPrefix": "aad", "aadProfile": {"enableAzureRBAC": true}}}
                """)
            .then().statusCode(200)
            .body("properties.aadProfile.managed", equalTo(true))
            .body("properties.aadProfile.enableAzureRBAC", equalTo(true))
            .body("properties.aadProfile.tenantID", equalTo(tenant));
    }

    @Test
    @DisplayName("A null member of aadProfile or nodeProvisioningProfile removes that member and keeps the others")
    void nullProfileMemberRemovesIt() {
        putCluster("null-members", """
                {"location": "eastus", "properties": {"dnsPrefix": "null-members",
                 "aadProfile": {"managed": true, "enableAzureRBAC": true,
                  "adminGroupObjectIDs": ["00000000-0000-0000-0000-000000000001"]},
                 "nodeProvisioningProfile": {"mode": "Auto", "defaultNodePools": "None"}}}
                """)
            .then().statusCode(201);

        // A removed node provisioning member falls back to Azure's default.
        putCluster("null-members", """
                {"location": "eastus", "properties": {"dnsPrefix": "null-members",
                 "aadProfile": {"enableAzureRBAC": null, "adminGroupObjectIDs": null},
                 "nodeProvisioningProfile": {"mode": null, "defaultNodePools": null}}}
                """)
            .then().statusCode(200);

        given().when().get(BASE + "/managedClusters/null-members?api-version=2025-10-01")
            .then().statusCode(200)
            .body("properties.aadProfile.managed", equalTo(true))
            .body("properties.aadProfile.tenantID", matchesPattern(GUID))
            .body("properties.aadProfile", not(hasKey("enableAzureRBAC")))
            .body("properties.aadProfile", not(hasKey("adminGroupObjectIDs")))
            .body("properties.nodeProvisioningProfile.mode", equalTo("Manual"))
            .body("properties.nodeProvisioningProfile.defaultNodePools", equalTo("Auto"));
    }

    @Test
    @DisplayName("A malformed local accounts flag or profile is refused and the stored values are kept")
    void malformedLocalAccountsAadOrNodeProvisioningIsRejected() {
        putCluster("bad-aad", """
                {"location": "eastus", "properties": {"dnsPrefix": "bad", "disableLocalAccounts": true,
                 "aadProfile": {"managed": true}, "nodeProvisioningProfile": {"mode": "Auto"}}}
                """)
            .then().statusCode(201);

        for (String props : List.of("\"disableLocalAccounts\": \"true\"", "\"disableLocalAccounts\": 1",
                "\"aadProfile\": true", "\"aadProfile\": {\"managed\": \"yes\"}",
                "\"aadProfile\": {\"enableAzureRBAC\": 1}", "\"aadProfile\": {\"tenantID\": \"\"}",
                "\"aadProfile\": {\"adminGroupObjectIDs\": \"group\"}",
                "\"aadProfile\": {\"adminGroupObjectIDs\": [1]}",
                "\"nodeProvisioningProfile\": \"Auto\"", "\"nodeProvisioningProfile\": {\"mode\": 1}",
                "\"nodeProvisioningProfile\": {\"defaultNodePools\": \" \"}")) {
            putCluster("bad-aad", "{\"location\": \"eastus\", \"properties\": {\"dnsPrefix\": \"bad\", " + props + "}}")
                .then().statusCode(400)
                .body("error.code", equalTo("InvalidRequest"));
        }

        given().when().get(BASE + "/managedClusters/bad-aad?api-version=2025-10-01")
            .then().statusCode(200)
            .body("properties.disableLocalAccounts", equalTo(true))
            .body("properties.aadProfile.managed", equalTo(true))
            .body("properties.nodeProvisioningProfile.mode", equalTo("Auto"));
    }

    @Test
    @DisplayName("LIST agentPools returns value array")
    void listAgentPools() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "eastus",
                  "properties": {
                    "agentPoolProfiles": [
                      {"name": "pool1", "count": 1, "vmSize": "Standard_DS2_v2",
                       "osType": "Linux", "mode": "System"}
                    ]
                  }
                }
                """)
            .put(BASE + "/managedClusters/pool-cluster?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .when().get(BASE + "/managedClusters/pool-cluster/agentPools?api-version=2024-04-01")
            .then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].name", equalTo("pool1"));
    }

    // ── Agent pool GET ────────────────────────────────────────────────────────

    @Test
    @DisplayName("GET agentPool returns pool details")
    void getAgentPool() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "eastus",
                  "properties": {
                    "agentPoolProfiles": [
                      {"name": "sys", "count": 3, "vmSize": "Standard_D4s_v3",
                       "osType": "Linux", "mode": "System"}
                    ]
                  }
                }
                """)
            .put(BASE + "/managedClusters/ap-get-cluster?api-version=2024-04-01")
            .then().statusCode(201);

        given()
            .when().get(BASE + "/managedClusters/ap-get-cluster/agentPools/sys?api-version=2024-04-01")
            .then().statusCode(200)
            .body("name", equalTo("sys"))
            .body("properties.count", equalTo(3))
            .body("properties.vmSize", equalTo("Standard_D4s_v3"));
    }

    @Test
    @DisplayName("Clusters appear in the resource-group and subscription /resources indexes")
    void clusterAppearsInResourceIndexes() {
        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "eastus",
                  "properties": {
                    "kubernetesVersion": "1.29",
                    "dnsPrefix": "idx-aks-dns",
                    "agentPoolProfiles": [
                      {"name": "nodepool1", "count": 1, "vmSize": "Standard_DS2_v2",
                       "osType": "Linux", "mode": "System"}
                    ]
                  }
                }
                """)
            .when().put(BASE + "/managedClusters/aks-idx?api-version=2024-04-01")
            .then().statusCode(201);

        given().when().get("/subscriptions/" + SUB + "/resourceGroups/" + RG
                        + "/resources?api-version=2021-04-01")
            .then().statusCode(200)
            .body("value.find { it.name == 'aks-idx' }.type",
                    equalTo("Microsoft.ContainerService/managedClusters"));

        given().when().get("/subscriptions/" + SUB + "/resources?api-version=2021-04-01")
                .then().statusCode(200)
                .body("value.find { it.name == 'aks-idx' }.type", equalTo("Microsoft.ContainerService/managedClusters"));
    }

    @Test
    @DisplayName("Type and resourceGroups segments match in any case")
    void typeAndResourceGroupSegmentsMatchInAnyCase() {
        String lowered = "/subscriptions/" + SUB + "/resourcegroups/" + RG + "/providers/Microsoft.ContainerService";
        String body = "{\"location\":\"eastus\",\"properties\":{\"kubernetesVersion\":\"1.30\"}}";
        given().contentType("application/json").body(body)
            .when().put(lowered + "/managedclusters/aks-lower?api-version=2024-04-01")
            .then().statusCode(201)
            .body("name", equalTo("aks-lower"))
            .body("type", equalTo("Microsoft.ContainerService/managedClusters"));
        given().contentType("application/json").body(body)
            .when().put("/subscriptions/" + SUB + "/resourceGroups/other-rg/providers/Microsoft.ContainerService"
                    + "/managedClusters/aks-other?api-version=2024-04-01")
            .then().statusCode(201);

        given().when().get(BASE + "/managedClusters/aks-lower?api-version=2024-04-01")
            .then().statusCode(200)
            .body("name", equalTo("aks-lower"));
        given().when().get(lowered + "/managedclusters?api-version=2024-04-01")
            .then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].name", equalTo("aks-lower"));
    }
}
