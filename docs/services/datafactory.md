# Azure Data Factory

Compatible with the `Microsoft.DataFactory` ARM management plane as the `azurerm_data_factory`,
`azurerm_data_factory_integration_runtime_azure` and `azurerm_data_factory_integration_runtime_self_hosted` Terraform
resources and the `azure-mgmt-datafactory` SDKs use it. Floci AZ serves data factories, their Git repository settings,
their managed virtual network and their integration runtimes, so a stack that deploys a factory can create, read,
update and destroy it.

> **Management plane only.** Nothing runs a pipeline or a data flow, and no node can register with a self-hosted
> integration runtime. Pipelines, datasets, linked services, triggers, data flows, credentials and managed private
> endpoints are not served yet: a request for one answers `404`.

> **No Docker.** Factories and runtimes are in-process ARM state.

---

## Features

- **Factories**: `Microsoft.DataFactory/factories` CreateOrUpdate, Update (`PATCH`), Get, Delete, and List by resource
  group and by subscription. A factory is `Succeeded` as soon as the `PUT` answers
- **Git repository**: `configureFactoryRepo` stores a GitHub or Azure DevOps configuration on the factory. The
  repository is not looked up, and nothing is read from or written to the repository
- **Managed virtual network**: the one network a factory can have, `default`. A `Managed` runtime that names it needs
  it to exist
- **Integration runtimes**: `Managed` (Azure) and `SelfHosted`, with CreateOrUpdate, Update, Get, Delete and List.
  `listAuthKeys` and `regenerateAuthKey` serve the two keys of a self-hosted runtime, in the form Azure gives them.
  `getStatus` answers `Online` for a `Managed` runtime and `NeedRegistration` for a `SelfHosted` one
- **Managed identity**: `SystemAssigned`, `UserAssigned` and both together. A system-assigned identity keeps its
  principal across writes; each user-assigned one answers the ids of the [Managed Identity](managed-identity.md) it
  names
- **Global names**: a factory name is unique across all subscriptions and resource groups. A second factory with a
  taken name is refused with `409 DataFactoryNameInUse`

---

## Endpoints

```
PUT/GET/PATCH/DELETE .../providers/Microsoft.DataFactory/factories/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.DataFactory/factories
GET    /subscriptions/{sub}/providers/Microsoft.DataFactory/factories
POST   /subscriptions/{sub}/providers/Microsoft.DataFactory/locations/{location}/configureFactoryRepo

GET    .../factories/{name}/managedVirtualNetworks
PUT/GET/DELETE .../factories/{name}/managedVirtualNetworks/default

GET    .../factories/{name}/integrationRuntimes
PUT/GET/PATCH/DELETE .../factories/{name}/integrationRuntimes/{runtime}
POST   .../integrationRuntimes/{runtime}/listAuthKeys
POST   .../integrationRuntimes/{runtime}/regenerateAuthKey
POST   .../integrationRuntimes/{runtime}/getStatus
```

---

## Quickstart

### Azure CLI

The `az datafactory` commands are in the `datafactory` extension. The generic commands work without it:

```bash
az group create -n my-rg -l eastus
az resource create -g my-rg -n my-adf --resource-type Microsoft.DataFactory/factories -l eastus --properties '{}'
az resource show -g my-rg -n my-adf --resource-type Microsoft.DataFactory/factories
az resource delete -g my-rg -n my-adf --resource-type Microsoft.DataFactory/factories
```

### Terraform / OpenTofu

```hcl
resource "azurerm_data_factory" "adf" {
  name                            = "my-adf"
  location                        = azurerm_resource_group.rg.location
  resource_group_name             = azurerm_resource_group.rg.name
  managed_virtual_network_enabled = true

  identity {
    type = "SystemAssigned"
  }
}

resource "azurerm_data_factory_integration_runtime_azure" "azure" {
  name                    = "azure"
  data_factory_id         = azurerm_data_factory.adf.id
  location                = azurerm_resource_group.rg.location
  virtual_network_enabled = true
}

resource "azurerm_data_factory_integration_runtime_self_hosted" "on_premises" {
  name            = "on-premises"
  data_factory_id = azurerm_data_factory.adf.id
}
```

---

## Behavior

The answers follow what Azure was recorded to answer (api-version `2018-06-01`), which differs from most resource
providers in a few places:

- A create answers `200`, not `201`, for a factory and for everything in it
- A `PUT` replaces the properties and the tags. An `identity` it leaves out stays, and `"type": "None"` removes it.
  The repository configuration is a property too, so a `PUT` without it removes it
- A `PATCH` replaces the tags as a whole and, of the properties, only the ones it sends
- `eTag` carries its quotes inside the value. A `PUT` that changes nothing keeps it. There is no `ETag` header, and
  `If-None-Match` is ignored
- `If-Match` with another ETag is refused on a `PUT` or `PATCH` of a factory (`412 EntityUpdateFailedOnPrecondition`)
  and on a `PUT` of a managed virtual network (`412 PreconditionFailed`). A runtime ignores the header
- `factoryStatistics` and `trustModeClaimForMi` are only on a `GET` of one factory, not on a write or a list
- `encryption`, `globalParameters`, `purviewConfiguration` and `repoConfiguration` must be objects. The answer is one
  problem document that names every property that is not, and nothing is written. `null` counts as not sent
- What those objects hold is checked too: a global parameter needs a `type` and a `value`
  (`400 InvalidGlobalParameterFormat`), and a repository configuration its required properties
  (`400 MissingRequiredProperty`). Whether a parameter's value fits its type is not checked
- A `PUT` without `encryption` on a factory that has it is refused with `400 RemovedCMKToExistingFactory`
- Compute types, core counts and runtime locations are stored without being checked
- The id and type of a runtime and of a managed virtual network have the child segment in lowercase
  (`factories/integrationruntimes`), and a `GET` of a runtime answers the name in the casing of the request
- The type of a runtime cannot change: `409 DataFactoryPropertyUpdateNotSupported`
- Deleting a factory deletes what it holds
- `AutoResolveIntegrationRuntime` is not stored: a `GET` answers `404` and the list leaves it out

## Differences from Azure

- `getStatus` answers the factory's location as `serviceRegion`. Azure answers a short code of its own, `eu2` for
  `eastus2`, and has no public list of them
- The runtime versions in `getStatus` are the ones Azure reported in December 2026
- A `Managed` runtime with SSIS properties is stored like any other, and cannot be started or stopped
- The messages of `400 InvalidRequestContent` and `400 InvalidEncryptionProperty` do not name Azure's internal .NET types
- An encryption key name that is not text is refused with `400 InvalidEncryptionProperty`. Azure answers `500`
- An unknown location is refused only under [`strict-locations`](arm.md), with the error every other service gives
- The host names of the US Government and China clouds are not known, so those clouds answer the public one
  (`datafactory.azure.net`)

---

## Configuration

```yaml
floci-az:
  services:
    data-factory:
      enabled: true
  storage:
    services:
      data-factory:
        mode: persistent   # optional; follows floci-az.storage.mode by default
```

| Env var | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_DATA_FACTORY_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_STORAGE_SERVICES_DATA_FACTORY_MODE` | global mode | Storage mode for factories, runtimes and their keys |
