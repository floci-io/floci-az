package io.floci.az.services.web;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.arm.ArmResourceId;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.apache.commons.compress.archivers.tar.TarConstants;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipFile;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.Enumeration;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;

/**
 * The packages deployed to sites through their Kudu host, one per deployment under {@code code-path}, in a directory
 * per site. An upload is checked to be a zip whose entries, and the targets of its symlinks, all stay inside
 * {@code /home/site/wwwroot} and whose every entry reads, then kept as a tar of that directory, which is streamed into
 * the site's container each time the container is created.
 */
@ApplicationScoped
public class WebSitePackageStore {

    /** How the id of a package fetched for {@code WEBSITE_RUN_FROM_PACKAGE} starts: never a deployment's id. */
    public static final String FETCHED_PREFIX = "url-";

    private static final Logger LOG = Logger.getLogger(WebSitePackageStore.class);

    /** Where App Service on Linux puts a site's deployed content, in the container. */
    static final String WWWROOT = "home/site/wwwroot/";
    /** The name of a site's directory, as {@link #siteDir} makes it: only these are the store's own. */
    private static final Pattern SITE_DIR = Pattern.compile("[a-z0-9_-]+-[0-9a-f]{16}");

    private final EmulatorConfig config;
    /**
     * One deployment at a time per site or slot, as in Kudu, which answers a second one 409. A slot swap holds the
     * lock of both sides, so a deployment cannot store its package on one side and its record on the other.
     */
    private final Map<String, ReentrantLock> deploying = new ConcurrentHashMap<>();

    @Inject
    public WebSitePackageStore(EmulatorConfig config) {
        this.config = config;
    }

    /**
     * Stores {@code body}, a zip, as the package of {@code deploymentId}, streamed through disk rather than held in
     * memory.
     *
     * @throws InvalidPackageException when the body is not a zip, names a path outside the site's content, or has an
     *                                 entry that does not read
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
     * {@value #WWWROOT}, with the unix mode the zip recorded, else 0755 so scripts stay runnable. A symlink stays a
     * symlink, as {@code node_modules/.bin} needs.
     */
    private static void writeTar(Path zipPath, OutputStream out) throws IOException {
        try (ZipFile zip = ZipFile.builder().setPath(zipPath).get();
             java.util.zip.ZipFile data = new java.util.zip.ZipFile(zipPath.toFile());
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
                if (entry.isUnixSymlink()) {
                    target = new TarArchiveEntry(WWWROOT + name, TarConstants.LF_SYMLINK);
                    target.setLinkName(symlinkOf(data, entry));
                    target.setMode(0120777);
                    tar.putArchiveEntry(target);
                } else if (entry.isDirectory()) {
                    target.setMode(040000 | (mode == 0 ? 0755 : mode));
                    tar.putArchiveEntry(target);
                } else {
                    target.setMode(0100000 | (mode == 0 ? 0755 : mode));
                    target.setSize(entry.getSize());
                    tar.putArchiveEntry(target);
                    try (InputStream in = dataOf(data, entry)) {
                        in.transferTo(tar);
                    }
                }
                tar.closeArchiveEntry();
            }
        }
    }

    /**
     * Removes the site's packages other than those of {@code deploymentIds}, which new deployments superseded. A
     * package fetched for {@code WEBSITE_RUN_FROM_PACKAGE} ({@link #FETCHED_PREFIX}) is no deployment, and is left to
     * the start that fetched it, which removes it once copied.
     */
    public void retainOnly(ArmResourceId siteId, Collection<String> deploymentIds) {
        Set<Path> keep = deploymentIds.stream().map(id -> packagePath(siteId, id)).collect(Collectors.toSet());
        try (Stream<Path> files = Files.list(siteDir(siteId))) {
            files.filter(path -> !keep.contains(path) && path.getFileName().toString().endsWith(".tar")
                    && !path.getFileName().toString().startsWith(FETCHED_PREFIX))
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

    /** Removes {@code deploymentId}'s package, if it is on disk. */
    public void remove(ArmResourceId siteId, String deploymentId) {
        try {
            Files.deleteIfExists(packagePath(siteId, deploymentId));
        } catch (IOException e) {
            LOG.warnv("Could not delete App Service package {0} of {1}: {2}", deploymentId, siteId.name(),
                e.getMessage());
        }
    }

    /** The lock a deployment to {@code siteId}, or a swap that moves its packages, holds. */
    public ReentrantLock deploymentLock(ArmResourceId siteId) {
        return deploying.computeIfAbsent(siteId.canonicalKey(), ignored -> new ReentrantLock());
    }

    /** Whether {@link #deploymentLock} has made a lock for {@code siteId}; for tests. */
    boolean hasDeploymentLock(ArmResourceId siteId) {
        return deploying.containsKey(siteId.canonicalKey());
    }

    /**
     * Exchanges the packages of two sites, or of a site and one of its slots, as a slot swap moves deployed content:
     * the deployment ids stay the same, so each side's records move with them. The caller holds both sides'
     * {@link #deploymentLock}.
     *
     * @throws IOException when a directory cannot be moved; the packages are then put back where they were. Also
     *                     when an earlier swap left a side's packages parked, which this one leaves in place rather
     *                     than delete the only copy of them
     */
    public void swap(ArmResourceId first, ArmResourceId second) throws IOException {
        Path one = siteDir(first);
        Path two = siteDir(second);
        Path parked = one.resolveSibling(one.getFileName() + ".swap");
        if (Files.exists(parked, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("an earlier swap left packages parked in " + parked.getFileName()
                + "; move them back to " + one.getFileName() + " or " + two.getFileName() + " before swapping");
        }
        boolean oneMoved = false;
        boolean twoMoved = false;
        try {
            if (Files.exists(one)) {
                Files.move(one, parked);
                oneMoved = true;
            }
            if (Files.exists(two)) {
                Files.move(two, one);
                twoMoved = true;
            }
            if (oneMoved) {
                Files.move(parked, two);
            }
        } catch (IOException e) {
            if (twoMoved && !Files.exists(two)) {
                Files.move(one, two);
            }
            if (oneMoved && Files.exists(parked)) {
                Files.move(parked, one);
            }
            throw e;
        }
    }

    /** Removes every package of the site: it was deleted. */
    public void delete(ArmResourceId siteId) {
        deleteTree(siteDir(siteId));
    }

    /**
     * Removes every site's packages, on a state reset: the site directories this store made under {@code code-path},
     * and nothing else there, as {@code code-path} may be a directory other files share.
     */
    public void clear() {
        Path base = basePath();
        if (!Files.isDirectory(base)) {
            return;
        }
        try (Stream<Path> children = Files.list(base)) {
            children.filter(path -> Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    && SITE_DIR.matcher(path.getFileName().toString()).matches())
                .forEach(WebSitePackageStore::deleteTree);
        } catch (IOException e) {
            LOG.warnv("Could not clear App Service packages under {0}: {1}", base, e.getMessage());
        }
    }

    /**
     * Reads the whole zip, so a package that would fail while it is converted fails here instead, as an invalid
     * package: every entry's path and symlink target, and every file's data, which must decompress to the size the
     * zip records for it.
     */
    private static void validate(Path zipPath) throws IOException {
        ZipFile zip;
        java.util.zip.ZipFile data;
        try {
            zip = ZipFile.builder().setPath(zipPath).get();
        } catch (IOException e) {
            throw new InvalidPackageException("The deployed package is not a zip file: " + e.getMessage());
        }
        try {
            data = new java.util.zip.ZipFile(zipPath.toFile());
        } catch (IOException e) {
            zip.close();
            throw new InvalidPackageException("The deployed package is not a zip file: " + e.getMessage());
        }
        try (zip; data) {
            Enumeration<ZipArchiveEntry> entries = zip.getEntries();
            while (entries.hasMoreElements()) {
                ZipArchiveEntry entry = entries.nextElement();
                String name = entryName(entry);
                if (entry.isDirectory()) {
                    continue;
                }
                long size;
                try (InputStream in = dataOf(data, entry)) {
                    size = in.transferTo(OutputStream.nullOutputStream());
                } catch (IOException e) {
                    throw new InvalidPackageException("The deployed package's entry " + name + " cannot be read: "
                        + e.getMessage());
                }
                if (entry.getSize() >= 0 && size != entry.getSize()) {
                    throw new InvalidPackageException("The deployed package's entry " + name + " holds " + size
                        + " bytes, not the " + entry.getSize() + " its zip records.");
                }
                if (entry.isUnixSymlink()) {
                    symlinkTarget(name, symlinkOf(data, entry));
                }
            }
        }
    }

    /**
     * An entry's data, read through the JDK's zip reader, which reads the stored and deflated entries App Service
     * packages use and refuses the rest. commons-compress's own reader is kept to the entries' unix modes: reading
     * data through it reaches its xz and zstd codecs, whose optional libraries the native image does not have.
     */
    private static InputStream dataOf(java.util.zip.ZipFile data, ZipArchiveEntry entry) throws IOException {
        ZipEntry jdkEntry = data.getEntry(entry.getName());
        if (jdkEntry == null) {
            throw new IOException("the entry is missing from the zip's central directory");
        }
        return data.getInputStream(jdkEntry);
    }

    /** A symlink entry's target: its data, as App Service's zip tools write it. */
    private static String symlinkOf(java.util.zip.ZipFile data, ZipArchiveEntry entry) throws IOException {
        try (InputStream in = dataOf(data, entry)) {
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
    }

    /**
     * Refuses a symlink whose target is absolute or leads out of the site's content, resolved from the link's own
     * directory, as the container would.
     */
    private static void symlinkTarget(String name, String target) {
        String link = target.replace('\\', '/');
        if (link.isEmpty() || link.startsWith("/") || link.matches("^[A-Za-z]:.*")) {
            throw new InvalidPackageException("The deployed package's symlink " + name + " points outside the site: "
                + target);
        }
        List<String> path = new ArrayList<>(Arrays.asList(name.split("/")));
        path.removeLast();
        for (String segment : link.split("/")) {
            if ("..".equals(segment)) {
                if (path.isEmpty()) {
                    throw new InvalidPackageException("The deployed package's symlink " + name
                        + " points outside the site: " + target);
                }
                path.removeLast();
            } else if (!segment.isEmpty() && !".".equals(segment)) {
                path.add(segment);
            }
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
