package io.floci.az.services.cosmos;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * MIN / MAX compare strings as well as numbers, and an aggregate over no values is undefined.
 */
class CosmosQueryEngineMinMaxTest {

    private final CosmosQueryEngine engine = new CosmosQueryEngine();

    private final List<Map<String, Object>> docs = List.of(
            Map.of("id", "1", "customer", "bob", "created", "2026-01-15T09:00:00Z", "total", 20),
            Map.of("id", "2", "customer", "alice", "created", "2026-02-01T10:00:00Z", "total", 10.5),
            Map.of("id", "3", "customer", "bob", "created", "2026-01-20T12:00:00Z", "total", 5));

    private List<Object> query(String sql) {
        return engine.execute(sql, List.of(), docs).items();
    }

    @Test
    void maxAndMinOfStrings() {
        assertEquals(List.of("2026-02-01T10:00:00Z"), query("SELECT VALUE MAX(c.created) FROM c"));
        assertEquals(List.of("alice"), query("SELECT VALUE MIN(c.customer) FROM c"));
    }

    @Test
    void maxOfNumbersUnchanged() {
        assertEquals(List.of(20L), query("SELECT VALUE MAX(c.total) FROM c"));
        assertEquals(List.of(5L), query("SELECT VALUE MIN(c.total) FROM c"));
    }

    @Test
    void maxOfNoValuesIsEmpty() {
        assertEquals(List.of(), query("SELECT VALUE MAX(c.total) FROM c WHERE c.customer = 'zzz'"));
    }

    @Test
    void groupByMaxOfStrings() {
        List<Object> rows = query("SELECT c.customer, MAX(c.created) AS last FROM c GROUP BY c.customer");
        assertEquals(List.of(
                Map.of("customer", "bob", "last", "2026-01-20T12:00:00Z"),
                Map.of("customer", "alice", "last", "2026-02-01T10:00:00Z")), rows);
    }
}
