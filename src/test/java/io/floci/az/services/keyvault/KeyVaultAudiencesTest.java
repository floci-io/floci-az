package io.floci.az.services.keyvault;

import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class KeyVaultAudiencesTest {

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
        assertTrue(KeyVaultAudiences.accepts(PUBLIC, false, "https://vault.azure.net"));
        assertTrue(KeyVaultAudiences.accepts(PUBLIC, false, "https://vault.azure.net/"));
        assertTrue(KeyVaultAudiences.accepts(PUBLIC, false, "HTTPS://VAULT.AZURE.NET"));
        assertTrue(KeyVaultAudiences.accepts(CHINA, true, "https://managedhsm.azure.cn/"));
    }

    @Test
    void aVaultAudienceIsNotAnHsmAudience() {
        assertFalse(KeyVaultAudiences.accepts(PUBLIC, true, "https://vault.azure.net"));
        assertFalse(KeyVaultAudiences.accepts(PUBLIC, false, "https://managedhsm.azure.net"));
    }

    @Test
    void theArmAudienceIsNotAccepted() {
        assertFalse(KeyVaultAudiences.accepts(PUBLIC, false, "https://management.azure.com/"));
        assertFalse(KeyVaultAudiences.accepts(PUBLIC, false, ""));
        assertFalse(KeyVaultAudiences.accepts(PUBLIC, false, null));
    }

    @Test
    void anotherCloudsVaultAudienceIsNotAccepted() {
        assertFalse(KeyVaultAudiences.accepts(CHINA, false, "https://vault.azure.net"));
    }
}
