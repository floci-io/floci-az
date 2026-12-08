# Azure Virtual Machines (VM)

Compatible with the `azure-mgmt-compute` SDK, the `az vm` CLI, Terraform's `azurerm_linux_virtual_machine` and
`azurerm_virtual_machine_extension`, and any ARM-speaking client.

> **Mocked mode (default): no Docker required.** VMs are emulated as pure ARM control-plane
> resources: they provision instantly and report power state.
>
> **Container-backed mode:** set `FLOCI_AZ_SERVICES_VM_MOCKED=false` to back each VM with a real
> Linux container. The image is resolved from `storageProfile.imageReference` (falling back to
> `ubuntu:22.04`), and power actions map onto Docker: `start` → start, `powerOff`/`deallocate` →
> stop, `restart` → restart, delete → remove. VMs provision asynchronously (`Creating` →
> `Succeeded` once the container is running). If the container cannot be started (image pull
> failure, Docker unavailable), the VM reports `provisioningState: Failed`; see
> [Container start failures](#container-start-failures).

---

## Features

- **Lifecycle**: CreateOrUpdate, Get, Delete, List (by subscription and by resource group), UpdateTags
- **Power actions**: `start`, `powerOff`, `deallocate`, `restart`, `redeploy`, `reapply`
- **instanceView**: reports `ProvisioningState/*` and `PowerState/*` statuses
- **Extensions** (`virtualMachines/extensions`): CreateOrUpdate, Get, Update, Delete and List, stored as ARM
  documents under their VM; see [Extensions](#extensions)
- **Network integration**: VM ARM resources can reference `Microsoft.Network` network
  interfaces. The Network emulator supplies VNet, subnet, NIC, public IP, and NSG ARM resources
  so `azurerm_linux_virtual_machine` and its dependencies apply end-to-end.
- **Long-running operations**: power actions return `202` with `Azure-AsyncOperation`, `Location`
  and `Retry-After`. `Azure-AsyncOperation` is the operation resource: `200` with a `status` of
  `InProgress`, `Succeeded` or `Failed` (with an `error`). `Location` is the same URL with
  `monitor=true`: `202` while the action runs, `200` when it succeeded, and `500` with the ARM
  error envelope when it failed. The status is the action's real outcome: a power action whose
  container action fails leaves the VM as it was and fails its operation, and a `start` on a
  `Failed` VM follows the retried provisioning. An operation id that was never issued, or one of
  more than the newest 1024, answers `404`.
  Both `Azure-AsyncOperation` and `Location` preserve the request's authority and scheme,
  including `X-Forwarded-Proto` behind a TLS-terminating proxy. Requests without an authority
  or `Host` header fall back to the configured base URL.

---

## Endpoints

All operations use ARM paths:

```
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/virtualMachines/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/virtualMachines/{name}
PATCH  /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/virtualMachines/{name}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/virtualMachines/{name}
GET    .../virtualMachines/{name}/instanceView
POST   .../virtualMachines/{name}/{start|powerOff|deallocate|restart|redeploy|reapply}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/virtualMachines
GET    /subscriptions/{sub}/providers/Microsoft.Compute/virtualMachines
PUT    .../virtualMachines/{name}/extensions/{extension}
GET    .../virtualMachines/{name}/extensions/{extension}
PATCH  .../virtualMachines/{name}/extensions/{extension}
DELETE .../virtualMachines/{name}/extensions/{extension}
GET    .../virtualMachines/{name}/extensions

# Network resources are handled by the Microsoft.Network emulator.
```

See [Azure Virtual Network](network.md) for VNet, subnet, NIC, public IP, and NSG scope.

Use `?$expand=instanceView` on a Get to embed the instance view under `properties.instanceView`.

---

## Quickstart

### 1: Create a VM

```bash
curl -s -X PUT \
  "http://localhost:4577/subscriptions/my-sub/resourceGroups/my-rg/providers/Microsoft.Compute/virtualMachines/my-vm?api-version=2024-11-01" \
  -H "Content-Type: application/json" \
  -d '{
    "location": "eastus",
    "properties": {
      "hardwareProfile": {"vmSize": "Standard_B1s"},
      "storageProfile": {
        "imageReference": {
          "publisher": "Canonical",
          "offer": "0001-com-ubuntu-server-jammy",
          "sku": "22_04-lts",
          "version": "latest"
        },
        "osDisk": {"createOption": "FromImage", "caching": "ReadWrite"}
      },
      "osProfile": {"adminUsername": "azureuser", "computerName": "my-vm"},
      "networkProfile": {"networkInterfaces": [{"id": ".../networkInterfaces/my-nic"}]}
    }
  }'
```

The VM is returned with `properties.provisioningState = "Succeeded"` and starts in the
`PowerState/running` state.

### 2: Power actions

```bash
BASE="http://localhost:4577/subscriptions/my-sub/resourceGroups/my-rg/providers/Microsoft.Compute/virtualMachines/my-vm"
curl -s -X POST "$BASE/powerOff?api-version=2024-11-01"     # -> PowerState/stopped
curl -s -X POST "$BASE/start?api-version=2024-11-01"        # -> PowerState/running
curl -s -X POST "$BASE/deallocate?api-version=2024-11-01"   # -> PowerState/deallocated
```

### 3: Read power state

```bash
curl -s "$BASE/instanceView?api-version=2024-11-01"
# { "computerName": "my-vm", "osName": "Linux",
#   "statuses": [ {"code":"ProvisioningState/succeeded",...}, {"code":"PowerState/running",...} ] }
```

---

## Extensions

`Microsoft.Compute/virtualMachines/extensions`, at the shapes of Compute 2024-03-01, the version azurerm 3.x and 4.x
call. An extension is an ARM document under its VM: no extension handler runs, in mocked mode or in container-backed
mode, and every extension is `provisioningState: Succeeded`.

- A PUT answers `201` for a new extension and `200` for a replaced one, synchronously. A `location` left out is the
  VM's. The read-only `provisioningState` and `instanceView` a client sends are ignored.
- `protectedSettings` is accepted and never returned, as on Azure. It is not stored either.
- A PATCH replaces the properties it sends, and the tags when it sends them; `{"tags":{}}` clears them. An invalid
  PATCH leaves the extension as it was.
- DELETE answers `200`, or `204` when there was nothing to delete. Deleting the VM deletes its extensions.
- A PUT, GET, PATCH, DELETE or list under a VM that does not exist answers `404 ParentResourceNotFound`.
- `400 InvalidRequestContent` for a body that is not JSON, or a member that does not have its spec type: the string
  members (`publisher`, `type`, `typeHandlerVersion`, `forceUpdateTag`), the boolean members
  (`autoUpgradeMinorVersion`, `enableAutomaticUpgrade`, `suppressFailures`), the object members (`settings`,
  `protectedSettings`, `protectedSettingsFromKeyVault`), `provisionAfterExtensions` (an array of names), and `tags`
  (an object of strings).
- `400 InvalidParameter` for a `protectedSettingsFromKeyVault` without its required `secretUrl` or `sourceVault.id`,
  and for an extension that would carry both `protectedSettings` and `protectedSettingsFromKeyVault`.
- `$expand=instanceView` is not applied, and extensions are not listed in the VM's `resources`.

---

## Container start failures

In container-backed mode, a create whose backing container cannot be started keeps the VM
resource and reports it as failed instead of running:

- `properties.provisioningState` is `Failed`.
- The instance view carries a single `ProvisioningState/failed` status with level `Error` and no
  `PowerState/*` status, since there is nothing running.
- Clients that poll the create on `provisioningState` (Terraform's `azurerm_linux_virtual_machine`
  among them) stop with an error rather than waiting or treating the VM as created.
- Another PUT on the failed VM retries provisioning, and DELETE removes it as usual.
- A power action that turns the VM on (`start`, `restart`, `redeploy`, `reapply`) also retries
  provisioning. `powerOff` and `deallocate` leave the VM `Failed`, since there is no container to stop.

Mocked mode is unaffected: it never starts a container, so VMs always provision as `Succeeded`.

---

## Configuration

```yaml
floci-az:
  services:
    vm:
      enabled: true
      mocked: true              # true = no Docker, pure ARM state. false = container-backed
      default-image: "ubuntu:22.04"
```

| Env var | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_VM_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_SERVICES_VM_MOCKED` | `true` | Mocked mode (no Docker) |
| `FLOCI_AZ_SERVICES_VM_DEFAULT_IMAGE` | `ubuntu:22.04` | Fallback Docker image for unresolved image references |

---

## Notes & limitations

- Mocked mode does not run a real OS: there is no SSH, no guest agent, and `runCommand` is not executed.
- Extensions are never executed, in either mode: a `CustomScript` extension's command does not run in a
  container-backed VM.
- Container-backed mode (`mocked=false`) runs a stock base image kept alive with `tail -f /dev/null`;
  it is a real Linux container, not a true VM/hypervisor: there is no separate kernel, no cloud-init,
  and `osProfile.customData` / SSH key injection are not applied.
- Network dependency shells echo submitted properties with `provisioningState = "Succeeded"`;
  NIC private IPs and public IPs are synthesized, not allocated from a real address pool.
