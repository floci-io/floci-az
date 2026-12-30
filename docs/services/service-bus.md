# Service Bus

Azure Service Bus emulation with a **management plane** for entity topology (queues, topics,
subscriptions) over HTTP, and an **AMQP 1.0 data plane** backed by an Apache Artemis sidecar
managed automatically by floci-az.

| Plane | Protocol | Transport | Port |
|---|---|---|---|
| Management | HTTP | `/{account}-servicebus/` on `:4577` | `4577` |
| Data | AMQP 1.0 | Apache Artemis sidecar | `5673` (AMQP) / `5674` (AMQPS) |

Entity topology is created dynamically through the management API (or auto-created on first use by
the SDK), and can additionally be **pre-provisioned declaratively** from a `Config.json` file in the
official Service Bus emulator's format: see [Declarative topology](#declarative-topology-configjson).

> **Mocked mode (default).** With `mocked: true` the Artemis sidecar is not started: the management
> API responds, but the AMQP data plane is unavailable. Set `mocked: false` (and expose the AMQP
> ports) to send and receive messages.

## Delivery counts

The AMQP header counts prior delivery attempts: it starts at `0` and increments after an
abandon or lock expiry. The .NET SDK adds one when exposing `DeliveryCount`, so a first receive
reports `1` and the receive after one abandon reports `2`. The Java and JavaScript SDKs expose
the raw AMQP count, reporting `0` and `1` for those same receives. Peek and session-lock renewal
do not count as additional delivery attempts.

When a session lock expires, its unsettled deliveries retain their attempt count before requeue,
so each subsequent delivery increments once and `MaxDeliveryCount` moves exhausted messages to
the dead-letter queue. Explicitly closing a session without settling its messages does not
increment the count. Completed messages remain removed. This follows Azure's
[session delivery-count contract](https://learn.microsoft.com/azure/service-bus-messaging/message-sessions#impact-of-delivery-count).

## Entity names and case

As in Azure, the data plane compares entity paths ignoring case. A queue created as `orders`
accepts senders and receivers on `ORDERS` or `Orders`, and the same holds for topics,
subscriptions (`Events/subscriptions/WORKER`), dead-letter queues and entity management nodes.
The broker keeps the spelling the entity was created with. The Atom management API and the ARM plane
match names the same way: a `GET`, update or delete of `ORDERS` reaches `orders`, a create of `ORDERS`
answers `409` instead of adding a second queue, and responses carry the created spelling. Rule names
follow the same rule.

Names are limited in length as in Azure: 260 characters for a queue or topic, 50 for a subscription or rule.
Creating an entity with a longer name answers `400` from the Atom management API, the ARM plane and the AMQP
add-rule operation, and a new topology file entry that has one is skipped.

## Management plane

Entity CRUD is served over HTTP at `/{account}-servicebus/`:

| Method | Path | Description |
|---|---|---|
| `GET` | `/{account}-servicebus/$Resources/queues` | List queues |
| `PUT` / `DELETE` | `/{account}-servicebus/{queue}` | Create / delete a queue |
| `GET` | `/{account}-servicebus/$Resources/topics` | List topics |
| `PUT` / `DELETE` | `/{account}-servicebus/{topic}` | Create / delete a topic |
| `GET` | `/{account}-servicebus/{topic}/subscriptions` | List subscriptions |
| `PUT` / `GET` / `DELETE` | `/{account}-servicebus/{topic}/subscriptions/{sub}` | Manage a subscription |
| `GET` | `/{account}-servicebus/{topic}/subscriptions/{sub}/rules` | List subscription rules |
| `PUT` / `GET` / `DELETE` | `/{account}-servicebus/{topic}/subscriptions/{sub}/rules/{rule}` | Manage a subscription rule |

A queue, topic or subscription `PUT` without `If-Match` is a create: on an entity that already exists it
answers `409` and leaves the entity unchanged, as Azure does, so the administration clients raise their
"already exists" error (`MessagingEntityAlreadyExists` in .NET, `ResourceExistsException` in Java). A `PUT`
with `If-Match: *` is the SDKs' update call and applies the new settings.

## ARM management plane (Microsoft.ServiceBus)

Service Bus is also served on the ARM plane, so `azurerm_servicebus_*` resources, `az servicebus` and
Bicep or ARM templates can create namespaces and entities. Shapes follow the resource-manager spec at
`2024-01-01`, the version the azurerm provider pins; `2026-01-01`, which the az CLI sends, only adds
properties, and every version in the provider manifest is accepted.

| Method | Path under `/subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.ServiceBus/` | Operation |
|---|---|---|
| `PUT` / `GET` / `PATCH` / `DELETE` | `namespaces/{ns}` | Create, read, update, delete a namespace |
| `GET` | `namespaces` (also at subscription level) | List namespaces |
| `PUT` / `GET` / `DELETE` | `namespaces/{ns}/queues/{queue}`, `.../topics/{topic}` | Manage a queue or a topic |
| `PUT` / `GET` / `DELETE` | `.../topics/{topic}/subscriptions/{sub}` | Manage a subscription |
| `PUT` / `GET` / `DELETE` | `.../subscriptions/{sub}/rules/{rule}` | Manage a SQL or correlation filter rule |
| `PUT` / `GET` / `DELETE` | `namespaces/{ns}/AuthorizationRules/{rule}`, `.../queues/{queue}/authorizationRules/{rule}`, `.../topics/{topic}/authorizationRules/{rule}` | Manage a shared access authorization rule |
| `POST` | `.../{rule}/listKeys`, `.../{rule}/regenerateKeys` | Read or regenerate a rule's keys |
| `PUT` / `GET` | `namespaces/{ns}/networkRuleSets/default` | The namespace network rule set |
| `GET` | `namespaces/{ns}/disasterRecoveryConfigs` | List geo-disaster recovery aliases (always empty) |
| `POST` | `/subscriptions/{sub}/providers/Microsoft.ServiceBus/CheckNameAvailability` | Check a namespace name |

Each collection path above also answers `GET` with a list.

**One namespace, both APIs.** An ARM namespace is the broker namespace of the same name. Creating it
starts its broker (a mocked one when `mocked: true`), and its queues, topics, subscriptions and rules
are the entities the Atom API and the AMQP data plane see: a queue created through ARM is reachable
over AMQP and at `/{account}-servicebus/{ns}/queues/{queue}` at once, and an entity created over the
Atom API under that namespace shows in the ARM listings. Namespaces created only through the Atom API,
`default` among them, are not ARM resources.

Every namespace gets the `RootManageSharedAccessKey` rule with `Listen`, `Send` and `Manage`, and its
name is a global DNS name: a second namespace of the same name in any subscription is refused with
`409 Conflict`, and `CheckNameAvailability` answers `NameInUse`. No public source gives Azure's code
for that conflict, so ARM's generic `Conflict` stands in. A name is 6 to 50 letters, digits and
hyphens, starts with a letter, ends with a letter or digit, and does not end in `-sb` or `-mgmt`.

How it departs from Azure:

- **No polling.** A namespace `PUT` and `DELETE` are long-running in Azure. floci-az finishes the write
  before answering, so the body already reads `provisioningState: Succeeded` and no
  `Azure-AsyncOperation` header is sent, which ends the clients' polling at once.
- **Connection strings name the broker.** `listKeys` answers
  `Endpoint=sb://{host}:{port};SharedAccessKeyName={rule};SharedAccessKey={key};UseDevelopmentEmulator=true`,
  with `;EntityPath={entity}` for a queue or topic rule. The host and port are the AMQP endpoint
  `GET /{account}-servicebus/namespaces` reports for that namespace, because nothing serves
  `{ns}.servicebus.windows.net`. The keys are real random values, but floci-az does not check them.
- **Entity updates go through the Atom update path.** An ARM `PUT` of a queue, topic or subscription
  that exists applies the new settings to the stored entity and the broker, as the Atom API's `If-Match`
  update does, so an azurerm change to `max_delivery_count` or `lock_duration` reads back. A subscription
  keeps its rules. `requiresSession` and `requiresDuplicateDetection` are fixed at creation: a `PUT` that
  changes one answers `400`, and one that omits it keeps the stored value. azurerm marks both `ForceNew`,
  so it replaces the entity instead.
- **The network rule set is stored, not enforced**, and is answered with Azure's defaults
  (`defaultAction: Allow`) until one is written.
- **Message counts** come from the broker for queues; subscriptions report `0`.
- **No geo-disaster recovery pairing.** `disasterRecoveryConfigs` lists no alias, which is what azurerm
  reads after writing an authorization rule on a Premium namespace, and creating an alias is refused
  with `400`.
- **Durations keep millisecond precision.** A duration is answered in the spelling it was sent in when
  it means the same number of milliseconds, so the unbounded `P10675199DT2H48M5.4775807S` azurerm 4.x
  sends by default reads back unchanged.

## Declarative topology (Config.json)

At startup, floci-az applies a declarative topology file in the
[official Service Bus emulator's `Config.json` format](https://learn.microsoft.com/azure/service-bus-messaging/test-locally-with-service-bus-emulator),
the same file .NET Aspire's Service Bus hosting integration writes from the AppHost model. The
file location is resolved in order:

1. `floci-az.services.service-bus.topology-file` (env `FLOCI_AZ_SERVICES_SERVICE_BUS_TOPOLOGY_FILE`)
2. `/ServiceBus_Emulator/ConfigFiles/Config.json`: the official emulator's mount path, so a volume
   prepared for the official emulator works unchanged

```yaml
services:
  floci-az:
    image: floci/floci-az:latest
    volumes:
      - ./Config.json:/ServiceBus_Emulator/ConfigFiles/Config.json:ro
      - /var/run/docker.sock:/var/run/docker.sock
```

Namespaces, queues, topics, subscriptions, and rules from the file are created through the same
code paths as the management API, before any client connects: useful for apps whose consumers
attach to pre-provisioned entities and never create them. Semantics:

- The first namespace binds the configured AMQP ports (`amqp-port`/`amqp-tls-port`); the official
  emulator supports a single namespace, and additional namespaces get dynamic ports.
- A discovered topology file takes precedence over `start-on-boot`; its first namespace owns the
  configured ports, and no separate `default` namespace is started.
- A subscription with declared `Rules` gets exactly those rules: the implicit `$Default`
  TrueFilter is removed, as in the official emulator. A subscription with no rules keeps `$Default`.
- Rule replacement is atomic. If a reload of an existing subscription contains an invalid rule,
  its previous complete rule set remains active; a new subscription keeps only valid declarations.
- Entity properties honor the same validation as the management API (`LockDuration` ≤ `PT5M`,
  `MaxDeliveryCount` 1–2000, duplicate-detection window `PT20S`–`P7D`).
- `ForwardTo`/`ForwardDeadLetteredMessagesTo` are not emulated and log a warning if present.
- Loading is best-effort: an invalid entity is skipped with an `ERROR` log and the rest of the
  topology still loads; a missing or unparsable file never fails startup.

## Subscription rules and filters

Subscriptions filter which topic messages they receive through named **rules**, matching Azure
semantics:

- Every new subscription starts with the implicit **`$Default`** rule (a `TrueFilter` that accepts
  everything). The usual SDK flow (add your real rule, then delete `$Default`) works as on Azure,
  as does passing a `DefaultRuleDescription` in the subscription create body
  (`CreateSubscriptionAsync(subscriptionOptions, ruleOptions)`).
- **`CorrelationFilter`**: exact-match (case-sensitive values) AND-combination over `CorrelationId`,
  `Label`/`Subject`, `SessionId`, and application properties.
- **`SqlFilter`**: SQL92 expressions over application properties and `sys.CorrelationId`,
  `sys.Label`, `sys.Subject`, `sys.SessionId` (including `LIKE`, `IN`, `BETWEEN`, `IS NULL`,
  `EXISTS(prop)`, arithmetic and boolean operators).
- Application property names match in any case, as on Azure. A message sent with names that
  differ only by case keeps one property, with the first name and the last value. This happens
  before filters run, so filters see the value that receivers get. A
  `DeadLetterReason` or `DeadLetterErrorDescription` set on dead-lettering replaces a property the
  sender named in another case.
- **`TrueFilter`** / **`FalseFilter`**: accept-all / accept-none.
- Rules can be managed through the management plane (Atom or ARM), declared in the topology file,
  or managed over AMQP with the SDKs' rule manager (`ServiceBusRuleManager` in .NET,
  `ServiceBusRuleManagerClient` in Java), which needs only `Listen` rights. All of them read and
  write the same rules: a rule added through one is listed and enforced through the others.
  Over AMQP, adding a rule whose name exists fails with `MessagingEntityAlreadyExists`, and
  removing a missing one with `MessagingEntityNotFound`. A rule added over AMQP with
  `TrueRuleFilter` or `FalseRuleFilter` is listed back as the `SqlFilter` (`1=1`, `1=0`) the SDKs
  send for them.
- Multiple rules combine as a logical **OR** and deliver a **single** copy of a matching message.
  A subscription whose rules have all been deleted receives nothing.

Filters compile to [Artemis queue selectors](https://activemq.apache.org/components/artemis/documentation/latest/filter-expressions.html),
so evaluation happens inside the broker at routing time: messages that don't match a
subscription's rules are never routed to it (no delivery-count inflation, no spurious
dead-lettering).

**Emulator deviations from Azure:**

- Filters on `MessageId`, `To`, `ReplyTo`, `ReplyToSessionId`, or `ContentType` (and their `sys.*`
  forms) are **rejected with HTTP 400** (status `400` over AMQP): these AMQP fields have no
  broker-side selector mapping.
- **Rule actions** (`SqlRuleAction`) are stored and echoed back by the management API but are
  **not applied** to delivered messages, and rules with actions do not produce extra message
  copies.
- Property names in filters must be valid selector identifiers
  (letters, digits, `_`, `$`). Correlation-filter values typed `int`/`long`/`double`/`boolean`
  etc. compare with their declared type; other non-string types compare as strings. Over AMQP, a
  correlation property must be a string, a number or a boolean; any other type is rejected.
- Rule changes update the subscription's filter in place (messages already routed to the
  subscription stay, receivers stay attached) and, as on Azure, apply to future messages only.
- If persisting a rule change fails, the emulator retries restoring the previous broker filter
  and returns HTTP 500. If every rollback attempt fails, it logs the inconsistency and leaves
  the broker running to preserve queued messages and client connections. The broker filter
  may then differ from stored rules until a later successful rule update reconciles them.

## Message sessions

Queues and subscriptions created with `RequiresSession` support Azure SDK session receivers.
Set `SessionId` on sent messages, then use a specific-session receiver, an accept-next-session
receiver, or a session processor. The broker translates Azure's AMQP session filter into an
Artemis `JMSXGroupID` selector, which keeps each session on one receiver and preserves FIFO order
within that session. Attach responses include Azure's `com.microsoft:locked-until-utc` property.

When no unlocked session has messages, an accept-next-session receiver (and so a session processor)
waits, as on Service Bus: the broker holds the link attach until a message arrives for a session
nobody has locked, or a locked session is released, and then hands that session over. Several
waiting receivers each get a different session. The wait lasts as long as the client asks for in
the `com.microsoft:timeout` link property, which Azure SDKs set just under their operation timeout
(`TryTimeout`, 60 seconds by default), or 60 seconds when the client sends none. When it runs out,
the attach fails with `com.microsoft:timeout`, which the SDKs treat as "no session available" and
retry. A waiting receiver checks for a session every 50 ms.

Session locks expire after the entity `LockDuration` unless renewed. Azure SDK explicit and automatic
session-lock renewal extend the deadline; closing the receiver releases ownership. Session state is
not currently emulated.

Read a session-enabled entity's dead-letter subqueue with an ordinary receiver. Azure SDKs do not
expose session receivers for dead-letter subqueues, and receiving from that subqueue does not
require a session lock.

## Message peeking

Queue and subscription receivers support Azure SDK `peekMessages()` calls through each entity's
AMQP `$management` node. Peeking preserves message bodies, system properties, and application
properties; supports `maxMessages` and `fromSequenceNumber`; and does not lock, remove, or change
delivery count. Each call returns at most Azure's 250-message limit and may return fewer messages
when needed to keep the AMQP response bounded. Empty entities return an empty result.

## Management requests

Each entity's `$management` node answers peek (`com.microsoft:peek-message`), lock renewal
(`com.microsoft:renew-lock`, `com.microsoft:renew-session-lock`), message deferral
(`com.microsoft:receive-by-sequence-number`, `com.microsoft:update-disposition`) and scheduled messages
(`com.microsoft:schedule-message`, `com.microsoft:cancel-scheduled-message`). A subscription's
node also answers the rule operations (`com.microsoft:add-rule`, `com.microsoft:remove-rule`,
`com.microsoft:enumerate-rules`), as
[Subscription rules and filters](#subscription-rules-and-filters) describes. The `$cbs` node answers
`put-token`. Every other request gets status `501` (Not Implemented), with a status description
that names the operation, and the SDK call fails with that status. Azure implements these
[operations](https://learn.microsoft.com/en-us/azure/service-bus-messaging/service-bus-amqp-request-response),
so a call that works against Azure fails against floci-az:

| Operation | What the SDKs use it for |
|---|---|
| `com.microsoft:set-session-state` | Set a session's state |
| `com.microsoft:get-session-state` | Get a session's state |
| `com.microsoft:get-message-sessions` | List sessions |

## Scheduled messages

`ScheduleMessageAsync` and `ScheduleMessagesAsync` (and their counterparts in the other SDKs) return the
messages' sequence numbers, and a scheduled message is not received before its scheduled enqueue time.
A message sent with `ScheduledEnqueueTime` set is held the same way. As in
[Azure](https://learn.microsoft.com/azure/service-bus-messaging/message-browsing), peek on a queue
returns its scheduled messages with the `Scheduled` state, in sequence order with the active ones, and
peek on a subscription returns none, because a topic holds its scheduled messages.

`CancelScheduledMessageAsync` removes a scheduled message; on a topic, it is removed from every
subscription. As Azure answers, a sequence number that names no message still scheduled (unknown,
already cancelled, or already enqueued) fails the whole request with `MessageNotFound`, and nothing in it
is cancelled.

Three differences from Azure remain. Azure gives a scheduled message a new sequence number when it is
enqueued; floci-az keeps the scheduled one on a queue, while each subscription of a topic receives its
own. Azure holds a topic's scheduled message in the topic and delivers it to the subscriptions that
exist when it is enqueued; floci-az delivers it to the subscriptions that exist and match when it is
scheduled, so with none it is dropped, and cancelling it fails with `MessageNotFound`. A `txn-id` on a
schedule request is ignored, as floci-az does not support message transactions: the messages are
scheduled at once.

## Connection String

```
Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;SharedAccessKey=devkey;UseDevelopmentEmulator=true;
```

`UseDevelopmentEmulator=true` tells the SDK to use plain AMQP (no TLS). The `SharedAccessKey` value is
ignored: Artemis runs without authentication in dev mode.

## Deterministic endpoint for orchestrators

The AMQP data plane always binds the configured host ports (`amqp-port`, default `5673`;
`amqp-tls-port`, default `5674`), so an orchestrator that starts floci-az knows the Service Bus
endpoint up front; there is no dynamic port to discover. Two more pieces complete the story:

- **`start-on-boot: true`** starts the `default` namespace (and its Artemis sidecar) together with
  the emulator, instead of on the first entity-management call. Without it, nothing listens on the
  AMQP port until a queue, topic, or namespace is created, which breaks health checks and clients
  that connect at startup.
- **`/health` and `/ready`** return `503` with `"status": "DOWN"` and a `problems` entry when a
  namespace floci-az was configured to start (start-on-boot or the topology file) failed to start,
  for example because Docker could not bind its AMQP host port. They return to `UP` once that
  namespace starts.
- **`GET /{account}-servicebus/namespaces`** reports each running namespace's ports, for tooling
  that wants to verify or discover the endpoint at runtime. `amqpHostPort`/`amqpsHostPort` are the
  host ports Docker published the broker on, which is what a client on the host connects to, and
  are the ports to read back when `amqp-port`/`amqp-tls-port` is `0` and Docker picks them.
  `amqpPort`/`amqpsPort` are the ports floci-az itself reaches the broker on: the same host ports
  when floci-az runs on the host or in published endpoint mode, but the broker's container ports
  (`5672`/`5671`) when floci-az runs in a container, for clients on the same Docker network.
  For namespaces managed by Azure Resource Manager (ARM), the legacy list, get and create
  responses include `"managementPlane": "arm"` and `armId`, the full resource ID returned by ARM.
  Namespaces created only through the legacy API omit both fields.

This is what hosting integrations (e.g. .NET Aspire) should rely on: pass
`FLOCI_AZ_SERVICES_SERVICE_BUS_AMQP_PORT` (with `..._MOCKED=false` and `..._START_ON_BOOT=true`),
then hand clients `Endpoint=sb://<host>:<that port>;...;UseDevelopmentEmulator=true;`.

## Python SDK

```python
from azure.servicebus import ServiceBusClient, ServiceBusMessage

CONN = (
    "Endpoint=sb://localhost:5673;"
    "SharedAccessKeyName=RootManageSharedAccessKey;"
    "SharedAccessKey=devkey;"
    "UseDevelopmentEmulator=true;"
)

with ServiceBusClient.from_connection_string(CONN) as client:
    with client.get_queue_sender("myqueue") as sender:
        sender.send_messages(ServiceBusMessage("hello world"))

    with client.get_queue_receiver("myqueue", max_wait_time=5) as receiver:
        for msg in receiver:
            print(str(msg))
            receiver.complete_message(msg)
```

## .NET SDK

```csharp
await using var client = new ServiceBusClient(
    "Endpoint=sb://localhost:5673;SharedAccessKeyName=RootManageSharedAccessKey;" +
    "SharedAccessKey=devkey;UseDevelopmentEmulator=true;");
ServiceBusSender sender = client.CreateSender("myqueue");
await sender.SendMessageAsync(new ServiceBusMessage("hello world"));
```

The Artemis sidecar includes the `MSSBCBS` anonymous SASL mechanism expected by
`Azure.Messaging.ServiceBus`; authorization continues through the standard CBS link.

## Configuration

### Docker Compose

Publish only the management port on `floci-az`. The Artemis container publishes host ports
`5673` (AMQP) and `5674` (AMQPS). If you also publish them on `floci-az`, Docker cannot start
the broker because the ports are already allocated.

```yaml
services:
  floci-az:
    image: floci/floci-az:latest
    ports:
      - "4577:4577"   # floci-az HTTP (management plane)
    environment:
      FLOCI_AZ_SERVICES_SERVICE_BUS_ENABLED: "true"
      FLOCI_AZ_SERVICES_SERVICE_BUS_MOCKED: "false"
      FLOCI_AZ_SERVICES_SERVICE_BUS_START_ON_BOOT: "true"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
```

This example starts the `default` namespace. Create queues in that namespace, or set
`FLOCI_AZ_SERVICES_SERVICE_BUS_START_ON_BOOT` to `"false"` before starting Compose if you
want to create your own namespace in the console using the same ports.

### Environment variables

| Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_SERVICE_BUS_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_MOCKED` | `true` | Mocked mode (management plane only, no Artemis) |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_START_ON_BOOT` | `false` | Start the `default` namespace with the emulator when no topology file is discovered |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_TOPOLOGY_FILE` | *(unset)* | Path to a declarative topology `Config.json`; when unset, `/ServiceBus_Emulator/ConfigFiles/Config.json` is probed |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_AMQP_PORT` | `5673` | Host port for AMQP (Artemis) |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_AMQP_TLS_PORT` | `5674` | Host port for AMQPS |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_ARTEMIS_IMAGE` | `apache/artemis:2.57.0` | Artemis image; must match bundled protocol patches |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_ARTEMIS_HEAP` | unset | Broker JVM heap, initial and maximum, such as `384m`; unset keeps the image's `-Xms512M -Xmx2G`. A set value also passes the other default JVM arguments of Artemis 2.57.0, replacing those of the image |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_MAX_DELIVERY_COUNT` | `10` | Default max delivery attempts before dead-lettering, for entities that do not set `MaxDeliveryCount` |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_LOCK_DURATION_SECONDS` | `60` | Default peek-lock duration, for entities that do not set `LockDuration` |
| `FLOCI_AZ_SERVICES_SERVICE_BUS_MAX_MESSAGE_SIZE_BYTES` | `1048576` | Largest message a client may send, up to `104857600` (100 MB) |

### application.yml

```yaml
floci-az:
  services:
    service-bus:
      enabled: true
      mocked: true              # true = management plane only, no Docker. false = real Artemis sidecar
      start-on-boot: false      # true = default namespace starts when no topology file is discovered
      amqp-port: 5673
      amqp-tls-port: 5674
      artemis-image: "apache/artemis:2.57.0"
      max-delivery-count: 10      # default when the entity omits MaxDeliveryCount
      lock-duration-seconds: 60   # default when the entity omits LockDuration
      max-message-size-bytes: 1048576   # largest message a client may send
```

### Message size

The broker tells each sender the largest message it takes, 1 MiB by default, and the Azure SDKs refuse
a larger one with `MessageSizeExceeded`. Raise `max-message-size-bytes` to send the large messages of a
Premium namespace. The value applies to every namespace of the emulator: the SKU and an entity's
`maxMessageSizeInKilobytes` are stored but do not change it.

### Per-entity delivery settings

Queues and subscriptions honor `MaxDeliveryCount` (1–2000) and `LockDuration`
(up to `PT5M`) from the entity-create payload, matching Azure. A message is
dead-lettered once its delivery count exceeds the entity's `MaxDeliveryCount`.
`LockDuration` is enforced for session locks and individual non-session
peek-lock deliveries, including dead-letter queues. Expired messages become
available to other receivers while the original receiver remains open; late
settlement returns `MessageLockLost`. Closing a receiver, or its connection, with
unsettled peek-locked messages does not release them: each stays locked until its
`LockDuration` runs out and then returns with its delivery count incremented, as on
Azure. Session entities still release their messages when the session closes.
Entities that omit either property fall back to the configured defaults above.

### Dead-letter reasons

A message the broker moves to the dead-letter queue carries the `DeadLetterReason` and
`DeadLetterErrorDescription` application properties Azure
[sets for it](https://learn.microsoft.com/azure/service-bus-messaging/service-bus-dead-letter-queues#moving-messages-to-the-dlq):

| Cause | `DeadLetterReason` | `DeadLetterErrorDescription` |
|---|---|---|
| Delivery count exceeded `MaxDeliveryCount` (abandon or lock expiry) | `MaxDeliveryCountExceeded` | `Message could not be consumed after {MaxDeliveryCount} delivery attempts.` |
| Time to live passed, with `DeadLetteringOnMessageExpiration` | `TTLExpiredException` | `The message expired and was dead lettered.` |

An explicit dead-letter keeps the reason and description the client gave, and sets neither when
the client gives none.

## Received message metadata

Received messages expose broker-assigned `SequenceNumber` and `EnqueuedTime`, matching peek
for the same message in the same entity. This includes session receivers, dead-letter queues,
`ReceiveAndDelete`, and streamed large messages. Abandon and lock-expiry redelivery preserve
both values; dead-lettering preserves the original enqueue timestamp.

Sequence numbers use Artemis broker message IDs, as peek already does. They may contain gaps,
and moving a message to a dead-letter queue may assign a new ID. Azure's gap-free per-entity
sequence allocation is not emulated.

## Message deferral

A deferred message stays in its queue or subscription but is not delivered to receivers again.
`ReceiveDeferredMessage(s)` fetches it by sequence number, in `PeekLock` or `ReceiveAndDelete`
mode, and a peek-locked deferred message is settled through `update-disposition`: complete removes
it, dead-letter moves it to the dead-letter queue with its reason and description, and abandon or
defer release the lock and leave it deferred. Asking for a sequence number that is not deferred in
that entity, or for a deferred message another receiver currently holds a lock on, fails with
`MessageNotFound`, and settling with an expired lock fails with `MessageLockLost`, as in Azure.
The lock belongs to the receiver that took it, which renews it with `RenewMessageLock` like any other lock. On a session entity, both
receiving and settling require the caller to hold the session lock, and fail with `SessionLockLost`
otherwise.

One reply carries at most 250 messages and about 1 MiB, the same bound peek uses. When more are
requested, the first ones that fit are returned and the rest stay deferred and unlocked, so the
client asks for them again.

Deferral is tracked per entity, so a topic message deferred on one subscription is still delivered
on the others. The deferred state is held in broker memory: after a broker restart, deferred
messages are delivered to receivers again.

A deferred message does not expire while it is deferred. As in
[Azure](https://learn.microsoft.com/en-us/azure/service-bus-messaging/message-deferral), its expiry
is checked only when a client receives it by sequence number: if its time to live has passed by
then, it is removed, or moved to the dead-letter queue when the entity dead-letters on expiration,
and receiving it fails with `MessageNotFound`.

## Out of scope (future work)

- Session state
- Auto-forwarding
- Message transactions
- Geo-disaster recovery and partitioned entities

## Lock renewal

Azure AMQP `com.microsoft:renew-lock` and `com.microsoft:renew-session-lock` extend active locks by
the entity `LockDuration`. Renewal returns Azure timestamp values, including arrays for message locks.
Expired, settled, closed, wrong-entity, and wrong-owner locks cannot be renewed. Message renewal is
scoped to the receiving connection and associated link when supplied. Session renewal requires the
owning connection and associated link when supplied. Renewal never resurrects an expired lock.

Old expiry timers cannot expire renewed locks. Buffers for delivery tags are pooled, but token values
are never reused within the broker process.
