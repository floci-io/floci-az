package io.floci.az.core;

import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The deprecated {@code /_admin} prefix: {@code /_admin/reset} and {@code /_admin/policy/evaluations} keep answering
 * as before and warn once per process, the removed {@code /_admin/accounts} stubs get the JSON 404, and
 * {@code /_floci/state/reset} does the same reset {@code /_admin/reset} does.
 */
@QuarkusTest
class LegacyAdminPathsTest {

    private static final String KEY = "/devstoreaccount1-appconfig/kv/legacy-admin-key?api-version=1.0";

    @Inject
    LegacyPathDeprecation deprecation;

    @ParameterizedTest
    @CsvSource({"/_floci/state/reset, 200", "/_admin/reset, 204"})
    void bothResetPathsClearState(String path, int status) {
        given().contentType("application/json").body("{\"value\": \"reset-me\"}")
            .when().put(KEY)
            .then().statusCode(200);

        given().when().post(path).then().statusCode(status);

        given().when().get(KEY).then().statusCode(404);
    }

    @Test
    void theDeprecatedPathsWarnOncePerProcessAndKeepAnswering() {
        given().when().post("/_admin/reset").then().statusCode(204);
        given().when().post("/_admin/reset").then().statusCode(204);
        given().when().get("/_admin/policy/evaluations").then().statusCode(200);

        assertTrue(deprecation.hasWarned("/_admin/reset"));
        assertTrue(deprecation.hasWarned("/_admin/policy/evaluations"));
        assertFalse(deprecation.warnOnce("/_admin/reset", "POST /_floci/state/reset"),
            "a path that already warned does not warn again");
    }

    @Test
    void theRemovedAccountsStubsAreAJsonNotFound() {
        given()
            .when().get("/_admin/accounts")
            .then()
            .statusCode(404)
            .contentType(containsString("application/json"))
            .body("error", is("NotFound"))
            .body("path", is("/_admin/accounts"));

        given()
            .when().delete("/_admin/accounts/devstoreaccount1")
            .then()
            .statusCode(404)
            .body("error", is("NotFound"))
            .body("path", is("/_admin/accounts/devstoreaccount1"));
    }
}
