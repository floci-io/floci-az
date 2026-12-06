# Azure AI services and Azure OpenAI

Compatible with the `Microsoft.CognitiveServices` ARM management plane as the `azurerm_cognitive_account` and
`azurerm_cognitive_deployment` Terraform resources, the `azure-mgmt-cognitiveservices` SDKs and the
`az cognitiveservices account` commands use it. Floci AZ serves Azure AI services accounts of any kind (Azure
OpenAI, AI Services, Form Recognizer and the rest), their keys, their model deployments and the soft-deleted
accounts a delete leaves, so a stack that deploys an application with an Azure OpenAI backend can create, read and
destroy the model resources, and hand their endpoint and key to whatever depends on them.

> **Management plane only.** There is no data plane: `properties.endpoint` names where Azure would serve the
> account's API, and nothing answers there. Calls to `/openai/v1/chat/completions` and the like are not served.

> **No Docker.** Accounts and deployments are in-process ARM state.

---

## Features

- **Accounts**: `Microsoft.CognitiveServices/accounts` Create, Update (`PATCH`), Get, Delete, and List by resource
  group and by subscription. An account is `Succeeded` as soon as the `PUT` answers; there is no provisioning delay
- **Endpoints**: `properties.endpoint` and `properties.endpoints` follow the account's kind and custom subdomain,
  as Azure answers them (see [Response shape](#response-shape))
- **Keys**: `listKeys` answers `key1` and `key2`, generated with the account; `regenerateKey` replaces the one it
  names (`Key1` or `Key2`)
- **Deployments**: `accounts/{name}/deployments` CreateOrUpdate, Get, Delete and List, with the model, SKU and
  the settings azurerm sends stored and read back
- **Soft delete**: a deleted account is kept as a `deletedAccounts` record, which can be read, listed, restored
  with `properties.restore: true` and purged, as azurerm does on destroy
- **Managed identity**: `SystemAssigned`, `UserAssigned` and `SystemAssigned, UserAssigned`. A system-assigned
  identity gets a principal, kept across writes, and the subscription's tenant; each user-assigned identity answers
  the principal and client ids of the [Managed Identity](managed-identity.md) it names. An `identity` that is not an object or names
  no known type is refused with `400 InvalidRequestContent`, and the account keeps the identity it had

---

## Endpoints

```
PUT/GET/PATCH/DELETE .../providers/Microsoft.CognitiveServices/accounts/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.CognitiveServices/accounts
GET    /subscriptions/{sub}/providers/Microsoft.CognitiveServices/accounts

POST   .../accounts/{name}/listKeys
POST   .../accounts/{name}/regenerateKey

GET    .../accounts/{name}/deployments
PUT/GET/DELETE .../accounts/{name}/deployments/{deployment}

GET    /subscriptions/{sub}/providers/Microsoft.CognitiveServices/deletedAccounts
GET/DELETE /subscriptions/{sub}/providers/Microsoft.CognitiveServices/locations/{location}/resourceGroups/{rg}/deletedAccounts/{name}
```

---

## Quickstart

### Azure CLI

```bash
az group create -n my-rg -l eastus
az cognitiveservices account create -n my-aoai -g my-rg -l eastus --kind OpenAI --sku S0 --custom-domain my-aoai --yes
az cognitiveservices account show -n my-aoai -g my-rg --query properties.endpoint -o tsv   # https://my-aoai.openai.azure.com/
az cognitiveservices account keys list -n my-aoai -g my-rg
az cognitiveservices account deployment create -n my-aoai -g my-rg --deployment-name chat \
  --model-name gpt-4o-mini --model-version 2024-07-18 --model-format OpenAI --sku-name Standard --sku-capacity 1
az cognitiveservices account delete -n my-aoai -g my-rg
az cognitiveservices account list-deleted
az cognitiveservices account purge -n my-aoai -g my-rg -l eastus
```

### Terraform / OpenTofu

```hcl
resource "azurerm_cognitive_account" "aoai" {
  name                  = "my-aoai"
  resource_group_name   = azurerm_resource_group.rg.name
  location              = azurerm_resource_group.rg.location
  kind                  = "OpenAI"
  sku_name              = "S0"
  custom_subdomain_name = "my-aoai"
}

resource "azurerm_cognitive_deployment" "chat" {
  name                 = "chat"
  cognitive_account_id = azurerm_cognitive_account.aoai.id

  model {
    format  = "OpenAI"
    name    = "gpt-4o-mini"
    version = "2024-07-18"
  }

  sku {
    name     = "Standard"
    capacity = 1
  }
}

output "endpoint" {
  value = azurerm_cognitive_account.aoai.endpoint
}

output "key" {
  value     = azurerm_cognitive_account.aoai.primary_access_key
  sensitive = true
}
```

`terraform destroy` purges the soft-deleted account, as azurerm does by default
(`features.cognitive_account.purge_soft_delete_on_destroy`).

---

## Response shape

The shapes follow the 2026-03-01 resource-manager spec azurerm 4.x pins and the responses Azure gave the az CLI's
`cognitiveservices` test recordings:

- A create answers `201` and an update `200`, with `provisioningState: Succeeded`. Azure answers a create with an
  `Azure-AsyncOperation` header to poll; floci-az completes the write first and sends none, which ends the
  clients' polling at once
- `properties.endpoint` is:
  - `https://{customSubDomainName}.openai.azure.com/` for an `OpenAI` account with a custom subdomain
  - `https://{customSubDomainName}.cognitiveservices.azure.com/` for any other kind with one
  - `https://{location}.api.cognitive.microsoft.com/` without one

  In the US Government cloud the subdomain hosts end in `openai.azure.us` and `cognitiveservices.azure.us`. No
  local source gives the regional host there or any of the three in Azure China, so the public cloud's stand in
- `properties.endpoints` lists the account's APIs at its endpoint: for an `OpenAI` account the names Azure lists
  (`OpenAI Language Model Instance API`, `OpenAI Whisper API` and the rest), for any other kind its own kind
- `location` is echoed as the request spelled it (`SOUTHCENTRALUS` stays upper case)
- `properties` carries `internalId`, `dateCreated`, `isMigrated: false`, `publicNetworkAccess` (`Enabled` unless
  sent), `allowProjectManagement` (`false` unless sent), an empty `privateEndpointConnections` and `capabilities`,
  and the settings the request sent (`customSubDomainName`, `disableLocalAuth`, `networkAcls`, `encryption`,
  `userOwnedStorage`, `apiProperties`, `restrictOutboundNetworkAccess`, `allowedFqdnList`,
  `dynamicThrottlingEnabled` and the like). They are stored, not enforced
- A re-`PUT` keeps the account's keys, `internalId` and `dateCreated`
- Keys are 32 hex characters. They come only from `listKeys` and `regenerateKey`, never from a `GET`
- A deployment answers `properties.model` as sent, `versionUpgradeOption` (`OnceNewDefaultVersionAvailable`
  unless sent), `currentCapacity` equal to `sku.capacity`, and `provisioningState: Succeeded`; `raiPolicyName`
  only when sent. A deployment on an account that does not exist answers `404 ParentResourceNotFound`
- The generic resource listings show accounts, not their deployments, as Azure lists child resources
- A write whose body is not valid JSON answers `400 InvalidRequestContent` and changes nothing

### Soft delete

Deleting an account removes its deployments and leaves a record at
`/subscriptions/{sub}/providers/Microsoft.CognitiveServices/locations/{location}/resourceGroups/{rg}/deletedAccounts/{name}`,
with `type: Microsoft.CognitiveServices/deletedAccounts`, the account's kind, SKU, location and properties, and
`deletionDate` and `scheduledPurgeDate` (48 hours later). The record is never purged on its own:

- `GET` reads it and `GET .../providers/Microsoft.CognitiveServices/deletedAccounts` lists the subscription's
- `DELETE` purges it (`200`)
- A `PUT` of the account with `properties.restore: true` brings it back as it was, keys included, with what the
  request sets over it, and removes the record. Without a deleted account it is an ordinary create
- A plain `PUT` over a soft-deleted name is not refused, as no local source gives Azure's answer: the record is
  dropped and the create goes ahead, as [Key Vault](key-vault.md) does

A resource group delete that cascades (see [ARM](arm.md)) deletes each account through its own delete, so the
accounts are soft-deleted, as in Azure.

### Not served

- The data plane at `properties.endpoint`
- `customSubDomainName` is not reserved: two accounts may name the same subdomain
- Commitment plans, RAI policies and blocklists, capability hosts, projects, connections, private endpoint
  connections, network security perimeters, model and SKU listings, usages and `checkSkuAvailability` /
  `checkDomainAvailability`

---

## Configuration

```yaml
floci-az:
  services:
    cognitive-services:
      enabled: true
  storage:
    services:
      cognitive-services:
        mode: persistent   # optional; follows floci-az.storage.mode by default
```

| Env var | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_COGNITIVE_SERVICES_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_STORAGE_SERVICES_COGNITIVE_SERVICES_MODE` | global mode | Storage mode for accounts, keys, deployments and deleted accounts |
