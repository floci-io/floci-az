package io.floci.az.services.sql;

import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * The Microsoft Entra administrator of an Azure SQL server: {@code administrators/ActiveDirectory},
 * {@code azureADOnlyAuthentications/Default}, and {@code properties.administrators} on the server, which is what
 * Resource Graph (and so a discovery function) reads.
 */
@QuarkusTest
@DisplayName("SqlHandler: Microsoft Entra administrator")
class SqlAdministratorTest {

    private static final String API = "?api-version=2023-08-01-preview";
    private static final String BASE = "/subscriptions/sub-admin/resourceGroups/rg-admin/providers/Microsoft.Sql";
    private static final String SERVER = BASE + "/servers/adminsrv";
    private static final String ADMIN = SERVER + "/administrators/ActiveDirectory";
    private static final String ADMIN_BODY = "{\"properties\":{\"administratorType\":\"ActiveDirectory\","
        + "\"login\":\"cloudops@contoso.local\",\"sid\":\"5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1\","
        + "\"tenantId\":\"e85b620e-b323-5687-accc-a6c05383e9b1\"}}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static void createServer(String extraProperties) {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"administratorLogin\":\"sqladmin\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\"" + extraProperties + "}}")
            .when().put(SERVER + API)
            .then().statusCode(201);
    }

    @Test
    @DisplayName("a server with no administrator reports none")
    void noAdministratorByDefault() {
        createServer("");
        given().when().get(ADMIN + API).then().statusCode(404);
        given().when().get(SERVER + "/administrators" + API)
            .then().statusCode(200).body("value", hasSize(0));
        given().when().get(SERVER + API)
            .then().statusCode(200).body("properties", not(hasKey("administrators")));
    }

    @Test
    @DisplayName("PUT, GET and list the administrator; the server reports it")
    void putGetListAndServer() {
        createServer("");
        given().contentType("application/json").body(ADMIN_BODY)
            .when().put(ADMIN + API)
            .then().statusCode(200)
            .body("name", equalTo("ActiveDirectory"))
            .body("type", equalTo("Microsoft.Sql/servers/administrators"))
            .body("id", equalTo(SERVER + "/administrators/ActiveDirectory"))
            .body("properties.login", equalTo("cloudops@contoso.local"));

        given().when().get(ADMIN + API)
            .then().statusCode(200)
            .body("properties.sid", equalTo("5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1"))
            .body("properties.tenantId", equalTo("e85b620e-b323-5687-accc-a6c05383e9b1"));

        given().when().get(SERVER + "/administrators" + API)
            .then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].properties.login", equalTo("cloudops@contoso.local"));

        given().when().get(SERVER + API)
            .then().statusCode(200)
            .body("properties.administrators.login", equalTo("cloudops@contoso.local"))
            .body("properties.administrators.administratorType", equalTo("ActiveDirectory"))
            .body("properties.administrators.azureADOnlyAuthentication", equalTo(false));
    }

    @Test
    @DisplayName("an administrator needs a login and a sid")
    void putNeedsLoginAndSid() {
        createServer("");
        given().contentType("application/json")
            .body("{\"properties\":{\"administratorType\":\"ActiveDirectory\",\"login\":\"x@contoso.local\"}}")
            .when().put(ADMIN + API)
            .then().statusCode(400);
        given().when().get(ADMIN + API).then().statusCode(404);
    }

    @Test
    @DisplayName("only ActiveDirectory names the administrator")
    void onlyActiveDirectoryIsTheName() {
        createServer("");
        given().contentType("application/json").body(ADMIN_BODY)
            .when().put(SERVER + "/administrators/other" + API)
            .then().statusCode(404);
    }

    @Test
    @DisplayName("DELETE removes the administrator, and answers 204 when there is none")
    void deleteRemovesIt() {
        createServer("");
        given().contentType("application/json").body(ADMIN_BODY).when().put(ADMIN + API).then().statusCode(200);

        given().when().delete(ADMIN + API).then().statusCode(204);
        given().when().get(ADMIN + API).then().statusCode(404);
        given().when().get(SERVER + API)
            .then().statusCode(200).body("properties", not(hasKey("administrators")));
        given().when().delete(ADMIN + API).then().statusCode(204);
    }

    @Test
    @DisplayName("azureADOnlyAuthentications/Default is false until set, and shows on the server")
    void azureAdOnlyAuthentication() {
        createServer("");
        given().when().get(SERVER + "/azureADOnlyAuthentications/Default" + API)
            .then().statusCode(200)
            .body("type", equalTo("Microsoft.Sql/servers/azureADOnlyAuthentications"))
            .body("properties.azureADOnlyAuthentication", equalTo(false));

        given().contentType("application/json").body(ADMIN_BODY).when().put(ADMIN + API).then().statusCode(200);
        given().contentType("application/json")
            .body("{\"properties\":{\"azureADOnlyAuthentication\":true}}")
            .when().put(SERVER + "/azureADOnlyAuthentications/Default" + API)
            .then().statusCode(200)
            .body("properties.azureADOnlyAuthentication", equalTo(true));

        given().when().get(SERVER + API)
            .then().statusCode(200)
            .body("properties.administrators.azureADOnlyAuthentication", equalTo(true));
    }

    @Test
    @DisplayName("a server created with properties.administrators holds it as the administrator")
    void createWithAdministrators() {
        createServer(",\"administrators\":{\"administratorType\":\"ActiveDirectory\","
            + "\"login\":\"cloudops@contoso.local\",\"sid\":\"5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1\","
            + "\"tenantId\":\"e85b620e-b323-5687-accc-a6c05383e9b1\",\"azureADOnlyAuthentication\":true}");

        given().when().get(SERVER + API)
            .then().statusCode(200)
            .body("properties.administrators.login", equalTo("cloudops@contoso.local"))
            .body("properties.administrators.azureADOnlyAuthentication", equalTo(true));
        given().when().get(ADMIN + API)
            .then().statusCode(200)
            .body("properties.sid", equalTo("5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1"));
        given().when().get(SERVER + "/azureADOnlyAuthentications/Default" + API)
            .then().statusCode(200).body("properties.azureADOnlyAuthentication", equalTo(true));
    }

    @Test
    @DisplayName("an Entra-only create without a login and password gets a generated login, which an update keeps")
    void entraOnlyCreateGeneratesTheLogin() {
        String body = "{\"location\":\"eastus\",\"properties\":{\"administrators\":{"
            + "\"login\":\"cloudops@contoso.local\",\"sid\":\"5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1\","
            + "\"azureADOnlyAuthentication\":true}}}";
        String login = given().contentType("application/json").body(body)
            .when().put(SERVER + API)
            .then().statusCode(201)
            .body("properties.administratorLogin", matchesPattern("CloudSA.+"))
            .body("properties", not(hasKey("administratorLoginPassword")))
            .extract().path("properties.administratorLogin");

        given().contentType("application/json").body(body)
            .when().put(SERVER + API)
            .then().statusCode(200)
            .body("properties.administratorLogin", equalTo(login));
    }

    @Test
    @DisplayName("a create without a login and password is refused unless it is Entra-only")
    void onlyAnEntraOnlyCreateGeneratesTheLogin() {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"administrators\":{"
                + "\"login\":\"cloudops@contoso.local\",\"sid\":\"5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1\","
                + "\"azureADOnlyAuthentication\":false}}}")
            .when().put(SERVER + API)
            .then().statusCode(400);
        given().when().get(SERVER + API).then().statusCode(404);
    }

    @Test
    @DisplayName("a server update ignores properties.administrators, as Azure documents")
    void updateIgnoresAdministrators() {
        createServer("");
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"administratorLogin\":\"sqladmin\","
                + "\"administrators\":{\"login\":\"x@contoso.local\",\"sid\":\"s\"}}}")
            .when().put(SERVER + API)
            .then().statusCode(200);
        given().when().get(ADMIN + API).then().statusCode(404);
    }

    private static void createServerRefused(String administrators) {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"administratorLogin\":\"sqladmin\","
                + "\"administratorLoginPassword\":\"FlociAz_Strong123!\",\"administrators\":" + administrators + "}}")
            .when().put(SERVER + API)
            .then().statusCode(400);
        given().when().get(SERVER + API).then().statusCode(404);
    }

    @Test
    @DisplayName("a server create with an incomplete administrator is refused and leaves nothing behind")
    void createRefusesAnIncompleteAdministrator() {
        createServerRefused("{\"login\":\"x@contoso.local\"}");
        createServerRefused("{\"sid\":\"5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1\"}");
        createServerRefused("{\"login\":\" \",\"sid\":\"5a6f6ffd-bef5-5366-9b4f-3d1464ef5ec1\"}");
    }

    @Test
    @DisplayName("an administrator type other than ActiveDirectory is refused on create and on PUT; omitted is fine")
    void unsupportedAdministratorType() {
        createServerRefused("{\"administratorType\":\"SqlLogin\",\"login\":\"x@contoso.local\",\"sid\":\"s\"}");

        createServer("");
        given().contentType("application/json")
            .body("{\"properties\":{\"administratorType\":\"Other\",\"login\":\"x@contoso.local\",\"sid\":\"s\"}}")
            .when().put(ADMIN + API).then().statusCode(400);
        given().when().get(ADMIN + API).then().statusCode(404);

        given().contentType("application/json")
            .body("{\"properties\":{\"administratorType\":\"activedirectory\",\"login\":\"x@contoso.local\","
                + "\"sid\":\"s\"}}")
            .when().put(ADMIN + API)
            .then().statusCode(200).body("properties.administratorType", equalTo("ActiveDirectory"));
    }

    @Test
    @DisplayName("an Entra-only PUT needs a boolean, and a refused one leaves the stored value alone")
    void azureAdOnlyAuthenticationNeedsABoolean() {
        createServer("");
        given().contentType("application/json").body(ADMIN_BODY).when().put(ADMIN + API).then().statusCode(200);
        String path = SERVER + "/azureADOnlyAuthentications/Default" + API;
        given().contentType("application/json").body("{\"properties\":{\"azureADOnlyAuthentication\":true}}")
            .when().put(path).then().statusCode(200);

        given().contentType("application/json").body("{\"properties\":{}}")
            .when().put(path).then().statusCode(400);
        given().contentType("application/json").body("{\"properties\":{\"azureADOnlyAuthentication\":\"yes\"}}")
            .when().put(path).then().statusCode(400);
        given().contentType("application/json").body("{}")
            .when().put(path).then().statusCode(400);

        given().when().get(path)
            .then().statusCode(200).body("properties.azureADOnlyAuthentication", equalTo(true));
    }

    @Test
    @DisplayName("a server create with a non-boolean Entra-only flag is refused and leaves nothing behind")
    void createRefusesANonBooleanEntraOnlyFlag() {
        createServerRefused("{\"login\":\"x@contoso.local\",\"sid\":\"s\",\"azureADOnlyAuthentication\":\"yes\"}");
    }

    @Test
    @DisplayName("DELETE azureADOnlyAuthentications/Default resets it to false and answers 204")
    void deletingEntraOnlyResetsIt() {
        createServer("");
        String path = SERVER + "/azureADOnlyAuthentications/Default" + API;
        given().contentType("application/json").body(ADMIN_BODY).when().put(ADMIN + API).then().statusCode(200);
        given().contentType("application/json").body("{\"properties\":{\"azureADOnlyAuthentication\":true}}")
            .when().put(path).then().statusCode(200);

        given().when().delete(path).then().statusCode(204);
        given().when().get(path)
            .then().statusCode(200).body("properties.azureADOnlyAuthentication", equalTo(false));
        given().when().delete(path).then().statusCode(204);
    }

    @Test
    @DisplayName("Entra-only cannot be switched on or off without an administrator")
    void entraOnlyNeedsAnAdministrator() {
        createServer("");
        given().contentType("application/json").body("{\"properties\":{\"azureADOnlyAuthentication\":true}}")
            .when().put(SERVER + "/azureADOnlyAuthentications/Default" + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidServerAADOnlyAuthNoAADAdminPropertyName"));
        given().contentType("application/json").body("{\"properties\":{\"azureADOnlyAuthentication\":false}}")
            .when().put(SERVER + "/azureADOnlyAuthentications/Default" + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidServerAADOnlyAuthNoAADAdminPropertyName"));
    }

    @Test
    @DisplayName("the administrator cannot be deleted while Entra-only is on, and can be once it is off")
    void administratorSurvivesWhileEntraOnly() {
        createServer("");
        String only = SERVER + "/azureADOnlyAuthentications/Default" + API;
        given().contentType("application/json").body(ADMIN_BODY).when().put(ADMIN + API).then().statusCode(200);
        given().contentType("application/json").body("{\"properties\":{\"azureADOnlyAuthentication\":true}}")
            .when().put(only).then().statusCode(200);

        given().when().delete(ADMIN + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidServerAzureADAdminDeleteOperation"));
        given().when().get(ADMIN + API).then().statusCode(200);

        given().when().delete(only).then().statusCode(204);
        given().when().delete(ADMIN + API).then().statusCode(204);
        given().when().get(only)
            .then().statusCode(200).body("properties.azureADOnlyAuthentication", equalTo(false));
    }
}
