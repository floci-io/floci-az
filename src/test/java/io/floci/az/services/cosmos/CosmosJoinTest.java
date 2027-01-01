package io.floci.az.services.cosmos;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsInAnyOrder;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CosmosJoinTest {

    private static final String BASE = "/joinacct-cosmos";
    private static final String DOCS = BASE + "/dbs/db/colls/items/docs";

    @BeforeEach
    void setup() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"id\":\"db\"}")
                .post(BASE + "/dbs").then().statusCode(201);
        given().contentType("application/json")
                .body("{\"id\":\"items\",\"partitionKey\":{\"paths\":[\"/pk\"],\"kind\":\"Hash\"}}")
                .post(BASE + "/dbs/db/colls").then().statusCode(201);
        create("a", "[\"red\",\"blue\",\"green\"]");
        create("b", "[]");
        create("c", "[\"blue\",\"black\"]");
    }

    @Test
    void joinedRowsAreFilteredWithParameters() {
        query("SELECT c.id, t AS tag FROM c JOIN t IN c.tags WHERE t = @tag", null)
                .then().statusCode(200)
                .body("_count", is(2))
                .body("Documents.id", containsInAnyOrder("a", "c"))
                .body("Documents.tag", contains("blue", "blue"));
    }

    @Test
    void pagesCanEndInTheMiddleOfAnItem() {
        List<String> tags = new ArrayList<>();
        List<Integer> sizes = new ArrayList<>();
        String continuation = null;
        do {
            Response page = query("SELECT VALUE t FROM c JOIN t IN c.tags", continuation);
            page.then().statusCode(200);
            List<String> documents = page.path("Documents");
            tags.addAll(documents);
            sizes.add(documents.size());
            continuation = page.header("x-ms-continuation");
        } while (continuation != null);

        List<String> first = List.of("red", "blue", "green");
        List<String> second = List.of("blue", "black");
        assertTrue(tags.equals(concat(first, second)) || tags.equals(concat(second, first)), tags.toString());
        assertEquals(List.of(2, 2, 1), sizes);
    }

    @Test
    void refusedQueriesAnswerBadRequest() {
        query("SELECT * FROM c JOIN t IN c.tags", null).then().statusCode(400)
                .body("code", is("BadRequest"))
                .body("message", containsString("\"code\":\"SC2042\""));
        query("SELECT VALUE x.id FROM c JOIN t IN c.tags", null).then().statusCode(400)
                .body("message", containsString("Identifier 'x' could not be resolved."));
        for (String filter : List.of("x = 1", "c.id = 'none' AND x = 1",
                "c.id = 'none' AND x.n = 1 AND EXISTS(SELECT VALUE i FROM i IN c.tags)")) {
            query("SELECT VALUE t FROM c JOIN t IN c.missing WHERE " + filter, null).then().statusCode(400)
                    .body("message", containsString("Identifier 'x' could not be resolved."));
        }
    }

    @Test
    void subqueriesKeepTheirDocumentAcrossPages() {
        create("d", "[\"blue\"]");
        List<String> ids = new ArrayList<>();
        List<Object> counts = new ArrayList<>();
        String continuation = null;
        do {
            Response page = query("SELECT c.id, (SELECT VALUE COUNT(1) FROM t IN c.tags) AS n FROM c "
                    + "WHERE EXISTS(SELECT 1 FROM t IN c.tags WHERE t = @tag) ORDER BY c.id", continuation);
            page.then().statusCode(200);
            ids.addAll(page.<List<String>>path("Documents.id"));
            counts.addAll(page.<List<Object>>path("Documents.n"));
            continuation = page.header("x-ms-continuation");
        } while (continuation != null);

        assertEquals(List.of("a", "c", "d"), ids);
        assertEquals(List.of(3, 2, 1), counts);
    }

    @Test
    void refusedSubqueriesAnswerBadRequest() {
        query("SELECT VALUE (SELECT VALUE t FROM t IN c.tags) FROM c", null).then().statusCode(400)
                .body("code", is("BadRequest"))
                .body("message", containsString("cardinality of a scalar subquery"));
        query("SELECT VALUE c.id FROM c WHERE c.id = 'none' AND EXISTS(SELECT VALUE t FROM t IN x.tags)", null)
                .then().statusCode(400)
                .body("message", containsString("Identifier 'x' could not be resolved."));
    }

    @Test
    void patchConditionCanUseASubquery() {
        Map<String, Object> patch = Map.of(
                "condition", "FROM c WHERE (SELECT VALUE COUNT(1) FROM t IN c.tags) > 1",
                "operations", List.of(Map.of("op", "set", "path", "/seen", "value", true)));
        for (Map.Entry<String, Integer> expected : Map.of("a", 200, "b", 412).entrySet()) {
            given().contentType("application/json_patch+json")
                    .header("x-ms-documentdb-partitionkey", "[\"p\"]")
                    .body(patch)
                    .patch(DOCS + "/" + expected.getKey()).then().statusCode(expected.getValue());
        }
    }

    @Test
    void queryPlanReadsTheOuterSelect() {
        assertTrue(plansBareValues("SELECT DISTINCT VALUE t FROM c JOIN t IN c.tags"));
        assertEquals(false, plansBareValues("SELECT c.id, t FROM c JOIN (SELECT VALUE t FROM t IN c.tags) AS t"));
    }

    @Test
    void patchConditionThatIsNotAFilterIsABadRequest() {
        given().contentType("application/json_patch+json")
                .header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .body(Map.of("condition", "FROM c JOIN t IN c.tags WHERE t = 'red'",
                        "operations", List.of(Map.of("op", "set", "path", "/seen", "value", true))))
                .patch(DOCS + "/a").then().statusCode(400).body("code", is("BadRequest"));
    }

    private static List<String> concat(List<String> head, List<String> tail) {
        return Stream.concat(head.stream(), tail.stream()).toList();
    }

    private static boolean plansBareValues(String sql) {
        return given().contentType("application/query+json")
                .header("x-ms-cosmos-is-query-plan-request", "True")
                .body(Map.of("query", sql))
                .post(DOCS).then().statusCode(200).extract().path("queryInfo.hasSelectValue");
    }

    private static Response query(String sql, String continuation) {
        RequestSpecification request = given().contentType("application/query+json")
                .header("x-ms-documentdb-isquery", "True")
                .header("x-ms-max-item-count", "2")
                .body(Map.of("query", sql, "parameters", List.of(Map.of("name", "@tag", "value", "blue"))));
        if (continuation != null) {
            request.header("x-ms-continuation", continuation);
        }
        return request.post(DOCS);
    }

    private static void create(String id, String tags) {
        given().contentType("application/json")
                .header("x-ms-documentdb-partitionkey", "[\"p\"]")
                .body("{\"id\":\"" + id + "\",\"pk\":\"p\",\"tags\":" + tags + "}")
                .post(DOCS).then().statusCode(201);
    }
}
