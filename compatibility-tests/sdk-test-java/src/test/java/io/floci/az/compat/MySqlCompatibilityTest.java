package io.floci.az.compat;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * Integration tests for the Azure Database for MySQL (Flexible Server) emulation layer.
 *
 * <p>Requires:
 * <ul>
 *   <li>floci-az emulator running (default: http://localhost:4577)</li>
 *   <li>Docker available so floci-az can start MySQL containers</li>
 * </ul>
 *
 * <p>The api-version matches what the azurerm Terraform provider pins for
 * {@code Microsoft.DBforMySQL/flexibleServers} (spec: FlexibleServers/stable/2023-12-30).
 *
 * <p>Run selectively (Docker needed):
 * <pre>
 *   mvn test -Dtest=MySqlCompatibilityTest -pl compatibility-tests/sdk-test-java
 * </pre>
 */
@DisplayName("MySQL Flexible Server compatibility")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class MySqlCompatibilityTest {

    // ── Config ────────────────────────────────────────────────────────────────

    private static final String BASE =
        System.getenv().getOrDefault("FLOCI_AZ_ENDPOINT", "http://localhost:4577");

    private static final String SUB    = "compat-sub-001";
    private static final String RG     = "compat-rg";
    private static final String SERVER = "compat-mysql-server";
    private static final String DB     = "compat_db";
    private static final String LOGIN  = "mysqladmin";
    private static final String PWD    = "FlociAz_Strong123!";

    private static final String ARM_BASE =
        BASE + "/subscriptions/" + SUB + "/resourceGroups/" + RG + "/providers/Microsoft.DBforMySQL";
    private static final String API = "?api-version=2023-12-30";

    // ── Shared state populated by @BeforeAll ──────────────────────────────────

    /** JDBC URL for the server's default {@code floci} database. */
    private static String defaultJdbcUrl;
    /** JDBC URL for {@value #DB}, derived from the default URL. */
    private static volatile String appJdbcUrl;

    private static HttpClient http;

    // ── Lifecycle ─────────────────────────────────────────────────────────────

    @BeforeAll
    @Timeout(value = 10, unit = TimeUnit.MINUTES)
    static void createServer() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();

        http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

        send("POST", BASE + "/_floci/state/reset", null);

        String serverBody = String.format(
            "{\"location\":\"eastus\","
            + "\"sku\":{\"name\":\"Standard_B1ms\",\"tier\":\"Burstable\"},"
            + "\"properties\":{"
            + "\"administratorLogin\":\"%s\","
            + "\"administratorLoginPassword\":\"%s\","
            + "\"version\":\"8.0.21\","
            + "\"storage\":{\"storageSizeGB\":32}}}",
            LOGIN, PWD);

        // Allow up to 5 minutes: first-time image pull (mysql:8.0) + container start.
        HttpResponse<String> resp = send("PUT",
            ARM_BASE + "/flexibleServers/" + SERVER + API, serverBody, Duration.ofMinutes(5));

        assertTrue(resp.statusCode() == 200 || resp.statusCode() == 201,
            "PUT server failed (" + resp.statusCode() + "): " + resp.body());

        HttpResponse<String> connectResp = send("GET",
            BASE + "/devstoreaccount1-mysql/flexibleServers/" + SERVER + "/connect", null);
        assertEquals(200, connectResp.statusCode(), "/connect failed: " + connectResp.body());

        defaultJdbcUrl = extractField(connectResp.body(), "jdbcUrl");
        assertNotNull(defaultJdbcUrl, "jdbcUrl missing from /connect response");
        // Derive the app-database URL from the default (.../floci?...  ->  .../compat_db?...).
        appJdbcUrl = defaultJdbcUrl.replace("/floci?", "/" + DB + "?");
        // Fail loudly if the replace did not match (e.g. the connection-string format changed),
        // rather than silently running the DDL/DML test against the default `floci` database.
        assertNotEquals(defaultJdbcUrl, appJdbcUrl,
            "app JDBC URL derivation failed — '/floci?' pattern not found in: " + defaultJdbcUrl);
    }

    @AfterAll
    static void deleteServer() throws Exception {
        if (http == null) return;
        try {
            send("DELETE", ARM_BASE + "/flexibleServers/" + SERVER + API, null);
        } catch (Exception ignored) {
            // best-effort cleanup
        }
    }

    // ── Tests ─────────────────────────────────────────────────────────────────

    @Test
    @Order(10)
    @DisplayName("GET server returns 200 with expected properties")
    void getServer() throws Exception {
        HttpResponse<String> resp = send("GET",
            ARM_BASE + "/flexibleServers/" + SERVER + API, null);
        assertEquals(200, resp.statusCode());

        String body = resp.body();
        assertTrue(body.contains("\"name\":\"" + SERVER + "\""), "server name in response");
        assertTrue(body.contains("\"administratorLogin\":\"" + LOGIN + "\""), "login in response");
        assertTrue(body.contains("\"provisioningState\":\"Succeeded\""), "provisioningState=Succeeded");
        assertTrue(body.contains("\"state\":\"Ready\""), "state=Ready");
        assertTrue(body.contains("fullyQualifiedDomainName"), "fqdn present");
    }

    @Test
    @Order(15)
    @DisplayName("list servers returns server in value array")
    void listServers() throws Exception {
        HttpResponse<String> resp = send("GET", ARM_BASE + "/flexibleServers" + API, null);
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains(SERVER), "server name in list response");
    }

    @Test
    @Order(20)
    @DisplayName("JDBC connect to the default floci database succeeds")
    void jdbcConnectDefault() throws Exception {
        try (Connection conn = DriverManager.getConnection(defaultJdbcUrl)) {
            assertFalse(conn.isClosed(), "connection should be open");
            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT VERSION()")) {
                assertTrue(rs.next(), "VERSION() should return a row");
                String version = rs.getString(1);
                assertNotNull(version);
                assertFalse(version.isBlank(), "VERSION() should not be blank");
                // Guard against the wrong engine answering (MariaDB brands its version string).
                assertFalse(version.toLowerCase().contains("mariadb"),
                    "expected a MySQL server, got: " + version);
            }
        }
    }

    @Test
    @Order(30)
    @DisplayName("PUT database registers it and returns 200/201")
    void createDatabase() throws Exception {
        String dbBody = "{\"properties\":{\"charset\":\"utf8mb4\",\"collation\":\"utf8mb4_general_ci\"}}";

        HttpResponse<String> resp = send("PUT",
            ARM_BASE + "/flexibleServers/" + SERVER + "/databases/" + DB + API,
            dbBody, Duration.ofSeconds(60));
        assertTrue(resp.statusCode() == 200 || resp.statusCode() == 201,
            "PUT database failed (" + resp.statusCode() + "): " + resp.body());
        assertTrue(resp.body().contains("\"name\":\"" + DB + "\""), "db name in response");
    }

    @Test
    @Order(40)
    @DisplayName("JDBC: CREATE DATABASE then run DDL/DML against it")
    void jdbcDdlAndDml() throws Exception {
        assumeTrue(appJdbcUrl != null, "server setup did not complete — skipping");

        // The ARM PUT created the database inside the server, as Azure does: connect to it straight away.
        try (Connection admin = DriverManager.getConnection(defaultJdbcUrl);
             Statement st = admin.createStatement();
             ResultSet rs = st.executeQuery("SHOW DATABASES LIKE '" + DB + "'")) {
            assertTrue(rs.next(), "the ARM PUT should have created database " + DB);
        }

        try (Connection conn = DriverManager.getConnection(appJdbcUrl)) {
            try (Statement st = conn.createStatement()) {
                st.executeUpdate(
                    "CREATE TABLE compat_test ("
                    + "  id   INT PRIMARY KEY,"
                    + "  name VARCHAR(100) NOT NULL,"
                    + "  val  DOUBLE"
                    + ")");
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO compat_test (id, name, val) VALUES (?,?,?)")) {
                ps.setInt(1, 1); ps.setString(2, "alpha"); ps.setDouble(3, 1.1); ps.addBatch();
                ps.setInt(1, 2); ps.setString(2, "beta");  ps.setDouble(3, 2.2); ps.addBatch();
                ps.setInt(1, 3); ps.setString(2, "gamma"); ps.setDouble(3, 3.3); ps.addBatch();
                ps.executeBatch();
            }

            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT id, name, val FROM compat_test ORDER BY id")) {
                assertTrue(rs.next()); assertEquals(1, rs.getInt("id")); assertEquals("alpha", rs.getString("name"));
                assertTrue(rs.next()); assertEquals(2, rs.getInt("id")); assertEquals("beta",  rs.getString("name"));
                assertTrue(rs.next()); assertEquals(3, rs.getInt("id")); assertEquals("gamma", rs.getString("name"));
                assertFalse(rs.next(), "should be exactly 3 rows");
            }

            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE compat_test SET val = ? WHERE id = ?")) {
                ps.setDouble(1, 99.9); ps.setInt(2, 2);
                assertEquals(1, ps.executeUpdate());
            }

            try (Statement st = conn.createStatement();
                 ResultSet rs = st.executeQuery("SELECT val FROM compat_test WHERE id = 2")) {
                assertTrue(rs.next());
                assertEquals(99.9, rs.getDouble("val"), 0.001);
            }

            try (Statement st = conn.createStatement()) {
                st.executeUpdate("DROP TABLE compat_test");
            }
        }
    }

    @Test
    @Order(50)
    @DisplayName("checkNameAvailability — used server name is unavailable")
    void checkNameUnavailable() throws Exception {
        String body = "{\"name\":\"" + SERVER + "\",\"type\":\"Microsoft.DBforMySQL/flexibleServers\"}";
        HttpResponse<String> resp = send("POST",
            BASE + "/subscriptions/" + SUB
            + "/providers/Microsoft.DBforMySQL/locations/eastus/checkNameAvailability" + API,
            body);
        assertEquals(200, resp.statusCode());
        assertTrue(resp.body().contains("\"nameAvailable\":false"),
            "name should be unavailable: " + resp.body());
    }

    @Test
    @Order(55)
    @DisplayName("Firewall rule CRUD on a real server")
    void firewallRuleCrud() throws Exception {
        String ruleName = "AllowLocal";
        String ruleBody = "{\"properties\":{\"startIpAddress\":\"0.0.0.0\",\"endIpAddress\":\"255.255.255.255\"}}";
        String ruleUrl = ARM_BASE + "/flexibleServers/" + SERVER + "/firewallRules/" + ruleName + API;

        HttpResponse<String> putResp = send("PUT", ruleUrl, ruleBody);
        assertTrue(putResp.statusCode() == 200 || putResp.statusCode() == 201,
            "PUT firewall rule: " + putResp.body());

        HttpResponse<String> getResp = send("GET", ruleUrl, null);
        assertEquals(200, getResp.statusCode());
        assertTrue(getResp.body().contains("\"0.0.0.0\""), "startIpAddress in GET response");

        HttpResponse<String> listResp = send("GET",
            ARM_BASE + "/flexibleServers/" + SERVER + "/firewallRules" + API, null);
        assertEquals(200, listResp.statusCode());
        assertTrue(listResp.body().contains(ruleName), "rule name in list");

        HttpResponse<String> delResp = send("DELETE", ruleUrl, null);
        assertEquals(204, delResp.statusCode());

        HttpResponse<String> getAfter = send("GET", ruleUrl, null);
        assertEquals(404, getAfter.statusCode());
    }

    @Test
    @Order(60)
    @DisplayName("Configuration put/get round-trips a server parameter")
    void configurationRoundTrip() throws Exception {
        String cfgUrl = ARM_BASE + "/flexibleServers/" + SERVER + "/configurations/max_connections" + API;

        HttpResponse<String> putResp = send("PUT", cfgUrl,
            "{\"properties\":{\"value\":\"200\",\"source\":\"user-override\"}}");
        assertEquals(200, putResp.statusCode(), "PUT configuration: " + putResp.body());

        HttpResponse<String> getResp = send("GET", cfgUrl, null);
        assertEquals(200, getResp.statusCode());
        assertTrue(getResp.body().contains("\"value\":\"200\""), "configuration value persisted");
    }

    @Test
    @Order(65)
    @DisplayName("PATCH rotates the admin password inside the live container")
    void passwordRotation() throws Exception {
        String newPwd = "FlociAz_Rotated456!";

        HttpResponse<String> patchResp = send("PATCH",
            ARM_BASE + "/flexibleServers/" + SERVER + API,
            "{\"properties\":{\"administratorLoginPassword\":\"" + newPwd + "\"}}");
        assertEquals(200, patchResp.statusCode(), "PATCH password: " + patchResp.body());

        HttpResponse<String> connectResp = send("GET",
            BASE + "/devstoreaccount1-mysql/flexibleServers/" + SERVER + "/connect", null);
        assertEquals(200, connectResp.statusCode());
        String rotatedUrl = extractField(connectResp.body(), "jdbcUrl");
        assertNotNull(rotatedUrl);
        assertTrue(rotatedUrl.contains(newPwd), "jdbcUrl should embed the rotated password");

        // The rotated credentials must actually authenticate against the running server.
        try (Connection conn = DriverManager.getConnection(rotatedUrl);
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT 1")) {
            assertTrue(rs.next());
        }

        // And the old password must no longer work.
        assertThrows(SQLException.class,
            () -> DriverManager.getConnection(defaultJdbcUrl).close(),
            "old password should be rejected after rotation");
    }

    @Test
    @Order(70)
    @DisplayName("DELETE app database removes it from server")
    void deleteDatabase() throws Exception {
        HttpResponse<String> resp = send("DELETE",
            ARM_BASE + "/flexibleServers/" + SERVER + "/databases/" + DB + API, null);
        assertEquals(204, resp.statusCode(), "DELETE database: " + resp.body());

        HttpResponse<String> getResp = send("GET",
            ARM_BASE + "/flexibleServers/" + SERVER + "/databases/" + DB + API, null);
        assertEquals(404, getResp.statusCode());
        // Read the connection string again: an earlier test rotated the admin password.
        HttpResponse<String> connectResp = send("GET",
            BASE + "/devstoreaccount1-mysql/flexibleServers/" + SERVER + "/connect", null);
        assertEquals(200, connectResp.statusCode(), "/connect failed: " + connectResp.body());
        String jdbcUrl = extractField(connectResp.body(), "jdbcUrl");
        assertNotNull(jdbcUrl, "jdbcUrl missing from /connect response");
        try (Connection admin = DriverManager.getConnection(jdbcUrl);
             Statement st = admin.createStatement();
             ResultSet rs = st.executeQuery("SHOW DATABASES LIKE '" + DB + "'")) {
            assertFalse(rs.next(), "the ARM DELETE should have dropped database " + DB);
        }
    }

    @Test
    @Order(80)
    @DisplayName("/_floci/state/reset wipes all MySQL state and frees the server name")
    void adminResetClearsState() throws Exception {
        HttpResponse<String> before = send("GET", ARM_BASE + "/flexibleServers/" + SERVER + API, null);
        assertEquals(200, before.statusCode(), "Server should exist before reset: " + before.body());

        HttpResponse<String> resetResp = send("POST", BASE + "/_floci/state/reset", null);
        assertEquals(200, resetResp.statusCode(), "/_floci/state/reset should return 200: " + resetResp.body());

        HttpResponse<String> afterServer = send("GET", ARM_BASE + "/flexibleServers/" + SERVER + API, null);
        assertEquals(404, afterServer.statusCode(), "Server should be gone after reset: " + afterServer.body());

        String checkBody = "{\"name\":\"" + SERVER + "\",\"type\":\"Microsoft.DBforMySQL/flexibleServers\"}";
        HttpResponse<String> checkResp = send("POST",
            BASE + "/subscriptions/" + SUB
            + "/providers/Microsoft.DBforMySQL/locations/eastus/checkNameAvailability" + API,
            checkBody);
        assertEquals(200, checkResp.statusCode());
        assertTrue(checkResp.body().contains("\"nameAvailable\":true"),
            "Name should be available again after reset: " + checkResp.body());
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    private static HttpResponse<String> send(String method, String url, String jsonBody) throws Exception {
        return send(method, url, jsonBody, Duration.ofSeconds(10));
    }

    private static HttpResponse<String> send(String method, String url, String jsonBody,
                                             Duration timeout) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .timeout(timeout);

        if (jsonBody != null) {
            builder.header("Content-Type", "application/json")
                   .method(method, HttpRequest.BodyPublishers.ofString(jsonBody));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    private static String extractField(String json, String field) {
        String needle = "\"" + field + "\":\"";
        int start = json.indexOf(needle);
        if (start < 0) return null;
        start += needle.length();
        int end = json.indexOf("\"", start);
        if (end < 0) return null;
        return json.substring(start, end).replace("\\/", "/");
    }
}
