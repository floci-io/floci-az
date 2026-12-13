package io.floci.az.services.vm;

import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.services.vm.VmModels.VirtualMachine;
import io.floci.az.testing.VmContainersProfile;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.when;

/**
 * What the disk lock holds and what it does not: a disk write's read, checks and write run with no other disk write
 * in progress, so none stores over a version it did not check; and a VM write releases it before starting the VM's
 * container, so a slow start holds up no disk, and the readiness poller does not wait on it either.
 */
@QuarkusTest
@TestProfile(VmContainersProfile.class)
class VmDiskLockTest {

    private static final String API = "?api-version=2023-04-02";
    private static final String GROUP = "/subscriptions/sub-disklock/resourceGroups/rg-disklock";
    private static final String DISK = GROUP + "/providers/Microsoft.Compute/disks/data1";
    private static final String VM = GROUP + "/providers/Microsoft.Compute/virtualMachines/vm1";
    private static final String EMPTY_DISK = "{\"location\":\"eastus\",\"properties\":{\"creationData\":"
        + "{\"createOption\":\"Empty\"},\"diskSizeGB\":4}}";

    @Inject
    VmDisks disks;

    @InjectMock
    VmContainerManager containerManager;

    @BeforeEach
    void reset() {
        given().post("/_floci/state/reset").then().statusCode(200);
        doNothing().when(containerManager).startVm(any(VirtualMachine.class));
    }

    private static int send(String method, String path, String body) {
        return given().contentType(ContentType.JSON).body(body).when().request(method, path + API).statusCode();
    }

    @Test
    void aDiskWriteWaitsWhileAnotherHoldsTheLock() throws Exception {
        assertThat(send("PUT", DISK, EMPTY_DISK), equalTo(200));
        CountDownLatch holding = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Void> holder = CompletableFuture.runAsync(() -> disks.exclusively(() -> {
            holding.countDown();
            try {
                release.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            return null;
        }));
        assertThat(holding.await(10, TimeUnit.SECONDS), equalTo(true));

        CompletableFuture<Integer> patch = CompletableFuture.supplyAsync(
            () -> send("PATCH", DISK, "{\"properties\":{\"diskSizeGB\":8}}"));
        CompletableFuture<Integer> put = CompletableFuture.supplyAsync(
            () -> send("PUT", DISK, EMPTY_DISK.replace("\"diskSizeGB\":4", "\"diskSizeGB\":16")));
        assertThrows(TimeoutException.class, () -> patch.get(500, TimeUnit.MILLISECONDS));
        assertThrows(TimeoutException.class, () -> put.get(1, TimeUnit.MILLISECONDS));

        release.countDown();
        holder.get(10, TimeUnit.SECONDS);
        assertThat(patch.get(10, TimeUnit.SECONDS), anyOf(equalTo(200), equalTo(400)));
        assertThat(put.get(10, TimeUnit.SECONDS), equalTo(200));
    }

    @Test
    void aVmWhoseContainerIsStartingHoldsUpNoOtherVmsReadiness() throws Exception {
        String slow = VM;
        String quick = GROUP + "/providers/Microsoft.Compute/virtualMachines/vm-quick";
        // Two VMs whose locks are different stripes, so only the poller could make one wait on the other.
        assertThat(Math.floorMod(ArmResourceId.parse(slow).orElseThrow().canonicalKey().hashCode(), 64),
            not(equalTo(Math.floorMod(ArmResourceId.parse(quick).orElseThrow().canonicalKey().hashCode(), 64))));
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        doAnswer(invocation -> {
            VirtualMachine vm = invocation.getArgument(0);
            if ("vm1".equals(vm.getName())) {
                starting.countDown();
                started.await(60, TimeUnit.SECONDS);
            } else {
                vm.setContainerId("container-" + vm.getName());
            }
            return null;
        }).when(containerManager).startVm(any(VirtualMachine.class));
        when(containerManager.isRunning(any(VirtualMachine.class)))
            .thenAnswer(invocation -> ((VirtualMachine) invocation.getArgument(0)).getContainerId() != null);
        String body = "{\"location\":\"eastus\",\"properties\":{\"hardwareProfile\":{\"vmSize\":\"Standard_B1s\"}}}";

        CompletableFuture<Integer> slowPut = CompletableFuture.supplyAsync(() -> given().contentType(ContentType.JSON)
            .body(body).when().put(slow + "?api-version=2024-03-01").statusCode());
        try {
            assertThat(starting.await(10, TimeUnit.SECONDS), equalTo(true));
            given().contentType(ContentType.JSON).body(body).when().put(quick + "?api-version=2024-03-01")
                .then().statusCode(201);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
            String state = null;
            while (System.nanoTime() < deadline && !"Succeeded".equals(state)) {
                Thread.sleep(250);
                state = given().when().get(quick + "?api-version=2024-03-01").then().statusCode(200)
                    .extract().path("properties.provisioningState");
            }
            assertThat(state, equalTo("Succeeded"));
        } finally {
            started.countDown();
        }
        assertThat(slowPut.get(10, TimeUnit.SECONDS), equalTo(201));
    }

    @Test
    void aVmWhoseContainerIsStartingHoldsUpNoDiskWrite() throws Exception {
        CountDownLatch starting = new CountDownLatch(1);
        CountDownLatch started = new CountDownLatch(1);
        doAnswer(invocation -> {
            starting.countDown();
            started.await(30, TimeUnit.SECONDS);
            return null;
        }).when(containerManager).startVm(any(VirtualMachine.class));

        CompletableFuture<Integer> vm = CompletableFuture.supplyAsync(() -> given().contentType(ContentType.JSON)
            .body("{\"location\":\"eastus\",\"properties\":{\"hardwareProfile\":{\"vmSize\":\"Standard_B1s\"}}}")
            .when().put(VM + "?api-version=2024-03-01").statusCode());
        assertThat(starting.await(10, TimeUnit.SECONDS), equalTo(true));
        try {
            CompletableFuture<Integer> diskWrites = CompletableFuture.supplyAsync(
                () -> send("PUT", DISK, EMPTY_DISK) * 1000 + send("DELETE", DISK, ""));
            assertThat(diskWrites.get(10, TimeUnit.SECONDS), equalTo(200 * 1000 + 200));
        } finally {
            started.countDown();
        }
        assertThat(vm.get(10, TimeUnit.SECONDS), equalTo(201));
        given().when().get(VM + "?api-version=2024-03-01").then().statusCode(200)
            .body("properties.provisioningState", equalTo("Creating"));
    }
}
