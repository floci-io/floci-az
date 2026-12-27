package io.floci.az.services.eventhub;

import io.floci.az.testing.NoDockerProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * Requests that overlap a write which is changing the broker: what they may not store meanwhile, and that a read
 * neither waits for it nor goes over the namespace's event hubs.
 */
@QuarkusTest
@TestProfile(NoDockerProfile.class)
@DisplayName("Microsoft.EventHub: requests during a change to the broker")
class EventHubArmConcurrencyTest {

    private static final String NAME = "ehns-overlap";
    private static final String NAMESPACE = "/subscriptions/17900000-0000-4000-8000-000000000003/resourceGroups/rg"
            + "/providers/Microsoft.EventHub/namespaces/" + NAME;
    private static final String HUB = NAMESPACE + "/eventhubs/hub";
    private static final String RULE = HUB + "/authorizationRules/sender";
    private static final String RULE_BODY = "{\"properties\": {\"rights\": [\"Send\"]}}";
    private static final String LEGACY = "/devstoreaccount1-eventhub/namespaces/" + NAME;
    /** How long a request that has to wait is watched to see that it does. */
    private static final long WAITING_MS = 500;
    /** How long a request that does not have to wait may take, on a slow machine. */
    private static final long DONE_MS = 10_000;

    @InjectSpy
    EventHubNamespaceManager brokers;

    private final ExecutorService clients = Executors.newFixedThreadPool(2);
    private final CountDownLatch deleting = new CountDownLatch(1);
    private final CountDownLatch finish = new CountDownLatch(1);

    @BeforeEach
    void createHub() {
        given().post("/_floci/state/reset").then().statusCode(200);
        assertEquals(201, put(NAMESPACE, "{\"location\": \"eastus\"}"));
        assertEquals(200, put(HUB, "{}"));
    }

    @AfterEach
    void stopClients() {
        finish.countDown();
        clients.shutdownNow();
    }

    private static String versioned(String path) {
        return path + "?api-version=2024-01-01";
    }

    private static int put(String path, String body) {
        return given().contentType("application/json").body(body).put(versioned(path)).statusCode();
    }

    private static int get(String path) {
        return given().get(versioned(path)).statusCode();
    }

    /** Sends the hub's DELETE and returns once it is changing the broker, where it stays until {@link #finish}. */
    private Future<Integer> startDelete() throws InterruptedException {
        doAnswer(invocation -> {
            deleting.countDown();
            assertTrue(finish.await(DONE_MS * 2, TimeUnit.MILLISECONDS));
            return invocation.callRealMethod();
        }).when(brokers).applyHub(eq(NAME), eq("hub"), isNull());
        Future<Integer> deleted = clients.submit(() -> given().delete(versioned(HUB)).statusCode());
        assertTrue(deleting.await(DONE_MS, TimeUnit.MILLISECONDS), "the delete never reached the broker");
        return deleted;
    }

    @Test
    @DisplayName("a rule sent while its hub is deleted is refused, and does not come back with the next hub of the name")
    void aRuleIsNotStoredUnderAHubBeingDeleted() throws Exception {
        Future<Integer> deleted = startDelete();
        Future<Integer> rule = clients.submit(() -> put(RULE, RULE_BODY));
        assertThrows(TimeoutException.class, () -> rule.get(WAITING_MS, TimeUnit.MILLISECONDS),
                "the rule was stored while its hub was being deleted");
        finish.countDown();

        assertEquals(200, deleted.get(DONE_MS, TimeUnit.MILLISECONDS));
        assertEquals(404, rule.get(DONE_MS, TimeUnit.MILLISECONDS));
        assertEquals(200, put(HUB, "{}"));
        assertEquals(404, get(RULE));
    }

    @Test
    @DisplayName("a read is answered while a write changes the broker")
    void aReadDoesNotWaitForAWrite() throws Exception {
        assertEquals(200, put(RULE, RULE_BODY));
        Future<Integer> deleted = startDelete();

        Future<Integer> read = clients.submit(() -> get(RULE));

        assertEquals(200, read.get(DONE_MS, TimeUnit.MILLISECONDS));
        finish.countDown();
        assertEquals(200, deleted.get(DONE_MS, TimeUnit.MILLISECONDS));
    }

    @Test
    @DisplayName("the stored hubs are given to a broker once, and again to one started in its place")
    void aBrokerIsGivenTheStoredHubsOnce() {
        clearInvocations(brokers);
        assertEquals(200, get(HUB));
        verify(brokers, never()).applyHub(any(), any(), any());

        given().delete(LEGACY).then().statusCode(204);
        given().put(LEGACY).then().statusCode(201);
        assertEquals(200, get(HUB));
        verify(brokers).applyHub(eq(NAME), eq("hub"), any());
    }
}
