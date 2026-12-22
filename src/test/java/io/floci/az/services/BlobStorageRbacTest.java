package io.floci.az.services;

import io.floci.az.core.auth.BearerClaims;
import io.floci.az.testing.StorageSigning;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.az.testing.StorageSigning.accountSas;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
@TestProfile(BlobStorageRbacTest.Profile.class)
class BlobStorageRbacTest {
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.authorization.storage-rbac", "true",
                    "floci-az.parity-overrides.strict-storage-access", "true");
        }
    }

    private static final String SUB = "/subscriptions/00000000-0000-0000-0000-000000000001";
    private static final String ACCOUNT = SUB + "/resourceGroups/lab/providers/Microsoft.Storage/storageAccounts/rbaclab";
    private static final String HTTPS_SOURCE_ACCOUNT = "/subscriptions/00000000-0000-0000-0000-000000000001"
            + "/resourceGroups/lab/providers/Microsoft.Storage/storageAccounts/devstoreaccount1";
    private static final String API = "?api-version=2023-05-01";
    private static final String ROLE = SUB + "/providers/Microsoft.Authorization/roleDefinitions/"
            + "ba92f5b4-2d11-453d-a403-e96b0029c9fe";
    private String bearer;

    @BeforeEach
    void setup() {
        given().post("/_admin/reset").then().statusCode(204);
        bearer = "Bearer " + StorageSigning.tokenFor("https://storage.azure.com");
        given().contentType("application/json").body(Map.of("location", "westeurope",
                "kind", "StorageV2", "sku", Map.of("name", "Standard_LRS"),
                "properties", Map.of("supportsHttpsTrafficOnly", false)))
                .put(ACCOUNT + API).then().statusCode(200);
        for (String name : new String[]{"source", "target"}) {
            given().contentType("application/json").body("{\"properties\":{}}")
                    .put(ACCOUNT + "/blobServices/default/containers/" + name + API).then().statusCode(201);
        }
    }

    private String grant(String container) {
        String path = ACCOUNT + "/blobServices/default/containers/" + container
                + "/providers/Microsoft.Authorization/roleAssignments/" + UUID.randomUUID() + "?api-version=2022-04-01";
        given().contentType("application/json").body(Map.of("properties", Map.of(
                "principalType", "ServicePrincipal", "principalId", BearerClaims.parse(bearer).oid(),
                "roleDefinitionId", ROLE))).put(path).then().statusCode(201);
        return path;
    }

    @Test
    void sourceGrantMustStillExistAtCopyTime() {
        String assignment = grant("source");
        grant("target");
        given().header("Authorization", bearer).header("x-ms-blob-type", "BlockBlob")
                .body("sample").put("/rbaclab/source/a").then().statusCode(201);
        given().header("Authorization", bearer).header("x-ms-copy-source", "/rbaclab/source/a")
                .put("/rbaclab/target/b").then().statusCode(202);
        given().delete(assignment).then().statusCode(200);
        given().header("Authorization", bearer).header("x-ms-copy-source", "/rbaclab/source/a")
                .put("/rbaclab/target/c").then().statusCode(403)
                .header("x-ms-error-code", "AuthorizationPermissionMismatch");
        given().header("Authorization", bearer).get("/rbaclab/target/c").then().statusCode(404);
    }

    @Test
    void httpsSettingFollowsAccountUpdates() {
        grant("source");
        for (boolean enabled : new boolean[]{true, false}) {
            given().contentType("application/json")
                    .body(Map.of("properties", Map.of("supportsHttpsTrafficOnly", enabled)))
                    .patch(ACCOUNT + API).then().statusCode(200);
            given().header("Authorization", bearer).get("/rbaclab/source?restype=container")
                    .then().statusCode(enabled ? 400 : 200);
        }
    }

    @Test
    void synchronousCopyCanReadHttpSourceOnHttpsOnlyAccountButAsyncCopyCannot() {
        given().queryParams(accountSas("b", "co", "cw").query())
                .put("/devstoreaccount1/copy-source?restype=container").then().statusCode(201);
        given().queryParams(accountSas("b", "co", "cw").query()).header("x-ms-blob-type", "BlockBlob")
                .body("copy-source").put("/devstoreaccount1/copy-source/source.txt").then().statusCode(201);
        given().contentType("application/json")
                .body(Map.of("location", "eastus", "kind", "StorageV2", "sku", Map.of("name", "Standard_LRS"),
                        "properties", Map.of("supportsHttpsTrafficOnly", true)))
                .put(HTTPS_SOURCE_ACCOUNT + API).then().statusCode(200);

        grant("target");
        String source = "http://localhost/devstoreaccount1/copy-source/source.txt?"
                + query(accountSas("b", "o", "r").protocol("https").query());
        given().header("Authorization", bearer).header("x-ms-requires-sync", "true")
                .header("x-ms-copy-source", source).put("/rbaclab/target/sync-copy.txt").then().statusCode(202);
        given().header("Authorization", bearer).header("x-ms-copy-source", source)
                .put("/rbaclab/target/async-copy.txt").then().statusCode(400)
                .header("x-ms-error-code", "CannotVerifyCopySource");
    }

    private static String query(Map<String, String> parameters) {
        return parameters.entrySet().stream()
                .map(entry -> URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8) + "="
                        + URLEncoder.encode(entry.getValue(), StandardCharsets.UTF_8))
                .collect(Collectors.joining("&"));
    }
}
