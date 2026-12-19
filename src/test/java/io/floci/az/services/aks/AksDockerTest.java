package io.floci.az.services.aks;

import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.core.json.CoreJackson;
import jakarta.inject.Inject;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyFactory;
import java.security.Signature;
import java.security.spec.RSAPublicKeySpec;
import java.nio.file.Paths;
import java.util.Base64;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * AKS handler tests with {@code mocked=false} — starts a real k3s container.
 *
 * <p>Skipped automatically when Docker is unavailable.
 * k3s can take up to 120 s to reach /livez; the readiness poll re-reads the cluster every second
 * within a 150 s overall timeout.
 *
 * <p>Tests are ordered and share state (cluster created in test 1, verified in 2-5, deleted in 6).
 * {@code @BeforeAll} only does a filesystem check so it is safe to run before Quarkus is ready;
 * the HTTP reset is done inside the first {@code @Test} method.
 */
@QuarkusTest
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("AksHandler — real k3s mode (Docker required)")
class AksDockerTest {

    @Inject AksHandler handler;
    @Inject ContainerLifecycleManager containers;

    private static final String SUB  = "test-sub-aks-docker";
    private static final String RG   = "test-rg-docker";
    private static final String NAME = "k3s-test-cluster";
    private static final String BASE =
            "/subscriptions/" + SUB + "/resourceGroups/" + RG
            + "/providers/Microsoft.ContainerService";
    private static final String CLUSTER_PATH = BASE + "/managedClusters/" + NAME;

    /** Pure filesystem check — safe to run before Quarkus is fully ready. */
    @BeforeAll
    void checkDockerAvailable() {
        boolean dockerAvailable = Files.exists(Paths.get("/var/run/docker.sock"))
                || System.getenv("DOCKER_HOST") != null;
        assumeTrue(dockerAvailable, "Docker socket not available — skipping real k3s tests");
    }

    @AfterAll
    void cleanup() {
        try {
            given().delete(CLUSTER_PATH + "?api-version=2024-04-01");
        } catch (Exception ignored) {}
    }

    // ── Create cluster ────────────────────────────────────────────────────────

    @Test
    @Order(1)
    @DisplayName("PUT cluster returns 201 with provisioningState=Creating")
    void createClusterReturns201Creating() {
        // Reset state before first test (safe here — Quarkus is ready by test time)
        given().post("/_floci/state/reset").then().statusCode(200);

        given()
            .contentType("application/json")
            .body("""
                {
                  "location": "eastus",
                  "properties": {
                    "oidcIssuerProfile": {"enabled": true},
                    "kubernetesVersion": "1.29",
                    "dnsPrefix": "k3s-test-dns",
                    "agentPoolProfiles": [
                      {"name": "nodepool1", "count": 1, "vmSize": "Standard_DS2_v2",
                       "osType": "Linux", "mode": "System"}
                    ]
                  }
                }
                """)
            .when().put(CLUSTER_PATH + "?api-version=2024-04-01")
            .then().statusCode(201)
            .body("name", equalTo(NAME))
            .body("properties.provisioningState", oneOf("Creating", "Succeeded", "Failed"));
    }

    // ── Poll until Succeeded ──────────────────────────────────────────────────

    @Test
    @Order(2)
    @DisplayName("cluster reaches provisioningState=Succeeded within 150 s")
    void clusterReachesSucceeded() throws InterruptedException {
        long deadline = System.currentTimeMillis() + 150_000;
        String state = "Creating";

        while (!"Succeeded".equals(state) && !"Failed".equals(state)
                && System.currentTimeMillis() < deadline) {
            Thread.sleep(1_000);
            Response r = given()
                    .when().get(CLUSTER_PATH + "?api-version=2024-04-01");
            if (r.statusCode() == 200) {
                state = r.path("properties.provisioningState");
            }
        }

        assumeTrue(!"Failed".equals(state),
                "k3s container failed to start — Docker may lack privileged-container support");
        assertEquals("Succeeded", state,
                "Cluster did not reach Succeeded within 150 s; last state=" + state);
    }

    // ── Verify ARM shape ──────────────────────────────────────────────────────

    @Test
    @Order(3)
    @DisplayName("GET cluster returns correct ARM shape after Succeeded")
    void getClusterArmShape() {
        given()
            .when().get(CLUSTER_PATH + "?api-version=2024-04-01")
            .then().statusCode(200)
            .body("name", equalTo(NAME))
            .body("type", equalTo("Microsoft.ContainerService/managedClusters"))
            .body("location", equalTo("eastus"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.kubernetesVersion", equalTo("1.29"))
            .body("id", containsString("/managedClusters/" + NAME));
    }

    // ── Kubeconfig contains real server URL ───────────────────────────────────

    @Test
    @Order(4)
    @DisplayName("listClusterAdminCredential returns kubeconfig with real k3s server URL")
    void adminCredentialHasRealServerUrl() {
        String encoded = given()
                .contentType("application/json")
                .when().post(CLUSTER_PATH + "/listClusterAdminCredential?api-version=2024-04-01")
                .then().statusCode(200)
                .body("kubeconfigs[0].name", equalTo("clusterAdmin"))
                .extract().path("kubeconfigs[0].value");

        assertNotNull(encoded, "kubeconfig value must not be null");
        String kubeconfig = new String(Base64.getDecoder().decode(encoded));
        assertTrue(kubeconfig.contains("server: https://"),
                "kubeconfig must contain a server URL; got:\n" + kubeconfig);
        assertTrue(kubeconfig.contains("certificate-authority-data:")
                        || kubeconfig.contains("insecure-skip-tls-verify"),
                "kubeconfig must contain CA data or skip-tls flag");
    }

    @Test
    @Order(5)
    void projectedTokenVerifiesWithThePublishedKey() throws Exception {
        String issuer = given().get(CLUSTER_PATH + "?api-version=2024-04-01").then().statusCode(200)
                .extract().path("properties.oidcIssuerProfile.issuerURL");
        var cluster = handler.getCluster(ArmResourceId.parse(CLUSTER_PATH).orElseThrow()).orElseThrow();
        // The k3s image is a multicall binary: argv0 "kubectl" runs kubectl, while "k3s kubectl" makes
        // that kubectl see "kubectl" as its own subcommand. The symlink path does not set KUBECONFIG,
        // so point it at the kubeconfig k3s writes. livez is ready before the default service account
        // exists, so create it when the controller has not yet.
        var kubeconfig = "/etc/rancher/k3s/k3s.yaml";
        var created = containers.execInContainer(cluster.getContainerId(),
                "kubectl", "--kubeconfig", kubeconfig, "create", "serviceaccount", "default");
        assertTrue(created.exitCode() == 0 || created.output().contains("already exists"), created.output());
        var result = containers.execInContainer(cluster.getContainerId(),
                "kubectl", "--kubeconfig", kubeconfig,
                "create", "token", "default", "--audience", "api://AzureADTokenExchange");
        assertEquals(0, result.exitCode(), result.output());
        String[] jwt = result.output().strip().split("\\.");
        assertEquals(3, jwt.length);
        var decoder = Base64.getUrlDecoder();
        var json = CoreJackson.isoDateMapper();
        assertEquals(issuer, json.readTree(decoder.decode(jwt[1])).path("iss").asString());
        URI uri = URI.create(issuer);
        var jwks = given().header("Host", uri.getAuthority()).get(uri.getPath() + "openid/v1/jwks")
                .then().statusCode(200).extract().jsonPath();
        assertEquals(json.readTree(decoder.decode(jwt[0])).path("kid").asString(), jwks.getString("keys[0].kid"));
        var spec = new RSAPublicKeySpec(new BigInteger(1, decoder.decode(jwks.getString("keys[0].n"))),
                new BigInteger(1, decoder.decode(jwks.getString("keys[0].e"))));
        Signature signature = Signature.getInstance("SHA256withRSA");
        signature.initVerify(KeyFactory.getInstance("RSA").generatePublic(spec));
        signature.update((jwt[0] + "." + jwt[1]).getBytes(StandardCharsets.US_ASCII));
        assertTrue(signature.verify(decoder.decode(jwt[2])));
    }

    // ── Delete cluster ────────────────────────────────────────────────────────

    @Test
    @Order(6)
    @DisplayName("DELETE cluster returns 202 and subsequent GET returns 404")
    void deleteCluster() {
        given()
            .when().delete(CLUSTER_PATH + "?api-version=2024-04-01")
            .then().statusCode(202);

        given()
            .when().get(CLUSTER_PATH + "?api-version=2024-04-01")
            .then().statusCode(404);
    }
}
