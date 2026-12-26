package io.floci.az.services.vm;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.StoredObject;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.services.managedidentity.ArmIdentities;
import io.floci.az.services.vm.VmModels.VirtualMachine;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@DisplayName("VM: duplicates the old casing bug left behind are dropped with their containers")
class VmShadowedDuplicatesTest {

    private static final ObjectMapper MAPPER = CoreJackson.isoDateMapper();

    private static VirtualMachine vm(String name, String vmId) {
        VirtualMachine vm = new VirtualMachine();
        vm.setSubscriptionId("sub-dup");
        vm.setResourceGroup("rg");
        vm.setName(name);
        vm.setVmId(vmId);
        vm.setLocation("eastus");
        vm.setProvisioningState("Succeeded");
        vm.setTimeCreated(Instant.now());
        vm.setContainerId("container-" + vmId);
        return vm;
    }

    private static void put(InMemoryStorage<String, StoredObject> backend, String key, VirtualMachine vm,
                            Instant written) throws Exception {
        backend.put(key, new StoredObject(key, MAPPER.writeValueAsBytes(vm), Map.of(), written, "etag"));
    }

    @Test
    void theOlderCasingIsDroppedWithItsContainerAndTheNewerStays() throws Exception {
        InMemoryStorage<String, StoredObject> backend = new InMemoryStorage<>();
        put(backend, "sub-dup/rg/VM1", vm("VM1", "11111111-1111-1111-1111-111111111111"), Instant.now().minusSeconds(60));
        put(backend, "sub-dup/rg/vm1", vm("vm1", "22222222-2222-2222-2222-222222222222"), Instant.now());
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create("vm")).thenReturn(backend);
        VmContainerManager containers = mock(VmContainerManager.class);
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        VmDiskEncryptionSets sets = new VmDiskEncryptionSets(config, factory, mock(ArmIdentities.class),
            mock(AzureDirectory.class));
        VmHandler handler = new VmHandler(config, containers, factory, CloudDefaults.catalogOnly(),
                new VmDisks(config, factory, mock(AzureDirectory.class), sets), sets,
                new VmSqlVirtualMachines(config, factory, mock(AzureDirectory.class)));

        handler.dropShadowedVms();

        verify(containers).removeVm(argThat(vm -> "VM1".equals(vm.getName())));
        verify(containers, never()).removeVm(argThat(vm -> "vm1".equals(vm.getName())));
        assertFalse(backend.get("sub-dup/rg/VM1").isPresent(), "the shadowed duplicate is dropped");
        assertTrue(backend.get("sub-dup/rg/vm1").isPresent(), "the served copy stays");
    }
}
