package io.floci.az.services.vm;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/** {@code Microsoft.Compute/virtualMachines/extensions} at 2024-03-01, as {@link VmExtensions} serves it. */
@QuarkusTest
class VmExtensionsTest {

    private static final String SUB = "sub-vmext";
    private static final String RG = "rg-vmext";
    private static final String API = "?api-version=2024-03-01";
    private static final String VMS = "/subscriptions/" + SUB + "/resourceGroups/" + RG
        + "/providers/Microsoft.Compute/virtualMachines/";
    private static final String VM = VMS + "vm1";
    private static final String EXT = VM + "/extensions/script";

    /** The body azurerm 4.x sends for a CustomScript extension with every optional member set. */
    private static final String PROVIDER_BODY = """
        {
          "location": "westus2",
          "tags": {"env": "test"},
          "properties": {
            "publisher": "Microsoft.Azure.Extensions",
            "type": "CustomScript",
            "typeHandlerVersion": "2.1",
            "autoUpgradeMinorVersion": true,
            "enableAutomaticUpgrade": false,
            "suppressFailures": false,
            "settings": {"commandToExecute": "echo hello", "fileUris": ["https://example.com/a.sh"]},
            "protectedSettings": {"secret": "s3cret"},
            "provisionAfterExtensions": ["first"]
          }
        }
        """;

    private static final String MINIMAL_BODY = """
        {"properties": {"publisher": "Microsoft.Azure.Extensions", "type": "CustomScript", "typeHandlerVersion": "2.1"}}
        """;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        createVm(VM);
    }

    private static void createVm(String vm) {
        given().contentType(ContentType.JSON).body("{\"location\":\"westus2\",\"properties\":{}}")
            .when().put(vm + "?api-version=2024-11-01")
            .then().statusCode(201);
    }

    private static void put(String extension, String body, int status) {
        given().contentType(ContentType.JSON).body(body)
            .when().put(extension + API)
            .then().statusCode(status);
    }

    @Test
    void anExtensionUnderAMissingVmIsRefusedWithParentResourceNotFound() {
        String orphan = VMS + "nope/extensions/script";
        given().contentType(ContentType.JSON).body(MINIMAL_BODY)
            .when().put(orphan + API)
            .then().statusCode(404).body("error.code", equalTo("ParentResourceNotFound"))
            .body("error.message", containsString("/virtualMachines/nope"));
        given().when().get(orphan + API)
            .then().statusCode(404).body("error.code", equalTo("ParentResourceNotFound"));
        given().contentType(ContentType.JSON).body("{\"tags\":{}}")
            .when().patch(orphan + API)
            .then().statusCode(404).body("error.code", equalTo("ParentResourceNotFound"));
        given().when().delete(orphan + API)
            .then().statusCode(404).body("error.code", equalTo("ParentResourceNotFound"));
        given().when().get(VMS + "nope/extensions" + API)
            .then().statusCode(404).body("error.code", equalTo("ParentResourceNotFound"));
    }

    @Test
    void anUnknownExtensionOfAnExistingVmIsNotFound() {
        given().when().get(EXT + API)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void theProviderBodyRoundTripsWithoutItsProtectedSettings() {
        given().contentType(ContentType.JSON).body(PROVIDER_BODY)
            .when().put(EXT + API)
            .then().statusCode(201)
            .body("id", equalTo(EXT))
            .body("name", equalTo("script"))
            .body("type", equalTo("Microsoft.Compute/virtualMachines/extensions"))
            .body("location", equalTo("westus2"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties", not(hasKey("protectedSettings")));

        given().when().get(EXT + API)
            .then().statusCode(200)
            .body("tags.env", equalTo("test"))
            .body("properties.publisher", equalTo("Microsoft.Azure.Extensions"))
            .body("properties.type", equalTo("CustomScript"))
            .body("properties.typeHandlerVersion", equalTo("2.1"))
            .body("properties.autoUpgradeMinorVersion", equalTo(true))
            .body("properties.enableAutomaticUpgrade", equalTo(false))
            .body("properties.suppressFailures", equalTo(false))
            .body("properties.settings.commandToExecute", equalTo("echo hello"))
            .body("properties.settings.fileUris[0]", equalTo("https://example.com/a.sh"))
            .body("properties.provisionAfterExtensions", contains("first"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties", not(hasKey("protectedSettings")));
    }

    @Test
    void anExtensionSentWithoutALocationTakesTheVms() {
        put(EXT, MINIMAL_BODY, 201);
        given().when().get(EXT + API).then().statusCode(200).body("location", equalTo("westus2"));
    }

    @Test
    void aSecondPutReplacesTheExtensionAndAnswers200() {
        put(EXT, PROVIDER_BODY, 201);
        given().contentType(ContentType.JSON).body(MINIMAL_BODY)
            .when().put(EXT + API)
            .then().statusCode(200)
            .body("$", not(hasKey("tags")))
            .body("properties", not(hasKey("settings")))
            .body("properties", not(hasKey("autoUpgradeMinorVersion")));
    }

    @Test
    void theReadOnlyMembersAreTheEmulatorsOwn() {
        put(EXT, """
            {"properties": {"publisher": "p", "type": "t", "typeHandlerVersion": "1.0",
              "provisioningState": "Failed", "instanceView": {"name": "x"}}}
            """, 201);
        given().when().get(EXT + API)
            .then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties", not(hasKey("instanceView")));
    }

    @Test
    void aPatchMergesTheMembersItSendsAndReplacesTheTagsWhenItSendsThem() {
        put(EXT, PROVIDER_BODY, 201);
        given().contentType(ContentType.JSON).body("{\"properties\":{\"typeHandlerVersion\":\"2.2\"}}")
            .when().patch(EXT + API)
            .then().statusCode(200)
            .body("properties.typeHandlerVersion", equalTo("2.2"))
            .body("properties.publisher", equalTo("Microsoft.Azure.Extensions"))
            .body("properties.settings.commandToExecute", equalTo("echo hello"))
            .body("tags.env", equalTo("test"));
        given().contentType(ContentType.JSON).body("{\"tags\":{\"stage\":\"two\"}}")
            .when().patch(EXT + API)
            .then().statusCode(200)
            .body("tags", equalTo(Map.of("stage", "two")));
        given().contentType(ContentType.JSON).body("{\"tags\":{}}")
            .when().patch(EXT + API)
            .then().statusCode(200)
            .body("tags", anEmptyMap());
        given().when().get(EXT + API).then().statusCode(200)
            .body("properties.typeHandlerVersion", equalTo("2.2"))
            .body("location", equalTo("westus2"));
    }

    @Test
    void aPatchOfAMissingExtensionIsNotFound() {
        given().contentType(ContentType.JSON).body("{\"tags\":{}}")
            .when().patch(EXT + API)
            .then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
    }

    @Test
    void anInvalidPatchLeavesTheExtensionAsItWas() {
        put(EXT, PROVIDER_BODY, 201);
        given().contentType(ContentType.JSON)
            .body("{\"tags\":{\"x\":\"y\"},\"properties\":{\"typeHandlerVersion\":\"2.2\",\"suppressFailures\":\"no\"}}")
            .when().patch(EXT + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidRequestContent"));
        given().when().get(EXT + API).then().statusCode(200)
            .body("properties.typeHandlerVersion", equalTo("2.1"))
            .body("properties.suppressFailures", equalTo(false))
            .body("tags.env", equalTo("test"));
    }

    @Test
    void aPatchMayNotAddProtectedSettingsToAnExtensionReadingThemFromKeyVault() {
        put(EXT, """
            {"properties": {"publisher": "p", "type": "t", "typeHandlerVersion": "1.0",
              "protectedSettingsFromKeyVault": {"secretUrl": "https://kv.vault.azure.net/secrets/s/1",
                "sourceVault": {"id": "/subscriptions/s/resourceGroups/r/providers/Microsoft.KeyVault/vaults/kv"}}}}
            """, 201);
        given().contentType(ContentType.JSON).body("{\"properties\":{\"protectedSettings\":{\"a\":\"b\"}}}")
            .when().patch(EXT + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidParameter"));
        given().when().get(EXT + API).then().statusCode(200)
            .body("properties.protectedSettingsFromKeyVault.secretUrl", equalTo("https://kv.vault.azure.net/secrets/s/1"));
    }

    @Test
    void aPatchMayNotAddAKeyVaultReferenceToAnExtensionWithInlineProtectedSettings() {
        put(EXT, """
            {"properties": {"publisher": "p", "type": "t", "typeHandlerVersion": "1.0",
              "protectedSettings": {"script": "ZWNobyBoaQ=="}}}
            """, 201);
        String reference = """
            {"properties": {"protectedSettingsFromKeyVault": {"secretUrl": "https://kv.vault.azure.net/secrets/s/1",
              "sourceVault": {"id": "/subscriptions/s/resourceGroups/r/providers/Microsoft.KeyVault/vaults/kv"}}}}
            """;
        given().contentType(ContentType.JSON).body(reference)
            .when().patch(EXT + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidParameter"));
        given().when().get(EXT + API).then().statusCode(200)
            .body("properties", not(hasKey("protectedSettingsFromKeyVault")))
            .body("properties", not(hasKey("protectedSettings")))
            .body("$", not(hasKey("_inlineProtectedSettings")));
        given().when().get(VM + "/extensions" + API).then().statusCode(200)
            .body("value[0]", not(hasKey("_inlineProtectedSettings")));

        given().contentType(ContentType.JSON).body("{\"tags\":{\"env\":\"test\"}}")
            .when().patch(EXT + API)
            .then().statusCode(200).body("$", not(hasKey("_inlineProtectedSettings")));
        given().contentType(ContentType.JSON).body(reference)
            .when().patch(EXT + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidParameter"));

        put(EXT, """
            {"properties": {"publisher": "p", "type": "t", "typeHandlerVersion": "1.0",
              "protectedSettingsFromKeyVault": {"secretUrl": "https://kv.vault.azure.net/secrets/s/2",
                "sourceVault": {"id": "/subscriptions/s/resourceGroups/r/providers/Microsoft.KeyVault/vaults/kv"}}}}
            """, 200);
        given().contentType(ContentType.JSON).body("{\"properties\":{\"suppressFailures\":true}}")
            .when().patch(EXT + API)
            .then().statusCode(200)
            .body("properties.protectedSettingsFromKeyVault.secretUrl", equalTo("https://kv.vault.azure.net/secrets/s/2"));
    }

    @Test
    void theListHoldsOnlyTheVmsOwnExtensions() {
        createVm(VMS + "vm2");
        put(EXT, MINIMAL_BODY, 201);
        put(VM + "/extensions/second", MINIMAL_BODY, 201);
        put(VMS + "vm2/extensions/other", MINIMAL_BODY, 201);
        given().when().get(VM + "/extensions" + API)
            .then().statusCode(200)
            .body("value.name", containsInAnyOrder("script", "second"));
        given().when().get(VMS + "VM1/Extensions" + API)
            .then().statusCode(200)
            .body("value", hasSize(2));
    }

    @Test
    void namesCompareCaseInsensitivelyAndKeepTheirFirstSpelling() {
        put(EXT, MINIMAL_BODY, 201);
        put(VMS + "VM1/extensions/SCRIPT", MINIMAL_BODY, 200);
        given().when().get(VM + "/extensions/Script" + API)
            .then().statusCode(200).body("name", equalTo("script")).body("id", equalTo(EXT));
    }

    @Test
    void aDeleteAnswers200ThenNoContentOnceTheExtensionIsGone() {
        put(EXT, MINIMAL_BODY, 201);
        given().when().delete(EXT + API).then().statusCode(200);
        given().when().get(EXT + API).then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
        given().when().delete(EXT + API).then().statusCode(204);
    }

    @Test
    void deletingTheVmDeletesItsExtensions() {
        put(EXT, MINIMAL_BODY, 201);
        given().when().delete(VM + "?api-version=2024-11-01").then().statusCode(204);
        createVm(VM);
        given().when().get(EXT + API).then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
        given().when().get(VM + "/extensions" + API).then().statusCode(200).body("value", empty());
    }

    @Test
    void aBodyThatIsNotJsonIsRefused() {
        given().contentType(ContentType.JSON).body("{\"properties\":")
            .when().put(EXT + API)
            .then().statusCode(400).body("error.code", equalTo("InvalidRequestContent"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
        {"properties": []}                                                                  | InvalidRequestContent
        {"tags": "env"}                                                                     | InvalidRequestContent
        {"tags": {"env": 1}}                                                                | InvalidRequestContent
        {"location": 5}                                                                     | InvalidRequestContent
        {"properties": {"publisher": 5}}                                                    | InvalidRequestContent
        {"properties": {"type": true}}                                                      | InvalidRequestContent
        {"properties": {"typeHandlerVersion": 2.1}}                                         | InvalidRequestContent
        {"properties": {"forceUpdateTag": 1}}                                               | InvalidRequestContent
        {"properties": {"autoUpgradeMinorVersion": "true"}}                                 | InvalidRequestContent
        {"properties": {"enableAutomaticUpgrade": 1}}                                       | InvalidRequestContent
        {"properties": {"suppressFailures": "false"}}                                       | InvalidRequestContent
        {"properties": {"settings": "{}"}}                                                  | InvalidRequestContent
        {"properties": {"protectedSettings": ["a"]}}                                        | InvalidRequestContent
        {"properties": {"provisionAfterExtensions": "first"}}                               | InvalidRequestContent
        {"properties": {"provisionAfterExtensions": [1]}}                                   | InvalidRequestContent
        {"properties": {"protectedSettingsFromKeyVault": "ref"}}                            | InvalidRequestContent
        {"properties": {"protectedSettingsFromKeyVault": {"sourceVault": {"id": "v"}}}}     | InvalidParameter
        {"properties": {"protectedSettingsFromKeyVault": {"secretUrl": "u"}}}               | InvalidParameter
        {"properties": {"protectedSettingsFromKeyVault": {"secretUrl": "u", "sourceVault": {}}}} | InvalidParameter
        {"properties": {"protectedSettings": {}, "protectedSettingsFromKeyVault": {"secretUrl": "u", "sourceVault": {"id": "v"}}}} | InvalidParameter
        """)
    void aBodyNotShapedAsTheSpecDescribesIsRefused(String body, String code) {
        given().contentType(ContentType.JSON).body(body)
            .when().put(EXT + API)
            .then().statusCode(400).body("error.code", equalTo(code));
        given().when().get(EXT + API).then().statusCode(404);
    }

    @Test
    void anExtensionReadingItsProtectedSettingsFromKeyVaultKeepsTheReference() {
        put(EXT, """
            {"properties": {"publisher": "p", "type": "t", "typeHandlerVersion": "1.0",
              "protectedSettingsFromKeyVault": {"secretUrl": "https://kv.vault.azure.net/secrets/s/1",
                "sourceVault": {"id": "/subscriptions/s/resourceGroups/r/providers/Microsoft.KeyVault/vaults/kv"}}}}
            """, 201);
        given().when().get(EXT + API).then().statusCode(200)
            .body("properties.protectedSettingsFromKeyVault.sourceVault.id",
                endsWith("/providers/Microsoft.KeyVault/vaults/kv"));
    }

    @Test
    void theCollectionAnswersOnlyGet() {
        given().contentType(ContentType.JSON).body(MINIMAL_BODY)
            .when().put(VM + "/extensions" + API)
            .then().statusCode(405).body("error.code", equalTo("MethodNotAllowed"));
    }
}
