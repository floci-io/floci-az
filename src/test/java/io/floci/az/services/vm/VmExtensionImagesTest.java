package io.floci.az.services.vm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/** Virtual Machine Extension Images, as Azure answered the same requests for eastus on 2026-12-23. */
@QuarkusTest
class VmExtensionImagesTest {

    private static final String PUBLISHERS =
        "/subscriptions/sub-images/providers/Microsoft.Compute/locations/eastus/publishers";
    private static final String TYPES = PUBLISHERS + "/Microsoft.Azure.Extensions/artifacttypes/vmextension/types";
    private static final String VERSIONS = TYPES + "/CustomScript/versions";
    private static final String IDS = "/Subscriptions/sub-images/Providers/Microsoft.Compute/Locations/eastus/Publishers";
    private static final String ODATA =
        "An error occurred while evaluating OData query. Verify that OData query syntax is valid.";

    @Test
    void theFourReadsTheCliChainsReachAVersion() {
        get(PUBLISHERS).statusCode(200)
            .body("find { it.name == 'Microsoft.Azure.Extensions' }", equalTo(Map.of("location", "eastus",
                "name", "Microsoft.Azure.Extensions", "id", IDS + "/Microsoft.Azure.Extensions")));
        String typesId = IDS + "/Microsoft.Azure.Extensions/ArtifactTypes/VMExtension/Types/";
        get(TYPES).statusCode(200)
            .body("name", equalTo(List.of("CustomScript", "DockerExtension", "FixEmulatedIO", "FixLinuxDiagnostic",
                "GuestActionForLinux", "GuestActionForWindows", "LinuxAsm")))
            .body("[0]", equalTo(Map.of("location", "eastus", "name", "CustomScript", "id", typesId + "CustomScript")));
        get(VERSIONS).statusCode(200)
            .body("name", equalTo(List.of("2.0.7", "2.1.1", "2.1.10", "2.1.13", "2.1.19", "2.1.2", "2.1.3", "2.1.6",
                "2.1.7")))
            .body("[0].id", equalTo(typesId + "CustomScript/Versions/2.0.7"));
        get(VERSIONS + "/2.1.7").statusCode(200)
            .body("$", aMapWithSize(4))
            .body("id", equalTo(typesId + "CustomScript/Versions/2.1.7"))
            .body("location", equalTo("eastus"))
            .body("name", equalTo("2.1.7"))
            .body("properties.operatingSystem", equalTo("Linux"))
            .body("properties.architecture", equalTo(List.of("x64", "arm64")))
            .body("properties.deprecationStatus.extensionState", equalTo("Active"));
        get(VERSIONS + "/2.0.7").body("properties.architecture", equalTo(List.of("x64")));
    }

    @Test
    void namesMatchInAnyCasingAndTheIdRepeatsTheRequest() {
        get("/subscriptions/sub-images/providers/microsoft.compute/Locations/EASTUS/Publishers"
            + "/microsoft.azure.extensions/ArtifactTypes/VMExtension/Types/customscript/Versions/2.1.7").statusCode(200)
            .body("location", equalTo("eastus"))
            .body("id", equalTo(IDS + "/microsoft.azure.extensions/ArtifactTypes/VMExtension/Types/customscript"
                + "/Versions/2.1.7"));
    }

    @Test
    void aTypeWithNoVersionsListsNone() {
        get(PUBLISHERS + "/Microsoft.Azure.KeyVault/artifacttypes/vmextension/types/KeyVaultForPaaS/versions")
            .statusCode(200).body("$", empty());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "/Nope.Nope/artifacttypes/vmextension/types              | Publisher: Nope.Nope was not found.",
        "/Nope.Nope/artifacttypes/vmextension/types/X/versions   | Publisher: Nope.Nope was not found.",
        "/Microsoft.Azure.Extensions/artifacttypes/vmextension/types/Nope/versions | Artifact: extension.typename was not found.",
        "/Microsoft.Azure.Extensions/artifacttypes/vmextension/types/Nope/versions/1.0 | Artifact: VMExtension was not found.",
        "/Microsoft.Azure.Extensions/artifacttypes/vmextension/types/CustomScript/versions/latest | Artifact: VMExtension was not found."})
    void anUnknownNameIsNotFound(String path, String message) {
        get(PUBLISHERS + path).statusCode(404)
            .body("error", equalTo(Map.of("code", "NotFound", "message", message)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "/artifacttypes", "/artifacttypes/nope/types",
        "/artifacttypes/vmextension/types/CustomScript"})
    void aPathAzureDoesNotServeIsAnInvalidUrl(String path) {
        get(PUBLISHERS + "/Microsoft.Azure.Extensions" + path).statusCode(400)
            .body("error", equalTo(Map.of("innererror", Map.of("internalErrorCode", "RequestUrlInvalid"),
                "code", "BadRequest", "message", "The request URL is not valid.")));
    }

    @Test
    void vmImagesAreStillReportedAsUnsupported() {
        get(PUBLISHERS + "/Canonical/artifacttypes/vmimage/offers").statusCode(404)
            .body("error.message", startsWith("Unsupported Microsoft.Compute path"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
        "-                          | -         | 2  | 2.0.7,2.1.1",
        "-                          | -         | 0  | ''",
        "-                          | -         | -1 | ''",
        "-                          | name desc | 3  | 2.1.7,2.1.6,2.1.3",
        "-                          | name      | 1  | 2.0.7",
        "startswith(name,'2.1.1')   | -         | -  | 2.1.1,2.1.10,2.1.13,2.1.19",
        "startswith(name,'2.1')     | -         | 1  | 2.1.1",
        "name eq '2.1.7'            | -         | -  | 2.1.7"})
    void versionsApplyFilterOrderAndTop(String filter, String order, String top, String expected) {
        versions(filter, order, top).statusCode(200)
            .body("name", equalTo(expected.isEmpty() ? List.of() : List.of(expected.split(","))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
        "nope                     | -    | -", "startswith(Name,'2.1.1') | -    | -", "-                        | nope | -",
        "-                        | -    | abc"})
    void aMalformedQueryIsRefused(String filter, String order, String top) {
        versions(filter, order, top).statusCode(400)
            .body("error.code", equalTo("BadRequest")).body("error.message", equalTo(ODATA));
    }

    @Test
    void typesAndPublishersIgnoreTop() {
        get(TYPES + "?$top=1").body("$", hasSize(7));
        get(PUBLISHERS + "?$top=1").body("$", hasSize(greaterThan(1)));
    }

    private static ValidatableResponse versions(String filter, String order, String top) {
        var request = given().queryParam("api-version", "2024-11-01");
        if (filter != null) {
            request.queryParam("$filter", filter);
        }
        if (order != null) {
            request.queryParam("$orderby", order);
        }
        if (top != null) {
            request.queryParam("$top", top);
        }
        return request.get(VERSIONS).then();
    }

    private static ValidatableResponse get(String path) {
        return given().queryParam("api-version", "2024-11-01").get(path).then();
    }
}
