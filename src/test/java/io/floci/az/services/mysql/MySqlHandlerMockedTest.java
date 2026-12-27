package io.floci.az.services.mysql;

import io.floci.az.testing.NoDockerProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;

/**
 * Tests for {@link MySqlHandler} in {@code mocked=true} mode.
 * Exercises the full server + child-resource CRUD surface without Docker.
 */
@QuarkusTest
@TestProfile(NoDockerProfile.class)
@DisplayName("MySqlHandler — mocked mode (no Docker)")
@SuppressWarnings("unused")
class MySqlHandlerMockedTest {

    private static final String SUB  = "test-sub-mysql-mocked";
    private static final String RG   = "test-rg-mysql-mocked";
    private static final String BASE = "/subscriptions/" + SUB + "/resourceGroups/" + RG
                                     + "/providers/Microsoft.DBforMySQL";
    private static final String API  = "?api-version=2023-06-30";

    private static final String SERVER_BODY =
        "{\"location\":\"eastus\","
        + "\"sku\":{\"name\":\"Standard_B1ms\",\"tier\":\"Burstable\"},"
        + "\"properties\":{"
        + "\"administratorLogin\":\"mysqladmin\","
        + "\"administratorLoginPassword\":\"FlociAz_Strong123!\","
        + "\"version\":\"8.0.21\","
        + "\"storage\":{\"storageSizeGB\":20}}}";

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    private void createServer(String name) {
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(BASE + "/flexibleServers/" + name + API)
            .then().statusCode(201);
    }

    @Test
    @DisplayName("PUT server returns 201 with state=Ready and provisioningState=Succeeded")
    void putServerReady() {
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(BASE + "/flexibleServers/mysqlserver" + API)
            .then().statusCode(201)
            .body("name", equalTo("mysqlserver"))
            .body("type", equalTo("Microsoft.DBforMySQL/flexibleServers"))
            .body("sku.name", equalTo("Standard_B1ms"))
            .body("sku.tier", equalTo("Burstable"))
            .body("properties.version", equalTo("8.0.21"))
            .body("properties.administratorLogin", equalTo("mysqladmin"))
            .body("properties.state", equalTo("Ready"))
            .body("properties.provisioningState", equalTo("Succeeded"))
            .body("properties.storage.storageSizeGB", equalTo(20))
            .body("properties.fullyQualifiedDomainName", notNullValue())
            .body("properties", not(hasKey("localPort")));
    }

    @Test
    @DisplayName("created server is gettable and listable")
    void createdServerVisible() {
        createServer("listme");

        given().when().get(BASE + "/flexibleServers/listme" + API)
            .then().statusCode(200)
            .body("properties.provisioningState", equalTo("Succeeded"));

        given().when().get(BASE + "/flexibleServers" + API)
            .then().statusCode(200)
            .body("value", hasSize(1));
    }

    @Test
    @DisplayName("GET unknown server returns 404")
    void getUnknownServer() {
        given().when().get(BASE + "/flexibleServers/ghost" + API)
            .then().statusCode(404);
    }

    @Test
    @DisplayName("PATCH server updates sku without recreating")
    void patchServer() {
        createServer("patchme");
        given().contentType("application/json")
            .body("{\"sku\":{\"name\":\"Standard_B2s\",\"tier\":\"Burstable\"}}")
            .when().patch(BASE + "/flexibleServers/patchme" + API)
            .then().statusCode(200)
            .body("sku.name", equalTo("Standard_B2s"))
            .body("properties.administratorLogin", equalTo("mysqladmin"));
    }

    @Test
    @DisplayName("GET returns every property block with Azure's defaults when the create names none")
    void unsetPropertiesReadDefaults() {
        createServer("defaults");
        given().when().get(BASE + "/flexibleServers/defaults" + API)
            .then().statusCode(200)
            .body("properties.storage.storageSizeGB", equalTo(20))
            .body("properties.storage.autoGrow", equalTo("Disabled"))
            .body("properties.storage.autoIoScaling", equalTo("Enabled"))
            .body("properties.storage.logOnDisk", equalTo("Disabled"))
            .body("properties.storage", not(hasKey("iops")))
            .body("properties.backup.backupRetentionDays", equalTo(7))
            .body("properties.backup.geoRedundantBackup", equalTo("Disabled"))
            .body("properties.backup.earliestRestoreDate", notNullValue())
            .body("properties.highAvailability.mode", equalTo("Disabled"))
            .body("properties.highAvailability.state", equalTo("NotEnabled"))
            .body("properties.maintenanceWindow.customWindow", equalTo("Disabled"))
            .body("properties.replicationRole", equalTo("None"));
    }

    @Test
    @DisplayName("PUT settings read back, and a PATCH changes only the fields it names")
    void settingsReadBackAndPatchMerges() {
        String url = BASE + "/flexibleServers/settings" + API;
        given().contentType("application/json")
            .body("""
                {"location":"eastus","properties":{
                  "administratorLogin":"mysqladmin","administratorLoginPassword":"FlociAz_Strong123!",
                  "storage":{"storageSizeGB":64,"iops":600,"autoGrow":"Enabled","autoIoScaling":"Disabled",
                             "logOnDisk":"Enabled"},
                  "backup":{"backupRetentionDays":1,"backupIntervalHours":24,"geoRedundantBackup":"Enabled"},
                  "highAvailability":{"mode":"ZoneRedundant","standbyAvailabilityZone":"3"},
                  "maintenanceWindow":{"customWindow":"Enabled","dayOfWeek":5}}}""")
            .when().put(url).then().statusCode(201)
            .body("properties.maintenanceWindow.customWindow", equalTo("Disabled"));

        given().contentType("application/json")
            .body("""
                {"properties":{"storage":{"autoGrow":"Disabled"},"backup":{"backupRetentionDays":14},
                  "maintenanceWindow":{"customWindow":"Enabled","dayOfWeek":3,"startHour":2,"startMinute":30}}}""")
            .when().patch(url).then().statusCode(200);

        given().when().get(url).then().statusCode(200)
            .body("properties.storage.storageSizeGB", equalTo(64))
            .body("properties.storage.iops", equalTo(600))
            .body("properties.storage.autoGrow", equalTo("Disabled"))
            .body("properties.storage.autoIoScaling", equalTo("Disabled"))
            .body("properties.storage.logOnDisk", equalTo("Enabled"))
            .body("properties.backup.backupRetentionDays", equalTo(14))
            .body("properties.backup.backupIntervalHours", equalTo(24))
            .body("properties.backup.geoRedundantBackup", equalTo("Enabled"))
            .body("properties.highAvailability.mode", equalTo("ZoneRedundant"))
            .body("properties.highAvailability.state", equalTo("Healthy"))
            .body("properties.highAvailability.standbyAvailabilityZone", equalTo("3"))
            .body("properties.maintenanceWindow.customWindow", equalTo("Enabled"))
            .body("properties.maintenanceWindow.dayOfWeek", equalTo(3))
            .body("properties.maintenanceWindow.startHour", equalTo(2))
            .body("properties.maintenanceWindow.startMinute", equalTo(30));
    }

    @Test
    @DisplayName("turning high availability and the maintenance window off clears their details")
    void disablingClearsDetails() {
        createServer("disabling");
        String url = BASE + "/flexibleServers/disabling" + API;
        given().contentType("application/json")
            .body("""
                {"properties":{"highAvailability":{"mode":"ZoneRedundant","standbyAvailabilityZone":"2"},
                  "maintenanceWindow":{"customWindow":"Enabled","dayOfWeek":3,"startHour":2}}}""")
            .when().patch(url).then().statusCode(200);
        given().contentType("application/json")
            .body("""
                {"properties":{"highAvailability":{"mode":"Disabled"},
                  "maintenanceWindow":{"customWindow":"Disabled"}}}""")
            .when().patch(url).then().statusCode(200)
            .body("properties.highAvailability.state", equalTo("NotEnabled"))
            .body("properties.highAvailability", not(hasKey("standbyAvailabilityZone")))
            .body("properties.maintenanceWindow.customWindow", equalTo("Disabled"))
            .body("properties.maintenanceWindow.startHour", equalTo(0));
        given().contentType("application/json")
            .body("{\"properties\":{\"highAvailability\":{\"mode\":\"SameZone\"}}}")
            .when().patch(url).then().statusCode(200)
            .body("properties.highAvailability", not(hasKey("standbyAvailabilityZone")));
    }

    @Test
    @DisplayName("database create/get/list/delete")
    void databaseCrud() {
        createServer("dbhost");

        given().contentType("application/json")
            .body("{\"properties\":{\"charset\":\"utf8mb4\",\"collation\":\"utf8mb4_general_ci\"}}")
            .when().put(BASE + "/flexibleServers/dbhost/databases/appdb" + API)
            .then().statusCode(201)
            .body("name", equalTo("appdb"))
            .body("type", equalTo("Microsoft.DBforMySQL/flexibleServers/databases"))
            .body("properties.charset", equalTo("utf8mb4"));

        given().when().get(BASE + "/flexibleServers/dbhost/databases/appdb" + API)
            .then().statusCode(200);

        given().when().get(BASE + "/flexibleServers/dbhost/databases" + API)
            .then().statusCode(200)
            .body("value", hasSize(1));

        given().when().delete(BASE + "/flexibleServers/dbhost/databases/appdb" + API)
            .then().statusCode(204);

        given().when().get(BASE + "/flexibleServers/dbhost/databases/appdb" + API)
            .then().statusCode(404);
    }

    @Test
    @DisplayName("firewall rule create/list/delete")
    void firewallRuleCrud() {
        createServer("fwhost");

        given().contentType("application/json")
            .body("{\"properties\":{\"startIpAddress\":\"0.0.0.0\",\"endIpAddress\":\"255.255.255.255\"}}")
            .when().put(BASE + "/flexibleServers/fwhost/firewallRules/AllowAll" + API)
            .then().statusCode(201)
            .body("name", equalTo("AllowAll"))
            .body("type", equalTo("Microsoft.DBforMySQL/flexibleServers/firewallRules"))
            .body("properties.startIpAddress", equalTo("0.0.0.0"));

        given().when().get(BASE + "/flexibleServers/fwhost/firewallRules" + API)
            .then().statusCode(200)
            .body("value", hasSize(1));

        given().when().delete(BASE + "/flexibleServers/fwhost/firewallRules/AllowAll" + API)
            .then().statusCode(204);
    }

    @Test
    void administratorCrud() {
        createServer("entra");
        String administrators = BASE + "/flexibleServers/entra/administrators";
        String administrator = administrators + "/ActiveDirectory";
        String identity = "/subscriptions/" + SUB + "/resourceGroups/" + RG
            + "/providers/Microsoft.ManagedIdentity/userAssignedIdentities/umi";
        String body = """
            {"properties":{"administratorType":"ActiveDirectory","login":"alice@contoso.com",
              "sid":"c6b82b90-a647-49cb-8a62-0d2d3cb7ac7c","tenantId":"c12b7025-bfe2-46c1-b463-993b5e4cd467",
              "identityResourceId":"%s"}}""".formatted(identity);

        given().when().get(administrators + API).then().statusCode(200).body("value", hasSize(0));
        given().when().get(administrator + API).then().statusCode(404);

        given().contentType("application/json").body(body).when().put(administrator + API)
            .then().statusCode(201)
            .body("id", equalTo(administrator))
            .body("name", equalTo("ActiveDirectory"))
            .body("type", equalTo("Microsoft.DBforMySQL/flexibleServers/administrators"))
            .body("properties.administratorType", equalTo("ActiveDirectory"))
            .body("properties.login", equalTo("alice@contoso.com"))
            .body("properties.sid", equalTo("c6b82b90-a647-49cb-8a62-0d2d3cb7ac7c"))
            .body("properties.tenantId", equalTo("c12b7025-bfe2-46c1-b463-993b5e4cd467"))
            .body("properties.identityResourceId", equalTo(identity));
        given().contentType("application/json").body(body.replace("alice", "bob")).when().put(administrator + API)
            .then().statusCode(200);

        given().contentType("application/json").body("{\"tags\":{\"env\":\"t\"}}")
            .when().patch(BASE + "/flexibleServers/entra" + API).then().statusCode(200);
        given().when().get(administrators + API)
            .then().statusCode(200)
            .body("value", hasSize(1))
            .body("value[0].properties.login", equalTo("bob@contoso.com"));

        given().when().delete(administrator + API).then().statusCode(204);
        given().when().delete(administrator + API).then().statusCode(204);
        given().when().get(administrator + API).then().statusCode(404);
    }

    @Test
    void anAdministratorNeedsItsServerAndItsOneName() {
        given().when().get(BASE + "/flexibleServers/ghost/administrators" + API).then().statusCode(404);
        given().contentType("application/json").body("{\"properties\":{}}")
            .when().put(BASE + "/flexibleServers/ghost/administrators/ActiveDirectory" + API)
            .then().statusCode(404);

        createServer("onename");
        given().contentType("application/json").body("{\"properties\":{\"login\":\"alice@contoso.com\"}}")
            .when().put(BASE + "/flexibleServers/onename/administrators/alice" + API)
            .then().statusCode(400);
        given().when().get(BASE + "/flexibleServers/onename/administrators" + API)
            .then().statusCode(200).body("value", hasSize(0));
    }

    @Test
    void anAdministratorBodyThatCannotBeReadIsRefusedAndStoresNone() {
        createServer("badbody");
        String administrators = BASE + "/flexibleServers/badbody/administrators";
        for (String body : List.of("{\"properties\":", "{}", "{\"properties\":\"alice\"}")) {
            given().contentType("application/json").body(body)
                .when().put(administrators + "/ActiveDirectory" + API)
                .then().statusCode(400);
        }
        given().contentType("application/json")
            .when().put(administrators + "/ActiveDirectory" + API)
            .then().statusCode(400);
        given().when().get(administrators + API).then().statusCode(200).body("value", hasSize(0));

        given().contentType("application/json")
            .body("{\"properties\":{\"login\":\"alice@contoso.com\",\"sid\":\"s1\"}}")
            .when().put(administrators + "/ActiveDirectory" + API)
            .then().statusCode(201);
        for (String member : List.of("administratorType", "login", "sid", "tenantId", "identityResourceId")) {
            for (String value : List.of("[]", "{}", "[\"bob\"]")) {
                given().contentType("application/json")
                    .body("{\"properties\":{\"%s\":%s}}".formatted(member, value))
                    .when().put(administrators + "/ActiveDirectory" + API)
                    .then().statusCode(400);
            }
        }
        given().when().get(administrators + "/ActiveDirectory" + API)
            .then().statusCode(200)
            .body("properties", equalTo(Map.of("login", "alice@contoso.com", "sid", "s1")));
    }

    @Test
    @DisplayName("configuration put/get")
    void configurationPutGet() {
        createServer("cfghost");

        given().contentType("application/json")
            .body("{\"properties\":{\"value\":\"200\",\"source\":\"user-override\"}}")
            .when().put(BASE + "/flexibleServers/cfghost/configurations/max_connections" + API)
            .then().statusCode(200)
            .body("name", equalTo("max_connections"))
            .body("properties.value", equalTo("200"));

        given().when().get(BASE + "/flexibleServers/cfghost/configurations/max_connections" + API)
            .then().statusCode(200)
            .body("properties.value", equalTo("200"));
    }

    @Test
    @DisplayName("DELETE server returns 204 and removes it")
    void deleteServer() {
        createServer("deleteme");
        given().when().delete(BASE + "/flexibleServers/deleteme" + API)
            .then().statusCode(204);
        given().when().get(BASE + "/flexibleServers/deleteme" + API)
            .then().statusCode(404);
    }

    @Test
    @DisplayName("convenience /connect returns connection strings")
    void connectReturnsStrings() {
        createServer("connhost");
        given().when().get("/devstoreaccount1-mysql/flexibleServers/connhost/connect")
            .then().statusCode(200)
            .body("server", equalTo("connhost"))
            .body("jdbcUrl", containsString("jdbc:mysql://"))
            .body("uri", containsString("mysql://"));
    }

    @Test
    @DisplayName("checkNameAvailability returns available=true for new name")
    void checkNameAvailability() {
        given().contentType("application/json")
            .body("{\"name\":\"newserver\",\"type\":\"Microsoft.DBforMySQL/flexibleServers\"}")
            .when().post(BASE + "/checkNameAvailability" + API)
            .then().statusCode(200)
            .body("nameAvailable", equalTo(true));
    }

    @Test
    @DisplayName("checkNameAvailability returns available=false for existing name")
    void checkNameAvailabilityTaken() {
        createServer("taken");
        given().contentType("application/json")
            .body("{\"name\":\"taken\",\"type\":\"Microsoft.DBforMySQL/flexibleServers\"}")
            .when().post(BASE + "/checkNameAvailability" + API)
            .then().statusCode(200)
            .body("nameAvailable", equalTo(false));
    }

    @Test
    @DisplayName("Servers appear in the resource-group and subscription /resources indexes")
    void serverAppearsInResourceIndexes() {
        createServer("mysql-idx");

        given().when().get("/subscriptions/" + SUB + "/resourceGroups/" + RG
                        + "/resources?api-version=2021-04-01")
            .then().statusCode(200)
            .body("value.find { it.name == 'mysql-idx' }.type", equalTo("Microsoft.DBforMySQL/flexibleServers"));

        given().when().get("/subscriptions/" + SUB + "/resources?api-version=2021-04-01")
                .then().statusCode(200)
                .body("value.find { it.name == 'mysql-idx' }.type", equalTo("Microsoft.DBforMySQL/flexibleServers"));
    }

    @Test
    @DisplayName("a resource group named default lists only its own servers")
    void aGroupNamedDefaultListsOnlyItsOwnServers() {
        String inDefault = "/subscriptions/" + SUB + "/resourceGroups/default/providers/Microsoft.DBforMySQL";
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(BASE + "/flexibleServers/elsewhere" + API)
            .then().statusCode(201);
        given().contentType("application/json").body(SERVER_BODY)
            .when().put(inDefault + "/flexibleServers/indefault" + API)
            .then().statusCode(201);

        given().when().get(inDefault + "/flexibleServers" + API)
            .then().statusCode(200)
            .body("value.name", contains("indefault"));
        given().when().get("/subscriptions/" + SUB + "/providers/Microsoft.DBforMySQL/flexibleServers" + API)
            .then().statusCode(200)
            .body("value.name", containsInAnyOrder("elsewhere", "indefault"));
    }
}
