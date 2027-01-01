package io.floci.az.compat;

import com.azure.core.http.policy.HttpPipelinePolicy;
import com.azure.core.http.rest.PagedResponse;
import com.azure.core.http.rest.Response;
import com.azure.core.util.Context;
import com.azure.storage.blob.BlobContainerClient;
import com.azure.storage.blob.BlobContainerClientBuilder;
import com.azure.storage.common.StorageSharedKeyCredential;
import com.azure.storage.file.datalake.DataLakeDirectoryClient;
import com.azure.storage.file.datalake.DataLakeFileClient;
import com.azure.storage.file.datalake.DataLakeFileSystemClient;
import com.azure.storage.file.datalake.DataLakeServiceClient;
import com.azure.storage.file.datalake.DataLakeServiceClientBuilder;
import com.azure.storage.file.datalake.models.CustomerProvidedKey;
import com.azure.storage.file.datalake.models.DataLakeStorageException;
import com.azure.storage.file.datalake.models.ListPathsOptions;
import com.azure.storage.file.datalake.models.PathItem;
import com.azure.storage.file.datalake.models.PathPermissions;
import com.azure.storage.file.datalake.models.PathProperties;
import com.azure.storage.file.datalake.models.UserDelegationKey;
import com.azure.storage.file.datalake.sas.DataLakeServiceSasSignatureValues;
import com.azure.storage.file.datalake.sas.FileSystemSasPermission;
import com.azure.storage.file.datalake.sas.PathSasPermission;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@DisplayName("Data Lake Storage Compatibility")
class DataLakeCompatibilityTest {

    private DataLakeServiceClient client;

    @BeforeAll
    void setup() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        EmulatorConfig.installEmulatorTlsCert();
        client = new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase())
                .credential(new StorageSharedKeyCredential(EmulatorConfig.ACCOUNT, EmulatorConfig.DEV_KEY))
                .addPolicy(dfsHostPolicy())
                .buildClient();
    }

    @Test
    @DisplayName("file create: creates path through dfs endpoint")
    void fileCreateUsesDfsEndpoint() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);

        DataLakeFileClient file = fileSystem.createFile("dir/file.txt");

        assertTrue(file.exists());

        client.deleteFileSystem(name);
    }

    @Test
    @DisplayName("path-style endpoint: the client works without a dfs host")
    void pathStyleEndpointNeedsNoDfsHost() {
        DataLakeServiceClient pathStyle = new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase() + "/" + EmulatorConfig.ACCOUNT)
                .credential(new StorageSharedKeyCredential(EmulatorConfig.ACCOUNT, EmulatorConfig.DEV_KEY))
                .buildClient();
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = pathStyle.createFileSystem(name);
        byte[] content = "path style".getBytes(StandardCharsets.UTF_8);

        try {
            DataLakeFileClient file = fileSystem.createFile("dir/file.txt");
            file.append(new ByteArrayInputStream(content), 0, content.length);
            file.flush(content.length, true);
            assertEquals(content.length, file.getProperties().getFileSize());
            assertTrue(fileSystem.getDirectoryClient("dir").getProperties().isDirectory());

            DataLakeFileClient renamed = file.rename(null, "dir/renamed.txt");
            ByteArrayOutputStream read = new ByteArrayOutputStream();
            renamed.read(read);
            assertEquals("path style", read.toString(StandardCharsets.UTF_8));
            assertEquals(List.of("dir", "dir/renamed.txt"), fileSystem
                    .listPaths(new ListPathsOptions().setRecursive(true), null).stream().map(PathItem::getName).toList());

            fileSystem.getDirectoryClient("dir").deleteRecursively();
            assertEquals(List.of(), fileSystem.listPaths().stream().toList());
        } finally {
            pathStyle.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("customer-provided key: encrypted path properties require the matching key")
    void customerProvidedKeyIsRequiredForEncryptedPathProperties() {
        DataLakeServiceClient secureClient = new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase().replaceFirst("^http://", "https://"))
                .credential(new StorageSharedKeyCredential(EmulatorConfig.ACCOUNT, EmulatorConfig.DEV_KEY))
                .addPolicy(dfsHostPolicy())
                .buildClient();
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = secureClient.createFileSystem(name);
        CustomerProvidedKey key = new CustomerProvidedKey(
                "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=");
        CustomerProvidedKey wrongKey = new CustomerProvidedKey(new byte[32]);
        DataLakeFileClient file = fileSystem.getFileClient("encrypted.txt");
        DataLakeFileClient encryptedFile = file.getCustomerProvidedKeyClient(key);
        DataLakeFileClient fileWithWrongKey = file.getCustomerProvidedKeyClient(wrongKey);

        try {
            encryptedFile.create();

            DataLakeStorageException missingKey = assertThrows(
                    DataLakeStorageException.class, file::getProperties);
            assertEquals(409, missingKey.getStatusCode());
            assertEquals("BlobUsesCustomerSpecifiedEncryption", missingKey.getErrorCode());

            DataLakeStorageException mismatchedKey = assertThrows(
                    DataLakeStorageException.class, fileWithWrongKey::getProperties);
            assertEquals(409, mismatchedKey.getStatusCode());
            assertEquals("BlobCustomerSpecifiedEncryptionMismatch", mismatchedKey.getErrorCode());

            assertEquals(key.getKeySha256(), encryptedFile.getProperties().getEncryptionKeySha256());
        } finally {
            secureClient.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("customer-provided key: encrypted path updates require the matching key")
    void customerProvidedKeyIsRequiredForEncryptedPathUpdates() {
        DataLakeServiceClient secureClient = new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase().replaceFirst("^http://", "https://"))
                .credential(new StorageSharedKeyCredential(EmulatorConfig.ACCOUNT, EmulatorConfig.DEV_KEY))
                .addPolicy(dfsHostPolicy())
                .buildClient();
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = secureClient.createFileSystem(name);
        CustomerProvidedKey key = new CustomerProvidedKey(
                "MDEyMzQ1Njc4OTAxMjM0NTY3ODkwMTIzNDU2Nzg5MDE=");
        CustomerProvidedKey wrongKey = new CustomerProvidedKey(new byte[32]);
        DataLakeFileClient file = fileSystem.getFileClient("encrypted.txt");
        DataLakeFileClient encryptedFile = file.getCustomerProvidedKeyClient(key);
        DataLakeFileClient fileWithWrongKey = file.getCustomerProvidedKeyClient(wrongKey);
        byte[] content = "customer-provided path".getBytes(StandardCharsets.UTF_8);

        try {
            encryptedFile.create();

            DataLakeStorageException missingAppendKey = assertThrows(DataLakeStorageException.class,
                    () -> file.append(new ByteArrayInputStream(content), 0, content.length));
            assertEquals(409, missingAppendKey.getStatusCode());
            assertEquals("BlobUsesCustomerSpecifiedEncryption", missingAppendKey.getErrorCode());

            DataLakeStorageException mismatchedAppendKey = assertThrows(DataLakeStorageException.class,
                    () -> fileWithWrongKey.append(new ByteArrayInputStream(content), 0, content.length));
            assertEquals(409, mismatchedAppendKey.getStatusCode());
            assertEquals("BlobCustomerSpecifiedEncryptionMismatch", mismatchedAppendKey.getErrorCode());

            encryptedFile.append(new ByteArrayInputStream(content), 0, content.length);

            DataLakeStorageException missingFlushKey = assertThrows(
                    DataLakeStorageException.class, () -> file.flush(content.length, true));
            assertEquals(409, missingFlushKey.getStatusCode());
            assertEquals("BlobUsesCustomerSpecifiedEncryption", missingFlushKey.getErrorCode());

            DataLakeStorageException mismatchedFlushKey = assertThrows(
                    DataLakeStorageException.class, () -> fileWithWrongKey.flush(content.length, true));
            assertEquals(409, mismatchedFlushKey.getStatusCode());
            assertEquals("BlobCustomerSpecifiedEncryptionMismatch", mismatchedFlushKey.getErrorCode());

            encryptedFile.flush(content.length, true);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            encryptedFile.read(output);
            assertEquals("customer-provided path", output.toString(StandardCharsets.UTF_8));
        } finally {
            secureClient.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("file flush: accepts current SDK PATCH request")
    void fileFlushUsesPatchRequest() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            DataLakeFileClient file = fileSystem.createFile("file.txt");
            byte[] content = "content".getBytes(StandardCharsets.UTF_8);

            file.append(new ByteArrayInputStream(content), 0, content.length);
            file.flush(content.length, true);

            ByteArrayOutputStream output = new ByteArrayOutputStream();
            file.read(output);
            assertEquals("content", output.toString(StandardCharsets.UTF_8));
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("path separators: listing normalizes repeats and creation rejects them")
    void repeatedPathSeparatorsMatchAzureBehavior() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            fileSystem.createFile("repeated/file.txt");

            assertEquals(List.of("repeated/file.txt"), names(pathItems(fileSystem.listPaths(
                    new ListPathsOptions().setPath("repeated//").setRecursive(true), null))));
            assertTrue(fileSystem.getDirectoryClient("repeated//").exists());

            DataLakeStorageException failure = assertThrows(DataLakeStorageException.class,
                    () -> fileSystem.createFile("repeated//other.txt"));
            assertEquals(400, failure.getStatusCode());
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("directory properties: explicit and implicit directories report directory type")
    void directoryPropertiesReportDirectoryType() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            DataLakeDirectoryClient explicit = fileSystem.createDirectory("explicit");
            PathProperties explicitProperties = explicit.getProperties();
            assertTrue(explicitProperties.isDirectory());
            assertEquals("true", explicitProperties.getMetadata().get("hdi_isfolder"));

            fileSystem.createFile("implicit/file.txt");
            PathProperties implicitProperties = fileSystem.getDirectoryClient("implicit").getProperties();
            assertTrue(implicitProperties.isDirectory());
            assertEquals("true", implicitProperties.getMetadata().get("hdi_isfolder"));
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("access control: flat namespace account is rejected")
    void flatNamespaceAccountRejectsAccessControl() {
        String account = "flataccount";
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        StorageSharedKeyCredential credential = new StorageSharedKeyCredential(account, EmulatorConfig.DEV_KEY);
        BlobContainerClient container = new BlobContainerClientBuilder()
                .endpoint(EmulatorConfig.httpBase() + "/" + account)
                .credential(credential)
                .containerName(name)
                .buildClient();
        container.create();
        try {
            DataLakeServiceClient flatClient = new DataLakeServiceClientBuilder()
                    .endpoint(EmulatorConfig.httpBase())
                    .credential(credential)
                    .addPolicy((context, next) -> {
                        context.getHttpRequest().setHeader("Host", account + ".dfs.core.windows.net");
                        return next.process();
                    })
                    .buildClient();

            DataLakeStorageException failure = assertThrows(DataLakeStorageException.class,
                    () -> flatClient.getFileSystemClient(name).getDirectoryClient("").getAccessControl());
            assertEquals(400, failure.getStatusCode());
            assertEquals("HierarchicalNamespaceNotEnabled", failure.getErrorCode());

            DataLakeStorageException setFailure = assertThrows(DataLakeStorageException.class,
                    () -> flatClient.getFileSystemClient(name).getDirectoryClient("")
                            .setPermissions(PathPermissions.parseOctal("0750"), null, null));
            assertEquals(400, setFailure.getStatusCode());
            assertEquals("HierarchicalNamespaceNotEnabled", setFailure.getErrorCode());
        } finally {
            container.delete();
        }
    }

    @Test
    @DisplayName("path properties: creation time matches the blob endpoint")
    void pathPropertiesReportCreationTime() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            DataLakeDirectoryClient directory = fileSystem.createDirectory("dir");
            DataLakeFileClient file = fileSystem.createFile("dir/file.txt");
            BlobContainerClient container = new BlobContainerClientBuilder()
                    .endpoint(EmulatorConfig.httpBase() + "/" + EmulatorConfig.ACCOUNT)
                    .credential(new StorageSharedKeyCredential(EmulatorConfig.ACCOUNT, EmulatorConfig.DEV_KEY))
                    .containerName(name)
                    .buildClient();

            assertEquals(container.getBlobClient("dir").getProperties().getCreationTime(),
                    directory.getProperties().getCreationTime());
            assertEquals(container.getBlobClient("dir/file.txt").getProperties().getCreationTime(),
                    file.getProperties().getCreationTime());
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("rename: moves a directory tree through dfs endpoint")
    void renameDirectoryMovesDescendants() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            DataLakeDirectoryClient source = fileSystem.createDirectory("source-dir");
            source.createFile("part.parquet");

            DataLakeDirectoryClient renamed = source.rename(name, "destination-dir");

            // DataLakePathClient.exists() is implemented through the SDK's BlockBlobClient.
            // Use DFS-native access-control requests here so this compatibility test validates
            // the renamed path through the Data Lake endpoint rather than the Blob endpoint.
            assertNotNull(renamed.getAccessControl());
            assertNotNull(renamed.getFileClient("part.parquet").getAccessControl());

            DataLakeStorageException sourceMissing = assertThrows(
                    DataLakeStorageException.class, source::getAccessControl);
            assertEquals(404, sourceMissing.getStatusCode());
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("user delegation key: SDK-generated SAS can create path through dfs endpoint")
    void userDelegationKeyCanGenerateUsableDfsSas() throws Exception {
        OffsetDateTime start = OffsetDateTime.now().minusMinutes(5);
        OffsetDateTime expiry = OffsetDateTime.now().plusHours(1);
        DataLakeServiceClient bearerClient = new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase().replaceFirst("^http://", "https://"))
                .credential(EntraTokens.credential())
                .addPolicy(dfsHostPolicy())
                .buildClient();

        UserDelegationKey key = bearerClient.getUserDelegationKey(start, expiry);
        assertEquals("b", key.getSignedService());
        assertNotNull(key.getValue());

        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = bearerClient.createFileSystem(name);
        try {
            FileSystemSasPermission permissions = new FileSystemSasPermission()
                    .setCreatePermission(true)
                    .setReadPermission(true)
                    .setWritePermission(true);
            DataLakeServiceSasSignatureValues values = new DataLakeServiceSasSignatureValues(expiry, permissions)
                    .setStartTime(start);
            String sas = fileSystem.generateUserDelegationSas(values, key, EmulatorConfig.ACCOUNT, Context.NONE);
            assertTrue(sas.contains("sig="));

            DataLakeServiceClient sasClient = new DataLakeServiceClientBuilder()
                    .endpoint(EmulatorConfig.httpBase())
                    .sasToken(sas)
                    .addPolicy(dfsHostPolicy())
                    .buildClient();
            DataLakeFileSystemClient sasFileSystem = sasClient.getFileSystemClient(name);
            DataLakeFileClient file = sasFileSystem.createFile("dir/sas-file.txt");

            assertTrue(file.exists());
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("user delegation SAS: path scope and permissions are enforced")
    void userDelegationSasEnforcesPathScopeAndPermissions() {
        OffsetDateTime start = OffsetDateTime.now().minusMinutes(5);
        OffsetDateTime expiry = OffsetDateTime.now().plusHours(1);
        DataLakeServiceClient bearerClient = new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase().replaceFirst("^http://", "https://"))
                .credential(EntraTokens.credential())
                .addPolicy(dfsHostPolicy())
                .buildClient();
        UserDelegationKey key = bearerClient.getUserDelegationKey(start, expiry);

        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = bearerClient.createFileSystem(name);
        try {
            fileSystem.createFile("allowed.txt");
            fileSystem.createFile("denied.txt");

            DataLakeServiceSasSignatureValues pathValues = new DataLakeServiceSasSignatureValues(
                    expiry, new PathSasPermission().setReadPermission(true))
                    .setStartTime(start);
            String pathSas = fileSystem.getFileClient("allowed.txt")
                    .generateUserDelegationSas(pathValues, key, EmulatorConfig.ACCOUNT, Context.NONE);
            DataLakeServiceClient pathSasClient = new DataLakeServiceClientBuilder()
                    .endpoint(EmulatorConfig.httpBase())
                    .sasToken(pathSas)
                    .addPolicy(dfsHostPolicy())
                    .buildClient();

            assertTrue(pathSasClient.getFileSystemClient(name).getFileClient("allowed.txt").exists());
            DataLakeStorageException siblingFailure = assertThrows(DataLakeStorageException.class,
                    () -> pathSasClient.getFileSystemClient(name).getFileClient("denied.txt").exists());
            assertEquals(403, siblingFailure.getStatusCode());

            DataLakeServiceSasSignatureValues readOnlyValues = new DataLakeServiceSasSignatureValues(
                    expiry, new FileSystemSasPermission().setReadPermission(true))
                    .setStartTime(start);
            String readOnlySas = fileSystem.generateUserDelegationSas(
                    readOnlyValues, key, EmulatorConfig.ACCOUNT, Context.NONE);
            DataLakeServiceClient readOnlyClient = new DataLakeServiceClientBuilder()
                    .endpoint(EmulatorConfig.httpBase())
                    .sasToken(readOnlySas)
                    .addPolicy(dfsHostPolicy())
                    .buildClient();
            DataLakeStorageException permissionFailure = assertThrows(DataLakeStorageException.class,
                    () -> readOnlyClient.getFileSystemClient(name).createFile("cannot-create.txt"));
            assertEquals(403, permissionFailure.getStatusCode());
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("listPaths: recursive, non-recursive, directory, and continuation behavior")
    void listPathsSupportsSdkOptionsAndContinuation() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            createSdkPaths(fileSystem);

            List<PathItem> nonRecursive = pathItems(fileSystem.listPaths(
                    new ListPathsOptions().setRecursive(false), null));
            assertEquals(List.of("dir", "root.txt"), names(nonRecursive));
            assertTrue(nonRecursive.stream().filter(item -> item.getName().equals("dir")).findFirst().orElseThrow()
                    .isDirectory());

            List<PathItem> recursive = pathItems(fileSystem.listPaths(
                    new ListPathsOptions().setRecursive(true), null));
            assertEquals(List.of("dir", "dir/file.txt", "dir/sub", "dir/sub/leaf.txt", "root.txt"), names(recursive));

            List<PathItem> directory = pathItems(fileSystem.listPaths(
                    new ListPathsOptions().setPath("dir").setRecursive(false), null));
            assertEquals(List.of("dir/file.txt", "dir/sub"), names(directory));

            List<String> firstPage = new ArrayList<>();
            String continuation = null;
            for (PagedResponse<PathItem> page : fileSystem.listPaths(
                    new ListPathsOptions().setRecursive(true).setMaxResults(2), null).iterableByPage()) {
                firstPage.addAll(names(page.getValue()));
                continuation = page.getContinuationToken();
                break;
            }
            assertEquals(List.of("dir", "dir/file.txt"), firstPage);
            assertNotNull(continuation);
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("listPaths: creation time parses to the path's creation time")
    void listPathsReportsCreationTime() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            fileSystem.createDirectory("dir");
            fileSystem.createFile("dir/file.txt");
            BlobContainerClient container = new BlobContainerClientBuilder()
                    .endpoint(EmulatorConfig.httpBase() + "/" + EmulatorConfig.ACCOUNT)
                    .credential(new StorageSharedKeyCredential(EmulatorConfig.ACCOUNT, EmulatorConfig.DEV_KEY))
                    .containerName(name)
                    .buildClient();

            List<PathItem> paths = pathItems(fileSystem.listPaths(new ListPathsOptions().setRecursive(true), null));

            assertEquals(List.of("dir", "dir/file.txt"), names(paths));
            for (PathItem path : paths) {
                assertNotNull(path.getCreationTime(), path.getName());
                // x-ms-creation-time is an RFC 1123 date, so it carries whole seconds only
                assertEquals(container.getBlobClient(path.getName()).getProperties().getCreationTime(),
                        path.getCreationTime().truncatedTo(ChronoUnit.SECONDS), path.getName());
            }
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("listPaths: includes block blobs written through blob endpoint")
    void listPathsIncludesBlockBlobs() {
        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = client.createFileSystem(name);
        try {
            BlobContainerClient container = new BlobContainerClientBuilder()
                    .endpoint(EmulatorConfig.httpBase() + "/" + EmulatorConfig.ACCOUNT)
                    .credential(new StorageSharedKeyCredential(EmulatorConfig.ACCOUNT, EmulatorConfig.DEV_KEY))
                    .containerName(name)
                    .buildClient();
            byte[] data = "data".getBytes(StandardCharsets.UTF_8);
            List<String> paths = List.of(
                    "level0/level1-file0",
                    "level0/level1-file1",
                    "level0/level1-file2",
                    "level0/level1/level2-file0",
                    "level0/level1/level2-file1",
                    "level0/level1/level2-file2");
            paths.forEach(path -> container.getBlobClient(path)
                    .upload(new ByteArrayInputStream(data), data.length, true));

            DataLakeDirectoryClient directory = fileSystem.getDirectoryClient("level0");
            assertTrue(directory.exists());
            assertTrue(directory.getProperties().isDirectory());
            Response<Boolean> trailingSlashExists = fileSystem.getDirectoryClient("level0/")
                    .existsWithResponse(null, Context.NONE);
            assertEquals(200, trailingSlashExists.getStatusCode());
            assertTrue(trailingSlashExists.getValue());
            List<PathItem> listedPaths = pathItems(directory
                    .listPaths(new ListPathsOptions().setRecursive(true), null, null));
            assertEquals(paths, names(listedPaths));
            assertTrue(listedPaths.stream().noneMatch(PathItem::isDirectory));
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("listPaths: user delegation SAS list scope is enforced")
    void listPathsEnforcesSasListScope() {
        OffsetDateTime start = OffsetDateTime.now().minusMinutes(5);
        OffsetDateTime expiry = OffsetDateTime.now().plusHours(1);
        DataLakeServiceClient bearerClient = bearerClient();
        UserDelegationKey key = bearerClient.getUserDelegationKey(start, expiry);

        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = bearerClient.createFileSystem(name);
        try {
            createSdkPaths(fileSystem);

            String filesystemSas = fileSystem.generateUserDelegationSas(
                    new DataLakeServiceSasSignatureValues(expiry,
                            new FileSystemSasPermission().setListPermission(true)).setStartTime(start),
                    key, EmulatorConfig.ACCOUNT, Context.NONE);
            DataLakeFileSystemClient sasFileSystem = sasClient(filesystemSas).getFileSystemClient(name);
            assertEquals(List.of("dir", "dir/file.txt", "dir/sub", "dir/sub/leaf.txt", "root.txt"), names(pathItems(
                    sasFileSystem.listPaths(new ListPathsOptions().setRecursive(true), null))));

            String readOnlySas = fileSystem.generateUserDelegationSas(
                    new DataLakeServiceSasSignatureValues(expiry,
                            new FileSystemSasPermission().setReadPermission(true)).setStartTime(start),
                    key, EmulatorConfig.ACCOUNT, Context.NONE);
            DataLakeStorageException permissionFailure = assertThrows(DataLakeStorageException.class,
                    () -> pathItems(sasClient(readOnlySas).getFileSystemClient(name)
                            .listPaths(new ListPathsOptions().setRecursive(true), null)));
            assertEquals(403, permissionFailure.getStatusCode());

            DataLakeDirectoryClient directoryClient = fileSystem.getDirectoryClient("dir");
            String directorySas = directoryClient.generateUserDelegationSas(
                    new DataLakeServiceSasSignatureValues(expiry,
                            new PathSasPermission().setListPermission(true)).setStartTime(start),
                    key, EmulatorConfig.ACCOUNT, Context.NONE);
            DataLakeFileSystemClient directorySasFileSystem = sasClient(directorySas).getFileSystemClient(name);
            assertEquals(List.of("dir/file.txt", "dir/sub", "dir/sub/leaf.txt"), names(pathItems(
                    directorySasFileSystem.listPaths(
                            new ListPathsOptions().setPath("dir").setRecursive(true), null))));
            DataLakeStorageException outsideScope = assertThrows(DataLakeStorageException.class,
                    () -> pathItems(directorySasFileSystem.listPaths(
                            new ListPathsOptions().setRecursive(true), null)));
            assertEquals(403, outsideScope.getStatusCode());
        } finally {
            client.deleteFileSystem(name);
        }
    }

    @Test
    @DisplayName("vended SAS property map: builds DataLake SDK client without SharedKey")
    void vendedSasPropertyMapBuildsSdkClientWithoutSharedKey() {
        OffsetDateTime start = OffsetDateTime.now().minusMinutes(5);
        OffsetDateTime expiry = OffsetDateTime.now().plusHours(1);
        DataLakeServiceClient bearerClient = bearerClient();
        UserDelegationKey key = bearerClient.getUserDelegationKey(start, expiry);

        String name = "test-" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        DataLakeFileSystemClient fileSystem = bearerClient.createFileSystem(name);
        try {
            String sas = fileSystem.generateUserDelegationSas(
                    new DataLakeServiceSasSignatureValues(expiry, new FileSystemSasPermission()
                            .setCreatePermission(true)
                            .setReadPermission(true)
                            .setWritePermission(true)
                            .setListPermission(true))
                            .setStartTime(start),
                    key, EmulatorConfig.ACCOUNT, Context.NONE);

            Map<String, String> properties = Map.of(
                    "adls.account-name", EmulatorConfig.ACCOUNT,
                    "adls.sas-token." + EmulatorConfig.ACCOUNT + ".dfs.core.windows.net", "expired-token",
                    "adls.sas-token-expires-at-ms." + EmulatorConfig.ACCOUNT + ".dfs.core.windows.net",
                    Long.toString(System.currentTimeMillis() - 1),
                    "adls.sas-token." + EmulatorConfig.ACCOUNT, sas,
                    "adls.sas-token", "unused-fallback"
            );

            DataLakeServiceClient vendedClient = vendedClient(properties);
            DataLakeFileSystemClient vendedFileSystem = vendedClient.getFileSystemClient(name);
            vendedFileSystem.createFile("vended/file.txt");

            assertTrue(vendedFileSystem.getFileClient("vended/file.txt").exists());
            assertEquals(List.of("vended", "vended/file.txt"), names(pathItems(
                    vendedFileSystem.listPaths(new ListPathsOptions().setRecursive(true), null))));
        } finally {
            client.deleteFileSystem(name);
        }
    }

    private static HttpPipelinePolicy dfsHostPolicy() {
        return (context, next) -> {
            context.getHttpRequest().setHeader("Host", EmulatorConfig.ACCOUNT + ".dfs.core.windows.net");
            return next.process();
        };
    }

    private static DataLakeServiceClient bearerClient() {
        return new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase().replaceFirst("^http://", "https://"))
                .credential(EntraTokens.credential())
                .addPolicy(dfsHostPolicy())
                .buildClient();
    }

    private static DataLakeServiceClient sasClient(String sas) {
        return new DataLakeServiceClientBuilder()
                .endpoint(EmulatorConfig.httpBase())
                .sasToken(sas)
                .addPolicy(dfsHostPolicy())
                .buildClient();
    }

    private static DataLakeServiceClient vendedClient(Map<String, String> properties) {
        String account = properties.get("adls.account-name");
        String host = account + ".dfs.core.windows.net";
        String sas = resolveVendedSas(properties, account, host, System.currentTimeMillis());
        return sasClient(sas);
    }

    private static String resolveVendedSas(Map<String, String> properties, String account, String host, long nowMs) {
        for (String key : List.of("adls.sas-token." + host, "adls.sas-token." + account, "adls.sas-token")) {
            String value = properties.get(key);
            if (value != null && !isExpired(properties, key, nowMs)) {
                return value;
            }
        }
        throw new IllegalArgumentException("No unexpired ADLS SAS token property found");
    }

    private static boolean isExpired(Map<String, String> properties, String tokenKey, long nowMs) {
        String expiresAt = properties.get(tokenKey.replace("adls.sas-token", "adls.sas-token-expires-at-ms"));
        return expiresAt != null && Long.parseLong(expiresAt) <= nowMs;
    }

    private static void createSdkPaths(DataLakeFileSystemClient fileSystem) {
        fileSystem.createFile("root.txt");
        fileSystem.createFile("dir/file.txt");
        fileSystem.createFile("dir/sub/leaf.txt");
    }

    private static List<PathItem> pathItems(Iterable<PathItem> items) {
        List<PathItem> result = new ArrayList<>();
        items.forEach(result::add);
        return result;
    }

    private static List<String> names(List<PathItem> items) {
        return items.stream().map(PathItem::getName).toList();
    }
}
