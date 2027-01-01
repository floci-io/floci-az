package io.floci.az.services.containerapps;

import io.floci.az.testing.ContainerAppsContainersProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * A Container App whose image names an emulated registry by its login server, against a real Docker daemon that
 * cannot resolve {@code {name}.azurecr.io}.
 *
 * <p>The app's image is {@code registry:2} pushed under another name: the shared registry already needs it, and it
 * answers HTTP on port 5000. Skipped automatically when Docker is unavailable.
 */
@QuarkusTest
@TestProfile(ContainerAppsContainersProfile.class)
@DisplayName("Container Apps image from an emulated registry (Docker required)")
class ContainerAppsAcrImageDockerTest {

    private static final String GROUP = "/subscriptions/00000000-0000-0000-0000-000000000001/resourceGroups/rg-acrimg";
    private static final String REGISTRY =
            GROUP + "/providers/Microsoft.ContainerRegistry/registries/acrimgrepro?api-version=2025-04-01";
    private static final String ENVIRONMENT_ID = GROUP + "/providers/Microsoft.App/managedEnvironments/cae-acrimg";
    private static final String APP = GROUP + "/providers/Microsoft.App/containerApps/acrimg";
    private static final String APPS_API = "?api-version=2025-07-01";

    /** Pure filesystem check, which is all that is safe before Quarkus is listening. */
    @BeforeAll
    static void checkDockerAvailable() {
        assumeTrue(Files.exists(Paths.get("/var/run/docker.sock")) || System.getenv("DOCKER_HOST") != null,
                "Docker socket not available, skipping the Container Apps registry image test");
    }

    @Test
    void aReplicaStartsFromAnImagePushedToTheEmulatedRegistry() throws Exception {
        put(REGISTRY, "{\"location\":\"eastus\",\"sku\":{\"name\":\"Basic\"}}");
        awaitSucceeded(REGISTRY);
        int port = given().when().get(REGISTRY).then().statusCode(200).extract().path("properties.localPort");
        String pushed = "localhost:" + port + "/acrimgrepro/team/web:v1";
        docker("tag", "registry:2", pushed);
        try {
            docker("push", pushed);
        } finally {
            // Without the local tag, the replica can only start from what the registry holds.
            docker("rmi", pushed);
        }

        put(ENVIRONMENT_ID + APPS_API, "{\"location\":\"eastus\",\"properties\":{}}");
        try {
            put(APP + APPS_API, """
                    {
                      "location": "eastus",
                      "properties": {
                        "environmentId": "%s",
                        "configuration": {
                          "activeRevisionsMode": "Single",
                          "registries": [{"server": "acrimgrepro.azurecr.io", "identity": "system"}],
                          "ingress": {"external": true, "targetPort": 5000}
                        },
                        "template": {
                          "containers": [{"name": "web", "image": "acrimgrepro.azurecr.io/team/web:v1"}],
                          "scale": {"minReplicas": 1, "maxReplicas": 1}
                        }
                      }
                    }
                    """.formatted(ENVIRONMENT_ID));
            awaitSucceeded(APP + APPS_API);

            String fqdn = given().when().get(APP + APPS_API)
                    .then().statusCode(200)
                    .body("properties.template.containers[0].image", equalTo("acrimgrepro.azurecr.io/team/web:v1"))
                    .extract().path("properties.configuration.ingress.fqdn");
            given().header("Host", fqdn).when().get("/v2/").then().statusCode(200);
        } finally {
            given().when().delete(APP + APPS_API);
            docker("rmi", "-f", pushed);
        }
    }

    private static void put(String path, String body) {
        given().contentType("application/json").body(body).when().put(path)
                .then().statusCode(anyOf(is(200), is(201), is(202)));
    }

    private static void awaitSucceeded(String path) throws InterruptedException {
        long deadline = System.currentTimeMillis() + 90_000;
        String state = null;
        while (!"Succeeded".equals(state) && !"Failed".equals(state) && System.currentTimeMillis() < deadline) {
            state = given().when().get(path).path("properties.provisioningState");
            if (!"Succeeded".equals(state)) {
                Thread.sleep(200);
            }
        }
        assertEquals("Succeeded", state, path);
    }

    private static void docker(String verb, String... arguments) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(List.of("docker", verb));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        assertEquals(0, process.waitFor(), () -> command + ": " + output);
    }
}
