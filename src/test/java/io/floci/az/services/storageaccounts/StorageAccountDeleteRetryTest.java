package io.floci.az.services.storageaccounts;

import io.floci.az.services.table.TableServiceHandler;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThanOrEqualTo;
import static org.mockito.Mockito.doThrow;

@QuarkusTest
class StorageAccountDeleteRetryTest {

    private static final String NAME = "retrydelacct";
    private static final String ACCOUNT = "/subscriptions/sub-delete-retry/resourceGroups/rg-delete-retry"
        + "/providers/Microsoft.Storage/storageAccounts/" + NAME;
    private static final String API = "?api-version=2023-01-01";

    @InjectSpy
    TableServiceHandler tables;

    @Test
    void aDeleteWhoseSweepFailsKeepsTheAccountSoARetrySweepsItsData() {
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
            .when().put(ACCOUNT + API).then().statusCode(200);
        given().when().put("/" + NAME + "/logs?restype=container").then().statusCode(201);
        given().when().put("/" + NAME + "-queue/jobs").then().statusCode(201);
        given().contentType("application/json").body("{\"TableName\":\"rows\"}")
            .when().post("/" + NAME + "-table/Tables").then().statusCode(201);

        doThrow(new IllegalStateException("table sweep failed")).doCallRealMethod().when(tables).deleteTables(NAME);

        given().when().delete(ACCOUNT + API).then().statusCode(greaterThanOrEqualTo(500));
        given().when().get(ACCOUNT + API).then().statusCode(200).body("name", equalTo(NAME));
        given().when().get("/" + NAME + "-table/Tables").then().statusCode(200).body("value.size()", equalTo(1));

        // The failed delete already swept the blobs and queues, so what is written before the retry would be left.
        given().when().put("/" + NAME + "/late?restype=container").then().statusCode(404)
            .header("x-ms-error-code", equalTo("ResourceNotFound"));
        given().when().put("/" + NAME + "-queue/late").then().statusCode(404)
            .header("x-ms-error-code", equalTo("ResourceNotFound"));

        given().when().delete(ACCOUNT + API).then().statusCode(200);

        given().when().get(ACCOUNT + API).then().statusCode(404);
        given().when().get("/" + NAME + "/logs?restype=container").then().statusCode(404);
        given().when().get("/" + NAME + "-queue/jobs?comp=metadata").then().statusCode(404);
        given().when().get("/" + NAME + "-table/Tables").then().statusCode(200).body("value.size()", equalTo(0));
    }
}
