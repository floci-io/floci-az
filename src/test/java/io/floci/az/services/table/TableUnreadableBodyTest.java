package io.floci.az.services.table;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StorageControlBody;
import io.floci.az.core.StoredObject;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.auth.StorageAccountGates;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Bodies the handler refuses before it parses them: those it cannot read, and those over the operation's limit. */
class TableUnreadableBodyTest {

    private static final String ACCOUNT = "readfailacct";

    @ParameterizedTest
    @CsvSource({"POST, Tables", "POST, jobs", "'MERGE', 'jobs(PartitionKey=''p'',RowKey=''r'')'"})
    void aBodyThatCannotBeReadIsNotReportedAsInvalidInput(String method, String path) {
        TableServiceHandler handler = handlerWithTableJobs();

        Response response = handler.handle(request(method, path, new BrokenInputStream()));

        assertEquals(500, response.getStatus());
        assertNull(response.getHeaderString("x-ms-error-code"));
    }

    @ParameterizedTest
    @CsvSource({
        "POST,  Tables,                                 {\"TableName\":\"padded\"},                 201",
        "POST,  jobs,                                   '{\"PartitionKey\":\"p\",\"RowKey\":\"r\"}', 201",
        "PUT,   'jobs(PartitionKey=''p'',RowKey=''r'')', {},                                     204",
        "MERGE, 'jobs(PartitionKey=''p'',RowKey=''r'')', {},                                     204"})
    void aTableOrEntityBodyOfExactlyTheLimitIsAcceptedAndOneByteMoreIsRefused(String method, String path,
                                                                             String json, int accepted) {
        TableServiceHandler handler = handlerWithTableJobs();

        assertTooLarge(handler.handle(request(method, path, padded(json, StorageControlBody.TABLE_JSON_LIMIT + 1))));
        assertEquals(accepted, handler.handle(request(method, path,
                padded(json, StorageControlBody.TABLE_JSON_LIMIT))).getStatus());
    }

    @Test
    void aTableAclOfExactlyTheLimitIsAcceptedAndOneByteMoreIsRefused() {
        TableServiceHandler handler = handlerWithTableJobs();
        String acl = "<SignedIdentifiers></SignedIdentifiers>";

        assertTooLarge(handler.handle(aclRequest(padded(acl, StorageControlBody.ACL_LIMIT + 1))));
        assertEquals(204, handler.handle(aclRequest(padded(acl, StorageControlBody.ACL_LIMIT))).getStatus());
    }

    /** The table is looked up inside the write lock, so a 413 for a missing table was given before the lock. */
    @ParameterizedTest
    @CsvSource({"POST, missing", "PUT, 'missing(PartitionKey=''p'',RowKey=''r'')'"})
    void anOversizedEntityIsRefusedBeforeItsTableIsLookedUp(String method, String path) {
        TableServiceHandler handler = handlerWithTableJobs();

        assertTooLarge(handler.handle(request(method, path,
                padded("{}", StorageControlBody.TABLE_JSON_LIMIT + 1))));
    }

    private static TableServiceHandler handlerWithTableJobs() {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.<StoredObject>create("table")).thenReturn(new InMemoryStorage<>());
        TableServiceHandler handler = new TableServiceHandler(storageFactory, mock(EmulatorConfig.class),
                mock(TableAccessGate.class), StorageAccountGates.open());
        assertEquals(201, handler.handle(request("POST", "Tables",
                new ByteArrayInputStream("{\"TableName\":\"jobs\"}".getBytes(StandardCharsets.UTF_8)))).getStatus());
        return handler;
    }

    private static void assertTooLarge(Response response) {
        assertEquals(413, response.getStatus());
        assertEquals("RequestBodyTooLarge", response.getHeaderString("x-ms-error-code"));
    }

    /** The document followed by spaces up to {@code size} bytes. */
    private static InputStream padded(String document, int size) {
        byte[] bytes = new byte[size];
        Arrays.fill(bytes, (byte) ' ');
        byte[] text = document.getBytes(StandardCharsets.UTF_8);
        System.arraycopy(text, 0, bytes, 0, text.length);
        return new ByteArrayInputStream(bytes);
    }

    private static AzureRequest request(String method, String path, InputStream body) {
        return request(method, path, Map.of(), body);
    }

    private static AzureRequest aclRequest(InputStream body) {
        return request("PUT", "jobs", Map.of("comp", "acl"), body);
    }

    private static AzureRequest request(String method, String path, Map<String, String> query, InputStream body) {
        return new AzureRequest(method, ACCOUNT, "table", path, new SyntheticHttpHeaders(Map.of()), body,
                query, null, false);
    }

    private static final class BrokenInputStream extends InputStream {
        @Override
        public int read() throws IOException {
            throw new IOException("connection reset");
        }
    }
}
