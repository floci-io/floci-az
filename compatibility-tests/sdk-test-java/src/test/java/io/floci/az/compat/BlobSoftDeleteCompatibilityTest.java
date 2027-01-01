package io.floci.az.compat;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.models.BlobErrorCode;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobListDetails;
import com.azure.storage.blob.models.BlobRetentionPolicy;
import com.azure.storage.blob.models.BlobServiceProperties;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.common.StorageSharedKeyCredential;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Blob soft delete Compatibility")
class BlobSoftDeleteCompatibilityTest {

    private static final String API = "?api-version=2023-01-01";

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    private final String account = "soft" + suffix;
    private final String subscriptionUrl =
            EmulatorConfig.httpBase() + "/subscriptions/00000000-0000-0000-0000-000000000001";
    private final String groupUrl = subscriptionUrl + "/resourceGroups/soft-compat-" + suffix;
    private final String accountUrl = groupUrl + "/providers/Microsoft.Storage/storageAccounts/" + account;
    private String bearer;
    private BlobContainerClient container;

    @BeforeAll
    void createAccountWithSoftDelete() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        bearer = EntraTokens.bearer(EntraTokens.ARM_SCOPE);
        arm("POST", subscriptionUrl + "/providers/Microsoft.Storage/register?api-version=2021-04-01", "");
        arm("PUT", groupUrl + "?api-version=2021-04-01", "{\"location\":\"eastus\"}");
        arm("PUT", accountUrl + API, "{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard_LRS\"},\"kind\":\"StorageV2\"}");
        String keys = arm("POST", accountUrl + "/listKeys" + API, "");
        String key = new ObjectMapper().readTree(keys).path("keys").get(0).path("value").asText();
        BlobServiceClient service = new BlobServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase() + "/" + account)
                .credential(new StorageSharedKeyCredential(account, key))
                .buildClient();
        service.setProperties(new BlobServiceProperties()
                .setDeleteRetentionPolicy(new BlobRetentionPolicy().setEnabled(true).setDays(7)));
        assertEquals(7, service.getProperties().getDeleteRetentionPolicy().getDays());
        container = service.createBlobContainer("deleted");
    }

    @AfterAll
    void deleteAccount() throws Exception {
        if (bearer != null) {
            arm("DELETE", accountUrl + API, "");
            arm("DELETE", groupUrl + "?api-version=2021-04-01", "");
        }
    }

    private String arm(String method, String url, String body) throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {
            HttpResponse<String> response = http.send(HttpRequest.newBuilder(URI.create(url))
                    .header("Authorization", bearer).header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
            assertTrue(response.statusCode() / 100 == 2, method + " " + url + ": " + response.body());
            return response.body();
        }
    }

    private List<BlobItem> list(BlobListDetails details) {
        return container.listBlobs(new ListBlobsOptions().setDetails(details), null).stream().toList();
    }

    @Test
    @DisplayName("a deleted blob and its overwritten state are listed and restored through the SDK")
    void aDeletedBlobAndItsOverwrittenStateAreListedAndRestored() {
        BlobClient blob = container.getBlobClient("restore.txt");
        blob.upload(BinaryData.fromString("one"), true);
        blob.upload(BinaryData.fromString("two"), true);
        blob.delete();
        assertFalse(blob.exists());
        assertEquals(List.of(), list(new BlobListDetails()));

        BlobItem deleted = list(new BlobListDetails().setRetrieveDeletedBlobs(true)).getFirst();
        assertTrue(deleted.isDeleted());
        assertNotNull(deleted.getProperties().getDeletedTime());
        assertEquals(6, deleted.getProperties().getRemainingRetentionDays());

        blob.undelete();
        assertEquals("two", blob.downloadContent().toString());
        BlobItem overwritten = list(new BlobListDetails().setRetrieveSnapshots(true)).getFirst();
        assertEquals("one", blob.getSnapshotClient(overwritten.getSnapshot()).downloadContent().toString());
    }

    @Test
    @DisplayName("undelete of a blob that never existed is BlobNotFound")
    void undeleteOfABlobThatNeverExistedIsNotFound() {
        BlobStorageException missing = assertThrows(BlobStorageException.class,
                () -> container.getBlobClient("missing.txt").undelete());
        assertEquals(BlobErrorCode.BLOB_NOT_FOUND, missing.getErrorCode());
    }
}
