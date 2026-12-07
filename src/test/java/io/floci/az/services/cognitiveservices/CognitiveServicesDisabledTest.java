package io.floci.az.services.cognitiveservices;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

/** {@code floci-az.services.cognitive-services.enabled=false} stops the ARM lane serving Microsoft.CognitiveServices. */
@QuarkusTest
@TestProfile(CognitiveServicesDisabledTest.DisabledProfile.class)
@DisplayName("Cognitive Services disabled: its ARM types are not served")
class CognitiveServicesDisabledTest {

    public static class DisabledProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.cognitive-services.enabled", "false");
        }
    }

    private static final String API = "?api-version=2026-03-01";
    private static final String ACCOUNT = "/subscriptions/sub-csoff/resourceGroups/rg-csoff/providers/"
        + "Microsoft.CognitiveServices/accounts/off";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void aPutOfAnAccountAnswersNotFound() {
        given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"kind\":\"OpenAI\",\"sku\":{\"name\":\"S0\"},\"properties\":{}}")
            .when().put(ACCOUNT + API)
            .then().statusCode(404)
            .body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void theDeletedAccountsListAnswersNotFound() {
        given().when().get("/subscriptions/sub-csoff/providers/Microsoft.CognitiveServices/deletedAccounts" + API)
            .then().statusCode(404);
    }
}
