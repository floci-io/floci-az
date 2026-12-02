package io.floci.az.services.resourcegraph;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.isOneOf;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@DisplayName("Azure Resource Graph: KQL queries over the emulator's resources, containers and policy resources")
class ResourceGraphTest {

    private static final String SUB = "aaaaaaaa-1111-1111-1111-000000000001";
    private static final String TENANT = "00000000-0000-0000-0000-000000000002";
    private static final String ROOT_GROUP = "/providers/Microsoft.Management/managementGroups/" + TENANT;
    private static final String SUB2 = "aaaaaaaa-1111-1111-1111-000000000002";
    private static final String SUB_SCOPE = "/subscriptions/" + SUB;
    private static final String RG = "rg-graph";
    private static final String RG_SCOPE = SUB_SCOPE + "/resourceGroups/" + RG;
    private static final String AUTH = "/providers/Microsoft.Authorization";
    private static final String POLICY_API = "?api-version=2025-03-01";
    private static final String GRAPH = "/providers/Microsoft.ResourceGraph/resources?api-version=2024-04-01";
    private static final String ASSIGNMENT = RG_SCOPE + AUTH + "/policyAssignments/assign1";

    @BeforeEach
    void seed() {
        given().when().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json").body("{\"location\": \"East US\", \"tags\": {\"team\": \"ops\"}}")
                .when().put(RG_SCOPE + "?api-version=2021-04-01").then().statusCode(isOneOf(200, 201));
        given().contentType("application/json")
                .body("{\"location\": \"eastus\", \"kind\": \"StorageV2\", \"sku\": {\"name\": \"Standard_LRS\"}, \"tags\": {\"env\": \"prod\"}}")
                .when().put(RG_SCOPE + "/providers/Microsoft.Storage/storageAccounts/graphsa1?api-version=2023-01-01")
                .then().statusCode(isOneOf(200, 201));
        given().contentType("application/json")
                .body("{\"location\": \"westus\", \"properties\": {\"tenantId\": \"t\", \"sku\": {\"family\": \"A\", \"name\": \"standard\"}}}")
                .when().put(RG_SCOPE + "/providers/Microsoft.KeyVault/vaults/graphkv1?api-version=2023-07-01")
                .then().statusCode(isOneOf(200, 201));
        given().contentType("application/json")
                .body("{\"location\": \"eastus\", \"tags\": {\"env\": \"prod\"}, \"properties\": {\"securityRules\": []}}")
                .when().put(RG_SCOPE + "/providers/Microsoft.Network/networkSecurityGroups/graphnsg1?api-version=2023-09-01")
                .then().statusCode(isOneOf(200, 201));
        putJson(SUB_SCOPE + AUTH + "/policyDefinitions/def1", """
                {"properties": {"mode": "All", "policyRule": {"if": {"field": "type", "equals": "x"}, "then": {"effect": "audit"}}}}""")
                .statusCode(201);
        putJson(ASSIGNMENT, "{\"properties\": {\"policyDefinitionId\": \"" + SUB_SCOPE + AUTH + "/policyDefinitions/def1\"}}")
                .statusCode(201);
        exemption("w1", null);
        exemption("w2", "2099-01-01T00:00:00Z");
        exemption("expired", "2000-01-01T00:00:00Z");
    }

    @Test
    void listsResourcesWithNormalisedColumns() {
        query("resources | where type =~ 'Microsoft.Storage/storageAccounts' | project id, name, type, location, resourceGroup, subscriptionId, tags")
                .statusCode(200)
                .body("totalRecords", equalTo(1))
                .body("count", equalTo(1))
                .body("resultTruncated", equalTo("false"))
                .body("data[0].name", equalTo("graphsa1"))
                .body("data[0].type", equalTo("microsoft.storage/storageaccounts"))
                .body("data[0].location", equalTo("eastus"))
                .body("data[0].resourceGroup", equalTo("rg-graph"))
                .body("data[0].subscriptionId", equalTo(SUB))
                .body("facets", hasSize(0));
        query("resources | where type == 'microsoft.network/networksecuritygroups' | project name, tags, properties")
                .statusCode(200)
                .body("data[0].name", equalTo("graphnsg1"))
                .body("data[0].tags.env", equalTo("prod"))
                .body("data[0].properties.securityRules", hasSize(0));
        query("Resources | summarize n = count() by kindOfThing = type | order by n desc")
                .statusCode(200)
                .body("data.kindOfThing", hasItems("microsoft.storage/storageaccounts", "microsoft.keyvault/vaults"));
    }

    @Test
    void listsResourceContainersAsAHierarchy() {
        scopedQuery(SUB, """
                resourcecontainers
                | where type in~ ('microsoft.resources/subscriptions', 'microsoft.resources/subscriptions/resourcegroups')
                | extend parent = iff(type == 'microsoft.resources/subscriptions',
                      strcat('/providers/Microsoft.Management/managementGroups/', tostring(parse_json(properties.managementGroupAncestorsChain)[0].name)),
                      strcat('/subscriptions/', subscriptionId))
                | union (resourcecontainers | where type == 'microsoft.management/managementgroups' | extend parent = tostring(properties.details.parent.id))
                | project id, name, type, tenantId, parent
                | order by id asc
                """)
                .statusCode(200)
                .body("totalRecords", equalTo(3))
                .body("data[0].id", equalTo(ROOT_GROUP))
                .body("data[0].type", equalTo("microsoft.management/managementgroups"))
                .body("data[0].parent", equalTo(""))
                .body("data[1].id", equalTo(SUB_SCOPE))
                .body("data[1].type", equalTo("microsoft.resources/subscriptions"))
                .body("data[1].tenantId", equalTo(TENANT))
                .body("data[1].parent", equalTo(ROOT_GROUP))
                .body("data[2].id", equalTo(RG_SCOPE))
                .body("data[2].name", equalTo(RG))
                .body("data[2].parent", equalTo(SUB_SCOPE));
    }

    @Test
    void publishesTheManagementGroupHierarchyAndEachSubscriptionsAncestorsChain() {
        String groups = "/providers/Microsoft.Management/managementGroups";
        putJson(groups + "/platform?api-version=2023-04-01", "{\"properties\": {\"displayName\": \"Platform\"}}").statusCode(200);
        putJson(groups + "/corp?api-version=2023-04-01",
                "{\"properties\": {\"displayName\": \"Corp\", \"details\": {\"parent\": {\"id\": \"" + groups + "/platform\"}}}}").statusCode(200);
        given().when().put(groups + "/corp/subscriptions/" + SUB + "?api-version=2023-04-01").then().statusCode(200);

        query("""
                resourcecontainers
                | where type == 'microsoft.management/managementgroups'
                | project name, displayName = tostring(properties.displayName), parent = tostring(properties.details.parent.name),
                          depth = array_length(properties.details.managementGroupAncestorsChain)
                | order by name asc
                """)
                .statusCode(200)
                .body("totalRecords", equalTo(3))
                .body("data[0].name", equalTo(TENANT))
                .body("data[0].displayName", equalTo("Tenant Root Group"))
                .body("data[0].depth", equalTo(0))
                .body("data[1].name", equalTo("corp"))
                .body("data[1].parent", equalTo("platform"))
                .body("data[1].depth", equalTo(2))
                .body("data[2].name", equalTo("platform"))
                .body("data[2].parent", equalTo(TENANT));
        scopedQuery(SUB, """
                resourcecontainers
                | where type == 'microsoft.resources/subscriptions'
                | project chain = properties.managementGroupAncestorsChain
                """)
                .statusCode(200)
                .body("totalRecords", equalTo(1))
                .body("data[0].chain.name", equalTo(List.of("corp", "platform", TENANT)))
                .body("data[0].chain[0].displayName", equalTo("Corp"));
    }

    @Test
    void listsAndCountsExemptionsOfAnAssignment() {
        query("""
                policyresources
                | where type =~ "microsoft.authorization/policyexemptions" and properties.policyAssignmentId =~ "%s"
                | project id, name, expiry = todatetime(properties.expiresOn), label = tostring(properties.displayName)
                """.formatted(ASSIGNMENT.toUpperCase()))
                .statusCode(200)
                .body("totalRecords", equalTo(3))
                .body("data.name", hasItems("w1", "w2", "expired"))
                .body("data.find { it.name == 'w1' }.expiry", nullValue())
                .body("data.find { it.name == 'w2' }.expiry", equalTo("2099-01-01T00:00:00Z"))
                .body("data[0].label", equalTo("Sample waiver"));

        query("""
                policyresources
                | where type == "microsoft.authorization/policyexemptions" and properties.policyAssignmentId =~ "%s"
                | where isnull(todatetime(properties.expiresOn)) or todatetime(properties.expiresOn) > now()
                | count
                """.formatted(ASSIGNMENT))
                .statusCode(200)
                .body("data[0].Count", equalTo(2));

        query("""
                policyresources
                | where type =~ "microsoft.authorization/policyexemptions" and subscriptionId in ( "%s", "%s" )
                | extend expiry = todatetime(properties.expiresOn)
                | where isnull(expiry) or expiry > now()
                | summarize active = count() by subscriptionId
                | sort by subscriptionId asc
                """.formatted(SUB, SUB2))
                .statusCode(200)
                .body("data", hasSize(1))
                .body("data[0].subscriptionId", equalTo(SUB))
                .body("data[0].active", equalTo(2));
    }

    @Test
    void countsPolicyEntitiesPerScope() {
        query("""
                policyresources
                | extend scope = tostring(split(tolower(id), "/providers/microsoft.authorization/")[0])
                | extend kindLabel = case(type has "policyassignments", "assignment", type has "policyexemptions", "exemption",
                                          type has "policydefinitions", "definition", "other")
                | where isnotempty(scope) and kindLabel != "other"
                | summarize n = count() by scope, kindLabel
                """)
                .statusCode(200)
                .body("data.find { it.kindLabel == 'exemption' }.n", equalTo(3))
                .body("data.find { it.kindLabel == 'exemption' }.scope", equalTo(RG_SCOPE.toLowerCase()))
                .body("data.find { it.kindLabel == 'definition' }.scope", equalTo(SUB_SCOPE.toLowerCase()));
    }

    @Test
    void pagesWithTopAndSkipToken() {
        String firstPage = given().contentType("application/json")
                .body("{\"query\": \"policyresources | project id | order by id asc\", \"options\": {\"$top\": 2, \"resultFormat\": \"objectArray\"}}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("totalRecords", equalTo(5))
                .body("count", equalTo(2))
                // A page with a $skipToken is not a truncated result: Azure answers "false" there.
                .body("resultTruncated", equalTo("false"))
                .body("'$skipToken'", notNullValue())
                .extract().path("'$skipToken'");
        given().contentType("application/json")
                .body("{\"query\": \"policyresources | project id | order by id asc\", \"options\": {\"$top\": 2, \"$skipToken\": \"" + firstPage + "\"}}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("count", equalTo(2))
                .body("resultTruncated", equalTo("false"));
        given().contentType("application/json")
                .body("{\"query\": \"policyresources | project id | order by id asc\", \"options\": {\"$top\": 2, \"$skip\": 4}}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("count", equalTo(1))
                .body("resultTruncated", equalTo("false"))
                .body("'$skipToken'", nullValue());
        given().contentType("application/json")
                .body("{\"query\": \"policyresources | project id\", \"options\": {\"$skip\": -1}}")
                .when().post(GRAPH).then().statusCode(400).body("error.code", equalTo("InvalidQueryOption"));
        given().contentType("application/json")
                .body("{\"query\": \"policyresources | project id\", \"options\": {\"$skipToken\": \"c2tpcDotMQ\"}}")
                .when().post(GRAPH).then().statusCode(400).body("error.code", equalTo("InvalidSkipToken"));
    }

    @Test
    void sharedQueriesAreSavedPerResourceGroup() {
        String query = "/subscriptions/" + SUB + "/resourceGroups/rg-graph/providers/Microsoft.ResourceGraph/queries/all-storage?api-version=2024-04-01";
        given().contentType("application/json")
                .body("{\"location\": \"global\", \"tags\": {\"team\": \"ops\"}, \"properties\": {\"description\": \"Storage accounts\", \"query\": \"resources | where type =~ 'microsoft.storage/storageaccounts'\"}}")
                .when().put(query)
                .then().statusCode(201)
                .body("type", equalTo("Microsoft.ResourceGraph/queries"))
                .body("location", equalTo("global"))
                .body("properties.resultKind", equalTo("basic"))
                .body("properties.query", containsString("storageaccounts"));
        given().contentType("application/json").body("{\"properties\": {\"description\": \"All storage\"}}")
                .when().patch(query).then().statusCode(200)
                .body("properties.description", equalTo("All storage"))
                .body("tags.team", equalTo("ops"));
        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.ResourceGraph/queries?api-version=2024-04-01")
                .then().statusCode(200).body("value", hasSize(1)).body("value[0].name", equalTo("all-storage"));
        given().contentType("application/json").body("{\"location\": \"global\", \"properties\": {}}")
                .when().put(query.replace("all-storage", "empty")).then().statusCode(400);
        // A malformed PATCH changes nothing.
        String etag = given().when().get(query).then().statusCode(200).extract().path("etag");
        given().contentType("application/json").body("{").when().patch(query).then().statusCode(400)
                .body("error.code", equalTo("InvalidRequestContent"));
        given().when().get(query).then().statusCode(200).body("etag", equalTo(etag));
        // Names keep the caller's casing, and saved queries are in the resource index the resources table reads.
        given().contentType("application/json")
                .body("{\"location\": \"global\", \"properties\": {\"query\": \"resources | count\"}}")
                .when().put(query.replace("all-storage", "MyQuery")).then().statusCode(201)
                .body("name", equalTo("MyQuery"))
                .body("id", containsString("/queries/MyQuery"));
        query("resources | where type =~ 'microsoft.resourcegraph/queries' | project name | order by name asc")
                .statusCode(200).body("data.name", equalTo(List.of("MyQuery", "all-storage")));
        given().when().delete(query.replace("all-storage", "MyQuery")).then().statusCode(200);
        given().when().delete(query).then().statusCode(200);
        given().when().get(query).then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void tableFormatAndSubscriptionScoping() {
        given().contentType("application/json")
                .body("{\"query\": \"resources | project name, type | order by name asc\", \"options\": {\"resultFormat\": \"table\"}}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("data.columns[0].name", equalTo("name"))
                .body("data.columns[0].type", equalTo("string"))
                .body("data.rows[0][0]", equalTo("graphkv1"))
                .body("data.rows", hasSize(3));
        // A projection with no rows still names its columns.
        given().contentType("application/json")
                .body("{\"query\": \"resources | where name == 'nothing' | project name, type\", \"options\": {\"resultFormat\": \"table\"}}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("data.columns.name", equalTo(List.of("name", "type")))
                .body("data.rows", hasSize(0));
        // So does a result with no rows and no projection: the table's published columns, through the operators.
        given().contentType("application/json")
                .body("{\"query\": \"resources | where name == 'nothing'\", \"options\": {\"resultFormat\": \"table\"}}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("data.columns.name", equalTo(List.of("id", "name", "type", "tenantId", "kind", "location",
                        "resourceGroup", "subscriptionId", "managedBy", "sku", "plan", "properties", "tags", "identity",
                        "zones", "extendedLocation", "systemData")))
                .body("data.rows", hasSize(0))
                .body("count", equalTo(0));
        given().contentType("application/json")
                .body("{\"query\": \"authorizationresources | project-away systemData | extend role = properties.roleName | take 5\","
                        + " \"options\": {\"resultFormat\": \"table\"}}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("data.columns.name", hasSize(17))
                .body("data.columns.name[15]", equalTo("extendedLocation"))
                .body("data.columns.name[16]", equalTo("role"))
                .body("data.rows", hasSize(0));
        // Names are checked against the published schema even when a table is empty.
        query("authorizationresources | project misspelledColumn")
                .statusCode(400).body("error.details[1].code", equalTo("SemanticError"));
        query("authorizationresources | project nosuchfunction(id)")
                .statusCode(400).body("error.details[1].code", equalTo("SemanticError"));
        query("authorizationresources | project id, properties.roleName").statusCode(200).body("count", equalTo(0));
        // Container rows publish systemData too, as null.
        given().contentType("application/json")
                .body("{\"query\": \"resourcecontainers | project id, systemData\"}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("data[0].systemData", nullValue());
        given().contentType("application/json")
                .body("{\"query\": \"resources | count\", \"subscriptions\": [\"" + SUB2 + "\"]}")
                .when().post(GRAPH)
                .then().statusCode(200)
                .body("data[0].Count", equalTo(0));
    }

    @Test
    void rejectsInvalidQueriesTheWayAzureDoes() {
        query("resources | where (name == ")
                .statusCode(400)
                .body("error.code", equalTo("BadRequest"))
                .body("error.details[0].code", equalTo("InvalidQuery"))
                .body("error.details[1].code", equalTo("ParserFailure"));
        query("nosuchtable | count")
                .statusCode(400)
                .body("error.details[1].code", equalTo("SemanticError"));
        given().contentType("application/json").body("{\"options\": {}}")
                .when().post(GRAPH)
                .then().statusCode(400)
                .body("error.code", equalTo("NullOrEmptyQuery"));
        given().contentType("application/json").body("{\"query\": \"resources\"}")
                .when().put(GRAPH)
                .then().statusCode(405);
    }

    // ── Helpers ─────────────────────────────────────────────────────────────────

    private static ValidatableResponse query(String kql) {
        return given().contentType("application/json").body(Map.of("query", kql)).when().post(GRAPH).then();
    }

    private static ValidatableResponse scopedQuery(String subscription, String kql) {
        return given().contentType("application/json")
                .body(Map.of("query", kql, "subscriptions", List.of(subscription)))
                .when().post(GRAPH).then();
    }

    private static ValidatableResponse putJson(String path, String body) {
        return given().contentType("application/json").body(body).when().put(path + POLICY_API).then();
    }

    private static void exemption(String name, String expiresOn) {
        String expiry = expiresOn == null ? "" : ", \"expiresOn\": \"" + expiresOn + "\"";
        given().contentType("application/json")
                .body("{\"properties\": {\"policyAssignmentId\": \"" + ASSIGNMENT + "\", \"exemptionCategory\": \"Waiver\","
                        + " \"displayName\": \"Sample waiver\"" + expiry + "}}")
                .when().put(RG_SCOPE + AUTH + "/policyExemptions/" + name + "?api-version=2022-07-01-preview")
                .then().statusCode(201);
    }
}
