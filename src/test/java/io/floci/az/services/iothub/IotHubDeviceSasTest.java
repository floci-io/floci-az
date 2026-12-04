package io.floci.az.services.iothub;

import io.floci.az.services.iothub.IotHubModels.Device;
import io.floci.az.services.iothub.IotHubSas.DeviceCheck;
import io.floci.az.services.iothub.IotHubSas.DeviceKey;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static io.floci.az.services.iothub.IotHubTestClient.sign;
import static io.floci.az.services.iothub.IotHubTestClient.token;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The token a device connects with: signed with one of its own keys, for {@code {host}/devices/{deviceId}}, without
 * {@code skn}, unexpired, and from an enabled device.
 */
@DisplayName("IoT Hub: device shared access signatures")
class IotHubDeviceSasTest {

    private static final String HOST = "my-hub.azure-devices.net";
    private static final String PRIMARY = key(1);
    private static final String SECONDARY = key(2);
    private static final Instant NOW = Instant.parse("2026-11-30T12:00:00Z");
    private static final long LATER = NOW.getEpochSecond() + 3600;

    private static String key(int seed) {
        byte[] bytes = new byte[32];
        java.util.Arrays.fill(bytes, (byte) seed);
        return Base64.getEncoder().encodeToString(bytes);
    }

    private static Device device(String deviceId, String status, String authType) {
        return new Device(deviceId, "gen-1", 1, status, null, null, authType, PRIMARY, SECONDARY, null, null, false,
                null, List.of());
    }

    private static Device device(String deviceId) {
        return device(deviceId, "enabled", "sas");
    }

    private static DeviceCheck check(String token, Device device) {
        return IotHubSas.checkDevice(token, HOST, device, NOW);
    }

    private static String resource(String deviceId) {
        return HOST + "/devices/" + deviceId;
    }

    @Test
    void eitherKeySignsAndTheCheckSaysWhichAndUntilWhen() {
        DeviceCheck primary = check(token(resource("d1"), null, PRIMARY, LATER), device("d1"));
        assertTrue(primary.accepted(), primary.refusal().orElse(""));
        assertEquals(DeviceKey.PRIMARY, primary.key());
        assertEquals(LATER, primary.expiresAt());

        DeviceCheck secondary = check(token(resource("d1"), null, SECONDARY, LATER), device("d1"));
        assertTrue(secondary.accepted(), secondary.refusal().orElse(""));
        assertEquals(DeviceKey.SECONDARY, secondary.key());
    }

    @Test
    void theHostIgnoresCaseAndTheDeviceIdDoesNot() {
        assertTrue(check(token("My-Hub.Azure-Devices.net/devices/d1", null, PRIMARY, LATER), device("d1"))
                .accepted());
        assertFalse(check(token(resource("D1"), null, PRIMARY, LATER), device("d1")).accepted());
    }

    @Test
    void aDeviceIdThatNeedsEncodingIsSignedEncoded() {
        String id = "sensor:1@lab";
        assertTrue(check(token(resource(id), null, PRIMARY, LATER), device(id)).accepted());
    }

    @Test
    void aSignatureOverTheLowerCaseResourcePasses() {
        // The documentation asks for the resource in lower case; IotHubSas accepts that form as it does for
        // policies. The device ID in sr itself must still match exactly.
        String sr = URLEncoder.encode(resource("Dev1"), StandardCharsets.UTF_8);
        String signature = sign(PRIMARY, URLEncoder.encode(resource("Dev1").toLowerCase(), StandardCharsets.UTF_8)
                + "\n" + LATER);
        String token = "SharedAccessSignature sr=" + sr + "&sig=" + URLEncoder.encode(signature, StandardCharsets.UTF_8)
                + "&se=" + LATER;
        assertTrue(check(token, device("Dev1")).accepted());
    }

    @Test
    void aTokenThatIsWrongInAnyWayIsRefused() {
        Device d1 = device("d1");
        assertRefused(check(token(resource("d1"), null, key(9), LATER), d1), "not valid for this device");
        assertRefused(check(token(resource("d2"), null, PRIMARY, LATER), d1), "another resource");
        assertRefused(check(token(HOST, null, PRIMARY, LATER), d1), "another resource");
        assertRefused(check(token(resource("d1") + "/modules/m1", null, PRIMARY, LATER), d1), "another resource");
        assertRefused(check(token("other.azure-devices.net/devices/d1", null, PRIMARY, LATER), d1),
                "another resource");
        assertRefused(check(token(resource("d1"), null, PRIMARY, NOW.getEpochSecond()), d1), "expired");
        assertRefused(check(token(resource("d1"), "device", PRIMARY, LATER), d1), "shared access policy");
        assertRefused(check("Bearer abc", d1), "not a shared access signature");
        assertRefused(check(null, d1), "not a shared access signature");
        assertRefused(check("SharedAccessSignature sr=x", d1), "malformed");
        assertRefused(check("SharedAccessSignature sr=" + resource("d1") + "&sig=x&se=soon", d1), "expiry");
    }

    @Test
    void aDisabledDeviceOrOneWithoutKeysCannotConnect() {
        assertRefused(check(token(resource("d1"), null, PRIMARY, LATER), device("d1", "disabled", "sas")),
                "disabled");
        assertRefused(check(token(resource("d1"), null, PRIMARY, LATER), device("d1", "enabled", "selfSigned")),
                "symmetric keys");
    }

    private static void assertRefused(DeviceCheck check, String reason) {
        assertFalse(check.accepted(), "expected a refusal mentioning '" + reason + "'");
        assertTrue(check.refusal().orElseThrow().contains(reason), check.refusal().orElseThrow());
        assertEquals(null, check.key());
    }

    /** A policy's rights, which a policy token is checked against, read as the spec spells them. */
    @Test
    void rightsAreReadInTheSpecsSpelling() {
        assertTrue(IotHubSas.permits("RegistryWrite, ServiceConnect, DeviceConnect", IotHubSas.Access.WRITE));
        assertTrue(IotHubSas.permits("RegistryWrite, ServiceConnect, DeviceConnect", IotHubSas.Access.READ));
        assertTrue(IotHubSas.permits("RegistryRead", IotHubSas.Access.READ));
        assertFalse(IotHubSas.permits("RegistryRead", IotHubSas.Access.WRITE));
        assertFalse(IotHubSas.permits("ServiceConnect, DeviceConnect", IotHubSas.Access.READ));
        assertFalse(IotHubSas.permits(null, IotHubSas.Access.READ));
    }
}
