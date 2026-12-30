# Table Storage

Compatible with the `azure-data-tables` SDKs (Java, Python, Node.js) and Azurite-style connection
strings. Speaks the Azure Table REST protocol with OData/JSON payloads and Shared Key
authentication.

> **HTTP-only: no Docker.** Data is held by the configured [storage backend](../configuration/storage.md)
> (`memory` by default; `persistent`, `hybrid`, or `wal` for durability).

---

## Features

- **Tables**: Create (`201` with the table, or `204` under `Prefer: return-no-content`), Delete, List, and Query one table (`GET /Tables('name')`, `404 ResourceNotFound` when it does not exist, which azurerm's `azurerm_storage_table` relies on); duplicate create returns `409 TableAlreadyExists`. Table names are case-insensitive, as on Azure: `MyTable` and `mytable` are one table, listed in the spelling it was created with. Only `Tables`, `Tables/` and `Tables(...)` address the tables collection, so a table whose name starts with `Tables`, such as `TablesArchive`, is an ordinary table. `PUT`, `PATCH`, `MERGE` and `DELETE` on `/Tables` answer `405 MethodNotAllowed`, and `HEAD` answers `501`
- **Entities**: Insert, Update (replace/merge), Upsert, Delete, Get by
  `PartitionKey` + `RowKey`; missing entity returns the Azure `404 ResourceNotFound` shape, and
  any entity operation or `$batch` change against a table that was never created (or was deleted)
  returns `404 TableNotFound`. Update, merge and upsert take the entity's keys from the path and ignore any
  `PartitionKey`/`RowKey` in the body, alone and in a `$batch`. Entity paths are read as OData key tuples: a quoted
  key runs to its closing quote, and a doubled quote is read as one, so a key may hold a comma, a quote or text such
  as `RowKey=`. These hold with or without `strict-storage-access`; see [Access checks](#access-checks)
- **Query**: `$filter` OData expressions: equality on `PartitionKey`/`RowKey`, numeric
  comparisons, and combinations; `$select` projects a subset of properties
- **Pagination**: large result sets are paged with continuation tokens
  (`x-ms-continuation-Next*` headers)
- **Optimistic concurrency**: `ETag` / `If-Match` on update and delete; a stale ETag is rejected
- **Batch transactions**: `$batch` multipart change sets are applied atomically. Each operation's target is
  percent-decoded once. An update, merge or delete whose target names no key tuple gets `405 MethodNotAllowed`, and
  one whose tuple does not name both keys gets `400 InvalidInput`; either fails the change set
- **Account delete**: deleting the ARM storage account deletes its tables and their entities, as on Azure; see
  [ARM](arm.md)
- **Verb tunneling**: an `X-HTTP-Method` header (`MERGE`, `PATCH`, `DELETE`, `GET`) overrides the
  request verb of a single entity request. Inside a `$batch` change set the write overrides (`MERGE`,
  `PATCH`, `DELETE`) apply; a change set does not serve reads. The Python SDK sends Merge and Upsert as
  `POST` with `X-HTTP-Method: MERGE` whenever the endpoint host is `localhost`
- **Table ACL**: Get and Set Table ACL (`{table}?comp=acl`) store up to five stored access policies
  as `SignedIdentifiers` XML on the table; a sixth policy, or a permission outside `raud`, is
  rejected with `400 InvalidXmlDocument`. A service SAS that names a policy (`si`) takes its
  permissions, start and expiry from it only with `parity-overrides.strict-storage-access` (see
  [Access checks](#access-checks))
- **Service properties**: `restype=service&comp=properties` returns a static
  `<StorageServiceProperties>` document (logging and metrics disabled); Set is accepted as a no-op

## Endpoint

```
http://127.0.0.1:4577/{account}-table/Tables                                   # table operations
http://127.0.0.1:4577/{account}-table/{table}(PartitionKey='p',RowKey='r')     # entity operations
http://127.0.0.1:4577/{account}-table/{table}?comp=acl                         # table ACL
http://127.0.0.1:4577/{account}-table/$batch                                   # batch transactions
```

## Quickstart

=== "Python"

    ```python
    from azure.data.tables import TableServiceClient

    conn = ("DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;"
            "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;"
            "TableEndpoint=http://127.0.0.1:4577/devstoreaccount1-table;")
    svc = TableServiceClient.from_connection_string(conn)
    table = svc.create_table("people")
    table.upsert_entity({"PartitionKey": "team", "RowKey": "alice", "role": "eng"})
    for e in table.query_entities("PartitionKey eq 'team'"):
        print(e["RowKey"], e["role"])
    ```

The well-known Azurite development key (`Eby8vdM0…`) is accepted; any account name works.

## Configuration

```yaml
floci-az:
  services:
    table:
      enabled: true
  storage:
    services:
      table:
        # mode: persistent     # override the global storage.mode for table only
        flush-interval-ms: 5000
```

| Property | Env var | Default | Description |
|---|---|---|---|
| `enabled` | `FLOCI_AZ_SERVICES_TABLE_ENABLED` | `true` | Enables the Table Storage service |
| `storage.services.table.mode` | `FLOCI_AZ_STORAGE_SERVICES_TABLE_MODE` | *(inherits `storage.mode`)* | Per-service backend override (`memory` / `persistent` / `hybrid` / `wal`) |
| `storage.services.table.flush-interval-ms` | `FLOCI_AZ_STORAGE_SERVICES_TABLE_FLUSH_INTERVAL_MS` | `5000` | Background flush-to-disk interval for the `hybrid` mode only; ignored by `memory` / `persistent` / `wal` (`wal` compacts on `storage.wal.compaction-interval-ms` instead) |

## Access checks

By default the Table service serves any request: one with no credential, or with a SAS or Bearer token it does
not check, is answered like one signed with the account key. With `parity-overrides.strict-storage-access` (on
from `parity: strict`) every request needs a credential the service accepts before the operation runs:

| Credential | With `parity-overrides.strict-storage-access` |
|---|---|
| Shared Key, Shared Key Lite | Accepted when one of the account's current keys signed it, else `403 AuthenticationFailed` |
| Account SAS | Has permissions (`sp`) and an expiry (`se`) and is signed by a current account key, else `403 AuthenticationFailed`. `ss` must include `t` (else `403 AuthorizationServiceMismatch`) and `srt` the level the request reaches: `s` for service properties, `c` for Query Tables, Create Table and Delete Table, `o` for entities and `$batch` (else `403 AuthorizationResourceTypeMismatch`). Its permissions (`sp`) must grant the operation, else `403 AuthorizationPermissionMismatch`; see below |
| Table service SAS | Reaches only the entities of the table its `tn` names (any case), else `403 AuthorizationFailure`; the service, Query Tables, Create and Delete Table and the ACL are always `403 AuthorizationFailure`. Its signature, and its time window with any stored access policy applied, are checked, else `403 AuthenticationFailed`; a policy the table no longer holds revokes it. The operation needs its permission, else `403 AuthorizationPermissionMismatch` |
| Bearer token | Accepted when the emulator's Entra issued it, it is in its lifetime and its audience is `https://storage.azure.com` or `https://{account}.table.{suffix}`, where the suffix is that of the cloud the request addresses (`floci-az.cloud.default` unless the request host is another cloud's storage host): `core.windows.net`, `core.usgovcloudapi.net` or `core.chinacloudapi.cn`, else `401 InvalidAuthenticationInfo` with the `WWW-Authenticate` Bearer challenge ([its value](blob.md#bearer-challenge)). Role assignments are not checked |
| None (anonymous) | `401 NoAuthenticationInformation` with the Bearer `WWW-Authenticate` challenge, as Azure answers it (live probe, 2026-12-13): tables have no public access |

A table service SAS is signed over `sp`, `st`, `se`, `/table/{account}/{table}`, `si`, `sip`, `spr`, `sv`, `spk`,
`srk`, `epk` and `erk`, with the table name in lower case. That layout is the one from SAS version 2015-04-05; the
string-to-sign follows the SAS's own `sv`: from 2012-02-12 the resource is `/{account}/{table}` with no `sip` or
`spr`, from 2015-02-21 it is `/table/{account}/{table}`, and from 2015-04-05 `sip` and `spr` follow `si`. An older
`sv`, or one that is not a date, gets `403 AuthenticationFailed`.

A table service SAS grants query `r`, insert `a`, update and merge `u` (with `If-Match`) and delete `d`; one whose
`sp` has any other letter gets `403 AuthenticationFailed` (live probe, 2026-12-13). A replace
or merge without `If-Match` is an upsert that may create the entity, so it needs both `a` and `u`. A SAS can set a
key range: entities are ordered by PartitionKey, then RowKey, and the range runs from (`spk`, `srk`) to (`epk`,
`erk`), both ends inclusive. A missing start or end leaves that side open. Azure requires `spk` with `srk` and
`epk` with `erk`; a SAS that breaks this gets `403 AuthenticationFailed` for every operation. The answers below
were probed against Azure on 2026-12-13 unless noted. On a table that does not exist, every entity operation
answers `404 TableNotFound` before the range is looked at, whether its keys are inside the range or not. On a
table that exists, a point read (Get Entity) of keys outside the range answers exactly as a read of an entity that
does not exist: `404 ResourceNotFound`, with the same headers and body. An insert, update, merge, upsert or delete
outside the range gets `403 AuthorizationFailure`. Insert Entity takes its keys from the body. An update, merge
or upsert takes them from the path, ignores any keys the body names and keeps the entity at the path's keys, so a
body naming keys outside the range does not refuse a write whose path is inside it, and a body naming keys inside
it does not let in a write whose path is outside. This holds alone and in a `$batch`, with or without a key range.
A query returns only the entities inside the range that match its
filter. In a `$batch`, an operation outside the range fails the changeset: the batch answers `202`, the failed
operation `403 AuthorizationFailure` with its index before the message (`0:This request is not authorized...`),
and nothing in the changeset is applied.

An account SAS needs the permission Azure's account SAS table gives each operation: Get Table Service Properties
`r`, Set Table Service Properties `w`, Query Tables `l`, Create Table `c` or `w`, Delete Table `d`, and for
entities the same letters as a table service SAS (query `r`, insert `a`, update and merge `u`, delete `d`, upserts
`a` and `u`). No account SAS reaches Get or Set Table ACL, whatever it grants: Microsoft Learn's pages for both
authorize them with Microsoft Entra ID or Shared Key only, and Azure's account SAS table has no row for them, so a
signed account SAS gets `403 AuthorizationFailure` there, and so does a table SAS (live probe, 2026-12-13). On
`/Tables` itself, naming no table, Azure answers `PUT`, `PATCH`, `MERGE` and `DELETE` with `405 MethodNotAllowed` and
`HEAD` with `501`, for a key and an account SAS alike (live probe, 2026-12-13; [captures](#live-captures)),
and floci-az does the same with or
without strict storage access; an account SAS needs only `ss=t` and `srt=c` to get that far. A `/Tables('name')`
method floci-az does not route gets `403 AuthorizationFailure` under an account SAS and `501 NotImplemented` with a
key. A
`$batch` needs no permission of its own, only `ss=t` and `srt=o`; each of its operations needs its own permission. Query Tables needs `srt=c` because that is the level Azure's operation table (and Azurite)
gives it, even though the `srt` description on the same Microsoft Learn page lists table listing as a service-level
API; an account SAS with only `srt=s` gets `403 AuthorizationResourceTypeMismatch`. An account SAS that starts in the future or has expired is refused with
`403 AuthenticationFailed`.

A `$batch` is checked once with its own credential. Under a SAS each operation in the change set also needs its
permission, and under a service SAS its table and its keys in range too; a refused operation fails the change set
as any failed operation does, with nothing applied. The keys checked are the ones the operation acts on: the body
keys of an insert, and the path keys of a delete, update or merge, whatever keys the body names, as described
above. Each operation's request target is percent-decoded once, as the path of a request outside a batch is, and
its parentheses are read as an OData key tuple: each key literal runs to its closing quote, with a doubled quote
read as one, so a key may hold a comma, a quote or text such as `RowKey=`. An update, merge or delete in a
`$batch` never falls back to the body's keys (live probe, 2026-12-14): one whose target has no key tuple
(`/table` or `/table()`) gets `405 MethodNotAllowed`, and one whose tuple does not name both keys gets
`400 InvalidInput` ("The number of keys specified in the URI does not match number of key properties for the
resource '{account}.{table}'."). Either fails the change set, with nothing applied. A batch insert is a `POST`.

A SAS of either kind signed for HTTPS only (`spr=https`) is refused over plain HTTP with
`403 AuthorizationProtocolMismatch`; a request that a TLS-terminating proxy forwards with `X-Forwarded-Proto: https`
counts as HTTPS. `spr` takes `https` or `https,http` (the default), the only values Learn permits; any other
value, `http` included, gets `403 AuthenticationFailed` (live probe, 2026-12-13). The signed IP range (`sip`) is not checked: Docker's port forwarding hides the client's address.

## Request bodies

Sizes and answers are Azure's (live probe, 2026-12-27) unless stated otherwise. A body of exactly the limit is
accepted, and one byte more is refused with `413 RequestBodyTooLarge`:

| Operation | Largest body |
|---|---|
| Set Table ACL | 10,000 bytes |
| Create Table, Insert Entity | 4,194,304 bytes (4 MiB) |
| Update, Merge and upsert | 4,194,304 bytes (4 MiB); not probed |

The emulator puts no limit on a `$batch` body.

Bodies that are refused with `400`:

| Body | Create Table | Insert Entity | Update, Merge, upsert |
|---|---|---|---|
| Missing, broken JSON, `null` or an array | `InvalidInput` (1) | `InvalidInput` (1) | `InvalidInput` (1) |
| Anything after the JSON object | `InvalidInput` (1) | `InvalidInput` (1) | accepted; not probed |
| `{}` | `PropertiesNeedValue` | `PropertiesNeedValue` | accepted, `204` |
| `TableName` null | `PropertiesNeedValue` | | |
| `TableName` empty, or a property other than `TableName` | `InvalidInput` (2) | | |
| `PartitionKey` or `RowKey` not a string | | `InvalidInput` (2); probed with a number as `PartitionKey` | ignored, the path's keys apply; not probed |

The messages are (1) "An error occurred while processing this request.", (2) "One of the request inputs is not valid."
and, for `PropertiesNeedValue`, "The values are not specified for all properties in the entity." Create Table accepts
and ignores `odata.type` and other OData annotations (probed with `odata.type`). An insert that has properties but
lacks a key gets `400 PropertiesNeedValue` with a message of the emulator's own; Azure's answer has not been probed.

## Intentional deviations

- **A storage account deleted through ARM refuses writes**, normally with `404 ResourceNotFound`, until it is created
  again or the state is reset; see [ARM](arm.md).
- **A Create Table body whose `TableName` is not a string answers `400 InvalidInput`**; Azure answers a number there
  with `500 InternalError`.
- **A malformed entity inside a `$batch` is not refused as malformed**: it is treated as an entity without properties.
- **Shared Key signatures are verified only with `parity-overrides.strict-storage-keys` or
  `parity-overrides.strict-storage-access`**, as are account SAS signatures; see
  [Account keys](blob.md#account-keys) and [Access checks](#access-checks).
- **The `$filter` grammar is a practical subset**: equality, numeric comparison, and basic
  boolean composition are supported; full OData functions (`substringof`, `startswith`, datetime
  arithmetic) are not.
- **SAS checks need a switch**: by default a SAS's permissions are not checked and a service SAS's
  signature is not verified; its start and expiry time are checked with
  `parity-overrides.strict-storage-keys`. `parity-overrides.strict-storage-access` checks all of
  them, with the gaps listed under [Access checks](#access-checks).

## Live captures

These are raw exchanges with Azure for the `/Tables` answers above, which differ from Azurite. They were
recorded on 2026-12-17 (UTC) against a StorageV2, Standard_LRS account in northeurope with
`x-ms-version: 2025-11-05`. The account name is replaced with `myaccount`, and every SAS `sig` and Shared Key
signature with `REDACTED`. The two Query Tables controls must succeed, so a refusal after them cannot come
from a bad signature.

### Methods on `/Tables`

??? note "Control: Query Tables (Shared Key)"

    ```http
    GET https://myaccount.table.core.windows.net/Tables
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:47 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Cache-Control: no-cache
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: bdad460e-2002-0060-3f82-8e0d32000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:46 GMT

    {"value":[]}
    ```

??? note "Control: Query Tables (account SAS)"

    ```http
    GET https://myaccount.table.core.windows.net/Tables?sv=2019-02-02&ss=t&srt=c&sp=rwdlacu&se=2026-12-18T01%3A55%3A47Z&sig=REDACTED
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:47 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx

    HTTP/1.1 200 OK
    Cache-Control: no-cache
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 552bad66-a002-0041-0482-8e2949000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:46 GMT

    {"value":[]}
    ```

??? note "PUT /Tables (Shared Key)"

    ```http
    PUT https://myaccount.table.core.windows.net/Tables
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:48 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: f22db5c2-1002-0036-5582-8efcdd000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:47 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:f22db5c2-1002-0036-5582-8efcdd000000\nTime:2026-12-17T23:55:47.6978560Z"}}}
    ```

??? note "PUT /Tables (account SAS, ss=t srt=c)"

    ```http
    PUT https://myaccount.table.core.windows.net/Tables?sv=2019-02-02&ss=t&srt=c&sp=rwdlacu&se=2026-12-18T01%3A55%3A47Z&sig=REDACTED
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:48 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Content-Length: 0

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 540f7785-1002-006b-5082-8ef659000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:47 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:540f7785-1002-006b-5082-8ef659000000\nTime:2026-12-17T23:55:47.9152980Z"}}}
    ```

??? note "PATCH /Tables (Shared Key)"

    ```http
    PATCH https://myaccount.table.core.windows.net/Tables
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:48 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: aa899f1c-9002-0028-5482-8e1005000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:47 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:aa899f1c-9002-0028-5482-8e1005000000\nTime:2026-12-17T23:55:48.1401652Z"}}}
    ```

??? note "PATCH /Tables (account SAS, ss=t srt=c)"

    ```http
    PATCH https://myaccount.table.core.windows.net/Tables?sv=2019-02-02&ss=t&srt=c&sp=rwdlacu&se=2026-12-18T01%3A55%3A47Z&sig=REDACTED
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:48 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Content-Length: 0

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: dfa2bc18-c002-001a-4c82-8e1072000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:47 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:dfa2bc18-c002-001a-4c82-8e1072000000\nTime:2026-12-17T23:55:48.3619664Z"}}}
    ```

??? note "MERGE /Tables (Shared Key)"

    ```http
    MERGE https://myaccount.table.core.windows.net/Tables
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:48 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: c64b84d8-c002-0057-2d82-8edf9e000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:47 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:c64b84d8-c002-0057-2d82-8edf9e000000\nTime:2026-12-17T23:55:48.5705498Z"}}}
    ```

??? note "MERGE /Tables (account SAS, ss=t srt=c)"

    ```http
    MERGE https://myaccount.table.core.windows.net/Tables?sv=2019-02-02&ss=t&srt=c&sp=rwdlacu&se=2026-12-18T01%3A55%3A47Z&sig=REDACTED
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:49 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Content-Length: 0

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 0500023e-2002-0002-1c82-8ecf15000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:47 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:0500023e-2002-0002-1c82-8ecf15000000\nTime:2026-12-17T23:55:48.7965907Z"}}}
    ```

??? note "DELETE /Tables (Shared Key)"

    ```http
    DELETE https://myaccount.table.core.windows.net/Tables
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:49 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: b1e0c99a-2002-005f-0282-8ec591000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:48 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:b1e0c99a-2002-005f-0282-8ec591000000\nTime:2026-12-17T23:55:49.0059981Z"}}}
    ```

??? note "DELETE /Tables (account SAS, ss=t srt=c)"

    ```http
    DELETE https://myaccount.table.core.windows.net/Tables?sv=2019-02-02&ss=t&srt=c&sp=rwdlacu&se=2026-12-18T01%3A55%3A47Z&sig=REDACTED
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:49 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx

    HTTP/1.1 405 Method Not Allowed
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 54277261-2002-0070-4182-8ec85a000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:48 GMT

    {"odata.error":{"code":"MethodNotAllowed","message":{"lang":"en-US","value":"The requested method is not allowed on the specified resource.\nRequestId:54277261-2002-0070-4182-8ec85a000000\nTime:2026-12-17T23:55:49.2266016Z"}}}
    ```

??? note "HEAD /Tables (Shared Key)"

    ```http
    HEAD https://myaccount.table.core.windows.net/Tables
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:49 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 501 Not Implemented
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 10113a87-0002-003a-6e82-8e6bd5000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:48 GMT
    ```

??? note "HEAD /Tables (account SAS, ss=t srt=c)"

    ```http
    HEAD https://myaccount.table.core.windows.net/Tables?sv=2019-02-02&ss=t&srt=c&sp=rwdlacu&se=2026-12-18T01%3A55%3A47Z&sig=REDACTED
    Host: myaccount.table.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:50 GMT
    Accept: application/json;odata=nometadata
    DataServiceVersion: 3.0;NetFx

    HTTP/1.1 501 Not Implemented
    Transfer-Encoding: chunked
    Content-Type: application/json;odata=nometadata;streaming=true;charset=utf-8
    Server: Windows-Azure-Table/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 7503a257-d002-004b-0982-8e8dfe000000
    x-ms-version: 2025-11-05
    X-Content-Type-Options: nosniff
    Date: Thu, 17 Dec 2026 23:55:48 GMT
    ```
