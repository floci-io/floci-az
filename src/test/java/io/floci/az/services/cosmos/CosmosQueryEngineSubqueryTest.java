package io.floci.az.services.cosmos;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Most queries are the examples of the subquery page of the Cosmos DB documentation, or what EF Core sends. */
class CosmosQueryEngineSubqueryTest {

    private final CosmosQueryEngine engine = new CosmosQueryEngine();

    private final List<Map<String, Object>> products = List.of(
            Map.of("id", "1", "name", "Remdriel Shoes", "max", 2, "active", true,
                    "colors", List.of("cobalt", "jam", "violet"),
                    "sizes", List.of(Map.of("key", "s", "order", 1), Map.of("key", "l", "order", 3))),
            Map.of("id", "2", "name", "Menti Sandals", "max", 9, "active", false,
                    "colors", List.of("jam"),
                    "sizes", List.of(Map.of("key", "m", "order", 2))),
            Map.of("id", "3", "name", "Tresko Pack"));

    @Test
    void scalarSubqueryIsProjected() {
        assertEquals(List.of(Map.of("id", "1", "n", 3L, "t", 2L), Map.of("id", "2", "n", 1L, "t", 0L),
                        Map.of("id", "3", "n", 0L, "t", 0L)),
                query("""
                        SELECT p.id,
                          (SELECT VALUE COUNT(1) FROM c IN p.colors) AS n,
                          (SELECT VALUE COUNT(1) FROM c IN p.colors WHERE c LIKE "%t") AS t
                        FROM products p"""));
        assertEquals(List.of("ID-1", "ID-2", "ID-3"), query("SELECT VALUE (SELECT VALUE CONCAT('ID-', p.id)) FROM p"));
    }

    @Test
    void scalarSubqueryIsCompared() {
        assertEquals(List.of("1"), query("SELECT VALUE p.id FROM p WHERE (SELECT VALUE COUNT(1) FROM c IN p.colors) >= 3"));
        assertEquals(List.of("1"), query("SELECT VALUE p.id FROM p WHERE p.max<(SELECT VALUE MAX(s[\"order\"]) FROM s IN p.sizes)"));
        assertEquals(List.of("2"), query("""
                SELECT VALUE c.id
                FROM root c
                WHERE ((SELECT VALUE COUNT(1)
                    FROM a IN (SELECT VALUE [1, 5])
                    WHERE (a < c["max"])) = 2)"""));
    }

    @Test
    void scalarSubqueryIsAnOperandOfEveryPredicate() {
        String first = "(SELECT VALUE c FROM c IN p.colors WHERE c = 'cobalt')";
        for (String filter : List.of("'x' != " + first + " AND CONTAINS(" + first + ", 'bal')",
                "p.id IN ('7', (SELECT VALUE '1'))",
                "p.max BETWEEN (SELECT VALUE 1) AND (SELECT VALUE COUNT(1) FROM c IN p.colors)",
                "p.name LIKE (SELECT VALUE '%Shoes')", "STARTSWITH(p.name, (SELECT VALUE 'Rem'))",
                "CONTAINS(p.name, (SELECT VALUE 'shoes'), true)", "ENDSWITH(p.name, (SELECT VALUE 'Shoes'))",
                "STRINGEQUALS(p.id, (SELECT VALUE '1'))", "REGEXMATCH(p.name, (SELECT VALUE '^Rem'))",
                "ARRAY_CONTAINS(p.colors, " + first + ")")) {
            assertEquals(List.of("1"), query("SELECT VALUE p.id FROM p WHERE IS_DEFINED(p.colors) AND (" + filter + ")"),
                    filter);
        }
        assertEquals(List.of(), query("SELECT VALUE p.id FROM p WHERE CONTAINS(p.name, (SELECT VALUE 1))"));
    }

    @Test
    void subqueryWithoutAResultLeavesNoProperty() {
        assertEquals(List.of(Map.of("id", "1", "name", "Remdriel Shoes"), Map.of("id", "2"), Map.of("id", "3")),
                query("SELECT p.id, (SELECT p.name WHERE CONTAINS(p.name, \"Shoes\")).name FROM products p"));
        assertEquals(List.of(Map.of("a", 1L)), query("SELECT (SELECT VALUE 1) AS a, (SELECT VALUE p.none) AS b, "
                + "(SELECT p.name)[\"none\"] FROM p WHERE p.id = '1'"));
        assertEquals(List.of(Map.of("list", List.of(1L))), query(
                "SELECT VALUE {a: (SELECT VALUE p.none), list: [(SELECT VALUE p.none), (SELECT VALUE 1)]} "
                        + "FROM p WHERE p.id = '1'"));
        assertEquals(List.of(), query("SELECT VALUE (SELECT VALUE p.none) FROM p"));
    }

    @Test
    void unnamedSubqueriesAreNumbered() {
        assertEquals(List.of(Map.of("id", "1", "$1", 3L, "$2", true)), query(
                "SELECT p.id, (SELECT VALUE COUNT(1) FROM c IN p.colors), EXISTS(SELECT 1) FROM p WHERE p.id = '1'"));
    }

    @Test
    void existsTakesAnySubquery() {
        assertEquals(List.of("1"), query("""
                SELECT VALUE c["id"]
                FROM root c
                WHERE EXISTS (
                    SELECT 1
                    FROM s IN c["sizes"]
                    WHERE (s["order"] > c["max"]))"""));
        assertEquals(List.of("1", "2"), query("SELECT VALUE p.id FROM p WHERE "
                + "EXISTS(SELECT VALUE s.key FROM p JOIN s IN p.sizes JOIN c IN p.colors WHERE c = 'jam')"));
        assertEquals(List.of(false, false, false), query("SELECT VALUE EXISTS (SELECT VALUE undefined) FROM p"));
        assertEquals(List.of(true, true, true), query("SELECT VALUE EXISTS (SELECT undefined) FROM p"));
        assertEquals(List.of(Map.of("id", "3", "sized", false)), query(
                "SELECT p.id, EXISTS(SELECT VALUE s FROM s IN p.sizes) AS sized FROM p WHERE p.id = '3'"));
    }

    @Test
    void existsStopsAtTheFirstResult() {
        String afterTheFirst = "EXISTS(SELECT VALUE c FROM c IN p.colors "
                + "WHERE c = 'cobalt' OR (SELECT VALUE x FROM x IN p.colors) = c)";
        assertEquals(List.of("1"), query("SELECT VALUE p.id FROM p WHERE p.id = '1' AND " + afterTheFirst));
        assertRefused("SELECT VALUE p.id FROM p WHERE p.id = '1' AND " + afterTheFirst.replace("cobalt", "none"),
                "The cardinality of a scalar subquery", products);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "NOT EXISTS(SELECT VALUE s FROM s IN p.sizes)",
            "NOT(EXISTS(SELECT VALUE s FROM s IN p.sizes))",
            "not (NOT(NOT(EXISTS(SELECT VALUE s FROM s IN p.sizes))))",
            "EXISTS(SELECT VALUE s FROM s IN p.sizes) = false",
            "p.id = '3' AND(SELECT VALUE COUNT(1) FROM s IN p.sizes)=0"})
    void existsIsNegatedAndCombined(String filter) {
        assertEquals(List.of("3"), query("SELECT VALUE p.id FROM p WHERE " + filter));
    }

    @Test
    void booleanValuesAreFilters() {
        assertEquals(List.of("1"), query("SELECT VALUE p.id FROM p WHERE p.active"));
        assertEquals(List.of("2"), query("SELECT VALUE p.id FROM p WHERE IS_DEFINED(p.active) AND NOT(p.active)"));
        assertEquals(List.of("1", "2"), query("""
                SELECT VALUE root["id"]
                FROM root
                JOIN (SELECT VALUE EXISTS(SELECT VALUE s FROM root JOIN s IN root["sizes"])) AS v0
                WHERE v0"""));
    }

    @Test
    void arrayHoldsEveryResult() {
        assertEquals(List.of(Map.of("sizes", List.of("s", "l"), "large", List.of("l")),
                        Map.of("sizes", List.of("m"), "large", List.of()),
                        Map.of("sizes", List.of(), "large", List.of())),
                query("""
                        SELECT ARRAY (SELECT VALUE s.key FROM s IN p.sizes) AS sizes,
                          ARRAY(SELECT VALUE s.key FROM s IN p.sizes WHERE s["order"] >= 3) AS large
                        FROM products p"""));
        assertEquals(List.of("s", "l", "m"), query("""
                SELECT VALUE z.s.key
                FROM products p
                JOIN z IN (SELECT VALUE ARRAY(SELECT s FROM s IN p.sizes))"""));
        assertEquals(List.of("1"), query("""
                SELECT VALUE c["id"]
                FROM root c
                WHERE (ARRAY_LENGTH(ARRAY_SLICE(ARRAY(
                    SELECT VALUE i
                    FROM i IN c["colors"]
                    WHERE (i != "jam")), 1)) = 1)"""));
    }

    @Test
    void nestedSubqueriesReadEveryOuterName() {
        assertEquals(List.of(Map.of("id", "1", "v", List.of(List.of("s", 0L), List.of("l", 1L)))), query("""
                SELECT p.id, ARRAY(
                  SELECT VALUE [s.key, (SELECT VALUE COUNT(1) FROM o IN p.sizes WHERE o["order"] < s["order"])]
                  FROM s IN p.sizes WHERE EXISTS(SELECT VALUE c FROM c IN p.colors WHERE p.max < 5)) AS v
                FROM p WHERE p.id = '1'"""));
    }

    @Test
    void aggregatesReadSubqueries() {
        assertEquals(List.of(4L), query("SELECT VALUE SUM((SELECT VALUE COUNT(1) FROM c IN p.colors)) FROM p"));
        assertEquals(List.of(1L), query(
                "SELECT VALUE COUNT(1) FROM p WHERE (SELECT VALUE COUNT(1) FROM c IN p.colors) > 1"));
    }

    @Test
    void subqueryTextInsideAStringIsNotASubquery() {
        assertEquals(List.of("(SELECT VALUE 1)"), query("SELECT VALUE '(SELECT VALUE 1)' FROM p WHERE p.id = '1'"));
        assertEquals(List.of("1"), query("SELECT VALUE p.id FROM p WHERE p.name != 'EXISTS(SELECT 1' "
                + "AND EXISTS(SELECT VALUE c FROM c IN p.colors WHERE c != 'a) (SELECT' AND c = 'cobalt')"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "SELECT VALUE (SELECT VALUE c FROM c IN p.colors) FROM p | The cardinality of a scalar subquery",
            "SELECT VALUE ARRAY(SELECT VALUE c FROM c IN p.colors)[0] FROM p | not supported by floci-az: ARRAY(SELECT VALUE c FROM c IN p.colors)[0]",
            "SELECT VALUE p.id FROM p WHERE EXISTS(SELECT VALUE ARRAY(SELECT 1)[0]) | not supported by floci-az: ARRAY(SELECT 1)[0]",
            "SELECT VALUE p.id FROM p WHERE p.id IN (SELECT VALUE c FROM c IN p.colors) | not supported by floci-az"})
    void valuesThatCannotBeServedAreRefused(String sql, String message) {
        assertRefused(sql, message, products);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "SELECT VALUE (SELECT VALUE x.id) FROM p | Identifier 'x' could not be resolved.",
            "SELECT VALUE x.id FROM p WHERE EXISTS(SELECT 1) | Identifier 'x' could not be resolved.",
            "SELECT VALUE p.id FROM p WHERE EXISTS(SELECT VALUE c FROM c IN x.colors) | Identifier 'x' could not be resolved.",
            "SELECT VALUE p.id FROM p WHERE EXISTS(SELECT VALUE c FROM c IN p.colors) AND c = 1 | Identifier 'c' could not be resolved.",
            "SELECT VALUE ARRAY(SELECT TOP 1 VALUE c FROM c IN p.colors) FROM p | SC2203",
            "SELECT VALUE ARRAY(SELECT VALUE c FROM c IN p.colors ORDER BY c) FROM p | SC2202",
            "SELECT VALUE ARRAY(SELECT VALUE c FROM c IN p.colors OFFSET 0 LIMIT 1) FROM p | SC2204",
            "SELECT VALUE p.id FROM p WHERE EXISTS(SELECT VALUE 1 | SC1001",
            "SELECT p.id FROM p ORDER BY (SELECT VALUE p.id) | not supported by floci-az: (SELECT VALUE p.id)",
            "SELECT COUNT(1) AS n FROM p GROUP BY (SELECT VALUE p.id) | not supported by floci-az: (SELECT VALUE p.id)",
            "SELECT p.id, EXISTS(SELECT 1) AS e FROM p GROUP BY p.id | not supported by floci-az: EXISTS(SELECT 1) AS e",
            "SELECT COUNT(1) AS n, (SELECT VALUE 1) AS e FROM p | not supported by floci-az: SELECT COUNT(1) AS n, (SELECT"})
    void queriesThatCannotBeServedAreRefusedWithoutRows(String sql, String message) {
        assertRefused(sql, message, List.of());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "SELECT VALUE c.__floci_subquery_0_ FROM c | own",
            "SELECT VALUE c.__floci_subquery_0_ FROM c WHERE (SELECT VALUE 1) = 1 | own",
            "SELECT VALUE c[\"__floci_subquery_0_\"] FROM c WHERE EXISTS(SELECT VALUE 1) | own",
            "SELECT VALUE __floci_subquery_0_.id FROM c AS __floci_subquery_0_ WHERE (SELECT VALUE 1) = 1 | 1",
            "SELECT VALUE (SELECT VALUE __floci_subquery_0_.id) FROM c AS __floci_subquery_0_ | 1",
            "SELECT VALUE (SELECT VALUE (SELECT VALUE c.__floci_subquery_0_)) FROM c | own",
            "SELECT VALUE c.___floci_subquery_0_ FROM c WHERE c.__floci_subquery_0_ = (SELECT VALUE 'own') | longer"})
    void noNameOfTheClientIsTakenForASubquery(String sql, String value) {
        assertEquals(List.of(value), engine.execute(sql, List.of(), oddlyNamed()).items());
    }

    @Test
    void anAliasOrAGroupMayHaveTheNameOfASubquery() {
        assertEquals(List.of(Map.of("__floci_subquery_0_", 1L, "n", 2L)), engine.execute(
                "SELECT (SELECT VALUE 1) AS __floci_subquery_0_, (SELECT VALUE 2) AS n FROM c",
                List.of(), oddlyNamed()).items());
        assertEquals(List.of(Map.of("__floci_subquery_0_", "own", "n", 1L)), engine.execute(
                "SELECT c.__floci_subquery_0_, COUNT(1) AS n FROM c WHERE EXISTS(SELECT VALUE 1) "
                        + "GROUP BY c.__floci_subquery_0_",
                List.of(), oddlyNamed()).items());
        assertEquals(List.of(Map.of("__floci_subquery_0_", "own", "n", 1L)), engine.execute(
                "SELECT c.__floci_subquery_0_, COUNT(1) AS n FROM c GROUP BY c.__floci_subquery_0_",
                List.of(), oddlyNamed()).items());
    }

    private static List<Map<String, Object>> oddlyNamed() {
        return List.of(Map.of("id", "1", "__floci_subquery_0_", "own", "___floci_subquery_0_", "longer"));
    }

    private void assertRefused(String sql, String message, List<Map<String, Object>> documents) {
        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class,
                () -> engine.execute(sql, List.of(), documents));

        assertTrue(refusal.getMessage().contains(message), refusal.getMessage());
    }

    private List<Object> query(String sql) {
        return engine.execute(sql, List.of(), products).items();
    }
}
