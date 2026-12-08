package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.Locale;
import java.util.stream.Stream;

/**
 * The packages deployed to sites through their Kudu host, one per deployment under {@code code-path}, in a directory
 * per site. An upload is checked to be a zip whose entries all stay inside {@code /home/site/wwwroot}, then kept as a
 * tar of that directory, which is streamed into the site's container each time the container is created.
 */
@ApplicationScoped
public class WebSitePackageStore {

    private static final Logger LOG = Logger.getLogger(WebSitePackageStore.class);

    /** Where App Service on Linux puts a site's deployed content, in the container. */
    static final String WWWROOT = "home/site/wwwroot/";

    private final EmulatorConfig config;

    @Inject
    public WebSitePackageStore(EmulatorConfig config) {
        this.config = config;
    }

    /**
     * Stores {@code body}, a zip, as the package of {@code deploymentId}, streamed through disk rather than held in
     * memory.
     *
     * @throws InvalidPackageException when the body is not a zip, or names a path outside the site's content
     * @throws IOException             when the package cannot be written
     */
    public void save(ArmResourceId siteId, String deploymentId, InputStream body) throws IOException {
        Path dir = siteDir(siteId);
        Files.createDirectories(dir);
        Path zip = Files.createTempFile(dir, "upload", ".zip.partial");
        Path tar = Files.createTempFile(dir, "package", ".tar.partial");
        try {
            try (OutputStream out = Files.newOutputStream(zip)) {
                if (body != null) {
                    body.transferTo(out);
                }
            }
            validate(zip);
            try (OutputStream out = Files.newOutputStream(tar)) {
                writeTar(zip, out);
            }
            Files.move(tar, packagePath(siteId, deploymentId), StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(zip);
            Files.deleteIfExists(tar);
        }
    }

    /** Whether {@code deploymentId}'s package is on disk; a code-path that was cleared since loses it. */
    public boolean exists(ArmResourceId siteId, String deploymentId) {
        return Files.isRegularFile(packagePath(siteId, deploymentId));
    }

    /** {@code deploymentId}'s package, a tar of {@code /home/site/wwwroot}; the caller closes it. */
    public InputStream open(ArmResourceId siteId, String deploymentId) throws IOException {
        return Files.newInputStream(packagePath(siteId, deploymentId));
    }

    /**
     * Writes the zip at {@code zipPath} to {@code out} as a tar of {@code /home/site/wwwroot}: each entry under
     * {@value #WWWROOT}, with the unix mode the zip recorded, else 0755 so scripts stay runnable.
     */
    private static void writeTar(Path zipPath, OutputStream out) throws IOException {
        try (ZipFile zip = ZipFile.builder().setPath(zipPath).get();
             TarArchiveOutputStream tar = new TarArchiveOutputStream(out)) {
            tar.setLongFileMode(TarArchiveOutputStream.LONGFILE_GNU);
            tar.setBigNumberMode(TarArchiveOutputStream.BIGNUMBER_STAR);
            TarArchiveEntry root = new TarArchiveEntry(WWWROOT);
            root.setMode(040755);
            tar.putArchiveEntry(root);
            tar.closeArchiveEntry();
            Enumeration<ZipArchiveEntry> entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                String name = entryName(entry);
                TarArchiveEntry target = new TarArchiveEntry(WWWROOT + name);
                int mode = entry.getUnixMode() & 07777;
                if (entry.isDirectory()) {
                    target.setMode(040000 | (mode == 0 ? 0755 : mode));
                    tar.putArchiveEntry(target);
                } else {
                    target.setMode(0100000 | (mode == 0 ? 0755 : mode));
                    target.setSize(entry.getSize());
                    tar.putArchiveEntry(target);
                    try (InputStream in = zip.getInputStream(entry)) {
                        in.transferTo(tar);
                    }
                }
                tar.closeArchiveEntry();
            }
        }
    }

    /** Removes the site's packages other than {@code deploymentId}'s, which a new deployment superseded. */
    public void retainOnly(ArmResourceId siteId, String deploymentId) {
        Path keep = packagePath(siteId, deploymentId);
        try (Stream<Path> files = Files.list(siteDir(siteId))) {
            files.filter(path -> !path.equals(keep) && path.getFileName().toString().endsWith(".tar"))
                .forEach(path -> {
                    try {
                        Files.deleteIfExists(path);
                    } catch (IOException e) {
                        LOG.warnv("Could not delete superseded App Service package {0}: {1}", path, e.getMessage());
                    }
                });
        } catch (IOException e) {
            LOG.warnv("Could not prune App Service packages of {0}: {1}", siteId.name(), e.getMessage());
        }
    }

    /** Removes every package of the site: it was deleted. */
    public void delete(ArmResourceId siteId) {
        deleteTree(siteDir(siteId));
    }

    /** Removes every site's packages, on a state reset. */
    public void clear() {
        deleteTree(basePath());
    }

    private static void validate(Path zipPath) throws IOException {
        try (ZipFile zip = ZipFile.builder().setPath(zipPath).get()) {
            Enumeration<ZipArchiveEntry> entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                entryName(entries.nextElement());
            }
        } catch (InvalidPackageException e) {
            throw e;
        } catch (IOException e) {
            throw new InvalidPackageException("The deployed package is not a zip file: " + e.getMessage());
        }
    }

    /** The entry's path under the site's content, refusing one that is absolute or climbs out of it. */
    private static String entryName(ZipArchiveEntry entry) {
        String name = entry.getName().replace('\\', '/');
        if (name.startsWith("/") || name.matches("^[A-Za-z]:.*") || Arrays.asList(name.split("/")).contains("..")) {
            throw new InvalidPackageException("The deployed package names a path outside the site: " + name);
        }
        return name;
    }

    private Path packagePath(ArmResourceId siteId, String deploymentId) {
        return siteDir(siteId).resolve(deploymentId.replaceAll("[^A-Za-z0-9_-]", "_") + ".tar");
    }

    /** A directory per site, named for a digest of its id: the id's case and characters do not map to a path. */
    private Path siteDir(ArmResourceId siteId) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(siteId.id().toLowerCase(Locale.ROOT).getBytes(StandardCharsets.UTF_8));
            String name = siteId.name().toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9-]", "_") + "-"
                + HexFormat.of().formatHex(digest, 0, 8);
            return basePath().resolve(name);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is unavailable", e);
        }
    }

    private Path basePath() {
        return Path.of(config.services().appService().codePath()
            .replace("${user.home}", System.getProperty("user.home")));
    }

    private static void deleteTree(Path dir) {
        if (!Files.exists(dir)) {
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.delete(path);
                } catch (IOException e) {
                    LOG.warnv("Could not delete App Service package file {0}: {1}", path, e.getMessage());
                }
            });
        } catch (IOException e) {
            LOG.warnv("Could not delete App Service packages under {0}: {1}", dir, e.getMessage());
        }
    }

    /** A deployed body that is not a zip, or names a path outside the site's content. */
    static final class InvalidPackageException extends RuntimeException {
        InvalidPackageException(String message) {
            super(message);
        }
    }
}
