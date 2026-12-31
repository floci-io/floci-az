package io.floci.az.services.cosmos;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Most queries are the examples of the FROM, self-join and subquery pages of the Cosmos DB documentation. */
class CosmosQueryEngineJoinTest {

    private final CosmosQueryEngine engine = new CosmosQueryEngine();

    private final List<Map<String, Object>> products = List.of(
            product("1", "Raiot Jacket", List.of("indigo-shark", "jordy-blue-shark"),
                    size("s", "Small", 1), size("l", "Large", 3), size("xl", "Extra Large", 4)),
            product("2", "Gremon Fins", List.of("science-blue", "turbo"), size("m", "Medium", 2)),
            product("3", "Tresko Pack", List.of()));

    @Test
    void joinGivesOneRowForEachArrayElement() {
        assertEquals(List.of(
                        Map.of("name", "Raiot Jacket", "key", "s"),
                        Map.of("name", "Raiot Jacket", "key", "l"),
                        Map.of("name", "Raiot Jacket", "key", "xl"),
                        Map.of("name", "Gremon Fins", "key", "m")),
                query("SELECT p.name, s.key FROM products p JOIN s in p.sizes"));
    }

    @Test
    void filterReadsTheJoinedValue() {
        assertEquals(List.of(Map.of("name", "Raiot Jacket", "size", "l"), Map.of("name", "Raiot Jacket", "size", "xl")),
                query("SELECT p.name, s.key AS size FROM products p JOIN s in p.sizes "
                        + "WHERE s.description LIKE \"%Large\""));
        assertEquals(List.of("Raiot Jacket", "Gremon Fins"),
                query("SELECT VALUE p.name FROM products p JOIN c in p.colors WHERE c LIKE \"%blue%\""));
    }

    /** The FROM grammar takes a path without IN after JOIN, whose value is then one row, an array included. */
    @Test
    void joinWithoutInGivesTheWholeValue() {
        assertEquals(List.of("1", "2"), query("SELECT VALUE p.id FROM products p JOIN p.sizes"));
        assertEquals(List.of(List.of("science-blue", "turbo")),
                query("SELECT VALUE colors FROM products p JOIN p.colors WHERE p.id = '2'"));
    }

    @Test
    void severalJoinsGiveTheCrossProduct() {
        assertEquals(List.of(3L * 2 + 2), query("SELECT VALUE COUNT(1) FROM p JOIN s IN p.sizes JOIN c IN p.colors"));
    }

    @Test
    void joinCanStartFromAnEarlierJoin() {
        List<Map<String, Object>> families = List.of(Map.of("id", "a", "children", List.of(
                Map.of("name", "Jo", "pets", List.of(Map.of("name", "Fluffy"), Map.of("name", "Rex"))),
                Map.of("name", "Al", "pets", List.of()),
                Map.of("name", "Bo"))));

        assertEquals(List.of(Map.of("child", "Jo", "pet", "Fluffy")), query("""
                SELECT child0["name"] AS child, pet0["name"] AS pet
                FROM root
                JOIN child0 IN root["children"]
                JOIN pet0 IN child0["pets"]
                WHERE (pet0["name"] = "Fluffy")""", families));
    }

    @Test
    void fromIteratesAnArray() {
        assertEquals(List.of("s", "l", "xl", "m"), query("SELECT VALUE s.key FROM s IN products.sizes"));
        assertEquals(List.of(size("xl", "Extra Large", 4)),
                query("SELECT * FROM s IN products.sizes WHERE s[\"order\"] = 4"));
    }

    @Test
    void fromReadsASubrootOfEachItem() {
        assertEquals(List.of(List.of("indigo-shark", "jordy-blue-shark"), List.of("science-blue", "turbo"), List.of()),
                query("SELECT VALUE c FROM products.colors c"));
        assertEquals(List.of("s", "m"), query("SELECT VALUE f.key FROM products.sizes[0] AS f"));
        assertEquals(List.of("s", "m"), query("SELECT VALUE key FROM products[\"sizes\"][0].key"));
    }

    @Test
    void valuesThatAreNotArraysGiveNoRows() {
        assertEquals(List.of(), query("SELECT VALUE n FROM p JOIN n IN p.name"));
        assertEquals(List.of(), query("SELECT VALUE n FROM p JOIN n IN p.missing"));
    }

    @Test
    void nullElementsAreRowsAndMissingPropertiesAreNot() {
        Map<String, Object> item = Map.of("id", "a", "tags",
                Arrays.asList(null, Map.of("key", "k"), Map.of("other", 1)));

        assertEquals(Arrays.asList(null, Map.of("key", "k"), Map.of("other", 1)),
                query("SELECT VALUE t FROM c JOIN t IN c.tags", List.of(item)));
        assertEquals(List.of("k"), query("SELECT VALUE t.key FROM c JOIN t IN c.tags", List.of(item)));
        assertEquals(List.of(1L), query("SELECT VALUE LENGTH(t.key) FROM c JOIN t IN c.tags", List.of(item)));
        assertEquals(List.of("K"), query("SELECT VALUE UPPER(CONCAT(t.key, '')) FROM c JOIN t IN c.tags", List.of(item)));
    }

    @Test
    void subqueriesFilterBeforeTheJoin() {
        assertEquals(List.of(2L), query("""
                SELECT VALUE COUNT(1)
                FROM products p
                JOIN (SELECT VALUE s FROM s IN p.sizes WHERE s["order"] >= 3)
                JOIN (SELECT VALUE c FROM c in p.colors WHERE c LIKE "%blue%")"""));
    }

    @Test
    void aggregateSubqueriesCanBeFilteredAndProjected() {
        assertEquals(List.of(Map.of("name", "Raiot Jacket", "colorCount", 2L, "largeSizesCount", 2L)), query("""
                SELECT p.name, colorCount, largeSizesCount
                FROM products p
                JOIN (SELECT VALUE COUNT(1) FROM c IN p.colors) AS colorCount
                JOIN (SELECT VALUE COUNT(1) FROM s in p.sizes WHERE s.description LIKE "%Large") AS largeSizesCount
                WHERE colorCount >= 2 AND largeSizesCount > 0"""));
    }

    @Test
    void arrayFromASubqueryActsAsReferenceData() {
        assertEquals(List.of(Map.of("size", "Small", "length", 64.5), Map.of("size", "Medium", "length", 66L)),
                query("""
                        SELECT s.description AS size, m.length
                        FROM products p
                        JOIN s IN p.sizes
                        JOIN m IN (
                          SELECT VALUE [
                            {size: 's', length: 64.5},
                            {size: 'm', length: 66}
                          ]
                        )
                        WHERE s.key = m.size"""));
    }

    @Test
    void subqueryCanBeTheFirstSource() {
        assertEquals(List.of("l", "xl"), query("""
                SELECT VALUE s0["key"]
                FROM (SELECT VALUE root FROM root WHERE root["id"] = "1") AS r0
                JOIN s0 IN r0["sizes"]
                WHERE (s0["order"] > 1)"""));
        assertEquals(List.of(8L, 2L), query("""
                SELECT VALUE v0
                FROM (SELECT VALUE root["sizes"] FROM root) AS r0
                JOIN (SELECT VALUE SUM(s["order"]) FROM r0 JOIN s IN r0) AS v0"""));
    }

    @Test
    void distinctGroupByAndAggregatesUseTheRows() {
        assertEquals(List.of(4L), query("SELECT VALUE MAX(s[\"order\"]) FROM p JOIN s IN p.sizes"));
        assertEquals(List.of("Raiot Jacket", "Gremon Fins"),
                query("SELECT DISTINCT VALUE p.name FROM p JOIN s IN p.sizes"));
        assertEquals(List.of(Map.of("name", "Raiot Jacket", "n", 3L), Map.of("name", "Gremon Fins", "n", 1L)),
                query("SELECT p.name, COUNT(1) AS n FROM p JOIN s IN p.sizes GROUP BY p.name"));
    }

    @Test
    void limitsCountGroupsAndDistinctValuesNotRows() {
        String groups = " p.name, COUNT(1) AS n FROM p JOIN s IN p.sizes GROUP BY p.name";
        assertEquals(List.of(Map.of("name", "Raiot Jacket", "n", 3L)), query("SELECT TOP 1" + groups));
        assertEquals(List.of(Map.of("name", "Gremon Fins", "n", 1L)), query("SELECT" + groups + " OFFSET 1 LIMIT 5"));
        assertEquals(List.of("Raiot Jacket", "Gremon Fins"),
                query("SELECT DISTINCT VALUE p.name FROM p JOIN s IN p.sizes OFFSET 0 LIMIT 2"));
    }

    @Test
    void orderByAnItemPropertySortsTheRows() {
        assertEquals(List.of("turbo", "indigo-shark"),
                query("SELECT VALUE c FROM p JOIN c IN p.colors ORDER BY p.name OFFSET 1 LIMIT 2"));
        assertEquals(List.of("science-blue"), query("SELECT TOP 1 VALUE c FROM p JOIN c IN p.colors ORDER BY p.name"));
    }

    @Test
    void existsReadsTheRowItIsEvaluatedFor() {
        List<Map<String, Object>> orders = List.of(Map.of("id", "a", "limit", 5, "lines", List.of(
                Map.of("sku", "x", "lots", List.of(Map.of("n", 9))),
                Map.of("sku", "y", "lots", List.of(Map.of("n", 1))))));

        assertEquals(List.of("x"), query("SELECT VALUE l.sku FROM c JOIN l IN c.lines "
                + "WHERE EXISTS(SELECT VALUE lot FROM lot IN l.lots WHERE lot.n > c.limit)", orders));
    }

    @Test
    void keywordsInsideStringsAndPropertyNamesAreNotClauses() {
        Map<String, Object> item = Map.of("id", "a", "join", "x) JOIN y", "tags", List.of("a (JOIN b", "c"));

        assertEquals(List.of("a (JOIN b"), query(
                "SELECT VALUE t FROM c JOIN (SELECT VALUE t FROM t IN c.tags WHERE t = 'a (JOIN b') AS t "
                        + "WHERE c.join = 'x) JOIN y'", List.of(item)));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "SELECT * FROM p JOIN s IN p.sizes | 'SELECT *' is only valid with a single input set.",
            "SELECT VALUE s FROM p JOIN s IN p.sizes ORDER BY s.key | Order-by over correlated collections is not supported.",
            "SELECT VALUE s FROM s IN p.sizes ORDER BY s.key | Order-by over correlated collections is not supported.",
            "SELECT VALUE x.key FROM p JOIN s IN p.sizes | Identifier 'x' could not be resolved.",
            "SELECT VALUE s FROM p JOIN s IN x.sizes | Identifier 'x' could not be resolved.",
            "SELECT VALUE s FROM p JOIN s IN p.sizes ORDER BY x.key | Identifier 'x' could not be resolved.",
            "SELECT VALUE s FROM p JOIN (SELECT TOP 1 VALUE s FROM s IN p.sizes) AS s | 'TOP' is not supported in subqueries.",
            "SELECT VALUE s FROM p JOIN (SELECT VALUE s FROM s IN p.sizes OFFSET 0 LIMIT 1) AS s | 'OFFSET LIMIT' clause is not supported in subqueries.",
            "SELECT VALUE r FROM (SELECT VALUE p FROM p ORDER BY p.id) AS r | 'ORDER BY' is not supported in subqueries.",
            "SELECT VALUE s FROM p JOIN s IN p.sizes JOIN s IN p.colors | The input alias 's' is specified more than once",
            "SELECT p.name FROM p JOIN s IN p.sizes GROUP BY p.name ORDER BY p.name | 'ORDER BY' is not supported with 'GROUP BY'.",
            "SELECT VALUE s FROM p JOIN | Syntax error, incorrect syntax near ''.",
            "SELECT VALUE s FROM p JOIN s IN p[\"a\"\"b\"] | SC1001",
            "SELECT VALUE s FROM p JOIN s IN p[\"\\q\"] | SC1001",
            "SELECT VALUE s FROM p JOIN s IN p.sizes AS t | Syntax error, incorrect syntax near 'AS t'.",
            "SELECT VALUE s.n * 2 FROM p JOIN s IN p.sizes | not supported by floci-az: s.n * 2",
            "SELECT p.name, (SELECT VALUE COUNT(1) FROM c IN p.colors) AS n FROM p | not supported by floci-az: (SELECT"})
    void queriesThatCannotBeServedAreRefused(String sql, String message) {
        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class, () -> query(sql));

        assertTrue(refusal.getMessage().contains(message), refusal.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT VALUE s FROM p JOIN s IN x.sizes",
            "SELECT VALUE s FROM p JOIN (SELECT VALUE t FROM t IN x.sizes) AS s",
            "SELECT VALUE x FROM p JOIN s IN p.sizes",
            "SELECT p.id, x AS n FROM p JOIN s IN p.sizes",
            "SELECT VALUE LENGTH(x[\"key\"]) FROM p JOIN s IN p.sizes",
            "SELECT VALUE MAX(x.n) FROM p JOIN s IN p.sizes",
            "SELECT COUNT(1) AS n FROM p JOIN s IN p.sizes GROUP BY x.key",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE s.key = 'a.b' AND x.key = 1",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE x = 1",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE s.n = x",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE false AND x = 1",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE true OR NOT (IS_DEFINED(x))",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE s.key IN (x, 'a')",
            "SELECT VALUE {key: x} FROM p JOIN s IN p.sizes",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE x.n = 1 OR EXISTS(SELECT VALUE c FROM c IN p.colors)",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE EXISTS(SELECT VALUE c FROM c IN p.colors) AND x = 1",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE EXISTS(SELECT VALUE c FROM c IN p.colors WHERE x = 1)",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE false AND EXISTS(SELECT VALUE c FROM c IN x.colors)"})
    void undeclaredNamesAreRefusedWithoutRows(String sql) {
        IllegalArgumentException refusal = assertThrows(IllegalArgumentException.class, () -> query(sql, List.of()));

        assertTrue(refusal.getMessage().contains("Identifier 'x' could not be resolved."), refusal.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE s.key = 'x.y' OR s[\"x.y\"] = \"x.y\" OR s.n > 1.5",
            "SELECT VALUE {key: s.key, first: p.colors[0], none: null} FROM p JOIN s IN p.sizes",
            "SELECT null AS a, undefined AS b, s AS c FROM p JOIN s IN p.sizes",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE EXISTS(SELECT VALUE x FROM x IN p.colors WHERE x.y = 1)",
            "SELECT VALUE s FROM p JOIN (SELECT VALUE t FROM t IN p.sizes WHERE t.n = p.n) AS s",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE not is_null(s.x) and s.n between 1 and 2",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE s.key like 'x (a%' or s.key in ('x')",
            "SELECT s AS x, UPPER(s.key) AS y FROM p JOIN s IN p.sizes WHERE s.tags[0] = 'it''s x' AND udf.x(s) = null",
            "SELECT VALUE s FROM p JOIN s IN p.sizes WHERE ARRAY_CONTAINS(['x', \"y\"], s.key) AND s.n = 1e3"})
    void declaredNamesAndLiteralsAreAccepted(String sql) {
        assertEquals(List.of(), query(sql, List.of()));
    }

    @Test
    void onlyTheOuterSelectDecidesWhetherValuesAreBare() {
        assertTrue(CosmosQueryEngine.selectsValue("SELECT DISTINCT TOP 5 VALUE c.id FROM c"));
        assertFalse(CosmosQueryEngine.selectsValue(
                "SELECT c.id, t FROM c JOIN (SELECT VALUE t FROM t IN c.tags) AS t"));
    }

    private List<Object> query(String sql) {
        return query(sql, products);
    }

    private List<Object> query(String sql, List<Map<String, Object>> documents) {
        return engine.execute(sql, List.of(), documents).items();
    }

    @SafeVarargs
    private static Map<String, Object> product(String id, String name, List<String> colors,
                                               Map<String, Object>... sizes) {
        Map<String, Object> product = new LinkedHashMap<>();
        product.put("id", id);
        product.put("name", name);
        product.put("colors", colors);
        if (sizes.length > 0) {
            product.put("sizes", List.of(sizes));
        }
        return product;
    }

    private static Map<String, Object> size(String key, String description, int order) {
        return Map.of("key", key, "description", description, "order", order);
    }
}
