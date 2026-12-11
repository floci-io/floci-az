package io.floci.az.services.web;

import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.services.web.HostedSite.ConnectionString;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class WebSiteContainerTest {

    private static final ArmResourceId ID = ArmResourceId.parse(
        "/subscriptions/sub/resourceGroups/rg-web/providers/Microsoft.Web/sites/shop").orElseThrow();
    private static final String HOST = "shop.azurewebsites.net";

    private static HostedSite site(String linuxFxVersion, String appCommandLine, Map<String, String> appSettings,
                                   Map<String, ConnectionString> connectionStrings) {
        return new HostedSite(ID, "shop", "eastus", true, false, false, linuxFxVersion, appCommandLine,
            appSettings, connectionStrings, null);
    }

    private static HostedSite codeSite(String linuxFxVersion, String appCommandLine, Map<String, String> appSettings,
                                       String deployment) {
        return new HostedSite(ID, "shop", "eastus", true, false, false, linuxFxVersion, appCommandLine,
            appSettings, Map.of(), deployment);
    }

    private static WebSiteContainer container(String linuxFxVersion, String appCommandLine,
                                              Map<String, String> appSettings) {
        return WebSiteContainer.of(site(linuxFxVersion, appCommandLine, appSettings, Map.of()), HOST);
    }

    private static WebSiteContainer code(String linuxFxVersion, String appCommandLine,
                                         Map<String, String> appSettings) {
        return WebSiteContainer.of(codeSite(linuxFxVersion, appCommandLine, appSettings, "d1"), HOST);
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
    void anEmptyImageOrAStackFlociAzDoesNotRunIsRefusedWithTheReason() {
        IllegalArgumentException empty = assertThrows(IllegalArgumentException.class,
            () -> WebSiteContainer.of(site("DOCKER|  ", null, Map.of(), Map.of()), HOST));
        assertTrue(empty.getMessage().contains("names no image"), empty.getMessage());
        for (String unsupported : new String[] {null, "PHP|8.3", "TOMCAT|10.0-java17", "COMPOSE|dmVyc2lvbjogJzMn"}) {
            IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> WebSiteContainer.of(codeSite(unsupported, null, Map.of(), "d1"), HOST));
            assertTrue(refused.getMessage().contains("NODE, PYTHON, DOTNETCORE or JAVA"), refused.getMessage());
        }
        assertFalse(WebSiteContainer.isContainerSite("COMPOSE|dmVyc2lvbjogJzMn"));
        assertTrue(WebSiteContainer.isContainerSite("Docker|nginx"));
    }

    @Test
    void aCodeSiteWithNothingDeployedHasNoContent() {
        assertThrows(WebSiteContainer.NoContentException.class,
            () -> WebSiteContainer.of(codeSite("NODE|20-lts", null, Map.of(), null), HOST));
    }

    @Test
    void aCodeStackRunsItsOfficialImage() {
        assertEquals("node:20-slim", code("NODE|20-lts", null, Map.of()).image());
        assertEquals("node:22-slim", code("node|22-lts", null, Map.of()).image());
        assertEquals("python:3.12-slim", code("PYTHON|3.12", null, Map.of()).image());
        assertEquals("mcr.microsoft.com/dotnet/aspnet:8.0", code("DOTNETCORE|8.0", null, Map.of()).image());
        assertEquals("eclipse-temurin:17-jre", code("JAVA|17-java17", null, Map.of()).image());
        assertEquals("eclipse-temurin:21-jre", code("JAVA|21-java21", null, Map.of()).image());
    }

    @Test
    void aCodeSiteRunsItsDeploymentOnPort8080WithItsStackPortVariables() {
        WebSiteContainer node = code("NODE|20-lts", null, Map.of());
        assertEquals(8080, node.port());
        assertEquals("d1", node.deploymentId());
        assertTrue(node.environment().contains("PORT=8080"), node.environment().toString());
        assertEquals(3000, code("NODE|20-lts", null, Map.of("WEBSITES_PORT", "3000")).port());
        assertTrue(code("DOTNETCORE|8.0", null, Map.of()).environment().contains("ASPNETCORE_URLS=http://+:8080"));
        assertTrue(code("JAVA|17-java17", null, Map.of("WEBSITES_PORT", "9000")).environment()
            .contains("SERVER_PORT=9000"));
        assertNull(container("DOCKER|nginx", null, Map.of()).deploymentId());
        assertFalse(container("DOCKER|nginx", null, Map.of()).environment().contains("PORT=80"));
    }

    @Test
    void anAppSettingOverridesAStackVariableByComingLater() {
        List<String> environment = code("DOTNETCORE|8.0", null, Map.of("ASPNETCORE_URLS", "http://+:5000"))
            .environment();
        assertTrue(environment.indexOf("ASPNETCORE_URLS=http://+:5000") > environment.indexOf(
            "ASPNETCORE_URLS=http://+:8080"), environment.toString());
    }

    @Test
    void theReadOnlyPortsFollowWebsitesPortWhateverTheAppSettings() {
        List<String> node = code("NODE|20-lts", null, Map.of("PORT", "1234", "WEBSITES_PORT", "3000")).environment();
        assertTrue(node.contains("PORT=3000"), node.toString());
        assertFalse(node.contains("PORT=1234"), node.toString());
        List<String> java = code("JAVA|17-java17", null, Map.of("SERVER_PORT", "1234", "PORT", "1")).environment();
        assertTrue(java.contains("SERVER_PORT=8080") && java.contains("PORT=8080"), java.toString());
        assertFalse(java.contains("SERVER_PORT=1234") || java.contains("PORT=1"), java.toString());
        assertTrue(container("DOCKER|nginx", null, Map.of("PORT", "1234")).environment().contains("PORT=1234"));
    }

    @Test
    void aCodeSiteStartsItsCommandLineInWwwrootThroughAShell() {
        List<String> command = code("PYTHON|3.12", "gunicorn --bind=0.0.0.0 app:app", Map.of()).command();
        assertEquals(List.of("sh", "-c", "cd /home/site/wwwroot || exit 1\ngunicorn --bind=0.0.0.0 app:app"),
            command);
    }

    @Test
    void aCodeSiteWithoutACommandLineStartsTheStacksWay() {
        assertTrue(code("NODE|20-lts", null, Map.of()).command().get(2).contains("exec npm start"));
        assertTrue(code("PYTHON|3.12", null, Map.of()).command().get(2).contains("exec gunicorn"));
        assertTrue(code("DOTNETCORE|8.0", null, Map.of()).command().get(2).contains("*.runtimeconfig.json"));
        assertTrue(code("JAVA|17-java17", null, Map.of()).command().get(2).contains("java -jar app.jar"));
    }

    @Test
    void theBuildSettingInstallsDependenciesFirst() {
        String built = code("NODE|20-lts", "node server.js", Map.of("SCM_DO_BUILD_DURING_DEPLOYMENT", "true"))
            .command().get(2);
        assertTrue(built.indexOf("npm install") < built.indexOf("node server.js"), built);
        assertTrue(code("PYTHON|3.12", null, Map.of("SCM_DO_BUILD_DURING_DEPLOYMENT", "1")).command().get(2)
            .contains("pip install --no-cache-dir -r requirements.txt"));
        assertFalse(code("NODE|20-lts", null, Map.of()).command().get(2).contains("npm install"));
        assertFalse(code("JAVA|17-java17", null, Map.of("SCM_DO_BUILD_DURING_DEPLOYMENT", "true")).command().get(2)
            .contains("install"));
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
                "legacy", new ConnectionString("x", "ApiHub"))), HOST);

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
    void onlyAnHttpValueOfRunFromPackageIsAUrl() {
        assertEquals("https://x/app.zip", WebSiteContainer.runFromPackageUrl(
            Map.of("WEBSITE_RUN_FROM_PACKAGE", " https://x/app.zip ")));
        assertEquals("HTTP://x/a.zip", WebSiteContainer.runFromPackageUrl(
            Map.of("WEBSITE_RUN_FROM_PACKAGE", "HTTP://x/a.zip")));
        assertNull(WebSiteContainer.runFromPackageUrl(Map.of("WEBSITE_RUN_FROM_PACKAGE", "1")));
        assertNull(WebSiteContainer.runFromPackageUrl(Map.of("WEBSITE_RUN_FROM_PACKAGE", "0")));
        assertNull(WebSiteContainer.runFromPackageUrl(Map.of()));
        assertTrue(WebSiteContainer.runsFromPackage(Map.of("WEBSITE_RUN_FROM_PACKAGE", "1")));
        assertTrue(WebSiteContainer.runsFromPackage(Map.of("WEBSITE_RUN_FROM_PACKAGE", "https://x/a.zip")));
        assertFalse(WebSiteContainer.runsFromPackage(Map.of("WEBSITE_RUN_FROM_PACKAGE", "0")));
    }

    @Test
    void aPackageUrlRunsWithoutADeployment() {
        WebSiteContainer container = WebSiteContainer.of(codeSite("NODE|20-lts", null,
            Map.of("WEBSITE_RUN_FROM_PACKAGE", "https://acct.blob.core.windows.net/c/app.zip?sv=1"), null), HOST);

        assertEquals("https://acct.blob.core.windows.net/c/app.zip?sv=1", container.packageUrl());
        assertNull(container.deploymentId());
    }

    @Test
    void aPackageUrlTakesThePlaceOfTheActiveDeployment() {
        WebSiteContainer container = WebSiteContainer.of(codeSite("NODE|20-lts", null,
            Map.of("WEBSITE_RUN_FROM_PACKAGE", "https://x/app.zip"), "d1"), HOST);

        assertEquals("https://x/app.zip", container.packageUrl());
        assertNull(container.deploymentId());
    }

    @Test
    void runFromPackageOneRunsTheActiveDeploymentAndNeedsOne() {
        Map<String, String> settings = Map.of("WEBSITE_RUN_FROM_PACKAGE", "1");
        assertEquals("d1", code("NODE|20-lts", null, settings).deploymentId());
        assertNull(code("NODE|20-lts", null, settings).packageUrl());
        assertThrows(WebSiteContainer.NoContentException.class,
            () -> WebSiteContainer.of(codeSite("NODE|20-lts", null, settings, null), HOST));
    }

    @Test
    void aSiteThatRunsFromAPackageIsNotBuilt() {
        for (String runFromPackage : new String[] {"1", "https://x/app.zip"}) {
            String script = code("NODE|20-lts", null, Map.of("SCM_DO_BUILD_DURING_DEPLOYMENT", "true",
                "WEBSITE_RUN_FROM_PACKAGE", runFromPackage)).command().get(2);
            assertFalse(script.contains("npm install"), script);
        }
    }

    @Test
    void aContainerSiteIgnoresRunFromPackage() {
        WebSiteContainer container = container("DOCKER|nginx", null,
            Map.of("WEBSITE_RUN_FROM_PACKAGE", "https://x/app.zip"));

        assertNull(container.packageUrl());
        assertNull(container.deploymentId());
    }

    @Test
    void containersStartedTheSameWayAreEqual() {
        WebSiteContainer first = container("DOCKER|nginx", "nginx -g 'daemon off;'", Map.of("A", "1"));
        assertEquals(first, container("DOCKER|nginx", "nginx -g 'daemon off;'", Map.of("A", "1")));
        assertNotEquals(first, container("DOCKER|nginx", "nginx -g 'daemon off;'", Map.of("A", "2")));
        assertNotEquals(first, container("DOCKER|nginx:2", "nginx -g 'daemon off;'", Map.of("A", "1")));
        WebSiteContainer deployed = code("NODE|20-lts", null, Map.of());
        assertEquals(deployed, code("NODE|20-lts", null, Map.of()));
        assertNotEquals(deployed, WebSiteContainer.of(codeSite("NODE|20-lts", null, Map.of(), "d2"), HOST));
        WebSiteContainer fromUrl = code("NODE|20-lts", null, Map.of("WEBSITE_RUN_FROM_PACKAGE", "https://x/v1.zip"));
        assertNotEquals(fromUrl, code("NODE|20-lts", null, Map.of("WEBSITE_RUN_FROM_PACKAGE", "https://x/v2.zip")));
    }
}
