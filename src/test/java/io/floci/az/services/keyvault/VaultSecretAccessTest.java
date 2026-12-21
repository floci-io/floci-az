package io.floci.az.services.keyvault;

import io.floci.az.core.auth.BearerClaims;
import io.floci.az.testing.StorageSigning;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;

@QuarkusTest
@TestProfile(VaultSecretAccessTest.Profile.class)
class VaultSecretAccessTest {
    public static class Profile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of("floci-az.services.authorization.vault-rbac", "true");
        }
    }

    private static final String SUB = "/subscriptions/00000000-0000-0000-0000-000000000001";
    private static final String VAULT = SUB + "/resourceGroups/lab/providers/Microsoft.KeyVault/vaults/";
    private static final String API = "?api-version=7.4";

    private String grant(String vault, String bearer, String role) {
        String path = VAULT + vault + "/providers/Microsoft.Authorization/roleAssignments/"
                + UUID.randomUUID() + "?api-version=2022-04-01";
        given().contentType("application/json").body(Map.of("properties", Map.of(
                "principalType", "ServicePrincipal", "principalId", BearerClaims.parse(bearer).oid(),
                "roleDefinitionId", SUB + "/providers/Microsoft.Authorization/roleDefinitions/" + role)))
                .put(path).then().statusCode(201);
        return path;
    }

    @Test
    void secretReadsRequireALiveGrantAndCorrectAudience() {
        given().post("/_admin/reset").then().statusCode(204);
        String bearer = "Bearer " + StorageSigning.tokenFor("https://vault.azure.net");
        for (String vault : new String[]{"vaultlab", "otherlab"}) {
            given().contentType("application/json").body(Map.of("location", "westeurope",
                    "properties", Map.of("tenantId", "00000000-0000-0000-0000-000000000002",
                            "sku", Map.of("family", "A", "name", "standard"), "enableRbacAuthorization", true)))
                    .put(VAULT + vault + "?api-version=2023-07-01").then().statusCode(201);
        }
        String path = "/vaultlab-keyvault/secrets/rpc";
        given().header("Authorization", "Bearer invalid").get(path + API).then().statusCode(401);
        given().header("Authorization", bearer).get(path + API).then().statusCode(403);
        String writer = grant("vaultlab", bearer, "b86a8fe4-44ce-4948-aee5-eccb2c155cd7");
        String id = given().header("Authorization", bearer).contentType("application/json")
                .body(Map.of("value", "sample")).put(path + API).then().statusCode(200).extract().path("id");
        given().delete(writer).then().statusCode(200);
        String version = path + id.substring(id.lastIndexOf('/')) + API;
        given().header("Authorization", bearer).get(version).then().statusCode(403).body("value", nullValue());
        grant("vaultlab", bearer, "4633458b-17de-408a-b874-0445c86b69e6");
        given().header("Authorization", bearer).get(version).then().statusCode(200).body("value", equalTo("sample"));
        given().header("Authorization", bearer).delete(path + API).then().statusCode(403);
        given().header("Authorization", bearer).get("/otherlab-keyvault/secrets" + API).then().statusCode(403);
        given().header("Authorization", "Bearer " + StorageSigning.tokenFor("https://storage.azure.com"))
                .get(path + API).then().statusCode(401);
    }
}
