package io.floci.az.services.keyvault;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyVaultAudiencesTest {

    private static final AzureRequest PATH_STYLE = request("localhost:4577");
    private static final CloudProfile PUBLIC = CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD);
    private static final CloudProfile US_GOVERNMENT = CloudCatalog.forName("AzureUSGovernment").orElseThrow();
    private static final CloudProfile CHINA = CloudCatalog.forName("AzureChinaCloud").orElseThrow();

    @Test
    void thePublicVaultResourceIsVaultAzureNet() {
        assertEquals("https://vault.azure.net", KeyVaultAudiences.resource(PUBLIC, false));
    }

    @Test
    void theManagedHsmResourceIsManagedHsmAzureNet() {
        assertEquals("https://managedhsm.azure.net", KeyVaultAudiences.resource(PUBLIC, true));
    }

    @Test
    void eachSovereignCloudNamesItsOwnResource() {
        assertEquals("https://vault.usgovcloudapi.net", KeyVaultAudiences.resource(US_GOVERNMENT, false));
        assertEquals("https://managedhsm.usgovcloudapi.net", KeyVaultAudiences.resource(US_GOVERNMENT, true));
        assertEquals("https://vault.azure.cn", KeyVaultAudiences.resource(CHINA, false));
        assertEquals("https://managedhsm.azure.cn", KeyVaultAudiences.resource(CHINA, true));
    }

    @Test
    void aTrailingSlashAndAnyCaseAreAccepted() {
        assertTrue(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, "https://vault.azure.net"));
        assertTrue(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, "https://vault.azure.net/"));
        assertTrue(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, "HTTPS://VAULT.AZURE.NET"));
        assertTrue(KeyVaultAudiences.accepts(PATH_STYLE, CHINA, true, "https://managedhsm.azure.cn/"));
    }

    @Test
    void aVaultAudienceIsNotAnHsmAudience() {
        assertFalse(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, true, "https://vault.azure.net"));
        assertFalse(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, "https://managedhsm.azure.net"));
    }

    @Test
    void theArmAudienceIsNotAccepted() {
        assertFalse(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, "https://management.azure.com/"));
        assertFalse(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, ""));
        assertFalse(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, null));
    }

    @Test
    void anotherCloudsVaultAudienceIsNotAccepted() {
        assertFalse(KeyVaultAudiences.accepts(PATH_STYLE, CHINA, false, "https://vault.azure.net"));
    }

    @Test
    void aVaultOnAnEmulatorHostNamesTheParentOfThatHost() {
        assertEquals("https://vault.localhost:4577", challenge("kv.vault.localhost:4577", false));
        assertEquals("https://vault.localhost", challenge("KV.Vault.localhost", false));
        assertEquals("https://managedhsm.localhost.floci.io:4577",
                challenge("hsm.managedhsm.localhost.floci.io:4577", true));
    }

    @Test
    void everyOtherHostNamesTheCloudsResource() {
        assertEquals("https://vault.azure.net", challenge("localhost:4577", false));
        assertEquals("https://vault.azure.net", challenge("vault.localhost:4577", false));
        assertEquals("https://vault.azure.net", challenge("kv.vault.azure.net:4577", false));
        assertEquals("https://managedhsm.azure.net", challenge("hsm.managedhsm.azure.net:4577", true));
        assertEquals("https://vault.azure.net", challenge(null, false));
    }

    @Test
    void aVaultOnAnEmulatorHostAcceptsItsOwnAndTheCloudsAudience() {
        AzureRequest request = request("kv.vault.localhost:4577");

        assertTrue(KeyVaultAudiences.accepts(request, PUBLIC, false, "https://vault.localhost:4577"));
        assertTrue(KeyVaultAudiences.accepts(request, PUBLIC, false, "https://vault.azure.net"));
        assertFalse(KeyVaultAudiences.accepts(request, PUBLIC, false, "https://managedhsm.localhost:4577"));
        assertFalse(KeyVaultAudiences.accepts(PATH_STYLE, PUBLIC, false, "https://vault.localhost:4577"));
    }

    private static String challenge(String authority, boolean hsm) {
        return KeyVaultAudiences.challengeResource(request(authority), PUBLIC, hsm);
    }

    private static AzureRequest request(String authority) {
        return new AzureRequest("GET", "kv", "keyvault", "secrets", null, null, Map.of(), Map.of(), null, true,
                null, null, "secrets", null, authority);
    }
}
