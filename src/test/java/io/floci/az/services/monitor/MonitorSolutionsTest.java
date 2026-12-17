package io.floci.az.services.monitor;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;

/**
 * {@code Microsoft.OperationsManagement/solutions} at 2015-11-01-preview, the version azurerm calls, as
 * {@link MonitorSolutions} serves it. The expected answers are the ones Azure gave for the same requests.
 */
@QuarkusTest
@DisplayName("Monitor: Log Analytics solutions")
class MonitorSolutionsTest {

    private static final String API = "?api-version=2015-11-01-preview";
    private static final String WORKSPACE_API = "?api-version=2020-08-01";
    private static final String SUB = "/subscriptions/sub-sol";
    private static final String GROUP = SUB + "/resourceGroups/rg-sol";
    private static final String SOLUTIONS = GROUP + "/providers/Microsoft.OperationsManagement/solutions";
    private static final String WORKSPACES = GROUP + "/providers/Microsoft.OperationalInsights/workspaces";
    private static final String WS1 = WORKSPACES + "/ws1";
    private static final String CI = "ContainerInsights(ws1)";
    private static final String HTTP_DATE = "[A-Z][a-z]{2}, \\d{2} [A-Z][a-z]{2} \\d{4} \\d{2}:\\d{2}:\\d{2} GMT";
    private static final String OPERATION_ID = " Operation Id: '[0-9a-f]{32}'";
    private static final String NOT_NULL = "The value supplied for property must not be null.";
    private static final String NOT_EMPTY = "The value supplied for property must not be null nor empty.";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        workspace(WS1, "eastus");
    }

    private static void workspace(String id, String location) {
        send("PUT", id + WORKSPACE_API, "{\"location\":\"" + location + "\",\"properties\":{\"sku\":{\"name\":"
            + "\"PerGB2018\"},\"retentionInDays\":30}}").statusCode(201);
    }

    private static ValidatableResponse send(String method, String path, String body) {
        return given().contentType(ContentType.JSON).body(body).when().request(method, path).then()
            .log().ifValidationFails();
    }

    private static String plan(String name, String publisher, String product) {
        return "{\"name\":\"" + name + "\",\"publisher\":\"" + publisher + "\",\"promotionCode\":\"\",\"product\":\""
            + product + "\"}";
    }

    /** The body azurerm sends: the name in the body and the plan, a workspace id and tags. */
    private static String solution(String name, String plan, String workspace, String location) {
        return "{\"name\":\"" + name + "\",\"location\":\"" + location + "\",\"plan\":" + plan + ",\"properties\":"
            + "{\"workspaceResourceId\":\"" + workspace + "\"},\"tags\":{\"env\":\"probe\"}}";
    }

    private static String gallery(String name, String type, String workspace) {
        return solution(name, plan(name, "Microsoft", "OMSGallery/" + type), workspace, "eastus");
    }

    private static ValidatableResponse put(String name, String body) {
        return send("PUT", SOLUTIONS + "/" + name + API, body);
    }

    @Test
    void aGallerySolutionIsAnsweredAsAzureFillsItIn() throws InterruptedException {
        given().when().get(SOLUTIONS + "/" + CI + API).then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"))
            .body("error.message", equalTo("The Resource 'Microsoft.OperationsManagement/solutions/" + CI + "' under "
                + "resource group 'rg-sol' was not found. For more details please go to "
                + "https://aka.ms/ARMResourceNotFoundFix"));

        Map<String, Object> created = put(CI, gallery(CI, "ContainerInsights", WS1))
            .statusCode(201)
            .header("Location", endsWith(SOLUTIONS + "/" + CI + API))
            .body("plan", equalTo(Map.of("name", CI, "publisher", "Microsoft", "promotionCode", "",
                "product", "OMSGallery/ContainerInsights")))
            .body("properties.workspaceResourceId", equalTo(WS1))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.creationTime", matchesPattern(HTTP_DATE))
            .body("properties.lastModifiedTime", matchesPattern(HTTP_DATE))
            .body("properties.containedResources", empty())
            .body("properties.workbookTemplates", empty())
            .body("properties", not(hasKey("referencedResources")))
            .body("location", equalTo("eastus"))
            .body("tags", equalTo(Map.of("env", "probe")))
            .body("id", equalTo(SOLUTIONS + "/" + CI))
            .body("name", equalTo(CI))
            .body("type", equalTo("Microsoft.OperationsManagement/solutions"))
            .extract().as(Map.class);
        assertThat(List.copyOf(created.keySet()),
            contains("plan", "properties", "location", "tags", "id", "name", "type"));

        String creationTime = given().when().get(SOLUTIONS + "/" + CI + API).then().statusCode(200)
            .body("plan.name", equalTo(CI))
            .extract().path("properties.creationTime");
        given().urlEncodingEnabled(false).when().get(SOLUTIONS + "/ContainerInsights%28ws1%29" + API).then()
            .statusCode(200).body("name", equalTo(CI));
        given().when().get(SOLUTIONS + "/containerinsights(ws1)" + API).then().statusCode(200);
        waitForTheNextSecond();
        put(CI, gallery(CI, "ContainerInsights", WS1)).statusCode(200)
            .header("Location", nullValue())
            .body("properties.creationTime", equalTo(creationTime))
            .body("properties.lastModifiedTime", not(equalTo(creationTime)));
    }

    /** {@code creationTime} and {@code lastModifiedTime} are HTTP dates, to the second. */
    private static void waitForTheNextSecond() throws InterruptedException {
        Thread.sleep(1100);
    }

    @Test
    void aReplacementThroughAnotherSpellingRenamesTheSolution() {
        put(CI, gallery(CI, "ContainerInsights", WS1)).statusCode(201);
        String renamed = "containerinsights(WS1)";
        put(renamed, gallery(renamed, "ContainerInsights", WS1)).statusCode(200)
            .body("name", equalTo(renamed))
            .body("id", equalTo(SOLUTIONS + "/" + renamed))
            .body("plan.name", equalTo(CI));
        given().when().get(SOLUTIONS + "/" + CI + API).then().statusCode(200)
            .body("name", equalTo(renamed));
        given().when().get(SOLUTIONS + API).then().statusCode(200)
            .body("value.name", contains(renamed));
    }

    @Test
    void aGalleryPlanIsAnsweredAsAzureRewritesIt() {
        String other = "VMInsights(ws1)";
        put(other, solution(other, plan("Other(ws1)", "Contoso", "OMSGallery/VMInsights"), WS1, "eastus"))
            .statusCode(201)
            .body("plan", equalTo(Map.of("name", "VMInsights(ws1)", "publisher", "Microsoft", "promotionCode", "",
                "product", "OMSGallery/VMInsights")));

        workspace(WORKSPACES + "/ws2", "eastus");
        put("vminsights(ws2)", gallery("vminsights(ws2)", "VMInsights", WORKSPACES + "/ws2"))
            .statusCode(201)
            .body("name", equalTo("vminsights(ws2)"))
            .body("plan.name", equalTo("VMInsights(ws2)"));

        workspace(WORKSPACES + "/ws3", "eastus");
        put("VMInsights(WS3)", gallery("VMInsights(WS3)", "VMInsights", WORKSPACES + "/ws3"))
            .statusCode(201)
            .body("name", equalTo("VMInsights(WS3)"))
            .body("plan.name", equalTo("VMInsights(ws3)"));

        workspace(WORKSPACES + "/ws4", "eastus");
        String upper = WORKSPACES.toUpperCase() + "/WS4";
        put("Updates(ws4)", gallery("Updates(ws4)", "Updates", upper))
            .statusCode(201)
            .body("properties.workspaceResourceId", equalTo(upper));
    }

    @Test
    void aSolutionThatIsNotFromTheGalleryKeepsItsPlan() {
        put("MyThing", solution("MyThing", plan("MyThing", "Contoso", "Contoso/MyThing"), WS1, "eastus"))
            .statusCode(201)
            .body("plan", equalTo(Map.of("name", "MyThing", "publisher", "Contoso", "promotionCode", "",
                "product", "Contoso/MyThing")));
        put("Bogus(ws1)", solution("Bogus(ws1)", plan("Bogus(ws1)", "Contoso", "Contoso/Bogus"), WS1, "eastus"))
            .statusCode(201)
            .body("plan.publisher", equalTo("Contoso"));
    }

    @Test
    void aCreateMissingWhatTheProviderNeedsIsRefusedNamingEachProblem() {
        String vi = "VMInsights(ws1)";
        String workspace = "\"properties\":{\"workspaceResourceId\":\"" + WS1 + "\"}";
        String planWithoutCode = "\"plan\":{\"name\":\"" + vi + "\",\"publisher\":\"Microsoft\","
            + "\"product\":\"OMSGallery/VMInsights\"}";
        put(vi, "{\"plan\":" + plan(vi, "Microsoft", "OMSGallery/VMInsights") + "," + workspace + "}")
            .statusCode(400)
            .body("error.code", equalTo("LocationRequired"))
            .body("error.message", equalTo("The location property is required for this definition."));
        for (String location : List.of("", " ")) {
            put(vi, solution(vi, plan(vi, "Microsoft", "OMSGallery/VMInsights"), WS1, location))
                .statusCode(400)
                .body("error.code", equalTo("LocationRequired"));
        }
        put(vi, "{\"location\":\"eastus\"," + workspace + "}")
            .statusCode(400)
            .body("error.code", equalTo("InvalidInput"))
            .body("error.message", matchesPattern("One or more errors occurred\\." + OPERATION_ID))
            .body("error.details.target", contains("plan", "plan.product", "plan.name", "plan.publisher",
                "plan.promotionCode"))
            .body("error.details.message", contains(NOT_NULL, NOT_EMPTY, NOT_EMPTY, NOT_EMPTY, NOT_NULL))
            .body("error.details.code", everyItem(equalTo("InvalidParameter")));
        put(vi, "{\"location\":\"eastus\"," + planWithoutCode + "}")
            .statusCode(400)
            .body("error.code", equalTo("InvalidInput"))
            .body("error.details.target", contains("properties", "properties.workspaceResourceId",
                "properties.workspaceResourceId", "plan.promotionCode"))
            .body("error.details.message", contains(NOT_NULL, NOT_EMPTY,
                "The value supplied is not a valid Workspace resource Id.", NOT_NULL));
        put(vi, "{\"location\":\"eastus\"," + planWithoutCode + "," + workspace + "}")
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", matchesPattern(Pattern.quote(NOT_NULL) + OPERATION_ID))
            .body("error.target", equalTo("plan.promotionCode"));
        put(vi, solution(vi, plan("", "Microsoft", "OMSGallery/VMInsights"), WS1, "eastus"))
            .statusCode(400)
            .body("error.target", equalTo("plan.name"));
        put(vi, solution(vi, plan(vi, "", "OMSGallery/VMInsights"), WS1, "eastus"))
            .statusCode(400)
            .body("error.target", equalTo("plan.publisher"));
        for (String notAWorkspace : List.of("not-an-id", GROUP + "/providers/Microsoft.Storage/storageAccounts/ws1",
                GROUP + "/providers/Microsoft.OperationalInsights/clusters/ws1", WS1 + "/tables/Heartbeat")) {
            put(vi, solution(vi, plan(vi, "Microsoft", "OMSGallery/VMInsights"), notAWorkspace, "eastus"))
                .statusCode(400)
                .body("error.code", equalTo("InvalidParameter"))
                .body("error.message", startsWith("The value supplied is not a valid Workspace resource Id. "
                    + "Operation Id:"))
                .body("error.target", equalTo("properties.workspaceResourceId"));
        }
        put(vi, "{\"location\":\"eastus\",\"plan\":{\"publisher\":\"Microsoft\",\"promotionCode\":\"\","
                + "\"product\":\"OMSGallery/VMInsights\"}," + workspace + "}")
            .statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"))
            .body("error.message", equalTo("The request content was invalid and could not be deserialized: "
                + "'Required property 'name' not found in JSON. Path 'plan'.'."));
        put(vi, gallery("Other(ws1)", "VMInsights", WS1))
            .statusCode(400)
            .body("error.code", equalTo("MismatchingResourceName"))
            .body("error.message", equalTo("The provided resource name 'Other(ws1)' did not match the name in the "
                + "Url 'VMInsights(ws1)'."));
        given().when().get(SOLUTIONS + "/" + vi + API).then().statusCode(404);
    }

    @Test
    void theWorkspaceMustBeInTheSolutionsGroupAndRegion() {
        String missing = WORKSPACES + "/nosuch";
        put("VMInsights(nosuch)", gallery("VMInsights(nosuch)", "VMInsights", missing))
            .statusCode(400)
            .body("error.code", equalTo("LinkedResourceNotFound"))
            .body("error.message", matchesPattern(Pattern.quote("Linked Workspace '" + missing
                + "' was not found in location 'eastus'.") + OPERATION_ID))
            .body("error", not(hasKey("target")));

        workspace(WORKSPACES + "/wsw", "westus2");
        put("VMInsights(wsw)", gallery("VMInsights(wsw)", "VMInsights", WORKSPACES + "/wsw"))
            .statusCode(400)
            .body("error.code", equalTo("LinkedResourceNotFound"));
        put("VMInsights(nosuch)", solution("VMInsights(nosuch)", plan("VMInsights(nosuch)", "Microsoft",
                "OMSGallery/VMInsights"), missing, "East US"))
            .statusCode(400)
            .body("error.message", containsString("was not found in location 'eastus'."));

        String otherGroup = SUB + "/resourceGroups/rg-other/providers/Microsoft.OperationalInsights/workspaces/ws2";
        workspace(otherGroup, "eastus");
        String sameGroup = "Solution resource and the associated Workspace must be in the same resource group.";
        put("VMInsights(ws2)", gallery("VMInsights(ws2)", "VMInsights", otherGroup))
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", startsWith(sameGroup + " Operation Id:"))
            .body("error.target", equalTo("properties.workspaceResourceId"));
        put("VMInsights(nosuch2)", gallery("VMInsights(nosuch2)", "VMInsights",
                otherGroup.replace("/ws2", "/nosuch2")))
            .statusCode(400)
            .body("error.message", startsWith(sameGroup));
        put("VMInsights(other)", gallery("VMInsights(other)", "VMInsights", missing))
            .statusCode(400)
            .body("error.code", equalTo("LinkedResourceNotFound"));

        String otherSubscription = WS1.replace(SUB, "/subscriptions/sub-other");
        workspace(otherSubscription, "eastus");
        put("VMInsights(ws1)", gallery("VMInsights(ws1)", "VMInsights", otherSubscription))
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", startsWith(sameGroup))
            .body("error.target", equalTo("properties.workspaceResourceId"));
        String upperSubscription = WS1.replace(SUB, SUB.toUpperCase());
        put("VMInsights(ws1)", gallery("VMInsights(ws1)", "VMInsights", upperSubscription))
            .statusCode(201)
            .body("properties.workspaceResourceId", equalTo(upperSubscription));
    }

    @Test
    void aGallerySolutionsNameAndProductAreCheckedAsAzureChecksThem() {
        put("VMInsights", gallery("VMInsights", "VMInsights", WS1))
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", startsWith("Solution product name cannot start with 'OMSGallery/' as it is "
                + "reserved for Microsoft first party solutions. Operation Id:"))
            .body("error.target", equalTo("plan.product"));
        put("Updates(ws1)", solution("Updates(ws1)", plan("Updates(ws1)", "Microsoft", "OMSGallery/VMInsights"),
                WS1, "eastus"))
            .statusCode(400)
            .body("error.message", startsWith("Invalid property value for 'plan.product'. For first party solution, "
                + "the product has to be OMSGallery/solutionType, in this product must be 'OMSGallery/Updates'."))
            .body("error.target", equalTo("plan.product"));
        put("VMInsights(other)", gallery("VMInsights(other)", "VMInsights", WS1))
            .statusCode(400)
            .body("error.code", equalTo("InvalidParameter"))
            .body("error.message", startsWith("Resource name is invalid. For first party solutions, the solution name "
                + "has to be convention of solutionType(workspaceName), in this case name must be "
                + "'VMInsights(ws1)'. Operation Id:"))
            .body("error", not(hasKey("target")));
    }

    @Test
    void aReplacementCannotChangeItsLocationOrPlan() {
        String vi = "VMInsights(ws1)";
        put(vi, gallery(vi, "VMInsights", WS1)).statusCode(201);
        put(vi, solution(vi, plan(vi, "Microsoft", "OMSGallery/VMInsights"), WS1, "westus2"))
            .statusCode(409)
            .body("error.code", equalTo("InvalidResourceLocation"))
            .body("error.message", equalTo("The resource 'VMInsights(ws1)' already exists in location 'eastus' in "
                + "resource group 'rg-sol'. A resource with the same name cannot be created in location 'westus2'. "
                + "Please select a new resource name."));
        String cannot = "Resource plan can not be changed for Resource id: '" + SOLUTIONS + "/" + vi + "'";
        put(vi, solution(vi, plan("Other(ws1)", "Microsoft", "OMSGallery/VMInsights"), WS1, "eastus"))
            .statusCode(400)
            .body("error.code", equalTo("CannotUpdatePlan"))
            .body("error.message", equalTo(cannot));
        put(vi, solution(vi, plan(vi, "Contoso", "OMSGallery/VMInsights"), WS1, "eastus"))
            .statusCode(400)
            .body("error.code", equalTo("CannotUpdatePlan"));
        put(vi, solution(vi, plan(vi, "Microsoft", "OMSGallery/VMInsights").replace("\"promotionCode\":\"\"",
                "\"promotionCode\":\"promo\""), WS1, "eastus"))
            .statusCode(400)
            .body("error.code", equalTo("CannotUpdatePlan"));
        // Azure answers its gallery's spelling of the type; the emulator, which has none, keeps the product's.
        put(vi, solution(vi, plan(vi, "Microsoft", "omsgallery/vminsights"), WS1, "eastus"))
            .statusCode(200)
            .body("plan.product", startsWith("OMSGallery/"))
            .body("plan.publisher", equalTo("Microsoft"));
        put(vi, solution(vi, plan("vminsights(ws1)", "Microsoft", "OMSGallery/VMInsights"), WS1, "eastus")
                .replace("\"env\":\"probe\"", "\"k\":\"v\""))
            .statusCode(200)
            .body("tags", equalTo(Map.of("k", "v")))
            .body("plan.name", equalTo(vi));

        // ARM compares the plan it was sent, not the plan the provider answers.
        String contoso = "VMInsights(ws2)";
        workspace(WORKSPACES + "/ws2", "eastus");
        String sentAsContoso = solution(contoso, plan(contoso, "Contoso", "OMSGallery/VMInsights"),
            WORKSPACES + "/ws2", "eastus");
        put(contoso, sentAsContoso).statusCode(201).body("plan.publisher", equalTo("Microsoft"));
        put(contoso, sentAsContoso).statusCode(200);
        put(contoso, gallery(contoso, "VMInsights", WORKSPACES + "/ws2"))
            .statusCode(400)
            .body("error.code", equalTo("CannotUpdatePlan"));
    }

    @Test
    void aPatchChangesOnlyTheTags() {
        String created = put(CI, gallery(CI, "ContainerInsights", WS1)).statusCode(201)
            .extract().path("properties.creationTime");
        send("PATCH", SOLUTIONS + "/" + CI + API, "{\"tags\":{\"env\":\"two\"},\"properties\":{"
                + "\"workspaceResourceId\":\"" + WORKSPACES + "/other\"}}")
            .statusCode(200)
            .body("tags", equalTo(Map.of("env", "two")))
            .body("properties.workspaceResourceId", equalTo(WS1))
            .body("properties.creationTime", equalTo(created))
            .body("properties.lastModifiedTime", matchesPattern(HTTP_DATE));
        send("PATCH", SOLUTIONS + "/" + CI + API, "{}")
            .statusCode(200)
            .body("tags", equalTo(Map.of("env", "two")));
        send("PATCH", SOLUTIONS + "/" + CI + API, "{\"tags\":null}")
            .statusCode(200)
            .body("tags", equalTo(Map.of()));
        send("PATCH", SOLUTIONS + "/" + CI + API, "{\"tags\":\"x\"}")
            .statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"));
        send("PATCH", SOLUTIONS + "/VMInsights(ws1)" + API, "{\"tags\":{\"env\":\"x\"}}")
            .statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void tagsAndResourceListsAreKeptAsAzureKeepsThem() {
        String vi = "VMInsights(ws1)";
        put(vi, "{\"location\":\"eastus\",\"tags\":{\"a\":true,\"b\":1.5,\"c\":1},\"plan\":"
                + plan(vi, "Microsoft", "OMSGallery/VMInsights") + ",\"properties\":{\"workspaceResourceId\":\""
                + WS1 + "\",\"referencedResources\":[\"" + WS1 + "\"],\"containedResources\":[\"" + WS1 + "\"]}}")
            .statusCode(201)
            .body("tags", equalTo(Map.of("a", "true", "b", "1.5", "c", "1")))
            .body("properties.referencedResources", contains(WS1))
            .body("properties.containedResources", empty());
        put(vi, "{\"location\":\"eastus\",\"tags\":{\"a\":{}},\"plan\":" + plan(vi, "Microsoft",
                "OMSGallery/VMInsights") + ",\"properties\":{\"workspaceResourceId\":\"" + WS1 + "\"}}")
            .statusCode(400)
            .body("error.code", equalTo("InvalidRequestContent"))
            .body("error.message", equalTo("The request content was invalid and could not be deserialized: 'Error "
                + "reading string. Unexpected token: StartObject. Path 'a'.'."));
        put("ChangeTracking(ws1)", "{\"location\":\"eastus\",\"plan\":" + plan("ChangeTracking(ws1)", "Microsoft",
                "OMSGallery/ChangeTracking") + ",\"properties\":{\"workspaceResourceId\":\"" + WS1 + "\"}}")
            .statusCode(201)
            .body("tags", equalTo(Map.of()));
    }

    @Test
    void solutionsAreListedAndDeletedAsAzureAnswers() {
        given().when().get(SOLUTIONS + API).then().statusCode(200).body("value", empty());
        put(CI, gallery(CI, "ContainerInsights", WS1)).statusCode(201);
        put("VMInsights(ws1)", gallery("VMInsights(ws1)", "VMInsights", WS1)).statusCode(201);
        given().when().get(SOLUTIONS + API).then().statusCode(200)
            .body("value.name", containsInAnyOrder(CI, "VMInsights(ws1)"))
            .body("value[0]", not(hasKey("floci-sentPlan")));
        given().when().get(SUB + "/providers/Microsoft.OperationsManagement/solutions" + API).then().statusCode(200)
            .body("value.name", hasItems(CI, "VMInsights(ws1)"));

        send("DELETE", SOLUTIONS + "/VMInsights(ws1)" + API, "").statusCode(200);
        given().when().get(SOLUTIONS + "/VMInsights(ws1)" + API).then().statusCode(404);
        send("DELETE", SOLUTIONS + "/VMInsights(ws1)" + API, "").statusCode(204);

        // Deleting the workspace leaves its solutions, as on Azure.
        send("DELETE", WS1 + WORKSPACE_API, "").statusCode(200);
        given().when().get(SOLUTIONS + "/" + CI + API).then().statusCode(200);
    }
}
