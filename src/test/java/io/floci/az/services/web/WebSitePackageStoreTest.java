package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WebSitePackageStoreTest {

    private static final ArmResourceId SHOP = ArmResourceId.parse(
        "/subscriptions/sub/resourceGroups/rg/providers/Microsoft.Web/sites/shop").orElseThrow();
    private static final ArmResourceId OTHER = ArmResourceId.parse(
        "/subscriptions/sub/resourceGroups/rg2/providers/Microsoft.Web/sites/shop").orElseThrow();

    @TempDir
    Path codePath;

    private WebSitePackageStore store;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().appService().codePath()).thenReturn(codePath.toString());
        store = new WebSitePackageStore(config);
    }

    private static byte[] zip(Map<String, String> files) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(bytes)) {
            for (Map.Entry<String, String> file : files.entrySet()) {
                ZipArchiveEntry entry = new ZipArchiveEntry(file.getKey());
                if (file.getKey().equals("run.sh")) {
                    entry.setUnixMode(0100700);
                }
                zip.putArchiveEntry(entry);
                if (!entry.isDirectory()) {
                    zip.write(file.getValue().getBytes(StandardCharsets.UTF_8));
                }
                zip.closeArchiveEntry();
            }
        }
        return bytes.toByteArray();
    }

    /** The tar's entries: name to content, and name to mode under the key {@code mode:<name>}. */
    private Map<String, String> tar(ArmResourceId site, String deploymentId) throws IOException {
        Map<String, String> entries = new LinkedHashMap<>();
        try (InputStream in = store.open(site, deploymentId);
             TarArchiveInputStream tar = new TarArchiveInputStream(in)) {
            TarArchiveEntry entry;
            while ((entry = tar.getNextEntry()) != null) {
                entries.put(entry.getName(), entry.isDirectory() ? "<dir>"
                    : new String(tar.readAllBytes(), StandardCharsets.UTF_8));
                entries.put("mode:" + entry.getName(), Integer.toOctalString(entry.getMode() & 07777));
            }
        }
        return entries;
    }

    private long filesUnder(Path dir) throws IOException {
        try (Stream<Path> files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile).count();
        }
    }

    @Test
    void aZipIsKeptAsATarOfWwwroot() throws Exception {
        store.save(SHOP, "d1", new ByteArrayInputStream(zip(Map.of(
            "server.js", "console.log('hi')", "lib/", "", "lib/util.js", "x", "run.sh", "#!/bin/sh"))));

        assertTrue(store.exists(SHOP, "d1"));
        Map<String, String> entries = tar(SHOP, "d1");
        assertEquals("<dir>", entries.get("home/site/wwwroot/"));
        assertEquals("console.log('hi')", entries.get("home/site/wwwroot/server.js"));
        assertEquals("x", entries.get("home/site/wwwroot/lib/util.js"));
        assertEquals("<dir>", entries.get("home/site/wwwroot/lib/"));
        assertEquals("755", entries.get("mode:home/site/wwwroot/server.js"));
        assertEquals("700", entries.get("mode:home/site/wwwroot/run.sh"));
        assertEquals(1, filesUnder(codePath), "only the tar is kept, not the upload");
    }

    @Test
    void aBodyThatIsNotAZipIsRefusedAndLeavesNothing() throws Exception {
        assertThrows(WebSitePackageStore.InvalidPackageException.class, () -> store.save(SHOP, "d1",
            new ByteArrayInputStream("not a zip".getBytes(StandardCharsets.UTF_8))));

        assertFalse(store.exists(SHOP, "d1"));
        assertEquals(0, filesUnder(codePath));
    }

    @Test
    void anEntryOutsideWwwrootIsRefused() throws Exception {
        for (String name : new String[] {"../escape.txt", "/etc/passwd", "a/../../b", "C:/windows/x", "a\\..\\..\\b"}) {
            byte[] body = zip(Map.of(name, "x"));
            assertThrows(WebSitePackageStore.InvalidPackageException.class,
                () -> store.save(SHOP, "d1", new ByteArrayInputStream(body)), name);
        }
        assertEquals(0, filesUnder(codePath));
    }

    @Test
    void aNameWithDotsThatStaysInsideIsKept() throws Exception {
        store.save(SHOP, "d1", new ByteArrayInputStream(zip(Map.of("..hidden", "x", "a/..b/c", "y"))));

        assertEquals("x", tar(SHOP, "d1").get("home/site/wwwroot/..hidden"));
    }

    @Test
    void retainOnlyKeepsTheActivePackageOfThatSiteAlone() throws Exception {
        byte[] body = zip(Map.of("a.txt", "a"));
        store.save(SHOP, "d1", new ByteArrayInputStream(body));
        store.save(SHOP, "d2", new ByteArrayInputStream(body));
        store.save(OTHER, "d3", new ByteArrayInputStream(body));

        store.retainOnly(SHOP, "d2");

        assertFalse(store.exists(SHOP, "d1"));
        assertTrue(store.exists(SHOP, "d2"));
        assertTrue(store.exists(OTHER, "d3"), "a site of the same name in another group keeps its own packages");
    }

    @Test
    void deleteAndClearRemovePackages() throws Exception {
        byte[] body = zip(Map.of("a.txt", "a"));
        store.save(SHOP, "d1", new ByteArrayInputStream(body));
        store.save(OTHER, "d2", new ByteArrayInputStream(body));

        store.delete(SHOP);
        assertFalse(store.exists(SHOP, "d1"));
        assertTrue(store.exists(OTHER, "d2"));

        store.clear();
        assertFalse(store.exists(OTHER, "d2"));
    }
}
