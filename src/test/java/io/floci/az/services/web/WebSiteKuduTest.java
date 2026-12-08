package io.floci.az.services.web;

import io.floci.az.core.arm.ArmResourceId;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.endsWith;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.not;
import static org.hamcrest.Matchers.notNullValue;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@DisplayName("App Service: zip deploy through a site's Kudu host")
class WebSiteKuduTest {

    private static final String API = "?api-version=2024-11-01";
    private static final String SITE = "/subscriptions/sub-kudu/resourceGroups/rg/providers/Microsoft.Web/sites/kudusite";
    private static final String SCM_HOST = "kudusite.scm.azurewebsites.net";

    @InjectMock
    WebSiteRuntimeManager runtime;

    @Inject
    WebSitePackageStore packages;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static void putSite(String kind, String linuxFxVersion) {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"kind\":\"" + kind + "\",\"properties\":{\"siteConfig\":{"
                + "\"linuxFxVersion\":\"" + linuxFxVersion + "\"}}}")
            .when().put(SITE + API)
            .then().statusCode(200);
    }

    private static JsonPath credentials() {
        return given().when().post(SITE + "/config/publishingcredentials/list" + API)
            .then().statusCode(200).extract().jsonPath();
    }

    /** A request to the Kudu host with the site's own publishing credentials. */
    private static RequestSpecification kudu() {
        JsonPath credentials = credentials();
        return given().header("Host", SCM_HOST).auth().preemptive()
            .basic(credentials.getString("properties.publishingUserName"),
                credentials.getString("properties.publishingPassword"));
    }

    private static byte[] zip(String name, String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(bytes)) {
            zip.putArchiveEntry(new ZipArchiveEntry(name));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }

    @Test
    void aWebAppNamesItsKuduHost() {
        putSite("app,linux", "NODE|20-lts");

        given().when().get(SITE + API).then().statusCode(200)
            .body("properties.hostNameSslStates.find { it.hostType == 'Repository' }.name", equalTo(SCM_HOST))
            .body("properties.hostNameSslStates.find { it.hostType == 'Standard' }.name",
                equalTo("kudusite.azurewebsites.net"))
            .body("properties.enabledHostNames", hasItem(SCM_HOST));
    }

    /** azurerm's linux_web_app sends no kind: Azure reads such a site back as a web app, and Kudu deploys to it. */
    @Test
    void aSitePutWithoutAKindIsAWebAppThatKuduDeploysTo() throws Exception {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"properties\":{\"siteConfig\":{\"linuxFxVersion\":\"NODE|20-lts\"}}}")
            .when().put(SITE + API)
            .then().statusCode(200).body("kind", equalTo("app,linux"));

        kudu().body(zip("server.js", "x")).when().post("/api/zipdeploy").then().statusCode(200);
    }

    @Test
    void kuduRefusesARequestWithoutTheSitesCredentials() {
        putSite("app,linux", "NODE|20-lts");
        credentials();

        given().header("Host", SCM_HOST).when().get("/api/deployments")
            .then().statusCode(401).header("WWW-Authenticate", containsString("Basic"));
        given().header("Host", SCM_HOST).auth().preemptive().basic("$kudusite", "wrong")
            .when().get("/api/deployments").then().statusCode(401);
        given().header("Host", SCM_HOST).header("Authorization", "Basic !!!")
            .when().get("/api/deployments").then().statusCode(401);
    }

    @Test
    void theWarmupAndTheEmptyDeploymentListAnswer() {
        putSite("app,linux", "NODE|20-lts");

        kudu().when().get("/deployments?warmup=true").then().statusCode(200).body("$", hasSize(0));
        kudu().when().get("/api/deployments?warmup=true").then().statusCode(200).body("$", hasSize(0));
        kudu().when().get("/api/deployments/latest").then().statusCode(404);
    }

    @Test
    void anAsyncZipDeployRecordsASuccessfulActiveDeployment() throws Exception {
        putSite("app,linux", "NODE|20-lts");

        String location = kudu().contentType("application/zip").body(zip("server.js", "x"))
            .when().post("/api/zipdeploy?isAsync=true")
            .then().statusCode(202).header("Location", endsWith(SCM_HOST + "/api/deployments/latest"))
            .extract().header("Location");

        JsonPath latest = kudu().when().get("/api/deployments/latest").then().statusCode(200)
            .body("status", equalTo(4))
            .body("complete", equalTo(true))
            .body("active", equalTo(true))
            .body("deployer", equalTo("ZipDeploy"))
            .body("site_name", equalTo("kudusite"))
            .body("provisioningState", equalTo("Succeeded"))
            .extract().jsonPath();
        String id = latest.getString("id");
        kudu().when().get("/api/deployments/" + id).then().statusCode(200)
            .body("url", endsWith("/api/deployments/" + id));
        kudu().when().get("/api/deployments/" + id + "/log").then().statusCode(200)
            .body("[0].message", notNullValue());
        kudu().when().get("/api/deployments").then().statusCode(200).body("$", hasSize(1));
        assertNotEquals(null, location);
    }

    @Test
    void aOneDeployPublishSupersedesTheEarlierDeployment() throws Exception {
        putSite("app,linux", "NODE|20-lts");
        kudu().body(zip("a.js", "1")).when().post("/api/zipdeploy").then().statusCode(200);
        String first = kudu().when().get("/api/deployments/latest").then().extract().jsonPath().getString("id");

        kudu().body(zip("a.js", "2")).when().post("/api/publish?type=zip").then().statusCode(200);

        kudu().when().get("/api/deployments/latest").then().statusCode(200)
            .body("deployer", equalTo("OneDeploy")).body("active", equalTo(true)).body("id", not(equalTo(first)));
        kudu().when().get("/api/deployments/" + first).then().statusCode(200).body("active", equalTo(false));
        kudu().body(zip("a.js", "3")).when().post("/api/publish?type=war").then().statusCode(400);
    }

    @Test
    void aDeploymentKeepsThePackageItReplacedUntilTheNext() throws Exception {
        putSite("app,linux", "NODE|20-lts");
        ArmResourceId id = ArmResourceId.parse(SITE).orElseThrow();
        List<String> ids = new ArrayList<>();
        for (String content : List.of("1", "2", "3")) {
            kudu().body(zip("a.js", content)).when().post("/api/zipdeploy").then().statusCode(200);
            ids.add(kudu().when().get("/api/deployments/latest").then().extract().jsonPath().getString("id"));
        }
        kudu().body("not a zip").when().post("/api/zipdeploy").then().statusCode(400);

        assertFalse(packages.exists(id, ids.get(0)), "superseded twice");
        assertTrue(packages.exists(id, ids.get(1)), "the one the active deployment replaced");
        assertTrue(packages.exists(id, ids.get(2)), "the active one");
    }

    @Test
    void aBodyThatIsNotAZipFailsTheDeploymentAndKeepsTheActiveOne() throws Exception {
        putSite("app,linux", "NODE|20-lts");
        kudu().body(zip("a.js", "1")).when().post("/api/zipdeploy").then().statusCode(200);
        String good = kudu().when().get("/api/deployments/latest").then().extract().jsonPath().getString("id");

        kudu().body("not a zip").when().post("/api/zipdeploy").then().statusCode(400)
            .body("Message", containsString("not a zip"));

        kudu().when().get("/api/deployments/latest").then().statusCode(200)
            .body("status", equalTo(3)).body("active", equalTo(false));
        kudu().when().get("/api/deployments/" + good).then().statusCode(200).body("active", equalTo(true));
    }

    @Test
    void aBearerTokenIsAcceptedAndADisallowedScmPolicyRefusesBasicAuth() {
        putSite("app,linux", "NODE|20-lts");
        given().contentType("application/json").body("{\"properties\":{\"allow\":false}}")
            .when().put(SITE + "/basicPublishingCredentialsPolicies/scm" + API).then().statusCode(200);

        kudu().when().get("/api/deployments").then().statusCode(401);
        given().header("Host", SCM_HOST).header("Authorization", "Bearer any-token")
            .when().get("/api/deployments").then().statusCode(200);
    }

    @Test
    void aFunctionAppsPackageIsNotDeployedThroughKudu() throws Exception {
        putSite("functionapp,linux", "NODE|20");

        kudu().body(zip("a.js", "1")).when().post("/api/zipdeploy").then().statusCode(400)
            .body("Message", containsString("Functions data plane"));
    }

    @Test
    void theSiteHostServesThePlaceholderUntilAPackageIsDeployed() throws Exception {
        putSite("app,linux", "NODE|20-lts");

        given().header("Host", "kudusite.azurewebsites.net").when().get("/")
            .then().statusCode(200).body(containsString("waiting for your content"));

        kudu().body(zip("server.js", "x")).when().post("/api/zipdeploy").then().statusCode(200);

        // In mocked mode the deployed site is planned to run, so it answers the mocked page instead.
        given().header("Host", "kudusite.azurewebsites.net").when().get("/")
            .then().statusCode(503).body(containsString("mocked"));
    }

    @Test
    void deletingTheSiteForgetsItsDeployments() throws Exception {
        putSite("app,linux", "NODE|20-lts");
        kudu().body(zip("a.js", "1")).when().post("/api/zipdeploy").then().statusCode(200);

        given().when().delete(SITE + API).then().statusCode(200);
        given().header("Host", SCM_HOST).when().get("/api/deployments").then().statusCode(404);

        putSite("app,linux", "NODE|20-lts");
        kudu().when().get("/api/deployments").then().statusCode(200).body("$", hasSize(0));
    }

    @Test
    void aSiteThatRunsFromAPackageUrlRefusesADeploymentAsKuduDoes() throws Exception {
        given().contentType("application/json")
            .body("{\"location\":\"eastus\",\"kind\":\"app,linux\",\"properties\":{\"siteConfig\":{"
                + "\"linuxFxVersion\":\"NODE|20-lts\",\"appSettings\":[{\"name\":\"WEBSITE_RUN_FROM_PACKAGE\","
                + "\"value\":\"https://acct.blob.core.windows.net/pkgs/app.zip\"}]}}}")
            .when().put(SITE + API)
            .then().statusCode(200);

        kudu().body(zip("a.js", "1")).when().post("/api/zipdeploy").then().statusCode(409)
            .body(containsString("Run-From-Zip is set to a remote URL"));
        kudu().body(zip("a.js", "1")).when().post("/api/publish?type=zip").then().statusCode(409);
        kudu().when().get("/api/deployments").then().statusCode(200).body("$", hasSize(0));
    }

    @Test
    void anUnknownKuduPathAnswersNotFound() {
        putSite("app,linux", "NODE|20-lts");

        kudu().when().get("/api/vfs/site/wwwroot/").then().statusCode(404);
        kudu().when().get("/api/deployments/a/b/c").then().statusCode(404);
        kudu().when().put("/api/zipdeploy").then().statusCode(405);
    }
}
