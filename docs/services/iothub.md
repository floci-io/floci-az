# Azure IoT Hub

Compatible with the `Microsoft.Devices` ARM management plane as the `azurerm_iothub` Terraform resource, the
`azure-mgmt-iothub` SDKs and the `az iot hub` and `az iot hub policy` commands use it, and with the device
identity registry of the IoT Hub service API as `az iot hub device-identity` (the `azure-iot` extension) uses
it. Floci AZ serves IoT hubs with their shared access policies and keys, and each hub's devices on its
`hostName`. Devices send telemetry over HTTPS, and over MQTT when it is turned on. Message routing evaluates
each message against the hub's routes and writes what is routed to Cosmos DB endpoints into floci-az's own Cosmos
DB; the other endpoints do not deliver yet: see [Message routing](#message-routing).

> **Device telemetry over HTTPS and MQTT.** Devices can send telemetry over HTTPS with their SAS tokens (see
> [HTTPS telemetry](#https-telemetry)), and with `mqtt.enabled` over MQTT on `{hub}.azure-devices.net:8883`
> (see [MQTT telemetry](#mqtt-telemetry)). AMQP is not served, and neither are the HTTPS device endpoints for
> cloud-to-device messages and file uploads.

> **No Docker by default.** Hubs are in-process ARM state. MQTT telemetry, off by default, runs one Artemis
> container per hub.

---

## Features

- **Hubs**: `Microsoft.Devices/IotHubs` CreateOrUpdate, Update (`PATCH`, tags only), Get, Delete, and List
  by resource group and by subscription. A hub is `Active` and `Succeeded` as soon as the `PUT` answers;
  there is no provisioning delay
- **Shared access policies**: a new hub has Azure's five default policies (`iothubowner`, `service`,
  `device`, `registryRead`, `registryReadWrite`) with generated keys. `listkeys` lists them all and
  `IotHubKeys/{keyName}/listkeys` answers one. Policies are added, changed and removed through
  `properties.authorizationPolicies` on a `PUT`, as `az iot hub policy` and
  `azurerm_iothub_shared_access_policy` do
- **ETags**: every write changes the hub's `etag`. A `PUT`, `PATCH` or `DELETE` whose `If-Match` names an
  older one is refused with `412 PreconditionFailed`; `*` and no `If-Match` at all both pass. A `PUT`
  with an ETag for a hub that no longer exists is refused the same way, so a delayed update cannot
  bring a deleted hub back. An `authorizationPolicies` that
  is not a list of policy objects is refused with `400 InvalidRequestContent`; `null` keeps the policies
- **Name availability**: `checkNameAvailability` reports a taken name as `AlreadyExists` and a malformed
  one as `Invalid`. Hub names are global, so a second hub with a taken name is refused with
  `409 Conflict` in any subscription
- **Consumer groups**: the consumer groups of the built-in `events` endpoint, as `az iot hub consumer-group`
  and `azurerm_iothub_consumer_group` manage them: create, show, list and delete. Every hub has `$Default`
  from its creation. The groups are names only for now: the `events` endpoint itself is not served, so
  nothing reads through them
- **Read-only views**: a hub's valid SKUs (`skus`), its quota metrics (`quotaMetrics`) and its registry
  statistics (`IotHubStats`), as `az iot hub list-skus`, `show-quota-metrics` and `show-stats` read them,
  and the provider's operations (`/providers/Microsoft.Devices/operations`)
- **Managed identity**: `SystemAssigned`, `UserAssigned` and `SystemAssigned, UserAssigned`, answered as
  [Azure AI Search](search.md) answers them. A hub without one answers `"identity": {"type": "None"}`
- **Device identity registry**: on `https://{hub}.azure-devices.net` (`.us` in the US Government cloud), devices are created, read, updated
  (status, keys, thumbprints) and deleted as `az iot hub device-identity create`, `show`, `update`,
  `renew-key`, `list` and `delete` do, with symmetric keys generated when none are sent. Every request is
  checked against the hub's shared access policies. See [Device registry](#device-registry)
- **Device telemetry over MQTT** (opt in, needs Docker): devices connect to `{hub}.azure-devices.net:8883`
  with SAS tokens signed with their own keys, as the Azure IoT device SDKs do, and publish
  telemetry with its property bag. Sessions end when the token expires or the device is disabled, deleted or
  renews its key. See [MQTT telemetry](#mqtt-telemetry)
- **Device telemetry over HTTPS**: `POST /devices/{deviceId}/messages/events` on the hub's host, one
  message or a batch, signed with the device's own key, as the device SDKs' HTTP transports send it. No Docker
  needed. See [HTTPS telemetry](#https-telemetry)
- **Message routing**: custom endpoints, routes and the fallback route are stored and checked as the spec
  describes them, and each message is matched against the routes' conditions in the IoT Hub routing query
  syntax. Messages routed to a Cosmos DB endpoint are written as documents into floci-az's own Cosmos DB for
  NoSQL; the built-in `events` endpoint and the other endpoint types do not deliver yet. See
  [Message routing](#message-routing)

---

## Endpoints

```
PUT/GET/PATCH/DELETE .../providers/Microsoft.Devices/IotHubs/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Devices/IotHubs
GET    /subscriptions/{sub}/providers/Microsoft.Devices/IotHubs
POST   /subscriptions/{sub}/providers/Microsoft.Devices/checkNameAvailability

POST   .../IotHubs/{name}/listkeys
POST   .../IotHubs/{name}/IotHubKeys/{keyName}/listkeys

GET    .../IotHubs/{name}/eventHubEndpoints/events/ConsumerGroups
PUT/GET/DELETE .../IotHubs/{name}/eventHubEndpoints/events/ConsumerGroups/{group}

GET    .../IotHubs/{name}/skus
GET    .../IotHubs/{name}/quotaMetrics
GET    .../IotHubs/{name}/IotHubStats
GET    /providers/Microsoft.Devices/operations
```

The service API, on `https://{hub}.azure-devices.net`:

```
GET    /devices
PUT/GET/DELETE /devices/{deviceId}
POST   /devices/query
POST   /devices/keys/regenerate
```

Device telemetry over HTTPS, on the same host (see [HTTPS telemetry](#https-telemetry)):

```
POST   /devices/{deviceId}/messages/events
```

Device telemetry, with `mqtt.enabled` (see [MQTT telemetry](#mqtt-telemetry)):

```
MQTT 3.1.1 over TLS  {hub}.azure-devices.net:8883
  CONNECT  client ID {deviceId}, user name {hub host}/{deviceId}/?api-version=..., password a SAS token
  PUBLISH  devices/{deviceId}/messages/events/{property bag}
```

Every api-version Azure lists for `Microsoft.Devices/IotHubs` is accepted and served the same way, and so is
every api-version of the service API.

---

## Quickstart

### Azure CLI

```bash
az group create -n my-rg -l eastus
az iot hub create -n my-hub -g my-rg --sku S1 --partition-count 2
az iot hub show -n my-hub -g my-rg --query properties.hostName -o tsv   # my-hub.azure-devices.net
az iot hub policy list --hub-name my-hub -g my-rg
az iot hub policy create --hub-name my-hub -g my-rg -n backend --permissions RegistryRead ServiceConnect
az iot hub policy renew-key --hub-name my-hub -g my-rg -n backend --renew-key Primary
az iot hub update -n my-hub -g my-rg --retention-day 3
az iot hub consumer-group create --hub-name my-hub -g my-rg -n analytics
az iot hub consumer-group list --hub-name my-hub -g my-rg
az iot hub show-quota-metrics -n my-hub -g my-rg
az extension add --name azure-iot
az iot hub device-identity create -n my-hub -g my-rg -d device-1
az iot hub device-identity connection-string show -n my-hub -g my-rg -d device-1
az iot hub device-identity update -n my-hub -g my-rg -d device-1 --set status=disabled
az iot hub device-identity list -n my-hub -g my-rg
az iot hub device-identity delete -n my-hub -g my-rg -d device-1
az iot hub delete -n my-hub -g my-rg
```

The `device-identity` commands call `https://my-hub.azure-devices.net`, so that name must reach floci-az,
over TLS with its certificate trusted: point it at floci-az in `/etc/hosts` (or the embedded DNS), as the
az CLI compatibility tests do. floci-az's generated certificate covers `*.azure-devices.net` and
`*.azure-devices.us`.

### Terraform / OpenTofu

```hcl
resource "azurerm_iothub" "hub" {
  name                = "my-hub"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location

  sku {
    name     = "S1"
    capacity = 1
  }
}

resource "azurerm_iothub_consumer_group" "analytics" {
  name                   = "analytics"
  iothub_name            = azurerm_iothub.hub.name
  eventhub_endpoint_name = "events"
  resource_group_name    = azurerm_resource_group.rg.name
}

output "owner_key" {
  value     = one([for p in azurerm_iothub.hub.shared_access_policy : p.primary_key if p.key_name == "iothubowner"])
  sensitive = true
}
```

---

## Response shape

The shapes follow the resource-manager spec (2023-06-30) and the responses Azure gave the az CLI's `iot`
test recordings:

- `location` is the canonical name (`westus2`), and `properties.locations` lists it as the `primary` by its
  display name. No secondary location is listed
- `properties.hostName` is `{name}.azure-devices.net`, from the cloud's own IoT Hub suffix under
  `floci-az.cloud`. It is derived when the hub is read, not stored
- `properties.eventHubEndpoints.events` carries the `partitionIds`, `path` and `endpoint` Azure generates
  (`sb://iothub-ns-{name}-{digits}-{hex}.servicebus.windows.net/`). The names are fixed when the hub is
  created and kept across updates and restarts. The endpoint is not served
- `subscriptionid` and `resourcegroup` are answered as Azure answers them, in lower case
- A `PUT` answers `201` for an update as well as a create, as Azure does. Azure answers it with
  `provisioningState: Accepted` and an `Azure-AsyncOperation` header; floci-az completes the write first,
  so it answers `Succeeded` with no header, which ends the clients' polling at once. `DELETE` answers `200`
  for a hub that existed and `204` for one that did not
- A `GET` never carries `authorizationPolicies`: Azure sets security properties to null there, and the
  keys are read through `listkeys`
- Connection strings the hub holds for other resources (the file-upload storage endpoint and the routing
  endpoints) are answered with their secret masked, as Azure answers them: `AccountKey=****`,
  `SharedAccessKey=****` and `SharedAccessSignature=****`. A Cosmos DB routing endpoint's `primaryKey` and
  `secondaryKey` are answered as `****`. A `PUT` that sends a masked secret back keeps the stored one,
  which is what `az iot hub update` relies on when it writes back the hub it read. A routing endpoint is
  matched by its `name`, so a masked secret sent under a new name, or with nothing stored, is refused with
  `400 InvalidRequestContent` rather than stored as `****`
- A consumer group answers as Azure answered the az CLI: `properties.created` in RFC 1123
  (`Mon, 22 Sep 2025 10:49:41 GMT`), `etag: null`, and the name URL-encoded in its `id`
  (`.../ConsumerGroups/%24Default`). A `PUT` takes the body the spec requires,
  `{"properties": {"name": "<name>"}}`, with the path's name in any casing, and refuses any other body with
  `400 InvalidRequestContent`. Only a `PUT` echoes the body's name, under `properties.properties.name`.
  The spec's examples show a string `etag`; the recorded answers have `null`. A `PUT` answers `200`, and a `PUT` of a group that exists answers it
  unchanged, with its creation time. Writing a group does not change the hub's `etag`, and a hub `PUT`
  keeps the hub's groups
- The `etag` is in the body only, with no `ETag` header, as in Azure's recorded answers. It changes on
  every write, and a hub created again under a deleted hub's id never answers the deleted hub's `etag`

### What a PUT keeps and replaces

A `PUT` replaces the hub. Each property it leaves out falls back to Azure's default: the `events`
endpoint (1 day, 4 partitions, 2 on `F1`), the `$fallback` route, an empty `$default` storage endpoint,
the cloud-to-device and file-notification settings, `features: None`, and no IP filter rules. A section
that is sent replaces its default whole, even when it is sent empty: `azurerm_iothub` sends
`"storageEndpoints": {}` for a hub without file upload, and reads a `$default` storage endpoint back as a
`file_upload` block. Read-only properties sent in the body (`hostName`, `state`, the endpoint's `path`)
are ignored.

The shared access policies are the exception, as `az iot hub update` relies on:

| The `PUT` sends | The policies afterwards |
|---|---|
| no `authorizationPolicies` | unchanged, keys included |
| a policy with its keys | that policy, with those keys |
| a policy without a key | that policy, with a new key in place of each one left out |
| a list without some existing policy | the list as sent: the missing policy is gone |

`az iot hub policy renew-key` relies on the third row: it sends the policy without the key to renew.

### Errors

Errors the hub itself reports use the IoT Hub `ErrorDetails` shape with Azure's codes:

| Request | Answer |
|---|---|
| `F1` with a partition count other than 2, or a Basic or Standard SKU outside 2 to 32 (Learn's maximum; azurerm's own check allows 128). | `400 {"code": 400016, "httpStatusCode": 400, "message": "Invalid PartitionCount 4 - value must be between 2 and 2."}` |
| `minTlsVersion` other than `1.0` or `1.2` | `400 {"code": 400089, ...}` |

The following are refused with ARM's `{"error": {...}}` envelope:

- a missing or unknown SKU, or more units than the SKU allows (1 on `F1`, 10 on `S3` and `B3`, 200 on the
  others)
- a SKU change Azure does not allow: a hub changes SKU within its tier, or from Basic to Standard, as
  its `skus` list says
- a `retentionTimeInDays` outside 1 to 7 days (1 day on `F1`)
- a partition count other than the one the hub was created with (a `PUT` that leaves it out keeps it)
- an `identity` type outside the spec's `ResourceIdentityType` values
- rights outside the spec's `AccessRights` values, or a repeated policy name
- a change of location
- routing the spec's rules refuse: see [Message routing](#message-routing)

Under `parity-overrides.strict-names`, a hub name outside the spec's pattern (3 to 50 letters, digits and
hyphens, not all digits, no leading or trailing hyphen) is refused with `400 InvalidResourceName`.

---

## Device registry

The registry answers on the hub's `hostName`, routed by the `Host` header: `{hub}.azure-devices.net`, or
`{hub}.azure-devices.us` for a hub in the US Government cloud. A hub answers only on its own cloud's host
name, and a request to another hub host finds no hub. The host serves the registry only: an ARM path sent to
it answers `404`, since ARM requests go to the management endpoint. Its shapes follow the IoT Hub service
API's `Device` and the field list on Learn's identity registry page:

- **Device IDs** are 1 to 128 ASCII letters and digits plus `- . % _ * ? ! ( ) , : = @ $ '`, as Learn
  gives them, and are case-sensitive: `Sensor` and `sensor` are two devices. Any other ID is refused
  with `400 ArgumentInvalid`
- **A `PUT` without `If-Match`** creates the device, and answers `409 DeviceAlreadyExists` for one that
  exists. **With `If-Match`** it replaces the device: `*` or its current `etag` pass, any other ETag is
  refused with `412 PreconditionFailed`, and a missing device answers `404 DeviceNotFound`. A `DELETE`
  checks `If-Match` the same way and answers `204`
- **Keys**: a `sas` identity (the default) gets a new 32-byte key in place of each key it leaves out. A key
  that is sent must be base64 of 16 to 64 bytes. A `selfSigned` identity needs a `primaryThumbprint`.
  `renew-key --key-type primary`, `secondary` and `both` call `POST /devices/keys/regenerate`, which
  renews those keys of the listed devices and answers `{"policyKey", "errors", "rotatedKeys"}`: a device
  that is missing or does not use symmetric keys is listed in `errors` and the rest are renewed.
  `--key-type swap` sends the identity back with its keys swapped, one device at a time, as the CLI does
  it: the bulk endpoint refuses a `policyKey` of `swap` with `400 ArgumentInvalid`, and the CLI never sends one
  there ("bulk key swap is not supported")
- **Generated values**: `generationId` is fixed when the device is created, and the `etag` changes on
  every write. An IoT Edge device gets its own `deviceScope`, `ms-azure-iot-edge://{id}-{generationId}`.
  `parentScopes` follows Learn's identity registry table: an edge device always has it, `[]` without a
  parent, and any other device has it only when it has a parent.
  `connectionState` is `Disconnected` and the activity times are `0001-01-01T00:00:00Z`: they are not
  tracked, even for a device connected over MQTT
- **Queries**: `POST /devices/query` answers the two queries `device-identity list` sends,
  `select * from devices` and `select * from devices where capabilities.iotEdge = true` (any case and
  spacing), with each device's twin. Pages follow `x-ms-max-item-count` (100 by default, at most 1000)
  and `x-ms-continuation`. Any other query is refused with `400 SqlQueryInvalid`. The twins' desired and
  reported properties are empty, as twins are not served yet
- **Shared access signatures**: every request must carry
  `Authorization: SharedAccessSignature sr={host}&sig={signature}&se={expiry}&skn={policy}`, signed with
  the primary or secondary key of one of the hub's policies, for the hub's host name (or something under
  it), and not expired. Reading needs `RegistryRead` or `RegistryWrite`, and writing `RegistryWrite`, so
  `iothubowner` and `registryReadWrite` do both, `registryRead` only reads, and `service` and `device`
  do neither. A device's own token (no `skn`) is refused too. A refusal answers
  `401 IotHubUnauthorizedAccess`. The check runs whatever the parity overrides say
- **Errors** are answered as the IoT Hub service SDKs parse them:
  `{"Message": "ErrorCode:DeviceNotFound;...", "ExceptionMessage": "Tracking ID:..."}`, with the code in
  the `iothub-errorcode` header. An unknown hub answers `404 IotHubNotFound`
- **A hub's devices go with it**: deleting the hub, or its resource group, deletes its registry, so a hub
  created again under the name starts empty. Devices are kept per hub, not per name, so this holds even
  when a restart interrupts the cleanup, and a request that a deleted hub authorized changes nothing in
  its successor's registry. `IotHubStats` and the `TotalDeviceCount` of `quotaMetrics` count the registry

---

## Configuration

```yaml
floci-az:
  services:
    iothub:
      enabled: true
      mqtt:
        enabled: false                    # device telemetry over MQTT, see below
        port: 8883                        # the TLS port devices connect to
        artemis-image: "apache/artemis:2.57.0"
        max-pending-bytes: 10485760
  storage:
    services:
      iothub:
        mode: persistent   # optional; follows floci-az.storage.mode by default
```

| Env var | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_IOTHUB_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_SERVICES_IOTHUB_MQTT_ENABLED` | `false` | Serve device telemetry over MQTT, with a broker per hub (needs Docker and TLS) |
| `FLOCI_AZ_SERVICES_IOTHUB_MQTT_PORT` | `8883` | The TLS port devices connect to |
| `FLOCI_AZ_SERVICES_IOTHUB_MQTT_ARTEMIS_IMAGE` | `apache/artemis:2.57.0` | The broker image |
| `FLOCI_AZ_SERVICES_IOTHUB_MQTT_ARTEMIS_HEAP` | unset | Broker JVM heap, initial and maximum, such as `384m`; unset keeps the image's `-Xms512M -Xmx2G`. A set value also passes the other default JVM arguments of Artemis 2.57.0, replacing those of the image |
| `FLOCI_AZ_SERVICES_IOTHUB_MQTT_MAX_PENDING_BYTES` | `10485760` | Telemetry a hub's broker holds before floci-az takes it |
| `FLOCI_AZ_STORAGE_SERVICES_IOTHUB_MODE` | global mode | Storage mode for hubs, their keys and their devices |

### MQTT telemetry

With `mqtt.enabled`, devices send device-to-cloud telemetry over MQTT 3.1.1, as the Azure IoT device SDKs and
plain MQTT clients do. floci-az listens on port `8883` (`mqtt.port`) with TLS. Each hub runs an Artemis broker
in its own container, started in the background when the hub is created (or at boot, for a hub persistence
kept) and removed when it is deleted. A broker that fails to start makes `/health` report it down; the hub
itself keeps working. So does the container of a deleted hub's broker that Docker did not confirm removed: its
removal is tried again in the background (after 30 seconds, then at doubling intervals up to 10 minutes),
whenever a broker starts or stops, and at shutdown, and `/health` reports it until it is gone.

**Setting it up**

1. Turn on TLS: `FLOCI_AZ_TLS_ENABLED=true`. Devices check the server certificate, which comes from the
   emulator CA and names `*.azure-devices.net` (and `*.azure-devices.us` for the US Government cloud).
2. Publish the port: add `8883:8883` to the floci-az service's `ports:` in Docker Compose. The brokers' own
   ports are not for devices: they refuse any client but floci-az, and are bound to `127.0.0.1` when the
   Docker daemon is local.
3. Resolve the hub's host name, `{hub}.azure-devices.net`, to the machine running floci-az: an `/etc/hosts`
   entry, or for a device on your LAN, a DNS record there. A device that connects by another name,
   such as `localhost` or an IP address, gets its hub from the MQTT user name instead, but most device SDKs
   connect by the hub's host name.
4. Have the device trust the CA from `GET /_floci/tls-cert` (see [TLS certificate](../configuration/endpoints.md#tls-certificate)).
   Put that PEM wherever the device or its SDK keeps Azure's root certificates.
5. Sync the device's clock: a SAS token is checked against its `se` expiry, so a device whose clock is
   unset (1970) signs tokens that look expired.

**What the front door checks.** floci-az reads the CONNECT packet and answers a refusal itself:

| Check | Refusal (CONNACK) |
|---|---|
| Protocol level 4 (MQTT 3.1.1) | `1` unacceptable protocol version |
| The client identifier is the device ID | `2` identifier rejected |
| A user name and a password are sent | `4` bad user name or password |
| The user name is `{hub host}/{deviceId}/?api-version=...`, for the hub the device connected to (SNI) | `5` not authorized |
| The password is a SAS token for `{hub host}/devices/{deviceId}`, signed with the device's primary or secondary key, unexpired, without `skn` | `5` not authorized |
| The device exists, is enabled and uses SAS authentication | `5` not authorized |
| The hub's broker is running | `3` server unavailable |

A hub's broker starts in the background after the hub's `PUT` answers and takes a few seconds, so a device
that connects right after `az iot hub create` or `terraform apply` can get `3` first. Device SDKs retry it as a
transient error; a script that connects once should retry too.

A token signed with a shared access policy, such as `iothubowner`, cannot connect a device. Module identities
and X.509 devices are not served. Tokens are not logged, and the broker never sees them.

**When a session ends.** Besides the device disconnecting, floci-az ends its session when the token expires,
when the device is disabled, deleted or created again, when the key its token was signed with is renewed
(renewing the other key leaves it connected), when the device connects again, and when the hub is deleted.
The device then reconnects with a new token, as the SDKs do.

**What the broker does with telemetry**

- A device publishes to `devices/{deviceId}/messages/events/`, with an optional property bag after it
  (`$.ct=application%2Fjson&$.ce=utf-8&room=lab`). floci-az takes each message from the broker with the
  device, the payload and the decoded properties, and hands it to [message routing](#message-routing).
- A QoS 1 PUBACK means the message is in the broker's journal, which is what Azure's PUBACK means: it does
  not wait for routing. A full backlog (`max-pending-bytes`) closes the device's connection without a
  PUBACK, so the device publishes again. A message published with RETAIN gets the `mqtt-retain`
  application property.
- A publish to another device's topic, or to any topic but the device's telemetry topic, closes the
  connection without a PUBACK, and so does a message over 256 KB, Azure's
  [device-to-cloud limit](https://learn.microsoft.com/en-us/azure/iot-hub/iot-hub-devguide-quotas-throttling),
  counting the payload and the property bag. A QoS 2 publish closes the connection too, as
  [it does on Azure](https://learn.microsoft.com/en-us/azure/iot/iot-mqtt-connect-to-iot-hub).
- A subscription to anything but the device's own `devices/{deviceId}/messages/devicebound/#` is refused
  (SUBACK `0x80`); that one is granted and receives nothing, since cloud-to-device messages are not served. It
  is granted the QoS it asked for, where Azure grants at most QoS 1. A subscription that would read one of the
  broker's existing queues instead, such as a shared (`$share/...`) subscription or one whose topic names the
  broker's telemetry queue, closes the connection.
- The same device ID can connect to two hubs at once: each hub has its own broker.
- Telemetry a broker holds when floci-az stops is lost. A message routing fails to take (a Cosmos DB write that
  fails for a reason that may pass) is offered again a second later, while the hub's later messages go on; after
  30 tries it is dropped. Messages offered again may therefore arrive out of order. The first refusal is logged
  at WARN by `io.floci.az.services.iothub.mqtt.IotHubTelemetryConsumer`, the ones after it at DEBUG, and the
  next message routing takes at INFO.
- A broker that failed to start is started again by the hub's next PUT or the next device that connects;
  one whose container stopped is replaced when a device cannot reach it.

### HTTPS telemetry

A device sends telemetry with `POST https://{hub}.azure-devices.net/devices/{deviceId}/messages/events`, as the
Azure IoT device SDKs' HTTP transports do. It needs no Docker and no `mqtt.enabled`, and the host name must reach
floci-az as for the [device registry](#device-registry). The request is signed with a SAS token for
`{hub host}/devices/{deviceId}` made with the device's primary or secondary key, in the `Authorization` header.

The Java device SDK's HTTPS transport (`IotHubClientProtocol.HTTPS`, `iot-device-client` 2.5.1) is tested against it,
sending one message, a batch, and a token signed with the wrong key. The SDK always connects to
`{hub}.azure-devices.net:443`; without a DNS entry, give it an HTTP proxy through `ClientOptions.proxySettings` that
tunnels that host to floci-az, and floci-az's CA through `ClientOptions.sslContext`, as the compatibility test does.

- **One message**: the request body is the message body. Application properties are `iothub-app-{name}`
  headers. The system properties are the `iothub-messageid`, `iothub-correlationid`, `iothub-userid`,
  `iothub-contenttype`, `iothub-contentencoding` and `iothub-creation-time-utc` headers; the request's own
  `Content-Type` is not the message's.
- **A batch**: `Content-Type: application/vnd.microsoft.iothub.json` and a JSON array of
  `{"body": "...", "base64Encoded": true, "properties": {"iothub-app-level": "high", "iothub-messageid": "m-1"}}`.
  The body is base64 unless `base64Encoded` is `false`, in which case it is the text itself. A creation time
  sent as the application property `iothub-app-iothub-creation-time-utc` is read as the message's creation time.
- Application property names and values hold only ASCII letters and digits and ``! # $ % & ' * + - . ^ _ ` | ~``,
  as Learn's [message format](https://learn.microsoft.com/en-us/azure/iot-hub/iot-hub-devguide-messages-construct)
  allows over HTTPS.
- A batch's size counts 384 bytes for each message and 16 for each property on top of the bodies and properties,
  as the Azure IoT C SDK's HTTP transport budgets them, so a batch holds at most 682 messages. Azure's own
  formula is not public. A request body over 1 MB is refused whatever it holds: floci-az's limit, not Azure's.
- The answer is `204` once [message routing](#message-routing) has taken every message.

| Request | Answer |
|---|---|
| No token, a token for another device or hub, an expired token, a token signed with a shared access policy (`skn`: floci-az accepts device keys only, as it does over MQTT), or a device that is not registered, is disabled or does not use symmetric keys | `401 IotHubUnauthorizedAccess`, in the same words whatever the reason, so the answer does not tell which device IDs exist. The reason is logged at DEBUG by `io.floci.az.services.iothub.IotHubDeviceMessages` |
| A message, or a batch's messages together, over 256 KB, counting bodies and property names and values (and a batch's per-message and per-property overhead), or a request body over 1 MB | `413 MessageTooLarge` |
| A batch that is not one JSON array of messages (nothing may follow it), a body that is not base64, or an application property outside the HTTPS character set | `400 ArgumentInvalid` |
| Message routing fails for a reason that may pass (not one of the endpoint failures that drop a message, see [Cosmos DB endpoints](#cosmos-db-endpoints)) | `500 ServerError`; the device sends the request again, so the messages of a batch routed before the failure arrive twice, as new documents |
| A method other than `POST` | `405` |

The error codes come from the IoT Hub error shape floci-az already answers; Azure's codes for a message that is too
large and for an unreadable batch are not recorded in a public source, so these are floci-az's choice. Unlike
Azure, which accepts a message durably and routes it afterwards, floci-az routes it before answering.

### Message routing

`properties.routing` is stored as sent, after these checks from the `Microsoft.Devices` spec (2023-06-30). A
request that fails a check is refused with `400 InvalidRequestContent` and changes nothing:

- Endpoint and route names are 1 to 64 letters, digits, periods, underscores and hyphens. Endpoint names are
  unique across endpoint types, and `events`, `fileNotifications` and `$default` are reserved. Route names
  are unique. Names are compared ignoring case.
- A hub has at most 10 custom endpoints across all types and 100 routes, or 1 and 5 on `F1`.
- A route has a `name`, a `source` from `RoutingSource` (other than its `Invalid` placeholder), `isEnabled`, and
  exactly one endpoint in `endpointNames`. The fallback route's only source is `DeviceMessages`. A Cosmos DB
  endpoint needs `endpointUri`, `databaseName` and `containerName`, and a storage endpoint `containerName`.
- An endpoint's `authenticationType` is `keyBased`, the default, or `identityBased`. A key-based endpoint needs
  its `connectionString`, or for Cosmos DB a `primaryKey` or `secondaryKey`. An identity-based one needs its
  `endpointUri`, and for Service Bus and Event Hubs its `entityPath`. An `endpointUri` includes the protocol the
  spec gives: `sb://` for Service Bus and Event Hubs, `https://` for storage and Cosmos DB. A Cosmos DB endpoint
  may also name floci-az's own data-plane URL, `http://localhost:4577/{account}-cosmos/`, which is the
  `documentEndpoint` its Cosmos DB accounts answer (`azurerm_cosmosdb_account.endpoint`,
  `az cosmosdb show --query documentEndpoint`). Azure refuses that URL; floci-az accepts it so a configuration can
  pass the account's endpoint on. A field the spec types as a string, such as `endpointUri` or
  `connectionString`, is refused when it is another type. Whether
  the target exists, and whether the credentials or identity can reach it, is not checked.
- A Cosmos DB endpoint's `partitionKeyTemplate` includes at least one of `{iothub}`, `{deviceid}`, `{DD}`, `{MM}`
  and `{YYYY}`, each at most once, and is required with a `partitionKeyName`, as the spec says. Placeholders are
  matched as the spec writes them, case included.
- An enabled route names an endpoint the hub has: a custom one, or the built-in `events`.
- A condition is valid [routing query syntax](https://learn.microsoft.com/en-us/azure/iot-hub/iot-hub-devguide-routing-query-syntax),
  as Learn requires for a route to be saved. It nests at most 100 levels (parentheses, `NOT`, function
  arguments) and holds at most 500 values: Learn states no limit for route conditions, so these are floci-az's.

The spec's versions differ in what routing holds, but floci-az applies the same checks at every `api-version`:

- Both shapes of Cosmos DB endpoint are accepted: `cosmosDBSqlContainers` with `containerName` (2023-06-30-preview
  and later) and `cosmosDBSqlCollections` with `collectionName` (2022-04-30-preview and 2022-11-15-preview, which
  azurerm sends). Each is stored and read back in the list it was sent in, whatever version reads it; floci-az does
  not convert one into the other. Messages go to the container the endpoint's own field names, so a
  `cosmosDBSqlCollections` endpoint that also carries a `containerName` still writes to its `collectionName`.
- Route sources include `DigitalTwinChangeEvents` and `MqttBrokerMessages`, which only the preview versions define.
- A request that uses a field or source its own version does not define is accepted, where Azure may refuse it.

Each telemetry message goes to the endpoint of every enabled `DeviceMessages` route whose condition holds,
once per endpoint even when several routes name it. The fallback route, when it is enabled, takes a message no
route took. A hub's new routes apply from the next message. Conditions support:

- system properties by their routing keyword: `$contentType`, `$contentEncoding`, `$messageId`,
  `$correlationId`, `$userId`, `$creation-time-utc` (from the MQTT property bag's `$.ct`, `$.ce`, `$.mid`,
  `$.cid`, `$.uid` and `$.ctime`, or the HTTPS `iothub-*` headers), and the ones the hub stamps:
  `$connectionDeviceId`, `$connectionDeviceGenerationId` (the `generationId` of the device that sent it,
  even when the device has since been created again under its ID),
  `$connectionAuthMethod` (always `{"scope":"device","type":"sas","issuer":"iothub","acceptingIpFilterRule":null}`,
  as floci-az accepts devices' own SAS tokens only) and `$enqueuedTime`: when the hub's broker received an MQTT
  publish, or when the HTTPS request arrived. Another `$name` reads the system property of that name, and then
  the application property `$name`, as Learn describes
- application properties by name, matched ignoring case
- the body with `$body.path` and array indexes (`$body.readings[0].value`), when `$contentType` is
  `application/json` and `$contentEncoding` is `utf-8`, `utf-16` or `utf-32`. Otherwise, and for a body that
  is not one JSON document, `$body` is undefined. Member names in a `$body` path match exactly: Learn says
  names in IoT Hub messaging ignore case, but no source says that extends to the body's JSON
- `AND`, `OR`, `NOT`, the comparisons `= != <> < > <= >=`, `+ - * / %`, string, number, `true`, `false`,
  `null` and `undefined` literals, and the query language's type, string and math functions (`IS_DEFINED`,
  `AS_NUMBER`, `LOWER`, `STARTS_WITH`, `CONTAINS`, `SUBSTRING`, `ABS`, ...)

A comparison of different types, or one with an undefined side, is undefined, and a route matches only when
its condition is `true`. A number literal too large for a double is refused as a condition, and such a number in
a body is undefined. `CONCAT` takes two arguments or more, as Learn writes it. A string function's result may
be at most 256 KB, and the string functions of all the routes evaluated for one message may build at most 4M
characters together: past either limit the function is undefined. These limits are floci-az's, so one message cannot
make the router allocate without bound. Learn does not say whether string comparison ignores case: floci-az compares
strings exactly. `$twin` paths are undefined, since twins are not served, and so is `topic_matches`, which
reads MQTT 5 topics.

Cosmos DB endpoints deliver; see below. A message routed to the built-in `events` endpoint or to a Service Bus,
Event Hubs or storage endpoint is dropped, which is logged at DEBUG by
`io.floci.az.services.iothub.routing.IotHubRouter`. Enrichments are stored and not applied, and only
`DeviceMessages` routes run: the other sources' events are not raised.

#### Cosmos DB endpoints

A message routed to a `cosmosDBSqlContainers` or `cosmosDBSqlCollections` endpoint is written as one document into
floci-az's own [Cosmos DB for NoSQL](cosmos.md), in-process, so the data plane, the SDKs and the change feed
see it at once. The endpoint's `endpointUri` names the account. It is either Azure's
`https://{account}.documents.azure.com/`, with or without `:443`, or the Cosmos DB suffix of the hub's cloud
(`documents.azure.us`, ...), or floci-az's `http://{host}/{account}-cosmos/`. Nothing is sent over the network,
and neither the endpoint's keys nor its identity are checked, as floci-az's Cosmos DB checks neither. The account,
database and container must already exist: create them with `az cosmosdb`, `azurerm_cosmosdb_*` or the data plane.

```bash
az cosmosdb create -n my-cosmos -g my-rg
az cosmosdb sql database create -a my-cosmos -g my-rg -n telemetry
az cosmosdb sql container create -a my-cosmos -g my-rg -d telemetry -n readings -p /deviceId
az iot hub message-endpoint create cosmosdb-container -n my-hub -g my-rg --en store \
  --endpoint-account my-cosmos --erg my-rg --db telemetry --container readings \
  --pkn deviceId --pkt '{deviceid}'
az iot hub message-route create -n my-hub -g my-rg --rn hot --en store --source DeviceMessages \
  --condition '$body.temperature > 30'
```

With `--endpoint-account`, the azure-iot extension reads the account's connection string and stores its
`AccountEndpoint`, floci-az's `documentEndpoint`, as the endpoint's `endpointUri`. Given only `--endpoint-uri` and
`--pk`, the extension asks for `-c` or `--endpoint-account` instead.

Learn's [endpoints page](https://learn.microsoft.com/en-us/azure/iot-hub/iot-hub-devguide-endpoints) says the body
is written as JSON when the message's `contentType` is `application/json` and its `contentEncoding` is `UTF-8`,
and base64-encoded otherwise. No public source shows the document IoT Hub writes, so its shape is floci-az's. It
holds the three parts Learn's [message format](https://learn.microsoft.com/en-us/azure/iot-hub/iot-hub-devguide-messages-construct)
page names, and the endpoint above adds its partition key, `deviceId`:

```json
{
  "id": "6f1c0e52-8f0a-3c43-9a3e-1d5e4b7f2a10",
  "deviceId": "device-1",
  "body": {"temperature": 35},
  "systemProperties": {
    "connectionAuthMethod": "{\"scope\":\"device\",\"type\":\"sas\",\"issuer\":\"iothub\",\"acceptingIpFilterRule\":null}",
    "connectionDeviceGenerationId": "638700000000000001",
    "connectionDeviceId": "device-1",
    "contentEncoding": "utf-8",
    "contentType": "application/json",
    "enqueuedTime": "2026-12-11T08:00:00Z"
  },
  "applicationProperties": {"site": "lab"}
}
```

- `id` is a UUID floci-az derives from its own id for the message and the endpoint's name. It is the same each
  time the message is offered again, so a retried message replaces its document and is not written twice, and
  two endpoints that name one container each write their own document. It is not the device's `messageId`,
  which is under `systemProperties` with the other system properties, named by their
  [routing keywords](#message-routing).
- `body` is the body's JSON value when `contentType` is `application/json` (parameters ignored) and
  `contentEncoding` is `utf-8` (both ignoring case), and a base64 string otherwise, or when the body is not one
  JSON document or holds bytes that are not valid UTF-8.
- With a `partitionKeyName`, the document gets that property set to the `partitionKeyTemplate`, expanded with the
  hub's name (`{iothub}`), the device ID (`{deviceid}`) and the UTC day, month and year of the enqueued time
  (`{DD}`, `{MM}`, `{YYYY}`; two, two and four digits). The spec does not say which time the date reads. The
  container's partition key must be `/{partitionKeyName}`. Without a `partitionKeyName` the document has only
  `id`, `body`, `systemProperties` and `applicationProperties`, and a container partitioned on another path stores it under an undefined partition key, as an SDK write
  of that document would.

A message that can never be written is dropped for that endpoint, as Azure drops a message to a dead endpoint, and
logged at WARN by `io.floci.az.services.iothub.routing.CosmosRouteDestination` once per endpoint and cause (never
with the payload or keys), and again after the hub's routing changes. That covers Cosmos DB being disabled in
floci-az, an `endpointUri` that names no local account, a missing database or container, a `partitionKeyName` that
is not the container's partition key (or is `id`, `body`, `systemProperties`, `applicationProperties` or starts
with `_`), and a document Cosmos DB refuses, such as one over its 2 MB item limit. Such endpoints are accepted when the routing is saved, as Azure
checks only the `endpointUri`'s protocol, so they show up at delivery. Any other failure is thrown, so the message
is offered again: over MQTT a second later, up to 30 times, and over HTTPS as a `500` the device resends. A failure
at one endpoint does not keep the message from the hub's other endpoints, which are still written; when it is
offered again, they replace the documents they wrote. Azure's retry durations and endpoint health states are not
modelled, and `routingEndpointsHealth` is not served.

---

## Notes & limitations

- **Telemetry over HTTPS and MQTT only.** Devices send telemetry over HTTPS (see
  [HTTPS telemetry](#https-telemetry)), and with `mqtt.enabled` over MQTT (see [MQTT telemetry](#mqtt-telemetry)).
  AMQP, the HTTPS endpoints for cloud-to-device messages and file uploads, twins, direct methods and
  cloud-to-device messaging are not served. Of the service API only the
  identity registry is served: twins, modules, jobs, configurations and import and export of devices answer
  `404`. The registry holds any number of devices; Azure's `TotalDeviceCount` limit is reported, not
  enforced.
- **Only Cosmos DB endpoints deliver.** Messages routed to a Cosmos DB endpoint are written into floci-az's
  Cosmos DB for NoSQL. The built-in `events` endpoint and the Service Bus, Event Hubs and storage endpoints drop
  what they are sent. See [Message routing](#message-routing).
- **Consumer groups are management plane only.** Nothing reads messages through them: the built-in
  `events` endpoint (AMQP, as `EventHubConsumerClient`, the Functions IoT Hub trigger and
  `az iot hub monitor-events` use it) is not served. Only the `events` endpoint has groups: any other
  endpoint name answers `404`. A hub has at most 20, `$Default` included, as Learn states for every
  tier. `$Default` cannot be deleted. Group names are 1 to 50 letters, digits, hyphens, periods and
  underscores, as Learn's [resource naming rules](https://learn.microsoft.com/en-us/azure/azure-resource-manager/management/resource-name-rules)
  give them for `IotHubs / eventHubEndpoints / ConsumerGroups`, and match ignoring case.
- **The read-only views count devices, not messages.** `IotHubStats` and the `TotalDeviceCount` of
  `quotaMetrics` count the hub's registry; `TotalMessages` has a `currentValue` of 0, since messages
  are not counted, even those devices send over MQTT. The maximums follow the hub's SKU and units: `TotalMessages` is the SKU's daily message quota per unit (8,000 on `F1`, 400,000
  on `S1` and `B1`, 6,000,000 on `S2` and `B2`, 300,000,000 on `S3` and `B3`) times the units, and
  `TotalDeviceCount` is 1,000,000 (500 on `F1`). `skus` lists the SKUs the hub can move to, each with
  the units it allows: those of its own tier, as Azure answered for an `S1` hub (`S1`, `S2`, `S3`), and
  for a Basic hub the Standard ones after them. The Basic and `F1` answers (`F1` alone, with a
  `scaleType` of `None`) are unrecorded. `operations` lists the IoT Hub entries of the spec's example,
  without the Device Provisioning Service's.
- **Not served:** certificates, private endpoint connections, endpoint health, route testing, failover,
  import and export of devices, and the Device Provisioning Service
  (`Microsoft.Devices/provisioningServices`).
- **Terraform waits about two minutes per hub write.** After every create and update, `azurerm_iothub`
  4.x waits a fixed minute before its first `GET` and then polls once a minute, working around a `404` Azure
  can answer for a while after an update (azure-rest-api-specs#27183). That wait is in the provider, so it
  is the same against floci-az as against Azure.
- **Unverified answers.** No public source gives Azure's answer to a duplicate hub name on `PUT` or to a
  stale `If-Match`, so ARM's generic `409 Conflict` and `412 PreconditionFailed` stand in. The answers
  to an unknown endpoint, a missing or badly named consumer group, a 21st group and a `$Default` delete
  are unrecorded as well, so ARM's `NotFound` and `InvalidRequestContent` stand in. The codes for
  too many units, a SKU change Azure does not allow (any but within a tier or from Basic to Standard),
  a retention period out of range, a partition count change and an unknown policy on
  `IotHubKeys/{keyName}/listkeys` are unrecorded too, so ARM's `InvalidRequestContent` and `NotFound`
  stand in. Whether Azure masks Cosmos DB keys as `****` or leaves them out is also unrecorded. The spec marks a Cosmos DB
  endpoint's `id` read-only without giving its format: floci-az ignores a sent one, gives each endpoint a UUID,
  and keeps it, by endpoint name, across updates. Learn's
  20-group limit does not say whether `$Default` counts toward it; floci-az counts it. The registry's error
  body is the shape the IoT Hub service SDKs parse rather than a recorded answer, and its codes and messages
  for an invalid device ID or key, a body whose `deviceId` differs from the path's, an unsupported query and
  a refused signature are unrecorded. So is the answer to a key regeneration that leaves some devices out:
  floci-az answers `200` with them in `errors`. The key length rule (16 to 64 bytes) is unrecorded too.
