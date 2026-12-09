package io.floci.az.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.util.Map;

/**
 * Runs App Service in real mode: a request to a container site's host starts the site's image in Docker
 * ({@code floci-az.services.app-service.mocked=false}; the default is mocked).
 *
 * <p>Used by {@code WebSiteHostingDockerTest}. Quarkus builds one application per distinct profile class, and each
 * costs every CI run about 4 seconds, so a class that needs exactly these overrides shares this profile.
 */
public class AppServiceContainersProfile implements QuarkusTestProfile {

    @Override
    public Map<String, String> getConfigOverrides() {
        return Map.of("floci-az.services.app-service.mocked", "false");
    }
}
