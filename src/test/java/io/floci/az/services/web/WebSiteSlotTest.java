package io.floci.az.services.web;

import io.floci.az.core.arm.ArmResourceId;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.zip.ZipArchiveEntry;
import org.apache.commons.compress.archivers.zip.ZipArchiveOutputStream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.locks.ReentrantLock;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.notNullValue;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;

@QuarkusTest
@DisplayName("App Service: deployment slots and slot swaps")
class WebSiteSlotTest {

    private static final String API = "?api-version=2024-11-01";
    private static final String RG = "/subscriptions/sub-slots/resourceGroups/rg/providers/Microsoft.Web/sites/";
    private static final String SITE = RG + "slotsite";
    private static final String SLOT = SITE + "/slots/staging";

    @InjectMock
    WebSiteRuntimeManager runtime;

    @Inject
    WebSitePackageStore packages;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private static void put(String path, String body) {
        given().contentType("application/json").body(body).when().put(path + API).then().statusCode(200);
    }

    private static void putSite(String linuxFxVersion) {
        put(SITE, "{\"location\":\"eastus\",\"properties\":{\"serverFarmId\":\"plan\",\"siteConfig\":{"
            + "\"linuxFxVersion\":\"" + linuxFxVersion + "\",\"alwaysOn\":true}}}");
    }

    private static void putSlot(String linuxFxVersion) {
        put(SLOT, "{\"properties\":{\"siteConfig\":{\"linuxFxVersion\":\"" + linuxFxVersion
            + "\",\"alwaysOn\":false}}}");
    }

    private static void putSettings(String path, String json) {
        put(path + "/config/appsettings", "{\"properties\":" + json + "}");
    }

    private static JsonPath settings(String path) {
        return given().when().post(path + "/config/appsettings/list" + API).then().statusCode(200)
            .extract().jsonPath();
    }

    private static RequestSpecification kudu(String path, String scmHost) {
        JsonPath credentials = given().when().post(path + "/config/publishingcredentials/list" + API)
            .then().statusCode(200).extract().jsonPath();
        return given().header("Host", scmHost).auth().preemptive()
            .basic(credentials.getString("properties.publishingUserName"),
                credentials.getString("properties.publishingPassword"));
    }

    private static byte[] zip(String name, String content) throws IOException {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (ZipArchiveOutputStream zip = new ZipArchiveOutputStream(bytes)) {
            zip.putArchiveEntry(new ZipArchiveEntry(name));
            zip.write(content.getBytes(StandardCharsets.UTF_8));
            zip.closeArchiveEntry();
        }
        return bytes.toByteArray();
    }

    @Test
    void aSlotIsASiteOfItsOwnOnItsSitesHyphenatedHost() {
        putSite("DOCKER|nginx:1.27");
        putSlot("DOCKER|nginx:1.28");

        given().when().get(SLOT + API).then().statusCode(200)
            .body("id", equalTo(SLOT))
            .body("name", equalTo("slotsite/staging"))
            .body("type", equalTo("Microsoft.Web/sites/slots"))
            .body("kind", equalTo("app,linux"))
            .body("location", equalTo("eastus"))
            .body("properties.defaultHostName", equalTo("slotsite-staging.azurewebsites.net"))
            .body("properties.hostNameSslStates.find { it.hostType == 'Repository' }.name",
                equalTo("slotsite-staging.scm.azurewebsites.net"))
            .body("properties.siteConfig.linuxFxVersion", equalTo("DOCKER|nginx:1.28"));
        given().when().get(SITE + "/slots" + API).then().statusCode(200)
            .body("value", hasSize(1)).body("value[0].name", equalTo("slotsite/staging"));
        given().when().get(SLOT + "/config/web" + API).then().statusCode(200)
            .body("type", equalTo("Microsoft.Web/sites/slots/config"))
            .body("properties.linuxFxVersion", equalTo("DOCKER|nginx:1.28"));
        given().when().get(SITE + "/config/web" + API).then().statusCode(200)
            .body("properties.linuxFxVersion", equalTo("DOCKER|nginx:1.27"));
        given().header("Host", "slotsite-staging.azurewebsites.net").when().get("/")
            .then().statusCode(503).body(containsString("mocked"));
    }

    @Test
    void aSlotOfASiteThatDoesNotExistIsNotFound() {
        given().contentType("application/json").body("{\"properties\":{}}")
            .when().put(SLOT + API).then().statusCode(404).body("error.code", equalTo("ResourceNotFound"));
        given().when().get(SITE + "/slots" + API).then().statusCode(404);
        putSite("DOCKER|nginx:1.27");
        given().when().get(SLOT + API).then().statusCode(404);
        given().when().delete(SLOT + API).then().statusCode(404);
        given().when().get(SLOT + "/slots" + API).then().statusCode(404);
    }

    /** {site}-{slot} is a site name too, whichever was created first. */
    @Test
    void aSlotsHostNameAndASiteNameCannotBeTheSame() {
        putSite("DOCKER|nginx:1.27");
        put(RG + "slotsite-taken", "{\"location\":\"eastus\",\"properties\":{}}");

        given().contentType("application/json").body("{\"properties\":{}}")
            .when().put(SITE + "/slots/taken" + API).then().statusCode(409)
            .body("Message", equalTo("Website with given name slotsite-taken already exists."));
        putSlot("DOCKER|nginx:1.28");
        given().contentType("application/json").body("{\"location\":\"eastus\",\"properties\":{}}")
            .when().put("/subscriptions/other-sub/resourceGroups/rg/providers/Microsoft.Web/sites/slotsite-staging"
                + API)
            .then().statusCode(409).body("ErrorEntity.ExtendedCode", equalTo("54001"));
        given().contentType("application/json").body("{\"name\":\"slotsite-staging\",\"type\":\"Site\"}")
            .when().post("/subscriptions/sub-slots/providers/Microsoft.Web/checknameavailability" + API)
            .then().statusCode(200).body("nameAvailable", equalTo(false));
    }

    @Test
    void deletingASlotOrItsSiteFreesTheSlotsHostName() {
        putSite("DOCKER|nginx:1.27");
        putSlot("DOCKER|nginx:1.28");

        given().when().delete(SLOT + API).then().statusCode(200);
        verify(runtime).stop(ArmResourceId.parse(SLOT).orElseThrow());
        put(RG + "slotsite-staging", "{\"location\":\"eastus\",\"properties\":{}}");
        given().when().delete(RG + "slotsite-staging" + API).then().statusCode(200);

        putSlot("DOCKER|nginx:1.28");
        given().when().delete(SITE + API).then().statusCode(200);
        given().header("Host", "slotsite-staging.azurewebsites.net").when().get("/")
            .then().statusCode(404);
        put(RG + "slotsite-staging", "{\"location\":\"eastus\",\"properties\":{}}");
        putSite("DOCKER|nginx:1.27");
        given().when().get(SITE + "/slots" + API).then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void aSlotHasItsOwnSettingsCredentialsAndPolicies() {
        putSite("DOCKER|nginx:1.27");
        putSlot("DOCKER|nginx:1.28");
        putSettings(SITE, "{\"WHERE\":\"production\"}");
        putSettings(SLOT, "{\"WHERE\":\"staging\"}");
        put(SLOT + "/basicPublishingCredentialsPolicies/scm", "{\"properties\":{\"allow\":false}}");

        assertEquals("production", settings(SITE).getString("properties.WHERE"));
        assertEquals("staging", settings(SLOT).getString("properties.WHERE"));
        given().when().post(SLOT + "/config/publishingcredentials/list" + API).then().statusCode(200)
            .body("type", equalTo("Microsoft.Web/sites/slots/publishingcredentials"))
            .body("properties.publishingUserName", equalTo("$slotsite__staging"))
            .body("properties.scmUri", containsString("@slotsite-staging.scm.azurewebsites.net"));
        given().when().get(SLOT + "/basicPublishingCredentialsPolicies/scm" + API).then().statusCode(200)
            .body("type", equalTo("Microsoft.Web/sites/slots/basicPublishingCredentialsPolicies"))
            .body("properties.allow", equalTo(false));
        given().when().get(SITE + "/basicPublishingCredentialsPolicies/scm" + API).then().statusCode(200)
            .body("properties.allow", equalTo(true));
        // The site's list of slot settings is the site's alone.
        given().when().get(SLOT + "/config/slotConfigNames" + API).then().statusCode(404);
        given().when().post(SLOT + "/restart" + API).then().statusCode(200);
        verify(runtime).stop(ArmResourceId.parse(SLOT).orElseThrow());
    }

    @Test
    void kuduDeploysToASlotOnItsOwnHost() throws Exception {
        putSite("NODE|20-lts");
        putSlot("NODE|20-lts");

        kudu(SLOT, "slotsite-staging.scm.azurewebsites.net").body(zip("server.js", "x"))
            .when().post("/api/zipdeploy").then().statusCode(200);

        kudu(SLOT, "slotsite-staging.scm.azurewebsites.net").when().get("/api/deployments").then().statusCode(200)
            .body("", hasSize(1)).body("[0].site_name", equalTo("slotsite-staging"));
        kudu(SITE, "slotsite.scm.azurewebsites.net").when().get("/api/deployments").then().statusCode(200)
            .body("", hasSize(0));
        // The site's credentials are not the slot's.
        kudu(SITE, "slotsite-staging.scm.azurewebsites.net").when().get("/api/deployments").then().statusCode(401);
    }

    @Test
    void aSwapMovesTheContentAndTheSettingsThatAreNotSlotSettings() throws Exception {
        putSite("NODE|20-lts");
        putSlot("NODE|22-lts");
        putSettings(SITE, "{\"WHERE\":\"production\",\"STICKY\":\"production\",\"X_EXTENSION_VERSION\":\"p\","
            + "\"WEBSITE_HTTPLOGGING_RETENTION_DAYS\":\"7\",\"DIAGNOSTICS_AZUREBLOBRETENTIONDAYS\":\"1\"}");
        putSettings(SLOT, "{\"WHERE\":\"staging\",\"STICKY\":\"staging\",\"X_EXTENSION_VERSION\":\"s\","
            + "\"website_httplogging_retention_days\":\"30\"}");
        put(SITE + "/config/connectionstrings", "{\"properties\":{\"Db\":{\"value\":\"prod-db\",\"type\":\"Custom\"}}}");
        put(SITE + "/config/slotConfigNames", "{\"properties\":{\"appSettingNames\":[\"sticky\"]}}");
        kudu(SLOT, "slotsite-staging.scm.azurewebsites.net").body(zip("server.js", "staged"))
            .when().post("/api/zipdeploy").then().statusCode(200);
        String staged = kudu(SLOT, "slotsite-staging.scm.azurewebsites.net").when().get("/api/deployments/latest")
            .then().statusCode(200).extract().path("id");

        given().contentType("application/json").body("{\"targetSlot\":\"staging\",\"preserveVnet\":true}")
            .when().post(SITE + "/slotsswap" + API).then().statusCode(200);

        given().when().get(SITE + API).then().statusCode(200)
            .body("properties.siteConfig.linuxFxVersion", equalTo("NODE|22-lts"))
            .body("properties.siteConfig.alwaysOn", equalTo(true))
            .body("properties.slotSwapStatus.sourceSlotName", equalTo("staging"))
            .body("properties.slotSwapStatus.destinationSlotName", equalTo("production"))
            .body("properties.slotSwapStatus.timestampUtc", notNullValue());
        given().when().get(SLOT + "/config/web" + API).then().statusCode(200)
            .body("properties.linuxFxVersion", equalTo("NODE|20-lts"))
            .body("properties.alwaysOn", equalTo(false));
        given().when().get("/devstoreaccount1-functions/admin/apps/slotsite").then().statusCode(200)
            .body("linuxFxVersion", equalTo("NODE|22-lts"));
        given().when().get("/devstoreaccount1-functions/admin/apps/slotsite-staging").then().statusCode(200)
            .body("linuxFxVersion", equalTo("NODE|20-lts"));
        JsonPath production = settings(SITE);
        JsonPath staging = settings(SLOT);
        assertEquals("staging", production.getString("properties.WHERE"));
        assertEquals("production", production.getString("properties.STICKY"));
        assertEquals("p", production.getString("properties.X_EXTENSION_VERSION"));
        assertEquals("7", production.getString("properties.WEBSITE_HTTPLOGGING_RETENTION_DAYS"));
        assertEquals("30", staging.getString("properties.website_httplogging_retention_days"));
        assertEquals("1", production.getString("properties.DIAGNOSTICS_AZUREBLOBRETENTIONDAYS"));
        assertNull(staging.getString("properties.DIAGNOSTICS_AZUREBLOBRETENTIONDAYS"));
        assertEquals("production", staging.getString("properties.WHERE"));
        assertEquals("staging", staging.getString("properties.STICKY"));
        given().when().post(SLOT + "/config/connectionstrings/list" + API).then().statusCode(200)
            .body("properties.Db.value", equalTo("prod-db"));
        given().when().post(SITE + "/config/connectionstrings/list" + API).then().statusCode(200)
            .body("properties.Db", nullValue());
        kudu(SITE, "slotsite.scm.azurewebsites.net").when().get("/api/deployments").then().statusCode(200)
            .body("id", hasItem(staged)).body("find { it.id == '" + staged + "' }.active", equalTo(true));
        kudu(SLOT, "slotsite-staging.scm.azurewebsites.net").when().get("/api/deployments").then().statusCode(200)
            .body("", hasSize(0));
        assertTrue(packages.exists(ArmResourceId.parse(SITE).orElseThrow(), staged));
        assertFalse(packages.exists(ArmResourceId.parse(SLOT).orElseThrow(), staged));
        verify(runtime).stop(ArmResourceId.parse(SITE).orElseThrow());
        verify(runtime).stop(ArmResourceId.parse(SLOT).orElseThrow());

        // A site PUT keeps the last swap, which azurerm's web_app_active_slot reads back.
        putSite("NODE|22-lts");
        given().when().get(SITE + API).then().statusCode(200)
            .body("properties.slotSwapStatus.sourceSlotName", equalTo("staging"));
    }

    @Test
    void aSlotSwapsWithProductionFromItsOwnPathToo() {
        putSite("DOCKER|nginx:1.27");
        putSlot("DOCKER|nginx:1.28");

        given().contentType("application/json").body("{\"targetSlot\":\"Production\"}")
            .when().post(SLOT + "/slotsswap" + API).then().statusCode(200);

        given().when().get(SITE + API).then().statusCode(200)
            .body("properties.siteConfig.linuxFxVersion", equalTo("DOCKER|nginx:1.28"))
            .body("properties.slotSwapStatus.sourceSlotName", equalTo("staging"))
            .body("properties.slotSwapStatus.destinationSlotName", equalTo("production"));
        given().when().get(SLOT + API).then().statusCode(200)
            .body("properties.siteConfig.linuxFxVersion", equalTo("DOCKER|nginx:1.27"));
    }

    @Test
    void aSwapWithoutAnotherSlotToSwapWithIsRefused() {
        putSite("DOCKER|nginx:1.27");
        putSlot("DOCKER|nginx:1.28");

        given().contentType("application/json").body("{}")
            .when().post(SITE + "/slotsswap" + API).then().statusCode(400);
        given().contentType("application/json").body("{\"targetSlot\":\"production\"}")
            .when().post(SITE + "/slotsswap" + API).then().statusCode(400);
        given().contentType("application/json").body("{\"targetSlot\":\"staging\"}")
            .when().post(SLOT + "/slotsswap" + API).then().statusCode(400);
        given().contentType("application/json").body("{\"targetSlot\":\"nosuchslot\"}")
            .when().post(SITE + "/slotsswap" + API).then().statusCode(404);
        // A missing target leaves no lock behind: the lock map would otherwise grow with each name a caller tries.
        assertFalse(packages.hasDeploymentLock(ArmResourceId.parse(SITE + "/slots/nosuchslot").orElseThrow()));
        given().when().get(SITE + "/slotsswap" + API).then().statusCode(405);
        given().when().get(SITE + API).then().statusCode(200)
            .body("properties.siteConfig.linuxFxVersion", equalTo("DOCKER|nginx:1.27"))
            .body("properties.slotSwapStatus", nullValue());
    }

    /** A swap's targetSlot names the site {@code production}, so no slot can have that name. */
    @Test
    void aSlotCannotBeNamedProduction() {
        putSite("DOCKER|nginx:1.27");

        given().contentType("application/json").body("{\"properties\":{}}")
            .when().put(SITE + "/slots/Production" + API).then().statusCode(400)
            .body("error.code", equalTo("BadRequest"));
        given().when().get(SITE + "/slots" + API).then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void aSwapWaitsForNoDeploymentAndRefusesAFunctionApp() throws InterruptedException {
        putSite("DOCKER|nginx:1.27");
        putSlot("DOCKER|nginx:1.28");
        ReentrantLock deploying = packages.deploymentLock(ArmResourceId.parse(SLOT).orElseThrow());
        CountDownLatch locked = new CountDownLatch(1);
        CountDownLatch done = new CountDownLatch(1);
        Thread deployment = Thread.ofVirtual().start(() -> {
            deploying.lock();
            try {
                locked.countDown();
                done.await();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                deploying.unlock();
            }
        });
        try {
            locked.await();
            given().contentType("application/json").body("{\"targetSlot\":\"staging\"}")
                .when().post(SITE + "/slotsswap" + API).then().statusCode(409);
        } finally {
            done.countDown();
            deployment.join();
        }
        given().contentType("application/json").body("{\"targetSlot\":\"staging\"}")
            .when().post(SITE + "/slotsswap" + API).then().statusCode(200);

        put(RG + "funcsite", "{\"location\":\"eastus\",\"kind\":\"functionapp,linux\",\"properties\":{}}");
        put(RG + "funcsite/slots/staging", "{\"properties\":{}}");
        given().when().get(RG + "funcsite/slots/staging" + API).then().statusCode(200)
            .body("kind", equalTo("functionapp,linux"));
        given().contentType("application/json").body("{\"targetSlot\":\"staging\"}")
            .when().post(RG + "funcsite/slotsswap" + API).then().statusCode(400)
            .body("error.message", containsString("Function App"));
    }
}
