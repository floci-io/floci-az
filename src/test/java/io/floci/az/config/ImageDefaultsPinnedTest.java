package io.floci.az.config;

import io.floci.az.services.cosmos.engine.CosmosEngineProvider;
import io.floci.az.services.cosmos.engine.impl.CassandraCosmosEngine;
import io.floci.az.services.cosmos.engine.impl.GremlinCosmosEngine;
import io.floci.az.services.cosmos.engine.impl.MongoDbCosmosEngine;
import io.floci.az.services.cosmos.engine.impl.PostgreSqlCosmosEngine;
import io.floci.az.services.vm.VmImageResolver;
import io.smallrye.config.WithDefault;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Every Docker image floci-az starts by default names an exact tag. {@code ImageCacheService} never
 * re-pulls a tag it already has, so a moving tag ({@code latest}, {@code 2025-latest}, no tag at all)
 * leaves each machine on whatever that tag pointed to on its first pull.
 */
class ImageDefaultsPinnedTest {

    /** {@code image:}, {@code default-image:}, {@code redpanda-image:} ..., not commented out. */
    private static final Pattern YAML_IMAGE = Pattern.compile("^\\s*([a-z-]*image):\\s*\"?([^\"\\s#]+)\"?");

    @Test
    void movingTagsAreRecognised() {
        assertTrue(isMovingTag("rancher/k3s:latest"));
        assertTrue(isMovingTag("mcr.microsoft.com/mssql/server:2025-latest"));
        assertTrue(isMovingTag("container-registry.oracle.com/database/free:latest-26ai"));
        assertTrue(isMovingTag("tinkerpop/gremlin-server"));
        assertTrue(isMovingTag("localhost:5000/tool"));
        assertFalse(isMovingTag("rancher/k3s:v1.37.2-k3s1"));
        assertFalse(isMovingTag("localhost:5000/tool:1.2"));
        assertFalse(isMovingTag("alpine@sha256:f59abe656b692d901e184be3445e084786602108599d2a51d229c0f5a48c71bf"));
    }

    @Test
    void applicationYmlImageDefaultsAreTagged() throws IOException {
        List<String> images = new ArrayList<>();
        List<String> moving = new ArrayList<>();
        for (String line : Files.readAllLines(Path.of("src/main/resources/application.yml"))) {
            Matcher m = YAML_IMAGE.matcher(line);
            if (m.find()) {
                images.add(m.group(2));
                if (isMovingTag(m.group(2))) {
                    moving.add(m.group(1) + ": " + m.group(2));
                }
            }
        }
        assertFalse(images.isEmpty(), "no image keys found in application.yml; is the pattern stale?");
        assertEquals(List.of(), moving, "application.yml image defaults must name an exact tag");
    }

    @Test
    void withDefaultImageValuesAreTagged() {
        List<String> images = new ArrayList<>();
        List<String> moving = new ArrayList<>();
        collect(EmulatorConfig.class, images, moving);
        assertFalse(images.isEmpty(), "no @WithDefault image found in EmulatorConfig; is the scan stale?");
        assertEquals(List.of(), moving, "@WithDefault image defaults must name an exact tag");
    }

    @Test
    void dockerBackedCosmosEngineDefaultsAreTagged() {
        List<CosmosEngineProvider> engines = List.of(new MongoDbCosmosEngine(), new PostgreSqlCosmosEngine(),
                new CassandraCosmosEngine(), new GremlinCosmosEngine());
        List<String> moving = new ArrayList<>();
        for (CosmosEngineProvider engine : engines) {
            String image = engine.engine().defaultImage();
            if (isMovingTag(image)) {
                moving.add(engine.supportedApi() + " = " + image);
            }
        }
        assertEquals(List.of(), moving, "Cosmos engine default images must name an exact tag");
    }

    @Test
    void vmImageResolverNeverReturnsAMovingTag() {
        VmImageResolver resolver = new VmImageResolver();
        List<Map<String, Object>> references = List.of(
                Map.of("publisher", "alpine", "offer", "alpine", "sku", "3"),
                Map.of("publisher", "canonical", "offer", "ubuntu-24_04-lts", "sku", "server"),
                Map.of("publisher", "debian", "offer", "debian-13", "sku", "13"),
                Map.of("publisher", "MicrosoftWindowsServer", "offer", "WindowsServer", "sku", "2022-datacenter"));
        for (Map<String, Object> reference : references) {
            String image = resolver.resolve(reference);
            assertFalse(isMovingTag(image), reference + " resolved to a moving tag: " + image);
        }
    }

    private static void collect(Class<?> type, List<String> images, List<String> moving) {
        for (Method method : type.getDeclaredMethods()) {
            WithDefault withDefault = method.getAnnotation(WithDefault.class);
            if (withDefault != null && method.getName().toLowerCase(Locale.ROOT).endsWith("image")) {
                images.add(withDefault.value());
                if (isMovingTag(withDefault.value())) {
                    moving.add(type.getSimpleName() + "." + method.getName() + "() = " + withDefault.value());
                }
            }
        }
        for (Class<?> nested : type.getDeclaredClasses()) {
            collect(nested, images, moving);
        }
    }

    /** No tag, or a tag that is or contains a {@code latest} word. A digest reference is pinned. */
    static boolean isMovingTag(String image) {
        if (image.contains("@sha256:")) {
            return false;
        }
        int slash = image.lastIndexOf('/');
        int colon = image.lastIndexOf(':');
        if (colon <= slash) {
            return true;
        }
        String tag = image.substring(colon + 1).toLowerCase(Locale.ROOT);
        return tag.matches("(.*[-_.])?latest([-_.].*)?");
    }
}
