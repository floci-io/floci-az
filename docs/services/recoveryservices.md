# Azure Backup (Recovery Services)

Compatible with the `Microsoft.RecoveryServices` ARM management plane as the `azurerm_recovery_services_vault`,
`azurerm_backup_policy_vm`, `azurerm_backup_policy_vm_workload` and `azurerm_backup_protected_vm` Terraform resources
and the `az backup` commands use it. Floci AZ serves Recovery Services vaults, their backup policies and the virtual
machines they protect, so a stack that deploys them can create, read, update and destroy them.

> **Management plane only.** Nothing is backed up: a protected machine waits for its first backup for good. Recovery
> points, backups on demand, restores, protected items other than virtual machines, policies for file shares, and Azure
> Site Recovery are not served. A path that is not served answers `404`, and a policy for another workload `501`.

> **No Docker.** Vaults, policies and protected items are in-process ARM state.

---

## Features

- **Vaults**: `Microsoft.RecoveryServices/vaults` CreateOrUpdate, Update (`PATCH`), Get, Delete, and List by resource
  group and by subscription, with their SKU, network access, storage redundancy, cross-region restore, monitoring,
  immutability, soft delete and cross-subscription restore settings
- **Managed identity**: `SystemAssigned`, `UserAssigned` and both together. Each user-assigned one answers the ids of
  the [Managed Identity](managed-identity.md) it names
- **VM backup policies**: `V1` (standard) and `V2` (enhanced) policies, with daily, weekly and hourly schedules and
  daily, weekly, monthly and yearly retention. Azure's limits are checked, and refused with its codes and messages
- **Workload policies**: policies for SQL Server, SAP HANA and SAP ASE in virtual machines, with full, differential,
  incremental and log backups, checked against Azure's limits
- **Protected virtual machines**: protect, change the policy or the disks, stop, resume, delete, and restore a deleted
  one. The machine has to exist in [Virtual Machines](vm.md), in the region of the vault
- **Jobs, containers and protectable items**: what the writes above leave behind, as the Azure CLI lists them
- **Default policies**: a new vault has `DefaultPolicy`, `EnhancedPolicy` and `HourlyLogBackup`, as in Azure
- **Settings read by clients**: `backupconfig/vaultconfig`, `backupstorageconfig/vaultstorageconfig` and
  `replicationVaultSettings/default`

---

## Endpoints

```
PUT/GET/PATCH/DELETE .../providers/Microsoft.RecoveryServices/vaults/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.RecoveryServices/vaults
GET    /subscriptions/{sub}/providers/Microsoft.RecoveryServices/vaults
GET    .../vaults/{name}/operationStatus/{operation}
GET    .../vaults/{name}/operationResults/{operation}

GET    .../vaults/{name}/backupPolicies
PUT/GET/DELETE .../vaults/{name}/backupPolicies/{policy}

GET    .../vaults/{name}/backupconfig/vaultconfig
GET    .../vaults/{name}/backupstorageconfig/vaultstorageconfig
GET    .../vaults/{name}/replicationVaultSettings
PUT/GET .../vaults/{name}/replicationVaultSettings/default

PUT/GET/DELETE .../vaults/{name}/backupFabrics/{fabric}/protectionContainers/{container}/protectedItems/{item}
GET    .../protectedItems/{item}/operationsStatus/{operation}
GET    .../protectedItems/{item}/operationResults/{operation}
GET    .../vaults/{name}/backupOperations/{operation}
GET    .../vaults/{name}/backupProtectedItems
GET    .../vaults/{name}/backupProtectionContainers
GET    .../vaults/{name}/backupProtectableItems
GET    .../vaults/{name}/backupJobs
GET    .../vaults/{name}/backupJobs/{job}
GET    .../vaults/{name}/backupResourceGuardProxies
```

---

## Quickstart

### Azure CLI

```bash
az group create -n my-rg -l eastus
az backup vault create -g my-rg -n my-vault -l eastus
az backup policy list -g my-rg -v my-vault --backup-management-type AzureIaasVM
az backup protection enable-for-vm -g my-rg -v my-vault --vm my-vm --policy-name DefaultPolicy
az backup item list -g my-rg -v my-vault -o table
```

### Terraform / OpenTofu

```hcl
resource "azurerm_recovery_services_vault" "vault" {
  name                = "my-vault"
  location            = azurerm_resource_group.rg.location
  resource_group_name = azurerm_resource_group.rg.name
  sku                 = "Standard"
}

resource "azurerm_backup_policy_vm" "daily" {
  name                = "daily"
  resource_group_name = azurerm_resource_group.rg.name
  recovery_vault_name = azurerm_recovery_services_vault.vault.name

  backup {
    frequency = "Daily"
    time      = "23:00"
  }

  retention_daily {
    count = 10
  }
}

resource "azurerm_backup_protected_vm" "vm" {
  resource_group_name = azurerm_resource_group.rg.name
  recovery_vault_name = azurerm_recovery_services_vault.vault.name
  source_vm_id        = azurerm_linux_virtual_machine.vm.id
  backup_policy_id    = azurerm_backup_policy_vm.daily.id
}
```

---

## Behavior

The answers follow what Azure was recorded to answer (api-versions `2025-08-01` for vaults and `2024-10-01` for
policies):

- A `PUT` of a vault answers `201` with an operation for a new one and for a change of the settings, and `200` for any
  other write. It has to send the location, the SKU and `publicNetworkAccess`. Tags and settings it leaves out stay as
  they are
- A `PUT` without `identity` on a vault that has one is refused with `400 ManagedIdentityDetailsNotPresent`
- A `PATCH` answers `200` with the vault when it changes only the tags or a system-assigned identity, and `202` with an
  operation when it changes settings or a user-assigned identity. Settings the vault already has are no change. It
  cannot change the SKU
- Cross-region restore needs `GeoRedundant` storage and cannot be turned off again: the write is accepted, and its
  operation ends as `Failed` with `StorageModelModifyError`
- Settings of the wrong shape, such as a string for `encryption`, change nothing. Azure answers them with
  `500 CloudInternalError`, and those under `securitySettings` with `400 InvalidRestApiParameter`
- Soft delete cannot be turned off, neither on the vault nor through `backupconfig`
- Deleting a vault deletes its policies. It is not kept as a deleted vault
- A policy is written at once: `200` for a new one too. A write that leaves out `tieringPolicy` keeps the stored one, and
  a `V1` policy keeps `instantRpRetentionRangeInDays` in the same way. Other settings a write leaves out go back to
  their defaults
- A policy time without a date, as Terraform sends it, gets the day of the write
- Deleting a policy that does not exist is `400 BMSUserErrorPolicyObjectNotFound`, while reading one is `404`
- A list of vaults leaves out their security, redundancy, monitoring and encryption settings, which a `GET` of one has

The limits of a VM backup policy:

| Setting | Accepted |
|---|---|
| Daily retention | 7 to 9999 days, required for a daily or hourly schedule and refused for a weekly one |
| Weekly retention | 1 to 5163 weeks. For a weekly schedule it is required, on the same days as the schedule |
| Monthly and yearly retention | 1 to 1188 months, 1 to 99 years |
| Instant restore | 1 to 5 days for `V1`, 1 to 30 for `V2`, and shorter than the daily or weekly retention. The default is 2 and 7. With a weekly schedule, only 5 for `V1` and 5 to 30 for `V2` |
| Hourly schedule (`V2`) | every 4, 6, 8 or 12 hours, in a window of at least that and at most 24 hours |
| Archive tier (`TierAfter`) | after at least 3 months, with at least 6 months of monthly or yearly retention left |
| Times | on the hour or half past, the same for the schedule and every retention |
| Time zone | a Windows name such as `Pacific Standard Time`, not `America/Los_Angeles` |
| Name | 3 to 150 letters, digits and hyphens |

Azure was recorded to answer these limits of instant restore, which its documentation gives differently:

- A weekly `V1` policy gets 2 days when the write leaves them out, or keeps the days it had as a daily one, although a
  write that sends any number but 5 is refused. The documentation says it is always 5
- An hourly policy takes 30 days whatever its interval. The documentation says at most 17 for every 4 hours over 24

The type of a policy cannot change. In an immutable vault, no retention of a policy can be shortened. A policy that
protects a machine cannot be deleted (`400 BMSUserErrorPolicyObjectInUse`).

### Protected virtual machines

- A write or a delete of a protected item answers `202` with an operation, which is also a job. Azure checks the names,
  the policy and the body at once, and the machine in the operation: an unknown machine, one in another region and a LUN
  without a disk make the operation end as `Failed`
- The item answers `IRPending` with the last backup at `2001-01-01T00:00:00Z`, as in Azure before the first backup
- Azure finds the policy by its name in the vault of the item, whatever else its id says
- `diskExclusionProperties` a write leaves out stay as they are. An empty `extendedProperties` clears them
- A move from a `V1` to a `V2` policy is a `MigrateToEnhancedPolicy` job. Back to `V1` is refused
- `ProtectionStopped` keeps the item without a policy, and a write with a policy resumes it. `BackupsSuspended` needs an
  immutable vault
- A deleted item is kept for the days of the vault's soft delete, 14 by default. Until then `isRehydrate` restores it as
  `ProtectionStopped`, and any other write is refused
- One vault at a time protects a machine: another one gets `409`, until the item is deleted
- A vault that protects machines answers its delete with `202`, and the operation ends as `Failed`. Deleted items do not
  hold a vault back

## Differences from Azure

- A write is complete when it is answered: a vault is never seen as `Provisioning`, and `Retry-After` is 1 second
  instead of 60
- These answers are inferred, not recorded: lengthening soft delete, locking immutability, and the archive tier's limit
  of 6 months, which is documented. Azure refused a `TierAfter` of 3 months with 7 months of retention and accepted it
  with 12
- No backup runs, so an item never gets past `IRPending`, and stopping or deleting one never meets a recovery point
- Azure refuses a second write of an item while one is running. Here none is ever running
- Azure finds new machines to protect some minutes late, and lists deleted ones for a while. Here the list is current
- Inferred for protected items: how an immutable vault refuses a delete and a policy that keeps less, which is
  documented; restoring an item whose machine another vault protects by now; and the empty list of resource guards
- Inferred for workload policies: the limits of differential and incremental retention, and the refusals of an immutable
  vault
- Numbers of days, weeks, months, years and hours must be whole. How Azure answers a fraction is not recorded; here it
  is refused like a number out of range
- Inferred from the Azure CLI: soft delete is accepted as `AlwaysOn`, in any case, and answered as `AlwaysON`
- `costManagementSettings`, which the Azure CLI sends, is accepted at api-versions after `2025-08-01` but not stored
- In one recording Azure had `DefaultPolicy` again after its delete and several changes of the vault. Here it stays
  deleted
- What Azure requires of a policy with `TierRecommended` is not checked
- Whether the vault can reach the key of its `encryption` settings is not checked
- The messages of `400 InvalidRequestContent` do not name Azure's internal .NET types
- An unknown location is refused only under [`strict-locations`](arm.md), with the error every other service gives

---

## Configuration

```yaml
floci-az:
  services:
    recovery-services:
      enabled: true
  storage:
    services:
      recovery-services:
        mode: persistent   # optional; follows floci-az.storage.mode by default
```

| Env var | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_RECOVERY_SERVICES_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_STORAGE_SERVICES_RECOVERY_SERVICES_MODE` | global mode | Storage mode for vaults, policies and protected items |
