package io.floci.az.services.managedidentity;

import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.QuarkusTestProfile;
import io.floci.az.services.vm.VmContainerManager;
import io.quarkus.test.InjectMock;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayOutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@QuarkusTest
@TestProfile(ManagedIdentityVmScopedTest.ScopedProfile.class)
class ManagedIdentityVmScopedTest {

    private static final int PROXY_PORT = 45777;

    @InjectMock
    VmContainerManager containers;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void callerSuppliedPeerHeaderCannotSelectMockedVmIdentity() {
        String identity = "/subscriptions/scoped-sub/resourceGroups/scoped-rg/providers/"
                + "Microsoft.ManagedIdentity/userAssignedIdentities/scoped-id";
        given().contentType("application/json").body("{\"location\":\"eastus\"}")
                .put(identity + "?api-version=2023-01-31").then().statusCode(201);
        String clientId = given().get(identity + "?api-version=2023-01-31").then().statusCode(200)
                .extract().path("properties.clientId");
        String nic = "/subscriptions/scoped-sub/resourceGroups/scoped-rg/providers/"
                + "Microsoft.Network/networkInterfaces/mock-nic";
        given().contentType("application/json").body("""
                {"location":"eastus","properties":{"ipConfigurations":[
                  {"name":"ipconfig1","properties":{"privateIPAddress":"10.77.0.10","privateIPAllocationMethod":"Static"}}
                ]}}
                """).put(nic + "?api-version=2023-09-01").then().statusCode(200);
        given().contentType("application/json").body(Map.of("location", "eastus", "identity",
                Map.of("type", "UserAssigned", "userAssignedIdentities", Map.of(identity, Map.of())),
                "properties", Map.of("networkProfile", Map.of("networkInterfaces", List.of(Map.of("id", nic))))))
                .put("/subscriptions/scoped-sub/resourceGroups/scoped-rg/providers/"
                        + "Microsoft.Compute/virtualMachines/mock-vm?api-version=2024-11-01")
                .then().statusCode(201);

        given().header("Metadata", "true")
                .header("X-Floci-Imds-Peer", "10.77.0.10")
                .when().get("/metadata/identity/oauth2/token?resource=https://management.azure.com/"
                        + "&client_id=" + clientId + "&api-version=2018-02-01")
                .then().statusCode(400)
                .body("error_description", equalTo("Identity not found"));
    }

    @Test
    void trustedProxyPeerSelectsIdentityOnlyForRunningContainerAddress() throws Exception {
        String vm = "/subscriptions/scoped-sub/resourceGroups/scoped-rg/providers/"
                + "Microsoft.Compute/virtualMachines/live-vm";
        given().contentType("application/json").body("{\"location\":\"eastus\",\"identity\":{\"type\":\"SystemAssigned\"}}")
                .put(vm + "?api-version=2024-11-01").then().statusCode(201);
        when(containers.isRunning(any())).thenReturn(true);
        when(containers.addresses(any())).thenReturn(List.of("127.0.0.1"));

        String request = "GET /metadata/identity/oauth2/token?resource=https://management.azure.com/"
                + "&api-version=2018-02-01 HTTP/1.1\r\nHost: localhost\r\nMetadata: true\r\nConnection: close\r\n\r\n";
        ByteArrayOutputStream response = new ByteArrayOutputStream();
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PROXY_PORT));
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            socket.getInputStream().transferTo(response);
        }
        org.junit.jupiter.api.Assertions.assertTrue(response.toString(StandardCharsets.UTF_8).startsWith("HTTP/1.1 200"));

        when(containers.addresses(any())).thenReturn(List.of("10.77.0.10"));
        given().header("Metadata", "true").header("X-Floci-Imds-Peer", "10.77.0.10")
                .get("/metadata/identity/oauth2/token?resource=https://management.azure.com/&api-version=2018-02-01")
                .then().statusCode(400).body("error_description", equalTo("Identity not found"));

        when(containers.isRunning(any())).thenReturn(false);
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress("127.0.0.1", PROXY_PORT));
            socket.setSoTimeout(5_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            response.reset();
            socket.getInputStream().transferTo(response);
        }
        org.junit.jupiter.api.Assertions.assertTrue(response.toString(StandardCharsets.UTF_8).startsWith("HTTP/1.1 400"));
    }

    public static class ScopedProfile implements QuarkusTestProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            return Map.of(
                    "floci-az.services.managed-identity.imds-vm-scoping", "true",
                    "floci-az.tls.enabled", "true",
                    "floci-az.tls.https-port", "0",
                    "floci-az.port", Integer.toString(PROXY_PORT),
                    "quarkus.http.port", "4570",
                    "quarkus.http.test-port", "4570");
        }
    }
}
