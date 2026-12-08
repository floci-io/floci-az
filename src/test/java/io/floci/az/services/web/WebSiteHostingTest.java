package io.floci.az.services.web;

import io.floci.az.core.arm.ArmResourceId;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@QuarkusTest
@DisplayName("App Service: container sites on their defaultHostName (mocked mode)")
class WebSiteHostingTest {

    private static final String API = "?api-version=2024-11-01";
    private static final String SITE =
        "/subscriptions/sub-host/resourceGroups/rg/providers/Microsoft.Web/sites/hostedsite";

    @InjectMock
    WebSiteRuntimeManager runtime;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static void putContainerSite() {
        given().contentType("application/json")
            .body("""
                {"location":"eastus","kind":"app,linux,container","properties":{"siteConfig":{
                  "linuxFxVersion":"DOCKER|nginx:1.27","appCommandLine":"nginx -g 'daemon off;'",
                  "appSettings":[{"name":"WEBSITES_PORT","value":"80"}]}}}""")
            .when().put(SITE + API)
            .then().statusCode(200)
            .body("properties.defaultHostName", equalTo("hostedsite.azurewebsites.net"))
            .body("properties.siteConfig.linuxFxVersion", equalTo("DOCKER|nginx:1.27"));
    }

    @Test
    void aContainerSiteIsCreatedWithoutAFunctionApp() {
        putContainerSite();

        given().when().get("/devstoreaccount1-functions/admin/apps/hostedsite").then().statusCode(404);
    }

    @Test
    void theSiteHostAnswersInMockedModeWithoutStartingAContainer() {
        putContainerSite();

        given().header("Host", "hostedsite.azurewebsites.net")
            .when().get("/")
            .then().statusCode(503).body(containsString("mocked"));
        given().header("Host", "HostedSite.azurewebsites.localhost")
            .when().get("/index.html")
            .then().statusCode(503).body(containsString("mocked"));
        verify(runtime, never()).endpoint(any(), any());
    }

    @Test
    void restartingTheSiteStopsItsContainerForItsNextRequest() {
        putContainerSite();

        given().when().post(SITE + "/restart" + API).then().statusCode(200);

        verify(runtime).stop(ArmResourceId.parse(SITE).orElseThrow());
        given().when().post(SITE.replace("hostedsite", "nosuchsite") + "/restart" + API).then().statusCode(404);
        given().when().get(SITE + "/restart" + API).then().statusCode(405);
    }

    @Test
    void aHostNamingNoSiteAnswersNotFound() {
        given().header("Host", "nosuchsite.azurewebsites.net")
            .when().get("/")
            .then().statusCode(404).body(containsString("404 Web Site not found."));
    }

    @Test
    void deletingTheSiteStopsItsContainerAndItsHost() {
        putContainerSite();

        given().when().delete(SITE + API).then().statusCode(200);

        verify(runtime).stop(ArmResourceId.parse(SITE).orElseThrow());
        given().header("Host", "hostedsite.azurewebsites.net")
            .when().get("/")
            .then().statusCode(404);
    }
}
