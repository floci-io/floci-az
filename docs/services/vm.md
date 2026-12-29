# Azure Virtual Machines (VM)

Compatible with the `azure-mgmt-compute` SDK, the `az vm` CLI, Terraform's `azurerm_linux_virtual_machine`,
`azurerm_virtual_machine_extension`, `azurerm_managed_disk`, `azurerm_virtual_machine_data_disk_attachment`,
`azurerm_disk_encryption_set` and `azurerm_mssql_virtual_machine`, and any ARM-speaking client.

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
- **Extension images** (`locations/publishers`, extension types and versions): List and Get; see
  [Extension images](#extension-images)
- **Managed disks** (`disks`): CreateOrUpdate, Get, Update, Delete and List (by subscription and by resource group),
  attached to a VM through its `storageProfile.dataDisks`; see [Managed disks](#managed-disks)
- **Disk encryption sets** (`diskEncryptionSets`): CreateOrUpdate, Get, Update, Delete, List (by subscription and by
  resource group) and ListAssociatedResources, named by a disk's `encryption.diskEncryptionSetId`; see
  [Disk encryption sets](#disk-encryption-sets)
- **SQL virtual machines** (`Microsoft.SqlVirtualMachine/sqlVirtualMachines`): CreateOrUpdate, Get, Update, Delete and
  List (by subscription and by resource group); see [SQL virtual machines](#sql-virtual-machines)
- **Resource SKUs** (`skus`): List, answered with no SKUs; see [Resource SKUs](#resource-skus)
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
GET    /subscriptions/{sub}/providers/Microsoft.Compute/locations/{location}/publishers
GET    .../publishers/{publisher}/artifacttypes/vmextension/types
GET    .../publishers/{publisher}/artifacttypes/vmextension/types/{type}/versions
GET    .../publishers/{publisher}/artifacttypes/vmextension/types/{type}/versions/{version}
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/disks/{disk}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/disks/{disk}
PATCH  /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/disks/{disk}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/disks/{disk}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/disks
GET    /subscriptions/{sub}/providers/Microsoft.Compute/disks
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/diskEncryptionSets/{set}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/diskEncryptionSets/{set}
PATCH  /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/diskEncryptionSets/{set}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/diskEncryptionSets/{set}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/diskEncryptionSets/{set}/associatedResources
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Compute/diskEncryptionSets
GET    /subscriptions/{sub}/providers/Microsoft.Compute/diskEncryptionSets
GET    /subscriptions/{sub}/providers/Microsoft.Compute/skus
PUT    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines/{vm}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines/{vm}
PATCH  /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines/{vm}
DELETE /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines/{vm}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines
GET    /subscriptions/{sub}/providers/Microsoft.SqlVirtualMachine/sqlVirtualMachines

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

`Microsoft.Compute/virtualMachines/extensions`, at the shapes of Compute 2024-03-01, the version azurerm 4.x
calls. An extension is an ARM document under its VM: no extension handler runs, in mocked mode or in container-backed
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

### Extension images

`az vm extension set` without `--version` looks up the newest version of the extension: it lists the location's
publishers, the publisher's extension types and the type's versions. `az vm extension image list`, `list-names`,
`list-versions` and `show` read the same paths, as do the SDKs' extension image clients.

- The answers are a snapshot of Azure's catalogue for `eastus`, read on 2026-12-23 at Compute 2024-11-01, and are the
  same for every location. A version Azure published later is not listed; an extension can still be created with any
  `typeHandlerVersion`, listed or not.
- The snapshot has the 24 Microsoft publishers of common extensions, with every type and version each had. Azure lists
  over 2,600 publishers, nearly all of them VM image publishers, which are not listed here. The VM image paths
  below a publisher (`artifacttypes/vmimage`) are not served.
- Names match in any casing. `404 NotFound` for an unknown publisher, type or version.
- `versions` applies `$top`, `$orderby=name [asc|desc]`, and `$filter` as `startswith(name,'...')` or `name eq '...'`.
  Any other expression answers `400 BadRequest`. Versions are in text order (`2.1.10` before `2.1.2`), as on Azure.

---

## Managed disks

`Microsoft.Compute/disks`, at the shapes of Compute 2023-04-02, the version azurerm 3.x, 4.x and 5.x call. A disk is an ARM
document: no storage backs it, in mocked mode or in container-backed mode, and a container-backed VM does not mount
it. The behaviour below was checked against Azure.

- A PUT answers `200`, for a new disk and for a replaced one, with `provisioningState: Succeeded`. Azure answers `202`
  and finishes later; the spec allows `200`, and clients read the state from the body. A replaced disk keeps its
  `uniqueId` and `timeCreated`, and its `diskSizeGB` and `creationData` members when it is sent none.
- A `Copy` of a disk takes the source's `diskSizeGB` when it is sent none, and the source's `uniqueId` as
  `creationData.sourceUniqueId`. A copy smaller than its source answers `400 InvalidParameter`, and one of a disk that
  does not exist `404 NotFound`.
- Azure's defaults are filled in: `sku` `Standard_LRS` when none is sent, `encryption.type`
  `EncryptionAtRestWithPlatformKey`, `networkAccessPolicy` `AllowAll` and `publicNetworkAccess` `Enabled`. Every disk
  answers `timeCreated`, `uniqueId`, `diskState` and, when it has a size, `diskSizeBytes`. `sku.tier` is `Standard`
  for `Standard_LRS`, `StandardSSD_LRS` and `StandardSSD_ZRS`, and `Premium` for `Premium_LRS` and `Premium_ZRS`; it
  is left out for `UltraSSD_LRS` and `PremiumV2_LRS`. The read-only members a client sends back are ignored.
- A PATCH replaces the properties it sends, and `sku` and `tags` when it sends them. A member sent as `null` is left
  as it was, as Azure leaves it.
- A disk can grow but not shrink: a PUT or PATCH with a smaller `diskSizeGB` answers `400 BadRequest`. Its
  `creationData` cannot change: a PUT or PATCH that sends a different one answers `409 PropertyChangeNotAllowed`.
- `diskSizeGB` must be from 1 to 32767 (`400 InvalidParameter`), and a value past a 32-bit integer answers
  `400 BadRequest`. The upper bound is not checked for `UltraSSD_LRS` and `PremiumV2_LRS`, whose larger one was not
  seen.
- A disk's writes and deletes run one at a time, so a write never checks one version of a disk and stores over
  another.
- DELETE answers `200`, or `204` when there was nothing to delete.
- A VM attaches a disk with a data disk whose `createOption` is `Attach` and whose `managedDisk.id` is the disk's.
  While it does, the disk answers `managedBy` (the VM's id) and `diskState: Attached`, and a DELETE of the disk answers
  `409 OperationNotAllowed`. Removing the data disk from the VM, or deleting the VM, leaves it `Unattached`.
- A VM PUT that attaches a disk Azure would not attach is refused, and leaves the VM as it was:
    - a disk that does not exist, or is in another region: `404 NotFound`, with the disk's id as `target`;
    - a data disk with no `managedDisk.id`: `404 NotFound` naming the disk its `name` would be in the VM's resource
      group when there is none, and `400 InvalidParameter` when there is;
    - a `managedDisk.id` that is not a resource id: `400 LinkedInvalidPropertyId`; one of a resource that is not a
      disk: `400 InvalidParameter`;
    - a disk in another subscription: `403 LinkedAuthorizationFailed` when that subscription is not known, and the
      read-only refusal when it does not allow writes, since an attach is a write on the disk;
    - a disk another VM has attached: `409 ConflictingUserInput`, unless its `maxShares` is above 1. A disk shared that
      way answers one of its VMs as `managedBy`.
- A VM answers each data disk with `deleteOption: Detach` and `toBeDetached: false` when it did not set them, and an
  attached disk with that disk's current `diskSizeGB`. The data disk list is otherwise answered as it was sent, so a
  client that reads the VM, appends a data disk and writes it back keeps the others.
- With `parity-overrides.resource-group-delete`, deleting the resource group deletes its VMs and the disks attached to
  them: a disk that answers `409` while its VM is still there is deleted once the VM is gone. A disk a VM in another
  group has attached blocks the delete, as on Azure: the group and what was left in it stay, and the delete's poll
  answers `409 ResourceGroupDeletionBlocked`. Disks are listed by the generic resource listings only under that
  override.
- `400 InvalidParameter` for a disk with no `creationData`, a `creationData` with no `createOption`, an `Empty` disk
  with no `diskSizeGB`, and a `sku.name` Azure does not offer for disks. `400 LocationRequired` for a disk with no
  `location`.
- Not reproduced: `diskIOPSReadWrite`, `diskMBpsReadWrite` and a Premium disk's `tier`, which Azure fills in from a
  table per sku and size; a disk answers them only when they were sent. The OS disk a VM is created with is not a
  `disks` resource. `beginGetAccess` and `endGetAccess` are not served.
- A disk can name a [disk encryption set](#disk-encryption-sets) in `encryption.diskEncryptionSetId`; the checks it
  gets are listed there.

## Disk encryption sets

`Microsoft.Compute/diskEncryptionSets`, at the shapes of Compute 2022-03-02, the version azurerm calls. A set is an ARM
document naming the Key Vault key its disks are to be encrypted with. The emulator never reaches the key or its vault:
no disk is encrypted, and the refusals Azure answers when the set's identity cannot reach the key are not reproduced.
Every other answer below is the one Azure gave for the same request.

- A PUT or PATCH answers `200` with the finished set and `provisioningState: Succeeded`. Azure answers `202` and
  finishes within a second; the spec allows `200`. A DELETE answers `200`, and `204` for a set that does not exist.
- A new set needs an `identity`; a system-assigned one gets a `principalId` and `tenantId`, which a replacement or a
  PATCH that keeps the identity keeps. `encryptionType` defaults to `EncryptionAtRestWithCustomerKey` and is answered in
  the spec's spelling whatever its case. `rotationToLatestKeyVersionEnabled` and `federatedClientId` are answered only
  when they were sent. The flag is answered as a boolean: `"true"` and `"false"` in any case and numbers are read as
  Azure reads them, and another string or an object answers `400 BadRequest`. `previousKeys`,
  `lastKeyRotationTimestamp` and `provisioningState` sent by a client are dropped, and a set whose key never rotated
  answers neither `previousKeys` nor `lastKeyRotationTimestamp`, as on Azure.
- `activeKey.keyUrl` must be a versioned key URL (`https://<vault>/keys/<name>/<version>`), even with
  `rotationToLatestKeyVersionEnabled`, or the write answers `400 InvalidParameter`. An `activeKey.sourceVault` must be
  an object (`400 BadRequest`) with an `id` (`400 InvalidParameter`) that is a string (`400 LinkedAuthorizationFailed`),
  names a `Microsoft.KeyVault` vault or managed HSM (`400 InvalidParameter`) in a subscription the emulator knows
  (`403 LinkedAuthorizationFailed`), and is the vault the URL names (`400 BadRequest`). It may be in another resource
  group. A `sourceVault` sent as null is not answered.
- A create answers `400 InvalidParameter` for a missing `identity`, `properties`, `activeKey` or `keyUrl`, and for a
  name that is not 1 to 80 letters, digits, `_`, `.` and `-` starting with a letter or digit and not ending with `-`.
  An identity of `None` answers `400 BadRequest`, a user-assigned identity naming none `400 MissingIdentityIds`, and an
  unknown `encryptionType` or identity type `400`.
- A set cannot change its `encryptionType` (`409 PropertyChangeNotAllowed`) or its location
  (`409 InvalidResourceLocation`). A replacement or PATCH can set the identity to `None`, which removes it, but a
  replacement that also changes the key answers `409 OperationNotAllowed`. A PATCH member sent as null changes
  nothing.
- `associatedResources` lists the ids of the disks that name the set, with their resource group and name in capitals,
  as Azure answers them. A set a disk names cannot be deleted: `409 OperationNotAllowed` names the first such disk.
  With `parity-overrides.resource-group-delete`, deleting the resource group deletes the set once its disks are gone.
- A disk that names a set takes the type it was sent, or the set's when it was sent none, and answers the set's id
  with the resource group in capitals, as Azure does (azurerm compares it without case). A type is answered in the
  spec's spelling whatever its case. A disk write is refused for:
    - a `diskEncryptionSetId` that is not a string: `400 LinkedAuthorizationFailed`, and one in a subscription the
      emulator does not know: `403 LinkedAuthorizationFailed`;
    - an `encryption` that is not an object, or a `type` that is not an `EncryptionType`, whether or not a set is
      named: `400 BadRequest`;
    - a `diskEncryptionSetId` that is not a resource id: `400 LinkedInvalidPropertyId`;
    - `EncryptionAtRestWithPlatformKey` with a set, or a customer-key type with none: `400 InvalidParameter`;
    - an id of a resource that is not a set, a set that does not exist or is in another region, and a type that is not
      the set's: `400 BadRequest`;
    - a set whose identity was removed: `409 OperationNotAllowed`.
- A PATCH of a disk's `encryption` replaces it whole, so `{"type": "EncryptionAtRestWithPlatformKey"}` drops the set.
- Not reproduced: key access checks, key rotation, `ConfidentialVmEncryptedWithCustomerKey` sets used by a VM's OS
  disk, and a VM's OS disk naming a set.

---

## SQL virtual machines

`Microsoft.SqlVirtualMachine/sqlVirtualMachines`, at the shapes of 2023-10-01, the version azurerm calls. A SQL virtual
machine is the record that registers a VM with Azure's SQL Server agent, and carries the agent's settings. The emulator
stores both: no SQL Server is run, configured, patched or backed up. The type is served with the VM service and turned
off with it. Unless marked as inferred, every answer below is one Azure gave for the same request.

- A create answers `201` and an update `200`, with the finished resource and `provisioningState: Succeeded`. Azure
  answers them while the work, which takes minutes, is still running. A DELETE answers `200`, where Azure answers `202`,
  and `204` when there is none. It leaves the VM; deleting the VM deletes its SQL virtual machine.
- It has its VM's name and location, and the VM must exist: `400 MismatchSqlVmAndVmName`, `400 VmLocationMismatch` and
  `404 ResourceDoesNotExist`. A `virtualMachineResourceId` that is missing, is not a string, is not a resource id or is
  not a VM's answers `400`. One in another resource group answers `400 MismatchSqlVmAndVmRgName` whether or not that VM
  exists, so an update cannot move a registration to another VM; the same answer for one in another subscription, and
  for a create, is inferred.
- A VM made from a `MicrosoftSQLServer` marketplace image has its `sqlImageOffer` and `sqlImageSku` (the edition) read
  from the image, and a `sqlServerLicenseType` of `PAYG` when none is sent. On any other VM a write with no license type
  answers `400 SqlLicenseTypeMissing`; that a write with one is taken there is inferred.
- An update to `AHUB` on a Developer, Express or Web edition answers `400 CannotConvertToFreeBenefit` and leaves
  `provisioningState: Failed` until the next write. Azure was not asked for a create with it, which is taken here.
- `sqlManagement` is `LightWeight` until a write sends settings, and `Full` from then on, whatever value is sent. A PUT
  keeps the settings it leaves out, but not the `tags`. That it also keeps the groups left out of the server or storage
  settings it does send, and the `collation` left out of the instance settings, is inferred.
- Settings are answered only to a GET with `$expand=*`, with Azure's defaults for those never sent. That a GET without
  it leaves them out is inferred from the answers to writes and from azurerm, which always sends it.
- Never answered: passwords, keys and secrets, the SQL login, `wsfcDomainCredentials`, and the storage account and key
  vault they are for. That comes from azurerm, which keeps them from its configuration.
- Settings turned on with a missing or out-of-range member answer `400 InvalidArgument` or `400 ArgumentNotInRange`, and
  a value outside its enum `400 InvalidResourceIdSegment`. So does a value that cannot be read as its member's type.
  Azure reads them leniently: `"true"` and `5` turn `enableAutomaticUpgrade` on, an hour of `2.5` is `2`, and a number
  or an empty string as `leastPrivilegeMode` changes nothing. The same reading of the other booleans and integers, and
  the refusal of an integer past 32 bits, are inferred.
- `leastPrivilegeMode: Enabled` needs the `Full` mode: `400 LeastPrivilegeModeEnableNotSupported`. That a create, or a
  write that also sends settings, follows the same rule is inferred.
- The `collation` cannot be changed by an update
  (`400 SqlServerSettingCollationNotAllowedToUpdate`); that the stored one can be sent again is inferred from azurerm.
- A PATCH replaces the `tags` and takes nothing else: `400 MissingPatchParameters`.
- Not reproduced: `sqlVirtualMachineGroups` and their listeners, so a `sqlVirtualMachineGroupResourceId` answers the
  `404 SubscriptionDoesNotHaveSqlVMGroupInResourceGroup` Azure gives for one that does not exist; `additionalVmPatch` in
  a PATCH; the assessment, redeploy and troubleshoot actions; and the `SqlIaasExtension` Azure lists among the VM's
  extensions while the VM is registered.

---

## Resource SKUs

`GET /subscriptions/{sub}/providers/Microsoft.Compute/skus` (`ResourceSkus_List`, Compute 2021-07-01, the version
azurerm calls) answers `200` with `{"value":[]}`: no SKU is listed, for any location.

- Azure's list cannot be reproduced. It had 1,704 entries for eastus on 2026-12-13 (about 3 MB), and 83,643 across 79
  locations with no filter; the entries differ by region and by subscription, and no public file holds them. An empty
  list is what Azure answers for a location that offers no SKUs.
- As on Azure, the answer has no `nextLink`, `$filter=location eq '...'` takes a location's name or display name, a
  filter on any other field is ignored, and an api-version Azure does not publish answers the same list.
- azurerm reads the list for the VM's location before it grows an attached disk. With no SKU listed it powers the VM
  off, deallocates it, patches the disk and starts the VM again, rather than resizing in place, so `disk_size_gb` on
  an attached `azurerm_managed_disk` grows. Growing an unattached disk does not read the list.
- `az vm list-skus` and the SDKs' SKU listings show nothing.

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
