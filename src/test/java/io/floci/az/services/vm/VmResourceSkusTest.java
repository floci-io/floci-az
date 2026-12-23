package io.floci.az.services.vm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * {@code ResourceSkus_List} at 2021-07-01, the version azurerm's no-downtime disk resize check calls. No SKU is listed,
 * which is what Azure answers for a location that offers none (probed 2026-12-13: {@code $filter=location eq 'nowhere'}
 * answered 200 {@code {"value":[]}}). Azure ignores a filter on any field but the location and answered the same list
 * for an api-version it does not publish, so neither changes the answer here.
 */
@QuarkusTest
class VmResourceSkusTest {

    private static final String SKUS = "/subscriptions/sub-skus/providers/Microsoft.Compute/skus";
    private static final String API = "2021-07-01";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static ValidatableResponse list(Map<String, String> query) {
        return given().queryParams(query).when().get(SKUS).then().log().ifValidationFails();
    }

    private static void assertEmpty(ValidatableResponse response) {
        response.statusCode(200)
            .contentType(containsString("application/json"))
            .body("value", empty())
            .body("$", aMapWithSize(1));
    }

    @Test
    void aLocationIsListedWithNoSkus() {
        assertEmpty(list(Map.of("api-version", API, "$filter", "location eq 'eastus'")));
        assertEmpty(list(Map.of("api-version", API, "$filter", "location eq 'East US'")));
    }

    @Test
    void theWholeListIsEmptyToo() {
        assertEmpty(list(Map.of("api-version", API)));
        assertEmpty(list(Map.of("api-version", API, "includeExtendedLocations", "true")));
    }

    @Test
    void aFilterOnAnotherFieldIsIgnored() {
        assertEmpty(list(Map.of("api-version", API, "$filter", "name eq 'Standard_B1s'")));
        assertEmpty(list(Map.of("api-version", API, "$filter", "resourceType eq 'virtualMachines'")));
    }

    @Test
    void anUnpublishedApiVersionAnswersTheSameList() {
        assertEmpty(list(Map.of("api-version", "2099-01-01", "$filter", "location eq 'eastus'")));
    }

    @Test
    void theListIsServedWithATrailingSlashAndInAnyCase() {
        given().queryParam("api-version", API).when().get(SKUS + "/").then().log().ifValidationFails()
            .statusCode(200).body("value", empty());
        given().queryParam("api-version", API).when()
            .get("/subscriptions/sub-skus/providers/Microsoft.Compute/SKUS").then().log().ifValidationFails()
            .statusCode(200).body("value", empty());
    }

    @Test
    void onlyTheSubscriptionsListIsServed() {
        given().queryParam("api-version", API).when()
            .get("/subscriptions/sub-skus/resourceGroups/rg/providers/Microsoft.Compute/skus")
            .then().log().ifValidationFails().statusCode(not(200));
        given().queryParam("api-version", API).contentType("application/json").body("{}").when().post(SKUS)
            .then().log().ifValidationFails().statusCode(not(200));
    }
}
