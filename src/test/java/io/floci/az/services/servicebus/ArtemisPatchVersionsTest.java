package io.floci.az.services.servicebus;

import io.floci.az.config.EmulatorConfig;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The patched Artemis jars replace the same-version jars inside the sidecar image, so the library version in
 * pom.xml and the image tags in application.yml must agree. A dependabot bump of artemis-amqp-protocol or
 * proton-j without the matching image (or the other way round) fails here with a message that says which.
 */
@QuarkusTest
@DisplayName("Artemis patch versions — pom.xml, embedded jars and sidecar image tags agree")
class ArtemisPatchVersionsTest {

    @Inject
    EmulatorConfig config;

    @Test
    void serviceBusImageIsTaggedWithThePatchedArtemisVersion() {
        String image = config.services().serviceBus().artemisImage();
        assertTrue(ArtemisPatchVersions.matchesImage(image), mismatch("service-bus", image));
    }

    @Test
    void eventHubImageIsTaggedWithThePatchedArtemisVersion() {
        String image = config.services().eventHub().artemisImage();
        assertTrue(ArtemisPatchVersions.matchesImage(image), mismatch("event-hub", image));
    }

    @Test
    void embeddedPatchJarsExistForTheDeclaredVersions() {
        assertTrue(ArtemisPatchVersions.class.getResource(ArtemisPatchVersions.PROTON_PATCH_RESOURCE) != null,
                "missing " + ArtemisPatchVersions.PROTON_PATCH_RESOURCE);
        assertTrue(ArtemisPatchVersions.class.getResource(ArtemisPatchVersions.ARTEMIS_AMQP_PATCH_RESOURCE) != null,
                "missing " + ArtemisPatchVersions.ARTEMIS_AMQP_PATCH_RESOURCE);
    }

    @Test
    void noStartupWarningForTheDefaultImages() {
        assertTrue(ArtemisPatchVersions.imageMismatchWarning("sb", config.services().serviceBus().artemisImage())
                .isEmpty());
        assertTrue(ArtemisPatchVersions.imageMismatchWarning("eh", config.services().eventHub().artemisImage())
                .isEmpty());
    }

    @Test
    void startupWarningNamesTheSettingAndTheExpectedImageForAnOldPin() {
        String warning = ArtemisPatchVersions.imageMismatchWarning(
                "floci-az.services.service-bus.artemis-image", "apache/activemq-artemis:2.44.0").orElseThrow();
        assertTrue(warning.contains("floci-az.services.service-bus.artemis-image"), warning);
        assertTrue(warning.contains("apache/activemq-artemis:2.44.0"), warning);
        assertTrue(warning.contains("apache/artemis:" + ArtemisPatchVersions.ARTEMIS_VERSION), warning);
    }

    @Test
    void startupWarningForAnUntaggedOrDigestPinnedImage() {
        assertFalse(ArtemisPatchVersions.imageMismatchWarning("k", "apache/artemis").isEmpty());
        assertFalse(ArtemisPatchVersions.imageMismatchWarning("k", "apache/artemis@sha256:" + "0".repeat(64))
                .isEmpty());
    }

    @Test
    void noStartupWarningForATagPinnedToADigest() {
        String digest = "@sha256:" + "0".repeat(64);
        assertTrue(ArtemisPatchVersions.matchesImage("apache/artemis:" + ArtemisPatchVersions.ARTEMIS_VERSION + digest));
        assertTrue(ArtemisPatchVersions.matchesImage(
                "localhost:5000/apache/artemis:" + ArtemisPatchVersions.ARTEMIS_VERSION + digest));
        assertFalse(ArtemisPatchVersions.matchesImage("apache/artemis:2.44.0" + digest));
        assertFalse(ArtemisPatchVersions.matchesImage("localhost:5000/apache/artemis" + digest));
    }

    private static String mismatch(String service, String image) {
        return "floci-az.services." + service + ".artemis-image is '" + image + "' but pom.xml patches Artemis "
                + ArtemisPatchVersions.ARTEMIS_VERSION + " (proton-j " + ArtemisPatchVersions.PROTON_J_VERSION
                + "); the patched jars are copied over the same-version jars in that image, so bump both together";
    }
}
