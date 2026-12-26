package io.floci.az.services.vm;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.az.core.SyntheticHttpHeaders;
import io.floci.az.core.cloud.CloudDefaults;
import io.floci.az.core.directory.AzureDirectory;
import io.floci.az.core.directory.DirectoryOrigin;
import io.floci.az.core.directory.Subscription;
import io.floci.az.core.directory.SubscriptionState;
import io.floci.az.services.managedidentity.ArmIdentities;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageFactory;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Optional;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.*;
import static org.mockito.Mockito.*;

/**
 * A VM write that attaches a disk in another subscription is a write on that disk, so it is refused when that
 * subscription does not allow writes, as any write there is. The handler is driven directly: the ARM gate, which
 * would refuse the disk's own writes there, is not on this path, and the subscription's state is the directory's.
 */
class VmDiskLinkedSubscriptionTest {

    private static final String VM_SUB = "11111111-0000-4000-8000-000000000001";
    private static final String DISK_SUB = "22222222-0000-4000-8000-000000000002";
    private static final String DISK = "subscriptions/" + DISK_SUB + "/resourceGroups/rg/providers/Microsoft.Compute"
        + "/disks/data1";
    private static final String VM = "subscriptions/" + VM_SUB + "/resourceGroups/rg/providers/Microsoft.Compute"
        + "/virtualMachines/vm1";

    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final AzureDirectory directory = mock(AzureDirectory.class);
    private VmHandler handler;

    @BeforeEach
    void setUp() {
        when(config.services().vm().mocked()).thenReturn(true);
        StorageFactory factory = mock(StorageFactory.class);
        when(factory.<StoredObject>create("vm")).thenReturn(new InMemoryStorage<String, StoredObject>());
        when(factory.<StoredObject>create("vm-extensions")).thenReturn(new InMemoryStorage<String, StoredObject>());
        when(factory.<StoredObject>create("vm-disks")).thenReturn(new InMemoryStorage<String, StoredObject>());
        when(factory.<StoredObject>create("vm-disk-encryption-sets")).thenReturn(new InMemoryStorage<String, StoredObject>());
        VmDiskEncryptionSets sets = new VmDiskEncryptionSets(config, factory, mock(ArmIdentities.class), directory);
        handler = new VmHandler(config, mock(VmContainerManager.class), factory, CloudDefaults.catalogOnly(),
            new VmDisks(config, factory, directory, sets), sets,
            new VmSqlVirtualMachines(config, factory, directory));
        assertThat(send("PUT", DISK, "{\"location\":\"eastus\",\"properties\":{\"creationData\":"
            + "{\"createOption\":\"Empty\"},\"diskSizeGB\":4}}").getStatus(), equalTo(200));
    }

    @AfterEach
    void tearDown() {
        handler.shutdown();
    }

    private void diskSubscriptionIs(SubscriptionState state) {
        when(directory.subscription(DISK_SUB)).thenReturn(Optional.of(
            new Subscription(DISK_SUB, "tenant", "disks", state, DirectoryOrigin.CONFIG)));
    }

    private Response attach() {
        return send("PUT", VM, "{\"location\":\"eastus\",\"properties\":{\"storageProfile\":{\"dataDisks\":[{"
            + "\"name\":\"data1\",\"lun\":0,\"createOption\":\"Attach\",\"managedDisk\":{\"id\":\"/" + DISK + "\"}}]}}}");
    }

    @Test
    void aDiskInAReadOnlySubscriptionCannotBeAttachedSoItsDeleteStillPasses() {
        diskSubscriptionIs(SubscriptionState.DISABLED);
        Response refused = attach();
        assertThat(refused.getStatus(), equalTo(409));
        assertThat(String.valueOf(refused.getEntity()), containsString("ReadOnlyDisabledSubscription"));
        assertThat(send("GET", VM, null).getStatus(), equalTo(404));
        assertThat(send("DELETE", DISK, null).getStatus(), equalTo(200));
    }

    @Test
    void aDiskInAWritableSubscriptionCanBeAttached() {
        diskSubscriptionIs(SubscriptionState.ENABLED);
        assertThat(attach().getStatus(), equalTo(201));
        assertThat(send("DELETE", DISK, null).getStatus(), equalTo(409));
    }

    private Response send(String method, String path, String body) {
        byte[] bytes = body == null ? new byte[0] : body.getBytes(StandardCharsets.UTF_8);
        return handler.handle(new AzureRequest(method, "", "vm", path, new SyntheticHttpHeaders(Map.of()),
            new ByteArrayInputStream(bytes), Map.of(), Map.of(), null, false, null, null, path, null, null));
    }
}
