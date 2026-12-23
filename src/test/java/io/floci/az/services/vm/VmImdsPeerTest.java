package io.floci.az.services.vm;

import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

@QuarkusTest
class VmImdsPeerTest {

    private static final String VM_BASE = "/subscriptions/imds-peer-sub/resourceGroups/imds-peer-rg"
            + "/providers/Microsoft.Compute/virtualMachines/";
    private static final String API = "?api-version=2024-11-01";

    @Inject
    VmHandler handler;

    @InjectMock
    VmContainerManager containers;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
    }

    @Test
    void onlyUniqueAddressesOfRunningBackingContainersIdentifyVmPeers() {
        createVm("driver");
        when(containers.isRunning(any())).thenReturn(true);
        when(containers.addresses(any())).thenReturn(List.of("10.77.0.10"));

        assertEquals("driver", handler.vmForImdsPeer("10.77.0.10").orElseThrow().getName());

        when(containers.isRunning(any())).thenReturn(false);
        assertTrue(handler.vmForImdsPeer("10.77.0.10").isEmpty(),
                "an address in ARM metadata cannot identify a stopped or mocked VM");
    }

    @Test
    void ambiguousLivePeerAddressDoesNotIdentifyEitherVm() {
        createVm("driver");
        createVm("worker");
        when(containers.isRunning(any())).thenReturn(true);
        when(containers.addresses(any())).thenReturn(List.of("10.77.0.10"));

        assertTrue(handler.vmForImdsPeer("10.77.0.10").isEmpty());
    }

    private static void createVm(String name) {
        given().contentType("application/json").body("""
                {"location":"eastus","properties":{"networkProfile":{"networkInterfaces":[
                  {"id":"/subscriptions/imds-peer-sub/resourceGroups/imds-peer-rg/providers/Microsoft.Network/networkInterfaces/%s-nic"}
                ]}}}
                """.formatted(name))
                .put(VM_BASE + name + API).then().statusCode(201);
    }
}
