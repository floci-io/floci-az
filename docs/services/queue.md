# Queue Storage

Compatible with the `azure-storage-queue` SDKs (Java, Python, Node.js), the Azure CLI
(`az storage queue`), and Azurite-style connection strings. Speaks the Azure Storage Queue REST
protocol with Shared Key authentication and XML responses.

> **HTTP-only: no Docker.** Data is held by the configured [storage backend](../configuration/storage.md)
> (`memory` by default; `persistent`, `hybrid`, or `wal` for durability).

---

## Features

- **Queues**: Create, Delete, Get/Set metadata; duplicate create is idempotent, missing queue
  returns the Azure `404 QueueNotFound` shape. A `comp` the service does not have is `400`
  (`InvalidQueryParameterValue` at the service, `InvalidUri` on a queue, which a `PUT` does not create), and Get
  Queue Service Stats is `400 InvalidQueryParameterValue`, since floci-az acts as the primary endpoint. Other
  requests that match no operation get Azure's `400` or `405`; see [Access checks](#access-checks)
- **Account delete**: deleting the ARM storage account deletes its queues and their messages, as on Azure; see
  [ARM](arm.md)
- **Queue ACL**: Get and Set Queue ACL (`{queue}?comp=acl`) store up to five stored access
  policies as `SignedIdentifiers` XML on the queue, alongside its metadata; a sixth policy, or a
  permission outside `raup`, is rejected with `400 InvalidXmlDocument`. A service SAS that names a
  policy (`si`) uses it only with `parity-overrides.strict-storage-access` ([Access checks](#access-checks))
- **Messages**: Enqueue (send), Dequeue (receive), Delete, Peek; multiple in-flight messages. A Put or Update
  Message body that is not a well-formed `QueueMessage` document with a `MessageText` is rejected with
  `400 InvalidXmlDocument`. As on Azure (live probe, 2026-12-27), both names are case-sensitive, the root takes no
  namespace, the first `MessageText` wins, markup inside it is dropped and its text kept (`a<b>1</b>c` stores `a1c`),
  and attributes, other elements and stray text are ignored
- **Request body limits**: Set Queue ACL takes at most 10,000 bytes and Put Message 131,584, as Azure does (live
  probe, 2026-12-27). Update Message has the limit of Put Message; its size was not probed. A larger body is refused
  with `413 RequestBodyTooLarge`
- **Peek is non-consuming**: `?peekonly=true` returns messages without advancing the dequeue count
  or hiding them
- **Visibility timeout**: a received message is hidden for its `visibilitytimeout` and reappears
  after it elapses
- **Pop-receipt validation**: delete/update require the current pop receipt; a stale receipt is
  rejected, and updating a message rotates the receipt
- **Message TTL**: messages expire and are removed after `messagettl`
- **Update message**: replaces content and resets visibility, returning a fresh pop receipt; an update without a
  body keeps the content

## Endpoint

```
http://127.0.0.1:4577/{account}-queue/{queue}                    # queue operations
http://127.0.0.1:4577/{account}-queue/{queue}/messages           # message operations
http://127.0.0.1:4577/{account}-queue/{queue}?comp=acl           # queue ACL
```

The account also answers at the host-style address `{account}.queue.core.windows.net` when the
`Host` header is set. When TLS is enabled (`floci-az.tls.enabled=true`), the generated server
certificate covers `*.queue.core.windows.net`, and ARM `primaryEndpoints` advertises
`https://{account}.queue.core.windows.net/`.

## Quickstart

=== "Python"

    ```python
    from azure.storage.queue import QueueClient

    conn = ("DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;"
            "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;"
            "QueueEndpoint=http://127.0.0.1:4577/devstoreaccount1-queue;")
    queue = QueueClient.from_connection_string(conn, "my-queue")
    queue.create_queue()
    queue.send_message("hello world")
    msg = queue.receive_message()
    print(msg.content)
    queue.delete_message(msg)
    ```

=== "Azure CLI"

    ```bash
    az storage message put --queue-name my-queue --content "hello world" \
      --connection-string "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=...;QueueEndpoint=http://127.0.0.1:4577/devstoreaccount1-queue;"
    ```

The well-known Azurite development key (`Eby8vdM0…`) is accepted; any account name works.

## Configuration

```yaml
floci-az:
  services:
    queue:
      enabled: true
  storage:
    services:
      queue:
        # mode: persistent     # override the global storage.mode for queue only
        flush-interval-ms: 5000
```

| Property | Env var | Default | Description |
|---|---|---|---|
| `enabled` | `FLOCI_AZ_SERVICES_QUEUE_ENABLED` | `true` | Enables the Queue Storage service |
| `storage.services.queue.mode` | `FLOCI_AZ_STORAGE_SERVICES_QUEUE_MODE` | *(inherits `storage.mode`)* | Per-service backend override (`memory` / `persistent` / `hybrid` / `wal`) |
| `storage.services.queue.flush-interval-ms` | `FLOCI_AZ_STORAGE_SERVICES_QUEUE_FLUSH_INTERVAL_MS` | `5000` | Background flush-to-disk interval for the `hybrid` mode only; ignored by `memory` / `persistent` / `wal` (`wal` compacts on `storage.wal.compaction-interval-ms` instead) |

## Access checks

By default the Queue service serves any request: one with no credential, or with a Bearer token it
does not check, is answered like one signed with the account key. With
`parity-overrides.strict-storage-access` (on from `parity: strict`) every request needs a credential the
service accepts before the operation runs:

| Credential | With `parity-overrides.strict-storage-access` |
|---|---|
| Shared Key, Shared Key Lite | Accepted when one of the account's current keys signed it, else `403 AuthenticationFailed` |
| Account SAS | Has permissions (`sp`) and an expiry (`se`) and is signed by one of the account's current keys, else `403 AuthenticationFailed`. Its `ss` must include `q`, else `403 AuthorizationServiceMismatch`, and its `srt` must include the level the request addresses, else `403 AuthorizationResourceTypeMismatch`. Its permissions (`sp`) must grant the operation, else `403 AuthorizationPermissionMismatch`; see below |
| Service SAS | Accepted for the queue it was signed for, inside its time window, when its permissions cover the operation; see below |
| Bearer token | Accepted when the emulator's Entra issued it, it is in its lifetime and its audience is `https://storage.azure.com` or `https://{account}.queue.{suffix}`, where the suffix is that of the cloud the request addresses (`floci-az.cloud.default` unless the request host is another cloud's storage host): `core.windows.net`, `core.usgovcloudapi.net` or `core.chinacloudapi.cn`, else `401 InvalidAuthenticationInfo` with the `WWW-Authenticate` Bearer challenge ([its value](blob.md#bearer-challenge)). Role assignments are not checked |
| None (anonymous) | Always `401 NoAuthenticationInformation` with the Bearer `WWW-Authenticate` challenge, as Azure answers it (live probe, 2026-12-13). Queues have no public access |

The account SAS levels are `s` for the service (List Queues, Get and Set Queue Service Properties),
`c` for a queue (Create, Delete, Get Properties, Get and Set Metadata) and `o` for
its messages. The permissions follow Azure's account SAS table:

| Operation | Account SAS permission |
|---|---|
| List Queues | `l` |
| Get Queue Service Properties | `r` |
| Set Queue Service Properties | `w` |
| Get Queue Service Stats | none: only `ss=q` is checked, and the answer is always `400` (see below) |
| Create Queue | `c` or `w` |
| Delete Queue | `d` |
| Get Queue Properties, Get Queue Metadata | `r` |
| Set Queue Metadata | `w` |
| Get Queue ACL, Set Queue ACL | none: `403 AuthorizationPermissionMismatch` whatever the SAS grants, once `ss` and `srt` pass (Microsoft Learn authorizes them with Microsoft Entra ID or Shared Key only; live probe, 2026-12-13) |
| Put Message | `a` |
| Peek Messages | `r` |
| Get Messages, Delete Message | `p` |
| Update Message | `u` |
| Clear Messages | `d` |

A `comp` the Queue service does not have is a malformed request for any credential, with or without strict storage
access: `400 InvalidQueryParameterValue` naming it at the service, and `400 InvalidUri` on a queue, where it does not
create the queue (live probe, 2026-12-13: `GET` at the service, `GET`, `PUT`, `POST` and `DELETE` on a queue, which
need not exist). An account SAS needs only `ss=q` to get that far, whatever resource types and permissions it
grants, and a queue service SAS for that queue whatever permissions it grants; one for another queue fails its
signature with `403 AuthenticationFailed`, and one at the service fails as it does for any operation there.

Other requests that match no Queue operation get Azure's answer, which is the same for a key and an account SAS
(live probe, 2026-12-15):

| Request | Answer |
|---|---|
| At the service with no `comp` (`GET /`, `PUT /`, `DELETE /`, `PATCH /`, `GET /?restype=service`), or `comp=properties` without `restype=service` | `400 InvalidQueryParameterValue`, `QueryParameterName` `comp`, `QueryParameterValue` the request's `comp` or empty |
| A queue with no `comp` and a method other than `PUT` or `DELETE` (`GET`, `HEAD`, `PATCH`, `POST`) | `405 UnsupportedHttpVerb`, `Allow: GET,HEAD,PUT,DELETE` (it lists `GET` although a `GET` gets this answer) |
| `PATCH` on a queue's messages | `405 UnsupportedHttpVerb` |
| `GET` on one message, whatever follows its id | `405 UnsupportedHttpVerb`, `Allow: DELETE` |
| A path under a queue other than `/messages` (`/{queue}/foo`) | `400 InvalidUri`, `UriPath` `/{queue}/foo` |

Get Queue Properties is `GET` or `HEAD` with `comp=metadata`, as the SDKs send it. The probe covered only an account
SAS that grants every resource type and permission (`srt=sco`, `sp=rwdlacup`). floci-az treats the rest as it does an
unknown `comp`: an account SAS needs only `ss=q`, and a queue service SAS for that queue goes on to the answer
whatever it grants. Shapes that were not probed, such as `PUT` on a queue's messages with no message id or
`DELETE` on the service properties, still get `501 NotImplemented` for a key and `403 AuthorizationFailure` for an
account SAS.

Get Queue Service Stats (`GET ?restype=service&comp=stats`) exists only on the secondary endpoint of a
geo-redundant account. floci-az has no secondary endpoint and acts as the primary, which Azure answers with
`400 InvalidQueryParameterValue` (`QueryParameterName` `comp`, `QueryParameterValue` `stats`) for any credential:
Shared Key, a Bearer token or an account SAS (live probe, 2026-12-13). floci-az answers the same, with or without
strict storage access. An account SAS needs only `ss=q` to get that answer, whatever resource types and permissions
it grants, and a queue service SAS fails authentication there, as for any operation at the service (live probe,
2026-12-13).

An account SAS that starts in the future or has expired is refused with `403 AuthenticationFailed`.

A service SAS takes only `r`, `a`, `u` and `p`; one whose `sp` has any other letter gets `403 AuthenticationFailed`,
and so does one presented at the service, which no queue SAS can be signed for (live probe, 2026-12-13).
A service SAS reaches only one queue's properties, metadata and messages. For Create Queue, Delete Queue, Set
Metadata, Get and Set Queue ACL and Clear Messages it gets `403 AuthorizationFailure`. When it names a stored access policy (`si`), the queue's ACL must hold that
policy, and the policy supplies the start, expiry and permissions the SAS leaves out; a missing policy,
or a field set in both, gets `403 AuthenticationFailed`, so removing a policy revokes every SAS signed
against it. The SAS must then have permissions and an expiry and be inside its time window, and its
signature over `sp`, `st`, `se`, `/queue/{account}/{queue}`, `si`, `sip`, `spr` and `sv` must match one
of the account's keys, else `403 AuthenticationFailed`. A SAS signed for one queue therefore fails on
any other. That layout is the one from SAS version 2015-04-05; the string-to-sign follows the SAS's own `sv`:
from 2012-02-12 the resource is `/{account}/{queue}` with no `sip` or `spr`, from 2015-02-21 it is
`/queue/{account}/{queue}`, and from 2015-04-05 `sip` and `spr` follow `si`. An older `sv`, or one that is not
a date, gets `403 AuthenticationFailed`. Last, the operation needs its permission, else `403 AuthorizationPermissionMismatch`:

| Operation | Permission |
|---|---|
| Get Queue Properties, Get Metadata, Peek Messages | `r` |
| Put Message | `a` |
| Update Message | `u` |
| Get Messages, Delete Message | `p` |

A SAS of either kind signed for HTTPS only (`spr=https`) is refused over plain HTTP with
`403 AuthorizationProtocolMismatch`; a request that a TLS-terminating proxy forwards with
`X-Forwarded-Proto: https` counts as HTTPS. `spr` takes `https` or `https,http` (the default), the only values
Learn permits. Any other value, `http` included, gets `403 AuthenticationFailed` (live probe, 2026-12-13). The signed
IP range (`sip`) is not checked: Docker's port forwarding hides the client's address.

The 403 codes on this page were probed against Azure on 2026-12-13, except those for the shapes floci-az does not
route, described above. Without the switch, Queue refusals stay with `strict-storage-keys`
([Account keys](blob.md#account-keys)).

## Intentional deviations

- **A storage account deleted through ARM refuses writes**, normally with `404 ResourceNotFound`, until it is created
  again or the state is reset; see [ARM](arm.md).
- **Azure's 64 KiB limit on a message's text is not enforced**: only the size of the request body is, so a longer
  text that fits the body limit is stored here.
- **Shared Key signatures are verified only with `parity-overrides.strict-storage-keys` or
  `parity-overrides.strict-storage-access`**, as are account SAS signatures; see
  [Account keys](blob.md#account-keys) and [Access checks](#access-checks).
- **No SAS permission enforcement by default**: without `parity-overrides.strict-storage-access` a
  SAS's permissions are not checked, and a service SAS's signature is not verified. Its start and
  expiry time are checked only with `parity-overrides.strict-storage-keys`. With the switch, see
  [Access checks](#access-checks).
- **Message dequeue count** is tracked but `maxDequeueCount` poison-message handling is not modeled.
