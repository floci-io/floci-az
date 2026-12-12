package io.floci.az.core.auth;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.cloud.ScopeContext;
import io.floci.az.core.cloud.ScopeSource;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@DisplayName("StorageAudiences: Bearer audiences of a storage service per cloud")
class StorageAudiencesTest {

    private static final CloudProfile PUBLIC = CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD);
    private static final CloudProfile US_GOV = CloudCatalog.forName("AzureUSGovernment").orElseThrow();
    private static final CloudProfile CHINA = CloudCatalog.forName("AzureChinaCloud").orElseThrow();

    @Test
    void publicCloudKeepsTheAudiencesItAlwaysAccepted() {
        assertEquals(Set.of("https://storage.azure.com", "https://storage.azure.com/",
                "https://acct.queue.core.windows.net", "https://acct.queue.core.windows.net/"),
            StorageAudiences.of(PUBLIC, "acct", CloudSuffix.QUEUE));
        assertEquals(Set.of("https://storage.azure.com", "https://storage.azure.com/",
                "https://acct.table.core.windows.net", "https://acct.table.core.windows.net/"),
            StorageAudiences.of(PUBLIC, "acct", CloudSuffix.TABLE));
        assertEquals(Set.of("https://storage.azure.com", "https://storage.azure.com/",
                "https://acct.blob.core.windows.net", "https://acct.blob.core.windows.net/",
                "https://acct.dfs.core.windows.net", "https://acct.dfs.core.windows.net/"),
            StorageAudiences.of(PUBLIC, "acct", CloudSuffix.BLOB, CloudSuffix.DFS));
    }

    @Test
    void chinaCloudUsesItsOwnSuffixes() {
        assertEquals(Set.of("https://storage.azure.com", "https://storage.azure.com/",
                "https://acct.blob.core.chinacloudapi.cn", "https://acct.blob.core.chinacloudapi.cn/",
                "https://acct.dfs.core.chinacloudapi.cn", "https://acct.dfs.core.chinacloudapi.cn/"),
            StorageAudiences.of(CHINA, "acct", CloudSuffix.BLOB, CloudSuffix.DFS));
    }

    @Test
    void usGovernmentCloudUsesItsOwnSuffixes() {
        Set<String> audiences = StorageAudiences.of(US_GOV, "acct", CloudSuffix.QUEUE);

        assertTrue(audiences.contains("https://acct.queue.core.usgovcloudapi.net"));
        assertTrue(audiences.contains("https://acct.queue.core.usgovcloudapi.net/"));
        assertFalse(audiences.contains("https://acct.queue.core.windows.net"));
    }

    @Test
    void anotherCloudsAccountEndpointIsRefused() {
        assertFalse(StorageAudiences.of(PUBLIC, "acct", CloudSuffix.BLOB)
            .contains("https://acct.blob.core.chinacloudapi.cn"));
        assertFalse(StorageAudiences.of(CHINA, "acct", CloudSuffix.BLOB)
            .contains("https://acct.blob.core.windows.net"));
    }

    @Test
    void onlyTheNamedServicesAreAccepted() {
        Set<String> audiences = StorageAudiences.of(PUBLIC, "acct", CloudSuffix.QUEUE);

        assertFalse(audiences.contains("https://acct.blob.core.windows.net"));
        assertFalse(audiences.contains("https://acct.table.core.windows.net"));
    }

    @Test
    void theAccountIsLowercasedAndANullAccountIsEmpty() {
        assertTrue(StorageAudiences.of(PUBLIC, "MyAcct", CloudSuffix.TABLE)
            .contains("https://myacct.table.core.windows.net"));
        assertTrue(StorageAudiences.of(PUBLIC, null, CloudSuffix.TABLE)
            .contains("https://.table.core.windows.net"));
    }

    @Test
    void theComparisonIsExact() {
        Set<String> audiences = StorageAudiences.of(PUBLIC, "acct", CloudSuffix.QUEUE);

        assertFalse(audiences.contains("https://STORAGE.azure.com"));
        assertFalse(audiences.contains("https://acct.queue.core.windows.net//"));
    }

    @Test
    void aRequestUsesItsResolvedCloud() {
        AzureRequest request = request("acct").withScope(
            new ScopeContext(CHINA, null, null, null, null, ScopeSource.HOST_SUFFIX));

        Set<String> audiences = StorageAudiences.forRequest(request, CloudCatalog.PUBLIC_CLOUD, CloudSuffix.QUEUE);

        assertTrue(audiences.contains("https://acct.queue.core.chinacloudapi.cn"));
        assertFalse(audiences.contains("https://acct.queue.core.windows.net"));
    }

    @Test
    void aRequestWithoutAScopeUsesTheDefaultCloud() {
        Set<String> china = StorageAudiences.forRequest(request("acct"), "AzureChinaCloud", CloudSuffix.TABLE);
        Set<String> fallback = StorageAudiences.forRequest(request("acct"), "NoSuchCloud", CloudSuffix.TABLE);

        assertTrue(china.contains("https://acct.table.core.chinacloudapi.cn"));
        assertFalse(china.contains("https://acct.table.core.windows.net"));
        assertTrue(fallback.contains("https://acct.table.core.windows.net"));
    }

    private static AzureRequest request(String account) {
        return new AzureRequest("GET", account, "queue", "", null, null, Map.of(), null, false);
    }
}
