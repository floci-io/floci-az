package io.floci.az.services.web;

import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.services.web.HostedSite.ConnectionString;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSiteContainerTest {

    private static final ArmResourceId ID = ArmResourceId.parse(
        "/subscriptions/sub/resourceGroups/rg-web/providers/Microsoft.Web/sites/shop").orElseThrow();
    private static final String HOST = "shop.azurewebsites.net";

    private static HostedSite site(String linuxFxVersion, String appCommandLine, Map<String, String> appSettings,
                                   Map<String, ConnectionString> connectionStrings) {
        return new HostedSite(ID, "shop", "eastus", true, false, linuxFxVersion, appCommandLine, appSettings,
            connectionStrings);
    }

    private static WebSiteContainer container(String linuxFxVersion, String appCommandLine,
                                              Map<String, String> appSettings) {
        return WebSiteContainer.of(site(linuxFxVersion, appCommandLine, appSettings, Map.of()), HOST).orElseThrow();
    }

    @Test
    void aDockerLinuxFxVersionNamesTheImageInAnyCase() {
        assertEquals("nginx:1.27", container("DOCKER|nginx:1.27", null, Map.of()).image());
        assertEquals("mcr.microsoft.com/appsvc/staticsite:latest",
            container("docker|mcr.microsoft.com/appsvc/staticsite:latest", null, Map.of()).image());
    }

    /** azurerm writes the registry it was given into linuxFxVersion; Docker pulls Hub images without their host. */
    @Test
    void aDockerHubHostIsDroppedFromTheImage() {
        assertEquals("hashicorp/http-echo:latest",
            container("DOCKER|index.docker.io/hashicorp/http-echo:latest", null, Map.of()).image());
        assertEquals("nginx", container("DOCKER|Docker.io/nginx", null, Map.of()).image());
        assertEquals("nginx:1", container("DOCKER|registry-1.docker.io/nginx:1", null, Map.of()).image());
        assertEquals("myregistry.azurecr.io/app:v1",
            container("DOCKER|myregistry.azurecr.io/app:v1", null, Map.of()).image());
        assertEquals("ghcr.io/docker.io/app", container("DOCKER|ghcr.io/docker.io/app", null, Map.of()).image());
    }

    @Test
    void aCodeStackOrAnEmptyImageRunsNoContainer() {
        assertEquals(Optional.empty(), WebSiteContainer.of(site("PYTHON|3.12", null, Map.of(), Map.of()), HOST));
        assertEquals(Optional.empty(), WebSiteContainer.of(site("DOCKER|  ", null, Map.of(), Map.of()), HOST));
        assertEquals(Optional.empty(), WebSiteContainer.of(site(null, null, Map.of(), Map.of()), HOST));
        assertFalse(WebSiteContainer.isContainerSite("COMPOSE|dmVyc2lvbjogJzMn"));
        assertTrue(WebSiteContainer.isContainerSite("Docker|nginx"));
    }

    @Test
    void thePortIsWebsitesPortOrEighty() {
        assertEquals(80, container("DOCKER|nginx", null, Map.of()).port());
        assertEquals(80, container("DOCKER|nginx", null, Map.of("WEBSITES_PORT", " ")).port());
        assertEquals(8080, container("DOCKER|nginx", null, Map.of("WEBSITES_PORT", " 8080 ")).port());
    }

    @Test
    void aWebsitesPortThatIsNoPortIsRefused() {
        HostedSite word = site("DOCKER|nginx", null, Map.of("WEBSITES_PORT", "http"), Map.of());
        HostedSite tooLarge = site("DOCKER|nginx", null, Map.of("WEBSITES_PORT", "70000"), Map.of());
        assertThrows(IllegalArgumentException.class, () -> WebSiteContainer.of(word, HOST));
        assertThrows(IllegalArgumentException.class, () -> WebSiteContainer.of(tooLarge, HOST));
    }

    @Test
    void theEnvironmentCarriesTheSiteThenItsConnectionStringsThenItsAppSettings() {
        WebSiteContainer container = WebSiteContainer.of(site("DOCKER|nginx", null,
            Map.of("ZETA", "z", "ALPHA", "a=b"),
            Map.of("orders", new ConnectionString("Server=db", "SQLAzure"),
                "cache", new ConnectionString("redis:6379", "RedisCache"),
                "legacy", new ConnectionString("x", "ApiHub"))), HOST).orElseThrow();

        assertEquals(List.of(
            "WEBSITE_SITE_NAME=shop",
            "WEBSITE_HOSTNAME=shop.azurewebsites.net",
            "WEBSITE_RESOURCE_GROUP=rg-web",
            "REDISCACHECONNSTR_cache=redis:6379",
            "CUSTOMCONNSTR_legacy=x",
            "SQLAZURECONNSTR_orders=Server=db",
            "ALPHA=a=b",
            "ZETA=z"), container.environment());
    }

    @Test
    void theAppCommandLineIsSplitAsAShellWould() {
        assertEquals(List.of(), WebSiteContainer.command(null));
        assertEquals(List.of(), WebSiteContainer.command("   "));
        assertEquals(List.of("-listen=:5678", "-text=hello world"),
            WebSiteContainer.command("  -listen=:5678   \"-text=hello world\" "));
        assertEquals(List.of("sh", "-c", "echo \"$HOME\" && run"),
            WebSiteContainer.command("sh -c 'echo \"$HOME\" && run'"));
        assertEquals(List.of("a b", "", "c\"d"), WebSiteContainer.command("a\\ b '' c\\\"d"));
    }

    /** Inside double quotes a shell keeps a backslash unless it escapes $, `, ", \ or a newline. */
    @Test
    void aBackslashInDoubleQuotesIsKeptBeforeAnOrdinaryCharacter() {
        assertEquals(List.of("grep", "^a\\.b\\d$"), WebSiteContainer.command("grep \"^a\\.b\\d$\""));
        assertEquals(List.of("$HOME \"x\" \\"), WebSiteContainer.command("\"\\$HOME \\\"x\\\" \\\\\""));
        assertEquals(List.of("ab"), WebSiteContainer.command("\"a\\\nb\""));
        assertEquals(List.of("ab", "c"), WebSiteContainer.command("a\\\nb c"));
    }

    @Test
    void containersStartedTheSameWayAreEqual() {
        WebSiteContainer first = container("DOCKER|nginx", "nginx -g 'daemon off;'", Map.of("A", "1"));
        assertEquals(first, container("DOCKER|nginx", "nginx -g 'daemon off;'", Map.of("A", "1")));
        assertNotEquals(first, container("DOCKER|nginx", "nginx -g 'daemon off;'", Map.of("A", "2")));
        assertNotEquals(first, container("DOCKER|nginx:2", "nginx -g 'daemon off;'", Map.of("A", "1")));
    }
}
