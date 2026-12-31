package io.floci.az.compat;

import com.azure.core.util.BinaryData;
import com.azure.storage.blob.BlobClient;
import com.azure.storage.blob.BlobClientBuilder;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobServiceClientBuilder;
import com.azure.storage.blob.models.BlobItem;
import com.azure.storage.blob.models.BlobListDetails;
import com.azure.storage.blob.models.BlobStorageException;
import com.azure.storage.blob.models.ListBlobsOptions;
import com.azure.storage.blob.sas.BlobSasPermission;
import com.azure.storage.blob.sas.BlobServiceSasSignatureValues;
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
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Blob versioning Compatibility")
class BlobVersioningCompatibilityTest {

    private static final String API = "?api-version=2023-01-01";

    private final String suffix = UUID.randomUUID().toString().replace("-", "").substring(0, 16);
    private final String account = "ver" + suffix;
    private final String subscriptionUrl =
            EmulatorConfig.httpBase() + "/subscriptions/00000000-0000-0000-0000-000000000001";
    private final String groupUrl = subscriptionUrl + "/resourceGroups/ver-compat-" + suffix;
    private final String accountUrl = groupUrl + "/providers/Microsoft.Storage/storageAccounts/" + account;
    private String bearer;
    private BlobContainerClient container;

    @BeforeAll
    void createAccountWithVersioning() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        bearer = EntraTokens.bearer(EntraTokens.ARM_SCOPE);
        arm("POST", subscriptionUrl + "/providers/Microsoft.Storage/register?api-version=2021-04-01", "");
        arm("PUT", groupUrl + "?api-version=2021-04-01", "{\"location\":\"eastus\"}");
        arm("PUT", accountUrl + API, "{\"location\":\"eastus\",\"sku\":{\"name\":\"Standard_LRS\"},\"kind\":\"StorageV2\"}");
        arm("PUT", accountUrl + "/blobServices/default" + API, "{\"properties\":{\"isVersioningEnabled\":true}}");
        String keys = arm("POST", accountUrl + "/listKeys" + API, "");
        String key = new ObjectMapper().readTree(keys).path("keys").get(0).path("value").asText();
        container = new BlobServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase() + "/" + account)
                .credential(new StorageSharedKeyCredential(account, key))
                .buildClient().createBlobContainer("versions");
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

    private static String upload(BlobClient blob, String content) {
        blob.upload(BinaryData.fromString(content), true);
        return blob.getProperties().getVersionId();
    }

    @Test
    @DisplayName("a replaced version is read, listed and restored through the SDK")
    void aReplacedVersionIsReadListedAndRestored() {
        BlobClient blob = container.getBlobClient("restore.txt");
        String first = upload(blob, "one");
        String second = upload(blob, "two");
        assertNotEquals(first, second);
        assertTrue(blob.getProperties().isCurrentVersion());
        assertEquals("one", blob.getVersionClient(first).downloadContent().toString());

        List<BlobItem> versions = container.listBlobs(new ListBlobsOptions().setPrefix("restore.txt")
                .setDetails(new BlobListDetails().setRetrieveVersions(true)), null).stream().toList();
        assertEquals(List.of(first, second), versions.stream().map(BlobItem::getVersionId).toList());
        assertTrue(versions.get(1).isCurrentVersion());

        blob.delete();
        assertFalse(blob.exists());
        blob.copyFromUrl(blob.getVersionClient(first).getBlobUrl());
        assertEquals("one", blob.downloadContent().toString());
    }

    @Test
    @DisplayName("a blob version SAS reads its version, and only the x permission deletes it")
    void aVersionSasReadsItsVersionAndOnlyDeleteVersionDeletesIt() {
        BlobClient blob = container.getBlobClient("sas.txt");
        BlobClient first = blob.getVersionClient(upload(blob, "one"));
        BlobClient second = blob.getVersionClient(upload(blob, "two"));

        BlobClient reader = withSas(first, new BlobSasPermission().setReadPermission(true));
        assertEquals("one", reader.downloadContent().toString());
        BlobStorageException other = assertThrows(BlobStorageException.class, () -> new BlobClientBuilder()
                .endpoint(second.getBlobUrl()).sasToken(sas(first, new BlobSasPermission().setReadPermission(true)))
                .buildClient().downloadContent());
        assertEquals(403, other.getStatusCode());

        BlobClient deleter = withSas(first, new BlobSasPermission().setDeletePermission(true));
        assertEquals(403, assertThrows(BlobStorageException.class, deleter::delete).getStatusCode());
        withSas(first, new BlobSasPermission().setDeleteVersionPermission(true)).delete();
        assertFalse(first.exists());
        assertEquals("two", blob.downloadContent().toString());
    }

    private static BlobClient withSas(BlobClient version, BlobSasPermission permission) {
        return new BlobClientBuilder().endpoint(version.getBlobUrl()).sasToken(sas(version, permission)).buildClient();
    }

    private static String sas(BlobClient version, BlobSasPermission permission) {
        return version.generateSas(new BlobServiceSasSignatureValues(OffsetDateTime.now().plusHours(1), permission));
    }
}
