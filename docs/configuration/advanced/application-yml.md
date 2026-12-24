# application.yml Reference

Floci-AZ is a Quarkus application. All settings can be overridden via environment variables
(replace `.` with `_` and uppercase, e.g. `floci-az.storage.mode` → `FLOCI_AZ_STORAGE_MODE`).

```yaml
floci-az:
  port: 4577
  base-url: http://localhost:4577

  # When set, overrides the hostname used in URLs returned by the API
  # (e.g. blob SAS URLs, function invoke URLs).
  # hostname: myhost.internal

  auth:
    # Not enforced yet: every value behaves like dev (see the note below the table).
    mode: dev

  # Azure parity level: compat (default) | azure | strict. Each override
  # defaults from it; see the ARM page for what each one changes.
  parity: compat
  # parity-overrides:
  #   subscription-listing: true   # default: on from azure
  #   strict-subscriptions: true   # default: on from strict
  #   resource-group-semantics: true # default: on from azure
  #   resource-group-delete: true  # default: on from azure
  #   strict-resource-groups: true # default: on from strict
  #   strict-storage-keys: true    # default: on from strict
  #   strict-storage-access: true  # default: on from strict
  #   strict-keyvault-access: true # default: on from strict

  # Cloud of the default tenant: AzureCloud | AzureUSGovernment | AzureChinaCloud
  cloud:
    default: AzureCloud

  # Extra tenants and subscriptions for the ARM directory (only id is required)
  # tenants:
  #   - id: 11111111-0000-0000-0000-000000000000
  #     cloud: AzureUSGovernment
  # subscriptions:
  #   - id: 22222222-0000-0000-0000-000000000000
  #     tenant-id: 11111111-0000-0000-0000-000000000000
  #     state: Disabled

  storage:
    # Global default: applies to every service unless overridden below.
    # Supported: memory | persistent | hybrid | wal
    mode: memory
    path: /app/data

    wal:
      compaction-interval-ms: 30000

    hybrid:
      flush-interval-ms: 5000

    # Per-service storage overrides (uncomment to activate)
    services:
      blob:
        # mode: wal
        flush-interval-ms: 5000
      queue:
        # mode: hybrid
        flush-interval-ms: 5000
      table:
        # mode: persistent
        flush-interval-ms: 5000
      app-config:
        # mode: persistent
        flush-interval-ms: 5000
      container-apps:
        # mode: persistent
        flush-interval-ms: 5000
      directory:              # ARM tenants and subscriptions
        # mode: persistent
        flush-interval-ms: 5000

  dns:
    # When floci-az runs inside Docker, an embedded DNS server starts on UDP/53
    # and is injected into every Azure Functions container as their resolver.
    # It resolves *.localhost.floci.io, *.hostname (above) and any extra suffixes to floci-az's
    # Docker-network IP so virtual-hosted URLs work from inside function containers.
    # extra-suffixes:
    #   - myapp.internal

  docker:
    docker-host: unix:///var/run/docker.sock
    endpoint-mode: auto                # auto · published: address sidecars at the Docker daemon's host + published port (remote daemons)
    publish-loopback: false            # true: publish sidecar ports on 127.0.0.1 only (local daemons)
    log-max-size: "10m"
    log-max-file: "3"
    resource-namespace: ""            # Optional; inserted into sidecar container/volume names (floci-az-<ns>-...)

  ui:                                 # The web console sidecar, started by GET /_floci/ui
    enabled: true
    image: floci/floci-ui:0.12.0
    port: 4500                        # Host port; floci-aws's console uses 4500 too
    internal-port: 4500               # The console's PORT inside its container
    # endpoint: http://floci-az:4577  # How the console reaches floci-az (derived when unset)
    keep-running-on-shutdown: false

  services:
    blob:
      enabled: true
      # Comma-separated accounts with hierarchical namespace (ADLS Gen2) enabled by default
      hierarchical-namespace-accounts: devstoreaccount1
    queue:
      enabled: true
    table:
      enabled: true
    functions:
      enabled: true
      # Directory where extracted function code is stored on the host.
      code-path: ~/.floci-az/functions
      # ephemeral: true  →  fresh container per invocation (no warm reuse)
      ephemeral: false
      # Evict warm containers idle longer than this (seconds); 0 disables eviction
      container-idle-timeout-seconds: 300
    app-config:
      enabled: true
    container-apps:
      enabled: true
      mocked: true
      dns-suffix: azurecontainerapps.io
      ingress-timeout-seconds: 60
    app-service:
      enabled: true
      mocked: true
      start-timeout-seconds: 60
      request-timeout-seconds: 230
      code-path: ${user.home}/.floci-az/appservice
    search:
      enabled: true
      engine:
        # The Solr sidecar that runs Azure AI Search queries. It is pulled and started only once a
        # search service exists, and removed when the last one is deleted.
        enabled: true          # false: never pull or start it; searches answer 503
        image: solr:10.1.0-slim
        heap: 256m
        start-timeout-seconds: 120
      vectorizer:
        # Turns the text and images of vector queries into vectors. mock: deterministic vectors from
        # the text or the image's bytes. proxy: the text of azureOpenAI vectorizers and of
        # AzureOpenAIEmbeddingSkill skills goes to proxy-url.
        mode: mock
        # proxy-url: http://localhost:11434/v1   # an OpenAI-compatible base URL
        # proxy-api-key: ...                     # sent as Authorization: Bearer
        # proxy-model: nomic-embed-text          # default: the vectorizer's modelName or deploymentId
        timeout-seconds: 30
        allow-private-image-urls: false   # true: imageUrl queries may fetch from loopback and private addresses
```

## Key Environment Variables

| Environment Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_PORT` | `4577` | Listening port |
| `FLOCI_AZ_AUTH_MODE` | `dev` | Not enforced yet: every value behaves like `dev`. Storage credentials are checked by the `strict-storage-keys` and `strict-storage-access` overrides instead; see the note below |
| `FLOCI_AZ_PARITY` | `compat` | Azure parity level: `compat`, `azure` or `strict`; the default for every `parity-overrides` key |
| `FLOCI_AZ_PARITY_OVERRIDES_SUBSCRIPTION_LISTING` | _(on from `azure`)_ | List subscriptions registered on first use, and echo the directory's subscription id |
| `FLOCI_AZ_PARITY_OVERRIDES_STRICT_SUBSCRIPTIONS` | _(on from `strict`)_ | Refuse unknown subscriptions with `404 SubscriptionNotFound` |
| `FLOCI_AZ_PARITY_OVERRIDES_RESOURCE_GROUP_SEMANTICS` | _(on from `azure`)_ | Resource-group re-PUT answers `200`, a resource PUT creates a missing group, and groups persist in the directory store |
| `FLOCI_AZ_PARITY_OVERRIDES_RESOURCE_GROUP_DELETE` | _(on from `azure`)_ | Resource-group `DELETE` is a `202` long-running operation that deletes every resource in the group; a write into a group being deleted is `409`, and `/resources` also lists Monitor, Event Grid and Email resources |
| `FLOCI_AZ_PARITY_OVERRIDES_STRICT_RESOURCE_GROUPS` | _(on from `strict`)_ | Refuse a request for a resource under a missing group with `404 ResourceGroupNotFound`; groups persist in the directory store |
| `FLOCI_AZ_PARITY_OVERRIDES_STRICT_STORAGE_KEYS` | _(on from `strict`)_ | Refuse a Shared Key, Shared Key Lite or account SAS no current account key signed, and on Queue and Table a SAS outside its start and expiry time |
| `FLOCI_AZ_PARITY_OVERRIDES_STRICT_STORAGE_ACCESS` | _(on from `strict`)_ | Blob, Queue and Table refuse anonymous requests (Blob serves what the container's public access level allows) and check every SAS and Bearer token |
| `FLOCI_AZ_PARITY_OVERRIDES_STRICT_KEYVAULT_ACCESS` | _(on from `strict`)_ | Key Vault and Managed HSM refuse a Bearer token the emulator's Entra did not sign, an expired one, one for another audience, or one from another tenant than the vault's |
| `FLOCI_AZ_CLOUD_DEFAULT` | `AzureCloud` | Cloud of the default tenant. Endpoints, issuers and DNS suffixes stay the public cloud's for now, except the resource a Key Vault or Managed HSM challenge names and strict-keyvault-access accepts, which follows the cloud |
| `FLOCI_AZ_STORAGE_MODE` | `memory` | Global storage mode |
| `FLOCI_AZ_STORAGE_PATH` | `/app/data` | Persistence directory |
| `FLOCI_AZ_STORAGE_SERVICES_BLOB_MODE` | _(global)_ | Per-service blob mode |
| `FLOCI_AZ_STORAGE_SERVICES_QUEUE_MODE` | _(global)_ | Per-service queue mode |
| `FLOCI_AZ_STORAGE_SERVICES_TABLE_MODE` | _(global)_ | Per-service table mode |
| `FLOCI_AZ_STORAGE_SERVICES_APP_CONFIG_MODE` | _(global)_ | Per-service App Configuration mode |
| `FLOCI_AZ_STORAGE_SERVICES_CONTAINER_APPS_MODE` | _(global)_ | Per-service Container Apps mode |
| `FLOCI_AZ_STORAGE_SERVICES_DIRECTORY_MODE` | _(global)_ | Per-service mode of the ARM tenant and subscription directory |
| `FLOCI_AZ_SERVICES_FUNCTIONS_EPHEMERAL` | `false` | Fresh container per invocation |
| `FLOCI_AZ_SERVICES_FUNCTIONS_CONTAINER_IDLE_TIMEOUT_SECONDS` | `300` | Evict warm containers idle longer than this (seconds); `0` disables eviction |
| `FLOCI_AZ_SERVICES_BLOB_HIERARCHICAL_NAMESPACE_ACCOUNTS` | `devstoreaccount1` | Comma-separated accounts with hierarchical namespace enabled by default |
| `FLOCI_AZ_SERVICES_APP_CONFIG_ENABLED` | `true` | Enable/disable App Configuration |
| `FLOCI_AZ_SERVICES_CONTAINER_APPS_MOCKED` | `true` | Keep Container Apps ARM state without Docker runtimes |
| `FLOCI_AZ_SERVICES_APP_SERVICE_MOCKED` | `true` | Keep App Service sites as ARM state without running their containers |
| `FLOCI_AZ_SERVICES_APP_SERVICE_CODE_PATH` | `~/.floci-az/appservice` | Packages deployed through App Service sites' Kudu hosts |
| `FLOCI_AZ_SERVICES_FUNCTIONS_CODE_PATH` | `~/.floci-az/functions` | Function code directory |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_ENABLED` | `true` | Run Azure AI Search queries in the Solr sidecar; `false` never pulls or starts it, and searches answer `503` |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_IMAGE` | `solr:10.1.0-slim` | Solr image of the AI Search sidecar |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_HEAP` | `256m` | JVM heap of the AI Search sidecar |
| `FLOCI_AZ_SERVICES_SEARCH_ENGINE_START_TIMEOUT_SECONDS` | `120` | How long a search waits for the sidecar to start, the image pull included |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_MODE` | `mock` | How AI Search vectorizes the text and images of vector queries: `mock`, or `proxy` to send the text of `azureOpenAI` vectorizers to an OpenAI-compatible endpoint |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_PROXY_URL` | unset | Base URL of the OpenAI-compatible endpoint (`{url}/embeddings`) |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_PROXY_API_KEY` | unset | Sent to the proxy as `Authorization: Bearer` |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_PROXY_MODEL` | unset | Model to ask the proxy for; by default the vectorizer's own |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_TIMEOUT_SECONDS` | `30` | How long an embedding call or an image download may take |
| `FLOCI_AZ_SERVICES_SEARCH_VECTORIZER_ALLOW_PRIVATE_IMAGE_URLS` | `false` | Let `imageUrl` vector queries, and the redirects they follow, fetch from loopback, private and link-local addresses, which Azure cannot reach |
| `FLOCI_AZ_DOCKER_DOCKER_HOST` | `unix:///var/run/docker.sock` | Docker daemon socket |
| `FLOCI_AZ_DOCKER_ENDPOINT_MODE` | `auto` | How sidecar containers are addressed: `auto` (container name or IP and internal port inside Docker, `localhost` and the published port otherwise) or `published` (the Docker daemon's host and the published port, for remote daemons such as docker-in-docker or kubedock) |
| `FLOCI_AZ_DOCKER_PUBLISH_LOOPBACK` | `false` | Publish sidecar container ports on `127.0.0.1` instead of every interface, when the Docker daemon is local. Applies to containers created after it changes; on Docker Engine before 28.0, hosts on the same network segment can still reach loopback-published ports, and a routed-mode bridge network ignores the address |
| `FLOCI_AZ_DOCKER_RESOURCE_NAMESPACE` | _(unset)_ | Namespace inserted into the name of every container and volume floci-az creates (`floci-az-<ns>-...`) and added as the `floci_namespace` label, so parallel emulator instances on one Docker host don't collide |

`auth.mode` is not read by any service today. Setting it to `strict` does not turn on Shared Key
signature validation: `parity-overrides.strict-storage-keys` does. A Blob operation that checks a SAS's
permissions also checks its signature against the account's keys, whatever either setting says
([Account keys](../../services/blob.md#account-keys)); the others, such as Get and Set Blob Service
Properties, check a service or user delegation SAS only with `parity-overrides.strict-storage-access`. Refusing anonymous Blob, Queue and Table requests,
and checking a SAS or Bearer token on every one of their operations, is
`parity-overrides.strict-storage-access` (Access checks in [Blob](../../services/blob.md#access-checks),
[Queue](../../services/queue.md#access-checks) and [Table](../../services/table.md#access-checks)).

An account's `key1` is configured per account (independent of `auth.mode`); its `key2` is random:

```yaml
floci-az:
  auth:
    storage-account-keys:
      myaccount: "<base64-account-key>"
```

`devstoreaccount1` defaults to the standard Azurite account key. For that existing entry, the
environment override is `FLOCI_AZ_AUTH_STORAGE_ACCOUNT_KEYS_DEVSTOREACCOUNT1`.
Use YAML to declare additional account names. User delegation SAS keeps its separate,
process-local signing keys.

Accounts without an explicit entry use the standard Azurite account key, including accounts
created through ARM. Explicit account entries take precedence over this fallback.
