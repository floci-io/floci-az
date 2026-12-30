package io.floci.az.services.aks;

import io.floci.az.services.aks.AksModels.ManagedCluster;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.when;

/**
 * The readiness poller in real (k3s) mode, with the container manager mocked out. {@code isReady} blocks until the
 * test releases it, which holds the poller between reading a {@code Creating} cluster and writing it back, so a
 * request can land inside that window every time.
 */
@QuarkusTest
@DisplayName("AksHandler: readiness poller against writes made during its pass (real mode)")
@SuppressWarnings("unused")
class AksReadinessPollerTest {

    private static final String CLUSTER =
            "/subscriptions/test-sub-aks-poller/resourceGroups/test-rg-aks-poller"
            + "/providers/Microsoft.ContainerService/managedClusters/poller-cluster";
    private static final String API = "?api-version=2025-10-01";
    private static final String KUBECONFIG = "a3ViZWNvbmZpZw==";

    @InjectMock
    AksClusterManager clusterManager;

    /** Released by the test to let the blocked {@code isReady} call return. */
    private final CountDownLatch release = new CountDownLatch(1);
    /** Counted down when the poller is blocked inside {@code isReady}. */
    private final CountDownLatch blocked = new CountDownLatch(1);
    /** The instance the poller is blocked on; set once the test arms the stub. */
    private final AtomicReference<String> blockedInstance = new AtomicReference<>();
    private volatile boolean armed;
    /** Counted down by the first {@code isReady} call after the release that is not for the blocked instance. */
    private final CountDownLatch laterPass = new CountDownLatch(1);

    @BeforeEach
    void setUp() {
        given().post("/_floci/state/reset").then().statusCode(200);
        when(clusterManager.isReady(any())).thenAnswer(inv -> {
            ManagedCluster cluster = inv.getArgument(0);
            if (!armed) {
                return false;
            }
            if (blockedInstance.compareAndSet(null, cluster.getInstanceId())) {
                blocked.countDown();
                // No assertion here: this runs on the poller's thread, where an AssertionError would cancel the
                // fixed-rate task for every later test. A timeout leaves the cluster Creating, which the test sees.
                return release.await(30, TimeUnit.SECONDS);
            }
            if (blockedInstance.get().equals(cluster.getInstanceId())) {
                return true;
            }
            laterPass.countDown();
            return false;
        });
        when(clusterManager.finalizeCluster(any())).thenAnswer(inv -> {
            inv.<ManagedCluster>getArgument(0).setKubeconfig(KUBECONFIG);
            return true;
        });
    }

    @AfterEach
    void unblock() {
        release.countDown();
    }

    private void putCluster(String body, int status) {
        given().contentType("application/json").body(body)
            .put(CLUSTER + API)
            .then().statusCode(status);
    }

    /** Creates the cluster and returns once the poller is blocked on it, holding a snapshot without tags. */
    private void createAndBlockPoller() throws InterruptedException {
        putCluster("{\"location\":\"eastus\",\"properties\":{\"dnsPrefix\":\"poller\"}}", 201);
        armed = true;
        assertTrue(blocked.await(15, TimeUnit.SECONDS), "the poller never checked the cluster");
    }

    private String state() {
        return given().get(CLUSTER + API).then().statusCode(200).extract().path("properties.provisioningState");
    }

    private void awaitState(String state) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
        while (!state.equals(state())) {
            assertTrue(System.nanoTime() < deadline, "the cluster never reached " + state);
            Thread.sleep(100);
        }
    }

    private void assertReadyWithTags() throws InterruptedException {
        awaitState("Succeeded");
        given().get(CLUSTER + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("test"));
        given().contentType("application/json")
            .post(CLUSTER + "/listClusterAdminCredential" + API)
            .then().statusCode(200)
            .body("kubeconfigs[0].value", equalTo(KUBECONFIG));
    }

    @Test
    @DisplayName("an update PUT made while the poller checks the cluster is kept once the cluster is ready")
    void updatePutDuringPassIsKept() throws Exception {
        createAndBlockPoller();

        putCluster("{\"location\":\"eastus\",\"tags\":{\"env\":\"test\"},\"properties\":{\"dnsPrefix\":\"poller\"}}",
                200);
        release.countDown();

        assertReadyWithTags();
    }

    @Test
    @DisplayName("a tags PATCH made while the poller checks the cluster is kept once the cluster is ready")
    void tagsPatchDuringPassIsKept() throws Exception {
        createAndBlockPoller();

        given().contentType("application/json").body("{\"tags\":{\"env\":\"test\"}}")
            .patch(CLUSTER + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("test"));
        release.countDown();

        assertReadyWithTags();
    }

    @Test
    @DisplayName("a cluster whose kubeconfig could not be read stays Creating until a later pass reads it")
    void clusterWithoutKubeconfigIsNotReady() throws Exception {
        AtomicReference<String> stateAtRetry = new AtomicReference<>();
        doReturn(false).doAnswer(inv -> {
            stateAtRetry.set(inv.<ManagedCluster>getArgument(0).getProvisioningState());
            inv.<ManagedCluster>getArgument(0).setKubeconfig(KUBECONFIG);
            return true;
        }).when(clusterManager).finalizeCluster(any());
        createAndBlockPoller();
        release.countDown();

        awaitState("Succeeded");

        assertEquals("Creating", stateAtRetry.get());
    }

    @Test
    @DisplayName("a cluster deleted and created again while the poller checks it is not marked ready by that pass")
    void recreatedClusterIsNotMarkedReadyByOldPass() throws Exception {
        createAndBlockPoller();

        given().delete(CLUSTER + API).then().statusCode(202);
        putCluster("{\"location\":\"eastus\",\"properties\":{\"dnsPrefix\":\"poller\"}}", 201);
        release.countDown();
        // The blocked pass is over once the poller checks the new instance, or once it has marked that instance
        // ready, which is the bug: then the poller never checks it.
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (laterPass.getCount() > 0 && "Creating".equals(state()) && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }

        assertEquals("Creating", state());
        assertEquals(0, laterPass.getCount(), "the poller never checked the new cluster after the blocked pass");
        given().contentType("application/json")
            .post(CLUSTER + "/listClusterAdminCredential" + API)
            .then().statusCode(409);
    }
}
