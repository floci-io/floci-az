# Blob Storage

Compatible with the `azure-storage-blob` SDKs (Java, Python, Node.js), focused Java
`azure-storage-file-datalake` SDK flows, the Azure CLI (`az storage blob`), and Azurite-style
connection strings. Speaks the Azure Storage Blob REST protocol with Shared Key authentication,
Blob XML responses, and the Data Lake Storage Gen2 DFS host alias.

> **HTTP-only: no Docker.** Data is held by the configured [storage backend](../configuration/storage.md)
> (`memory` by default; `persistent`, `hybrid`, or `wal` for durability).

---

## Features

- **Containers**: Create, Get properties, Delete, List (`?comp=list`); duplicate create returns
  `409 ContainerAlreadyExists`. A container `comp` the Blob service does not have is `400 InvalidQueryParameterValue`
  naming it, for any credential (live probe, 2026-12-13; [capture](#live-captures));
  `rename` and `undelete`, which it has, answer
  `501 NotImplemented`. List Containers reports each container's public access level as
  `<Properties><PublicAccess>blob|container</PublicAccess>`, left out for a private container, and each
  container's `LeaseStatus`/`LeaseState` (plus `LeaseDuration` while leased); Get Container Properties
  sends the same as `x-ms-lease-status`/`x-ms-lease-state`/`x-ms-lease-duration`. Delete Container
  answers `404 ContainerNotFound` for a missing container
- **Container metadata**: Create Container keeps its `x-ms-meta-*` headers. Set Container Metadata
  (`PUT ?restype=container&comp=metadata`) replaces all of the container's metadata (no headers clears it) and
  gives the container a new ETag and Last-Modified. Get Container Metadata (`GET`/`HEAD`, same query) and Get
  Container Properties return it as `x-ms-meta-*`, and List Containers with `include=metadata` as a `<Metadata>`
  element per container (left out without it). Names keep the case they were sent in. A name that is not a C#
  identifier (ASCII letters, digits and `_`, not starting with a digit) or that is sent twice is
  `400 InvalidMetadata`, an empty one `400 EmptyMetadataKey`, and more than 8 KiB of names and values
  `400 MetadataTooLarge`. Two headers whose names differ only in case reach the service as one, the last one sent.
  Set takes `If-Modified-Since` (`412 ConditionNotMet`) and ignores the other conditional headers, as Learn lists
  only that one for it. Neither operation needs a lease ID while the container is leased; one that is sent must
  match the active lease. Only the account owner (Shared Key, Bearer, or an account SAS with `srt=c` and `w` for
  Set, `r` for Get) may call them; a service or user delegation SAS gets `403 AuthorizationFailure`. The ARM
  container's `properties.metadata` is the same metadata: a PUT or PATCH with it replaces it, one without it leaves
  it. Data Lake filesystem properties (`x-ms-properties`) are stored apart from it
- **Container ACL**: Get and Set Container ACL (`?restype=container&comp=acl`) keep the public access
  level and up to five stored access policies. Set replaces both: no `x-ms-blob-public-access` header, or an
  empty or blank one, makes the container private, and an empty body removes every policy. On Set and on Create
  Container, a non-blank header value other than `blob` or `container` is `400 InvalidHeaderValue` with
  `HeaderName` and `HeaderValue`, and nothing changes. Azure answers `off` on Create Container this way
  ([azure-cli#13100](https://github.com/Azure/azure-cli/issues/13100)), and a live probe against Azure on
  2026-12-13 got the same `400` for `foo` on both operations and for `off` on Set. That probe also took an empty
  or blank value as private: Create Container answered `201` with no level, and Set answered `200` and cleared a
  `container` level. On an account whose `allowBlobPublicAccess` is `false` the header's presence is refused
  with `409 PublicAccessNotPermitted`, an empty or blank value included, after the value check (so `foo` there is
  still the `400`) and before the body is read (so an empty header or `container` with a malformed body is the
  `409` there, as the same probe showed); Set without the header answers `200`. A body that does not parse, more
  than five policies, a policy with a blank `Id`, or a permission letter outside `racwdxyltfmeopi` is
  `400 InvalidXmlDocument`. A Set that succeeds gives the container a new ETag and Last-Modified. Microsoft Learn
  authorizes both with Microsoft Entra ID or Shared Key only, so Shared Key and Bearer reach them and no SAS does,
  with or without `strict-storage-access`: an account SAS, even `ss=b srt=c sp=rwdl`, gets
  `403 AuthorizationPermissionMismatch` and a service or user delegation SAS `403 AuthorizationFailure`, as a live
  probe against Azure on 2026-12-13 answered
- **Lease Container**: `PUT ?restype=container&comp=lease` with `x-ms-lease-action`
  acquire (`x-ms-lease-duration` 15-60 or `-1` for infinite; without it `400 MissingRequiredHeader`), renew,
  change, release and break, with the same status codes and errors as Lease Blob except where noted below. A
  breaking lease refuses an acquire with another ID or none as `409 LeaseAlreadyPresent`, an acquire with its own
  ID as `409 LeaseIsBreakingAndCannotBeAcquired`, a renew with another ID as
  `409 LeaseIdMismatchWithLeaseOperation`, and a change as `409 LeaseIsBreakingAndCannotBeChanged`; a renew or a
  release where no lease is held, released or never taken, is `409 LeaseIdMismatchWithLeaseOperation` (live probe,
  2026-12-13, all of them). A second break with a
  shorter `x-ms-lease-break-period` brings the break forward, one with a longer period or none keeps the running
  break (live probe, 2026-12-13; Learn has no row for it), and a break on a broken lease answers `202`
  with `x-ms-lease-time: 0`. Only an account key, a Bearer token or an account SAS can lease a container, with or
  without `strict-storage-access`: the account SAS needs `ss=b`, `srt=c` and `w` (a break also takes `d` from
  version 2017-07-29; otherwise `403 AuthorizationPermissionMismatch`). That version is the request's
  `x-ms-version`, or the SAS's `sv` when the request sends none: a live probe against Azure on 2026-12-13 broke a
  lease with an `sv=2017-04-17` SAS at `x-ms-version` 2025-11-05 and refused an `sv=2022-11-02` SAS at 2017-04-17.
  A service or user delegation SAS gets
  `403 AuthorizationFailure` (live probe, 2026-12-13). While the lease is active (leased or breaking), Delete
  Container needs the lease ID: none gives `412 LeaseIdMissing`, another gives
  `412 LeaseIdMismatchWithContainerOperation`. Get Container Properties and Get/Set Container ACL go
  ahead without a lease ID; when one is sent it must match the active lease
  (`412 LeaseIdMismatchWithContainerOperation`, or `412 LeaseNotPresentWithContainerOperation` when
  there is none). A container lease and the leases of its blobs are independent. A Data Lake
  filesystem delete (`DELETE ?resource=filesystem`) sends no lease ID, so it gets `412 LeaseIdMissing`
  while the container's lease is active. Lease Container, Delete Container and Set Container ACL take `If-Modified-Since` and
  `If-Unmodified-Since`, compared with the container's Last-Modified to the second: a failed condition is
  `412 ConditionNotMet`, and a date that does not parse is ignored.
- **Blobs**: Put (upload), Get (download), Delete, List within a container; overwrite semantics
- **Block blobs**: staged block upload (`?comp=block`) followed by commit (`?comp=blocklist`) for
  large payloads, in addition to single-request `Put Blob`
- **Block blob access tiers**: Put Blob, Put Blob From URL, Copy Blob and Put Block List accept
  `Hot`, `Cool` and `Cold` via `x-ms-access-tier`; Set Blob Tier (`?comp=tier`) updates the tier
  without changing the content, ETag or last-modified time. Explicit tiers appear in List Blobs and
  Get Blob properties. When no tier was set, listings and Get Blob properties report the effective
  account tier as inferred. The default is `Hot`; an ARM storage account's `properties.accessTier`
  overrides it
- **Data Lake Storage Gen2 endpoint alias**: the `{account}.dfs.core.windows.net` host and the
  path-style address ([details](#data-lake-storage-gen2-dfs)) map to the Blob backend so ADLS SDK
  path clients can create, read, write, and delete paths through the same local data store
- **User delegation key vending**: `POST ?restype=service&comp=userdelegationkey` returns
  Azure-shaped XML for SDK-generated user delegation SAS flows
- **User delegation SAS enforcement**: validates SDK-generated user delegation SAS signatures,
  expiry, signed key validity, permissions, and container/blob/directory resource scope for Blob
  and ADLS path operations
- **SAS times**: start and expiry times (`st`, `se`, `skt`, `ske`) take an ISO 8601 time with its offset
  (`2026-12-31T08:00:00Z`) or a date alone (`2026-12-31`), which is read as midnight UTC
- **ADLS Gen2 / Hadoop ABFS 3.3.4 path operations** - supports the DFS wire shapes used by
  `org.apache.hadoop:hadoop-azure:3.3.4`: conditional file/directory create, path status and
  properties, append/flush, recursive delete, file/directory rename, POSIX owner/group/permission/ACL
  metadata, `checkAccess`, and the ADLS Path Lease POST API. Hadoop's default conditional-create
  overwrite flow (`409` -> status/ETag -> `If-Match`) is modeled explicitly. Access-control
  operations require an HNS-enabled account. Accounts listed in `hierarchical-namespace-accounts`
  have HNS enabled by default; ARM-created accounts can also enable it with
  `properties.isHnsEnabled: true`. Other custom account names use a flat namespace by default.
  As in Azure, HNS is fixed when the account is created: a later PUT that sends a different
  `isHnsEnabled` value returns `400 AccountPropertyCannotBeUpdated`, while a PUT that omits the
  property keeps the current setting.
- **ADLS filesystem operations** - create/delete a filesystem and get/set filesystem properties via
  `?resource=filesystem`. Root `getAccessControl` is supported so Hadoop can auto-detect HNS and
  resolve `getFileStatus("/")` without forcing `fs.azure.account.hns.enabled=true`. Deleting a
  filesystem removes what Delete Container removes, blob snapshots included.
- **ADLS rename source** - the `x-ms-rename-source` header (`/{filesystem}/{path}`, with an optional query)
  must percent-decode and name a filesystem and a path, else the rename is `400 InvalidSourceUri`.
- **ADLS Path - List** - supports Java DataLake SDK `listPaths` and Hadoop `listStatus`, including
  recursive/non-recursive listing, directory filters, exact-file singleton results, server pagination,
  and Hadoop 3.3.4's Base64 HNS `startFrom` continuation token. Each file and explicit directory carries
  `creationTime` as Azure sends it: a Windows file time (100-nanosecond ticks since 1601-01-01 UTC) in a
  string. Implicit directories, which have no stored object, omit it.
- **ADLS AppendBlob mode** - recognizes Hadoop's `blobType=AppendBlob` create mode and enforces
  sequential append positions, including append requests carrying `flush=true` / `close=true`.
- **Range download**: `Range: bytes=…` returns `206 Partial Content`
- **Conditional download**: `If-Match` / `If-None-Match` honored; a stale ETag is rejected
- **Conditional writes**: Put Blob, Put Block List, Set Blob Metadata, Set Blob Properties and Delete Blob honor
  `If-Match`, `If-None-Match`, `If-Modified-Since` and `If-Unmodified-Since`. A failed condition is
  `412 ConditionNotMet`, and a create-only write (`If-None-Match: *`) over an existing blob is
  `409 BlobAlreadyExists`, so an SDK upload with overwrite off fails whether or not it stages blocks. Dates are
  compared to `Last-Modified` at second precision, a blob that does not exist yet is not date-tested, and a date
  that does not parse is ignored (live probe, 2026-12-13)
- **ETags**: sent in the quoted `0x` hex form the Blob service uses (`"0x8DC1A2B3C4D5E6F"`). List
  Blobs reports each blob's ETag without the quotes, as Azure does (live probe, 2026-12-13). A container keeps the ETag and
  `Last-Modified` from Create Container until Set Container Metadata or Set Container ACL gives it new ones, so
  Get Container Properties and List Containers repeat them
- **Metadata**: `x-ms-meta-*` set on upload and returned on Get, round-tripped exactly
- **Blob index tags**: Get and Set Blob Tags (`?comp=tags`, including on a snapshot), `x-ms-tags` on
  Put Blob and Put Block List, and `x-ms-tag-count` on Get Blob and Get Blob Properties. Tag sets
  are validated (at most 10 tags, keys of 1 to 128 characters, values of up to 256, letters, digits,
  space and `+ - . / : = _`). Setting tags leaves the blob's ETag and Last-Modified unchanged
- **Find Blobs by Tags**: `GET ?comp=blobs&where=...` across the account and
  `GET /{container}?restype=container&comp=blobs&where=...` within one container, with `=`, `>`,
  `>=`, `<`, `<=`, `AND`, parentheses and `@container`, and `maxresults`/`marker` paging. Each result
  lists the blob's values for the tags the expression names. Snapshots are not indexed
- **Blob versioning**: once `isVersioningEnabled` is `true` on the account's `blobServices/default`
  ([ARM](arm.md)), Put Blob, Put Block List, Copy Blob, Set Blob Metadata and Snapshot Blob make a new version, named by
  `x-ms-version-id`, and keep the one before. Deleting a blob leaves its versions and no current one. `?versionid=`
  reads, copies, deletes, tiers or tags one version, and `include=versions` lists them, oldest first and the current one
  last with `IsCurrentVersion`. Turning versioning off keeps the versions there are and makes no new ones
- **Blob soft delete**: once `deleteRetentionPolicy` is enabled, on the account's `blobServices/default` ([ARM](arm.md))
  or with Set Blob Service Properties, a deleted blob, snapshot or version is kept for `days` (1 to 365). Every request
  finds it gone, except List Blobs with `include=deleted`, which gives its `Deleted`, `DeletedTime` and
  `RemainingRetentionDays`; add `snapshots` or `versions` to list those too. `PUT ?comp=undelete` restores a blob with
  all its soft-deleted snapshots and versions. Without versioning, Put Blob, Put Block List and Copy Blob leave the
  replaced state as a soft-deleted snapshot; with it, a deleted blob becomes a previous version, which is not
  soft-deleted. The end of the retention is set at the delete, so changing or disabling the policy does not move it.
  With `allowPermanentDelete`, `DELETE ?snapshot=` or `?versionid=` with `deletetype=permanent` removes a soft-deleted
  snapshot or version at once. A deleted container takes its soft-deleted blobs with it
- **Set Blob Properties**: `PUT ?comp=properties` replaces the blob's HTTP headers (`x-ms-blob-content-type`,
  `x-ms-blob-cache-control`, and the other `x-ms-blob-content-*` headers)
- **`x-ms-if-tags` conditions**: honored on Get Blob, Get Blob Properties, Put Blob, Append Block,
  Delete Blob, Get/Set Blob Metadata, Snapshot Blob and Get/Set Blob Tags (which also take `x-ms-blob-if-match` and
  `x-ms-blob-if-none-match`); the expression also accepts `OR` and `<>`
- **Copy Blob and Copy Blob From URL**: `PUT` with `x-ms-copy-source` (and `x-ms-requires-sync: true`
  for Copy Blob From URL) copies a blob, or a snapshot (`?snapshot=`) or version (`?versionid=`) of one, from any container or
  account in the emulator. The source may be a path-style URL, a host-style URL
  (`{account}.blob.{host}`) or a bare `/{account}/{container}/{blob}` path. Metadata is the source's,
  or the `x-ms-meta-*` headers when the request sends any; destination conditions and leases are
  enforced, and an existing destination must be of the source's blob type (`409 InvalidBlobType`).
  A new destination needs create permission and an existing one write permission, as for Put Blob. Tags
  are the request's `x-ms-tags`, never the source's, except that Copy Blob From URL with
  `x-ms-copy-source-tag-option: COPY` keeps the source's.
  A SAS on the source URL is checked as a direct read of the source with that SAS would be (live
  probe, 2026-12-14), and a failed check is `CannotVerifyCopySource` with the status the read got; a SAS outside its start
  and expiry times (`st`, `se`) is `403 CannotVerifyCopySource`. For the From URL operations (Copy Blob From URL,
  Put Blob From URL and Put Block From URL) the answer carries the source's message and, from `x-ms-version`
  2024-02-04, its status and error code, with or without `strict-storage-access` (see Access checks below);
  asynchronous Copy Blob keeps the Shared Key signature message with no source details. The `x-ms-source-if-match`,
  `-if-none-match`, `-if-modified-since` and `-if-unmodified-since` conditions are checked against the
  source (`412 SourceConditionNotMet`). Both answer `202` with `x-ms-copy-status: success`
- **Put Blob From URL and Put Block From URL**: `PUT` with `x-ms-copy-source` and
  `x-ms-blob-type: BlockBlob` writes a block blob holding the source's bytes, and `?comp=block` with
  `x-ms-copy-source` stages the source, or its `x-ms-source-range`, as a block. Sources are found, SAS-checked
  and conditioned as for Copy Blob; a missing source is `404 CannotVerifyCopySource`, a range starting past
  the source's end is `416 CannotVerifyCopySource`, a malformed range or a request body is
  `400 InvalidHeaderValue`, and an `x-ms-source-content-md5` that does not match is `400 Md5Mismatch`.
  A source written with a customer-provided key is read only with that key in `x-ms-source-encryption-key`
  (and its `-sha256`); a missing or different key is `409 CannotVerifyCopySource`.
  Put Blob From URL keeps Put Blob's destination rules (conditions, leases, `If-None-Match: *`); its content
  properties are the source's unless `x-ms-copy-source-blob-properties: false`, an `x-ms-blob-*` header
  sets its own property either way, request metadata replaces the source's, and tags are the request's or,
  with `x-ms-copy-source-tag-option: COPY`, the source's (`400` when both are sent). Both answer `201`
  with the copied bytes' `Content-MD5`
- **Blob Batch**: `POST /{container}?restype=container&comp=batch` over one container, or
  `POST /?restype=service&comp=batch` over the account, deletes a set of blobs in one request. The batch
  answers `202` with a `multipart/mixed` body in which every sub-request part echoes its `Content-ID`
  and carries that object's own status, headers (`x-ms-request-id`, `x-ms-version`, `Date`) and error body, so
  a missing blob is that part's `404 BlobNotFound` and fails nothing else. Batch-level validation errors, except a missing
  `Content-Type`, also use a single error part without a `Content-ID`; a missing `Content-Type` is a direct
  `400`. A sub-request's own headers and query are the operation's: `If-Match`, `x-ms-if-tags`,
  `x-ms-delete-snapshots` (a blob with snapshots needs it, as a plain delete does) and `?snapshot=`.
  The batch's SAS authorizes each delete, so a container SAS without `d` fails
  every part with `403 AuthorizationPermissionMismatch` while the batch itself stays `202`. With
  `strict-storage-access` the batch's SAS also needs `w`, else the whole batch is refused before any part runs
  ([Access checks](#access-checks)). Delete Blob is the
  only sub-request operation: batched Set Blob Tier and Set Blob Expiry are not implemented, so a batch of them carries
  a single `501 NotImplemented` error part instead of per-object successes that change nothing. At most 256 sub-requests,
  each addressed inside the batch's container (or account) in the endpoint's own form: the target names the
  account (`/{account}/{container}/{blob}`) on the path-addressed endpoint and drops it (`/{container}/{blob}`)
  on the host-addressed one, which is what the SDKs derive from each blob URL. An invalid boundary, a
  sub-request addressed elsewhere, and an over-long batch are rejected whole with a Storage error part:
  `InvalidHeaderValue`, `InvalidInput` or `ExceedsMaxBatchRequestCount`. So is a body over 4 MiB, whose part is
  `413 RequestBodyTooLarge` ([Request body limits](#request-body-limits))
- **ARM containers and queues**: `.../blobServices/default/containers/{name}` and
  `.../queueServices/default/queues/{name}` answer from the data plane's own containers and queues, so a
  container or queue made on either plane is read on the other, and an ARM delete removes it with its blobs or
  messages. A missing one is `404` (`ContainerNotFound` / `QueueNotFound`, the Storage service's codes; Azure's
  ARM spec records no code for it). Statuses follow the spec: a container delete is `200`, or `204` when there
  was none; a queue create is `200` and a queue delete `204`. An ARM delete of a container whose lease is active
  is `409 LeaseIdMissing` and keeps the container ([ARM](arm.md))
- **ARM management policy and blob service properties**: `.../managementPolicies/default` keeps the
  lifecycle `policy` as sent, with a generated `lastModifiedTime`; its `PUT` and `GET` answer `200`, a `GET`
  before one is set answers `404`, and a `DELETE` answers `200`, or `204` when there was none.
  `.../blobServices/default` keeps the `properties` of its last `PUT` (versioning and delete retention, which take
  effect, CORS and the rest), which replace the ones set before; until one is set its `GET` answers empty `properties`. Both go
  with the account when it is deleted. The rules are stored, not run: no blob is tiered or deleted by a policy
- **Blob service properties (data plane)**: Set Blob Service Properties keeps the `<DeleteRetentionPolicy>`, which is
  the ARM setting too: the last one set takes effect, but ARM's `GET` keeps answering what ARM was sent. `Days` out of
  1 to 365 and a flag that is not `true` or `false` are `400 InvalidXmlNodeValue`; a missing `Enabled` and an unknown,
  repeated or misplaced field are `400 InvalidXmlDocument`. It also keeps the `<Cors>` rules per account, and
  Get Blob Service Properties returns them after `<MinuteMetrics>`, in the order sent; with no rules it returns an empty
  `<Cors/>`. A Set without `<Cors>` keeps the rules already stored, an empty `<Cors/>` clears them, a Set with
  an empty body is accepted (`202`) and changes nothing. A refused Set stores nothing. As on Azure, an unknown
  or misplaced element, a second `<Cors>`, a rule with a missing, repeated or nested field, and a sixth rule are
  `400 InvalidXmlDocument`; an empty `AllowedOrigins`, an unknown method and a `MaxAgeInSeconds` that is not an
  integer are `400 InvalidXmlNodeValue`. Origins and headers are otherwise kept as sent, and the content of the
  other sections is not checked. Deleting the storage account removes its rules and its policy.
  These rules are separate from the ARM `blobServices/default` `properties.cors`: setting one
  does not change the other. The rules are stored, not enforced: every
  origin is still allowed, because the Quarkus CORS filter (`quarkus.http.cors` in `application.yml`) answers
  browser preflights before the blob handler runs. The other sections (logging, metrics, static website and the
  rest) are still fixed. `/_floci/state/reset` clears the rules
- **Not-found semantics**: missing blob/container returns the Azure `404 BlobNotFound` /
  `ContainerNotFound` XML error shape

## Endpoint

```
http://127.0.0.1:4577/{account}/{container}                  # container operations
http://127.0.0.1:4577/{account}/{container}/{blob}           # blob operations
http://127.0.0.1:4577/{account}/{filesystem}?resource=filesystem&recursive=true  # ADLS listPaths
http://127.0.0.1:4577/{filesystem}?resource=filesystem&recursive=true  # ADLS listPaths, Host: {account}.dfs.core.windows.net
```

The account also answers at the host-style address `{account}.blob.core.windows.net` (and the Data
Lake Gen2 alias `{account}.dfs.core.windows.net`, which maps to the same blob backend) when the
`Host` header is set, matching how the SDKs address storage endpoints. When TLS is enabled
(`floci-az.tls.enabled=true`), the generated server certificate covers `*.blob.core.windows.net`
and `*.dfs.core.windows.net`, and ARM `primaryEndpoints` advertises `https://` URLs.

ARM storage accounts are kept in the `arm-storage` store, which follows the global storage mode, so under
`persistent` or `hybrid` an account survives a restart with its data, its tags and its `isHnsEnabled`
setting. ARM ids are case-insensitive: a `PUT` that differs from the account's id only in case updates that
account, and responses keep the casing of its first `PUT`. An account name is owned by one account across every
subscription, resource group and cloud until that account is deleted; `checkNameAvailability` answers from that
ownership. Deleting an account deletes its containers, queues and tables with all their data; the ARM record goes
last, so a delete that fails partway can be retried. Writes to a deleted account are refused, normally with
`404 ResourceNotFound`, until a `PUT` creates it again or the state is reset (see [ARM](arm.md)).

### Data Lake Storage Gen2 (DFS)

ADLS Gen2 operations answer on a Data Lake (DFS) host and on the path-style address of the Blob API.

The Data Lake Gen2 (DFS) and Blob APIs share URL shapes, so floci-az tells them apart by the host, as
Azure does: a host whose second label is `dfs` selects the DFS API. Any `{account}.dfs.{host}` works, so
a Data Lake SDK client needs no header rewriting when pointed at the built-in wildcard domain, which
resolves to floci-az:

```
http://{account}.dfs.localhost.floci.io:4577/{filesystem}                    # ADLS filesystem
http://{account}.dfs.localhost.floci.io:4577/{filesystem}/{path}             # ADLS path
```

On the path-style address one host serves both APIs, so the request decides:

```
http://127.0.0.1:4577/{account}/{filesystem}                 # ADLS filesystem
http://127.0.0.1:4577/{account}/{filesystem}/{path}          # ADLS path
```

A request gets the DFS API when it has a shape only that API has:

- `resource=filesystem`, and `resource=file` or `resource=directory` on a create
- one of the ADLS values of `action`, such as `append`, `flush` or `getAccessControl`
- `x-ms-rename-source` on a `PUT`
- `recursive` on a `DELETE`
- `x-ms-lease-action` on a `POST`

Any other request gets the Blob API, and so does one that also carries something only the Blob API has: `comp`,
`restype`, `snapshot`, `versionid`, `x-ms-blob-type` or `x-ms-delete-snapshots`. A plain `GET`, `HEAD` or `DELETE` of
a path therefore works, with the Blob API's headers and errors: a missing path is `404 BlobNotFound`, not
`PathNotFound`. The Data Lake SDKs send most reads through their Blob client anyway. `x-ms-rename-source` starts at the
filesystem (`/{filesystem}/{path}`), without the account, as the SDKs send it.

A path whose first segment is `messages` is the exception: a plain request to
`/{account}/{filesystem}/messages` is a Queue request, and a plain `DELETE` of it clears the queue named like the
filesystem. Use a DFS host for such paths.

ARM storage account responses include both `blob` and `dfs` primary endpoints so Data Lake SDK
clients can discover the Gen2 endpoint shape.

## Quickstart

=== "Python"

    ```python
    from azure.storage.blob import BlobServiceClient

    conn = ("DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;"
            "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;"
            "BlobEndpoint=http://127.0.0.1:4577/devstoreaccount1;")
    svc = BlobServiceClient.from_connection_string(conn)
    container = svc.create_container("my-container")
    container.upload_blob("hello.txt", b"hello world")
    print(container.download_blob("hello.txt").readall())
    ```

=== "Azure CLI"

    ```bash
    az storage container create --name my-container \
      --connection-string "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=...;BlobEndpoint=http://127.0.0.1:4577/devstoreaccount1;"
    ```

The well-known Azurite development key (`Eby8vdM0…`) is accepted; any account name works.

## Configuration

```yaml
floci-az:
  services:
    blob:
      enabled: true
      hierarchical-namespace-accounts: devstoreaccount1
  storage:
    services:
      blob:
        # mode: wal            # override the global storage.mode for blob only
        flush-interval-ms: 5000
```

| Property | Env var | Default | Description |
|---|---|---|---|
| `enabled` | `FLOCI_AZ_SERVICES_BLOB_ENABLED` | `true` | Enables the Blob Storage service |
| `hierarchical-namespace-accounts` | `FLOCI_AZ_SERVICES_BLOB_HIERARCHICAL_NAMESPACE_ACCOUNTS` | `devstoreaccount1` | Comma-separated account names with hierarchical namespace enabled |
| `storage.services.blob.mode` | `FLOCI_AZ_STORAGE_SERVICES_BLOB_MODE` | *(inherits `storage.mode`)* | Per-service backend override (`memory` / `persistent` / `hybrid` / `wal`) |
| `storage.services.blob.flush-interval-ms` | `FLOCI_AZ_STORAGE_SERVICES_BLOB_FLUSH_INTERVAL_MS` | `5000` | Background flush-to-disk interval for the `hybrid` mode only; ignored by `memory` / `persistent` / `wal` (`wal` compacts on `storage.wal.compaction-interval-ms` instead) |

## Account keys

Each storage account has two keys, as in Azure, shared by its Blob, Queue and Table services:

- `key1` is the account's entry under `floci-az.auth.storage-account-keys`, or the well-known development
  storage key when it has none, so clients that sign with either keep working.
- `key2` is 512 random bits.
- Both are created and stored the first time ARM `listKeys` or `regenerateKey` asks for them, which
  happens only for an account that exists: on a missing or deleted account both answer
  `404 ResourceNotFound`. Until then, a request to the account is checked against `key1` alone, and
  nothing is stored.
- ARM `listKeys` returns both, each with its `creationTime`. `regenerateKey` (`{"keyName":"key1"}` or
  `"key2"`) replaces the named key with 512 random bits, leaves the other one as it is, and answers with
  both. Deleting the account drops its keys.
- Keys are kept in the `storage-account-keys` store, which follows the global storage mode.

Requests signed with an account key are checked against the current keys:

| Credential | Default | With `parity-overrides.strict-storage-keys` |
|---|---|---|
| Blob service SAS, Blob user delegation SAS | Verified by the operations that check SAS permissions; the others check it only with `strict-storage-access` ([Access checks](#access-checks)) | As default |
| Blob account SAS | Verified by the operations that check SAS permissions | Verified on every operation |
| Shared Key and Shared Key Lite (Blob, Queue, Table) | Accepted; the key that signed is recorded | Verified; the request date must also be at most 15 minutes old |
| Queue and Table account SAS | Accepted; the key that signed is recorded | Verified |
| Queue and Table SAS start and expiry (`st`, `se`) | Not checked | A SAS outside them is refused |

`parity-overrides.strict-storage-access` refuses all of these on its own as well: a Shared Key or account SAS
that no current key signed, and a Queue or Table SAS outside its start and expiry. Only the 15-minute Shared Key
date check stays with `strict-storage-keys`.

A request that fails is answered `403 AuthenticationFailed`, with the request id and time in the
message, and (Blob and Queue) an `AuthenticationErrorDetail` that names the string the emulator signed.
The account is the one the URL addresses: a header that names another account fails. For path-style
URLs the account name appears twice in the canonicalized resource (`/devstoreaccount1/devstoreaccount1/...`),
as for the Azure storage emulators. Queue and Table service SAS are verified only with
`parity-overrides.strict-storage-access` (Access checks in [Queue](queue.md#access-checks) and
[Table](table.md#access-checks)).

## Access checks

By default the Blob service serves any request: one with no credential, or with a Bearer token it does
not check, is answered like one signed with the account key. With `parity-overrides.strict-storage-access`
(on from `parity: strict`) every request needs a credential the service accepts before the operation
runs:

| Credential | With `parity-overrides.strict-storage-access` |
|---|---|
| Shared Key, Shared Key Lite, account SAS | Accepted when one of the account's current keys signed it, else `403 AuthenticationFailed`. An account SAS must also grant the Blob service (`ss`), the level (`srt`) and the operation's permission (`sp`) as Azure's account SAS table lists it, else `403 AuthorizationServiceMismatch`, `AuthorizationResourceTypeMismatch` or `AuthorizationPermissionMismatch` |
| Service SAS, user delegation SAS | Its signature is checked on every operation, not only those that check SAS permissions, else `403 AuthenticationFailed`. A service SAS on the service itself (no container), or on a container's creation, deletion, lease, properties or metadata, is `403 AuthorizationFailure` |
| Bearer token | Accepted when the emulator's Entra issued it, it is in its lifetime and its audience is `https://storage.azure.com`, `https://{account}.blob.{suffix}` or `https://{account}.dfs.{suffix}`, where the suffix is that of the cloud the request addresses (`floci-az.cloud.default` unless the request host is another cloud's storage host): `core.windows.net`, `core.usgovcloudapi.net` or `core.chinacloudapi.cn`, else `401 InvalidAuthenticationInfo` carrying the `WWW-Authenticate: Bearer` challenge. Role assignments are not checked |
| None (anonymous) | Allowed only for `GET`/`HEAD` the container's public access level allows, else `401 NoAuthenticationInformation` carrying the `WWW-Authenticate: Bearer` challenge. When the account's `allowBlobPublicAccess` is `false` no level allows anything, and the refusal is the same `401` |

<a id="bearer-challenge"></a>The `WWW-Authenticate` challenge on these `401`s is
`Bearer authorization_uri={base URL}/{tenant}/oauth2/authorize resource_id=https://storage.azure.com`.
Azure names the cloud's login host in `authorization_uri`; floci-az names itself, so the base URL is the
one the request addressed. A host-style request (`{account}.blob...`, on any cloud's storage host) gets
the emulator's own base URL instead, because that storage host would route the sign-in back to storage.
The tenant is the request's, else
`floci-az.services.entra.default-tenant-id`. The Queue and Table services send the same challenge.

A SAS signed for HTTPS only (`spr=https`) is refused over plain HTTP with `403 AuthorizationProtocolMismatch`;
a request a TLS-terminating proxy forwards with `X-Forwarded-Proto: https` counts as HTTPS. `spr` takes `https`
or `https,http` (the default), the only values Learn permits; any other value, `http` included, gets
`403 AuthenticationFailed` (live probe of the Queue service, 2026-12-13, and of the Queue and Blob services, 2026-12-17;
[captures](#live-captures)). The check also covers the SAS a Data Lake rename's `x-ms-rename-source` carries (the rename
request's scheme) and a copy source's SAS (`403 CannotVerifyCopySource`; the scheme of the source URL, or of the
copy request when the source is a path) for Put Block From URL and asynchronous Copy Blob. A live probe on
2026-12-14, with source and destination in the same account (containers `src` and `dst`, one northeurope
account, so a cross-account copy was not probed), refused Put Block From URL with `403 CannotVerifyCopySource` and source error code
`AuthorizationProtocolMismatch`, while Put Blob From URL and Copy Blob From URL copied from an `http://` source
with an HTTPS-only SAS. Asynchronous Copy Blob was not probed and keeps the check. A copy source SAS whose `spr` is
not a permitted value is refused by every copy operation with source error code `AuthenticationFailed`, as a
direct read is (live probe, 2026-12-17, for Put Blob From URL, Put Block From URL and Copy Blob From URL, each
`403 CannotVerifyCopySource`; asynchronous Copy Blob was not probed).
A Blob Batch sub-request has the batch's scheme, and an
`X-Forwarded-Proto` inside a sub-request is not read.

A Blob Batch parent request with a SAS needs Write (`w`), as Learn's Blob Batch page lists it: a service or user
delegation SAS on the batch's container, or an account SAS for objects (`srt=o`) at either scope, else `403
AuthorizationPermissionMismatch` or `AuthorizationResourceTypeMismatch`. Each sub-request is still checked with
its own credential.

A container's public access level is the `x-ms-blob-public-access` header of Create Container or of the
latest Set Container ACL (`blob` or `container`, compared case-insensitively; no header, or an empty or blank
one, makes it private), or the
`properties.publicAccess` (`None`, `Blob`, `Container`) of the ARM container resource
(`Microsoft.Storage/storageAccounts/blobServices/containers`, PUT or PATCH). All of them write the same stored
level, so Get Container Properties, Get Container ACL, List Containers and the ARM container GET and list read
back what either plane set, whether or not the switch is on; only the refusals depend on the switch:

| Level | Anonymous `GET`/`HEAD` allowed |
|---|---|
| none (private) | nothing |
| `blob` | a blob's content and properties (no `comp`), its metadata (`comp=metadata`) and its committed block list (`comp=blocklist`, no `blocklisttype` or `committed`; Learn's Get Block List page lets an anonymous request return the committed list only); on the Data Lake host (`dfs`), also a path's status and access control (`action=getStatus`, `action=getAccessControl`, or no `action`), owner, group, permissions and ACL included, and the root path's `action=getStatus` and `action=getAccessControl`. `action=checkAccess` is refused at every level, and the root path's plain `HEAD` answers `400 InvalidUri` |
| `container` | as `blob`, plus the container's properties (without its `x-ms-meta-*` metadata) and List Blobs (not Get Container Metadata or the ACL); on the Data Lake host, also List Paths (`GET ?resource=filesystem`) and filesystem properties (`HEAD ?resource=filesystem`) |

Learn is silent on anonymous Data Lake requests. Public hierarchical-namespace accounts on Azure were probed on
2026-12-12, at both levels `blob` and `container`. `action=checkAccess` on a directory, a file and the root path was
refused with `401 NoAuthenticationInformation` at both levels. A path's status, plain `HEAD` and access control (ACL
included) and the root path's `getStatus` and `getAccessControl` were served at both levels. List Paths and the
filesystem `HEAD` were served at `container` and refused with `401` at `blob`; the filesystem `HEAD` returns
`x-ms-properties` to an anonymous caller, unlike Get Container Properties on the blob host, which omits
`x-ms-meta-*`. The root path's plain `HEAD` (`HEAD /{filesystem}/`) answered `400 InvalidUri` at both levels, and
floci-az answers the same ahead of authentication, so an authenticated request gets it too (only anonymous requests
were probed). A path's ACL has no effect
on these anonymous reads, as Learn's [known issues](https://learn.microsoft.com/en-us/azure/storage/blobs/data-lake-storage-known-issues)
page says of anonymous read access to a container.

An account that disallows public access refuses an anonymous request as a private container does, with
`401 NoAuthenticationInformation` and the `WWW-Authenticate: Bearer` challenge, on the blob and Data Lake hosts
alike. A live probe against Azure on 2026-12-13 got that answer: a container at level `blob`, then the account's
`allowBlobPublicAccess` set to `false`, and an anonymous `GET` of a blob in it answered `401`
`NoAuthenticationInformation` with the challenge, while Get Container ACL with a key still returned
`x-ms-blob-public-access: blob`.

An ARM storage account whose `properties.allowBlobPublicAccess` is `false` allows no public level: Create
Container or Set Container ACL with any `x-ms-blob-public-access` header that passes the value check (`blob`,
`container`, or an empty or blank value, which means private; a live probe against Azure on 2026-12-13 got this
`409` for `container` and for an empty or blank value), and an ARM container PUT or PATCH with `Blob` or `Container`, get `409 PublicAccessNotPermitted`,
whether or not the switch is on. With the switch an anonymous request to any of its
containers is refused with `401 NoAuthenticationInformation`, as above. Containers keep their stored level and serve it again once the
property is `true`. With `parity-overrides.strict-storage-access` an ARM account that leaves the property unset
counts as `false`, as Azure has defaulted it to `false` for new accounts since late 2023, and its ARM GET, list,
PUT and PATCH answer `allowBlobPublicAccess: false`. The stored account keeps the property unset, so turning the
switch off (or on) changes both planes at the next request or start, persisted accounts included, and a re-PUT
that leaves the property out makes it unset again. Without the switch an unset property allows public levels and
the ARM resource leaves it out. An account with no ARM resource (data plane only, such as `devstoreaccount1`)
allows public levels either way. Deleting the ARM account deletes its containers, queues and tables with their
blobs, messages and entities, with or without the switch, and allows public levels again for the name. Azure does
the same: probed on 2026-12-13, an account recreated under a deleted one's name is empty. This holds for an account
named like a data-plane-only account too: deleting an ARM account named `devstoreaccount1` removes that account's
containers, queues and tables.

With the switch, each sub-request of a Blob Batch is checked with its own credential: its own `Authorization`
header, signed over its own headers and path, or a SAS in its own URL. A sub-request with neither runs with the
batch's SAS, if it has one, and is refused otherwise. A copy source without a SAS is read anonymously when the
source container's public access level allows it. Otherwise the From URL operations (Put Blob From URL, Put Block
From URL and Copy Blob From URL, which is Copy Blob with `x-ms-requires-sync: true`) read it only with a Bearer
token for the source account in `x-ms-copy-source-authorization`, as Learn's pages for the three operations
require. The destination request's own Shared Key or Bearer token is not used for the source, even in the same
account. Without that header, or with an empty or blank one (a live probe against Azure on 2026-12-13 got the
same answer and body), the copy gets `401 CannotVerifyCopySource` with `x-ms-copy-source-status-code: 401`
and `x-ms-copy-source-error-code: NoAuthenticationInformation` (and in the error body, as the Storage spec's
`StorageError` carries them), the answer the Azure SDKs' live-recorded tests expect. The same `401` answers when
the source account's `allowBlobPublicAccess` is `false`, both for a private source container and for one that
kept a stored public level, since the account setting overrides that level: a live probe against Azure on
2026-12-13 got that `401` in both cases. A token that is sent but
refused gets `401 CannotVerifyCopySource` with source error code `InvalidAuthenticationInfo`, as the Java SDK's
live recording `OAuthCopySourceTests.blockBlobUploadFromURLSourceOauthFail` shows; a token for another account's
audience is answered the same way, which no recording covers. A `Bearer` header value that is not
`Bearer <token>` (extra space-separated parts) gets `400 CannotVerifyCopySource` with source status `400`, source
error code `InvalidAuthenticationInfo` and the message "Authentication information is not given in the correct
format", as the .NET SDK's live recording `SyncCopyFromUri_SourceBearerTokenFail` shows. `Bearer` with no token
gets the same `400` and message with no source error code: neither `x-ms-copy-source-error-code` nor a
`CopySourceErrorCode` element, as a live probe against Azure on 2026-12-13 showed for all three From URL
operations. A scheme other than `Bearer` gets `403 CannotVerifyCopySource` with source status `403` and the
message "Server failed to authenticate the request. Make sure the value of Authorization header is formed
correctly including the signature.", as the same live probe on 2026-12-13 showed on all three From URL
operations: `SharedKey` (for example `SharedKey account:abc`) with source error code `AuthenticationFailed`, and
`Basic`, `Negotiate` and `Digest` with no source error code. The scheme matches case-insensitively, and a scheme
outside those probed gets the `Basic` answer. A source URL that carries a SAS is read with that SAS, but Azure still looks at a non-blank
`x-ms-copy-source-authorization` beside it and refuses the From URL operations, once the SAS itself passes,
whatever the header holds (live probe, 2026-12-13): `Bearer` with a token, a valid one included, gets
`400 CannotVerifyCopySource` with source status `400`, source error code `InvalidAuthenticationInfo` and the
"Authentication information is not given in the correct format" message; `Bearer` with no token and `SharedKey`
get `400` with no source error code; any other scheme gets `403` with none. An empty or blank header is ignored
and the SAS copies. The messages of the last two were not captured, so floci-az sends the ones the same answers
carry without a SAS. A source SAS that fails its own checks gets that refusal whatever the header holds (a
failing SAS together with the header was not probed). A live probe on 2026-12-14 (Put Blob From URL, Put Block
From URL and Copy Blob From URL, a block blob source with a blob service SAS, source and destination in two
containers of one northeurope account; a cross-account copy was not probed) answered each source SAS refusal with
`403 CannotVerifyCopySource` and the message the source read got, at every version, and from 2024-02-04 on with
source status `403` and the source's error code, the same code and message a direct read with that SAS gets: an
expired SAS, one not yet valid (`st` in the future) and one with a bad signature get `AuthenticationFailed` and the
"Server failed to authenticate the request" signature message; a SAS without Read (`r`) gets
`AuthorizationPermissionMismatch` and "This request is not authorized to perform this operation using this
permission."; an HTTPS-only SAS on an `http://` source gets `AuthorizationProtocolMismatch` and the protocol message,
on Put Block From URL only. Asynchronous Copy Blob was not probed and keeps `403 CannotVerifyCopySource` with the
signature message and no source details. The copy-source status and error code, in the headers and as the
`CopySourceStatusCode`, `CopySourceErrorCode` and `CopySourceErrorMessage` elements, are sent from `x-ms-version`
2024-02-04 on, as Learn's [Copy API error response](https://learn.microsoft.com/en-us/rest/api/storageservices/status-and-error-codes2)
section dates them; a live probe against Azure on 2026-12-13 left them out at 2023-11-03, 2021-08-06 and
2020-10-02, with the same status and a body of only `Code` and `Message`. A request without `x-ms-version` is read
as the current version, as Shared Key reads it, and gets them.
Asynchronous Copy Blob takes no such header: it reads the source with
the destination request's Shared Key or Bearer token when both are in the same account, and otherwise gets
`403 CannotVerifyCopySource`. Azurite refuses Put Blob and Put Block From URL here with a 403 and allows Copy Blob
From URL.

Most operations check a SAS's permission where they run, with or without the switch. With the switch, an account
SAS is also checked for the operations that have no check of their own: Get Blob Service Properties needs `r`,
Set Blob Service Properties `w`, Lease Container and Lease Blob `w` (a break also takes `d` from version
2017-07-29, as Learn's account SAS footnote gives it, counting the request's `x-ms-version`, or the SAS's `sv` when
the request sends none; Lease Container is checked this way without the switch too), and a Data Lake rename
`c` or `w` together with `d`.

With the switch, a service or user delegation SAS never reaches a container's own operations. Learn's Create a
service SAS and Create a user delegation SAS pages give the same list: neither SAS can create, delete or lease a
container, or read or write its properties and metadata (Lease Container's own page names the account SAS as the
only SAS it takes), so Create, Delete and Get Container Properties, Lease Container, and the Data Lake filesystem
create, delete, get and set properties answer `403 AuthorizationFailure` whatever the SAS grants; a blob SAS
(`sr=b`) is refused there as well. Without the switch those operations take a container SAS that grants their
permission. Lease Container, container metadata and the container ACL refuse a service or user delegation SAS in
every mode. List Blobs, List Paths, Find Blobs by Tags and Blob Batch keep their own permission checks.
A service or user delegation SAS is also checked for two blob operations, following Azure's service SAS
permission table: Lease Blob needs `w`, except a break, which `w` or, from version 2017-07-29, `d` allows (the
request's `x-ms-version`, or the SAS's `sv` without one). A live probe on 2026-12-13 confirmed it for a blob and a
container SAS: `w` acquires and breaks, `r` gets `403 AuthorizationPermissionMismatch`, and `d` breaks at SAS version
2019-02-02 on a 2025-11-05 request. Data Lake Lease Path checks any SAS the same way,
account SAS included, with or without the switch, so an account SAS older than 2017-07-29 with only `d` cannot
break a path's lease on a request that sends no newer `x-ms-version`. A Data Lake rename needs Move
(`m`, SAS version 2020-02-10 or later) or Write (`w`) on the destination, and Move or Read and Delete (`r` and `d`)
on the source, so a container SAS of read, write and delete renames, as in Learn's `Move-AzDataLakeGen2Item`
example and Hadoop ABFS's tests. The source must carry its own SAS in its `x-ms-rename-source` value
(`/{filesystem}/{path}?{sas}`), as the Azure SDKs and Hadoop ABFS send it, and is checked with that SAS. A rename
whose request carries any SAS (account, service or user delegation) and whose source carries none gets
`403 AuthorizationPermissionMismatch` before anything moves, whatever the destination's SAS grants: a live probe
against Azure on 2026-12-13 got that for a bare source under a container SAS (`m`, `cwd`, `rw`, `racwdlm`), a
directory SAS, a blob SAS (`m`) and an account SAS (`srt=o`, `wd` or `cd`), and renamed once the source carried a
SAS of its own (a source SAS of `m` alone with a destination SAS of `m` alone was enough, at container, directory
and blob scope). A user delegation SAS follows the same rule, and a source whose query holds no SAS (such as
`?timeout=30`) counts as bare (live probe, 2026-12-13: with a user delegation SAS on the destination, a bare source
and `?timeout=30` got that `403`, and a user delegation SAS on the source renamed). A rename authorized by Shared Key or Bearer takes a bare source. A
SAS that is short of the permission gets
`403 AuthorizationPermissionMismatch`. A SAS that starts in the future or has expired gets `403 AuthenticationFailed`. Deleting a
blob version needs Delete Version (`x`), a `deletetype=permanent` Permanent Delete (`y`), and Undelete Blob Write (`w`)
on the container (`sr=c`, or `srt=c` in an account SAS), with or without the switch. Immutability policies (`i`) are not
modeled, so that letter is never needed.

The signed IP range (`sip`) is not checked: Docker's port forwarding hides the client's address.

A blob name's `.` and `..` segments, including ones behind a `%2F`-encoded slash, are resolved before the SAS is
checked, so a directory SAS covers the path the operation acts on. A name that climbs above its container is
`400 InvalidUri`.

The 403 codes follow Azurite where no live probe of Azure says otherwise (the account SAS on the container ACL
above gets Azure's `AuthorizationPermissionMismatch`, not Azurite's `AuthorizationFailure`). Shared Key date checks stay with
`strict-storage-keys` ([Account keys](#account-keys)). Queue and Table have checks of their own under the same switch
([Queue](queue.md#access-checks), [Table](table.md#access-checks)).

## Request body limits

The operations that take a document refuse one that is too large, at the sizes and with the codes a live probe against
Azure on 2026-12-27 got for a declared `Content-Length` (chunked bodies were not probed and get the same limits here).
The size is that of the whole body, markup and whitespace included. Blob content does not have these limits.
For Blob Batch the probe recorded the part's status, not its error code.

| Operation | Largest body, bytes | A larger one |
|---|---|---|
| Set Blob Service Properties | 51,200 | `413 RequestBodyTooLarge` |
| Set Container ACL | 10,000 | `413 RequestBodyTooLarge` |
| Get User Delegation Key | 300 | `413 RequestBodyTooLarge` |
| Set Blob Tags | 10,240 | `400 TagsTooLarge` |
| Put Block List | 12,800,000 | `413 RequestBodyTooLarge` |
| Blob Batch | 4,194,304 | `202` with one `413 RequestBodyTooLarge` part |

A block list of 50,000 entries is accepted, and one of more gets `400 BlockListTooLong`.

## Intentional deviations

- **Access tiers**: Archive and Smart tiers, archive rehydration and premium page blob tiers
  are not implemented. An upload requesting Archive now returns
  `501` instead of accepting and ignoring the tier. Tier behavior is not gated by `x-ms-version`.
- **Shared Key signatures are verified only with `parity-overrides.strict-storage-keys` or
  `parity-overrides.strict-storage-access`**: by default any well-formed `Authorization` header is honored, and
  floci-az only records which account key signed it. See [Account keys](#account-keys).
- **Anonymous requests are served by default**, private container or not. `parity-overrides.strict-storage-access`
  turns the [access checks](#access-checks) on. A refused anonymous request gets Azure's answer from service
  version 2019-12-12, `401 NoAuthenticationInformation` with the `WWW-Authenticate: Bearer` challenge, whatever
  its `x-ms-version`; older versions get `409` or `404` from Azure. Under an account whose
  `allowBlobPublicAccess` is `false` it gets the same `401`, as a live probe against Azure on 2026-12-13 did, although
  Learn's [Configure anonymous read access](https://learn.microsoft.com/azure/storage/blobs/anonymous-read-access-configure)
  page gives `403` (its page on preventing anonymous access says `401`). Azure's default for a new account (public
  access off) applies only with that switch and only to ARM accounts; otherwise unset means allowed.
- **ADLS large-operation behavior is simplified** - directory rename and recursive delete complete
  atomically in the local backend rather than reproducing Azure's server-side multi-request batching.
  Hadoop observes a completed operation with no continuation token, which is protocol-compatible for
  the caller. The full Azure source/destination lease-transfer and time-condition matrix is not modeled.
- **ADLS access control is metadata-compatible, not a full POSIX authorization engine** - owner,
  group, permissions and ACLs round-trip through the Hadoop/DFS wire protocol, and `checkAccess`
  validates path existence and request shape. It does not deny requests based on emulated POSIX ACLs;
  authentication/SAS authorization remains the emulator's access-control boundary.
- **ADLS close/event semantics are storage-only** - `close=true` is accepted and committed data is
  immediately visible, but Azure Event Grid/change-notification side effects are not emulated.
- **SAS enforcement supports shared-key service SAS and user delegation SAS.** Service SAS
  and account SAS signatures are checked against the account's current `key1` and `key2`
  ([Account keys](#account-keys)). The operations that check SAS permissions reject invalid signatures,
  including in dev mode, as well as expired tokens and operations outside the granted permissions; the others
  check them only with `strict-storage-access` ([Access checks](#access-checks)). An account SAS must also
  grant the Blob service (`ss`) and the level the request addresses (`srt`: `s` for the service,
  `c` for a container, `o` for a blob). This is separate from the permissive Shared Key
  `Authorization` header behavior above.
  Shared-key service SAS supports directory scope (`sr=d`). Directory service SAS requires
  `sdd` and version 2020-02-10 or later. SDK-generated user delegation SAS tokens
  for container (`sr=c`), blob (`sr=b`), blob snapshot (`sr=bs`), blob version (`sr=bv`) and ADLS directory (`sr=d`)
  resources are validated.
  A service SAS that names a stored access policy (`si`) takes its start, expiry and permissions from
  the container's policy ([Container ACL](#features)). It is refused when the container no longer holds
  that policy, so removing a policy revokes the SAS, and when the SAS repeats a field the policy sets.
  A user delegation SAS that names one gets `403 AuthorizationFailure`: Learn says stored access policies are not
  supported for a user delegation SAS, and the code is Azurite's.
  The signed protocol (`spr`) is checked only with `strict-storage-access` ([Access checks](#access-checks)),
  the signed IP range (`sip`) never.
  User delegation keys are protected by a process-local secret, so SAS
  tokens issued by a previous emulator process are invalid after restart.
- **Copies complete at once and stay inside the emulator.** Copy Blob reports `success` in its
  `202`, so there is no pending state to poll and Abort Copy Blob is not served. A source outside
  the emulator, `x-ms-source-if-tags`, `x-ms-content-crc64`, and Get Blob
  Properties' `x-ms-copy-*` fields are not modeled. Without `strict-storage-access` a source without a SAS
  is read like any other request; with it, see [Access checks](#access-checks). Append Block From URL (`?comp=appendblock` with
  `x-ms-copy-source`) answers `501`, as does a copy source with any `x-ms-blob-type` other than `BlockBlob`.
- **Blob snapshots are modeled.** They capture immutable blob state and support creation, reads,
  listing with `include=snapshots` on List Blobs (ordered oldest to newest before the base blob,
  with snapshot metadata when `include=metadata` is also set), and deletion. Deleting a base blob
  with snapshots requires `x-ms-delete-snapshots: include` or `only`; mutations other than
  deletion, tag updates and tier changes directed at a snapshot return `SnapshotsPresent`.
- **Blob versions follow [Blob versioning](https://learn.microsoft.com/en-us/azure/storage/blobs/versioning-overview),
  without a live probe of Azure.** These points are inferred, as Learn does not settle them: deleting the current
  version by its version ID is `403 OperationNotAllowedOnRootBlob`; a write other than a tier or tags change that names
  a version, a request that names a version and a snapshot, and a Data Lake request that names a version are
  `400 InvalidQueryParameterValue`; and an account with a hierarchical namespace keeps the property and makes no
  versions. Set Blob Properties changes the current version in place: Learn leaves it out of the operations that make a
  version, and Azure's SDKs read no `x-ms-version-id` from its answer. All versions of a blob have one blob type, as
  Learn requires: a write that would change it is `409 InvalidBlobType` until the blob and its versions are deleted.
- **Blob versions, not supported:** the Data Lake endpoint makes no versions (Learn: versioning isn't supported for
  blobs uploaded with the Data Lake Storage APIs), so what it overwrites, renames or deletes is not kept.
- **Soft delete follows [Soft delete for blobs](https://learn.microsoft.com/en-us/azure/storage/blobs/soft-delete-blob-overview)
  and Azure's answers recorded in the Azure CLI and Azure Storage for Python tests.** While it is on, the Data Lake
  endpoint of an account without a hierarchical namespace answers `409 EndpointUnsupportedAccountFeatures`, as on Azure.
  These points are inferred: a snapshot made from a soft-deleted blob that is written again keeps the retention the blob
  had; Undelete Blob leaves versions of another type than the blob or version that is there soft-deleted, since
  [all versions of a blob have the same type](https://learn.microsoft.com/en-us/azure/storage/blobs/versioning-overview#versioning-on-write-operations);
  a refused permanent delete is `409 BlobOperationNotSupported` (Learn gives the status only); an ARM policy with
  `days` out of range is `400 InvalidValuesForRequestParameters`; and deleting a blob with versioning on sends no
  `x-ms-delete-type-permanent`. A delete without a policy does not send that header either, where Azure sends `true`.
- **Soft delete, not supported:** an account with a hierarchical namespace, `devstoreaccount1` by default, keeps the
  policy without effect, and its Undelete Blob is `501`. Container soft delete (`containerDeleteRetentionPolicy`) is
  stored without effect. `include=deletedwithversions` is ignored, and Put Block on a soft-deleted blob leaves it as it
  is until the Put Block List, where Azure makes the snapshot at once.
- **Blob leases, ADLS Path leases and container leases** share the emulator's in-memory lease state
  and support acquire/renew/change/release/break. Acquire needs `x-ms-lease-duration` (15-60, or `-1`
  for infinite), else `400 MissingRequiredHeader`. A change to the ID the lease already has answers `200`, so a
  retried change is safe. On an account without a hierarchical namespace a blob's lease answers as a container's
  does. On an account with one it answers three cases differently (live probes of both kinds, 2026-12-13 and
  2026-12-17; see [Live captures](#live-captures)):

    | Case | Container, or blob without a hierarchical namespace | Blob with a hierarchical namespace |
    |---|---|---|
    | Acquire on a breaking lease with its own ID | `409 LeaseIsBreakingAndCannotBeAcquired` | `409 LeaseAlreadyPresent` |
    | Renew a breaking or broken lease with another ID | `409 LeaseIdMismatchWithLeaseOperation` | `409 LeaseIsBrokenAndCannotBeRenewed` |
    | Renew where no lease is held, never taken or released | `409 LeaseIdMismatchWithLeaseOperation` | `412 LeaseNotPresentWithBlobOperation` |

    Elsewhere both kinds agree: an acquire on a breaking lease with another ID is `409 LeaseAlreadyPresent`, a renew
    of a breaking or broken lease with its own ID is `409 LeaseIsBrokenAndCannotBeRenewed`, and a release where none
    is held is `409 LeaseIdMismatchWithLeaseOperation`. The first column is what Azurite answers.
    `devstoreaccount1` has a hierarchical namespace unless `hierarchical-namespace-accounts`
    ([Configuration](#configuration)) leaves it out. ADLS Path leases follow the blob rules of their account,
    unprobed. Deleting a container drops its own lease and its blobs' leases, so a container created again under
    the same name starts unleased. Lease state is intentionally process-local and is lost when the emulator
    restarts.

- **`x-ms-server-encrypted: true` is reported although no encryption is performed**: blob data is
  stored as-is by the configured storage backend. The header mirrors the
  `x-ms-request-server-encrypted` already returned on upload and exists for SDK compatibility.

## Live captures

These are raw exchanges with Azure for the answers above that differ from Azurite, and for the
plain-account lease answers they are compared with. They were recorded on 2026-12-17 (UTC) against a StorageV2, Standard_LRS account in northeurope with secure transfer off (so plain
HTTP reaches it) and Shared Key access on, with `x-ms-version: 2025-11-05`. The lease captures labelled "with a
hierarchical namespace" come from a second account, identical except for that setting. The account name is
replaced with `myaccount`, and every SAS `sig` and Shared Key signature with `REDACTED`. The comp and
`spr` groups start with controls that must succeed, so a refusal in them cannot come from the account's setup or
a bad signature. The renew captures show no control: the script created the container and uploaded the blob
before the first renew, acquired and released a lease before the second, and stopped if any step failed.

### Renew Lease where no lease is held

??? note "Renew Lease on a blob that never held a lease, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:57:12 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 1fa1ae2f-d866-4776-b3b5-9b19681e5676
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: bd6a4be1-c01e-0068-5882-8e173d000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Thu, 17 Dec 2026 23:57:11 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:bd6a4be1-c01e-0068-5882-8e173d000000
    Time:2026-12-17T23:57:12.1757736Z</Message></Error>
    ```

??? note "Renew Lease with the released lease's ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:57:13 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 5477f259-5a70-46fa-b9b8-9fe54501b541
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: e6e422d2-f01e-005c-0f82-8e24f5000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Thu, 17 Dec 2026 23:57:11 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:e6e422d2-f01e-005c-0f82-8e24f5000000
    Time:2026-12-17T23:57:12.7797101Z</Message></Error>
    ```

??? note "Renew Lease on a blob that never held a lease, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:57:14 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: e4093189-861e-4881-af6b-e55fada77541
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 412 There is currently no lease on the blob.
    Content-Length: 241
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 61b56da6-901e-0086-1b82-8e7f9b000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseNotPresentWithBlobOperation
    Date: Thu, 17 Dec 2026 23:57:13 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseNotPresentWithBlobOperation</Code><Message>There is currently no lease on the blob.
    RequestId:61b56da6-901e-0086-1b82-8e7f9b000000
    Time:2026-12-17T23:57:13.7413512Z</Message></Error>
    ```

??? note "Renew Lease with the released lease's ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:57:14 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 0913e4a0-192d-4166-a354-02a619bd4afa
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 412 There is currently no lease on the blob.
    Content-Length: 241
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 69ce5851-601e-00dc-4a82-8e791a000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseNotPresentWithBlobOperation
    Date: Thu, 17 Dec 2026 23:57:13 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseNotPresentWithBlobOperation</Code><Message>There is currently no lease on the blob.
    RequestId:69ce5851-601e-00dc-4a82-8e791a000000
    Time:2026-12-17T23:57:14.3818593Z</Message></Error>
    ```

### Breaking, broken and released blob leases

Each case uses a fresh blob. Its control is a Get Blob Properties right after the break, showing
`x-ms-lease-state` as `breaking` or `broken`.

??? note "Control: lease state of breaking0, account without a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking0
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:24 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:22 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B2B87B071"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 7b7f3cfc-201e-0061-4084-8e2b23000000
    x-ms-version: 2025-11-05
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:22 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    Date: Fri, 18 Dec 2026 00:09:22 GMT
    ```

??? note "Acquire on a breaking lease, its own ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking0?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:24 GMT
    x-ms-lease-action: acquire
    x-ms-lease-duration: -1
    x-ms-proposed-lease-id: 86225735-983b-425d-a29d-cd2ad5824516
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID matched, but the lease is currently in breaking state and cannot be acquired until it is broken.
    Content-Length: 312
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: c565f064-f01e-005d-1484-8e02e4000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIsBreakingAndCannotBeAcquired
    Date: Fri, 18 Dec 2026 00:09:23 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIsBreakingAndCannotBeAcquired</Code><Message>The lease ID matched, but the lease is currently in breaking state and cannot be acquired until it is broken.
    RequestId:c565f064-f01e-005d-1484-8e02e4000000
    Time:2026-12-18T00:09:23.9227956Z</Message></Error>
    ```

??? note "Control: lease state of breaking1, account without a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking1
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:25 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:24 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B2C34C1E9"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 5ce7cde5-c01e-0024-4884-8efec0000000
    x-ms-version: 2025-11-05
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:24 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    Date: Fri, 18 Dec 2026 00:09:23 GMT
    ```

??? note "Acquire on a breaking lease, another ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking1?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:25 GMT
    x-ms-lease-action: acquire
    x-ms-lease-duration: -1
    x-ms-proposed-lease-id: 31efe189-26f0-4696-a172-e202d60961ad
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 There is already a lease present.
    Content-Length: 221
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 9f86c5d3-401e-0058-7784-8ed03f000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseAlreadyPresent
    Date: Fri, 18 Dec 2026 00:09:24 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseAlreadyPresent</Code><Message>There is already a lease present.
    RequestId:9f86c5d3-401e-0058-7784-8ed03f000000
    Time:2026-12-18T00:09:24.9935361Z</Message></Error>
    ```

??? note "Control: lease state of breaking2, account without a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking2
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:26 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:25 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B2CDE207A"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 2a491d30-f01e-004d-7e84-8ec78c000000
    x-ms-version: 2025-11-05
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:25 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    Date: Fri, 18 Dec 2026 00:09:25 GMT
    ```

??? note "Renew a breaking lease, its own ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking2?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:26 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: da6e9ab4-8a78-45a1-b98a-59ff23ef750d
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    Content-Length: 285
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 54c789c1-501e-0026-4284-8e4078000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIsBrokenAndCannotBeRenewed
    Date: Fri, 18 Dec 2026 00:09:25 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIsBrokenAndCannotBeRenewed</Code><Message>The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    RequestId:54c789c1-501e-0026-4284-8e4078000000
    Time:2026-12-18T00:09:26.0884336Z</Message></Error>
    ```

??? note "Control: lease state of breaking3, account without a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking3
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:27 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:26 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B2D7FD2D5"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 6ddb4d20-501e-0044-7384-8e825f000000
    x-ms-version: 2025-11-05
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:26 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    Date: Fri, 18 Dec 2026 00:09:26 GMT
    ```

??? note "Renew a breaking lease, another ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/breaking3?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:27 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 2575430b-509a-40ff-a69d-64cacf33f773
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: ccaf1029-901e-0029-2684-8e3614000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Fri, 18 Dec 2026 00:09:26 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:ccaf1029-901e-0029-2684-8e3614000000
    Time:2026-12-18T00:09:27.1735105Z</Message></Error>
    ```

??? note "Control: lease state of broken0, account without a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/capleased5bfa6bf/broken0
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:28 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:27 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B2E2785C2"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 7d6708e6-401e-003a-2184-8e1218000000
    x-ms-version: 2025-11-05
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:27 GMT
    x-ms-lease-status: unlocked
    x-ms-lease-state: broken
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    Date: Fri, 18 Dec 2026 00:09:27 GMT
    ```

??? note "Renew a broken lease, its own ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/broken0?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:28 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: a8487d8e-235a-4206-833f-f06ff16695ea
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    Content-Length: 285
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: e5937ae2-b01e-005c-6d84-8e5d38000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIsBrokenAndCannotBeRenewed
    Date: Fri, 18 Dec 2026 00:09:28 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIsBrokenAndCannotBeRenewed</Code><Message>The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    RequestId:e5937ae2-b01e-005c-6d84-8e5d38000000
    Time:2026-12-18T00:09:28.3277383Z</Message></Error>
    ```

??? note "Control: lease state of broken1, account without a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/capleased5bfa6bf/broken1
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:29 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:28 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B2ED54356"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: f60af72e-b01e-004c-0184-8e9850000000
    x-ms-version: 2025-11-05
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:28 GMT
    x-ms-lease-status: unlocked
    x-ms-lease-state: broken
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    Date: Fri, 18 Dec 2026 00:09:28 GMT
    ```

??? note "Renew a broken lease, another ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/broken1?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:29 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 2b8fa2fd-2d2f-4d70-acec-a3dd8ad7edad
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: a7b27391-901e-005b-7684-8e315b000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Fri, 18 Dec 2026 00:09:28 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:a7b27391-901e-005b-7684-8e315b000000
    Time:2026-12-18T00:09:29.3959068Z</Message></Error>
    ```

??? note "Release on a blob that never held a lease, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:30 GMT
    x-ms-lease-action: release
    x-ms-lease-id: ca17576e-a9b6-43d9-8ffa-5a2b2e10bbd5
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: faf972fb-501e-0054-7284-8e4737000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Fri, 18 Dec 2026 00:09:29 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:faf972fb-501e-0054-7284-8e4737000000
    Time:2026-12-18T00:09:29.8492695Z</Message></Error>
    ```

??? note "Release again with the released lease's ID, account without a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/capleased5bfa6bf/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:30 GMT
    x-ms-lease-action: release
    x-ms-lease-id: 0e5ecfc1-773e-4968-aaa8-fde57c9b07a0
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 2c68afc6-c01e-001b-0d84-8e3663000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Fri, 18 Dec 2026 00:09:30 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:2c68afc6-c01e-001b-0d84-8e3663000000
    Time:2026-12-18T00:09:30.5122042Z</Message></Error>
    ```

??? note "Control: lease state of breaking0, account with a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/caplease06fe4378/breaking0
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:32 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:31 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B307D6FA0"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 414d6571-901e-004a-2484-8e1b2e000000
    x-ms-version: 2025-11-05
    x-ms-resource-type: file
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:31 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    x-ms-owner: $superuser
    x-ms-group: $superuser
    x-ms-permissions: rw-r-----
    x-ms-acl: user::rw-,group::r--,other::---
    Date: Fri, 18 Dec 2026 00:09:31 GMT
    ```

??? note "Acquire on a breaking lease, its own ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/breaking0?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:32 GMT
    x-ms-lease-action: acquire
    x-ms-lease-duration: -1
    x-ms-proposed-lease-id: bdf4faca-01b6-4073-85ab-491b9d17a78a
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 There is already a lease present.
    Content-Length: 221
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: d297f08d-901e-0101-6184-8e6ce1000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseAlreadyPresent
    Date: Fri, 18 Dec 2026 00:09:31 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseAlreadyPresent</Code><Message>There is already a lease present.
    RequestId:d297f08d-901e-0101-6184-8e6ce1000000
    Time:2026-12-18T00:09:32.2388846Z</Message></Error>
    ```

??? note "Control: lease state of breaking1, account with a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/caplease06fe4378/breaking1
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:33 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:32 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B312D2CF0"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 4c731d0a-101e-0097-1184-8e4880000000
    x-ms-version: 2025-11-05
    x-ms-resource-type: file
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:32 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    x-ms-owner: $superuser
    x-ms-group: $superuser
    x-ms-permissions: rw-r-----
    x-ms-acl: user::rw-,group::r--,other::---
    Date: Fri, 18 Dec 2026 00:09:32 GMT
    ```

??? note "Acquire on a breaking lease, another ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/breaking1?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:33 GMT
    x-ms-lease-action: acquire
    x-ms-lease-duration: -1
    x-ms-proposed-lease-id: d6460edc-cd26-4a86-a7a4-1e166e5da3dc
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 There is already a lease present.
    Content-Length: 221
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 686d6828-a01e-00ac-0184-8e0ade000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseAlreadyPresent
    Date: Fri, 18 Dec 2026 00:09:33 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseAlreadyPresent</Code><Message>There is already a lease present.
    RequestId:686d6828-a01e-00ac-0184-8e0ade000000
    Time:2026-12-18T00:09:33.3427572Z</Message></Error>
    ```

??? note "Control: lease state of breaking2, account with a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/caplease06fe4378/breaking2
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:34 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:33 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B31D63298"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 6211b726-401e-0048-4f84-8e19d4000000
    x-ms-version: 2025-11-05
    x-ms-resource-type: file
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:33 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    x-ms-owner: $superuser
    x-ms-group: $superuser
    x-ms-permissions: rw-r-----
    x-ms-acl: user::rw-,group::r--,other::---
    Date: Fri, 18 Dec 2026 00:09:33 GMT
    ```

??? note "Renew a breaking lease, its own ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/breaking2?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:34 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 5d07c3ba-b7e6-43ab-9322-22e7a2d40266
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    Content-Length: 285
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: f4db51a2-601e-00b1-7a84-8ed334000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIsBrokenAndCannotBeRenewed
    Date: Fri, 18 Dec 2026 00:09:34 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIsBrokenAndCannotBeRenewed</Code><Message>The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    RequestId:f4db51a2-601e-00b1-7a84-8ed334000000
    Time:2026-12-18T00:09:34.4812094Z</Message></Error>
    ```

??? note "Control: lease state of breaking3, account with a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/caplease06fe4378/breaking3
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:35 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:34 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B32838104"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 89401bfb-001e-00ee-7f84-8e21ca000000
    x-ms-version: 2025-11-05
    x-ms-resource-type: file
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:34 GMT
    x-ms-lease-status: locked
    x-ms-lease-state: breaking
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    x-ms-owner: $superuser
    x-ms-group: $superuser
    x-ms-permissions: rw-r-----
    x-ms-acl: user::rw-,group::r--,other::---
    Date: Fri, 18 Dec 2026 00:09:34 GMT
    ```

??? note "Renew a breaking lease, another ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/breaking3?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:35 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 0e5a6462-27bd-43aa-8341-acd05883b01b
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    Content-Length: 285
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 5d91779e-501e-00df-5084-8e7a1d000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIsBrokenAndCannotBeRenewed
    Date: Fri, 18 Dec 2026 00:09:34 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIsBrokenAndCannotBeRenewed</Code><Message>The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    RequestId:5d91779e-501e-00df-5084-8e7a1d000000
    Time:2026-12-18T00:09:35.5612044Z</Message></Error>
    ```

??? note "Control: lease state of broken0, account with a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/caplease06fe4378/broken0
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:36 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:35 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B3327FD40"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 038917dd-301e-0003-5a84-8e284e000000
    x-ms-version: 2025-11-05
    x-ms-resource-type: file
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:35 GMT
    x-ms-lease-status: unlocked
    x-ms-lease-state: broken
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    x-ms-owner: $superuser
    x-ms-group: $superuser
    x-ms-permissions: rw-r-----
    x-ms-acl: user::rw-,group::r--,other::---
    Date: Fri, 18 Dec 2026 00:09:35 GMT
    ```

??? note "Renew a broken lease, its own ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/broken0?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:37 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: 40400eb0-fd2a-4b34-8d19-a40563dba51d
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    Content-Length: 285
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 2d2f2e9d-401e-0084-6084-8e7d61000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIsBrokenAndCannotBeRenewed
    Date: Fri, 18 Dec 2026 00:09:36 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIsBrokenAndCannotBeRenewed</Code><Message>The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    RequestId:2d2f2e9d-401e-0084-6084-8e7d61000000
    Time:2026-12-18T00:09:36.7129980Z</Message></Error>
    ```

??? note "Control: lease state of broken1, account with a hierarchical namespace"

    ```http
    HEAD https://myaccount.blob.core.windows.net/caplease06fe4378/broken1
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:37 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Fri, 18 Dec 2026 00:09:36 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C9B33D7C94C"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 8c43419b-101e-00f1-6784-8efada000000
    x-ms-version: 2025-11-05
    x-ms-resource-type: file
    x-ms-creation-time: Fri, 18 Dec 2026 00:09:36 GMT
    x-ms-lease-status: unlocked
    x-ms-lease-state: broken
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    x-ms-owner: $superuser
    x-ms-group: $superuser
    x-ms-permissions: rw-r-----
    x-ms-acl: user::rw-,group::r--,other::---
    Date: Fri, 18 Dec 2026 00:09:37 GMT
    ```

??? note "Renew a broken lease, another ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/broken1?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:38 GMT
    x-ms-lease-action: renew
    x-ms-lease-id: f464a05e-a241-4c28-b640-bfaf734c9571
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    Content-Length: 285
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 06e99616-b01e-009a-3b84-8ea78c000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIsBrokenAndCannotBeRenewed
    Date: Fri, 18 Dec 2026 00:09:37 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIsBrokenAndCannotBeRenewed</Code><Message>The lease ID matched, but the lease has been broken explicitly and cannot be renewed.
    RequestId:06e99616-b01e-009a-3b84-8ea78c000000
    Time:2026-12-18T00:09:37.7931139Z</Message></Error>
    ```

??? note "Release on a blob that never held a lease, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:38 GMT
    x-ms-lease-action: release
    x-ms-lease-id: 2a9c9d61-5e3a-44de-8e9b-e1925006f4fe
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 19a20c40-a01e-00e8-4784-8ed6b2000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Fri, 18 Dec 2026 00:09:37 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:19a20c40-a01e-00e8-4784-8ed6b2000000
    Time:2026-12-18T00:09:38.3223411Z</Message></Error>
    ```

??? note "Release again with the released lease's ID, account with a hierarchical namespace"

    ```http
    PUT https://myaccount.blob.core.windows.net/caplease06fe4378/unleased?comp=lease
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Fri, 18 Dec 2026 00:09:39 GMT
    x-ms-lease-action: release
    x-ms-lease-id: 162b3b7c-b29d-4b05-9523-d8e580551478
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 409 The lease ID specified did not match the lease ID for the blob.
    Content-Length: 265
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 951e4c07-b01e-00b3-2284-8ed1ce000000
    x-ms-version: 2025-11-05
    x-ms-error-code: LeaseIdMismatchWithLeaseOperation
    Date: Fri, 18 Dec 2026 00:09:38 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>LeaseIdMismatchWithLeaseOperation</Code><Message>The lease ID specified did not match the lease ID for the blob.
    RequestId:951e4c07-b01e-00b3-2284-8ed1ce000000
    Time:2026-12-18T00:09:38.9867995Z</Message></Error>
    ```

### Unknown container `comp`

??? note "Control: Get Container Properties (Shared Key)"

    ```http
    GET https://myaccount.blob.core.windows.net/cap984?restype=container
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:46 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 200 OK
    Content-Length: 0
    Last-Modified: Thu, 17 Dec 2026 23:55:45 GMT
    ETag: "0x8DF5C99442D0D1C"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 3436d24b-d01e-0039-1682-8e8ab1000000
    x-ms-version: 2025-11-05
    x-ms-lease-status: unlocked
    x-ms-lease-state: available
    x-ms-has-immutability-policy: false
    x-ms-has-legal-hold: false
    x-ms-immutable-storage-with-versioning-enabled: false
    x-ms-default-encryption-scope: $account-encryption-key
    x-ms-deny-encryption-scope-override: false
    Date: Thu, 17 Dec 2026 23:55:45 GMT
    ```

??? note "Control: Get Container Properties (account SAS)"

    ```http
    GET https://myaccount.blob.core.windows.net/cap984?restype=container&sv=2019-02-02&ss=b&srt=sco&sp=rwdlacup&se=2026-12-18T01%3A55%3A46Z&sig=REDACTED
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:47 GMT

    HTTP/1.1 200 OK
    Content-Length: 0
    Last-Modified: Thu, 17 Dec 2026 23:55:45 GMT
    ETag: "0x8DF5C99442D0D1C"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 068d8122-d01e-0074-2982-8e455d000000
    x-ms-version: 2025-11-05
    x-ms-lease-status: unlocked
    x-ms-lease-state: available
    x-ms-has-immutability-policy: false
    x-ms-has-legal-hold: false
    x-ms-immutable-storage-with-versioning-enabled: false
    x-ms-default-encryption-scope: $account-encryption-key
    x-ms-deny-encryption-scope-override: false
    Date: Thu, 17 Dec 2026 23:55:46 GMT
    ```

??? note "Container request with an unknown comp (Shared Key)"

    ```http
    GET https://myaccount.blob.core.windows.net/cap984?restype=container&comp=foo
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:47 GMT
    Authorization: SharedKey myaccount:REDACTED

    HTTP/1.1 400 Value for one of the query parameters specified in the request URI is invalid.
    Content-Length: 274
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: b542130a-901e-0065-3582-8edfe9000000
    Date: Thu, 17 Dec 2026 23:55:45 GMT

    <?xml version="1.0" encoding="utf-8"?>
    <Error><Code>InvalidQueryParameterValue</Code><Message>Value for one of the query parameters specified in the request URI is invalid.
    RequestId:b542130a-901e-0065-3582-8edfe9000000
    Time:2026-12-17T23:55:46.8275947Z</Message></Error>
    ```

??? note "Container request with an unknown comp (account SAS)"

    ```http
    GET https://myaccount.blob.core.windows.net/cap984?restype=container&comp=foo&sv=2019-02-02&ss=b&srt=sco&sp=rwdlacup&se=2026-12-18T01%3A55%3A46Z&sig=REDACTED
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:47 GMT

    HTTP/1.1 400 Value for one of the query parameters specified in the request URI is invalid.
    Content-Length: 274
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: befae8ba-a01e-006e-7c82-8e2482000000
    Date: Thu, 17 Dec 2026 23:55:46 GMT

    <?xml version="1.0" encoding="utf-8"?>
    <Error><Code>InvalidQueryParameterValue</Code><Message>Value for one of the query parameters specified in the request URI is invalid.
    RequestId:befae8ba-a01e-006e-7c82-8e2482000000
    Time:2026-12-17T23:55:47.0283213Z</Message></Error>
    ```

### Signed protocol (`spr`)

The direct reads cover the Queue and Blob services. The copy captures use an `http://` source URL in the same
account. `spr=http` is not a value Learn permits, so it shows the refusal of a malformed `spr`.

??? note "Control: Get Blob over http, container SAS without spr"

    ```http
    GET http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A50Z&sig=REDACTED
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:50 GMT

    HTTP/1.1 200 OK
    Content-Length: 7
    Content-Type: application/octet-stream
    Content-MD5: 17qbv9pCuWV/FO4373YVCw==
    Last-Modified: Thu, 17 Dec 2026 23:55:45 GMT
    Accept-Ranges: bytes
    ETag: "0x8DF5C99446DBCFA"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 0eeeb31e-101e-0044-2482-8efb92000000
    x-ms-version: 2025-11-05
    x-ms-creation-time: Thu, 17 Dec 2026 23:55:45 GMT
    x-ms-lease-status: unlocked
    x-ms-lease-state: available
    x-ms-blob-type: BlockBlob
    x-ms-server-encrypted: true
    x-ms-access-tier: Hot
    x-ms-access-tier-inferred: true
    Date: Thu, 17 Dec 2026 23:55:49 GMT

    capture
    ```

??? note "Control: Peek Messages over http, queue SAS without spr"

    ```http
    GET http://myaccount.queue.core.windows.net/cap984q/messages?peekonly=true&sv=2019-02-02&sp=r&sig=REDACTED&se=2026-12-18T01%3A55%3A50Z
    Host: myaccount.queue.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:50 GMT

    HTTP/1.1 200 OK
    Cache-Control: no-cache
    Transfer-Encoding: chunked
    Content-Type: application/xml
    Server: Windows-Azure-Queue/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: a40b9a98-9003-0075-0e82-8e1a81000000
    x-ms-version: 2025-11-05
    Date: Thu, 17 Dec 2026 23:55:49 GMT

    <?xml version="1.0" encoding="utf-8"?><QueueMessagesList />
    ```

??? note "Peek Messages, queue SAS spr=https over http"

    ```http
    GET http://myaccount.queue.core.windows.net/cap984q/messages?peekonly=true&sv=2019-02-02&sp=r&sig=REDACTED&se=2026-12-18T01%3A55%3A50Z&spr=https
    Host: myaccount.queue.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:50 GMT

    HTTP/1.1 403 This request is not authorized to perform this operation using this protocol.
    Content-Length: 300
    Content-Type: application/xml
    Server: Microsoft-HTTPAPI/2.0
    x-ms-request-id: af582ecb-8003-0056-5682-8e8042000000
    x-ms-error-code: AuthorizationProtocolMismatch
    Date: Thu, 17 Dec 2026 23:55:49 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>AuthorizationProtocolMismatch</Code><Message>This request is not authorized to perform this operation using this protocol.
    RequestId:af582ecb-8003-0056-5682-8e8042000000
    Time:2026-12-17T23:55:49.9496568Z</Message><Protocol>http</Protocol></Error>
    ```

??? note "Get Blob, container SAS spr=https over http"

    ```http
    GET http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A50Z&sig=REDACTED&spr=https
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:50 GMT

    HTTP/1.1 403 This request is not authorized to perform this operation using this protocol.
    Content-Length: 300
    Content-Type: application/xml
    Server: Microsoft-HTTPAPI/2.0
    x-ms-request-id: cf512bb6-001e-0048-6c82-8e6c9a000000
    x-ms-error-code: AuthorizationProtocolMismatch
    Date: Thu, 17 Dec 2026 23:55:49 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>AuthorizationProtocolMismatch</Code><Message>This request is not authorized to perform this operation using this protocol.
    RequestId:cf512bb6-001e-0048-6c82-8e6c9a000000
    Time:2026-12-17T23:55:50.0457765Z</Message><Protocol>http</Protocol></Error>
    ```

??? note "Peek Messages, queue SAS spr=http over https"

    ```http
    GET https://myaccount.queue.core.windows.net/cap984q/messages?peekonly=true&sv=2019-02-02&sp=r&sig=REDACTED&se=2026-12-18T01%3A55%3A50Z&spr=http
    Host: myaccount.queue.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:50 GMT

    HTTP/1.1 403 Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    Content-Length: 408
    Content-Type: application/xml
    Server: Microsoft-HTTPAPI/2.0
    x-ms-request-id: 3853d26e-5003-0045-3282-8ea44e000000
    x-ms-error-code: AuthenticationFailed
    Date: Thu, 17 Dec 2026 23:55:49 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>AuthenticationFailed</Code><Message>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    RequestId:3853d26e-5003-0045-3282-8ea44e000000
    Time:2026-12-17T23:55:50.2511023Z</Message><AuthenticationErrorDetail>Signature fields not well formed.</AuthenticationErrorDetail></Error>
    ```

??? note "Get Blob, container SAS spr=http over https"

    ```http
    GET https://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A50Z&sig=REDACTED&spr=http
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:50 GMT

    HTTP/1.1 403 Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    Content-Length: 408
    Content-Type: application/xml
    Server: Microsoft-HTTPAPI/2.0
    x-ms-request-id: c0070cb4-b01e-0062-3c82-8eb38a000000
    x-ms-error-code: AuthenticationFailed
    Date: Thu, 17 Dec 2026 23:55:49 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>AuthenticationFailed</Code><Message>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    RequestId:c0070cb4-b01e-0062-3c82-8eb38a000000
    Time:2026-12-17T23:55:50.4576860Z</Message><AuthenticationErrorDetail>Signature fields not well formed.</AuthenticationErrorDetail></Error>
    ```

??? note "Control: Put Block From URL, http source, SAS without spr"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/dst-putblock-control?comp=block&blockid=YmxvY2stMDAwMQ%3D%3D
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:51 GMT
    x-ms-copy-source: http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A51Z&sig=REDACTED
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 201 Created
    Content-Length: 0
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 0259e0c3-501e-0055-7c82-8e6126000000
    x-ms-version: 2025-11-05
    x-ms-content-crc64: cz+1rlQ9gsg=
    x-ms-request-server-encrypted: true
    Date: Thu, 17 Dec 2026 23:55:49 GMT
    ```

??? note "Put Blob From URL, http source with spr=https"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/dst-putblob-https
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:51 GMT
    x-ms-blob-type: BlockBlob
    x-ms-copy-source: http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A51Z&sig=REDACTED&spr=https
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 201 Created
    Content-Length: 0
    Last-Modified: Thu, 17 Dec 2026 23:55:50 GMT
    ETag: "0x8DF5C99477D22F5"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 3fc3cef1-c01e-0078-5e82-8ed255000000
    x-ms-version: 2025-11-05
    x-ms-content-crc64: cz+1rlQ9gsg=
    x-ms-request-server-encrypted: true
    Date: Thu, 17 Dec 2026 23:55:50 GMT
    ```

??? note "Put Block From URL, http source with spr=https"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/dst-putblock-https?comp=block&blockid=YmxvY2stMDAwMQ%3D%3D
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:51 GMT
    x-ms-copy-source: http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A51Z&sig=REDACTED&spr=https
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 403 This request is not authorized to perform this operation using this protocol.
    Content-Length: 514
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 6792bc75-401e-0014-0282-8e39c2000000
    x-ms-version: 2025-11-05
    x-ms-copy-source-status-code: 403
    x-ms-copy-source-error-code: AuthorizationProtocolMismatch
    x-ms-error-code: CannotVerifyCopySource
    Date: Thu, 17 Dec 2026 23:55:50 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>CannotVerifyCopySource</Code><Message>This request is not authorized to perform this operation using this protocol.
    RequestId:6792bc75-401e-0014-0282-8e39c2000000
    Time:2026-12-17T23:55:51.1240023Z</Message><CopySourceStatusCode>403</CopySourceStatusCode><CopySourceErrorCode>AuthorizationProtocolMismatch</CopySourceErrorCode><CopySourceErrorMessage>This request is not authorized to perform this operation using this protocol.</CopySourceErrorMessage></Error>
    ```

??? note "Copy Blob From URL, http source with spr=https"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/dst-copy-https
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:51 GMT
    x-ms-copy-source: http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A51Z&sig=REDACTED&spr=https
    x-ms-requires-sync: true
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 202 Accepted
    Content-Length: 0
    Last-Modified: Thu, 17 Dec 2026 23:55:51 GMT
    ETag: "0x8DF5C9947C11266"
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: d804df5e-c01e-0025-7f82-8ed8d1000000
    x-ms-version: 2025-11-05
    x-ms-content-crc64: cz+1rlQ9gsg=
    x-ms-copy-id: 111eea2f-e159-4a5c-b641-17e212fbaf11
    x-ms-copy-status: success
    x-ms-request-server-encrypted: true
    Date: Thu, 17 Dec 2026 23:55:50 GMT
    ```

??? note "Put Blob From URL, http source with spr=http"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/dst-putblob-http
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:51 GMT
    x-ms-blob-type: BlockBlob
    x-ms-copy-source: http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A51Z&sig=REDACTED&spr=http
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 403 Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    Content-Length: 613
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 18970129-701e-0042-0682-8ec82d000000
    x-ms-version: 2025-11-05
    x-ms-copy-source-status-code: 403
    x-ms-copy-source-error-code: AuthenticationFailed
    x-ms-error-code: CannotVerifyCopySource
    Date: Thu, 17 Dec 2026 23:55:50 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>CannotVerifyCopySource</Code><Message>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    RequestId:18970129-701e-0042-0682-8ec82d000000
    Time:2026-12-17T23:55:51.5817655Z</Message><CopySourceStatusCode>403</CopySourceStatusCode><CopySourceErrorCode>AuthenticationFailed</CopySourceErrorCode><CopySourceErrorMessage>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.</CopySourceErrorMessage></Error>
    ```

??? note "Put Block From URL, http source with spr=http"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/dst-putblock-http?comp=block&blockid=YmxvY2stMDAwMQ%3D%3D
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:52 GMT
    x-ms-copy-source: http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A51Z&sig=REDACTED&spr=http
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 403 Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    Content-Length: 613
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 502192b6-401e-002b-4082-8ef161000000
    x-ms-version: 2025-11-05
    x-ms-copy-source-status-code: 403
    x-ms-copy-source-error-code: AuthenticationFailed
    x-ms-error-code: CannotVerifyCopySource
    Date: Thu, 17 Dec 2026 23:55:51 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>CannotVerifyCopySource</Code><Message>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    RequestId:502192b6-401e-002b-4082-8ef161000000
    Time:2026-12-17T23:55:51.8007373Z</Message><CopySourceStatusCode>403</CopySourceStatusCode><CopySourceErrorCode>AuthenticationFailed</CopySourceErrorCode><CopySourceErrorMessage>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.</CopySourceErrorMessage></Error>
    ```

??? note "Copy Blob From URL, http source with spr=http"

    ```http
    PUT https://myaccount.blob.core.windows.net/cap984/dst-copy-http
    Host: myaccount.blob.core.windows.net
    x-ms-version: 2025-11-05
    x-ms-date: Thu, 17 Dec 2026 23:55:52 GMT
    x-ms-copy-source: http://myaccount.blob.core.windows.net/cap984/src?sv=2019-02-02&sr=c&sp=r&se=2026-12-18T01%3A55%3A51Z&sig=REDACTED&spr=http
    x-ms-requires-sync: true
    Authorization: SharedKey myaccount:REDACTED
    Content-Length: 0

    HTTP/1.1 403 Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    Content-Length: 613
    Content-Type: application/xml
    Server: Windows-Azure-Blob/1.0 Microsoft-HTTPAPI/2.0
    x-ms-request-id: 3aa6d71b-301e-0031-0b82-8e90be000000
    x-ms-version: 2025-11-05
    x-ms-copy-source-status-code: 403
    x-ms-copy-source-error-code: AuthenticationFailed
    x-ms-error-code: CannotVerifyCopySource
    Date: Thu, 17 Dec 2026 23:55:51 GMT

    <?xml version="1.0" encoding="utf-8"?><Error><Code>CannotVerifyCopySource</Code><Message>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.
    RequestId:3aa6d71b-301e-0031-0b82-8e90be000000
    Time:2026-12-17T23:55:52.0281235Z</Message><CopySourceStatusCode>403</CopySourceStatusCode><CopySourceErrorCode>AuthenticationFailed</CopySourceErrorCode><CopySourceErrorMessage>Server failed to authenticate the request. Make sure the value of Authorization header is formed correctly including the signature.</CopySourceErrorMessage></Error>
    ```
