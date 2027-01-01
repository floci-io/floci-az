package io.floci.az.services.containerapps;

import io.floci.az.testing.ContainerAppsContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Paths;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * API Management in front of a Container App that runs in a real container, scaled to zero until the gateway's first
 * request. The app's image is {@code registry:2}, which other tests need too and which answers HTTP on port 5000.
 */
@QuarkusTest
@TestProfile(ContainerAppsContainersProfile.class)
@DisplayName("API Management gateway to a Container App by its FQDN (Docker required)")
class ContainerAppGatewayBackendDockerTest {

    private static final String GROUP =
            "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-gwdocker";
    private static final String ENVIRONMENT = GROUP + "/providers/Microsoft.App/managedEnvironments/cae-gwdocker";
    private static final String APP = GROUP + "/providers/Microsoft.App/containerApps/gwdocker";
    private static final String APPS_API = "?api-version=2025-07-01";
    private static final String SERVICE = GROUP + "/providers/Microsoft.ApiManagement/service/gwdocker-apim";
    private static final String APIM_API = "?api-version=2024-05-01";

    /** Pure filesystem check, which is all that is safe before Quarkus is listening. */
    @BeforeAll
    static void checkDockerAvailable() {
        assumeTrue(Files.exists(Paths.get("/var/run/docker.sock")) || System.getenv("DOCKER_HOST") != null,
                "Docker socket not available, skipping the Container Apps gateway test");
    }

    @Test
    void theGatewayStartsAndReachesAnAppScaledToZero() {
        put(ENVIRONMENT + APPS_API, "{\"location\":\"eastus\",\"properties\":{}}");
        try {
            put(APP + APPS_API, """
                    {"location": "eastus", "properties": {
                      "environmentId": "%s",
                      "configuration": {"ingress": {"external": true, "targetPort": 5000}},
                      "template": {
                        "containers": [{"name": "web", "image": "registry:2"}],
                        "scale": {"minReplicas": 0, "maxReplicas": 1}
                      }
                    }}""".formatted(ENVIRONMENT));
            String fqdn = given().when().get(APP + APPS_API).then().statusCode(200)
                    .extract().path("properties.configuration.ingress.fqdn");
            put(SERVICE + APIM_API, """
                    {"location": "eastus", "properties": {"publisherEmail": "a@b.c", "publisherName": "unit"}}""");
            put(SERVICE + "/apis/web" + APIM_API, """
                    {"properties": {"displayName": "web", "path": "web", "serviceUrl": "https://%s"}}"""
                    .formatted(fqdn));

            given().when().get("/devstoreaccount1-apim/gwdocker-apim/web/v2/_catalog")
                    .then().statusCode(200)
                    .header("Docker-Distribution-Api-Version", equalTo("registry/2.0"))
                    .body("repositories.size()", is(0));
        } finally {
            given().when().delete(APP + APPS_API);
        }
    }

    private static void put(String path, String body) {
        given().contentType("application/json").body(body).when().put(path)
                .then().statusCode(anyOf(is(200), is(201)));
    }
}
