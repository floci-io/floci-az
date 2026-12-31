# Microsoft Graph

A narrow slice of Microsoft Graph at `/v1.0/...`, added alongside
[Entra ID phase 2](entra.md) ([#120](https://github.com/floci-io/floci-az/issues/120)): service
principal discovery (used by the azurerm provider), creating and deleting groups, managing their
membership, and creating, looking up, updating and deleting users; not a general-purpose Graph emulator. Directory data (users, groups, membership) is shared with
[Microsoft Entra ID](entra.md): a token's `oid` claim and a Graph lookup resolve to the same
directory identity, and the [dev seed](entra.md#default-tenant--dev-credentials) (dev user + dev
group) is available here too.

## Endpoints

| Path | Purpose |
|---|---|
| `GET /v1.0/servicePrincipals?$filter=appId eq '{id}'` | Service principal discovery (azurerm provider bootstrap) |
| `GET /v1.0/groups?$filter=id in ('id1','id2')&$expand=members` | List groups, optionally filtered and expanded |
| `POST /v1.0/groups` | Create a group: `201` with Graph's default group properties |
| `GET /v1.0/groups/{id}` | Read a group by object id |
| `PATCH /v1.0/groups/{id}` | Update a group |
| `DELETE /v1.0/groups/{id}` | Delete a group |
| `GET /v1.0/users?$filter=mail eq '{address}'` | List users, optionally filtered |
| `POST /v1.0/users` | Create an ordinary user: `201` with Graph's default user properties |
| `GET /v1.0/users/{id}` | Read a user by object id or userPrincipalName |
| `PATCH /v1.0/users/{id}` | Update a user by object id or userPrincipalName |
| `DELETE /v1.0/users/{id}` | Delete a user, by object id or userPrincipalName |
| `GET /v1.0/me` | The signed-in user, optionally with `$select` |
| `GET /v1.0/me/memberOf` | The groups the signed-in user directly belongs to |
| `POST /v1.0/users/{id}/getMemberGroups` | Group object ids a user directly belongs to |
| `POST /v1.0/groups/{id}/members/$ref` | Add a member to a group |
| `DELETE /v1.0/groups/{id}/members/{id}/$ref` | Remove a member from a group |
| `GET /v1.0/applications` | App registrations, with `$filter=appId eq '{id}'`, `displayName eq '{name}'` or `startswith(displayName,'{prefix}')` |
| `GET /v1.0/applications(appId='{id}')` | One registration by application (client) id |
| `GET` / `PATCH` / `DELETE /v1.0/applications/{id}` | One registration by object id (`PATCH` replaces the properties it names and keeps the rest, a `null` clearing one); an appId there answers `404`, as on Graph |
| `POST /v1.0/applications` | Create a registration from the `application` object sent (`displayName` required; every writable property is stored and read back); a service principal is created with it. An `identifierUris` value that already names another registration answers `400`, on `PATCH` too |
| `POST /v1.0/applications/{id}/addPassword` | Add a client secret: answers the `passwordCredential` with its `secretText` once |
| `POST /v1.0/applications/{id}/removePassword` | Remove a client secret by `keyId` |
| `GET /v1.0/applications/{id}/owners` | The registration's owners, typed `#microsoft.graph.user` or `#microsoft.graph.servicePrincipal` |
| `POST /v1.0/applications/{id}/owners/$ref` | Add an owner from `{"@odata.id": ".../directoryObjects/{id}"}`; a user or service principal of the tenant |
| `DELETE /v1.0/applications/{id}/owners/{id}/$ref` | Remove an owner |
| `GET /v1.0/servicePrincipals/{id}/appRoleAssignedTo` | App role assignments granted on the resource service principal `{id}` |
| `POST /v1.0/servicePrincipals/{id}/appRoleAssignedTo` | Grant one of the resource application's `appRoles` to a user, group or service principal: `{"principalId", "resourceId", "appRoleId"}`. `resourceId` must be `{id}` and `appRoleId` a role the application defines (or the all-zero default-access id) |
| `DELETE /v1.0/servicePrincipals/{id}/appRoleAssignedTo/{assignmentId}` | Revoke an assignment |

`{id}` in `users/{id}` accepts either the user's object id or its userPrincipalName, as real Graph
does. Only **direct** membership is modeled: there is no nested-group transitivity.

### List groups and expand members

`GET /v1.0/groups` lists groups in the default tenant's directory. `$filter` supports `eq`
and `in` with string values on `id` or `displayName`, joined with `and` and `or`; escape an apostrophe inside a value
as two apostrophes. Add `$expand=members` to include each group's direct users, groups and
service principals. An empty group has `members: []`; members are omitted without expansion.
Only public identity fields are returned, never application credentials or internal storage fields.

```bash
curl -sG http://localhost:4577/v1.0/groups \
  --data-urlencode "\$filter=id in ('44444444-4444-4444-4444-444444444444')" \
  --data-urlencode '$expand=members'
```

The response has `@odata.context` and a `value` collection. This is a bounded subset:
parentheses in a filter, other filter operators, nested expansion, ordering and pagination are not
implemented. Unsupported filter expressions or expansions return `400 Request_BadRequest`.
The list holds the seeded groups and the groups created with `POST /v1.0/groups`.

### Create, read, update and delete groups

`POST /v1.0/groups` creates a group from the [group resource](https://learn.microsoft.com/en-us/graph/api/group-post-groups)
sent. `displayName`, `mailEnabled`, `mailNickname` and `securityEnabled` are required:

```bash
curl -s -X POST http://localhost:4577/v1.0/groups -H "Content-Type: application/json" -d '{
  "displayName": "Operations",
  "mailEnabled": false,
  "mailNickname": "operations",
  "securityEnabled": true,
  "members@odata.bind": ["https://graph.microsoft.com/v1.0/users/<user-object-id>"]
}'
```

The answer is `201 Created` with Graph's default group properties, `@odata.context`
`.../$metadata#groups/$entity`, a new object `id`, `createdDateTime` and `renewedDateTime` to the second,
and the `securityIdentifier` Entra derives from the object id (`S-1-12-1-...`). The writable properties
sent are stored (`description`, `groupTypes`, `visibility`, `isAssignableToRole` and the rest Graph
accepts on create); read-only ones such as `id`, `mail` or `securityIdentifier` are ignored.

- A missing required property answers `400 Request_BadRequest`,
  `A value is required for property '{name}' of resource 'Group'.`
- A `displayName` over 256 characters, a `mailNickname` over 64 characters or outside Graph's alias
  characters (printable ASCII without `` @ () \ [] " ; : <> , `` and space), or a flag that is
  not a boolean answers `400`, `Invalid value specified for property '{name}' of resource 'Group'.`
- `mailEnabled: true` without `"Unified"` in `groupTypes` answers `400`, as Graph does not create
  mail-enabled security or distribution groups.
- `members@odata.bind` links users, groups and service principals of the tenant, and `owners@odata.bind`
  users and service principals; each reference is a Graph URL ending in the object id
  (`.../users/{id}`, `.../directoryObjects/{id}`). At most 20 references are accepted between them, as
  in Graph; a reference to an object that is not there answers `404 Request_ResourceNotFound` and
  nothing is created.
- No owner is added implicitly. Graph adds the caller as an owner only for some delegated callers,
  which a local token does not tell apart; bind the owners you want.
- `mail` stays `null`: Microsoft 365 groups get no mailbox address here.

`GET /v1.0/groups/{id}` returns the group's stored properties and Graph's default group properties,
or `404 Request_ResourceNotFound` if the group is not in the default tenant. A seeded group whose id
cannot be parsed as a UUID has a `null` security identifier. Short-form UUID ids are not supported.
The `$select` query option is not implemented and is currently ignored.

`PATCH /v1.0/groups/{id}` updates `description`, `displayName`, `mailNickname`,
`preferredDataLocation`, `securityEnabled` and `visibility`. Unspecified properties and existing
memberships are preserved; nullable properties can be cleared with `null`. A successful update returns
`204 No Content`; a missing group returns `404 Request_ResourceNotFound`, and invalid or unsupported
properties return `400 Request_BadRequest`. Other update properties, membership bindings and extensions
are not implemented. A non-null `description` must be a string on creation or update. On update,
`visibility` must be `Private`, `Public` or `null`, `preferredDataLocation` must be a string or `null`,
and `mailNickname` must not contain periods (which are accepted on creation). Other optional property types
and visibility restrictions are not enforced. Graph's permissions and replication delays are not modeled.

`DELETE /v1.0/groups/{id}` answers `204 No Content`, and `404 Request_ResourceNotFound` for a group
that is not there. The group is removed at once, together with its own member and owner links and its
membership in other groups. Graph keeps a deleted group in `deletedItems` for 30 days; this emulator
serves no `deletedItems`, so a deleted group cannot be restored.

### List, create, read, update and delete users

`GET /v1.0/users` lists the default tenant's users with Graph's default properties: `businessPhones`,
`displayName`, `givenName`, `jobTitle`, `mail`, `mobilePhone`, `officeLocation`, `preferredLanguage`,
`surname`, `userPrincipalName` and `id`, a property the user has no value for being `null`.
`$filter` supports `eq` and `in` with string values on `id`, `displayName`, `mail`, `userPrincipalName` or
`userType`, ignoring case. Comparisons can be joined with `and` and `or`, where `and` binds tighter; parentheses
and other filters answer `400 Request_BadRequest`.

```bash
curl -sG http://localhost:4577/v1.0/users --data-urlencode "\$filter=mail eq 'dev-user@floci-az.local'"
curl -sG http://localhost:4577/v1.0/users \
  --data-urlencode "\$filter=mail eq 'ana@partner.test' or userPrincipalName eq 'ana@partner.test'" \
  --data-urlencode '$select=id,mail,userType'
```

`$select` works on the list and on a single user. It takes the default properties and three that Graph answers
only when they are selected: `accountEnabled`, `mailNickname` and `userType`. `*` stands for the default ones, and any other
property is left out of the answer. `$top`, `$orderby` and `$count` are ignored, and every match comes back in one page.

`userType` is `Member` unless the user was created, updated or seeded as `Guest`. Any other value answers `400`,
except that a `null` on create counts as not sent.
Setting it is how to have a guest to work with: invitations (`POST /v1.0/invitations`) are not served
([#837](https://github.com/floci-io/floci-az/issues/837)). It does not change how the user signs in.

`GET /v1.0/users/{id}` returns the same default user properties for an object id or userPrincipalName,
or `404 Request_ResourceNotFound` if the user is not in the default tenant.

`POST /v1.0/users` creates an ordinary user. It requires `accountEnabled`, `displayName`, `mailNickname`,
`userPrincipalName` and `passwordProfile`. The optional properties listed for PATCH below are also accepted;
known read-only fields and OData annotations such as `@odata.type`, which the Graph SDKs send, are ignored. A successful request returns `201 Created` with Graph's default user
properties; invalid or unsupported properties and duplicate principal names return `400 Request_BadRequest`.
Social, local-account and federated identities are not modeled.

`PATCH /v1.0/users/{id}` updates `accountEnabled`, `businessPhones`, `displayName`, `givenName`,
`jobTitle`, `mail`, `mailNickname`, `mobilePhone`, `officeLocation`, `passwordProfile`, `preferredLanguage`,
`surname`, `userPrincipalName` and `userType`. Supplied values replace existing values, except that `passwordProfile`
fields are merged and omitted fields are preserved. Omitted top-level properties, memberships and
ownerships are preserved. The response is `204 No Content`
on success, `400 Request_BadRequest` for an invalid request or unsupported property, and
`404 Request_ResourceNotFound` for an unknown user. Principal names must be unique within the tenant,
ignoring case. UPN format and domain validation, password policies, permissions, `proxyAddresses` updates,
extensions and other user properties are not implemented.

`DELETE /v1.0/users/{id}` takes the object id or the userPrincipalName and answers `204 No Content`,
or `404 Request_ResourceNotFound` for a user that is not there. The user is removed at once, with its
group memberships and its ownership of groups and applications. As with groups, Graph's 30 days in
`deletedItems` are not modeled. Users can also come from the [directory seed](entra.md).

### The signed-in user

`GET /v1.0/me` answers the user a delegated access token was issued to, with the same default
properties as the user list, and `GET /v1.0/me/memberOf` that user's direct groups as
`#microsoft.graph.group` directory objects. This is what a browser app calls after signing in with
MSAL:

```bash
curl -s "http://localhost:4577/v1.0/me?\$select=displayName,officeLocation" -H "Authorization: Bearer $TOKEN"
curl -s http://localhost:4577/v1.0/me/memberOf -H "Authorization: Bearer $TOKEN"
```

Unlike the other Graph endpoints here, these check the token, because it is what names the user. It has to be
one this emulator issued, for Graph's audience or for the client's own id (the audience of a local v2
token). A missing, expired or foreign token answers `401 InvalidAuthenticationToken`, and an app-only
token `400`, as on Graph. Scopes are not enforced.

`$select` takes the default user properties, `accountEnabled`, `mailNickname` and `userType`; any other
property answers `400 Request_BadRequest`.
`$filter`, `$expand` and `$search` on `memberOf` answer `400`, and there is no pagination.

### `getMemberGroups`

```bash
curl -s -X POST http://localhost:4577/v1.0/users/dev-user@floci-az.local/getMemberGroups \
  -H "Content-Type: application/json" \
  -d '{"securityEnabledOnly": false}'
```

```json
{
  "@odata.context": "https://graph.microsoft.com/v1.0/$metadata#Collection(Edm.String)",
  "value": ["44444444-4444-4444-4444-444444444444"]
}
```

`securityEnabledOnly: true` filters the result to groups with `securityEnabled: true` (the seeded
dev group is security-enabled). A user id/UPN that does not resolve to a directory user returns
`404 Request_ResourceNotFound`.

### `members/$ref`

The request body's `@odata.id` points at *real* Graph
(`https://graph.microsoft.com/v1.0/directoryObjects/{id}`): the emulator parses the trailing id
rather than validating the host, since that URL shape is what SDKs/tools send regardless of which
Graph endpoint they're pointed at:

```bash
curl -s -X POST http://localhost:4577/v1.0/groups/44444444-4444-4444-4444-444444444444/members/\$ref \
  -H "Content-Type: application/json" \
  -d '{"@odata.id": "https://graph.microsoft.com/v1.0/directoryObjects/<member-object-id>"}'

curl -s -X DELETE \
  http://localhost:4577/v1.0/groups/44444444-4444-4444-4444-444444444444/members/<member-object-id>/\$ref
```

Both return `204 No Content` on success; a group id that doesn't exist returns
`404 Request_ResourceNotFound`.

## Configuration

```yaml
floci-az:
  services:
    graph:
      enabled: true   # Microsoft Graph slice at /v1.0/...
```

| Setting | Env var | Default |
|---|---|---|
| `enabled` | `FLOCI_AZ_SERVICES_GRAPH_ENABLED` | `true` |

### Applications and client secrets

```bash
# Register an app and mint a secret for it
APP=$(curl -s -X POST http://localhost:4577/v1.0/applications -H "Content-Type: application/json" \
  -d '{"displayName": "my-connector"}')
OBJECT_ID=$(echo "$APP" | jq -r .id)
curl -s -X POST "http://localhost:4577/v1.0/applications/$OBJECT_ID/addPassword" -H "Content-Type: application/json" \
  -d '{"passwordCredential": {"displayName": "ci", "endDateTime": "2030-01-01T00:00:00Z"}}' | jq .
# Read it back: passwordCredentials carry keyId, hint, startDateTime and endDateTime, never the secret
curl -s "http://localhost:4577/v1.0/applications(appId='$(echo "$APP" | jq -r .appId)')" | jq .passwordCredentials
```

The seeded dev app (`11111111-1111-1111-1111-111111111111`) is listed with its seeded secret, whose
`startDateTime` and `endDateTime` are null because the seed has no dates. The token endpoint issues
tokens for any registered app id; with `validate-client-credentials: true` it checks the secret and its
dates, refusing one past its `endDateTime` with `AADSTS7000222` and one before its `startDateTime` with
`AADSTS7000215` (see [Entra](entra.md)). Service-principal discovery answers the stored principal's
object id, the same value the app's tokens carry as `oid`. A supplied `passwordCredential` field must be
valid (an object, string dates in order, a string `displayName`); defaults stand in for omitted fields
only, and a `PATCH` `displayName` must be a non-empty string. A path segment after an action
(`.../removePassword/extra`) answers `400` without touching credentials. On create, the principal the
caller's token names (`oid`, when it is a user or service principal of the tenant) becomes the first owner,
as Graph makes the signed-in principal one, and each `directoryObjects/{id}` reference the body binds with
`owners@odata.bind` becomes an owner after it: a user or service principal of the tenant, each once, with
`404` and nothing registered when a reference names neither. The binding is not a property, so it is not
stored and not read back. A client that then sets its own owners, as the Terraform `azuread_application`
resource does when it binds the caller and its configured owners and drops the caller it did not configure,
removes it the same way.

## Out of scope

Full Graph CRUD beyond the slice above (service principals beyond discovery and app role assignments, other user and
group updates and listing group owners, `deletedItems`, the `beta` endpoint
the azuread Terraform provider uses, directory roles, conditional access, application `keyCredentials`, API permissions and
`requiredResourceAccess`, federated identity credentials) remains open
([#23](https://github.com/floci-io/floci-az/issues/23)).
