package io.floci.az.services.iothub.routing;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The Cosmos DB endpoint checks; the rest of {@link RoutingRules} is covered through the hub's PUT. */
class RoutingRulesTest {

    private static Optional<String> problem(String type, Map<String, Object> changes) {
        Map<String, Object> endpoint = new HashMap<>(Map.of("name", "store",
                "endpointUri", "https://acct.documents.azure.com:443/", "databaseName", "db",
                "containerName", "items", "collectionName", "items", "primaryKey", "a2V5"));
        endpoint.putAll(changes);
        endpoint.values().removeIf(value -> value == null);
        return RoutingRules.problem(Map.of("endpoints", Map.of(type, List.of(endpoint))), false);
    }

    private static Optional<String> problem(Map<String, Object> changes) {
        return problem("cosmosDBSqlContainers", changes);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:4577/acct-cosmos/", "https://floci-az:4577/acct-cosmos"})
    void aCosmosEndpointMayNameFlociAzsOwnDataPlaneUrl(String uri) {
        assertEquals(Optional.empty(), problem(Map.of("endpointUri", uri)));
        assertEquals(Optional.empty(), problem("cosmosDBSqlCollections", Map.of("endpointUri", uri)));
    }

    @Test
    void anyOtherPlainHttpUrlIsStillRefused() {
        assertTrue(problem(Map.of("endpointUri", "http://acct.documents.azure.com/")).orElseThrow()
                .contains("https://"));
    }

    @Test
    void flociAzsFormIsOnlyForCosmos() {
        Map<String, Object> storage = Map.of("name", "blobs", "containerName", "c", "authenticationType",
                "identityBased", "endpointUri", "http://localhost:4577/acct-cosmos/");
        assertTrue(RoutingRules.problem(Map.of("endpoints", Map.of("storageContainers", List.of(storage))), false)
                .isPresent());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{deviceid}", "{iothub}-{deviceid}-{YYYY}-{MM}-{DD}", "p-{MM}"})
    void aTemplateWithEachPlaceholderAtMostOnceIsAccepted(String template) {
        assertEquals(Optional.empty(), problem(Map.of("partitionKeyName", "pk", "partitionKeyTemplate", template)));
    }

    @Test
    void aTemplateNeedsAPlaceholder() {
        assertTrue(problem(Map.of("partitionKeyName", "pk", "partitionKeyTemplate", "static")).orElseThrow()
                .contains("at least one"));
        assertTrue(problem(Map.of("partitionKeyName", "pk", "partitionKeyTemplate", "{DeviceId}")).isPresent(),
                "placeholders are matched as the spec writes them");
    }

    @Test
    void aPlaceholderMayAppearOnce() {
        assertTrue(problem(Map.of("partitionKeyName", "pk", "partitionKeyTemplate", "{deviceid}-{deviceid}"))
                .orElseThrow().contains("twice"));
    }

    @Test
    void aPartitionKeyNameNeedsATemplate() {
        assertTrue(problem(Map.of("partitionKeyName", "pk")).orElseThrow().contains("partitionKeyTemplate"));
        assertTrue(problem("cosmosDBSqlCollections", Map.of("partitionKeyName", "pk")).isPresent());
    }
}
