package io.floci.az.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * Runs Azure Container Apps in real mode: a revision's replicas start as Docker containers
 * ({@code floci-az.services.container-apps.mocked=false}; the default is mocked).
 *
 * <p>Used by {@code ContainerAppsAcrImageDockerTest} and the {@code ContainerAppGatewayBackend*} tests. Quarkus builds
 * one application per distinct profile class, and each costs every CI run about 4 seconds, so a class that needs
 * exactly these overrides shares this profile.
 */
public class ContainerAppsContainersProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci-az.services.container-apps.mocked", "false");
    }
}
