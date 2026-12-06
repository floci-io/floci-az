package io.floci.az.services.cosmos;

import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Aggregates in an object projection (no VALUE, no GROUP BY) return one
 * object keyed by alias, like Cosmos DB.
 */
class CosmosQueryEngineAggregateTest {

    private final CosmosQueryEngine engine = new CosmosQueryEngine();

    private List<Map<String, Object>> docs() {
        Map<String, Object> noTotal = new HashMap<>();
        noTotal.put("id", "4");
        noTotal.put("total", null);
        return List.of(
                Map.of("id", "1", "total", 10.5),
                Map.of("id", "2", "total", 20),
                Map.of("id", "3", "total", 5),
                noTotal,
                Map.of("id", "5"));
    }

    private List<Object> query(String sql) {
        return engine.execute(sql, List.of(), docs()).items();
    }

    @Test
    void aliasedCountReturnsObject() {
        assertEquals(List.of(Map.of("n", 5L)), query("SELECT COUNT(1) AS n FROM c"));
    }

    @Test
    void aliasedAggregatesReturnOneObject() {
        List<Object> items = query("SELECT COUNT(1) AS n, MAX(c.total) AS m, SUM(c.total) AS s FROM c");
        assertEquals(1, items.size());
        Map<?, ?> row = (Map<?, ?>) items.get(0);
        assertEquals(List.of("n", "m", "s"), List.copyOf(row.keySet()));
        assertEquals(5L, row.get("n"));
        assertEquals(20.0, ((Number) row.get("m")).doubleValue());
        assertEquals(35.5, ((Number) row.get("s")).doubleValue());
    }

    @Test
    void unaliasedAggregateUsesPositionalName() {
        assertEquals(List.of(Map.of("$1", 5L)), query("SELECT COUNT(1) FROM c"));
    }

    @Test
    void aggregateWithWhereCountsMatchesOnly() {
        assertEquals(List.of(Map.of("n", 2L)), query("SELECT COUNT(1) AS n FROM c WHERE c.total > 6"));
    }

    @Test
    void pagedQueryReturnsOneObject() {
        CosmosQueryEngine.QueryPage page = engine.executePage(
                engine.prepare("SELECT COUNT(1) AS n FROM c", List.of()), docs(), null, 100);
        assertEquals(List.of(Map.of("n", 5L)), page.result().items());
    }

    @Test
    void valueAggregatesStayScalar() {
        assertEquals(List.of(5L), query("SELECT VALUE COUNT(1) FROM c"));
        assertEquals(1, query("SELECT VALUE MAX(c.total) FROM c").size());
        assertInstanceOf(Number.class, query("SELECT VALUE MAX(c.total) FROM c").get(0));
    }
}
