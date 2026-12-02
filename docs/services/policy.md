# Azure Policy

Compatible with the `Microsoft.Authorization` policy management plane used by the Azure CLI
(`az policy ...`), the `azurerm` Terraform provider (`azurerm_policy_definition`,
`azurerm_policy_set_definition`, `azurerm_*_policy_assignment`, `azurerm_*_policy_exemption`) and the
Azure SDKs (`azure-resourcemanager-resources`, `armpolicy`, `azure-mgmt-resource`). Covers **policy
definitions**, **policy set definitions** (initiatives), **policy assignments** and **policy
exemptions** at every scope the real service accepts, and **evaluates the assigned rules** on every
resource write: `deny` refuses the request with `RequestDisallowedByPolicy`, `append` amends it and
`audit` is recorded. A `denyAction` refuses the DELETE of a resource the same way. Every evaluation
leaves a **compliance state** served through `Microsoft.PolicyInsights` (`policyStates` queries,
summaries and on-demand evaluation).

> **HTTP-only, no Docker.** Definitions, set definitions, assignments and exemptions are kept in the
> `policy` store, which follows the global `storage.mode`, so they survive a restart in a persistent mode.
> They are keyed by their lowercased id: a path that differs only in letter case addresses the same
> resource, which keeps the id and name casing of the PUT that created it.

> **Request-time effects, on-demand scans.** `deny`, `append` and `audit` fire when a resource is
> written, `denyAction` when it is deleted, and `triggerEvaluation` re-evaluates what already exists;
> there is no periodic scan and no remediation. A rule the engine cannot evaluate denies the request
> rather than standing aside, so a broken rule fails loudly.

---

## Features

- **Policy definitions** at subscription and management-group scope: CreateOrUpdate, Get, Delete, List
  (`$filter=policyType eq 'Custom'` and `atExactScope()` are honoured). `policyType` is always
  `Custom`, `mode` defaults to `Indexed`, `version` defaults to `1.0.0`, and `metadata` gains the
  `createdBy` / `createdOn` / `updatedBy` / `updatedOn` stamps Azure adds
- **Policy set definitions** at subscription and management-group scope: CreateOrUpdate, Get, Delete,
  List. Each reference gets a server-generated `policyDefinitionReferenceId` when none is supplied and
  a `definitionVersion` of `1.*.*`
- **Policy assignments** at management-group, subscription, resource-group and resource scope:
  Create, Get, Update (PATCH of `identity`, `location`, `resourceSelectors`, `overrides`), Delete
  (returns the deleted assignment), List for subscription / resource group / resource / management
  group with `atScope()`, `atExactScope()`, `atScopeAndBelow()` and `policyDefinitionId eq '...'`.
  `scope`, `enforcementMode`, `definitionVersion` and `instanceId` are populated server-side;
  a `SystemAssigned` identity receives a stable `principalId`, and `UserAssigned` identities resolve
  their `principalId` / `clientId` from [Managed Identity](managed-identity.md) when the identity exists
- **Policy exemptions** at the same scopes: CreateOrUpdate, Get, Update (PATCH of
  `resourceSelectors`, `assignmentScopeValidation`), Delete (returns the deleted exemption), List with
  `atScope()`, `atExactScope()`, `excludeExpired()` and `policyAssignmentId eq '...'`. Exemptions are
  deleted together with their assignment
- **Referential integrity**: assignments and set definitions must reference definitions that exist
  (`PolicyDefinitionNotFound` / `PolicySetDefinitionNotFound`), exemptions must reference an existing
  assignment (`PolicyAssignmentNotFound`), and a definition or set definition that is still referenced
  cannot be deleted (`InvalidDeletePolicyDefinitionRequest` / `InvalidDeletePolicySetDefinitionRequest`)
- **Azure error shapes**: `PolicyDefinitionNotFound`, `PolicySetDefinitionNotFound`,
  `PolicyAssignmentNotFound`, `PolicyExemptionNotFound`, `InvalidPolicyRule`,
  `InvalidCreatePolicySetDefinitionRequest`, `InvalidPolicyDefinitionReference`, `MissingSubscription`
  for tenant-level writes, and ARM's `InvalidRequestContent` for malformed JSON
- **Rule evaluation on writes** (see [Rule evaluation](#rule-evaluation)): every PUT and PATCH of a
  resource is checked against the assignments covering its scope, with `deny`, `append` and `audit`
  effects, overrides, exemptions, `notScopes`, `enforcementMode`, parameters, `Indexed` / `All` modes,
  array aliases, `count` expressions and the ARM template functions
- **`denyAction` on deletes**: a DELETE of a resource or of a resource group is checked against the
  `denyAction` assignments covering its scope whose `actionNames` include `delete`, with the same
  exemptions, `notScopes` and `enforcementMode`. A match answers `403 RequestDisallowedByPolicy` with
  the message Azure writes (`Deletion of resource '...' was disallowed by policy.`) and the
  `actionDetails` of the violation. As in Azure, the delete of a resource that does not exist is
  refused too, since the rule is judged on the resource the request names

---

## Endpoints

`{scope}` is empty (tenant root), `providers/Microsoft.Management/managementGroups/{mg}`,
`subscriptions/{sub}`, `subscriptions/{sub}/resourceGroups/{rg}` or a full resource id.

```
# Definitions and set definitions: subscription or management-group scope
PUT    /{scope}/providers/Microsoft.Authorization/policyDefinitions/{name}
GET    /{scope}/providers/Microsoft.Authorization/policyDefinitions/{name}
DELETE /{scope}/providers/Microsoft.Authorization/policyDefinitions/{name}
GET    /{scope}/providers/Microsoft.Authorization/policyDefinitions[?$filter=...]
PUT    /{scope}/providers/Microsoft.Authorization/policySetDefinitions/{name}
GET    /{scope}/providers/Microsoft.Authorization/policySetDefinitions/{name}
DELETE /{scope}/providers/Microsoft.Authorization/policySetDefinitions/{name}
GET    /{scope}/providers/Microsoft.Authorization/policySetDefinitions[?$filter=...]

# Built-in listings at the tenant root (always empty, see deviations)
GET    /providers/Microsoft.Authorization/policyDefinitions
GET    /providers/Microsoft.Authorization/policySetDefinitions

# Assignments and exemptions: management group, subscription, resource group or resource scope
PUT    /{scope}/providers/Microsoft.Authorization/policyAssignments/{name}
PATCH  /{scope}/providers/Microsoft.Authorization/policyAssignments/{name}
GET    /{scope}/providers/Microsoft.Authorization/policyAssignments/{name}
DELETE /{scope}/providers/Microsoft.Authorization/policyAssignments/{name}
GET    /{scope}/providers/Microsoft.Authorization/policyAssignments[?$filter=...]
PUT    /{scope}/providers/Microsoft.Authorization/policyExemptions/{name}
PATCH  /{scope}/providers/Microsoft.Authorization/policyExemptions/{name}
GET    /{scope}/providers/Microsoft.Authorization/policyExemptions/{name}
DELETE /{scope}/providers/Microsoft.Authorization/policyExemptions/{name}
GET    /{scope}/providers/Microsoft.Authorization/policyExemptions[?$filter=...]
```

```
# Compliance states (Microsoft.PolicyInsights): {scope} is a subscription, resource group, resource,
# policy assignment, policy definition or policy set definition
POST   /{scope}/providers/Microsoft.PolicyInsights/policyStates/latest/queryResults[?$filter=...&$top=...&$select=...&$orderby=...&$skiptoken=...]
POST   /{scope}/providers/Microsoft.PolicyInsights/policyStates/latest/summarize[?$filter=...]
POST   /{scope}/providers/Microsoft.PolicyInsights/policyStates/latest/triggerEvaluation   # subscription or resource group
GET    /{scope}/providers/Microsoft.PolicyInsights/asyncOperationResults/{id}
GET    /providers/Microsoft.PolicyInsights/operations
```

Any `api-version` is accepted. Shapes follow the policy spec `2025-03-01`, the exemptions spec
`2022-07-01-preview` and the Policy Insights spec `2024-10-01`.

---

## Quickstart

### 1. Create a definition and assign it to a resource group

```bash
BASE=http://localhost:4577
SUB=00000000-0000-0000-0000-000000000001

curl -s -X PUT "$BASE/subscriptions/$SUB/providers/Microsoft.Authorization/policyDefinitions/allowed-locations?api-version=2025-03-01" \
  -H "Content-Type: application/json" \
  -d '{"properties":{"displayName":"Allowed locations","mode":"All",
       "policyRule":{"if":{"field":"location","notIn":["eastus"]},"then":{"effect":"deny"}}}}'

curl -s -X PUT "$BASE/subscriptions/$SUB/resourceGroups/my-rg/providers/Microsoft.Authorization/policyAssignments/enforce-locations?api-version=2025-03-01" \
  -H "Content-Type: application/json" \
  -d "{\"location\":\"eastus\",\"identity\":{\"type\":\"SystemAssigned\"},
       \"properties\":{\"policyDefinitionId\":\"/subscriptions/$SUB/providers/Microsoft.Authorization/policyDefinitions/allowed-locations\"}}"
```

```json
{
  "identity": {"principalId": "4f0c…", "tenantId": "00000000-0000-0000-0000-000000000002", "type": "SystemAssigned"},
  "properties": {
    "policyDefinitionId": "/subscriptions/…/providers/Microsoft.Authorization/policyDefinitions/allowed-locations",
    "definitionVersion": "1.*.*",
    "scope": "/subscriptions/…/resourceGroups/my-rg",
    "metadata": {"createdBy": "…", "createdOn": "2026-09-04T10:00:00Z"},
    "enforcementMode": "Default",
    "instanceId": "…"
  },
  "id": "/subscriptions/…/resourceGroups/my-rg/providers/Microsoft.Authorization/policyAssignments/enforce-locations",
  "type": "Microsoft.Authorization/policyAssignments",
  "name": "enforce-locations",
  "location": "eastus"
}
```

### 2. Azure CLI

With the CLI pointed at the emulator (see the `compat-azcli` suite for the custom-cloud setup):

```bash
az policy definition create --name allowed-locations --mode All \
  --rules '{"if":{"field":"location","notIn":["eastus"]},"then":{"effect":"deny"}}'
az policy assignment create --name enforce-locations --policy allowed-locations -g my-rg
az policy exemption create --name legacy -g my-rg --exemption-category Waiver \
  --policy-assignment "$(az policy assignment show -n enforce-locations -g my-rg --query id -o tsv)"
az policy assignment list -g my-rg
```

### 3. Terraform

```hcl
resource "azurerm_policy_definition" "allowed_locations" {
  name         = "allowed-locations"
  policy_type  = "Custom"
  mode         = "All"
  display_name = "Allowed locations"
  policy_rule  = jsonencode({
    if   = { field = "location", notIn = ["eastus"] }
    then = { effect = "deny" }
  })
}

resource "azurerm_resource_group_policy_assignment" "enforce" {
  name                 = "enforce-locations"
  resource_group_id    = azurerm_resource_group.example.id
  policy_definition_id = azurerm_policy_definition.allowed_locations.id
}
```

---

## Rule evaluation

Every PUT and PATCH of a provider resource or a resource group passes through the ARM request gate,
where the assigned policies are evaluated before the handler runs, the way Azure evaluates them before
a request reaches its resource provider. A PATCH is judged on the resource it produces: the stored
resource (read through its own GET, and only once an assignment's scope reaches the resource) with
the patch applied the way Resource Manager applies one, `properties` merged and `tags` replaced as a
whole. A tag update on a compliant resource therefore
passes, and a PATCH that drops a required tag or sets a forbidden property is refused. As in Azure, a
PATCH that changes only `tags` is evaluated only against the definitions whose condition inspects a
tags field (`tags`, `tags.name`, `tags['name']`, a parameterised field resolving to one, or
`field('tags...')` in an expression), so a tag update never trips a rule about other properties. When
an `append` fires on a PATCH, its amendments are added to the caller's patch, so the handler still
receives a PATCH.

1. The assignments whose scope covers the resource are collected: the resource itself, its parents,
   its resource group, its subscription and any management group. `notScopes` and `resourceSelectors`
   narrow them, and an unexpired exemption for the assignment (matching the reference id when it names
   one) removes it. An exemption's `userPrincipalId` and `groupPrincipalId` selectors exempt a caller
   rather than a resource: they are matched against the `oid` and the `groups` claim of the request's
   bearer token. On an assignment these two kinds select nothing.
2. Each assigned definition, or each member of an assigned set definition, has its parameters resolved
   (assignment values, then set-definition values, then declared defaults) and its effect resolved:
   an `overrides` entry of kind `policyEffect` wins over the definition's `then.effect`, which may
   itself be a parameter expression.
3. The `if` condition is evaluated against the request content, with `type`, `name` and `id` filled
   from the URL. `field` conditions cover the fixed fields (`name`, `fullName`, `type`, `kind`,
   `location`, `id`, `identity.type`, `tags`, `tags['x']`) and property aliases; `value` conditions
   and `count` expressions take the ARM template functions (`parameters`, `field`, `current`,
   `requestContext`, `policy`, `resourceGroup`, `subscription`, `if`, `equals`, `contains`,
   `empty`, `length`, `split`, `concat`, `toLower`, `int`, `union`, `tryGet`, `ipRangeContains` and
   the rest of the documented set). All documented operators are supported, with Azure's case rules.
4. Effects run in Azure's order. `append` writes its `details` into the body the handler then reads,
   and denies on a conflicting existing value. `deny` answers `403 RequestDisallowedByPolicy` with
   the message Azure writes (the assignment's `nonComplianceMessages` as the reason, else the policy
   identifiers) and an `additionalInfo[].info` of type `PolicyViolation` carrying the evaluated
   expressions. `audit` is recorded once the handler has answered with a 2xx. Under
   `enforcementMode: DoNotEnforce` the rules are evaluated but nothing is applied or recorded.

`requestContext().identity` is read from the bearer token of the request (`idtyp`, `appid`, `oid`),
so rules that gate on the caller type behave as they do in Azure when the request carries a token
from the emulator's Entra endpoint. When the token carries no `idtyp`, it is derived the way the rest
of the emulator reads a caller. A token that names no principal (no user name, `oid`, `appid` or
`azp`) gets none, whatever else it carries, `scp` included. One that names a principal is a `user`
when it has a user name (`upn`, `unique_name`, `preferred_username`) or delegated scopes (`scp`),
and an `app` otherwise.

### Inspecting what fired

Every effect that fires is written to the subscription's [Activity Log](monitor.md#activity-log), where
Azure reports it: one `Policy` category entry per effect and request, with the operation
`Microsoft.Authorization/policies/{deny|denyAction|audit|append}/action`. A deny or denyAction is
`Failed` at `Error` level, an audit `Succeeded` at `Warning` (written only once the handler answered
`2xx`), an append `Succeeded` at `Informational`. Each entry carries the request's caller, claims,
correlation id and `authorization` action, the resource's id, type, group and region
(`properties.resourceLocation`), and `properties.policies`: a JSON array with one item per matching
assignment (`policyDefinitionId`, `policyDefinitionName`, `policyDefinitionEffect`, `policyAssignmentId`,
`policyAssignmentName`, `policyAssignmentScope`, `policyAssignmentParameters`, plus
`policySetDefinitionId`, `policySetDefinitionName` and `policyDefinitionReferenceId` for an initiative).
Read them the way you would against Azure:

```bash
az monitor activity-log list --resource-id /subscriptions/.../storageAccounts/sa1 \
  --query "[?category.value=='Policy']"

curl -s "http://localhost:4577/subscriptions/<sub>/providers/Microsoft.Insights/eventtypes/management/values?api-version=2015-04-01&\$filter=eventTimestamp%20ge%20'2026-01-01T00:00:00Z'%20and%20category%20eq%20'Policy'" | jq .
```

`POST /_floci/state/reset` clears them with the rest of the Activity Log. An assignment with
`enforcementMode: DoNotEnforce`, or `floci-az.services.policy.enforcement=false`, writes none.

!!! warning "Deprecated: `/_admin/policy/evaluations`"
    floci-az's own `GET /_admin/policy/evaluations` (and its `DELETE`) still lists the same effects, but it is
    deprecated, logs a warning on first use, and will be removed with the rest of the `/_admin` prefix. Query
    the Activity Log instead, which works the same against Azure.

### Compliance states

Each evaluation of a resource against an assignment leaves one policy state per definition the
assignment carries, `Compliant`, `NonCompliant` or `Exempt`, keyed by resource, assignment, definition
and reference id, so a later write of the same resource replaces the earlier verdict. Resource groups
and resources are recorded alike. Deleting a resource forgets its states; deleting an assignment forgets
the states it produced.

`policyStates/latest/queryResults` answers `PolicyStatesQueryResults` with the record fields Azure
serves (`resourceId`, `policyAssignmentId`, `policyDefinitionId`, `complianceState`, `isCompliant`,
`resourceType`, `resourceLocation`, `resourceGroup`, `subscriptionId`, `policyDefinitionAction`,
`policyDefinitionCategory`, `policySetDefinitionId`, `policyDefinitionReferenceId`,
`policyAssignmentScope`, `policyAssignmentParameters`, `effectiveParameters` and the rest). Newest
records come first; `$orderby=timestamp asc` reverses that. `$filter` accepts `eq` clauses joined with
`and` over `complianceState`, `isCompliant`, `policyAssignmentId`, `policyAssignmentName`,
`policyDefinitionId`, `policyDefinitionName`, `policySetDefinitionId`, `policyDefinitionReferenceId`,
`policyDefinitionAction`, `resourceType`, `resourceLocation`, `resourceGroup`, `resourceId` and
`subscriptionId`; `$select` trims the records; `$top` pages with an `@odata.nextLink` carrying
`$skiptoken`. An unsupported clause answers `400 InvalidQueryFilter`, a malformed or negative
`$skiptoken` answers `400 InvalidQueryOption`. The scope narrows the result the way Azure's does: a
management group covers the subscriptions placed under it or one of its descendants, a subscription,
resource group or resource covers itself and everything below, an assignment, definition or set
definition covers the states it produced. The query and summary paths work under any resource,
whatever provider serves it: the last `providers/` segment picks Policy Insights.

A tags-only `PATCH` is evaluated against the definitions that inspect tags, so the verdicts of the
other definitions stay as they were; any other write replaces every record of the resource. An
enforced `append` that applied leaves the resource compliant with that definition, since the resource
now carries what the append asked for. A scan is an evaluation cycle, not a write: it applies no
append and records a resource the append condition matches as non-compliant, as Azure's does.

`policyStates/latest/summarize` answers the `SummarizeResults` shape: counts of non-compliant
resources and policies, `resourceDetails` and `policyDetails` by compliance state (`noncompliant`,
`compliant`, `exempt`, lowercase as the specification writes them), and one entry per assignment with
its definitions and their effects. A resource counts once, under its overall state:
non-compliant when any policy finds it so, otherwise compliant, otherwise exempt.

`policyStates/latest/triggerEvaluation` at subscription or resource-group scope re-evaluates every
resource group and resource there against the current assignments, synchronously, and answers the way
Azure does. Each resource is read in full from its own handler first (the generic index entry carries
no `properties`), with the newest api-version its type declares; a resource that cannot be read keeps
its stored verdicts. It answers `202 Accepted` with a `Location` header naming an `asyncOperationResults` operation that
reads as `Succeeded`, and a `Retry-After`. Use it after assigning a policy to resources that already
exist, which Azure does on a schedule and the emulator does only on request.

```bash
SUB=http://localhost:4577/subscriptions/00000000-0000-0000-0000-000000000000
curl -s -X POST "$SUB/providers/Microsoft.PolicyInsights/policyStates/latest/triggerEvaluation?api-version=2024-10-01" -i | grep -i location
curl -s -X POST "$SUB/providers/Microsoft.PolicyInsights/policyStates/latest/queryResults?api-version=2024-10-01&\$filter=complianceState%20eq%20'NonCompliant'" | jq '.value[].resourceId'
curl -s -X POST "$SUB/providers/Microsoft.PolicyInsights/policyStates/latest/summarize?api-version=2024-10-01" | jq '.value[0].results'
```

### Alias resolution

Azure resolves an alias through a per-api-version path table. The emulator has no table, so it resolves
an alias by convention: the alias must start with the resource's type, and the remainder is a property
path read from the request content, looking under `properties` when a segment is not a top-level key.
That is how the published aliases map for the resources the emulator serves, nested children included:
`Microsoft.Network/networkSecurityGroups/securityRules[*].access` reads each rule's
`properties.access`. An alias whose type is not the resource's type resolves to nothing, as in Azure.

---

## Configuration

```yaml
floci-az:
  services:
    policy:
      enabled: true
      enforcement: true
      insights: true
```

| Property | Env var | Default | Description |
|---|---|---|---|
| `enabled` | `FLOCI_AZ_SERVICES_POLICY_ENABLED` | `true` | Enables the `Microsoft.Authorization` policy resources. When disabled, their paths fall through to the generic ARM handler and answer `404` |
| `enforcement` | `FLOCI_AZ_SERVICES_POLICY_ENFORCEMENT` | `true` | Evaluates the assigned rules on every resource write. When off, policies are stored but no request is denied, amended or audited |
| `insights` | `FLOCI_AZ_SERVICES_POLICY_INSIGHTS` | `true` | Serves `Microsoft.PolicyInsights`: the compliance states the evaluation records, their queries and summaries, and `triggerEvaluation` scans. Needs `enforcement` to record anything |

---

## Intentional deviations

- **Request-time evaluation only.** `deny`, `append` and `audit` fire on writes and `denyAction` on
  deletes; `modify`, `auditIfNotExists`, `deployIfNotExists`, `manual`, `mutate` and the resource-provider
  modes (`Microsoft.Kubernetes.Data` and the like) evaluate to nothing. A PATCH of a resource that
  cannot be read back (none stored, or a handler that answers something other than 200) is evaluated
  on the body it carries, and the merge is generic: a provider that replaces a nested collection on
  PATCH (a Redis cache's `redisConfiguration`, say) stores less than the policy saw when the patch
  supplies only part of it.
- **`denyAction` does not cascade from a resource to its resource group.** Deleting a resource group
  that holds a protected resource is not refused: `cascadeBehaviors` is stored and not applied. Azure
  accepts that delete with `202` and fails the operation afterwards with `ResourceGroupDeletionBlocked`.
  A rule that matches the resource group itself does refuse its delete. A resource a `denyAction`
  assignment covers is recorded with the verdict of the rule, not as `Protected`.
- **Compliance is recorded at write time and on `triggerEvaluation`**, never on a schedule, and
  `queryResults` reflects it at once rather than after Azure's propagation delay. Only
  `policyStates/latest` is served (`default` answers the same records); there are no policy events,
  remediations, attestations or component states, and `triggerEvaluation` runs synchronously before
  answering `202`.
- **Management-group assignments apply to every subscription.** The emulator has no management-group
  hierarchy, so an assignment at `Microsoft.Management/managementGroups/{mg}` covers all subscriptions.
- **`Indexed` mode is approximated** as top-level provider resources: nested child types, extension
  resources and `Microsoft.Authorization` / `Microsoft.Resources` resources are skipped, resource
  groups are evaluated in `All` mode only.
- **Aliases resolve by convention**, not from Azure's alias table (see [Alias resolution](#alias-resolution)).
  A definition referenced through a built-in id evaluates nothing, since built-ins are not seeded.
- **Policy Activity Log entries are written for request-time effects only** (`isComplianceCheck` is
  `False`); compliance scans write none, and `properties.ancestors` is empty, since the emulator has no
  management-group hierarchy. The Activity Log keeps entries in memory, up to its capacity.
- **No built-in definitions.** Azure ships thousands of built-in definitions and initiatives; none are
  seeded. Tenant-rooted listings return an empty collection, tenant-rooted reads return
  `PolicyDefinitionNotFound` / `PolicySetDefinitionNotFound`, and built-in ids
  (`/providers/Microsoft.Authorization/policyDefinitions/{guid}` and
  `/providers/Microsoft.Authorization/policySetDefinitions/{guid}`) are accepted in assignments and set
  definitions without validation. Every other reference, including relative ids and ids under another
  provider namespace, must name an existing definition or set definition.
- **Management groups are scopes, not resources.** `Microsoft.Management/managementGroups/{mg}` is
  accepted as a scope for definitions, set definitions, assignments and exemptions, but management
  groups themselves are not modelled: any id is accepted, there is no hierarchy, and a
  management-group assignment does not appear in subscription-scoped listings.
- **Policy rules are validated structurally only.** A rule must be an object with an `if` condition
  and a `then` block that names an `effect`; aliases, functions, parameter references and effect
  details are not checked. Assignment parameters are not validated against the definition's
  parameter schema.
- **Exemption scope is not validated** against the assignment's scope (`assignmentScopeValidation` is
  stored and echoed only).
- **Identity based exemptions read the token, not the directory.** `groupPrincipalId` matches the
  groups the token's `groups` claim lists; memberships held only in the emulator's Entra directory are
  not looked up. A compliance scan has no caller, so `triggerEvaluation` does not apply such an
  exemption and records the resource by the rule alone.
- **Definition versions are not implemented.** `versions` sub-resources answer `404`; `version` and
  `definitionVersion` are stored and echoed as plain strings.
- **`systemData` and `metadata` audit fields** name the caller of the request the way Resource
  Manager does: a user by principal name (`upn`, `unique_name` or `preferred_username`), an
  application or managed identity by client id (`appid` / `azp`), with `createdByType` /
  `lastModifiedByType` of `User`, `Application` or `ManagedIdentity` (a token carrying `xms_mirid`).
  The object id is used only when a token lacks those claims, and `Key` is never reported since
  policy requests carry no shared key. The policy `metadata` fields carry the principal's object id in
  both `createdBy` and `updatedBy`, as Azure writes them. The token is read, not verified. A request without
  a readable token is stamped with a fixed emulator identity. `metadata.updatedBy` / `updatedOn` appear
  only after the first update instead of being present as `null` from creation.
- **Listings are unpaginated** (`nextLink` is never returned) and `$top` is ignored.
- **Resource names are not validated by default.** With `strict-names` (on from `parity: strict`) a name
  outside the rule in [Name syntax](arm.md#name-syntax) is refused with `400 InvalidResourceName`.
