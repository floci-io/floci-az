package io.floci.az.services.keyvault;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasKey;
import static org.hamcrest.Matchers.matchesPattern;
import static org.hamcrest.Matchers.not;

/** {@code Secrets_CreateOrUpdate}, {@code Secrets_Get} and {@code Secrets_List} over the data plane's own secrets. */
@QuarkusTest
@DisplayName("Key Vault ARM: a vault's secrets")
class KeyVaultArmSecretsTest {

    private static final String API = "?api-version=2024-11-01";
    private static final String VAULT = "/subscriptions/test-sub-kv-secrets/resourceGroups/test-rg-kv-secrets"
        + "/providers/Microsoft.KeyVault/vaults/kv-arm-secrets";
    private static final String SECRET = VAULT + "/secrets/greeting";
    private static final String SECRET_URI = "https://kv-arm-secrets.vault.azure.net/secrets/greeting";
    private static final String DATA_PLANE = "/kv-arm-secrets-keyvault/";

    @BeforeEach
    void createVault() {
        given().post("/_floci/state/reset").then().statusCode(200);
        put(VAULT, "{\"location\": \"westus\", \"properties\": {}}").statusCode(201);
    }

    private static ValidatableResponse put(String path, String body) {
        return given().contentType("application/json").body(body).when().put(path + API).then();
    }

    private static ValidatableResponse get(String path) {
        return given().when().get(path + API).then();
    }

    private static ValidatableResponse dataPlane(String path) {
        return given().header("Authorization", "Bearer test").when().get(DATA_PLANE + path).then();
    }

    @Test
    void thePutAnswersWithTheSecretsUrisAndNotItsValue() {
        put(SECRET, "{\"properties\": {\"value\": \"hello\"}}")
            .statusCode(201)
            .body("id", equalTo(SECRET))
            .body("name", equalTo("greeting"))
            .body("type", equalTo("Microsoft.KeyVault/vaults/secrets"))
            .body("location", equalTo("westus"))
            .body("properties.attributes.enabled", equalTo(true))
            .body("properties.attributes", not(hasKey("recoveryLevel")))
            .body("properties.secretUri", equalTo(SECRET_URI))
            .body("properties.secretUriWithVersion", matchesPattern(SECRET_URI + "/[0-9a-f]{32}"))
            .body("properties", not(hasKey("value")));
    }

    @Test
    void theDataPlaneServesWhatThePutWrote() {
        put(SECRET, """
            {"tags": {"env": "test"},
             "properties": {"value": "hello", "contentType": "text/plain",
                            "attributes": {"enabled": null, "exp": 4102444800}}}
            """).statusCode(201);

        dataPlane("secrets/greeting").statusCode(200)
            .body("value", equalTo("hello"))
            .body("contentType", equalTo("text/plain"))
            .body("attributes.enabled", equalTo(true))
            .body("attributes.exp", equalTo(4102444800L))
            .body("tags.env", equalTo("test"));
    }

    @Test
    void aSecondPutWritesANewVersionAndKeepsTheFirst() {
        String first = put(SECRET, "{\"properties\": {\"value\": \"one\"}}").statusCode(201)
            .extract().path("properties.secretUriWithVersion");
        put(SECRET, "{\"properties\": {\"value\": \"two\"}}").statusCode(200)
            .body("properties.secretUriWithVersion", not(equalTo(first)));

        dataPlane("secrets/greeting").body("value", equalTo("two"));
        dataPlane("secrets/greeting/" + first.substring(first.lastIndexOf('/') + 1)).body("value", equalTo("one"));
    }

    @Test
    void getAndListShowTheDataPlanesSecretsWithoutTheirValues() {
        put(SECRET, "{\"properties\": {\"value\": \"hello\"}}").statusCode(201);
        given().header("Authorization", "Bearer test").contentType("application/json")
            .body("{\"value\": \"hidden\", \"attributes\": {\"enabled\": false}}")
            .when().put(DATA_PLANE + "secrets/disabled").then().statusCode(200);

        get(VAULT + "/secrets/disabled").statusCode(200)
            .body("properties.attributes.enabled", equalTo(false))
            .body("properties", not(hasKey("value")));
        get(VAULT + "/secrets").statusCode(200)
            .body("value.name", contains("disabled", "greeting"))
            .body("value[0].properties", not(hasKey("value")))
            .body("$", not(hasKey("nextLink")));

        String next = given().when().get(VAULT + "/secrets" + API + "&$top=1").then().statusCode(200)
            .body("value.name", contains("disabled"))
            .extract().path("nextLink");
        given().urlEncodingEnabled(false).when().get(next).then().statusCode(200)
            .body("value.name", contains("greeting"))
            .body("$", not(hasKey("nextLink")));
        for (String top : List.of("1000000000", "2147483647")) {
            given().when().get(VAULT + "/secrets" + API + "&$top=" + top).then().statusCode(200)
                .body("value.name", contains("disabled", "greeting"))
                .body("$", not(hasKey("nextLink")));
        }
        for (String top : List.of("0", "-1", "2147483648", "ten")) {
            given().when().get(VAULT + "/secrets" + API + "&$top=" + top).then().statusCode(400)
                .body("error.code", equalTo("BadRequest"));
        }
    }

    @Test
    void aMissingVaultOrSecretIsNotFoundAndNothingIsWritten() {
        String absent = VAULT.replace("kv-arm-secrets", "kv-arm-absent");

        put(absent + "/secrets/greeting", "{\"properties\": {\"value\": \"hello\"}}")
            .statusCode(404)
            .body("error.code", equalTo("ParentResourceNotFound"))
            .body("error.message", containsString("kv-arm-absent"));
        given().header("Authorization", "Bearer test").when().get("/kv-arm-absent-keyvault/secrets/greeting")
            .then().statusCode(404);
        get(SECRET).statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void aDeletedSecretKeepsItsNameUntilItIsRecovered() {
        put(SECRET, "{\"properties\": {\"value\": \"old\"}}").statusCode(201);
        given().header("Authorization", "Bearer test").when().delete(DATA_PLANE + "secrets/greeting")
            .then().statusCode(200);

        put(SECRET, "{\"properties\": {\"value\": \"new\"}}").statusCode(409)
            .body("error.code", equalTo("Conflict"));
        given().header("Authorization", "Bearer test").contentType("application/json").body("{\"value\": \"new\"}")
            .when().put(DATA_PLANE + "secrets/greeting").then().statusCode(409)
            .body("error.code", equalTo("Conflict"));

        given().header("Authorization", "Bearer test").when().post(DATA_PLANE + "deletedsecrets/greeting/recover")
            .then().statusCode(200);
        dataPlane("secrets/greeting").body("value", equalTo("old"));
        put(SECRET, "{\"properties\": {\"value\": \"new\"}}").statusCode(200);
    }

    @Test
    void aPutWithoutAValueIsRefused() {
        put(SECRET, "{\"properties\": {\"contentType\": \"text/plain\"}}")
            .statusCode(400)
            .body("error.code", equalTo("BadRequest"));

        dataPlane("secrets/greeting").statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"properties\": {\"value\": 1}}",
        "{\"properties\": {\"value\": \"new\", \"contentType\": {\"a\": \"b\"}}}",
        "{\"properties\": {\"value\": \"new\", \"contentType\": [\"text/plain\"]}}",
        "{\"properties\": {\"value\": \"new\", \"attributes\": \"enabled\"}}",
        "{\"properties\": {\"value\": \"new\", \"attributes\": {\"enabled\": \"false\"}}}",
        "{\"properties\": {\"value\": \"new\", \"attributes\": {\"exp\": \"2100-01-01\"}}}",
        "{\"properties\": {\"value\": \"new\"}, \"tags\": [\"env\"]}",
        "{\"properties\": {\"value\": \"new\"}, \"tags\": {\"env\": {\"a\": \"b\"}}}"})
    void anUpdateWithAMisshapenMemberIsRefusedAndKeepsTheSecret(String body) {
        String uri = put(SECRET, "{\"properties\": {\"value\": \"old\"}}").statusCode(201)
            .extract().path("properties.secretUriWithVersion");

        put(SECRET, body).statusCode(400).body("error.code", equalTo("BadRequest"));

        get(SECRET).body("properties.secretUriWithVersion", equalTo(uri));
        dataPlane("secrets/greeting").body("value", equalTo("old"));
    }
}
