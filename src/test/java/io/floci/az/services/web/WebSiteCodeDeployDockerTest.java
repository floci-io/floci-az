package io.floci.az.services.web;

import io.floci.az.testing.AppServiceContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * App Service in real mode: a Node web app's package, zip deployed through its Kudu host or named by
 * {@code WEBSITE_RUN_FROM_PACKAGE}, runs in the stack's image and its host reaches it. Skipped when Docker is unavailable. Tests are ordered and share the site; the state reset
 * is in the first test, as the application is not yet serving in {@code @BeforeAll}.
 */
@QuarkusTest
@TestProfile(AppServiceContainersProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("App Service: code sites run their Kudu-deployed package in Docker (Docker required)")
class WebSiteCodeDeployDockerTest {

    private static final String API = "?api-version=2024-11-01";
    private static final String SITE =
        "/subscriptions/sub-code-docker/resourceGroups/rg/providers/Microsoft.Web/sites/nodesite";
    private static final String HOST = "nodesite.azurewebsites.net";
    private static final String SCM_HOST = "nodesite.scm.azurewebsites.net";

    /** Answers with its revision, the GREETING app setting, and the port it was told to listen on. */
    private static final String SERVER = """
        require('http').createServer((req, res) => {
          res.end('%s ' + process.env.GREETING + ' on ' + process.env.PORT);
        }).listen(process.env.PORT);
        """;

    private boolean dockerAvailable;

    @BeforeAll
    void checkDockerAvailable() {
        dockerAvailable = Files.exists(Paths.get("/var/run/docker.sock"))
            || System.getenv("DOCKER_HOST") != null;
        assumeTrue(dockerAvailable, "Docker socket not available: skipping real App Service tests");
    }

    @AfterAll
    void cleanup() {
        // Runs after a skip too, when the application never started serving.
        if (dockerAvailable) {
            given().delete(SITE + API);
        }
    }

    private static RequestSpecification kudu() {
        JsonPath credentials = given().when().post(SITE + "/config/publishingcredentials/list" + API)
            .then().statusCode(200).extract().jsonPath();
        return given().header("Host", SCM_HOST).auth().preemptive()
            .basic(credentials.getString("properties.publishingUserName"),
                credentials.getString("properties.publishingPassword"));
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                zip.putArchiveEntry(new ZipArchiveEntry(file.getKey()));
                zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                zip.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    @Test
    @Order(1)
    void aWebAppWithNothingDeployedAnswersThePlaceholder() {
        given().post("/_floci/state/reset").then().statusCode(200);
        given().contentType("application/json")
            .body("""
                {"location":"eastus","kind":"app,linux","properties":{"siteConfig":{"linuxFxVersion":"NODE|20-lts",
                  "appSettings":[{"name":"GREETING","value":"hello"}]}}}""")
            .when().put(SITE + API)
            .then().statusCode(200);

        given().header("Host", HOST).when().get("/")
            .then().statusCode(200).body(containsString("waiting for your content"));
    }

    @Test
    @Order(2)
    void aZipDeployedServerJsRunsOnTheSiteHost() throws Exception {
        kudu().body(zip(Map.of("server.js", SERVER.formatted("v1")))).when().post("/api/zipdeploy?isAsync=true")
            .then().statusCode(202);
        kudu().when().get("/api/deployments/latest").then().statusCode(200).body("status", equalTo(4));

        given().header("Host", HOST).when().get("/")
            .then().statusCode(200).body(equalTo("v1 hello on 8080"));
    }

    @Test
    @Order(3)
    void aNewDeploymentRestartsTheSiteWithItsStartScript() throws Exception {
        kudu().body(zip(Map.of(
                "package.json", "{\"name\":\"nodesite\",\"scripts\":{\"start\":\"node main.js\"}}",
                "main.js", SERVER.formatted("v2"))))
            .when().post("/api/publish?type=zip")
            .then().statusCode(200);

        given().header("Host", HOST).when().get("/")
            .then().statusCode(200).body(equalTo("v2 hello on 8080"));
    }

    @Test
    @Order(4)
    void deletingTheSiteTakesItsHostsAway() {
        given().when().delete(SITE + API).then().statusCode(200);

        given().header("Host", HOST).when().get("/").then().statusCode(404);
        given().header("Host", SCM_HOST).when().get("/api/deployments").then().statusCode(404);
    }

    private static final String PACKAGE_SITE =
        "/subscriptions/sub-code-docker/resourceGroups/rg/providers/Microsoft.Web/sites/pkgsite";
    private static final String PACKAGE_HOST = "pkgsite.azurewebsites.net";

    private static void uploadPackage(String revision) throws IOException {
        given().header("x-ms-blob-type", "BlockBlob").contentType("application/zip")
            .body(zip(Map.of("server.js", SERVER.formatted(revision))))
            .when().put("/devstoreaccount1/packages/pkgsite.zip")
            .then().statusCode(201);
    }

    /** The blob's production URL with a SAS, as azurerm writes it: read in-process, so it needs no DNS entry. */
    @Test
    @Order(5)
    void aSiteRunsTheZipItsRunFromPackageUrlNames() throws Exception {
        given().when().put("/devstoreaccount1/packages?restype=container").then().statusCode(201);
        uploadPackage("blob-v1");
        given().contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"siteConfig":{"linuxFxVersion":"NODE|20-lts",
                  "appSettings":[{"name":"GREETING","value":"hello"},{"name":"WEBSITE_RUN_FROM_PACKAGE",
                  "value":"https://devstoreaccount1.blob.core.windows.net/packages/pkgsite.zip"}]}}}""")
            .when().put(PACKAGE_SITE + API)
            .then().statusCode(200);

        given().header("Host", PACKAGE_HOST).when().get("/")
            .then().statusCode(200).body(equalTo("blob-v1 hello on 8080"));
    }

    @Test
    @Order(6)
    void aRestartFetchesThePackageAgain() throws Exception {
        uploadPackage("blob-v2");
        given().header("Host", PACKAGE_HOST).when().get("/")
            .then().statusCode(200).body(equalTo("blob-v1 hello on 8080"));

        given().when().post(PACKAGE_SITE + "/restart" + API).then().statusCode(200);

        given().header("Host", PACKAGE_HOST).when().get("/")
            .then().statusCode(200).body(equalTo("blob-v2 hello on 8080"));
    }

    @Test
    @Order(7)
    void aPackageUrlThatNamesNoBlobFailsTheStart() {
        given().contentType("application/json")
            .body("""
                {"location":"eastus","properties":{"siteConfig":{"linuxFxVersion":"NODE|20-lts",
                  "appSettings":[{"name":"WEBSITE_RUN_FROM_PACKAGE",
                  "value":"https://devstoreaccount1.blob.core.windows.net/packages/nosuch.zip?sig=secret"}]}}}""")
            .when().put(PACKAGE_SITE + API)
            .then().statusCode(200);

        given().header("Host", PACKAGE_HOST).when().get("/")
            .then().statusCode(503)
            .body(containsString("answered 404 BlobNotFound"))
            .body(not(containsString("secret")));

        given().when().delete(PACKAGE_SITE + API).then().statusCode(200);
    }
}
