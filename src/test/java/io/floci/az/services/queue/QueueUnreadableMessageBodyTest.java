package io.floci.az.services.queue;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.auth.StorageAccountGates;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.io.IOException;
import java.io.InputStream;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** A message body that cannot be read is the server's failure, unlike one that is read and is not valid XML. */
class QueueUnreadableMessageBodyTest {

    private static final String ACCOUNT = "readfailacct";

    @ParameterizedTest
    @CsvSource({"POST, jobs/messages", "PUT, jobs/messages/id"})
    void aBodyThatCannotBeReadIsNotReportedAsInvalidXml(String method, String path) {
        StorageFactory storageFactory = mock(StorageFactory.class);
        when(storageFactory.<StoredObject>create("queue")).thenReturn(new InMemoryStorage<>());
        QueueServiceHandler handler = new QueueServiceHandler(storageFactory, mock(EmulatorConfig.class),
                mock(QueueAccessGate.class), StorageAccountGates.open());
        assertEquals(201, handler.handle(request("PUT", "jobs", InputStream.nullInputStream())).getStatus());

        Response response = handler.handle(request(method, path, new BrokenInputStream()));

        assertEquals(500, response.getStatus());
        assertNull(response.getHeaderString("x-ms-error-code"));
    }

    private static AzureRequest request(String method, String path, InputStream body) {
        return new AzureRequest(method, ACCOUNT, "queue", path, new SyntheticHttpHeaders(Map.of()), body,
                Map.of("popreceipt", "receipt"), null, false);
    }

    private static final class BrokenInputStream extends InputStream {
        @Override
        public int read() throws IOException {
            throw new IOException("connection reset");
        }
    }
}
