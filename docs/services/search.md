# Azure AI Search

Compatible with the `Microsoft.Search` ARM management plane as the `azurerm_search_service` Terraform
resource, the `azure-mgmt-search` SDKs and the `az search service`, `az search admin-key` and
`az search query-key` commands use it, and with index management and documents on the data plane as
`SearchIndexClient`, `SearchIndexerClient` and `SearchClient` of the `azure-search-documents` SDKs use
them. Floci AZ serves search services with their admin and query API keys, the index definitions of each
service, the documents of each index, full-text search over them, and indexers that fill an index from
floci-az's own Blob, Data Lake, Table and Cosmos DB services. The other `az search` command groups are not
served yet: see [Notes & limitations](#notes-limitations).

> **Full-text search, filters, sorting and facets.** A search runs the simple or full Lucene syntax
> with Azure's analyzers, an index's custom analyzers and synonym maps, BM25 scores, highlights,
> scoring profiles and paging, and takes `$filter`, `$orderby` and facets. Vector and hybrid queries,
> the semantic ranker, suggestions and autocomplete are served too. Text and images in vector queries
> are vectorized by a deterministic mock, an OpenAI-compatible endpoint, or the index's own custom
> Web API: see [Vector queries](#vector-queries) and [Semantic ranking](#semantic-ranking).

> **Queries run in a Solr sidecar.** The first search service pulls and starts one shared
> `solr:10.1.0-slim` container, `floci-az-search-default`, and deleting the last one removes it.
> Without Docker, a search answers `503` and everything else works. See [Queries](#queries).

---

## Features

- **Search services**: `Microsoft.Search/searchServices` CreateOrUpdate, Update (`PATCH`), Get,
  Delete, and List by resource group and by subscription. A service is `succeeded` and `running` as
  soon as the `PUT` answers; there is no provisioning delay
- **Admin keys**: `listAdminKeys` and `regenerateAdminKey/{primary|secondary}`. Regenerating one key
  leaves the other untouched
- **Query keys**: `listQueryKeys`, `createQueryKey/{name}` and `deleteQueryKey/{key}`. A new service
  has one unnamed query key, as in Azure. Deleting a key answers `200`, a key the service does not have
  answers `204`, so a repeated delete succeeds, and a missing service answers `404`
- **Name availability**: `checkNameAvailability` reports a taken name as `AlreadyExists` and a
  malformed one as `Invalid`
- **Managed identity**: `SystemAssigned`, `UserAssigned` and `SystemAssigned, UserAssigned`. A
  system-assigned identity gets a `principalId` and `tenantId` that stay stable across updates. Each
  user-assigned identity reads back the `principalId` and `clientId` of the
  [managed identity](managed-identity.md) it names, and one that does not exist is refused with
  `400 FailedIdentityOperation`. Ids a caller sends are read-only and are not echoed
- **Indexes**: create (`POST` and `PUT`), update, get, list with `$select`, and delete, with
  `@odata.etag` and the `If-Match` / `If-None-Match` conditions. Field definitions are validated and
  answered with Azure's attribute defaults; custom analyzers, tokenizers, token filters, char filters
  and normalizers apply (see [Analysis](#analysis)), suggesters are checked and serve suggestions
  and autocomplete, the vector configuration is checked and serves vector queries, and scoring
  profiles and the semantic configuration are stored and answered as they were sent
- **Synonym maps**: create (`POST` and `PUT`), update, get, list with `$select`, and delete, with
  `@odata.etag` and the `If-Match` / `If-None-Match` conditions. Rules are checked as Solr's parser
  reads them, and searches of the fields that name a map expand it. See [Synonym maps](#synonym-maps)
- **Aliases**: create (`POST` and `PUT`), update, get, list and delete. An alias stands for its
  index on the document operations. See [Aliases](#aliases)
- **Vector and hybrid queries**: `vectorQueries` of kind `vector`, `text`, `imageUrl` and
  `imageBinary`, filters before or after the nearest neighbours, thresholds, and Reciprocal Rank
  Fusion with the text query. See [Vector queries](#vector-queries)
- **Semantic ranking**: `queryType: semantic` and `semanticQuery`, with `@search.rerankerScore`,
  captions, answers and debug information. See [Semantic ranking](#semantic-ranking)
- **Suggestions and autocomplete**: `search.suggest` and `search.autocomplete`, in their `GET` and
  `POST` forms, with filters, ordering, highlights and fuzzy matching. See
  [Suggestions and autocomplete](#suggestions-and-autocomplete)
- **Analysis**: `search.analyze` with an analyzer, a tokenizer with token and char filters, or a
  normalizer. See [Analysis](#analysis)
- **Documents**: a batch of `upload`, `merge`, `mergeOrUpload` and `delete` actions, a lookup by key
  with `$select`, and `$count`. Values are checked against their fields and answered in Azure's shapes
- **Indexers**: data sources, indexers and skillsets, with runs on create, on demand and on a
  schedule, reading Blob Storage, Data Lake Gen2, Table Storage and Cosmos DB. Split, merge, shaper,
  conditional, Azure OpenAI embedding and custom Web API skills run, and index projections write the
  chunks. See [Indexers](#indexers)
- **Statistics**: `search.stats` of an index and `servicestats` of the service, with real document,
  indexer, data source and skillset counts

---

## Endpoints

```
PUT/GET/PATCH/DELETE .../providers/Microsoft.Search/searchServices/{name}
GET    /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Search/searchServices
GET    /subscriptions/{sub}/providers/Microsoft.Search/searchServices
POST   /subscriptions/{sub}/providers/Microsoft.Search/checkNameAvailability

POST   .../searchServices/{name}/listAdminKeys
POST   .../searchServices/{name}/regenerateAdminKey/{primary|secondary}
POST   .../searchServices/{name}/listQueryKeys            # GET is accepted too
POST   .../searchServices/{name}/createQueryKey/{keyName}
DELETE .../searchServices/{name}/deleteQueryKey/{key}
```

A service's `properties.endpoint` is `https://{name}.search.windows.net` (the cloud's own search
suffix under `floci-az.cloud`). The data plane is served on that host form and on the path-style
`/{name}-search/` prefix:

```
POST   /{name}-search/indexes
GET    /{name}-search/indexes                        # $select
PUT    /{name}-search/indexes('{index}')             # If-Match, If-None-Match
GET    /{name}-search/indexes('{index}')
DELETE /{name}-search/indexes('{index}')             # If-Match, If-None-Match
GET    /{name}-search/indexes('{index}')/search.stats
GET    /{name}-search/servicestats

POST   /{name}-search/synonymmaps
GET    /{name}-search/synonymmaps                    # $select
PUT    /{name}-search/synonymmaps('{map}')           # If-Match, If-None-Match
GET    /{name}-search/synonymmaps('{map}')
DELETE /{name}-search/synonymmaps('{map}')           # If-Match, If-None-Match

POST   /{name}-search/aliases
GET    /{name}-search/aliases
PUT    /{name}-search/aliases('{alias}')             # If-Match, If-None-Match
GET    /{name}-search/aliases('{alias}')
DELETE /{name}-search/aliases('{alias}')             # If-Match, If-None-Match

POST   /{name}-search/datasources
GET    /{name}-search/datasources                    # $select
PUT    /{name}-search/datasources('{source}')        # If-Match, If-None-Match
GET    /{name}-search/datasources('{source}')
DELETE /{name}-search/datasources('{source}')        # If-Match, If-None-Match

POST   /{name}-search/skillsets
GET    /{name}-search/skillsets                      # $select
PUT    /{name}-search/skillsets('{skillset}')        # If-Match, If-None-Match
GET    /{name}-search/skillsets('{skillset}')
DELETE /{name}-search/skillsets('{skillset}')        # If-Match, If-None-Match
POST   /{name}-search/skillsets('{skillset}')/search.resetskills

POST   /{name}-search/indexers
GET    /{name}-search/indexers                       # $select
PUT    /{name}-search/indexers('{indexer}')          # If-Match, If-None-Match
GET    /{name}-search/indexers('{indexer}')
DELETE /{name}-search/indexers('{indexer}')          # If-Match, If-None-Match
POST   /{name}-search/indexers('{indexer}')/search.run
POST   /{name}-search/indexers('{indexer}')/search.reset
GET    /{name}-search/indexers('{indexer}')/search.status
POST   /{name}-search/indexers('{indexer}')/search.resetdocs
POST   /{name}-search/indexers('{indexer}')/search.resync

POST   /{name}-search/indexes('{index}')/search.analyze

POST   /{name}-search/indexes('{index}')/docs/search.index   # allowUnsafeKeys
GET    /{name}-search/indexes('{index}')/docs('{key}')       # $select
GET    /{name}-search/indexes('{index}')/docs/$count

POST   /{name}-search/indexes('{index}')/docs/search.post.search
GET    /{name}-search/indexes('{index}')/docs        # search, $top, $skip, ... as query parameters

POST   /{name}-search/indexes('{index}')/docs/search.post.suggest
GET    /{name}-search/indexes('{index}')/docs/search.suggest       # search, suggesterName, ...
POST   /{name}-search/indexes('{index}')/docs/search.post.autocomplete
GET    /{name}-search/indexes('{index}')/docs/search.autocomplete  # search, suggesterName, ...
```

`indexes/{index}` is accepted for `indexes('{index}')`, and the same plain form for synonym maps,
aliases, data sources, skillsets and indexers, and `docs/{key}` for `docs('{key}')`. Every request
needs an `api-version`, and every api-version is served the same way, except where a section below
says otherwise.

The shapes below follow `2025-09-01`, but the SDKs send newer versions by default: Python
`azure-search-documents` 12.1.0 and JavaScript `@azure/search-documents` 13.1.0 send `2026-10-01`,
and Java `azure-search-documents` 12.0.1 and .NET `Azure.Search.Documents` 12.0.0 send `2026-04-01`.
These are the versions the compatibility suites run at. Where a version's model differs, the
response follows the request's version (see the `servicestats` counters below).

---

## Quickstart

### Azure CLI

```bash
az group create -n my-rg -l eastus
az search service create -n my-search -g my-rg -l eastus --sku basic

az search service show -n my-search -g my-rg --query endpoint -o tsv
az search admin-key show --service-name my-search -g my-rg
az search query-key create --service-name my-search -g my-rg -n my-app
```

### Python SDK

```python
from azure.core.credentials import AzureKeyCredential
from azure.search.documents.indexes import SearchIndexClient
from azure.search.documents.indexes.models import SearchableField, SearchIndex, SimpleField

client = SearchIndexClient("http://localhost:4577/my-search-search", AzureKeyCredential("<admin key>"))
client.create_index(SearchIndex(name="hotels", fields=[
    SimpleField(name="hotelId", type="Edm.String", key=True),
    SearchableField(name="hotelName"),
]))
print([name for name in client.list_index_names()])
```

The endpoint is the emulator's address followed by `/{service name}-search`. The Python SDK accepts a
plain `http` endpoint and the JavaScript SDK does with `allowInsecureConnection: true`. The Java and
.NET SDKs send an API key over `https` only: use the emulator's TLS endpoint (`FLOCI_AZ_TLS_ENABLED=true`,
with its certificate from `/_floci/tls-cert` trusted).

### Terraform / OpenTofu

```hcl
resource "azurerm_search_service" "search" {
  name                = "my-search"
  resource_group_name = azurerm_resource_group.rg.name
  location            = azurerm_resource_group.rg.location
  sku                 = "basic"
}

output "search_primary_key" {
  value     = azurerm_search_service.search.primary_key
  sensitive = true
}
```

---

## Response shape

The shapes follow the resource-manager spec (`2025-05-01`) and the responses Azure gives the `az`
CLI:

- `PUT` answers `201` on create and `200` on update, with no polling headers
- `location` is answered as a display name (`East US`), while the generic resource listings carry the
  canonical one (`eastus`)
- `provisioningState` is `succeeded` and `status` is `running`, both lowercase
- `tags` is `{}` when the client sent none
- `authOptions` is `{"apiKeyOnly":{}}`, or `null` when `disableLocalAuth` is `true`
- `semanticSearch` defaults to `free`, `publicNetworkAccess` to `Enabled`, and `replicaCount` and
  `partitionCount` to `1`
- `knowledgeRetrieval` (from `2026-03-01-preview`) appears once a client has set it, and is kept across
  later updates
- The keys never appear on the resource: only the key operations return them

---

## Authentication

By default the data plane accepts any `api-key` or `Authorization: Bearer` header, or none, and it
serves a service name that was never created through ARM, as Key Vault does for a vault with no ARM
resource.

With `floci-az.parity-overrides.strict-search-keys` (on from `parity: strict`):

- a service that ARM does not hold answers `403`
- a request with no credential answers `401` with no body and the challenge
  `Bearer authorization="{login}/{tenant}/oauth2/authorize" resource="https://search.azure.com"`, as
  Azure does. The authority is the emulator's own login endpoint: the base URL the caller reached,
  or, for a request to `{service}.search.windows.net` (a host that routes to search, not Entra), the
  configured base URL, in HTTPS when the caller used HTTPS. The audience is the cloud's
  (`https://search.azure.us` and `https://search.azure.cn` in the national clouds)
- an `api-key` must be the primary or secondary admin key of the service. An unknown key answers
  `403` with Azure's message, "The given API key doesn't match service's internal, primary or
  secondary keys." A query key may look up and count documents, the read-only access the spec gives
  it, and is refused with `403` everywhere else: index management and a document batch need an admin
  key. Azure does not document how it answers a query key, so these answers are floci-az's
- a service whose ARM resource has `disableLocalAuth: true` refuses every `api-key` with `403`
- an `Authorization: Bearer` token passes only when the service takes tokens: its `authOptions` is
  `aadOrApiKey`, or it has `disableLocalAuth: true`. A service with the default `apiKeyOnly` refuses
  it with `401`, no body and `Bearer realm="Azure Cognitive Search" error="invalid_token"`, the answer
  Azure gives a token it cannot use
- a token that passes is not validated: `strict-tokens` applies to ARM requests only, and no role
  assignment is checked

| Env var | Default | Description |
|---|---|---|
| `FLOCI_AZ_PARITY_OVERRIDES_STRICT_SEARCH_KEYS` | on from `parity: strict` | Check the service and its admin key on the data plane |

---

## Index definitions

The shapes follow the data-plane spec (`2025-09-01`) and its examples, and a recording of a real
service (Free tier, api-version `2025-09-01`, November 2026) where the spec is silent. The status
codes, error `code` values, `details` and messages below are Azure's, word for word:

- `POST /indexes` answers `201`, or `400 ResourceNameAlreadyInUse` with the detail
  `CannotCreateExistingIndex` for a name that is taken (Azure does not answer `409`). `PUT` answers
  `201` for a new index and `200` for one that exists, always with the definition. A `201` carries a
  `Location` that ends in `?api-version=` and the request's version
- Every definition carries `@odata.etag`, quoted, and the same tag in a strong `ETag` header. The
  tag changes on each write. An update that changes nothing writes nothing: the tag stays, and the
  `200` carries no `@odata.etag` and no `ETag`, as on Azure. `If-Match` and `If-None-Match` take the
  tag quoted, weak (`W/"..."`) or bare, or `*`, and a failed condition answers `412` with an empty
  `code`
- A `GET` of a missing index answers `404` with an empty `code`. A `DELETE` of one answers `404`
  `OperationNotAllowed` with the detail `IndexNotFoundInService`, or `412` when it carries `If-Match`,
  even `If-Match: *`
- A simple field is answered with `searchable`, `filterable`, `retrievable`, `stored`, `sortable`,
  `facetable` and `key`, then `indexAnalyzer`, `searchAnalyzer`, `analyzer`, `normalizer`,
  `dimensions`, `vectorSearchProfile` and `vectorEncoding`, `null` when unset, then `synonymMaps`.
  What the request left out gets Azure's default: `true`, except that only strings and vectors are
  `searchable`, a multi-valued field (a collection, or any simple field under a
  `Collection(Edm.ComplexType)`, however deep) is not `sortable`, a `Edm.GeographyPoint` is not
  `facetable`, a vector field is neither `filterable`, `sortable` nor `facetable`, and a vector field
  is not `retrievable` (the spec: "Default is true for simple fields, false for vector fields")
- A boolean attribute sent as the string `"true"` or `"false"` is read as the boolean, as Azure reads
  it; any other string is refused
- A complex field is answered with its `fields` and no attributes of its own, apart from properties a
  newer api-version adds, which come back as they were sent
- The sections a request leaves out are answered as empty lists or `null`, `description` included, and
  `similarity` as BM25 with `null` parameters. A custom analyzer gains empty `tokenFilters` and
  `charFilters`. `vectorSearch` is answered with `algorithms`, `profiles`, `vectorizers` and
  `compressions`; a profile gains a `null` `vectorizer` and `compression`, and an `hnsw` algorithm the
  default `hnswParameters` (`metric: cosine`, `m: 4`, `efConstruction: 400`, `efSearch: 500`, each
  only where the request left it out) and a `null` `exhaustiveKnnParameters`. An `exhaustiveKnn`
  algorithm gains `metric: cosine` and a `null` `hnswParameters`, floci-az's reading of the spec

A value that does not fit the model, such as `"fields": "id"`, a `synonymMaps` entry that is not a
name, or a body that is not a JSON object, is refused with `400` and an empty `code`. Azure's reader
words it as `Cannot convert the literal '3' to the expected type 'Edm.String'.`, and the body `null` as
`An unexpected 'PrimitiveValue' node was found when reading from the JSON reader. A 'StartObject'
node was expected.` A `PUT` whose body names another index than its URL is refused with `400` and the
code `"400"`, as on Azure. The two names must be the same, letter for letter.

Any other definition is refused with `400 OperationNotAllowed` when:

- the index has no `name`, or the name is not 2 to 128 lowercase letters, digits, dashes and
  underscores, starting with a letter or digit and with no consecutive dashes or underscores, as
  Microsoft's [naming rules](https://learn.microsoft.com/rest/api/searchservice/naming-rules) set out
- it does not have exactly one `key` field (Azure's detail `MissingKeyField`), or the key is not a
  top-level `Edm.String`
- a field name does not start with a letter, holds anything but letters, digits and underscores,
  begins with `azureSearch`, or is used twice at one level
- a field type is not one the spec lists, or `Edm.Single`, `Edm.Half`, `Edm.Int16`, `Edm.SByte` or
  `Edm.Byte` is used outside `Collection(...)`
- a vector field has no `dimensions` from 2 to 4096, or names a `vectorSearchProfile` that
  `vectorSearch.profiles` does not define
- a complex field has no sub-fields, or a simple field has some
- a complex field sets any of `key`, `searchable`, `filterable`, `retrievable`, `stored`,
  `sortable`, `facetable`, `analyzer`, `searchAnalyzer`, `indexAnalyzer` or `normalizer`, even to
  `false`, or a non-empty `synonymMaps`: the spec says they "must be null for complex fields"
- a field other than a string or a vector is `searchable`, a vector field is not `searchable`, or a
  vector field is `filterable`, `sortable` or `facetable`
- a multi-valued field is `sortable`, or a `Edm.GeographyPoint` field is `facetable`
- the key field is not `retrievable` or not `stored`
- a field other than a vector has `stored: false`, or a field with `stored: false` is `retrievable`

An update may add fields, and sub-fields to a complex field. It is refused with
`400 OperationNotAllowed` when it removes a field (`Existing field(s) 'title' cannot be deleted.`,
detail `CannotDeleteExistingField`) or changes the `type`, `key`, `searchable`, `filterable`,
`sortable`, `facetable`, `stored`, `analyzer`, `indexAnalyzer`, `normalizer`, `dimensions`,
`vectorSearchProfile` or `vectorEncoding` of one that exists (`Existing field 'rating' cannot be
changed.`, detail `CannotChangeExistingField`). A field it adds with `stored: false` is refused too, as
`stored: false` is for index creation only. `retrievable`, `searchAnalyzer` and `synonymMaps` may
change, as the spec allows.

An update that adds an analyzer, normalizer, tokenizer, token filter or char filter, or changes a
parameter of `similarity` (such as `k1`), needs `allowIndexDowntime=true`. Without it the update is
refused with `400`, an empty `code` and Azure's message: "An index with the name 'x' in service 'y'
could not be updated. Index update not allowed because it would cause downtime. ...". Sending the
components the index already has needs no parameter, and nor does adding a field. The `similarity`
algorithm cannot change at all: `400`, "Similarity type cannot be changed on existing indexes." An
update that leaves out `similarity` keeps the stored one, and one that leaves out `encryptionKey` or
sends it as `null` keeps the stored key, as the spec says the service "will ignore attempts to set
this property to null". Sending a different key rotates it.

---

## Synonym maps

A map is `{"name", "format": "solr", "synonyms", "encryptionKey"}`: `solr` is the only format, and
`synonyms` holds the rules, one a line. The answers follow the SDK test recordings: `201` on create,
`200` on an update, `204` on delete, `412` for a stale ETag, the map with `@odata.etag` and
`encryptionKey` (`null` when none was sent), and the list in name order.

```
# equivalent terms: each finds the others
wifi, internet, wireless
# an explicit mapping: hotel and motel find inn
hotel, motel => inn
```

A `#` starts a comment only at the start of a line.

- **Rules are checked as Solr's parser reads them.** A rule with a second `=>` is `400
  InvalidRequestParameter`, "Syntax error in line 1: 'a => b => c'. Only one explicit mapping (=>) can
  be specified in a synonym rule.", as recorded. A term that is only blanks (`a, ,b`) is refused in
  floci-az's words. As in Solr, a backslash escapes the next character, empty parts are skipped, so
  `a,,b` is `a, b`, and a line ends at `\r\n`, `\n` or a lone `\r`
- **A missing map** is `404` in Azure's two wordings: "No synonym map with the name 'x' was found in
  service 'y'." on a get, "No synonymMap with the name 'x' was found in a service named 'y'." on a
  delete. A `POST` of a name that is taken is `400 ResourceNameAlreadyInUse`, as for an index
- **Names** follow the index naming rules, and floci-az's message refuses others
- **Quotas are reported, not enforced**: `servicestats` counts the maps against the SKU's quota (see
  [Notes & limitations](#notes-limitations)), and Azure's limit on rules per map is not checked

### Synonyms at query time

A searchable field that names a map in `synonymMaps` expands the terms of a search with its rules:
`internet` finds a document with `wifi`, and `motel => inn` searches `inn` for `motel`. As on Azure,
the rules apply to the query only, so a map update takes effect on the next search without
reindexing. The rules run after the analyzer's lower-casing, so they match whatever the case.

- **A map update applies at once, without reindexing.** The next search of an index writes the new
  rules into its collection in the Solr sidecar and reloads it; no document is sent again, and an
  update with the same rules changes nothing. A map created or deleted after the index named it
  rebuilds the collection instead
- **A deleted map fails the searches of its fields.** As Microsoft Learn documents, a search that
  includes a field whose map is gone answers `404`: one over that field in `searchFields`, or over
  all the searchable fields. A search of other fields, or a filter alone, still runs. A field naming
  a map that was never created answers the same, as nothing records Azure telling the two apart; the
  message is floci-az's. The index itself is accepted either way, and the searches work again once
  the map exists
- **The rules are analyzed as the field's text is**: with its tokenizer, after the analyzer's
  `mapping` and `pattern_replace` char filters (`e-mail` becomes `e_mail` in a rule as in the
  text). A pattern tokenizer's rules are split by its pattern in floci-az, as Solr cannot hand the
  pattern to the rules' tokenizer; under the same limit as a normalizer's pattern, a term that
  needs more is left out of the rules, with a warning in the log. The rules of an n-gram or path tokenizer's field are read with
  the standard tokenizer, and tokenizer options (`maxTokenLength`) are not applied to rules. Other
  char filters, and token filters before the synonyms (`lowercase` aside), do not touch the rules
- **Language analyzers** apply synonyms when floci-az writes out their chain: the `xx.lucene` and
  `xx.microsoft` analyzers of English, French, German, Spanish, Italian, Portuguese (both), Catalan,
  Turkish, Dutch, Swedish, Danish, Norwegian, Finnish, Russian, Hungarian, Romanian, Basque and
  Armenian. A field with another language analyzer and a synonym map searches without the map
- **Terms without a letter or a digit** (`&`, `-`) are left out of the rules a search uses, and so
  are terms of digits alone on a field whose analyzer splits on letters (`simple`, `stop`, the
  `letter` and `lowercase` tokenizers). A mapping left with an empty side goes with them. The
  tokenizer would break such a term into no token, and Solr would then refuse the whole map. The map
  itself keeps its rules as they were sent

---

## Aliases

An alias maps its name to one index (`indexes` holds exactly one name, as the spec allows) and can
be used in place of the index name on the document operations: lookup, `$count`, `search.index`,
search, suggest and autocomplete. Pointing the alias at another index with a `PUT` moves those
operations at once. Aliases are stable from api-version `2026-04-01`; every api-version is served the
same way. The answers, codes and messages are Azure's, from the SDK test recordings:

- An alias is answered as `name` and `indexes` only: no `@odata.etag` and no `ETag` header, in the
  body or on any operation. `If-Match` and `If-None-Match` are honoured, but as no tag is ever
  answered, only `*` can match
- A name must be lowercase letters, digits and dashes, not starting or ending with a dash, and at
  most 128 characters: `400 InvalidName` with the detail `InvalidIndexAliasName`
- An alias of a missing index, or of more than one, answers `400 InvalidRequestParameter`
  (`Index alias was not valid for creation.`) with the detail `InvalidIndexAliasMapping`. A `POST` of
  a name that is taken answers `400 ResourceNameAlreadyInUse` with the detail
  `CannotCreateExistingIndexAlias`
- A `GET` or `DELETE` of a missing alias answers `404 OperationNotAllowed` with the detail
  `IndexAliasNotFoundInService`
- An index that an alias maps to cannot be deleted: `400 OperationNotAllowed` with the detail
  `CannotDeleteIndex`, naming the aliases. Move or delete them first
- An alias is not an index: `GET /indexes('{alias}')` and the index's statistics and analysis answer
  `404` for it. An index and an alias of the same name can both exist; the index is served first
- `servicestats` counts the aliases in `aliasesCount` where the api-version has it (see
  [Notes & limitations](#notes-limitations)), with no quota

---

## Indexers

An indexer reads a data source, maps each item onto an index's fields, runs a skillset over it, and
merges or uploads the documents. It runs in the background when it is created or changed (unless
`disabled`), on `search.run`, and on its `schedule`. `search.status` answers its last result and up
to 50 earlier ones, newest first, with `itemsProcessed`, `itemsFailed`, `errors`, `warnings` and the
tracking state. The shapes, the defaults a read fills in, and the texts of a missing indexer, data
source or skillset, an unknown data source type, and a skill the api-version does not have are
Azure's, from the SDK test recordings.

```python
from azure.core.credentials import AzureKeyCredential
from azure.search.documents.indexes import SearchIndexerClient
from azure.search.documents.indexes.models import (
    SearchIndexer, SearchIndexerDataContainer, SearchIndexerDataSourceConnection)

client = SearchIndexerClient("http://localhost:4577/mysearch-search", AzureKeyCredential("key"))
client.create_data_source_connection(SearchIndexerDataSourceConnection(
    name="docs", type="azureblob", connection_string="UseDevelopmentStorage=true",
    container=SearchIndexerDataContainer(name="docs")))
client.create_indexer(SearchIndexer(name="docs", data_source_name="docs", target_index_name="docs"))
print(client.get_indexer_status("docs").last_result.status)   # success, once the first run is done
```

### Data sources

Every type of api-version `2026-04-01` is stored; floci-az's indexers read these four from its own
services, in-process. The connection string names the account. Its credential is not checked, except
for storage with `parity-overrides.strict-storage-keys` (on from `parity: strict`): then an `AccountKey`
must be a current key of the account (`UseDevelopmentStorage=true` the development key), and a
`SharedAccessSignature` must be within its time window and, for an account SAS, signed by a current
key; a connection string with neither (only a `ResourceId`, an identity) fails the run. It is never answered (`"credentials": {"connectionString": null}`, as in Azure), and an update
that sends `<unchanged>` keeps it.

| Type | Connection string | `container` | Change detection |
|---|---|---|---|
| `azureblob`, `adlsgen2` | `AccountName=`, a `BlobEndpoint`/`DfsEndpoint`, `UseDevelopmentStorage=true`, or `ResourceId=` | the container; `query` is a folder | Last-Modified |
| `azuretable` | `AccountName=`, a `TableEndpoint`, `UseDevelopmentStorage=true`, or `ResourceId=` | the table; `query` is an OData filter | `Timestamp` |
| `cosmosdb` | `AccountEndpoint=...;Database=...`, or `ResourceId=...;Database=...` | the container; `query` is the SQL query (`SELECT * FROM c ORDER BY c._ts` by default) | `_ts`, with a high water mark policy on `_ts`; `@HighWaterMark` is bound |

An endpoint with a path names its account by the first path segment, as floci-az's path-style URLs do
on any host (`http://localhost:4577/acct`, `http://host.docker.internal:4577/acct-cosmos`); one without
a path names it by the host's first label (`https://acct.blob.core.windows.net`). A source that cannot be read (a
missing container, table or database) fails the run with `transientFailure` and a message. The
`SoftDeleteColumnDeletionDetectionPolicy` deletes the documents its column marks, for every source; a
blob read into many documents (`jsonArray`, `jsonLines`, `delimitedText`, `markdown` one-to-many)
deletes every document keyed from its path, unless a field mapping sets the key. The
`NativeBlobSoftDeleteDeletionDetectionPolicy` is stored and has no effect: the indexer does not look at
the blobs that Blob Storage has soft-deleted, so a deleted blob leaves its document in the index (delete it
yourself, or use a soft delete column).

**Blobs** give `metadata_storage_name`, `_path`, `_content_type`, `_size`, `_last_modified`,
`_content_md5` and `_file_extension`, the blob's user metadata, `metadata_content_type`, and the
content, as `parameters.configuration` says (Learn's names): `parsingMode` `default` or `text` (into
`content`; HTML is read as its text), `json`, `jsonArray` (with `documentRoot`), `jsonLines`,
`delimitedText` (`firstLineContainsHeaders`, `delimitedTextHeaders`, `delimitedTextDelimiter`; a quoted
value may hold the delimiter, line breaks and doubled quotes, and a quote left open fails the blob) and
`markdown` (`markdownParsingSubmode` `oneToMany` or `oneToOne`, `markdownHeaderDepth`), and
`dataToExtract`, `indexedFileNameExtensions`, `excludedFileNameExtensions` and
`failOnUnsupportedContentType`. The modes that make several documents of one blob give each an
`AzureSearch_DocumentKey`. A blob whose metadata has `AzureSearch_Skip=true` is left out, and one with
`AzureSearch_SkipContent=true` is indexed with its metadata only. A blob whose content cannot be parsed
(JSON that is not, say) is an item error named `DocumentParsing`; with `failOnUnprocessableDocument`,
it ends the run with `transientFailure`. A blob's content is read when its batch comes, so a run holds
one batch of content at a time; a table's entities and a Cosmos DB query's documents are read whole when
the run starts.

**Tables** give each entity's properties, with `Edm.Int64` values as numbers, and a `Key` of
PartitionKey and RowKey joined with no separator, as Learn describes it (PartitionKey `1` and RowKey
`1_123` give `11_123`). So, as in Azure, two entities can share a key (`ab` and `c`, `a` and `bc`); map a
field of your own onto the index key to avoid it.

**Cosmos DB** gives the query's documents as they are. With a high water mark policy on `_ts`, a later
run reads the documents changed from the second of the last change on (`_ts` counts whole seconds, so that
second is read again, as Learn's `_ts >= @HighWaterMark` does): a query that takes `@HighWaterMark` filters
them itself, any other is filtered by floci-az, and a row without `_ts` (a query that leaves it out) is
read every time.
A query ordered by `_ts` (the default one is, and `assumeOrderByHighWaterMarkColumn: true` says so for
any) keeps the progress of a run that stops: the next run starts after the last `_ts` all of whose
documents were written.

### Field mappings and keys

A source field fills the index field of the same name, then `fieldMappings` apply, with Learn's
mapping functions: `base64Encode`, `base64Decode` (both URL-token encoded by default, as .NET's
`HttpServerUtility` writes it), `urlEncode`, `urlDecode`, `extractTokenAtPosition`,
`jsonArrayToStringCollection` and `fixedLengthEncode`. A string that reads as its field's number or
boolean type is converted. When nothing fills the key, it comes from the source: a blob's
`metadata_storage_path`, base 64 encoded (or `AzureSearch_DocumentKey`), a table's `Key`, base 64
encoded, or a Cosmos document's `id`. A document the index cannot take fails alone, as an item
error, and so does an item that cannot be read or enriched; `maxFailedItems` and
`maxFailedItemsPerBatch` (whole numbers, both 0 by default, `-1` for no limit) end the run with
`transientFailure` once they are passed. `batchSize` is 10 for blobs and 1000 otherwise. Every error
and warning is counted in `itemsFailed` and the history, and the first 100 of each are kept in a run's
`errors` and `warnings` (floci-az's own number).

### Skills

A skillset runs over each item's enrichment tree, as Learn describes it: `/document` holds the
source fields, a skill runs once per node its `context` names (`/document/pages/*` for each page),
reads its inputs from paths or `=` expressions, and adds its outputs under that node. Skills run in
the order their inputs need. `outputFieldMappings` take values from the tree. These skills run,
offline and deterministically:

| Skill | What floci-az does |
|---|---|
| `SplitSkill` | `pages` of at most `maximumPageLength` characters (300 to 50000, 5000 by default), cut at sentence ends, else word ends, with `pageOverlapLength` (less than half a page) and `maximumPagesToTake`; or `sentences`. A `unit` of `azureOpenAITokens` counts words. A skillset outside these limits, which Learn gives, is refused |
| `MergeSkill` | inserts `itemsToInsert` at their `offsets` between `insertPreTag` and `insertPostTag`, or appends them |
| `ShaperSkill` | builds an object of its inputs, nested inputs and `sourceContext` included |
| `ConditionalSkill` | `whenTrue` or `whenFalse` by `condition`; expressions take `$(path)`, literals and the arithmetic, comparison and logical operators |
| `AzureOpenAIEmbeddingSkill` | the [vectorizer](#vector-queries)'s mock embedding, or the proxy endpoint in `proxy` mode, of `dimensions` (else 1536, or 3072 for `text-embedding-3-large`; a skillset with more than its model's, or under 1, is refused) |
| `WebApiSkill` | calls its `uri` with Learn's `{"values": [{"recordId", "data"}]}`, for each document in batches of `batchSize` of its records (Azure batches records across documents), one call at a time; a record's `errors` fail the document and its `warnings` are kept, and so does a response with no record for it, two for it, or a `data` that is no object |

Any other skill is stored and skipped: its outputs are missing and the run has a warning named
`Enrichment.{skill}`. `indexProjections` write one document per node of each selector's
`sourceContext` into its index, with the parent's key in `parentKeyFieldName`; the key of a
projected document is the parent's key, the context's last named segment and the element numbers
(`{parent}_pages_0`); a later selector into the same index from a context of the same name adds its
position (`{parent}_pages-2_0`). Each mapping needs a `name` and a `source` or nested `inputs`.
`skipIndexingParentDocuments` leaves the parents out. `knowledgeStore` and
`cognitiveServices` are stored, not used.

---

## Analysis

An index's `analyzers`, `tokenizers`, `tokenFilters`, `charFilters` and `normalizers` apply as Azure
applies them. Each custom component runs the Lucene component it is named after, with its options,
in the index's Solr collection: a `CustomAnalyzer` is its char filters, tokenizer and token filters
in order, and the `PatternAnalyzer`, `StandardAnalyzer` and `StopAnalyzer` types take their options.
Word lists (stopwords, keep words, protected words, mappings, stemmer overrides, synonyms) go into the
collection as files. These run differently, as the Solr image has nothing that matches them:

- `microsoft_language_tokenizer` and `microsoft_language_stemming_tokenizer` tokenize as
  `standard_v2`
- `tokenChars` of the n-gram tokenizers is not applied
- a path hierarchy tokenizer drops a path longer than its `maxTokenLength`, as Learn documents, with
  a length filter after it
- the `haasePhonetik` encoder runs as `cologne`, and the Snowball `kp` and `lovins` stemmers, gone
  from Lucene 10, run as `dutch` and `porter`
- `unique` removes duplicates at the same position only, whatever `onlyOnSamePosition` says
- the `sorani` stopword list is empty
- a pattern capture filter with several patterns captures with their alternation
- a component an analyzer names that is neither predefined nor defined in the index is left out

An option Lucene would refuse is refused when the index is created or updated, with `400`, an empty
`code` and floci-az's words, so that Solr can always build the index:

- a value of the wrong type (a number for `flags`, a string for a word list), and a word list entry
  that spans lines
- a `pattern` (or a `patterns` entry) that is not a valid regular expression, a missing pattern of a
  pattern replace filter, a replacement with a trailing backslash or a `$` that names no group, and a
  pattern tokenizer's `group` that is not a group of its pattern
- a number outside the 32-bit range the spec gives every option, a `minGram` under 1 or above `maxGram`, a `minShingleSize` under 2 or above `maxShingleSize`, a
  length filter's `min` above its `max`, a `maxTokenCount` under 1, and a `maxTokenLength`, gram,
  shingle, word or truncation size outside 1 to 300. 300 is Azure's limit everywhere the spec states
  one; for shingles it is floci-az's
- a path hierarchy `delimiter` or `replacement` that is not one character, and a negative `skip`
- a dictionary decompounder without words, a mapping without `=>`, with nothing before it, or of a
  key mapped twice, and a synonym filter rule Solr cannot parse

If Solr still refuses an index's schema, its searches answer `503` until the index or one of its
synonym maps changes; floci-az does not try to build it again on every query. A document Solr
refuses (a term over Lucene's limit that a custom analyzer leaves whole) also answers `503`, but the
next search builds the index again, so fixing or deleting the document is enough.

### Normalizers

Normalizers run in floci-az itself, on the values of filterable, sortable and facetable strings and
on the literals compared with them. The predefined `lowercase`, `uppercase`, `asciifolding`,
`elision` and `standard` follow Lucene's filters. A custom normalizer runs its char filters (the
index's `mapping` and `pattern_replace` ones), then its token filters: those five, the index's own
`asciifolding` and `elision` filters with their options, and `arabic_normalization`, `cjk_width`,
`german_normalization`, `persian_normalization`, `scandinavian_normalization` and
`scandinavian_folding`. `hindi_normalization`, `indic_normalization` and `sorani_normalization` are
not applied. A `pattern_replace` char filter's pattern may read up to 10 million characters of one
value (a few tens of milliseconds); a value that needs more (a pattern that backtracks without end)
is left as it is, with a warning in the log, so one slow pattern cannot hold up the index. The limit
is a count, not a time, so the same value always comes out the same: a document's value and a
filter's literal agree, and the other values are normalized as usual.

### search.analyze

```bash
curl -X POST "$EP/indexes('hotels')/search.analyze?api-version=2025-09-01" -H "api-key: $KEY" \
  -H "Content-Type: application/json" \
  -d '{"text": "One two", "analyzer": "whitespace"}'
# {"@odata.context": ".../$metadata#Microsoft.Azure.Search.V2025_09_01.AnalyzeResult",
#  "tokens": [{"token": "One", "startOffset": 0, "endOffset": 3, "position": 0},
#             {"token": "two", "startOffset": 4, "endOffset": 7, "position": 1}]}
```

A request names exactly one of `analyzer`, `tokenizer` (with `tokenFilters` and `charFilters` if it
wants) or `normalizer`, each predefined or defined in the index. The tokens, offsets and positions
are Lucene's, as the SDK test recordings show them. A normalizer answers the whole text as one token.

- An analyzer or a tokenizer runs in the Solr sidecar and answers `503` without it, as a search does.
  A normalizer needs no sidecar
- Analysis runs in one Solr collection of its own, not the index's: it never waits for the index's
  documents to be indexed, and works even when Solr could not build the index. Each analysis becomes
  a field type of that collection, kept for the next request: up to 32 across all indexes, past
  which the least recently used goes. After 128 types the collection is made again, which also
  clears the word lists the deleted types left
- A request without `text`, with none or more than one of the three, with filters but no
  `tokenizer` (the spec allows them with a tokenizer only), or with a name the index does not know is `400` with an empty `code`, in floci-az's
  words. An index that does not exist is `404`

---

## Documents

The operations follow the data-plane spec (`searchindex.json`, `2025-09-01`), and where it is silent the
recording of a real service the index definitions follow. The status codes, error codes, `details` and
messages below are Azure's, word for word.

A batch, `POST docs/search.index` with `{"value": [...]}`, answers each action with its `key`,
`status`, `errorMessage` and `statusCode`: `201` for a document it created, `200` for one it updated or
deleted. It answers `200` when every action succeeds and `207` when one fails.

- `upload` replaces the whole document. An action with no `@search.action` is an `upload`
- `merge` replaces the fields it sends, and an explicit `null` clears one. A collection is replaced
  whole, and a complex field that is not a collection merges field by field: merging
  `address: {city}` keeps `address.postcode`. A `merge` of a key that does not exist fails that
  action alone: `404`, `Document not found.`
- `mergeOrUpload` merges into a document that exists, and uploads one that does not
- `delete` answers `200` whether or not the document exists
- two actions on one key run in order, and the last one wins
- a string that would be one indexed term over Lucene's 32766 UTF-8 bytes fails that action alone,
  with `400` and `Field 'title' contains a term that is too large to process. ...`: the whole value
  of a filterable, sortable or facetable field is one term, and so is what the `keyword`,
  `whitespace` and `pattern` analyzers do not split. This message is not yet checked against Azure

Everything else that is wrong refuses the whole batch with `400`, and nothing in it is written:

- a value that does not fit its field, an unknown field, or a `null` inside a collection, with an
  empty `code`: `Cannot convert the literal 'not-a-number' to the expected type 'Edm.Double'.`,
  `The property 'x' does not exist on type 'search.documentFields' ...`
- an action that is not one of the four, a key that is missing or not valid, or a vector whose length
  is not its field's `dimensions`, with a code, a `details` entry and the position of the action:
  `The request is invalid. Details: actions : 0: Document key cannot be missing or empty.`
- a batch with no actions (`MissingRequiredParameter`)

A key holds letters, digits, `_`, `-` and `=`, does not start with `_`, and is at most 1024
characters. `allowUnsafeKeys=true` lifts the rule on characters, as Azure's message offers. Keys are
case-sensitive: `Case` and `case` are two documents.

Values are kept and answered as Azure answers them:

- an `Edm.Double` takes a number or the strings `"NaN"`, `"INF"` and `"-INF"`, which come back as
  those strings
- an `Edm.Int32` out of range is refused, and so is an `Edm.Int64` sent as a string
- an `Edm.DateTimeOffset` comes back in UTC with a `Z`, to the millisecond, with no fraction when there
  is none: `2026-01-02T12:00:00+02:00` is answered as `2026-01-02T10:00:00Z`
- an `Edm.GeographyPoint` is GeoJSON. Azure accepts one with any `crs` or none, and answers it with
  WGS 84's (`"crs": {"type": "name", "properties": {"name": "EPSG:4326"}}`), the coordinates unchanged.
  A longitude outside -180 to 180 or a latitude outside -90 to 90 is refused, as in a filter, a sort or a
  scoring parameter

A lookup, `GET docs('{key}')`, answers every retrievable field in the order of the index. A field the
document does not have is `null`, an empty collection `[]`. A field with `retrievable: false`, such as
a vector field by default, is left out. `$select` answers the fields it names, `address/city` for a
sub-field, and refuses a field that is not retrievable or does not exist with `400`. A document that
does not exist is `404` with no body, as on Azure. `docs/$count` answers the bare number as
`text/plain; charset=utf-8`.

Deleting an index deletes its documents, and so does deleting its service or resetting the emulator.

---

## Queries

`POST docs/search.post.search` takes the request body of the spec, and `GET docs` the same request as
query parameters (`search`, `$top`, `$skip`, `$count`, `$select`, `searchFields`, `highlight`, ...).
Lookups and `$count` do not need the engine.

| Request | Served |
|---|---|
| `search` | The simple syntax (`queryType: simple`, the default): `+`, `\|`, `-`, `"phrase"`, `prefix*`, `( )` and `\` escapes. `*` or no text matches every document |
| `queryType: full` | The full Lucene syntax: `field:term`, `address/city:term`, `AND`/`OR`/`NOT`, fuzzy `term~1`, proximity `"a b"~3`, boosts `^2`, wildcards and `/regex/`. A field must be searchable |
| `searchMode` | `any` (the default) or `all`. As on Azure, `wifi -luxury` in `any` mode matches what has `wifi` or lacks `luxury` |
| `searchFields` | Searchable fields to search, `address/city` for a sub-field, also in complex collections |
| `$filter` | OData filters: see [Filters](#filters) |
| `$orderby` | Up to 32 clauses of sortable fields, `search.score()` and `geo.distance(field, geography'POINT(lon lat)')`, each `asc` (the default) or `desc`. Ties are broken by score, highest first. A null sorts first ascending and last descending |
| `facets` | See [Facets](#facets). `facets: []` asks for none |
| `scoringProfile`, `scoringParameters` | Text `weights` boost the fields, and `freshness`, `magnitude`, `distance` and `tag` functions boost the score: see [Scoring functions](#scoring-functions). The index's `defaultScoringProfile` applies when none is named |
| `highlight`, `highlightPreTag`, `highlightPostTag` | `@search.highlights` per field, `<em>` and `</em>` by default; custom tags are set together; a highlighted field must be searchable. Up to five highlights per field, or as many as a suffix says: `description-10` |
| `$top`, `$skip`, `$count`, `$select` | 50 results by default and 1000 at most, `$skip` up to 100000. Past 1000, or under a `$top` larger than a page, the response carries `@search.nextPageParameters` (POST) or `@odata.nextLink` (GET), which the SDKs follow, up to the `$skip` limit |
| `minimumCoverage` | From 0 to 100; answered with `@search.coverage: 100` |
| `vectorQueries`, `vectorFilterMode` | See [Vector queries](#vector-queries) |
| `queryType: semantic`, `semanticConfiguration`, `semanticQuery`, `answers`, `captions`, `semanticMaxWaitInMilliseconds`, `semanticErrorHandling` | See [Semantic ranking](#semantic-ranking) |
| `debug` | `vector`, `semantic` or `all`: `@search.documentDebugInfo` per hit, see below |
| `sessionId`, `scoringStatistics` | Accepted |

A hit carries `@search.score` and the document's retrievable fields, read from the emulator's own
store, so values come back exactly as a lookup answers them.

Text is analyzed as on Azure. `standard.lucene` (the default), `standardasciifolding.lucene`,
`simple`, `stop`, `whitespace`, `keyword`, `pattern` and the `xx.lucene` language analyzers run their
Lucene counterparts, and `analyzer` or `indexAnalyzer`/`searchAnalyzer` apply as the index says.
Scores are Lucene's BM25 with the index's `k1` and `b`, or the classic similarity.

Refused with `400`:

- `geo.intersects` in a filter: `FeatureNotSupportedInService`
- a field in `searchFields` or `highlight` that does not exist or is not searchable, a `$select`
  field that is not retrievable, an unknown scoring profile, a missing scoring parameter, a value of
  the wrong type or out of range, and a query the full syntax cannot parse
- a `$filter` or `$orderby` that does not parse, names a field that does not exist or is not
  filterable or sortable, or breaks a rule below: Azure's `Invalid expression: ...` message, ending with
  `Parameter name: $filter` (or `$orderby`), and an empty `code`
- a facet on a field that is not facetable, or with a parameter Azure does not take

A document is searchable as soon as its batch answers: there is no indexing delay.

### Filters

A `$filter` is OData as Azure reads it: `eq`, `ne`, `gt`, `ge`, `lt`, `le`, `and`, `or`, `not` and
parentheses, where `not` binds tighter than a comparison and `and` tighter than `or`. A field must be
`filterable`; `address/city` names a sub-field. A filter takes up to 1000 comparisons and 100 levels
of parentheses, `not` and lambdas; Learn warns of a limit at hundreds of clauses without naming it, so
these numbers and their messages are floci-az's.

- **Constants:** `'text'` (with `''` for a quote), numbers, `true`/`false`, `null`, dates such as
  `2026-01-02T10:00:00Z` or with an offset, `INF`, `-INF`, `NaN` and `geography'POINT(lon lat)'`. The
  constant may stand on either side
- **Strings** compare the whole value, letter for letter, after the field's `normalizer`
  (see [Normalizers](#normalizers)); `gt` and the others compare ordinally. A bare boolean field is a test of itself
- **Null:** `eq null` matches a document without a value, and `ne` is true for one, so
  `rating ne 4` matches it. Only `eq` and `ne` take `null`. A `NaN` is a value, so `ne null` finds it,
  but it equals nothing and is neither less nor greater than anything
- **Collections** are tested with `any` and `all`: `tags/any(t: t eq 'wifi')`, `tags/any()` for a
  non-empty one, `rooms/any(r: r/type eq 'Suite' and r/price lt 100)`, which needs one room that is
  both, and lambdas inside lambdas. Azure's rules for what a lambda may hold apply, with its messages:
  strings take `eq` and `search.in` joined by `or` in `any`, and `ne`, `not eq` and `not search.in`
  joined by `and` in `all`; numbers and dates take any comparison in Disjunctive Normal Form in `any`
  and Conjunctive Normal Form in `all`; `geo.distance` takes `lt`/`le` with `or` in `any` and
  `gt`/`ge` with `and` in `all`
- **Functions:** `search.in(field, 'a, b')` (space and comma delimit, or the third argument),
  `search.ismatch(text, fields, queryType, searchMode)`, which filters by a full-text query, and
  `search.ismatchscoring`, which also adds to the score; `geo.distance(field, point)` in kilometres

### Facets

A facet expression is a facetable field and its parameters, `"rating,interval:1"`; the GET form
repeats `facet=`. The response carries `@search.facets`, with one list of buckets per expression.

- **Values:** `{"count": n, "value": v}`, the 10 most frequent first; `count:N` asks for more (`0`
  for all), and `sort:count`, `-count`, `value` or `-value` orders them
- **Ranges:** `values:2|4` gives `{"to": 2}`, `{"from": 2, "to": 4}` and `{"from": 4}`, each `from`
  included and each `to` excluded; the values must ascend. A date bound is written with milliseconds
  (`2000-01-01T00:00:00.000Z`) and a bound on a `Double` field as a double (`2.0`), as Azure writes them
- **Intervals:** `interval:N` for a number, a whole number greater than zero, or `minute`, `hour`, `day`, `week`, `month`, `quarter`
  or `year` for a date, with `timeoffset:+02:00` to bucket in another offset. Only buckets that hold
  a document are answered, as `{"count": n, "value": start}`
- `count` and `sort` do not combine with `values` or `interval`. A sub-field of a complex
  collection, such as `rooms/type`, counts each document once per value

### Scoring functions

A scoring profile's `functions` multiply the text score. Each one maps its field's value to a
closeness between 0 and 1 (`freshness`: 1 now, 0 at `boostingDuration`; `magnitude`: 0 at
`boostingRangeStart`, 1 at `boostingRangeEnd`, beyond it 1 with `constantBoostBeyondRange`;
`distance`: 1 at the point of the `referencePointParameter`, 0 at `boostingDistance` km; `tag`: 1 when
the field holds one of the tags of the `tagsParameter`), shapes it by the `interpolation`, and
contributes `boost - 1` times that. `functionAggregation` combines the contributions (`sum`,
`average`, `minimum`, `maximum` or `firstMatching`), and the score is multiplied by one plus the
result. A document without a value keeps its score. `scoringParameters` are `name-value`, a point
`here--122.1,47.6` as longitude and latitude.

### Vector queries

A vector field (`Collection(Edm.Single)`, `Edm.Half`, `Edm.Int16`, `Edm.SByte`, or `Edm.Byte` with
`vectorEncoding: packedBit`) is searched with `vectorQueries`:

| Kind | Searches with |
|---|---|
| `vector` | `vector`, as many numbers as the field's `dimensions` (a packed-bit field takes one byte per eight) |
| `text` | `text`, vectorized by the field profile's vectorizer |
| `imageUrl`, `imageBinary` | `url` or `base64Image`, vectorized by the field profile's vectorizer. floci-az downloads an `imageUrl` itself, up to 16 MB, from public addresses only unless `allow-private-image-urls` is set |

Each query names its `fields`, comma-separated, and `k` nearest neighbours (50 by default). `weight`,
`exhaustive`, `oversampling`, `filterOverride` and `threshold` (`vectorSimilarity` or `searchScore`)
are taken. `oversampling` is refused, in floci-az's words, on a field whose profile has no compression
that rescores with the original vectors, as the REST reference permits it only there; where it is
taken it changes nothing, as compression is not applied. Vector values must be finite and fit the
field's element type (`Edm.Single` a float's range, `Edm.Half` up to 65504, whole numbers in range for
the integer types), in queries, in uploaded documents and in a vectorizer's answer.

- **Scores.** A single ranked list answers Azure's scores, as the SDK recordings show them for cosine:
  `1 / (2 - cosine)`. `euclidean` and `hamming` score `1 / (1 + distance)`, and `dotProduct`
  `1 / (2 - product)` up to 1 and the product itself above it (no recording uses these three, and Learn
  gives no formula). The recorded single-vector, filtered, multi-vector and multi-field queries of the
  .NET SDK answer Azure's scores to five decimals
- **Fusion.** Two or more lists (each field of each vector query, and the text query when the request
  has `search` text) are fused by Reciprocal Rank Fusion: a document scores `weight / (60 + rank)` in
  each list it is in, rank counted from 0, summed. The text query takes part with its best 1000 matches.
  `$orderby` reorders the fused documents, facets count them, and highlights mark the text query's terms.
  The sort and the facets take the fused documents as each query admitted them, by the request's
  `filter` or its own `filterOverride`
- **Filters.** `vectorFilterMode: preFilter` (the default) filters before the nearest neighbours are
  found, `postFilter` after, so it may answer fewer than `k`. `strictPostFilter`, a preview mode, is
  served from api-version `2025-08-01-preview`, the first preview whose spec lists it; a stable
  api-version refuses it with Azure's recorded message (`2026-04-01`; `2026-10-01` no longer lists it).
  It filters the global top `k`, which on one shard is what `postFilter` does, so the two answer alike
  here. Azure's `postFilter` filters each shard's
  nearest neighbours before merging them; floci-az holds an index in one Solr collection, so it filters
  as a single-shard service does, and a selective filter with a small `k` can answer fewer documents
  than a multi-shard Azure service would
- **Exact comparison.** `hnsw` fields are searched in Solr's HNSW graph. An `exhaustiveKnn` field, a
  `hamming` field and an `exhaustive: true` query compare every stored vector exactly: the documents the
  filter keeps are read from Solr a page at a time and only the best `k` are kept, so a large index
  makes such a query slow, not wrong
- **HNSW parameters are stored, not applied.** `m`, `efConstruction` and `efSearch` are filled in and
  answered as Azure does, and Solr builds and searches every HNSW field with its own defaults. At the
  sizes an emulator holds, the graph finds the exact nearest neighbours either way
- **Debug.** `debug: vector` (or `all`) adds `@search.documentDebugInfo.vectors.subscores` to each
  hit: the text query's `searchScore`, and each vector field's `searchScore` and `vectorSimilarity`

The index checks what the queries use: every profile's algorithm, vectorizer and compression must
exist, an algorithm's `kind` is `hnsw` or `exhaustiveKnn`, a vectorizer's `kind` is `azureOpenAI`,
`customWebApi`, `aiServicesVision`, `aml` or the preview `openAICompatible` with its parameters, and
`hamming` goes with `Edm.Byte`, `packedBit` and dimensions that are a multiple of 8.

**Vectorizers.** What turns a `text` or image query into a vector depends on the vectorizer's kind:

| Kind | Vectorized by |
|---|---|
| `customWebApi` | Its own `uri`, called with the custom Web API payload Learn documents (`{"values": [{"recordId": "0", "data": {"text": ...}}]}`, or `imageUrl`, or `imageBinary.data`), its `httpMethod`, `httpHeaders` and `timeout`; the answer's `data.vector` is used. Its secrets are answered as Learn describes (below) |
| `openAICompatible` | Its own `uri`, as an OpenAI embeddings endpoint (text only) |
| `azureOpenAI` | Text only. The mock, or with `vectorizer.mode: proxy` the configured OpenAI-compatible endpoint (Ollama, LM Studio, OpenAI) |
| `aiServicesVision`, `aml` | The mock, for text and images |

The mock is deterministic: each word of the text, or the bytes of an image, gives a pseudo-random
direction, summed and scaled to unit length, so the same text always finds the same documents and texts
that share words lie close. It knows nothing of meaning. An endpoint that answers an error is Azure's
recorded `502`: `Could not complete vectorization action. The vectorization endpoint returned status code
'401' (Unauthorized).` So is an endpoint that cannot be reached, answers more than 16 MB, or answers
something that is not a vector of finite numbers. A vectorizer's `timeout` is kept between 1 and 230
seconds and covers the whole answer, headers and body, as does the configured timeout for an
`imageUrl` download. A vectorizer is called before the index is locked, and the rest of the request is
checked first, so a request refused for another reason calls no endpoint. A vector of the wrong length,
and an image query through `azureOpenAI`, are refused, and so is an `imageBinary` over 16 MB once
decoded.

**Custom vectorizer secrets.** As Learn's custom Web API vectorizer page describes, an index read
answers the `sig` and `code` query values of a `customWebApi` vectorizer's `uri`, and every
`httpHeaders` value, as `<redacted>`. An update may send `<redacted>` or `<unchanged>` in their place
(or `<unchanged>` for the whole `uri`) to keep what is stored, for the same vectorizer name, kind and
endpoint; for a new vectorizer or another endpoint a placeholder is refused with a `400` asking for the
actual value, in floci-az's words. The stored values are the ones called.

### Semantic ranking

`queryType: semantic`, or a `semanticQuery` with any query type, reranks the query's best 50 matches
with the index's `semantic` configuration: the one `semanticConfiguration` names, else the
`defaultConfiguration`, else the only one. Results past 50 are not answered; `$skip` and `$top` page
through the reranked 50, and `@odata.count` counts what the query matched.

- Each hit carries `@search.rerankerScore`, from 0 to 4, and keeps its `@search.score`. A query of
  `*` or no text is not reranked, as Learn says: its hits keep their order and carry no
  `@search.rerankerScore`, and it answers no answers
- `captions: extractive` (with `|highlight-false` to leave out the marks) adds `@search.captions`:
  the start of the content fields, cut at a sentence end near 300 characters, with the sentence
  holding most of the query marked by `<em>` and `</em>`, or `""` when none does, as Azure answers
- `answers: extractive` (with `|count-N` up to 10 and `threshold-X`, 1 and 0.7 by default) adds
  `@search.answers`: the sentences that hold most of the query, from anywhere in the content fields
  (not only the caption's passage), each with its `key`, `text`,
  `highlights` and a `score` from 0 to 1. A semantic response always has `@search.answers`, `[]` when
  none was asked for or none passed, as the recordings show
- `debug: semantic` (or `all`) adds `@search.documentDebugInfo.semantic`: the title, content and
  keyword fields, each `used`, and the `rerankerInput` (keywords joined by `\r\n`), as recorded
- A vector or hybrid query is reranked the same way, after fusion
- A prioritized field that is `retrievable: false` is left out of the ranking, captions, answers and
  debug information, so no search shows its text

floci-az's ranker is a stand-in for Azure's language model: it measures how much of the query (less
its most common words) the title, content and keyword fields hold, weighted 1, 2 and 1. A document that
holds the words of the question ranks first; one that answers it in other words does not.

Refused as recorded: a service whose `semanticSearch` is `disabled` (`400 FeatureNotSupportedInService`,
`Semantic search is not enabled for this service.`), and a `semanticMaxWaitInMilliseconds` under 750 (the
spec's minimum is 700, but Azure refuses 700 as recorded)
(`400 InvalidRequestParameter`). An `$orderby`, which Learn says Azure answers with a 400 under
semantic ranking, a missing or unknown configuration and an `answers` or `captions`
value outside the syntax are refused in floci-az's words. `semanticErrorHandling` is taken; the ranker
never fails, so it changes nothing.

### Suggestions and autocomplete

Both need a suggester on the index. An index has at most one, as Microsoft Learn says, and its
definition is checked:

- `name`, `searchMode` and `sourceFields` are required, and `searchMode` is `analyzingInfixMatching`,
  the only mode
- each source field is a searchable `Edm.String` field, or a sub-field such as `address/city`, whose
  analyzer is the standard Lucene one (`null`) or a language analyzer (`en.lucene`,
  `fr.microsoft`, ...). Learn disallows the other analyzers and the index's custom ones
- an update cannot add a suggester, or a source field of one, that names a field the index already
  had: Azure's `400 OperationNotAllowed` with the detail `InvalidSuggesterUpdate`. A field added in
  the same update can be named

The refusals of the first two rules carry floci-az's words, as no recording shows Azure's. A request
naming no suggester, or one the index does not have, answers Azure's `400 MissingRequiredParameter`
with the detail `MissingSuggesterName`.

**`search.suggest`** answers up to `top` documents (5 by default, 1 to 100) whose source fields
match the search text, 1 to 100 characters. As Learn describes `analyzingInfixMatching`, the terms
of the text match consecutive terms of a field, each the start of one: `quick br` matches
`quick brown` and `quick bread`, and `amazing pool` does not match `amazing infinity pool`.
`@search.text` is the whole value of the first source field, in the suggester's order, that matched.
With `highlightPreTag` and `highlightPostTag` the matching words are marked in it, whole words, as
recorded (`<b>hotel</b>` and `<b>hotels</b>` for `hotel`). The document carries its key, or the fields
`$select` names. `$filter`, `$orderby`, `searchFields` (source fields of the suggester only) and
`minimumCoverage` apply as on a search. Without `$orderby` the best match comes first.

**`search.autocomplete`** completes the last term of the search text from the terms of the source
fields, as written and lower-cased, stopwords included, in alphabetical order, as recorded:

| `autocompleteMode` | `po` | `looking for very po` |
|---|---|---|
| `oneTerm` (the default) | `point`, `police`, `pool`, ... | `point`, `police`, ...; `queryPlusText` is `looking for very point`, ... |
| `twoTerms` | `point motel`, `police station`, `pool a`, `pool and`, ... | the last term and the one after it |
| `oneTermWithContext` | as `oneTerm` | the last two terms as a pair of the text: `very police`, `very popular` |

`queryPlusText` is the search text with the completion in place of what it completes; with the
highlight tags, the completion is marked in it (`<b>pool</b>`). `$filter`, `searchFields`, `top`
and `minimumCoverage` apply as on suggest. A last term longer than 255 characters, longer than any
term of the index, completes to nothing.

**`fuzzy: true`** also matches a last term one edit (a substitution, insertion, deletion or swap)
away from the text's, as a whole term: `hitel` suggests the documents with `hotel`, and `hotal`
completes to `hotel`. The edit distance of 1 is Learn's; how Azure applies it to the start of a
term is not documented, and the recordings show that it does not complete `mod` with `motel`, so
floci-az applies it to whole terms only.

Synonym maps do not apply to suggestions or autocomplete (Learn is silent; floci-az's choice).

### The Solr sidecar

Searches run in [Apache Solr](https://solr.apache.org/), Lucene's search server. floci-az keeps the
documents; Solr holds an index derived from them, which floci-az builds and updates before each search.
The container has no volume: a new one starts empty and is filled again from the store on the first
search.

- **Started on demand.** Nothing is pulled or started until a search service exists: its ARM create,
  a data-plane write to an undeclared service, or a restart that finds stored services or indexes
  starts the container in the background. A search sent while it starts waits up to `start-timeout-seconds`
- **Removed when not needed.** Once no search service and no index is left (the last service or the
  last index of an undeclared service deleted, or `POST /_floci/state/reset`), the container is removed 30
  seconds later, unless a new service wants it meanwhile. The image stays in Docker's cache
- **One container** serves every service and index, as `floci-az-search-default` (with the
  [resource namespace](../configuration/advanced/application-yml.md) when one is set), on the
  emulator's Docker network when `FLOCI_AZ_DOCKER_NETWORK` is set
- **Unavailable engine.** Without Docker, with the engine disabled, or when the container fails to
  start or stops answering, a search answers `503` `ServiceUnavailable` with a message that names the
  cause. A failed start is tried again after 30 seconds; a container that stops answering is
  started again by the next search

---

## SKU limits

| SKU | Replicas | Partitions |
|---|---|---|
| `free` | 1 | 1 |
| `basic` | 1 to 3 | 1 to 3 |
| `standard`, `standard2`, `standard3` | 1 to 12 | 1, 2, 3, 4, 6 or 12 |
| `standard3` with `hostingMode: HighDensity` | 1 to 12 | 1 to 3 |
| `storage_optimized_l1`, `storage_optimized_l2` | 1 to 12 | 1, 2, 3, 4, 6 or 12 |

- Replicas times partitions is at most 36 search units
- `hostingMode: HighDensity` is accepted on `standard3` only
- `basic` gets the three partitions of a service created after April 2024. Older Azure services are
  limited to one
- Not enforced: regional availability, subscription quota (such as one `free` service per
  subscription), which SKUs offer semantic search, and Azure's restrictions on changing the SKU of an
  existing service

The limits come from the `2025-05-01` spec and Microsoft's
[service limits](https://learn.microsoft.com/azure/search/search-limits-quotas-capacity) page.

---

## Configuration

```yaml
floci-az:
  services:
    search:
      enabled: true
      engine:
        enabled: true                # false: never pull or start Solr; searches answer 503
        image: solr:10.1.0-slim
        heap: 256m
        start-timeout-seconds: 120
      vectorizer:
        mode: mock                   # proxy: text of azureOpenAI vectorizers and embedding skills to proxy-url
        # proxy-url: http://localhost:11434/v1
        # proxy-api-key: ...
        # proxy-model: nomic-embed-text
        timeout-seconds: 30
```

| Env var | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_SEARCH_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_ENABLED` | `true` | Run searches in the Solr sidecar. `false` never pulls or starts it, and searches answer `503` |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_IMAGE` | `solr:10.1.0-slim` | Solr image of the sidecar |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_HEAP` | `256m` | Solr's JVM heap (`SOLR_HEAP`) |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_START_TIMEOUT_SECONDS` | `120` | How long a search waits for the sidecar to start, the image pull included |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_MODE` | `mock` | `mock`: deterministic vectors from the text or the image's bytes. `proxy`: the text of an `azureOpenAI` vectorizer or an `AzureOpenAIEmbeddingSkill` goes to `proxy-url`; images stay on the mock |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_PROXY_URL` | unset | Base URL of an OpenAI-compatible API; floci-az posts to `{proxy-url}/embeddings` |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_PROXY_API_KEY` | unset | Sent as `Authorization: Bearer` |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_PROXY_MODEL` | the vectorizer's `modelName` or `deploymentId` | The model to ask the proxy for |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_TIMEOUT_SECONDS` | `30` | How long an embedding call or an image download may take |
| `FLOCI_AZ_STORAGE_SERVICES_SEARCH_MODE` | global `FLOCI_AZ_STORAGE_MODE` (`memory`) | Storage mode of the Search store |

### Persistence

Services, their keys, indexes and documents share one `search` store, which follows the
[storage mode](../configuration/storage.md) (`memory` by default). With `persistent`, `hybrid` or `wal`
they survive a restart: lookups, `$count`, ETags and the statistics come back as they were, and the
Solr sidecar is started again and filled from the store. Resource
groups are kept apart, in memory, unless `resource-group-semantics` or `strict-resource-groups` is on
(see [ARM](arm.md#resource-groups)). Without either, a restarted emulator still serves the service and
its data, but its resource group answers `404`.

---

## Notes & limitations

- **Not served yet:** knowledge bases and knowledge sources.
- **Indexers read floci-az's own services only.** `azuresql`, `mysql`, `onelake` and `sharepoint` data
  sources are stored, and a run of one fails with `transientFailure`. A blob indexer extracts text only:
  a PDF, Office document or image is indexed with its metadata and a warning, or fails with
  `failOnUnsupportedContentType`. Skills other than the six in [Skills](#skills) are skipped.
- **Indexer runs differ from Azure's in a few ways.** A `search.run` while a run is going answers `202`
  and runs again after it, not `409`, as floci-az's first run starts at once on create.
  `search.resetdocs` makes the next run read every item, not only the named ones, and `search.resync`
  and `search.resetskills` change nothing (there is no enrichment cache). As in the spec,
  `search.resetdocs` and `search.resetskills` are served on the previews from `2021-04-30-Preview`, and
  `search.resync` on the previews from `2025-05-01-preview` and from `2026-10-01`; other api-versions
  answer `404`.
- **A custom Web API skill is called more simply than Azure calls it.** Its batches go one at a time
  (`degreeOfParallelism` is stored, not used), a failed call is not retried (Azure retries a `429`,
  `502` or `503` twice), and `authResourceId` and `authIdentity` are stored, not used: no token is sent. A projected document that a
  later run no longer makes stays in its index. The `limits` of `search.status` are recorded for
  `basic` and Learn's for the other tiers, and are not enforced.
- **The semantic ranker and the vectorizer mock are stand-ins.** Reranker scores, captions and answers
  come from how much of the query a document holds, not from a language model, and the mock's vectors
  carry no meaning (see [Semantic ranking](#semantic-ranking) and [Vector queries](#vector-queries)).
  Use `vectorizer.mode: proxy` or a `customWebApi` vectorizer for real embeddings.
- **A hybrid query fuses floci-az's own text ranking.** Fusion is Azure's, but the text list it fuses is
  ranked by Solr's BM25, which ranks some documents in another order than Azure (how Azure adds up the
  BM25 scores of several fields is not documented), so a hybrid score can differ from Azure's.
- **Vectorizers and image URLs are called from floci-az.** An `imageUrl` query's `url`, and each
  redirect it follows, must resolve to public addresses: loopback, private, link-local (cloud metadata),
  shared and unique-local addresses are refused, as Azure, which fetches from the internet, cannot reach
  them. Set `vectorizer.allow-private-image-urls: true` to fetch images served on your machine or network.
  The check is made when the host is looked up, so a name that resolves differently by the time of the
  request is not caught. A `customWebApi` or `openAICompatible` vectorizer's `uri` is called wherever it
  points, `localhost` included, as a local model is what it is for: anyone who can create an index can
  make floci-az send requests there, so do not expose the emulator to people you would not let reach that
  network. Its `code` and `sig` values are left out of error messages and logs.
- **Compression is stored, not applied.** `scalarQuantization` and `binaryQuantization` compressions
  and their `rescoringOptions` are stored and answered, and queries search the full-precision vectors.
- **Suggestions and autocomplete are close to Azure's, not equal.** `twoTerms` answers every pair
  that starts with the term, in alphabetical order; the recordings show Azure answering one pair per
  completed term, by a rule it does not document. Fuzzy matching is approximate (see
  [Suggestions and autocomplete](#suggestions-and-autocomplete)). A source field whose language has
  no written-out chain here (Estonian, and the languages Lucene has no analyzer for) suggests with
  the standard analyzer.
- **The Python SDK sends some suggestion options as lists.** `azure-search-documents` 12.1.0 sends
  `select`, `searchFields` and `orderBy` of `suggest`, and `searchFields` of `autocomplete`, as JSON
  arrays, where the spec has comma-separated strings in every api-version (its `search` joins them,
  as the spec says). floci-az follows the spec and answers `400`, as for any value of the wrong type.
  No recording shows what Azure answers. To use these options from Python, leave them out of the call
  or send the request body yourself with the strings joined by commas.
- **Searches need Docker.** They run in the Solr sidecar and answer `503` without it. The `503` and its
  message are floci-az's: Azure has no equivalent.
- **Scores are close to Azure's, not equal.** Both are Lucene BM25, but how Azure combines the
  scores of several fields is not documented. floci-az adds them up, so the numbers may differ, and so
  may the order of near ties.
- **Analyzers.** `xx.microsoft` analyzers run the Lucene analyzer of their language. Languages Lucene
  has no analyzer for (`pl.lucene`, among others) run the standard analyzer. Chinese runs Lucene's
  CJK bigram analyzer. The custom components that run differently are listed under
  [Analysis](#analysis).
- **Scoring functions are approximate.** Learn gives no formula for how a function's boost and
  interpolation combine with the text score; the one under [Scoring functions](#scoring-functions) is
  floci-az's. The order they give follows Azure's intent, the numbers may differ.
- **`geo.intersects` is refused.** The Solr image has no polygon support, so a filter with it answers
  `400 FeatureNotSupportedInService`. `geo.distance` is served.
- **Facet counts are exact.** Azure may count approximately on large indexes; floci-az counts every
  document. A `week` interval starts on Monday, and a value facet of a normalized field answers the
  normalized values. Learn states neither, so both are floci-az's choices, as are the words of the
  refusals of an unknown, non-filterable, non-sortable or non-facetable field.
- **Highlights** are up to five fragments per field from Lucene's unified highlighter. Azure's
  fragment boundaries may differ.
- **Document statistics are counted at once and sized roughly.** Azure counts new documents a little
  later; floci-az counts them as the batch answers. `storageSize` is the size of the documents' JSON
  alone. Azure's also counts its index structures, so it is far larger (two small documents took 6222
  bytes on the recorded service), and
  `vectorIndexSize` is the size of their vectors' elements.
- **A batch body over 16 MB answers `413`.** The SDKs answer it by splitting the batch. Azure does not
  document its answer to an oversized body. A batch of more than 32000 actions answers Azure's own
  `400 LimitExceeded`.
- **Some document error texts are floci-az's.** The refusals of a value that is not a string, a boolean, a
  date or a point, of a complex field that is not an object, and of a property inside a complex field
  that the index does not have, take the shape of Azure's document errors, but their words are floci-az's.
  So do a `413`, and a batch whose body is not JSON. Whether `allowUnsafeKeys` also lifts the rule on a
  leading underscore is not documented; floci-az keeps that rule.
- **A key holding `/` or `?` cannot be looked up.** With `allowUnsafeKeys` a key may hold either, but
  a lookup reads the path after decoding it, so such a key is not found.
- **Index sections are stored, not checked.** Scoring profiles, CORS options and the semantic
  configuration come back as they were sent; suggesters and the vector configuration are checked (see
  [Suggestions and autocomplete](#suggestions-and-autocomplete) and [Vector queries](#vector-queries)).
  Only their JSON type is checked: an analyzer name that is not defined is accepted, and so is a
  semantic configuration that names a field the index does not have. A property a newer api-version adds is kept
  and answered too. These rules of the spec are not enforced either:
  - `analyzer` only on a searchable field, never together with `searchAnalyzer` or `indexAnalyzer`
  - `searchAnalyzer` and `indexAnalyzer` set together, and neither naming a language analyzer
  - `synonymMaps` only on a searchable field, with at most one map
  - the required `allowedOrigins` of `corsOptions`
- **`allowIndexDowntime` takes nothing offline.** With the parameter, a new analysis component is
  added at once, and requests to the index keep being served. Changing or removing an existing
  component is not refused.
- **Bearer tokens are not validated on the data plane.** By default a request with
  `Authorization: Bearer` and any token is served. With `strict-search-keys` the service must take
  tokens, but the token itself is still not checked, and no Search role (such as Search Service
  Contributor) is required.
- **Some data-plane error texts are floci-az's.** The codes and messages of the index operations above
  are Azure's. The rest are descriptive and written by floci-az: the refusals of a definition
  that break a rule (`OperationNotAllowed`, with Azure's code but floci-az's words, apart from the
  missing key field), a missing `api-version` (`MissingRequiredParameter`), an unserved path
  (`ResourceNotFound`), a wrong method (`MethodNotAllowed`), and the `403` for a query key, an
  undeclared service or a service with `disableLocalAuth`. Match on the status code, as the SDKs do.
- **`Location` names no port.** Azure writes `https://{service}.search.windows.net:443/indexes(...)`
  with the port spelled out. floci-az writes the URL the request addressed, with no port added.
- **An index write can outlive its service's delete.** An index write that started before the
  service's ARM delete can finish after it, and leave that index behind for a service of the same
  name. Under the default lenient mode an index can be written to a service ARM does not hold anyway.
- **An update without `similarity` keeps the stored one.** Whether Azure treats a missing `similarity`
  on an existing index as no change or refuses it is not documented.
- **An ETag changes only on a write.** After an update with `allowIndexDowntime=true`, the recorded
  service later answered the index under a new ETag that no request explains, presumably as the index
  came back online. floci-az takes nothing offline, so its tag stays until the next write.
- **`encryptionKey` is stored, not used.** Nothing is encrypted, the Key Vault key is not checked,
  and a `free` service accepts a key, although the spec says customer-managed keys are not available
  for free services.
- **A `PUT` always answers the definition.** The spec requires `Prefer: return=representation`, which
  every SDK sends, so a `PUT` without it is answered the same way.
- **Limits are reported, not enforced.** `servicestats` reports the quotas of the service's SKU from
  Microsoft's [service limits](https://learn.microsoft.com/azure/search/search-limits-quotas-capacity)
  page (`standard` with one partition for a service ARM does not hold), and the field limits Azure
  documents. Nothing stops a service or an index beyond them.
  - indexes, indexers, data sources and skillsets: 3 on `free`, 15 on `basic`, 50 on `standard`, 200
    on `standard2` and `standard3`, 10 on the storage-optimized tiers. A `standard3` service in
    `HighDensity` mode holds 1000 of each per partition, up to 3000
  - synonym maps: 3 on `free` and `basic`, 5, 10 and 20 on `standard` to `standard3`, 10 on the
    storage-optimized tiers
  - storage and vector index size are per partition, so they grow with `partitionCount`: 15 and 5 GB
    on `basic`, 160 and 35 GB on `standard`, 512 and 150 GB on `standard2`, 1024 and 300 GB on
    `standard3`, 2048 and 150 GB on `storage_optimized_l1`, 4096 and 300 GB on `storage_optimized_l2`.
    A `free` service has 50 MB of storage and no vector quota (`null`), as the recorded one reported
  - `maxStoragePerIndex` is the service's storage, capped at 1.88 TB on `standard2`, 2.34 TB on
    `standard3` and 100 GB in `HighDensity` mode
  - the figures are those of a service created after February 2025 in a region with the higher
    capacity. Older services and some regions (such as Israel Central and South India) have smaller
    partitions on Azure. The page writes GB; the recorded `free` service reports its 50 MB as 52428800
    bytes, so floci-az counts every size in binary units

  The counters are those of the request's api-version: `aliasesCount` in the previews from
  `2021-04-30-Preview` and the stable versions from `2026-04-01`, and the two knowledge counters from
  `2026-05-01-preview` and in a stable version newer than `2026-04-01`. A real `2025-09-01` service
  answers without them. The `@odata.context` of `search.stats` and `servicestats` names the
  api-version's model (`$metadata#Microsoft.Azure.Search.V2025_09_01.ServiceStatistics`); a preview's
  is written `V2025_11_01_Preview`, following the stable form.
- **Deleting a service deletes its indexes.** A resource-group delete does too when it cascades
  (`resource-group-delete`, on from `parity: azure`). Indexes belong to the cloud the request
  addressed, so a service of the same name in another cloud keeps its own.
- **Service names are global.** A name is a DNS label under the search suffix, so a second service of
  the same name is refused with `409 Conflict` in any subscription or resource group. Azure's own
  code for that conflict is not publicly documented.
- **Validation.** A create without a `sku`, an unknown SKU name, and a `replicaCount` or
  `partitionCount` outside 1 to 12 are refused with `400 InvalidRequestContent`. So is a scale the SKU
  does not reach (see [SKU limits](#sku-limits)). A `PATCH` is judged on the service as it would leave it, so
  changing only the SKU of a service that is too large for the new one is refused too. Azure's own
  error code for these is not publicly documented.
- **Field types.** A field sent with the wrong JSON type, such as `disableLocalAuth: "true"`,
  `dataExfiltrationProtections: "BlockAll"` or `networkRuleSet.ipRules: "invalid"`, is refused with
  `400 InvalidRequestContent` rather than replaced by its default, and so is an identity `type`
  outside the spec's four. So is a body that is the JSON literal `null`. A `null` property is no value
  and keeps what is stored.
- **Enums and firewall rules.** `hostingMode`, `computeType`, `publicNetworkAccess`, `semanticSearch`,
  `knowledgeRetrieval`, `networkRuleSet.bypass`, `encryptionWithCmk.enforcement`,
  `authOptions.aadOrApiKey.aadAuthFailureMode` and `dataExfiltrationProtections` must hold a value
  the spec lists, in any casing, and each firewall rule must be an IPv4 address or CIDR range.
  Anything else is refused with `400 InvalidRequestContent`. The allowed values are the union over every api-version, since every api-version is served the same
  way.
- **Local authentication.** A request that sends `disableLocalAuth: true` together with
  `authOptions` is refused with `400 InvalidRequestContent`, as the spec rules out that combination.
  A service with local authentication disabled answers `authOptions: null`.
- **Semantic ranker.** A service created without `semanticSearch` reports `free`, the spec's default
  and what Azure answers. This is reported on every SKU, including `free`, which Azure may treat
  differently: no public recording shows a `free`-SKU service.
- **Fixed at creation.** A `PUT` that moves an existing service to another location is refused with
  ARM's `400 InvalidResourceLocation`. A `PUT` or `PATCH` that sends a different `hostingMode` is
  refused with `400 InvalidRequestContent`, and a `PUT` that leaves it out keeps the stored one.
- **Naming rule.** With `strict-names`, a name must be 2 to 60 lowercase letters, digits and hyphens,
  start with two letters or digits, not end with a hyphen and have no consecutive hyphens.
- **Not modelled.** These answer `404 ResourceNotFound`:
    - private endpoint connections, shared private link resources and private link resources
      (`az search private-endpoint-connection`, `shared-private-link-resource`, `private-link-resource`)
    - network security perimeter configurations
    - usage and quota (`az search usage list`, `locations/{location}/usages`)
    - regional offerings (`az search offering list`) and service upgrade (`az search service upgrade`)
    - the provider's operation list, `GET /providers/Microsoft.Search/operations`

    The `privateEndpointConnections` and `sharedPrivateLinkResources` properties of a service are
    always empty lists. `autoGeneratedDomainNameLabelScope` (`2026-09-01-preview`) is not modelled
    either: it would change the service's hostname, so it is dropped rather than echoed.
- **Storage.** Services and their keys are kept in the `search` storage backend, so they follow
  `floci-az.storage.services.search.mode` (the global `storage.mode` by default).
