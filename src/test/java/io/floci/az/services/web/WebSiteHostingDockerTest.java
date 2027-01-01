package io.floci.az.services.web;

import io.floci.az.testing.AppServiceContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestMethodOrder;

import java.nio.file.Files;
import java.nio.file.Paths;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * App Service in real mode: a container site's image runs in Docker and its host reaches it. Skipped when Docker is
 * unavailable. {@code hashicorp/http-echo} answers every request with the text its command line names, so the
 * response shows which settings the running container was started with. Tests are ordered and share the site; the
 * state reset is in the first test, as the application is not yet serving in {@code @BeforeAll}.
 */
@QuarkusTest
@TestProfile(AppServiceContainersProfile.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@DisplayName("App Service: container sites run in Docker (Docker required)")
class WebSiteHostingDockerTest {

    private static final String API = "?api-version=2024-11-01";
    private static final String SITE =
        "/subscriptions/sub-host-docker/resourceGroups/rg/providers/Microsoft.Web/sites/echosite";
    private static final String HOST = "echosite.azurewebsites.net";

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

    private static void putSite(String text) {
        given().contentType("application/json")
            .body("""
                {"location":"eastus","kind":"app,linux,container","properties":{"siteConfig":{
                  "linuxFxVersion":"DOCKER|hashicorp/http-echo:latest",
                  "appCommandLine":"-listen=:5678 '-text=%s'",
                  "appSettings":[{"name":"WEBSITES_PORT","value":"5678"}]}}}""".formatted(text))
            .when().put(SITE + API)
            .then().statusCode(200);
    }

    @Test
    @Order(1)
    void theFirstRequestStartsTheSiteAndReachesIt() {
        given().post("/_floci/state/reset").then().statusCode(200);
        putSite("hello from echosite");

        given().header("Host", HOST)
            .when().get("/anything?x=1")
            .then().statusCode(200).body(containsString("hello from echosite"));
    }

    @Test
    @Order(2)
    void changedSettingsRestartTheSiteOnItsNextRequest() {
        putSite("second revision");

        given().header("Host", HOST)
            .when().get("/")
            .then().statusCode(200).body(containsString("second revision"));
    }

    @Test
    @Order(3)
    void disablingTheSiteStopsServingIt() {
        given().contentType("application/json")
            .body("""
                {"location":"eastus","kind":"app,linux,container","properties":{"enabled":false,"siteConfig":{
                  "linuxFxVersion":"DOCKER|hashicorp/http-echo:latest","appCommandLine":"-listen=:5678 -text=x"}}}""")
            .when().put(SITE + API)
            .then().statusCode(200).body("properties.enabled", equalTo(false));

        given().header("Host", HOST).when().get("/").then().statusCode(403);
    }

    @Test
    @Order(4)
    void deletingTheSiteTakesItsHostAway() {
        given().when().delete(SITE + API).then().statusCode(200);

        given().header("Host", HOST).when().get("/").then().statusCode(404);
    }
}
