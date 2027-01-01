# Azure Cosmos DB (SQL API)

Compatible with the `azure-cosmos` SDK (Java, Python, JavaScript, .NET).

## Features

- **Databases**: create, get, list, delete (cascade-deletes all containers and documents)
- **Containers**: create, replace, get, list, delete; configurable partition key path; custom indexing policies with composite indexes (persisted on create/replace and returned on read)
- **Documents**: create, get, replace, delete, list; upsert via `x-ms-documentdb-is-upsert` header
- **Stored procedures, triggers and user-defined functions**: create, get, replace, delete, list and query, stored per container (deleting the container or database removes them). They are stored, never run: see [Server-side scripts](#server-side-scripts)
- **Time to live (TTL)**: container `defaultTtl` (set on create or replace) with per-document `ttl` overrides; expired documents disappear from reads, lists, queries, and batches
- **Queries**: in-process SQL engine with full Cosmos DB SQL dialect support:
  - `SELECT *`, `SELECT c.field1, c.field2`, `SELECT VALUE c.field`, `SELECT TOP n`
  - `FROM` over the container, a property of each item (`FROM c.address a`) or the elements of an array (`FROM s IN c.sizes`), and `JOIN` between an item and its arrays: see [Self-joins](#self-joins)
  - `WHERE` with `=`, `!=`, `<>`, `>`, `>=`, `<`, `<=`, `IN`, `BETWEEN`, `NOT`, `AND`, `OR`, or a boolean value on its own (`WHERE c.active`)
  - Subqueries as values, `EXISTS(...)` and `ARRAY(...)`: see [Subqueries](#subqueries)
  - Logical precedence follows Cosmos DB: `NOT` binds before `AND`, then `OR`; parentheses override that order
  - `WHERE` functions: `IS_DEFINED`, `IS_NULL`, `IS_STRING`, `IS_NUMBER`, `IS_BOOL`, `IS_ARRAY`, `IS_OBJECT`, `CONTAINS`, `STARTSWITH`, `ENDSWITH`, `ARRAY_CONTAINS`
  - `ORDER BY field [ASC|DESC]`, multiple fields: like Azure, an `ORDER BY` over two or more properties requires a matching composite index on the container, otherwise the query fails with `400 BadRequest` (error `SC2104`)
  - `OFFSET n LIMIT m` pagination
  - `SELECT VALUE COUNT(1)` aggregation
  - Named parameters (`@param`), including array values in `ARRAY_CONTAINS(@values, c.field)`;
    both membership arguments may be expressions, and `NOT ARRAY_CONTAINS(...)` excludes matches
- **System properties**: `_rid`, `_self`, `_etag`, `_ts`, `_attachments` set on every write; a write that replaces an item (replace, upsert, patch) keeps its `_rid`
- **Partition keys**: an item is identified by its id and its whole partition key (every path of a hierarchical key), read from the document at the container's configured paths; the `x-ms-documentdb-partitionkey` header must agree with it

Queries with `x-ms-documentdb-partitionkey` (including .NET `QueryRequestOptions.PartitionKey`)
are scoped to the configured logical partition before SQL filtering, aggregation, ordering and
pagination. Key values retain their JSON types; `[null]` and `[{}]` select null and undefined
keys respectively. Omitting the header permits cross-partition queries. Malformed scopes return 400.
Writes reject partition headers that disagree with the document body, and patches cannot change
partition-key values. Transactional batches enforce the same rules before committing staged writes.

Query continuation tokens bookmark the last source document and its `ORDER BY` values, including
a stable identity to distinguish equal sort values. Deleting an already consumed page, including
through transactional batches, does not skip remaining documents. This also applies to projections
that omit the sort fields or return scalar values. `TOP` and `OFFSET ... LIMIT` retain their total
query limits across pages. Tokens are stateless; no server-side query session is required.
New tokens are bound to their query text, parameters, account, container identity, and partition
scope. Reusing them with a different query or scope returns `400 BadRequest`.
Parameter order, JSON object member order, and equivalent numeric representations do not change
the scope. Array element order remains significant.

Pagination does not provide snapshot isolation for concurrent inserts or changes to sort values.
Aggregate, `GROUP BY`, and `DISTINCT` queries retain the emulator's existing result-offset pagination;
the document bookmark guarantee applies to queries without aggregation or deduplication.
Tokens issued by older emulator versions also retain their original offset pagination until
completion. Start a new query to use document bookmarks after upgrading.

### .NET query planner configuration

The account response advertises query-engine capabilities. Floci-AZ emits 20 keys, while the
observed Azure gateway payloads contain 19. Two details intentionally differ:

- `sqlAllowLike` is `true` so the advertised capability set matches what Floci-AZ's query engine
  can execute. Azure currently advertises `false`.
- `sqlDisableOptimizationFlags` does not appear in the observed Azure payloads. Floci-AZ emits the
  extra key with value `0` so its advertised set remains a superset; no current code reads it.

These are client-planning compatibility values, not user configuration.

## Endpoint

```
http://localhost:4577/{accountName}-cosmos
```

Default account: `devstoreaccount1`  
Default endpoint: `http://localhost:4577/devstoreaccount1-cosmos`

## Management plane (Microsoft.DocumentDB)

`az cosmosdb`, the azurerm resources `azurerm_cosmosdb_account`, `azurerm_cosmosdb_sql_database` and
`azurerm_cosmosdb_sql_container`, and the management SDKs reach floci-az's ARM endpoint:

| Operation | Path under `/subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.DocumentDB` |
|---|---|
| Create or update, get, update (PATCH), delete an account | `databaseAccounts/{account}` |
| List accounts in a resource group or a subscription | `databaseAccounts` |
| Keys, read-only keys, connection strings | `databaseAccounts/{account}/listKeys`, `readonlykeys`, `listConnectionStrings` |
| Create, get, list, delete a SQL database | `databaseAccounts/{account}/sqlDatabases[/{db}]` |
| Create or replace, get, list, delete a SQL container | `databaseAccounts/{account}/sqlDatabases/{db}/containers[/{c}]` |
| Read or set throughput | `.../sqlDatabases/{db}[/containers/{c}]/throughputSettings/default` |

`HEAD /providers/Microsoft.DocumentDB/databaseAccountNames/{account}` answers whether an account in any subscription
holds a name (`az cosmosdb check-name-exists`, and azurerm before every create).

An ARM account is the data-plane account of the same name. Its `documentEndpoint`, and the endpoint of every one of
its locations, is `http://localhost:4577/{account}-cosmos/` as the caller reached floci-az. Its databases and containers
are the data plane's own records, so a container created with `azurerm_cosmosdb_sql_container` is the one an SDK
writes to, and a database an SDK creates is listed by `az cosmosdb sql database list`. Deleting an account deletes its
databases, containers and documents.

A container created through ARM needs `properties.resource.partitionKey.paths`, as in Azure. The data plane still
defaults a missing partition key to `/id`. Database and container names are case-sensitive on both planes, so `Items`
and `items` are two containers, each with its own options and throughput.

How it departs from Azure:

- Every write finishes before the response: the body already reads `Succeeded` and no polling header is sent.
- Every account answers the well-known emulator key
  (`C2y6yDjf5/R+ob0N8A7Cgv30VRDJIWEHLM+4QDU5DE2nQ9nDuVTqobD4b8mGGyPMbIZnqyMsEcaGQy67XIw/Jw==`), and the data plane
  checks no key. Keys cannot be regenerated.
- Throughput is stored and answered, never enforced. A database or container created without throughput answers
  `404` on `throughputSettings/default`, as one sharing its database's throughput does in Azure.
- Only the NoSQL API is served. An account of another kind is stored, but its MongoDB, Cassandra, Gremlin and Table
  resources are not.
- The Java SDK drops the path of its endpoint, so it always reaches account `devstoreaccount1` (see
  [Endpoint](#endpoint)), whatever account it was configured with.

## SDK Connection

=== "Java"

    ```java
    import com.azure.cosmos.CosmosClient;
    import com.azure.cosmos.CosmosClientBuilder;

    CosmosClient client = new CosmosClientBuilder()
            .endpoint("https://localhost:4578/devstoreaccount1-cosmos")
            .key("C2y6yDjf5/R+ob0N8A7Cgv30VRDJIWEHLM+4QDU5DE2nQ9nDuVTqobD4b8mGGyPMbIZnqyMsEcaGQy67XIw/Jw==")
            .gatewayMode()
            .endpointDiscoveryEnabled(false)
            .buildClient();
    ```

=== "Python"

    ```python
    from azure.cosmos import CosmosClient

    client = CosmosClient(
        url="http://localhost:4577/devstoreaccount1-cosmos",
        credential="C2y6yDjf5/R+ob0N8A7Cgv30VRDJIWEHLM+4QDU5DE2nQ9nDuVTqobD4b8mGGyPMbIZnqyMsEcaGQy67XIw/Jw==",
        connection_verify=False,
    )
    ```

=== "JavaScript / TypeScript"

    ```typescript
    import { CosmosClient } from "@azure/cosmos";

    const client = new CosmosClient({
        endpoint: "http://localhost:4577/devstoreaccount1-cosmos",
        key: "C2y6yDjf5/R+ob0N8A7Cgv30VRDJIWEHLM+4QDU5DE2nQ9nDuVTqobD4b8mGGyPMbIZnqyMsEcaGQy67XIw/Jw==",
    });
    ```

> [!TIP]
> Any key is accepted: the well-known Cosmos DB emulator key above works out of the box with all SDKs.

> [!NOTE]
> **Port difference by SDK:** The **Java SDK** enforces TLS in gateway mode and cannot use plain HTTP, so it connects
> to `https://localhost:4578` (HTTPS, bundled self-signed cert: no import required). **Python and Node.js SDKs** accept
> plain HTTP and connect to `http://localhost:4577/...`.

## API Reference

### Databases

| Method | Path | Description |
|---|---|---|
| `POST` | `/dbs` | Create a database |
| `GET` | `/dbs` | List all databases |
| `GET` | `/dbs/{dbId}` | Get a database |
| `DELETE` | `/dbs/{dbId}` | Delete a database (cascades to containers and documents) |

### Containers (Collections)

| Method | Path | Description |
|---|---|---|
| `POST` | `/dbs/{dbId}/colls` | Create a container |
| `GET` | `/dbs/{dbId}/colls` | List containers |
| `GET` | `/dbs/{dbId}/colls/{collId}` | Get a container |
| `PUT` | `/dbs/{dbId}/colls/{collId}` | Replace container properties (e.g. the indexing policy or `defaultTtl`; id and partition key are immutable) |
| `DELETE` | `/dbs/{dbId}/colls/{collId}` | Delete a container (cascades to documents) |

#### Indexing policies

A custom `indexingPolicy` (included/excluded paths, composite indexes) supplied on container
create or replace is normalized the way Azure does: missing fields are filled with defaults
and composite-index path `order` defaults to `ascending`: then persisted and returned on
container read. The `id` and `partitionKey` of a container are immutable on replace, matching Azure.

Composite indexes are enforced for queries: an `ORDER BY` over two or more properties is only
served when the container has a composite index whose paths match the `ORDER BY` clause exactly
(same properties, same sequence, same length) with sort directions matching either exactly or
exactly inverted on all paths. Queries without such an index fail with `400 BadRequest`
("The order by query does not have a corresponding composite index that it can be served from"),
so code that would break in production fails locally too.

```json
{
  "id": "messages",
  "partitionKey": { "paths": ["/conversationId"], "kind": "Hash" },
  "indexingPolicy": {
    "indexingMode": "consistent",
    "automatic": true,
    "includedPaths": [{ "path": "/*" }],
    "excludedPaths": [{ "path": "/\"_etag\"/?" }],
    "compositeIndexes": [[
      { "path": "/conversationId", "order": "ascending" },
      { "path": "/sequence", "order": "ascending" }
    ]]
  }
}
```

### Documents

| Method | Path | Description |
|---|---|---|
| `POST` | `/dbs/{dbId}/colls/{collId}/docs` | Create a document |
| `GET` | `/dbs/{dbId}/colls/{collId}/docs` | List all documents |
| `GET` | `/dbs/{dbId}/colls/{collId}/docs/{docId}` | Get a document |
| `PUT` | `/dbs/{dbId}/colls/{collId}/docs/{docId}` | Replace a document |
| `DELETE` | `/dbs/{dbId}/colls/{collId}/docs/{docId}` | Delete a document |

#### Items and partition keys

An item is its id and its whole partition key, as in Azure
([Hierarchical partition keys](https://learn.microsoft.com/en-us/azure/cosmos-db/hierarchical-partition-keys)):
the same id under `["t","d1"]` and `["t","d2"]` is two items, and a read, replace, delete or patch sent with one
partition key never reaches the item of the other. Partition key values keep their JSON type, with numbers compared
by value: `"1"` and `1` are different partitions, `1` and `1.0` the same one, and the empty string, `null` and
undefined (`{}`, or a document without the path) are three different partitions. A partition key value must be a
string, number, boolean or `null`; an object or array at a partition key path is refused with `400`.

A transactional batch works in the one logical partition its `x-ms-documentdb-partitionkey` header names, and is
refused with `400` without that header (the SDKs always send it), unless the container's definition names no
partition key path. A bulk request (`executeBulkOperations` in Java, `AllowBulkExecution` in .NET) is not atomic
(`x-ms-cosmos-batch-atomic: false`) and sends no header: each operation runs on its own, in the partition its
`partitionKey` names, and one that fails does not undo the others. An operation that names no partition answers
`400`. Without `x-ms-cosmos-batch-continue-on-error: true`, the operations after a failed one answer `424`.

Items that older floci-az versions stored under the `persistent`, `hybrid` or `wal` storage modes were kept under a
key made of the first partition key value alone, or of an empty value when a transactional batch sent no partition
key header. floci-az moves them to their keys once, when it loads the stored data at startup, one container at a
time, with their change feed positions. Where the old keys held one item twice (stored with `1` and with `1.0`), the
copy written last is kept. An item whose partition key path holds an object or array stays under its old key. Items
the old keys had already overwritten cannot be brought back.

#### Request bodies that do not parse

Create, upsert, replace and patch refuse a body that is not one JSON value of the expected shape (malformed or empty,
the literal `null`, or with text after the value) with `400 BadRequest`, and the stored item is left as it was. A
patch's operations, sent as `{"operations": [...]}` or as the array itself, must be an array of objects. A body
over the item size limit that floci-az cannot parse because of its size, such as one with a string of more than
100,000,000 characters, is refused with `413`, as any other item over the limit.

#### Item size limit

An item may be at most 2 MB, as in Azure:
[Azure Cosmos DB service quotas](https://learn.microsoft.com/en-us/azure/cosmos-db/concepts-limits), "Per-item limits",
gives "Maximum size of an item: 2 MB (UTF-8 length of JSON representation)". Every document write is checked: create,
upsert, replace, patch, and each write in a transactional batch. A write over the limit is refused with `413`, as
[HTTP status codes for Azure Cosmos DB](https://learn.microsoft.com/en-us/rest/api/cosmos-db/http-status-codes-for-cosmosdb)
describes ("413 Entity too large"), and the stored item is left as it was. The error body's `code` is
`RequestEntityTooLarge`. A transactional batch with an item over the limit is refused as a whole with that `413`, not
answered with a `207` per-operation result, and none of its operations is written. Both follow the Azure SDK for
Python's batch test against Azure
([`test_transactional_batch.py`](https://github.com/Azure/azure-sdk-for-python/blob/6671c9f4f72e0dbcaf603d007ce3f0cdcfad9fc3/sdk/cosmos/azure-cosmos/tests/test_transactional_batch.py#L83-L95),
"batch too large").

Neither Learn page settles how the size is measured, so this is floci-az's choice: 2 MB is 2,097,152 bytes
(2^20 × 2), measured on the item as stored, system properties (`_rid`, `_ts`, ...) included.

### Queries

`POST /dbs/{dbId}/colls/{collId}/docs` with header `x-ms-documentdb-isquery: True` (or `Content-Type: application/query+json`).

### Server-side scripts

| Method | Path | Description |
|---|---|---|
| `POST` | `/dbs/{dbId}/colls/{collId}/{sprocs,triggers,udfs}` | Create a script (`409 Conflict` if the id exists) |
| `GET` | `/dbs/{dbId}/colls/{collId}/{sprocs,triggers,udfs}` | List scripts (`StoredProcedures`, `Triggers`, `UserDefinedFunctions`) |
| `POST` | same path, with `x-ms-documentdb-isquery: True` | Query scripts with SQL, for example `SELECT * FROM root r WHERE r.id = @id` |
| `GET` | `/dbs/{dbId}/colls/{collId}/{sprocs,triggers,udfs}/{id}` | Get a script |
| `PUT` | `/dbs/{dbId}/colls/{collId}/{sprocs,triggers,udfs}/{id}` | Replace a script (honours `If-Match`) |
| `DELETE` | `/dbs/{dbId}/colls/{collId}/{sprocs,triggers,udfs}/{id}` | Delete a script |
| `POST` | `/dbs/{dbId}/colls/{collId}/sprocs/{id}` | Execute a stored procedure: **not supported**, see below |

Every script needs an `id` and a string `body`; a trigger also needs `triggerType` (`Pre` or `Post`)
and `triggerOperation` (`All`, `Create`, `Update`, `Delete` or `Replace`), matched case-insensitively
and returned as sent. A missing or invalid field is `400 BadRequest`, on create and on replace, where
the `id` must also match the one in the URL. List and query honour `x-ms-max-item-count` and
`x-ms-continuation`. Responses carry `_rid`, `_self`,
`_etag` and `_ts` like any other Cosmos resource, so SDK code that registers scripts through
`container.getScripts()` (Java), `container.scripts` (Python) or `container.scripts` (JavaScript)
works unchanged.

**Emulator limitation: scripts are never run.** floci-az has no JavaScript runtime:

- Executing a stored procedure that exists fails with `501` and the Cosmos error body
  `{"code":"NotImplemented","message":"Executing stored procedure '<id>' is not supported: ..."}`,
  which every SDK raises as its Cosmos exception (`CosmosException` in Java,
  `CosmosHttpResponseError` in Python). Executing one that does not exist is `404 NotFound`.
- Pre- and post-triggers named on a document request (`x-ms-documentdb-pre-trigger-include`,
  `x-ms-documentdb-post-trigger-include`) are ignored: the write goes ahead without them.
- User-defined functions cannot be called from a query (`udf.name(...)`).

Any other request the emulator does not implement also answers `501` with a
`{"code":"NotImplemented","message":"..."}` body, never an empty response.

## Request / Response Examples

### Create database

```bash
curl -X POST http://localhost:4577/devstoreaccount1-cosmos/dbs \
  -H "Content-Type: application/json" \
  -d '{"id": "mydb"}'
```

### Create container

```bash
curl -X POST http://localhost:4577/devstoreaccount1-cosmos/dbs/mydb/colls \
  -H "Content-Type: application/json" \
  -d '{"id": "items", "partitionKey": {"paths": ["/category"], "kind": "Hash"}}'
```

### Create document

```bash
curl -X POST http://localhost:4577/devstoreaccount1-cosmos/dbs/mydb/colls/items/docs \
  -H "Content-Type: application/json" \
  -H "x-ms-documentdb-partitionkey: [\"electronics\"]" \
  -d '{"id": "laptop-1", "category": "electronics", "name": "Laptop Pro", "price": 1299}'
```

### Query documents

```bash
curl -X POST http://localhost:4577/devstoreaccount1-cosmos/dbs/mydb/colls/items/docs \
  -H "Content-Type: application/query+json" \
  -H "x-ms-documentdb-isquery: True" \
  -H "x-ms-documentdb-query-enablecrosspartition: True" \
  -d '{
    "query": "SELECT * FROM c WHERE c.price > @minPrice ORDER BY c.price DESC",
    "parameters": [{"name": "@minPrice", "value": 500}]
  }'
```

### Query with COUNT

```bash
curl -X POST .../docs \
  -H "x-ms-documentdb-isquery: True" \
  -d '{"query": "SELECT VALUE COUNT(1) FROM c WHERE c.category = '\''electronics'\''"}'
```

Response: `{"_rid": "...", "_count": 1, "Documents": [2]}`

## Self-joins

`JOIN` combines an item with the elements of its own arrays, and never with other items, as described in
[Self-joins](https://learn.microsoft.com/en-us/cosmos-db/query/join):

```sql
SELECT p.name, s.key AS size
FROM products p
JOIN s IN p.sizes
WHERE s.description LIKE "%Large"
```

- Several joins give the cross product, and a join can start from an earlier one (`JOIN pet IN child.pets`).
- An item whose property is missing, or is not an array after `IN`, gives no rows.
- A subquery can take the place of an array: `JOIN (SELECT VALUE s FROM s IN p.sizes WHERE s["order"] >= 3) AS s`.
  As in Azure, it cannot use `ORDER BY` (`SC2202`), `TOP` (`SC2203`) or `OFFSET LIMIT` (`SC2204`).
- Without `IN` (`JOIN p.sizes`), the array is one value and gives one row for each item that has it.
- `ORDER BY` takes a property of the item, not of a joined or iterated value, and cannot be used with `GROUP BY`.

These queries fail with `400 BadRequest`: `SELECT *` over more than one source, and a name the `FROM` clause does not
declare (`SC2001`). So does an expression over a joined value that floci-az does not evaluate, such as arithmetic, once
there is a row to evaluate it for.

## Subqueries

A subquery can stand for a value in `SELECT` and `WHERE`, as described in
[Subqueries](https://learn.microsoft.com/en-us/cosmos-db/query/subquery). It runs once for each row of the outer query
and reads the names that query declares:

```sql
SELECT p.name,
       (SELECT VALUE COUNT(1) FROM c IN p.colors) AS colorsCount,
       ARRAY(SELECT VALUE s.key FROM s IN p.sizes WHERE s["order"] >= 3) AS largeSizes,
       EXISTS(SELECT VALUE t FROM t IN p.tags WHERE t.key = "fabric") AS hasFabric
FROM products p
WHERE (SELECT VALUE COUNT(1) FROM c IN p.colors) >= 5
```

- A scalar subquery `(SELECT ...)` gives its only result. With no result the property is left out, and with more than
  one the query fails with `400 BadRequest`.
- `EXISTS(...)` is `true` when the subquery gives any result, so `EXISTS(SELECT VALUE undefined)` is `false`.
- `ARRAY(...)` gives all the results.
- `ORDER BY`, `TOP` and `OFFSET LIMIT` are refused inside a subquery, as in a [self-join](#self-joins).

A query with a subquery is checked like one with a self-join: a name no `FROM` clause declares fails with `SC2001`, and
an expression floci-az does not evaluate fails with `400 BadRequest` once there is a row to evaluate it for. A subquery
in `GROUP BY` or `ORDER BY`, or in the `SELECT` of a query with `GROUP BY`, is refused as well.

## Supported SQL functions

Full [Azure Cosmos DB SQL grammar](https://learn.microsoft.com/en-us/azure/cosmos-db/nosql/query/overview) implemented in-process.

### Predicates & type checks

| Function | Description |
|---|---|
| `IS_DEFINED(c.field)` | True if the field exists on the document |
| `IS_NULL(c.field)` | True if the field is null or missing |
| `IS_STRING(c.field)` | True if the value is a string |
| `IS_NUMBER(c.field)` | True if the value is a number |
| `IS_INTEGER(c.field)` | True if the value is an integer |
| `IS_BOOL(c.field)` | True if the value is a boolean |
| `IS_ARRAY(c.field)` | True if the value is an array |
| `IS_OBJECT(c.field)` | True if the value is an object |
| `IS_PRIMITIVE(c.field)` | True if the value is a scalar (string, number, bool, or null) |
| `CONTAINS(c.field, 'str' [, true])` | String contains; optional 3rd arg for case-insensitive |
| `STARTSWITH(c.field, 'prefix' [, true])` | String starts-with; optional 3rd arg for case-insensitive |
| `ENDSWITH(c.field, 'suffix' [, true])` | String ends-with; optional 3rd arg for case-insensitive |
| `STRINGEQUALS(c.field, 'val' [, true])` | Case-insensitive equality when 3rd arg is true |
| `REGEXMATCH(c.field, 'pattern' [, 'flags'])` | Regular-expression match |
| `ARRAY_CONTAINS(c.arr, value)` | Array contains value |
| `LIKE` | Pattern matching (`%` wildcard, `_` single char) |

### String functions

| Function | Description |
|---|---|
| `LOWER(c.field)` | Convert to lower case |
| `UPPER(c.field)` | Convert to upper case |
| `LENGTH(c.field)` | String length |
| `CONCAT(s1, s2, ...)` | Concatenate strings |
| `SUBSTRING(s, start, length)` | Extract substring |
| `TRIM(s)` | Remove leading and trailing spaces |
| `LTRIM(s)` / `RTRIM(s)` | Remove leading / trailing spaces |
| `REPLACE(s, old, new)` | Replace occurrences |
| `REVERSE(s)` | Reverse string |
| `INDEX_OF(s, sub)` | Position of first occurrence (−1 if not found) |
| `LEFT(s, n)` / `RIGHT(s, n)` | Extract leftmost / rightmost n characters |
| `TOSTRING(val)` | Convert value to string |
| `STRINGJOIN(separator, arr)` | Join array elements with separator |
| `STRINGSPLIT(s, delimiter)` | Split string into array |

### Math functions

| Function | Description |
|---|---|
| `ABS(n)` | Absolute value |
| `CEILING(n)` | Smallest integer ≥ n |
| `FLOOR(n)` | Largest integer ≤ n |
| `ROUND(n)` | Round to nearest integer |
| `SQRT(n)` | Square root |
| `POWER(base, exp)` | Exponentiation |
| `LOG(n [, base])` | Natural log or log base |
| `LOG10(n)` | Base-10 logarithm |
| `EXP(n)` | e^n |
| `SIGN(n)` | −1, 0, or 1 |
| `TRUNC(n)` | Truncate toward zero |
| `PI()` | π |
| `RAND()` | Random number in [0, 1) |

### Array functions

| Function | Description |
|---|---|
| `ARRAY_LENGTH(arr)` | Number of elements |
| `ARRAY_SLICE(arr, start [, count])` | Extract slice |
| `ARRAY_CONCAT(arr1, arr2, ...)` | Concatenate arrays |

### Conditional

| Function | Description |
|---|---|
| `IIF(condition, trueVal, falseVal)` | Inline if-else expression |

## Upsert

Set `x-ms-documentdb-is-upsert: True` on `POST /docs` to create or silently overwrite. It answers `201` when it
creates the item and `200` when it replaces one, which keeps its `_rid`, as a replace does:

```bash
curl -X POST .../docs \
  -H "x-ms-documentdb-is-upsert: True" \
  -d '{"id": "laptop-1", "category": "electronics", "price": 999}'
```

## Time to live (TTL)

Containers accept Azure's `defaultTtl` property on create and replace (`-1`, or a positive
number of seconds up to `2147483647`; `0` is rejected with `400`, matching Azure). Documents
may override it with their own `ttl` property. Expiry follows the
[Azure TTL semantics](https://learn.microsoft.com/en-us/azure/cosmos-db/time-to-live), measured
from the document's last modification (`_ts`):

| Container `defaultTtl` | Document `ttl` | Result |
|---|---|---|
| absent | anything | TTL disabled: nothing expires |
| `-1` | absent or `-1` | never expires |
| `-1` | `m` | expires `m` seconds after `_ts` |
| `n` | absent | expires `n` seconds after `_ts` |
| `n` | `-1` | never expires |
| `n` | `m` | expires `m` seconds after `_ts` |

```bash
# Create a container whose documents expire after one hour
curl -X POST http://localhost:4577/devstoreaccount1-cosmos/dbs/mydb/colls \
  -H "Content-Type: application/json" \
  -d '{"id": "audit", "partitionKey": {"paths": ["/tenant"], "kind": "Hash"}, "defaultTtl": 3600}'

# Switch TTL off again (omit defaultTtl on replace)
curl -X PUT http://localhost:4577/devstoreaccount1-cosmos/dbs/mydb/colls/audit \
  -H "Content-Type: application/json" \
  -d '{"id": "audit"}'
```

Expired documents vanish from point reads, lists, queries, and transactional batches
immediately (and no longer block re-creating the same id). Physical deletion is lazy: an
expired document is purged when a read next encounters it: mirroring Azure's contract that
expired items leave query results at once while background deletion timing is unspecified.

## Change feed

The NoSQL API serves the change feed in latest-version mode. The Java SDK's `queryChangeFeed` (pull model) and
its change feed processor work, with `handleChanges` and with `handleLatestVersionChanges`; the other SDKs send
the same requests for their pull model.

- Each item appears once, at the position of its last write: an item updated twice shows up once, with its latest
  content. Deletes are not shown, as in Azure's latest-version mode.
- Every write to a container takes the next position in that container's log, persisted with the item, so a
  continuation stays valid across a restart with persistent storage. Recreating a container starts its feed over.
- Start from the beginning, from now, from a continuation, or from a point in time. A partition key limits the
  feed to that logical partition. A container has one partition key range, so a feed range covers all of it.
- The lease container a processor uses is an ordinary container (partitioned by `/id`, as the SDKs expect).

## Storage Mode

```yaml
# docker-compose.yml
environment:
  FLOCI_AZ_STORAGE_MODE: memory
  FLOCI_AZ_STORAGE_SERVICES_COSMOS_MODE: wal    # full durability for Cosmos documents
```

## Environment Variables

| Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_COSMOS_ENABLED` | `true` | Enable or disable Cosmos DB |
| `FLOCI_AZ_SERVICES_COSMOS_MOCKED` | `false` | Master switch: when `true`, no engine containers are started for any API (equivalent to `engines.startup=disabled`). The in-process NoSQL/Table paths are unaffected. |

## Multi-API engines

The API reference above covers the always-on **SQL / NoSQL** endpoint (`{account}-cosmos` and
`{account}-cosmos-nosql`). Floci AZ also emulates the other Cosmos DB APIs through API-specific engines.

All engines are **disabled by default**: enable only the APIs your application uses. Four APIs are
**Docker-backed** (MongoDB, PostgreSQL, Cassandra, Gremlin): they launch a sidecar container on first
request. Two APIs are **embedded** (NoSQL and Table): in-process, no Docker pull, instant startup.

### Docker-backed engines

| Variable                                              | Default | Engine image                     | Native port |
|-------------------------------------------------------|---------|----------------------------------|-------------|
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_MONGODB_ENABLED`    | `false` | `mongo:7`                        | `27017`     |
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_POSTGRESQL_ENABLED` | `false` | `citusdata/citus:12`             | `5432`      |
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_CASSANDRA_ENABLED`  | `false` | `scylladb/scylla:6.2`            | `9042`      |
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_GREMLIN_ENABLED`    | `false` | `tinkerpop/gremlin-server:3.7.8` | `8182`      |

You can override the Docker image or host port for any Docker-backed engine:

| Variable                                              | Description                       |
|-------------------------------------------------------|-----------------------------------|
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_MONGODB_IMAGE`      | Override the MongoDB image        |
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_MONGODB_PORT`       | Override the MongoDB host port    |
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_STARTUP`            | `on-demand` (default) or `eager`  |

**docker-compose.yml example (enable MongoDB and PostgreSQL):**

```yaml
services:
  floci-az:
    image: floci/floci-az:latest
    ports:
      - "4577:4577"
      - "27017:27017"   # MongoDB (Cosmos MongoDB API)
      - "5432:5432"     # PostgreSQL (Cosmos PostgreSQL API)
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    environment:
      FLOCI_AZ_SERVICES_COSMOS_ENGINES_MONGODB_ENABLED: "true"
      FLOCI_AZ_SERVICES_COSMOS_ENGINES_POSTGRESQL_ENABLED: "true"
```

**How it works:** when you first send a request to `/{account}-cosmos-mongo/`, floci-az pulls `mongo:7`
and starts the container. Subsequent requests go directly to the container's native port
(`localhost:27017`). The `/connect` endpoint returns the connection string:

```bash
curl http://localhost:4577/devstoreaccount1-cosmos-mongo/connect
# → {"api":"MONGODB","host":"localhost","port":27017,"connectionString":"mongodb://localhost:27017/","status":"running"}
```

> Do not publish engine ports (`27017`, `5432`, etc.) on the `floci-az` service. Engines are launched as
> sibling containers by the host Docker daemon, so they bind ports directly on the host.

With `FLOCI_AZ_DOCKER_ENDPOINT_MODE=published` (a remote Docker daemon), `host` and the connection string
name the Docker daemon's host and the engine's published port instead of `localhost`.

### Embedded engines: NoSQL and Table API (no Docker)

Both engines run entirely inside floci-az: no Docker pull, no container boot time. Data lives in memory;
restarting floci-az clears it.

| Variable                                              | Default | Backend                                            |
|-------------------------------------------------------|---------|----------------------------------------------------|
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_NOSQL_ENABLED`      | `false` | In-process SQL engine: full Cosmos DB SQL dialect |
| `FLOCI_AZ_SERVICES_COSMOS_ENGINES_TABLE_ENABLED`      | `false` | In-memory OData engine (ConcurrentHashMap)         |

**NoSQL engine**: activating this endpoint enables the same embedded SQL engine already powering
`/{account}-cosmos`. The `/connect` endpoint returns `https://localhost:4577` as the connection URL
(Java SDK requires TLS; enable `FLOCI_AZ_TLS_ENABLED=true` and fetch the runtime cert from `GET /_floci/tls-cert`; see
[Trust the certificate](../terraform.md#2-trust-the-certificate)).

**Table engine**: supported operations: create/delete table · insert/get/replace/merge/delete entity ·
OData `$filter` · `$top` · `$select`. OData operators: `eq`, `ne`, `gt`, `ge`, `lt`, `le`, `and`, `or`, `not`.

```bash
# Enable the Table engine
export FLOCI_AZ_SERVICES_COSMOS_ENGINES_TABLE_ENABLED=true

# Trigger engine activation and retrieve connection string
curl http://localhost:4577/devstoreaccount1-cosmos-table/connect
# → {"api":"TABLE","status":"running","connectionString":"DefaultEndpointsProtocol=http;...","notes":"..."}
```

Use the `host` and `port` from the `/connect` response to build the endpoint, then connect
with `AzureNamedKeyCredential`: the **official Cosmos DB for Table pattern**
([quickstart](https://learn.microsoft.com/en-us/azure/cosmos-db/table/quickstart-java)):

=== "Java"

    ```java
    // official Cosmos DB for Table SDK pattern
    String endpoint = "http://" + host + ":" + port + "/devstoreaccount1-cosmos-table";

    TableServiceClient client = new TableServiceClientBuilder()
        .endpoint(endpoint)
        .credential(new AzureNamedKeyCredential(
            "devstoreaccount1",
            "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw=="))
        .buildClient();
    ```

=== "Python"

    ```python
    from azure.data.tables import TableServiceClient
    from azure.core.credentials import AzureNamedKeyCredential

    credential = AzureNamedKeyCredential("devstoreaccount1",
        "Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==")
    client = TableServiceClient(
        endpoint=f"http://{host}:{port}/devstoreaccount1-cosmos-table",
        credential=credential)
    ```

The `connectionString` field in the `/connect` response is also available for SDK clients that prefer the
Azure Storage connection string format.

## Known Limitations

- **Stored procedures, triggers, and UDFs** are stored but not executed (see [Server-side scripts](#server-side-scripts)).
- **Subqueries** cannot be used in `GROUP BY` or `ORDER BY`, next to `GROUP BY` in `SELECT`, or with an array index (`ARRAY(...)[0]`): see [Subqueries](#subqueries).
- **Change feed** serves latest-version mode only: the all-versions-and-deletes (full fidelity) mode is not emulated.
- **Full-text search, vector search, and geospatial queries** are not supported.
- **RU/s throughput governance and multi-region replication** are out of scope.
- Partition key paths must be a single top-level field (e.g. `/category`), not nested paths.
