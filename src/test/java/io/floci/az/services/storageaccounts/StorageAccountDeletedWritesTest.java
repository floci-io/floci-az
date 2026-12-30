package io.floci.az.services.storageaccounts;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
@DisplayName("Storage accounts: a deleted account takes no writes until it is created again")
class StorageAccountDeletedWritesTest {

    private static final String ACCOUNTS = "/subscriptions/sub-closed/resourceGroups/rg-closed"
        + "/providers/Microsoft.Storage/storageAccounts/";
    private static final String API = "?api-version=2023-01-01";
    private static final String CORS = "<StorageServiceProperties><Cors><CorsRule>"
        + "<AllowedOrigins>http://app.test</AllowedOrigins><AllowedMethods>GET</AllowedMethods>"
        + "<AllowedHeaders>*</AllowedHeaders><ExposedHeaders>*</ExposedHeaders>"
        + "<MaxAgeInSeconds>5</MaxAgeInSeconds></CorsRule></Cors></StorageServiceProperties>";

    @Test
    void writesAfterTheDeleteAreRefusedAndTheRecreatedAccountIsEmptyAndWritable() {
        putAccount("closedacct").statusCode(200);
        createContainer("closedacct").statusCode(201);
        deleteAccount("closedacct");

        createContainer("closedacct").statusCode(404).header("x-ms-error-code", equalTo("ResourceNotFound"))
            .body(containsString("<Code>ResourceNotFound</Code>"));
        given().header("Host", "closedacct.blob.core.windows.net")
            .when().put("/hosted?restype=container").then().statusCode(404)
            .header("x-ms-error-code", equalTo("ResourceNotFound"));
        given().contentType("application/xml").body(CORS)
            .when().put("/closedacct?restype=service&comp=properties").then().statusCode(404)
            .header("x-ms-error-code", equalTo("ResourceNotFound"));
        given().header("Host", "closedacct.dfs.core.windows.net")
            .when().put("/closedfs?resource=filesystem").then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
        given().when().put("/closedacct-queue/jobs").then().statusCode(404)
            .header("x-ms-error-code", equalTo("ResourceNotFound"));
        given().contentType("application/json").body("{\"TableName\":\"rows\"}")
            .when().post("/closedacct-table/Tables").then().statusCode(404)
            .header("x-ms-error-code", equalTo("ResourceNotFound"))
            .body(containsString("odata.error"));
        given().contentType("application/json").body("{}")
            .when().put(ACCOUNTS + "closedacct/blobServices/default/containers/armbox" + API)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
        given().contentType("application/json").body("{}")
            .when().put(ACCOUNTS + "closedacct/queueServices/default/queues/armjobs" + API)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));

        putAccount("closedacct").statusCode(200);
        given().when().get("/closedacct?comp=list").then().statusCode(200).body(not(containsString("<Container>")));
        given().when().get("/closedacct?restype=service&comp=properties").then().statusCode(200)
            .body(not(containsString("CorsRule")));
        given().when().get("/closedacct-queue/?comp=list").then().statusCode(200).body(not(containsString("<Queue>")));
        given().when().get("/closedacct-table/Tables").then().statusCode(200).body("value.size()", equalTo(0));
        createContainer("closedacct").statusCode(201);

        deleteAccount("closedacct");
    }

    /** The body is read before the account is checked, so that a slow upload holds no lock. */
    @Test
    void anOversizedControlBodyToADeletedAccountIsRefusedForItsSize() {
        putAccount("oversizedacct").statusCode(200);
        deleteAccount("oversizedacct");

        given().contentType("application/xml").body(new byte[1024 * 1024 + 1])
            .when().put("/oversizedacct?restype=service&comp=properties").then().statusCode(413)
            .header("x-ms-error-code", equalTo("RequestBodyTooLarge"));
    }

    @Test
    void aRefusedPutLeavesADeletedAccountClosed() {
        putAccount("badputacct").statusCode(200);
        deleteAccount("badputacct");

        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"accessTier\":\"Lukewarm\"}}")
            .when().put(ACCOUNTS + "badputacct" + API).then().statusCode(400);

        createContainer("badputacct").statusCode(404);
    }

    @Test
    void aDeleteThatFindsNoAccountClosesNothing() {
        deleteAccount("dataplaneacct");
        createContainer("dataplaneacct").statusCode(201);

        putAccount("othergroupacct").statusCode(200);
        given().when().delete("/subscriptions/sub-closed/resourceGroups/rg-elsewhere"
            + "/providers/Microsoft.Storage/storageAccounts/othergroupacct" + API).then().statusCode(200);
        createContainer("othergroupacct").statusCode(201);

        deleteAccount("othergroupacct");
    }

    /** The data plane keeps an account per exact name, and the delete swept only the one ARM created. */
    @Test
    void anotherCasingOfADeletedNameIsAnotherAccount() {
        putAccount("casedacct").statusCode(200);
        deleteAccount("casedacct");

        createContainer("casedacct").statusCode(404);
        createContainer("CasedAcct").statusCode(201);
    }

    /** ARM ids are case-insensitive, so another casing in one is the same account, unlike on the data plane. */
    @Test
    void anArmChildPutInAnotherCasingReachesTheSameAccount() {
        putAccount("armcasedacct").statusCode(200);
        putArmChild("ArmCasedAcct/blobServices/default/containers/live").statusCode(201);
        createContainer("armcasedacct").statusCode(201);
        given().when().get("/armcasedacct?comp=list").then().statusCode(200)
            .body(containsString("<Name>live</Name>"));

        deleteAccount("armcasedacct");
        putArmChild("ArmCasedAcct/blobServices/default/containers/late").statusCode(404);
        putArmChild("ArmCasedAcct/queueServices/default/queues/late").statusCode(404);

        putAccount("armcasedacct").statusCode(200);
        given().when().get(ACCOUNTS + "ArmCasedAcct/blobServices/default/containers" + API)
            .then().statusCode(200).body("value.size()", equalTo(0));
        given().when().get(ACCOUNTS + "ArmCasedAcct/blobServices/default/containers/live" + API)
            .then().statusCode(404);
        deleteAccount("armcasedacct");
    }

    @Test
    void aResetOpensADeletedAccount() {
        putAccount("resetopenacct").statusCode(200);
        deleteAccount("resetopenacct");
        createContainer("resetopenacct").statusCode(404);

        given().post("/_floci/state/reset").then().statusCode(200);

        createContainer("resetopenacct").statusCode(201);
    }

    private static ValidatableResponse putAccount(String name) {
        return given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(ACCOUNTS + name + API).then();
    }

    private static ValidatableResponse putArmChild(String child) {
        return given().contentType("application/json").body("{}").when().put(ACCOUNTS + child + API).then();
    }

    private static void deleteAccount(String name) {
        given().when().delete(ACCOUNTS + name + API).then().statusCode(200);
    }

    private static ValidatableResponse createContainer(String account) {
        return given().when().put("/" + account + "/box?restype=container").then();
    }
}
