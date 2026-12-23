package io.floci.az.core.docker;

import io.floci.az.services.servicebus.ArtemisReadinessProbe;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

@QuarkusTest
@DisplayName("Artemis broker started with a chosen heap (Docker required)")
class ArtemisHeapDockerTest {

    private static final String NAME = "floci-az-artemis-heap-test";
    private static final int AMQP_PORT = 5672;

    @Inject
    ContainerBuilder containerBuilder;

    @Inject
    ContainerLifecycleManager lifecycle;

    @Test
    void thePinnedImageStartsWithTheGeneratedArguments() throws Exception {
        boolean docker = Files.exists(Paths.get("/var/run/docker.sock")) || System.getenv("DOCKER_HOST") != null;
        assumeTrue(docker, "Docker is not available: skipping the broker start");
        lifecycle.removeIfExists(NAME);
        ContainerSpec spec = containerBuilder.newContainer("apache/artemis:2.57.0")
                .withName(NAME)
                .withEnv("ANONYMOUS_LOGIN", "true")
                .withEnv("EXTRA_ARGS", "--no-autotune --nio")
                .withEnv("JAVA_ARGS", ArtemisJavaArgs.withHeap("384m"))
                .withDynamicPort(AMQP_PORT)
                .build();
        try {
            ContainerLifecycleManager.ContainerInfo broker = lifecycle.createAndStart(spec);
            ArtemisReadinessProbe.awaitAmqp(broker.getEndpoint(AMQP_PORT), 120);

            String commandLines = lifecycle.execInContainer(broker.containerId(),
                    "sh", "-c", "cat /proc/[0-9]*/cmdline | tr '\\0' '\\n'").output();

            assertEquals(List.of("-Xms384m", "-Xmx384m"),
                    commandLines.lines().filter(arg -> arg.startsWith("-Xm")).distinct().sorted().toList(),
                    commandLines);
        } finally {
            lifecycle.removeIfExists(NAME);
        }
    }
}
