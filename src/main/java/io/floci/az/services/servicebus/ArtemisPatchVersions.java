package io.floci.az.services.servicebus;

import java.io.IOException;
import java.io.InputStream;
import java.util.Optional;
import java.util.Properties;

/**
 * The Artemis and proton-j versions the build patched, read from the {@code artemis/patch-versions.properties}
 * file the Maven build writes next to the patch jars. The patched jars replace the same-version jars inside the
 * Artemis sidecar image, so the resource names below, the paths inside the container and the image tag in
 * {@code application.yml} must all agree; keeping the versions in one place (the pom) makes a bump a two-line
 * change and lets {@code ArtemisPatchVersionsTest} catch a library bump that forgot the image.
 */
public final class ArtemisPatchVersions {

    private static final String VERSIONS_RESOURCE = "/artemis/patch-versions.properties";
    private static final Properties VERSIONS = load();

    public static final String ARTEMIS_VERSION = require("artemis.version");
    public static final String PROTON_J_VERSION = require("proton-j.version");

    /** Embedded resource holding the patched proton-j jar. */
    public static final String PROTON_PATCH_RESOURCE =
            "/artemis/proton-j-" + PROTON_J_VERSION + "-floci-az-proton-patch.jar";
    /** Embedded resource holding the patched artemis-amqp-protocol jar. */
    public static final String ARTEMIS_AMQP_PATCH_RESOURCE =
            "/artemis/artemis-amqp-protocol-" + ARTEMIS_VERSION + "-floci-az-artemis-amqp-patch.jar";
    /** Where the stock proton-j jar lives inside the {@code apache/artemis} image. */
    public static final String PROTON_J_CONTAINER_PATH =
            "/opt/artemis/lib/proton-j-" + PROTON_J_VERSION + ".jar";
    /** Where the stock artemis-amqp-protocol jar lives inside the {@code apache/artemis} image. */
    public static final String ARTEMIS_AMQP_CONTAINER_PATH =
            "/opt/artemis/lib/artemis-amqp-protocol-" + ARTEMIS_VERSION + ".jar";

    private ArtemisPatchVersions() {
    }

    /**
     * True when {@code imageRef} (e.g. {@code apache/artemis:2.57.0}) is tagged with the patched Artemis version. A
     * digest after the tag ({@code apache/artemis:2.57.0@sha256:...}) is ignored; a bare digest names no version.
     */
    public static boolean matchesImage(String imageRef) {
        int at = imageRef.indexOf('@');
        String tagged = at < 0 ? imageRef : imageRef.substring(0, at);
        int colon = tagged.lastIndexOf(':');
        if (colon < 0 || tagged.lastIndexOf('/') > colon) {
            return false;
        }
        String tag = tagged.substring(colon + 1);
        return tag.equals(ARTEMIS_VERSION) || tag.startsWith(ARTEMIS_VERSION + "-");
    }

    /**
     * The startup warning for an {@code artemis-image} the patches were not built for, or empty when the tag
     * matches. The patched jars are copied to fixed paths inside the image, so an image of another version (or
     * the old {@code apache/activemq-artemis} image, which installs under {@code /opt/activemq-artemis}) keeps
     * its stock jars and the SDK data plane fails without saying why.
     *
     * @param configKey the property that set the image, e.g. {@code floci-az.services.service-bus.artemis-image}
     */
    public static Optional<String> imageMismatchWarning(String configKey, String imageRef) {
        if (matchesImage(imageRef)) {
            return Optional.empty();
        }
        return Optional.of(configKey + " is '" + imageRef + "', but floci-az patches Artemis " + ARTEMIS_VERSION
                + " (proton-j " + PROTON_J_VERSION + ") and copies the patched jars to " + ARTEMIS_AMQP_CONTAINER_PATH
                + " and " + PROTON_J_CONTAINER_PATH + ". An image of another version or layout keeps its stock jars,"
                + " and SDK clients can fail. Use apache/artemis:" + ARTEMIS_VERSION + ".");
    }

    private static Properties load() {
        Properties properties = new Properties();
        try (InputStream stream = ArtemisPatchVersions.class.getResourceAsStream(VERSIONS_RESOURCE)) {
            if (stream == null) {
                throw new IllegalStateException("Embedded Artemis resource not found: " + VERSIONS_RESOURCE
                        + " (written by the package-servicebus-artemis-patches step in pom.xml)");
            }
            properties.load(stream);
        } catch (IOException e) {
            throw new IllegalStateException("Could not read " + VERSIONS_RESOURCE, e);
        }
        return properties;
    }

    private static String require(String key) {
        String value = VERSIONS.getProperty(key);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException(VERSIONS_RESOURCE + " is missing " + key);
        }
        return value.trim();
    }
}
