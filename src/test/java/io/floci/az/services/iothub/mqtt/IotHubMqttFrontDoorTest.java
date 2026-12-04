package io.floci.az.services.iothub.mqtt;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * What the front door decides before it looks a hub up: the server name that picks the hub, and the CONNECT
 * checks that need no registry. The checks that do are covered by {@code IotHubMqttDockerTest}.
 */
@DisplayName("IoT Hub MQTT: the front door's checks of a CONNECT")
class IotHubMqttFrontDoorTest {

    private static final String HOST = "hub1.azure-devices.net";
    private static final String USER = HOST + "/d1/?api-version=2021-04-12";

    /** Every check here returns before the front door uses any of its collaborators. */
    private final IotHubMqttFrontDoor frontDoor = new IotHubMqttFrontDoor(null, null, null, null, null, null, null);

    private int refusal(String sni, int level, String clientId, String user, String password) {
        IotHubMqttConnect connect = new IotHubMqttConnect(level, 0xC2, 60, clientId, null, null, user,
                password == null ? null : password.getBytes(StandardCharsets.UTF_8));
        return frontDoor.check(sni, connect, Instant.now()).refusal();
    }

    @Test
    void aConnectTheFrontDoorCannotServeIsRefusedWithTheMatchingConnack() {
        assertEquals(IotHubMqttConnect.UNACCEPTABLE_PROTOCOL_VERSION, refusal(HOST, 3, "d1", USER, "t"));
        assertEquals(IotHubMqttConnect.BAD_USER_NAME_OR_PASSWORD, refusal(HOST, 4, "d1", null, "t"));
        assertEquals(IotHubMqttConnect.BAD_USER_NAME_OR_PASSWORD, refusal(HOST, 4, "d1", USER, null));
        assertEquals(IotHubMqttConnect.BAD_USER_NAME_OR_PASSWORD, refusal(HOST, 4, "d1", HOST, "t"));
        assertEquals(IotHubMqttConnect.BAD_USER_NAME_OR_PASSWORD,
                refusal(HOST, 4, "d1", USER + "x".repeat(IotHubMqttFrontDoor.MAX_USER_NAME_CHARS), "t"));
        assertEquals(IotHubMqttConnect.NOT_AUTHORIZED, refusal("hub2.azure-devices.net", 4, "d1", USER, "t"),
                "the user name names another hub than the server name");
        assertEquals(IotHubMqttConnect.NOT_AUTHORIZED,
                refusal(HOST, 4, "d1", HOST + "/d1/m1/?api-version=2021-04-12", "t"), "a module identity");
        assertEquals(IotHubMqttConnect.IDENTIFIER_REJECTED, refusal(HOST, 4, "someone-else", USER, "t"));
        assertEquals(IotHubMqttConnect.IDENTIFIER_REJECTED, refusal(null, 4, "someone-else", USER, "t"),
                "without SNI the user name names the hub");
    }

    @Test
    void aDeviceChosenValueIsLoggedOnOneLineAndShortened() {
        assertEquals("a?b?c", IotHubMqttFrontDoor.printable("a\nb\rc"));
        assertEquals("x".repeat(256) + "...", IotHubMqttFrontDoor.printable("x".repeat(10_000)));
        assertNull(IotHubMqttFrontDoor.printable(null));
    }

    @Test
    void aHubHostNamePicksTheHub() {
        assertEquals("hub1.azure-devices.net", IotHubMqttFrontDoor.hostName("hub1.azure-devices.net"));
        assertEquals("Hub1.Azure-Devices.NET", IotHubMqttFrontDoor.hostName("Hub1.Azure-Devices.NET"));
        assertEquals("hub1.azure-devices.us", IotHubMqttFrontDoor.hostName("hub1.azure-devices.us"));
    }

    @Test
    void anyOtherNameLeavesTheChoiceToTheUserName() {
        assertNull(IotHubMqttFrontDoor.hostName(null));
        assertNull(IotHubMqttFrontDoor.hostName("localhost"));
        assertNull(IotHubMqttFrontDoor.hostName("floci-az"));
        assertNull(IotHubMqttFrontDoor.hostName("192.168.1.20"));
        assertNull(IotHubMqttFrontDoor.hostName("azure-devices.net"));
    }
}
