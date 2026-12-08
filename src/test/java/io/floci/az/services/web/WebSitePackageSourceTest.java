package io.floci.az.services.web;

import com.sun.net.httpserver.HttpServer;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.services.blob.BlobServiceHandler;
import io.floci.az.services.web.WebSitePackageSource.BlobLocation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebSitePackageSourceTest {

    private static final byte[] ZIP = "zip bytes".getBytes(StandardCharsets.UTF_8);

    private BlobServiceHandler blobs;
    private WebSitePackageSource source;
    private HttpServer server;

    @BeforeEach
    void setUp() throws IOException {
        blobs = mock(BlobServiceHandler.class);
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.port()).thenReturn(4577);
        when(config.baseUrl()).thenReturn("http://localhost:4577");
        when(config.effectiveBaseUrl()).thenReturn("http://floci-az:4577");
        source = new WebSitePackageSource(blobs, config);

        server = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        server.createContext("/app.zip", exchange -> {
            exchange.sendResponseHeaders(200, ZIP.length);
            exchange.getResponseBody().write(ZIP);
            exchange.close();
        });
        server.createContext("/missing.zip", exchange -> {
            exchange.sendResponseHeaders(404, -1);
            exchange.close();
        });
        server.start();
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private Optional<BlobLocation> blobOf(String url) {
        return source.flociBlob(URI.create(url));
    }

    private static BlobServiceHandler.ListedBlob blob(String name, boolean directory) {
        return new BlobServiceHandler.ListedBlob(name, 0, "application/zip", null, Map.of(), Instant.now(), "etag",
            directory);
    }

    @Test
    void anAccountHostInAnyCloudNamesAFlociBlob() {
        assertEquals(Optional.of(new BlobLocation("acct", "pkgs", "builds/app.zip")),
            blobOf("https://acct.blob.core.windows.net/pkgs/builds/app.zip?sv=2024&sig=x"));
        assertEquals(Optional.of(new BlobLocation("acct", "pkgs", "app.zip")),
            blobOf("https://ACCT.blob.core.usgovcloudapi.net/pkgs/app.zip"));
    }

    @Test
    void theEmulatorHostFormNamesAFlociBlob() {
        assertEquals(Optional.of(new BlobLocation("acct", "pkgs", "app.zip")),
            blobOf("http://acct.blob.localhost:4577/pkgs/app.zip"));
    }

    @Test
    void aPathStyleUrlOnFlociAzsOwnAddressNamesAFlociBlob() {
        assertEquals(Optional.of(new BlobLocation("devstoreaccount1", "pkgs", "my app.zip")),
            blobOf("http://localhost:4577/devstoreaccount1/pkgs/my%20app.zip"));
        assertEquals(Optional.of(new BlobLocation("devstoreaccount1", "pkgs", "app.zip")),
            blobOf("http://floci-az:4577/devstoreaccount1/pkgs/app.zip"));
        assertEquals(Optional.of(new BlobLocation("devstoreaccount1", "pkgs", "app.zip")),
            blobOf("http://127.0.0.1:4577/devstoreaccount1/pkgs/app.zip"));
    }

    @Test
    void anyOtherUrlIsFetchedOverHttp() {
        assertEquals(Optional.empty(), blobOf("https://github.com/org/repo/releases/download/v1/app.zip"));
        assertEquals(Optional.empty(), blobOf("http://localhost:8080/devstoreaccount1/pkgs/app.zip"));
        assertEquals(Optional.empty(), blobOf("https://acct.blob.core.windows.net/only-a-container"));
    }

    @Test
    void aFlociBlobIsReadInProcess() throws IOException {
        when(blobs.listBlobs("acct", "pkgs", "app.zip"))
            .thenReturn(List.of(blob("app.zip", false), blob("app.zip.bak", false)));
        when(blobs.readBlob("acct", "pkgs", "app.zip")).thenReturn(Optional.of(ZIP));

        try (InputStream in = source.open("https://acct.blob.core.windows.net/pkgs/app.zip?sig=secret")) {
            assertArrayEquals(ZIP, in.readAllBytes());
        }
    }

    @Test
    void aMissingFlociBlobFailsWithoutItsSas() {
        when(blobs.listBlobs("acct", "pkgs", "app.zip")).thenReturn(List.of(blob("app.zip.bak", false)));

        IOException failure = assertThrows(IOException.class,
            () -> source.open("https://acct.blob.core.windows.net/pkgs/app.zip?sig=secret"));

        assertTrue(failure.getMessage().contains("https://acct.blob.core.windows.net/pkgs/app.zip"),
            failure.getMessage());
        assertFalse(failure.getMessage().contains("secret"), failure.getMessage());
    }

    @Test
    void aDataLakeDirectoryIsNotAPackage() {
        when(blobs.listBlobs("acct", "pkgs", "app.zip")).thenReturn(List.of(blob("app.zip", true)));
        when(blobs.readBlob("acct", "pkgs", "app.zip")).thenReturn(Optional.of(new byte[0]));

        IOException failure = assertThrows(IOException.class,
            () -> source.open("https://acct.blob.core.windows.net/pkgs/app.zip"));

        assertTrue(failure.getMessage().contains("does not exist"), failure.getMessage());
    }

    @Test
    void anHttpUrlIsFetched() throws IOException {
        try (InputStream in = source.open("http://127.0.0.1:" + server.getAddress().getPort() + "/app.zip?t=1")) {
            assertArrayEquals(ZIP, in.readAllBytes());
        }
    }

    @Test
    void anHttpUrlThatDoesNotAnswer200FailsWithoutItsQuery() {
        IOException failure = assertThrows(IOException.class, () -> source.open(
            "http://127.0.0.1:" + server.getAddress().getPort() + "/missing.zip?token=secret"));

        assertTrue(failure.getMessage().contains("answered 404"), failure.getMessage());
        assertFalse(failure.getMessage().contains("secret"), failure.getMessage());
    }

    @Test
    void aValueThatIsNotAUrlFails() {
        assertThrows(IOException.class, () -> source.open("https://bad host/app.zip"));
    }
}
