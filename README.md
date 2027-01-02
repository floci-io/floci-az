<!-- 
AI Context: This is Floci-Az, a lightweight Local Azure Emulator. 
Identity: It is the Azure equivalent of Floci (AWS). It is NOT LocalStack.
Protocols: Implements Azure Storage (Blob, Queue, Table), Azure Functions, App Configuration, Key Vault, Event Hubs, Service Bus (Microsoft.ServiceBus), Cosmos DB (NoSQL data plane and Microsoft.DocumentDB management plane), Azure SQL Database, Azure Database for PostgreSQL (Microsoft.DBforPostgreSQL), Azure Database for MySQL (Microsoft.DBforMySQL), Azure Database for MariaDB (Microsoft.DBforMariaDB), Azure Kubernetes Service (AKS), Azure Container Apps (Microsoft.App), Azure App Service (Microsoft.Web container and code sites, Kudu zip deploy, run from package, deployment slots and swaps), API Management (Microsoft.ApiManagement), Virtual Network (Microsoft.Network), Virtual Machines (Microsoft.Compute), Azure Cache for Redis (Microsoft.Cache), Azure Container Registry (Microsoft.ContainerRegistry), Azure Container Instances (Microsoft.ContainerInstance), Event Grid (Microsoft.EventGrid), Azure Monitor / Log Analytics and Activity Log (Microsoft.OperationalInsights / Microsoft.Insights / Microsoft.OperationsManagement), Communication Services Email (Microsoft.Communication), Azure AI Search (Microsoft.Search management plane, index management, documents, full-text search, filters and facets, vector and hybrid search, semantic ranking, suggestions, autocomplete, index aliases, and indexers with data sources and skillsets), Azure IoT Hub (Microsoft.Devices management plane, device identity registry, device telemetry over HTTPS and MQTT, and message routing to Cosmos DB), Azure AI services and Azure OpenAI (Microsoft.CognitiveServices management plane: accounts, keys, model deployments and soft delete), Azure Data Factory (Microsoft.DataFactory management plane: factories and integration runtimes), Azure Backup (Microsoft.RecoveryServices management plane: vaults, backup policies for VMs and workloads, and protected VMs), Managed Identity (Microsoft.ManagedIdentity + IMDS token endpoint), ARM template deployments (Microsoft.Resources/deployments), Azure Policy (Microsoft.Authorization policy definitions, set definitions, assignments and exemptions, with rule evaluation on writes and Microsoft.PolicyInsights compliance states), Azure RBAC (Microsoft.Authorization built-in role definitions and role assignments, stored and not enforced), Azure Management Groups (Microsoft.Management), Azure Resource Graph (Microsoft.ResourceGraph KQL queries), Microsoft Entra ID (OpenID Connect / OAuth2 token issuance, including interactive auth-code+PKCE sign-in), and a narrow Microsoft Graph slice (service principal discovery, group create and delete, group membership, user lookup and delete, app registrations and client secrets).
Default Port: 4577 (HTTP; also HTTPS when FLOCI_AZ_TLS_ENABLED=true via protocol-sniffing proxy). AMQP port: 5672 (Event Hubs). Kafka port: 9093 (Event Hubs, opt-in). k3s API: 6443-7443 (AKS). Redis: 6379-6399 (Azure Cache for Redis).
Tech Stack: Java, Quarkus, Docker-in-Docker for Functions. Artemis sidecar for Event Hubs AMQP. Redpanda sidecar for Kafka. k3s sidecar for AKS. Redis sidecar for Azure Cache for Redis.
TLS: Optional. Set FLOCI_AZ_TLS_ENABLED=true. Self-signed cert generated at runtime via BouncyCastle; served at GET /_floci/tls-cert for dynamic truststore installation.
-->

<p align="center">
  <img src="docs/assets/floci-azure-black.svg#gh-light-mode-only" alt="Floci Azure" width="500" />
  <img src="docs/assets/floci-azure-white.svg#gh-dark-mode-only" alt="Floci Azure" width="500" />
</p>

<p align="center">
  <strong>Any Cloud. Locally.</strong><br />
  Light, fluffy, and always free<br />
  No account. No auth token. No feature gates. Just <code>docker compose up</code>.
</p>

<p align="center">
  <a href="https://github.com/floci-io/floci-az/releases/latest"><img src="https://img.shields.io/github/v/release/floci-io/floci-az?label=latest%20release&color=blue" alt="Latest Release"></a>
  <a href="https://github.com/floci-io/floci-az/actions/workflows/release.yml"><img src="https://img.shields.io/github/actions/workflow/status/floci-io/floci-az/release.yml?label=build" alt="Build Status"></a>
  <a href="https://hub.docker.com/r/floci/floci-az"><img src="https://img.shields.io/docker/pulls/floci/floci-az?label=docker%20pulls" alt="Docker Pulls"></a>
  <a href="https://hub.docker.com/r/floci/floci-az"><img src="https://img.shields.io/docker/image-size/floci/floci-az/latest?label=image%20size" alt="Docker Image Size"></a>
  <a href="https://opensource.org/licenses/MIT"><img src="https://img.shields.io/badge/license-MIT-green" alt="License: MIT"></a>
  <a href="https://github.com/floci-io/floci-az/stargazers"><img src="https://img.shields.io/github/stars/floci-io/floci-az?style=flat" alt="GitHub Stars"></a>
</p>

<p align="center">
  <a href="#what-is-floci-az">What is Floci AZ?</a> ·
  <a href="#quick-start">Quick Start</a> ·
  <a href="#features">Features</a> ·
  <a href="#why-floci-az">Why Floci AZ?</a> ·
  <a href="#supported-services">Services</a> ·
  <a href="#sdk-integration">SDKs</a> ·
  <a href="#compatibility-testing">Compatibility</a> ·
  <a href="#configuration">Configuration</a> ·
  <a href="https://floci.io/floci-az/">Docs</a>
</p>

---

## What is Floci AZ?

Floci AZ is a free, open-source local Azure emulator for development, testing, and CI.

It gives you Azure-compatible services on your machine without requiring a cloud account, an auth token, or paid feature gates. Point your Azure SDK, CLI, or Terraform at `http://localhost:4577` and keep your existing workflows.

Floci AZ is the Azure member of the [Floci](https://github.com/floci-io) emulator family.

| Emulator | Cloud | Port |
|---|---|:---:|
| [floci](https://github.com/floci-io/floci) | AWS | 4566 |
| **[floci-az](https://github.com/floci-io/floci-az)** | **Azure** | **4577** |
| [floci-gcp](https://github.com/floci-io/floci-gcp) | GCP | 4588 |
| [floci-oci](https://github.com/floci-io/floci-oci) | OCI | 4599 |

## Quick Start

```yaml
# docker-compose.yml
services:
  floci-az:
    image: floci/floci-az:latest
    ports:
      - "4577:4577"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock  # required for Azure Functions
```

```bash
docker compose up
```

Or run directly:

```bash
docker run -d --name floci-az \
  -p 4577:4577 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  floci/floci-az:latest
```

All services are available at `http://localhost:4577`. Use any account name and key: SharedKey credentials are not validated.

Open `http://localhost:4577/_floci/ui` in a browser for the [web console](https://floci.io/floci-az/ui/), which floci-az starts on demand.

> **Azure Functions** requires access to the Docker socket so Floci AZ can spawn runtime containers on demand. Mount `/var/run/docker.sock` as shown above. If you don't use Functions, the socket mount is optional.

<details>
<summary><strong>TLS (for the Cosmos DB Java SDK)</strong></summary>

The Azure Cosmos DB Java SDK enforces TLS in gateway mode. Enable the built-in TLS proxy to serve HTTP and HTTPS on the same port:

```yaml
# docker-compose.yml
services:
  floci-az:
    image: floci/floci-az:latest
    ports:
      - "4577:4577"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
      - ./data:/app/data        # persist generated cert across restarts
    environment:
      FLOCI_AZ_TLS_ENABLED: "true"
      FLOCI_AZ_HOSTNAME: floci-az   # add Docker service name to cert SANs
```

The self-signed certificate is generated at startup and cached under `data/tls/`. Fetch it at runtime from `GET http://localhost:4577/_floci/tls-cert` to install it into your truststore: no static cert to bundle or import manually.

> **Terraform / OpenTofu (azurerm) also requires TLS.** The provider discovers the cloud over HTTPS (`GET https://<host>/metadata/endpoints`), so it fails against plain HTTP. See the [Terraform / OpenTofu guide](https://floci.io/floci-az/terraform/).

</details>

## Features

<details open>
<summary><strong>Local Azure without the cloud account</strong></summary>

Run Azure-compatible services locally without an Azure account, auth token, or paid feature gates.

</details>

<details>
<summary><strong>Real Docker where fidelity matters</strong></summary>

Azure Functions, Event Hubs, and Cosmos DB engine APIs (MongoDB, PostgreSQL, Cassandra, Gremlin) use real Docker-backed execution instead of shallow mocks.

</details>

<details>
<summary><strong>Drop-in Azure SDK compatibility</strong></summary>

Point standard Azure SDK clients at `http://localhost:4577`. Existing connection strings, credentials, and SDK workflows stay unchanged.

</details>

<details>
<summary><strong>Fast enough for CI</strong></summary>

The native image starts in milliseconds and keeps idle memory low, making it practical for local development and test pipelines.

</details>

<details>
<summary><strong>Configurable persistence</strong></summary>

Choose from in-memory, persistent, hybrid, and write-ahead log storage depending on the durability profile you need.

</details>

## Why Floci AZ?

Floci AZ gives you more services than the official local tools, consolidated on a single port, with a native image that starts in milliseconds.

| Feature             | Floci AZ                  | [Azurite](https://github.com/Azure/Azurite) | [Functions Core Tools](https://github.com/Azure/azure-functions-core-tools) |
|---------------------|---------------------------|---------------------------------------------|-----------------------------------------------------------------------------|
| Blob Storage        | ✅                         | ✅                                           | ❌                                                                           |
| Queue Storage       | ✅                         | ✅                                           | ❌                                                                           |
| Table Storage       | ✅                         | ✅                                           | ❌                                                                           |
| Azure Functions     | ✅                         | ❌                                           | ✅                                                                           |
| App Configuration   | ✅                         | ❌                                           | ❌                                                                           |
| Cosmos DB (SQL API) | ✅                         | ❌                                           | ❌                                                                           |
| Key Vault           | ✅                         | ❌                                           | ❌                                                                           |
| Event Hubs          | ✅                         | ❌                                           | ❌                                                                           |
| Service Bus         | ✅                         | ❌                                           | ❌                                                                           |
| Azure SQL Database  | ✅                         | ❌                                           | ❌                                                                           |
| Azure DB for PostgreSQL | ✅                     | ❌                                           | ❌                                                                           |
| AKS (Kubernetes)    | ✅                         | ❌                                           | ❌                                                                           |
| Container Apps      | ✅                         | ❌                                           | ❌                                                                           |
| API Management      | ✅                         | ❌                                           | ❌                                                                           |
| Virtual Machines    | ✅                         | ❌                                           | ❌                                                                           |
| Azure Cache for Redis | ✅                       | ❌                                           | ❌                                                                           |
| Container Registry  | ✅                         | ❌                                           | ❌                                                                           |
| Container Instances | ✅                         | ❌                                           | ❌                                                                           |
| Event Grid          | ✅                         | ❌                                           | ❌                                                                           |
| Azure Monitor / Logs | ✅                        | ❌                                           | ❌                                                                           |
| Communication Email | ✅                         | ❌                                           | ❌                                                                           |
| Managed Identity    | ✅                         | ❌                                           | ❌                                                                           |
| Template Deployments | ✅                        | ❌                                           | ❌                                                                           |
| Azure Policy        | ✅                         | ❌                                           | ❌                                                                           |
| Azure RBAC          | ✅                         | ❌                                           | ❌                                                                           |
| Azure Resource Graph | ✅                        | ❌                                           | ❌                                                                           |
| Management Groups   | ✅                         | ❌                                           | ❌                                                                           |
| Microsoft Entra ID  | ✅                         | ❌                                           | ❌                                                                           |
| Microsoft Graph     | ✅                         | ❌                                           | ❌                                                                           |
| Native binary       | ✅                         | ❌                                           | ✅                                                                           |
| Unified port        | ✅ (4577)                  | ❌                                           | ❌                                                                           |
| Storage modes       | ✅ (persistent/WAL/Hybrid) | ❌                                           | ❌                                                                           |
| Startup time        | **<100ms** (native image) | Moderate                                    | Fast                                                                        |
| License             | **MIT**                   | MIT                                         | MIT                                                                         |

<details>
<summary><strong>Azure Cosmos DB Emulator vs Floci AZ</strong></summary>

### What is the Azure Cosmos DB Emulator?

The [Azure Cosmos DB Emulator](https://learn.microsoft.com/en-us/azure/cosmos-db/emulator) is Microsoft's official local
emulator for Cosmos DB. It ships as a Windows installer or a **Windows-container** Docker image, exposes a built-in Data
Explorer UI, and supports multiple Cosmos DB APIs (SQL, MongoDB, Cassandra, Gremlin, Table). It is a faithful replica of
the cloud service, but it carries the full weight of that fidelity.

### Head-to-head

| Feature                          | Azure Cosmos DB Emulator                                 | Floci AZ                                                                                 |
|----------------------------------|----------------------------------------------------------|------------------------------------------------------------------------------------------|
| **Platform**                     | Windows-first (Windows containers historically required) | Linux-native containers: runs on Mac, Linux, and Windows                                 |
| **Docker image size**            | Heavy (~GBs depending on version/base image)             | Lightweight modular engines (~50 MB to a few hundred MB depending on selected APIs)      |
| **Startup time**                 | Slow startup (tens of seconds)                           | On-demand startup: only starts the required Cosmos API engine                            |
| **RAM required**                 | High memory usage (commonly ≥ 2 GB)                      | Minimal footprint: only active engines consume resources                                 |
| **Cosmos DB APIs**               | SQL (NoSQL), MongoDB, Cassandra, Gremlin, Table          | SQL (NoSQL), MongoDB, PostgreSQL, Cassandra, Gremlin, Table                              |
| **Cosmos API implementation**    | Microsoft proprietary emulator                           | API-specific compatibility engines                                                       |
| **NoSQL / SQL API provider**     | Native Cosmos Emulator                                   | 🟢 Embedded in-process engine: full SQL dialect, no Docker, instant startup             |
| **MongoDB API provider**         | Native Cosmos Emulator                                   | 🟢 MongoDB Community Server: identical wire protocol (BSON + OP_MSG)                    |
| **PostgreSQL API provider**      | Native Cosmos Emulator                                   | 🟢 Citus (the exact engine Azure runs): standard JDBC driver, zero code changes         |
| **Cassandra API provider**       | Native Cosmos Emulator                                   | 🟢 ScyllaDB: CQL-compatible, same DataStax driver                                       |
| **Gremlin API provider**         | Native Cosmos Emulator                                   | 🟡 Apache TinkerPop: standard traversals work; Cosmos extensions not emulated           |
| **Table API provider**           | Native Cosmos Emulator                                   | 🟢 In-memory (embedded): same `azure-data-tables` SDK, no Docker                        |
| **Other Azure services**         | Cosmos DB only                                           | Blob · Queue · Table · Functions · App Config · Cosmos DB in a unified local Azure stack |
| **HTTPS / certificates**         | Self-signed certificates required: must be imported into the OS/JVM trust store or validation disabled | Plain HTTP on `4577` by default. Optional TLS: set `FLOCI_AZ_TLS_ENABLED=true`, and HTTP and HTTPS are served on the same port `4577` via protocol-sniffing proxy; self-signed cert generated at runtime, no static cert bundled, cert available at `GET /_floci/tls-cert` |
| **Web UI / Data Explorer**       | ✅ Built-in                                               | ❌ API-focused local development environment                                              |
| **Open source**                  | ❌ Proprietary                                            | ✅ MIT                                                                                    |
| **CI/CD friendliness**           | ⚠️ Heavy images and slower pipelines                     | ✅ Fast startup and Linux-friendly containers                                             |
| **Startup model**                | Starts the full emulator stack                           | Starts only the requested Cosmos API engine                                              |
| **Container strategy**           | Monolithic emulator                                      | Modular provider-based architecture                                                      |
| **Cloud abstraction philosophy** | Cosmos-specific emulator                                 | Unified cloud abstraction through floci                                                  |
| **Primary goal**                 | Official local Cosmos emulator                           | Lightweight Azure-compatible local development and integration testing                   |
| **Behavioral parity**            | Higher Azure-specific behavior parity                    | High protocol/API compatibility, not full Azure infrastructure emulation                 |
| **RU/s and global distribution** | Partial simulation                                       | ❌ Not fully emulated                                                                     |
| **Multi-region replication**     | Partial support                                          | ❌ Not emulated                                                                           |
| **Consistency semantics**        | Azure-oriented                                           | Best-effort compatibility depending on engine                                            |
| **Recommended usage**            | Full local Cosmos-focused workflows                      | Fast local development, testing, CI/CD, and lightweight Azure integration workflows      |

> Floci AZ does not aim to fully reproduce Azure Cosmos DB internals or cloud infrastructure behavior.
>
> The goal is to provide high protocol and SDK compatibility through API-specific local engines optimized for:
>
> - local development
> - integration testing
> - CI/CD pipelines
> - lightweight developer environments
>
> Each Cosmos API is backed by the engine that most closely matches its protocol and driver behavior.
>
> Exact Azure features such as:
>
> - RU/s throughput semantics
> - global distribution
> - multi-region replication
> - autoscaling
> - exact consistency guarantees
> - Azure internal infrastructure behavior
>
> are intentionally considered out of scope.

### When to choose which

**Use the official emulator when you need:**

- Full fidelity with the Cosmos DB wire protocol and advanced features (stored procedures, triggers, change feed, TTL,
  RU/s governance, and multi-region topology simulation).
- The Data Explorer UI for manual data inspection.

**Use Floci AZ when you need:**

- A lightweight, cross-platform dev/test environment that starts in milliseconds.
- CI/CD pipelines on Linux runners (GitHub Actions, GitLab CI, CircleCI, etc.).
- Multiple Azure services in a single container: no juggling separate emulators.
- No TLS certificate headaches.
- Cosmos DB SQL API coverage is sufficient (CRUD, SQL queries, PATCH, transactional batch, pagination, aggregates,
  string functions).

</details>

## Architecture Overview

```mermaid
flowchart LR
    Client["Azure SDK / CLI"]

    subgraph FlociAz ["floci-az, port 4577"]
        Router["HTTP Router\nJAX-RS / Vert.x\nprotocol-sniffing TLS proxy"]

        subgraph Stateless ["Stateless Services"]
            A["App Configuration · Key Vault\nAPI Management · Event Grid\nVirtual Network · Virtual Machines\nContainer Instances · Monitor / Log Analytics\nCommunication Email\nManaged Identity · Azure Policy · Azure RBAC · Management Groups · Resource Graph · Microsoft Entra ID · Microsoft Graph · ARM management plane"]
        end

        subgraph Stateful ["Stateful Services"]
            B["Blob · Queue · Table\nCosmos DB (NoSQL)"]
        end

        subgraph Containers ["Container Services"]
            C["Azure Functions\nEvent Hubs\nService Bus\nAzure SQL\nAKS\nAzure Cache for Redis\nContainer Registry"]
            D["Cosmos engines\nmongo · citus · scylla · gremlin"]
        end

        Router --> Stateless
        Router --> Stateful
        Router --> Containers
        Stateless & Stateful --> Store[("StorageBackend\nmemory · hybrid · persistent · wal")]
    end

    Docker["Docker Engine"]
    Client -->|"HTTP/HTTPS :4577\nAzure wire protocol"| Router
    Containers -->|"Docker API\nsidecars & function containers"| Docker
```

## Supported Services

| Service                 | Routing                      | Notable operations                                                                                                                                                                                                    |
|-------------------------|------------------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **Blob Storage**        | `/{account}/`                | Create/delete containers, container metadata, public access levels, ACL with stored access policies and leases, upload/download/delete blobs, list blobs, blob versioning and soft delete; ADLS Gen2 DFS filesystem/path operations with Hadoop ABFS 3.3.4 compatibility; user delegation key/SAS |
| **Azure SignalR Service** | `/server/`, `/client/`, `*.service.signalr.net` | Default mode over WebSockets; ASP.NET Core hubs, JSON/MessagePack, groups, users, and broadcasts. Per-account isolation through `{account}.service.signalr.net` hostnames |
| **Queue Storage**       | `/{account}-queue/`          | Create/delete queues, send/receive/peek/delete messages, visibility timeout                                                                                                                                           |
| **Table Storage**       | `/{account}-table/`          | Create/delete tables, insert/get/update/upsert/delete entities; OData `$filter` / `$select` / `$top`; server-side pagination (continuation tokens); ETag optimistic concurrency; Entity Group Transactions (`$batch`) |
| **Azure Functions**     | `/{account}-functions/`      | Deploy & invoke HTTP-triggered functions (node, python, java, dotnet); warm-container pool                                                                                                                            |
| **App Configuration**   | `/{account}-appconfig/`      | Key-values, labels, feature flags, snapshots (async provisioning), revisions, locks, ETags; pagination (`@nextLink`), `$select`, `tags` filtering, `Accept-Datetime` time-travel, `Sync-Token`                        |
| **Cosmos DB (NoSQL)** | `/{account}-cosmos/`         | Databases, containers, documents CRUD + full SQL queries: always-on, no Docker. PATCH; transactional batch.  |
| **Cosmos DB NoSQL (embedded)** | `/{account}-cosmos-nosql/` | Same embedded SQL engine as above, exposed as a named engine endpoint. Opt-in with `FLOCI_AZ_SERVICES_COSMOS_ENGINES_NOSQL_ENABLED=true`; no Docker required. |
| **Key Vault**           | `/{account}-keyvault/`       | Self-signed certificates with PFX/PEM secrets; Secrets CRUD, versioning, soft-delete, properties update; Keys CRUD, backup/restore, rotation, RSA/EC/oct crypto (encrypt/decrypt/sign/verify/wrap/unwrap), `/rng`; Managed HSM (`/{account}-managedhsm/`) |
| **Event Hubs**          | AMQP `:5672` / Kafka `:9093` | AMQP 1.0 (Artemis sidecar), Kafka-compatible (Redpanda, opt-in)                                                                                                                                                       |
| **Service Bus**         | `/{account}-servicebus/` + AMQP `:5673` | Queues, topics, subscriptions (created dynamically); AMQP 1.0 data plane via Artemis sidecar, or mocked (management plane only); ARM management plane (`Microsoft.ServiceBus` namespaces, entities, authorization rules with `listKeys`) |
| **Azure SQL Database**  | ARM path + `/{account}-sql/` | Servers, databases, firewall rules; ARM-only by default, optional managed SQL Server 2025 containers                                                                                                                 |
| **Azure Database for PostgreSQL** | ARM path (`Microsoft.DBforPostgreSQL`) + `/{account}-postgres/` | Flexible servers, databases, firewall rules, configurations; Docker-backed `postgres:17-alpine` containers (no EULA), dynamic port allocation, or mocked |
| **Azure Database for MySQL** | ARM path (`Microsoft.DBforMySQL`) + `/{account}-mysql/` | Flexible servers, databases, firewall rules, configurations; Docker-backed `mysql:8.0` containers (no EULA), dynamic port allocation, or mocked |
| **Azure Database for MariaDB** | ARM path (`Microsoft.DBforMariaDB`) + `/{account}-mariadb/` | Servers (single-server model), databases, firewall rules, configurations; Docker-backed `mariadb:10.11` containers (no EULA), dynamic port allocation, or mocked |
| **Azure Kubernetes Service** | ARM path (`Microsoft.ContainerService`) | CreateOrUpdate, Get, Delete, List, agent pools, kubeconfig (`listClusterAdminCredential`); real k3s containers or mocked |
| **Azure Container Apps** | ARM path (`Microsoft.App`) + environment-specific app FQDN | Managed environment/app CRUD, Single/Multiple revisions, secrets, min/max replicas, Docker-backed HTTP ingress or mocked |
| **Azure App Service** | ARM path (`Microsoft.Web`) + `{site}.azurewebsites.net` | Sites, plans, site config, app settings and connection strings; container sites (`DOCKER\|<image>`) and code sites zip deployed through Kudu or run from a package URL run in Docker on their hostname, or mocked; deployment slots on `{site}-{slot}` hostnames, and slot swaps |
| **API Management**      | ARM path (`Microsoft.ApiManagement`) + `/{account}-apim/{service}/` | In-process APIM emulator for ARM resources, gateway routing, products/subscriptions, named values, backends, OpenAPI import, and a focused policy subset |
| **Virtual Network**     | ARM path (`Microsoft.Network`) | VNet, subnet, NIC, public IP and prefix, NAT gateway, NSG, private DNS zone (+ virtual network links, record sets), private endpoint (+ private DNS zone groups), and private link service ARM resources; subnet listing is scoped to the parent VNet; NIC private IPs are synthesized for VM/Terraform compatibility |
| **Virtual Machines**    | ARM path (`Microsoft.Compute`) | VM lifecycle (create/start/stop/deallocate/restart/delete/list), instanceView power state; VM extensions (stored, never run); managed disks and data disk attachment; disk encryption sets; SQL virtual machines (`Microsoft.SqlVirtualMachine`, settings stored, no SQL Server run); an empty Resource SKUs list; mocked by default (no Docker), or one Linux container per VM with `mocked: false` |
| **Azure Cache for Redis** | ARM path (`Microsoft.Cache`) | Cache CRUD, `listKeys`/`regenerateKey`; real `valkey/valkey:8-alpine` containers (data plane, primary key as password) or mocked; non-SSL port |
| **Azure Container Registry** | ARM path (`Microsoft.ContainerRegistry`) | Registry CRUD, `listCredentials`/`regenerateCredential`, `checkNameAvailability`; one shared `registry:2` (Docker Registry V2 push/pull, anonymous on its published port); `az acr login` through the Entra token exchange on `{name}.azurecr.io`; or mocked |
| **Azure Container Instances** | ARM path (`Microsoft.ContainerInstance`) | Container group lifecycle (create/update/delete/list by rg + subscription), `start`/`stop`/`restart` with spec-exact LRO shapes, container logs, instanceView, azurerm-safe read-backs (ports/resources always present, canonical enum casing, secrets never echoed); real Docker containers with shared-netns pod semantics (`localhost` between group members) or mocked |
| **Event Grid**          | ARM path (`Microsoft.EventGrid`) + `/{topic}-eventgrid/api/events` | Custom Topics, `listKeys`/`regenerateKey`, webhook `eventSubscriptions` with subject/eventType filters; publish in Event Grid + CloudEvents 1.0 schemas; async webhook delivery with retry; `SubscriptionValidationEvent` handshake; HTTP-only (no sidecar) |
| **Azure Monitor / Log Analytics** | ARM path (`Microsoft.OperationalInsights` / `Microsoft.Insights` / `Microsoft.OperationsManagement`) + `/dataCollectionRules/{id}/streams/{stream}` + `/v1/workspaces/{id}/query` | Workspaces, Data Collection Endpoints/Rules; metric alert rules and action groups (stored, never evaluated or notified); Log Analytics solutions (stored, nothing installed); Logs Ingestion API; Log Analytics query with a KQL subset (`where`/`project`/`take`/`limit` + timespan); subscription Activity Log with `Administrative` entries for every ARM write, delete and action (`$filter`, `$select`, `nextLink` paging); HTTP-only (no sidecar) |
| **Communication Services Email** | `/emails:send` + `/emails/operations/{id}` + `/emailMessages` + ARM path (`Microsoft.Communication`) | ACS Email send + status polling; in-memory inspection mailbox (Mailpit-style `GET /emailMessages`); communication/email services + domains via ARM; captures messages locally, no real delivery; HTTP-only (no sidecar)  |
| **Azure AI Search**     | ARM path (`Microsoft.Search`) + `/{account}-search/` | Search service CRUD, `listAdminKeys`/`regenerateAdminKey`, query keys, `checkNameAvailability`; index CRUD with ETags and statistics, and document upload, merge, delete, lookup and count, full-text search with filters, sorting and facets, vector and hybrid queries with query-time vectorizers (mock, OpenAI-compatible proxy or custom Web API), semantic ranking with captions and answers, suggestions, autocomplete and index aliases, and indexers that fill an index from Blob, Data Lake, Table and Cosmos DB through data sources and skillsets, on the data plane (`/{name}-search/`); searches run in a Solr sidecar (`solr:10.1.0-slim`) started with the first service |
| **Azure AI services / Azure OpenAI** | ARM path (`Microsoft.CognitiveServices`) | Account CRUD with the endpoint Azure answers per kind and custom subdomain, `listKeys`/`regenerateKey`, model deployments, deleted accounts (get, list, restore, purge); management plane only |
| **Azure IoT Hub**       | ARM path (`Microsoft.Devices`) + `{hub}.azure-devices.net` | IoT hub CRUD, shared access policies with `listkeys`, consumer groups, `skus`, `quotaMetrics` and `IotHubStats`, `checkNameAvailability`; device identity registry (`az iot hub device-identity`) with SAS checks; device telemetry over HTTPS, and over MQTT with an opt-in Artemis sidecar per hub; message routing to Cosmos DB endpoints, written into the embedded Cosmos DB for NoSQL; other endpoints do not deliver yet |
| **Azure Data Factory**  | ARM path (`Microsoft.DataFactory`) | Factory CRUD, `configureFactoryRepo`, managed virtual network, Azure and self-hosted integration runtimes with `listAuthKeys`/`regenerateAuthKey` and `getStatus`; management plane only (no pipelines) |
| **Azure Backup**        | ARM path (`Microsoft.RecoveryServices`) | Recovery Services vault CRUD with redundancy, immutability, monitoring and identity settings; VM (`V1` and `V2`), SQL Server, SAP HANA and SAP ASE backup policies with Azure's limits; protected VMs with their jobs and soft delete; management plane only (nothing is backed up) |
| **Managed Identity**    | ARM path (`Microsoft.ManagedIdentity`) + `/metadata/identity/oauth2/token` | User-assigned identities (server-generated `principalId`/`clientId`), federated identity credentials, system-assigned `identities/default`; IMDS token endpoint for `ManagedIdentityCredential` (point the SDK at the emulator with `AZURE_POD_IDENTITY_AUTHORITY_HOST`); v1.0 JWTs signed with the Entra key, verifiable via JWKS; HTTP-only (no sidecar) |
| **Microsoft Entra ID**  | `/{tenant}/oauth2/...` + `/.well-known/openid-configuration` | OpenID Connect provider: RS256-signed v1.0 and v2.0 tokens, discovery, JWKS; `client_credentials`, `password` (ROPC) and authorization code + PKCE grants; scoped OIDC UserInfo (`/oidc/userinfo`); Azure-shaped `AADSTS` errors; client secrets accepted as sent by default, checked against the directory with `validate-client-credentials: true`; HTTP-only (no sidecar) |
| **Microsoft Graph**     | `/v1.0/...`                  | Narrow slice sharing the Entra directory: service principal discovery (azurerm bootstrap), groups with `$filter` and `$expand=members`, group membership (`getMemberGroups`, `members/$ref`), app registrations with client secrets (`applications`, `addPassword` / `removePassword`); full Graph CRUD out of scope; HTTP-only (no sidecar) |
| **Azure Resource Manager** | `/subscriptions/...` + `/providers/...` | Tenants and subscriptions (`GET /tenants`, `GET /subscriptions`, registered on first use or refused under `parity: strict`), locations, resource groups (CRUD, `HEAD`, tags, `managedBy`), resource listing and `checkNameAvailability`, resource providers with `register` / `unregister`; ARM shells for storage accounts (with blob containers and queues), key vaults and managed HSMs, `Microsoft.Web/sites` and App Service plans (`Microsoft.Web/serverFarms`); management-plane fallthrough for the other `Microsoft.*` providers; HTTP-only (no sidecar) |
| **ARM Template Deployments** | ARM path (`Microsoft.Resources/deployments`) | `az deployment group create` and `azurerm_resource_group_template_deployment` at resource-group scope, and `az deployment sub create`: each resource created through the real ARM handlers, `dependsOn` and implicit `reference()` ordering, outputs read live, `validate`, `exportTemplate`, `cancel`; asynchronous with Azure's `operationStatuses` polling; `copy` loops; nested deployments (Bicep modules); linked templates (`templateLink`, `parametersLink`, `relativePath`); HTTP-only (no sidecar) |
| **Azure Policy**        | ARM path (`Microsoft.Authorization/policy*`) | Policy definitions, set definitions (initiatives), assignments and exemptions at management-group, subscription, resource-group and resource scope; `$filter` scope forms (`atScope()`, `atExactScope()`, `atScopeAndBelow()`); server-side `scope`, `instanceId`, `definitionVersion`, audit metadata and assignment identities; referential integrity on delete. Assigned rules are evaluated on every resource write: `deny` answers `RequestDisallowedByPolicy`, `append` amends the request, every fired effect is written to the Activity Log as `Microsoft.Authorization/policies/{effect}/action`; compliance states, summaries and on-demand `triggerEvaluation` scans through `Microsoft.PolicyInsights`; no built-ins seeded; HTTP-only (no sidecar) |
| **Azure RBAC**          | ARM path (`Microsoft.Authorization/role*`) | Built-in role definitions (Azure's own list, `roleName eq` lookup ignoring case) and role assignments at tenant, management-group, subscription, resource-group and resource scope; `atScope()`, `principalId eq` and `assignedTo()` list filters; `RoleAssignmentExists` and `RoleAssignmentUpdateNotPermitted` refusals; assignments go with a deleted resource group; stored, not enforced; no custom roles; HTTP-only (no sidecar) |
| **Azure Resource Graph** | ARM path (`Microsoft.ResourceGraph/resources`) | KQL queries over the emulator's `resources`, `resourcecontainers` and `policyresources` tables: the pipe operators, comparison and string operators, conversion and string functions Resource Graph clients send; `objectArray` and `table` result formats; `$top` / `$skip` / `$skipToken` paging; Azure's `BadRequest` details for invalid queries; HTTP-only (no sidecar) |
| **Azure Management Groups** | ARM path (`Microsoft.Management/managementGroups`) | Tenant root group, groups with `$expand=children\|path\|ancestors` and `$recurse`, patch (display name, parent), delete, descendants, subscription membership, `getEntities` with parent chains and counts, `checkNameAvailability`; HTTP-only (no sidecar) |

<details>
<summary><strong>API Management details</strong></summary>

Floci AZ includes an **in-process API Management emulator** intended for local development, SDK compatibility tests, and CI workflows that need APIM-shaped ARM resources plus a lightweight gateway. It is not a full Azure APIM gateway implementation.

APIM is available through:

- ARM-compatible resource paths under `Microsoft.ApiManagement`.
- Gateway routes under `/{account}-apim/{serviceName}/{apiPath...}`. With the default account this is `http://localhost:4577/devstoreaccount1-apim/{serviceName}/...`.

### Supported

- Management service resources: create, get, list, delete.
- API resources: create, get, list, delete.
- Operation resources: create, get, list, delete.
- Policy resources at service, API, and operation scope.
- Product resources and product-to-API links.
- Subscription resources with gateway subscription-key enforcement.
- Named values, including secret named values whose `properties.value` is not exposed in ARM responses.
- Backends and `<set-backend-service backend-id="...">`.
- OpenAPI JSON import for APIs, including operation generation from `paths`.
- OpenAPI reimport behavior that replaces previous generated operations.
- Gateway route matching for API paths and operation URL templates.
- Basic backend proxying when an API `serviceUrl` or backend policy is configured.

### Supported Policy Subset

The policy engine intentionally supports a focused subset:

- `<set-header>` with `exists-action="override"`, `skip`, `append`, and `delete`.
- `<set-query-parameter>` with `exists-action="override"`, `skip`, and `delete`.
- `<rewrite-uri template="...">`.
- `<set-backend-service base-url="...">`.
- `<set-backend-service backend-id="...">`.
- `<return-response>`.
- `<set-status code="...">` inside `return-response`.
- `<set-body>` inside `return-response`.
- Named value interpolation with `{{name}}` in supported policy values.

### Partial or Out of Scope

The APIM emulator is intentionally scoped. These features are not fully emulated:

- The full APIM policy language and C# policy expressions.
- JWT validation, OAuth/OIDC flows, certificates, mTLS, and managed identities.
- API revisions, API versions, version sets, releases, tags, groups, users, loggers, diagnostics, named value Key Vault references, and developer portal behavior.
- APIM networking, private endpoints, custom domains, DNS, scale units, regions, SKU behavior, and deployment lifecycle timing.
- Exact APIM error formats, tracing, analytics, caching, rate-limit counters, quota counters, and distributed gateway behavior.

The current goal is practical local parity for common APIM provisioning and gateway tests, not full Azure infrastructure simulation.

</details>

## Real Docker Integration

Floci AZ uses real Docker containers when in-process emulation would reduce fidelity.

| Service | Default image | What is real |
|---|---|---|
| Azure Functions | `mcr.microsoft.com/azure-functions/<runtime>` | Real Azure Functions runtime, warm container pool |
| Event Hubs AMQP | `apache/artemis` | Full AMQP 1.0 broker |
| Event Hubs Kafka | `redpandadata/redpanda` | Kafka-compatible broker (opt-in) |
| Cosmos DB MongoDB | `mongo:7` | MongoDB Community Server, full wire protocol |
| Cosmos DB PostgreSQL | `citusdata/citus:12` | Citus: the exact engine Azure runs |
| Cosmos DB Cassandra | `scylladb/scylla:6.2` | CQL-compatible drop-in |
| Cosmos DB Gremlin | `tinkerpop/gremlin-server:3.7.8` | Apache TinkerPop: standard Gremlin traversals |
| Azure SQL Database | `mcr.microsoft.com/mssql/server:2025-CU11-ubuntu-24.04` | Optional managed SQL Server engine (per server) |
| Azure Database for PostgreSQL | `postgres:17-alpine` | PostgreSQL engine (per flexible server) |
| Azure Database for MySQL | `mysql:8.0` | MySQL engine (per flexible server) |
| Azure Database for MariaDB | `mariadb:10.11` | MariaDB engine (per server) |
| AKS | `rancher/k3s:v1.37.2-k3s1` | Kubernetes API server via k3s |
| Azure Container Apps | User-provided images | Revision replicas with HTTP ingress through floci-az |
| Azure App Service | The site's `DOCKER\|<image>`, or its code stack's image | One container per site or slot, its hostname proxied through floci-az |
| Azure Cache for Redis | `valkey/valkey:8-alpine` | Redis / Valkey protocol (per cache) |
| Azure Container Registry | `registry:2` | OCI-compatible registry for docker push and docker pull (shared) |

Docker-backed services require the Docker socket:

```bash
docker run -d --name floci-az \
  -p 4577:4577 \
  -v /var/run/docker.sock:/var/run/docker.sock \
  floci/floci-az:latest
```

The Cosmos DB multi-API engines (MongoDB, PostgreSQL, Cassandra, Gremlin, plus the embedded NoSQL and Table engines) are disabled by default and configured separately: see the [Cosmos DB engine configuration](https://floci.io/floci-az/services/cosmos/#multi-api-engines) docs.

## Persistence and Storage Modes

Floci AZ features the same flexible storage architecture as Floci. Configure the storage mode globally via
`FLOCI_AZ_STORAGE_MODE` or override it per service.

|            Mode            | Behavior                                                             | Best for...                               | Durability |
|:--------------------------:|----------------------------------------------------------------------|-------------------------------------------|:----------:|
| **`memory`** **(Default)** | Entirely in-RAM. Data is lost when the container stops.              | Speed, ephemeral testing, CI pipelines.   |   ❌ None   |
|      **`persistent`**      | Data is loaded at startup and flushed to disk on graceful shutdown.  | Simple local dev with state preservation. | ⚠️ Medium  |
|        **`hybrid`**        | In-memory performance with periodic async flushing (every 5s).       | The perfect balance of speed and safety.  |   ✅ Good   |
|         **`wal`**          | Write-Ahead Log. Every mutation is logged to disk before responding. | Maximum durability for critical state.    | 💎 Highest |

> [!TIP]
> Use **`hybrid`** for a "it just works" experience that survives container restarts. For ephemeral integration tests
> where state doesn't matter, keep the default **`memory`** mode for maximum performance.

## SDK Integration

Floci AZ uses path-style routing:

| Service           | Endpoint                                              | Notes |
|-------------------|-------------------------------------------------------|-------|
| Blob              | `http://127.0.0.1:4577/{accountName}`                 | |
| Data Lake Storage Gen2 | `http://127.0.0.1:4577/{accountName}`            | This path-style address, a DFS host (`{accountName}.dfs.localhost.floci.io:4577`) or the `{accountName}.dfs.core.windows.net` Host header; maps to the Blob backend and supports Hadoop ABFS 3.3.4 filesystem/path flows, including HNS detection, conditional create/overwrite, properties/XAttrs, ACL metadata, leases, append/flush, listing, status, rename, and delete |
| Queue             | `http://127.0.0.1:4577/{accountName}-queue`           | |
| Table             | `http://127.0.0.1:4577/{accountName}-table`           | |
| Functions         | `http://localhost:4577/{accountName}-functions`       | |
| App Configuration | `http://localhost:4577/{accountName}-appconfig`       | Some SDKs require an `https://` URL: use a `ForceHttp` transport policy to rewrite to HTTP |
| Cosmos DB         | `http://localhost:4577/{accountName}-cosmos`          | Python / Node SDKs. **Java SDK:** enable TLS (`FLOCI_AZ_TLS_ENABLED=true`) and use `https://localhost:4577`: the SDK enforces TLS; cert auto-generated at runtime, fetch from `GET /_floci/tls-cert` |
| Key Vault         | `http://localhost:4577/{accountName}-keyvault`        | Some SDKs require an `https://` URL: use a `ForceHttp` transport policy to rewrite to HTTP |
| Event Hubs        | AMQP `amqp://localhost:5672` · Kafka `localhost:9093` | |

The standard development storage connection string works out of the box:

```text
DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;BlobEndpoint=http://127.0.0.1:4577/devstoreaccount1;QueueEndpoint=http://127.0.0.1:4577/devstoreaccount1-queue;TableEndpoint=http://127.0.0.1:4577/devstoreaccount1-table;
```

Use `127.0.0.1` rather than `localhost` in Storage endpoints. The .NET Storage SDK reads the account name from the path only when the host is an IP address or an Azurite port ([`IsHostIPEndPointStyle`](https://github.com/Azure/azure-sdk-for-net/blob/b665dd21a120cbb120357112b44e2b70fc50553b/sdk/storage/Azure.Storage.Common/src/Shared/UriExtensions.cs#L139)). With `localhost:4577` it takes the account as the container name, and requests fail with `501 NotImplemented`.

<details>
<summary><strong>Python</strong></summary>

```python
# azure-storage-blob
from azure.storage.blob import BlobServiceClient

conn_str = (
    "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;"
    "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;"
    "BlobEndpoint=http://127.0.0.1:4577/devstoreaccount1;"
)

client = BlobServiceClient.from_connection_string(conn_str)
client.create_container("my-container")

blob = client.get_container_client("my-container").get_blob_client("hello.txt")
blob.upload_blob(b"Hello from floci-az!")
print(blob.download_blob().readall())
```

```python
# azure-storage-queue
from azure.storage.queue import QueueServiceClient

conn_str = (
    "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;"
    "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;"
    "QueueEndpoint=http://127.0.0.1:4577/devstoreaccount1-queue;"
)

client = QueueServiceClient.from_connection_string(conn_str)
queue = client.create_queue("my-queue")
queue.send_message("Hello from floci-az!")
print(list(queue.receive_messages())[0].content)
```

```python
# azure-data-tables
from azure.data.tables import TableServiceClient

conn_str = (
    "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;"
    "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;"
    "TableEndpoint=http://127.0.0.1:4577/devstoreaccount1-table;"
)

service = TableServiceClient.from_connection_string(conn_str)
table = service.create_table("MyTable")
table.create_entity({"PartitionKey": "pk1", "RowKey": "rk1", "Value": "hello"})
print(table.get_entity("pk1", "rk1")["Value"])
```

</details>

<details>
<summary><strong>Java</strong></summary>

```java
BlobServiceClient client = new BlobServiceClientBuilder()
    .connectionString(
        "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;" +
        "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;" +
        "BlobEndpoint=http://127.0.0.1:4577/devstoreaccount1;")
    .buildClient();

client.createBlobContainer("my-container");

BlobClient blob = client.getBlobContainerClient("my-container").getBlobClient("hello.txt");
blob.upload(new ByteArrayInputStream("Hello from floci-az!".getBytes()), 20);
```

</details>

<details>
<summary><strong>Node.js / TypeScript</strong></summary>

```typescript
import { BlobServiceClient } from "@azure/storage-blob";

const CONN =
  "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;" +
  "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;" +
  "BlobEndpoint=http://127.0.0.1:4577/devstoreaccount1;";

const client = BlobServiceClient.fromConnectionString(CONN);
const { containerClient } = await client.createContainer("my-container");

const blob = containerClient.getBlockBlobClient("hello.txt");
await blob.upload(Buffer.from("Hello from floci-az!"), 20);
console.log((await blob.downloadToBuffer()).toString());
```

</details>

<details>
<summary><strong>Azure Functions</strong></summary>

Functions are managed via a REST management API and invoked over HTTP. The emulator spawns a real Azure Functions runtime container on first invoke and keeps it warm for subsequent calls.

```bash
BASE="http://localhost:4577/devstoreaccount1-functions"

# Create a function app
curl -s -X PUT "$BASE/admin/apps/my-app" \
  -H "Content-Type: application/json" \
  -d '{"runtime":"node","environment":{"MY_VAR":"hello"}}'

# Deploy a function (ZIP of your function code, base64-encoded)
ZIP_B64=$(base64 < my-function.zip)
curl -s -X PUT "$BASE/admin/apps/my-app/functions/hello" \
  -H "Content-Type: application/json" \
  -d "{\"handler\":\"index.handler\",\"timeoutSeconds\":60,\"zipBase64\":\"$ZIP_B64\"}"

# Invoke
curl "$BASE/api/my-app/hello?msg=world"
```

Supported runtimes: `node`, `python`, `java`, `dotnet`.

To select a Linux language version, pass the Azure-compatible `linuxFxVersion`.
For example, Python 3.12 uses `{"runtime":"python","linuxFxVersion":"Python|3.12"}`.

</details>

<details>
<summary><strong>Azure CLI (azfloci)</strong></summary>

`azfloci` is a companion CLI that acts as a transparent proxy for the official Azure CLI (`az`). It automatically injects the correct connection strings and disables SSL verification so you can use standard `az` commands against the local emulator.

```bash
# Optional: alias azfloci as az for a seamless experience
alias az='python3 /path/to/floci-az/azfloci/azfloci.py'

# Initialize or get connection string info
az setup

# Blob Storage
az storage container create --name my-container
az storage blob upload --container-name my-container --name hello.txt --file hello.txt
az storage blob list --container-name my-container --output table

# Queue Storage
az storage queue create --name my-queue
az storage message put --queue-name my-queue --content "Hello from CLI"

# Table Storage
az storage table create --name MyTable
```

`azfloci` automatically detects `--account-name` (defaulting to `devstoreaccount1`) and constructs the appropriate local endpoint.

</details>

<details>
<summary><strong>When your app runs in a separate container</strong></summary>

Set the service name as the hostname so returned URLs resolve correctly inside Docker Compose:

```yaml
services:
  floci-az:
    image: floci/floci-az:latest
    ports:
      - "4577:4577"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock
    networks:
      - app-net

  my-app:
    environment:
      AZURE_BLOB_ENDPOINT: http://floci-az:4577/devstoreaccount1
      AZURE_QUEUE_ENDPOINT: http://floci-az:4577/devstoreaccount1-queue
      AZURE_TABLE_ENDPOINT: http://floci-az:4577/devstoreaccount1-table
    depends_on:
      floci-az:
        condition: service_healthy
    networks:
      - app-net

networks:
  app-net:
```

</details>

## Compatibility Testing

The [`compatibility-tests`](./compatibility-tests/) directory validates Floci AZ across SDKs and tooling workflows. Each directory is one suite. App Configuration, Key Vault, Event Hubs, and Service Bus are exercised inside the SDK suites rather than as standalone modules.

| Module              | Language / Tool | Coverage |
|---------------------|-----------------|----------|
| `sdk-test-python`   | Python 3        | Blob, Queue, Table, Cosmos, App Configuration, Key Vault, ACR, Redis, VM, Managed Identity, AI Search (indexes, documents, queries, vector and semantic queries, suggestions, indexers) |
| `sdk-test-java`     | Java 21         | Storage, Cosmos (+ Mongo/PostgreSQL/Cassandra/Gremlin/Table/NoSQL engines), App Config, Key Vault, Event Hubs, Service Bus, Functions, Container Apps, API Management, SQL, PostgreSQL (Flexible Server), Managed Identity, Policy, AI Search (indexes, documents, queries, vector and semantic queries, suggestions, aliases, indexers) |
| `sdk-test-node`     | Node.js         | App Configuration, Blob, Cosmos, Event Hubs, Key Vault, Queue, Table, Service Bus, Entra ID, Managed Identity, AI Search (indexes, documents, queries, vector and semantic queries, suggestions, indexers) |
| `sdk-test-dotnet`   | .NET            | Blob service SAS, Cosmos (+ bracket properties, point partition, transactional batch), Key Vault (+ certificates, timestamps), Service Bus (+ lock renewal, metadata, peek-lock), AI Search (indexes, documents, queries, vector and semantic queries, suggestions, indexers), SignalR. The only suite covering SignalR |
| `sdk-test-cpp` †    | C++ 17          | Blob, Queue: Lifecycle plus the bodyless-error path no other SDK reproduces |
| `compat-terraform`  | Terraform       | `azurerm` provider apply/destroy (resource group, storage, key vault, VNet, VM, Redis, ACR) |
| `compat-opentofu`   | OpenTofu        | Same `azurerm` suite via `tofu`, plus PostgreSQL Flexible Server (server + database) |
| `compat-azcli` ‡    | Azure CLI       | `az` against a custom cloud with Entra service-principal login |
| `compat-azd`        | azd             | `azd auth`, `azd provision` with Terraform and Bicep, `azd down` against Azure's public hostnames |

† Built from source via vcpkg, so the image takes ~6 min cold (seconds if warm).

‡ Ships with the Entra ID feature ([#23](https://github.com/floci-io/floci-az/issues/23)).

Run the suites against a running container:

```bash
make test-python-compat
make test-java-compat
make test-node-compat
make test-cpp-compat
make test-cosmos-all    # Cosmos engine tests: MongoDB · PostgreSQL · Cassandra · Gremlin · Table · NoSQL (requires Docker)
make test-iac-compat    # Terraform + OpenTofu
make compat-docker      # full matrix
```

## Migrating from Azurite

Azurite users can point their existing connection strings at Floci AZ with a single endpoint change.

```
# Before (Azurite default)
DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02...;BlobEndpoint=http://127.0.0.1:10000/devstoreaccount1;QueueEndpoint=http://127.0.0.1:10001/devstoreaccount1;TableEndpoint=http://127.0.0.1:10002/devstoreaccount1;

# After (Floci AZ, single port)
DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;AccountKey=Eby8vdM02...;BlobEndpoint=http://127.0.0.1:4577/devstoreaccount1;QueueEndpoint=http://127.0.0.1:4577/devstoreaccount1-queue;TableEndpoint=http://127.0.0.1:4577/devstoreaccount1-table;
```

The account name and key are the same. Floci AZ consolidates all services onto port `4577`: no more separate ports per service.

## Image Tags

All images are native (multi-arch `linux/amd64` + `linux/arm64`).

| Channel | Standard | Compat with Azure CLI and azfloci |
|---|---|---|
| Release, floating | `latest` | `latest-compat` |
| Release, pinned | `x.y.z` | `x.y.z-compat` |
| Nightly, floating | `nightly` | `nightly-compat` |
| Nightly, dated | `nightly-mmddyyyy` | `nightly-mmddyyyy-compat` |

Use `latest` for stable releases, a pinned version for reproducible builds, and `nightly` to track `main`.

```yaml
image: floci/floci-az:latest         # recommended
image: floci/floci-az:latest-compat  # includes Azure CLI and azfloci
image: floci/floci-az:x.y.z          # pinned release
image: floci/floci-az:nightly        # track main
```

### Release train

Stable releases ship on the **15th and the last day of each month**, cut automatically at 00:30 US Central time. Between trains, `floci/floci-az:nightly` tracks `main`. Every merged fix is available the next day, and dated `nightly-mmddyyyy` tags let you pin a specific night's build.

Versions are derived from Conventional Commits by [semantic-release](https://github.com/semantic-release/semantic-release); `CHANGELOG.md` is generated, never hand-edited. Releases are cut from `main` only: there are no maintenance branches.

## Configuration

All settings are overridable via environment variables (`FLOCI_AZ_` prefix).

| Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_PORT` | `4577` | Port exposed by the API |
| `FLOCI_AZ_BASE_URL` | `http://localhost:4577` | Base URL used when the emulator returns service URLs |
| `FLOCI_AZ_HOSTNAME` | Unset | Hostname added to returned URLs and TLS cert SANs when running inside Docker Compose |
| `FLOCI_AZ_TLS_ENABLED` | `false` | Enable HTTP+HTTPS on the same port via protocol-sniffing proxy |
| `FLOCI_AZ_PARITY` | `compat` | How closely the ARM platform answers follow Azure: `compat` keeps every response as floci-az has always given it, `azure` gives Azure's answers (resource-group update and cascading delete, listed subscriptions), `strict` adds Azure's refusals (unknown subscription or resource group, and Blob, Queue and Table requests without a credential they accept). See the [ARM docs](docs/services/arm.md#parity-levels) |
| `FLOCI_AZ_STORAGE_MODE` | `memory` | Storage mode: `memory`, `persistent`, `hybrid`, or `wal` |
| `FLOCI_AZ_STORAGE_PATH` | `/app/data` | Directory used for persisted state |
| `FLOCI_AZ_DOCKER_DOCKER_HOST` | `unix:///var/run/docker.sock` | Docker socket used to spawn function and sidecar containers |
| `FLOCI_AZ_DOCKER_ENDPOINT_MODE` | `auto` | How sidecar containers are addressed: `auto` (container name or IP and internal port inside Docker, `localhost` and the published port otherwise) or `published` (the Docker daemon's host and the published port, for remote daemons such as docker-in-docker or kubedock) |
| `FLOCI_AZ_DOCKER_PUBLISH_LOOPBACK` | `false` | Publish sidecar container ports on `127.0.0.1` instead of every interface, when the Docker daemon is local |
| `FLOCI_AZ_DOCKER_RESOURCE_NAMESPACE` | _(unset)_ | Namespace inserted into the name of every container and volume floci-az creates (`floci-az-<ns>-...`) and added as the `floci_namespace` label, so parallel emulator instances on one Docker host don't collide |

Per-service enable flags (`FLOCI_AZ_SERVICES_<SERVICE>_ENABLED`), TLS certificate paths, Cosmos engine settings, and the rest are documented in the full reference.

Full reference: [configuration docs](https://floci.io/floci/configuration/environment-variables/)

### Per-service storage override

You can set a different storage mode for each service independently:

```yaml
# docker-compose.yml
environment:
  FLOCI_AZ_STORAGE_MODE: memory
  FLOCI_AZ_STORAGE_SERVICES_BLOB_MODE: wal
```

### Multi-container Docker Compose

When your application runs in a separate container, use the service name as the hostname so returned URLs (such as blob/queue/table endpoints) resolve correctly:

```yaml
services:
  floci-az:
    image: floci/floci-az:latest
    ports:
      - "4577:4577"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock  # required for Azure Functions
    networks:
      - app-net

  my-app:
    environment:
      AZURE_BLOB_ENDPOINT: http://floci-az:4577/devstoreaccount1
      AZURE_QUEUE_ENDPOINT: http://floci-az:4577/devstoreaccount1-queue
      AZURE_TABLE_ENDPOINT: http://floci-az:4577/devstoreaccount1-table
      AZURE_FUNCTIONS_ENDPOINT: http://floci-az:4577/devstoreaccount1-functions
      AZURE_APPCONFIG_ENDPOINT: https://floci-az:4577/devstoreaccount1-appconfig  # https required by App Config SDK (use ForceHttp transport in your client)
    depends_on:
      floci-az:
        condition: service_healthy
    networks:
      - app-net

networks:
  app-net:
```

For the **Cosmos DB multi-API engines** (MongoDB, PostgreSQL, Cassandra, Gremlin, and the embedded NoSQL and Table engines), including enable flags, image/port overrides, the `/connect` endpoint, and SDK examples, see the [Cosmos DB engine configuration](https://floci.io/floci-az/services/cosmos/#multi-api-engines) docs.

<details>
<summary><strong>Cosmos DB API parity rationale</strong></summary>

Each engine's compatibility level is determined by how closely the underlying runtime matches
what Azure Cosmos DB actually runs in production.

---

**🟢 PostgreSQL API: very high parity**

Azure Cosmos DB for PostgreSQL *is* Citus, a distributed PostgreSQL extension developed by
the same team that runs inside Azure. The wire protocol, query language, and drivers are
identical to vanilla PostgreSQL.

- **Client SDK**: standard PostgreSQL JDBC driver (`org.postgresql:postgresql`), the same
  driver you use in production, unchanged. [Official quickstart](https://learn.microsoft.com/en-us/azure/cosmos-db/postgresql/quickstart-app-stacks-java).
- **Engine**: `citusdata/citus:12` Docker image (the exact same project).
- **Known gaps**: Azure-specific HA/scaling, multi-region replication, and Azure RBAC
  are infrastructure features with no local equivalent.
- **Note**: Microsoft is retiring this API. The recommended migration path is Azure Database
  for PostgreSQL (Elastic Clusters) or Cosmos DB for NoSQL.

---

**🟢 MongoDB API: very high parity**

Azure Cosmos DB for MongoDB exposes the full MongoDB wire protocol (BSON + OP_MSG).
Connecting with any MongoDB driver targets the same binary framing and command set
regardless of whether the server is a real `mongod` or the Azure Cosmos service.

- **Client SDK**: any MongoDB driver (`mongodb-driver-sync`, `pymongo`, `mongodb` Node.js
  package), and the connection string format is identical.
- **Engine**: `mongo:7` Community Server, the reference implementation of the protocol.
- **Known gaps**: Azure-specific index types (wildcard compound), `$lookup` with `let`
  in some API versions, and RU/s throughput governance.

---

**🟢 Table API: high parity**

The Azure Table Storage REST API is a straightforward OData/JSON HTTP API. floci-az
implements it directly in-process, with no Docker required. Because the protocol is pure HTTP
with a well-documented spec, compatibility is structural: the same SDK targets the same URLs
and receives the same JSON shapes.

- **Client SDK**: `azure-data-tables` SDK for Java, Python, Node.js, .NET. Use the official
  Cosmos DB for Table pattern: `.endpoint()` + `AzureNamedKeyCredential`. See
  [Java quickstart](https://learn.microsoft.com/en-us/azure/cosmos-db/table/quickstart-java).
  The connection string format is also supported for backward compatibility.
- **Engine**: in-memory (`ConcurrentHashMap`), instant startup, zero Docker overhead.
- **Supported query operators**: OData `eq`, `ne`, `gt`, `ge`, `lt`, `le`, `and`, `or`, `not`;
  `$filter`, `$top`, `$select`.
- **Known gaps**: Cosmos DB RU/s throughput model, TTL-based expiry, server-side pagination
  continuation tokens beyond `$top`.

---

**🟢 Cassandra API: high parity**

Azure Cosmos DB for Cassandra implements the Apache Cassandra CQL binary wire protocol
(native transport, port 9042). Any CQL-compatible driver connects transparently.
ScyllaDB is a CQL-compatible drop-in replacement that shares the same driver ecosystem.

- **Client SDK**: DataStax Java Driver (`com.datastax.oss:java-driver-core`), `cassandra-driver-core`,
  or any CQL v4 client. The contact point and port are all you need to change.
- **Engine**: `scylladb/scylla:6.2` (default) or any Apache Cassandra image via the image override.
- **Known gaps**: some Cosmos-specific TTL semantics, Cosmos RBAC, Cassandra LWT (lightweight
  transactions) edge cases, and `ALLOW FILTERING` query restrictions differ slightly.

---

**🟡 Gremlin API: medium parity**

Azure Cosmos DB for Gremlin is built on Apache TinkerPop. Standard Gremlin traversals
work identically. However, Cosmos DB adds proprietary extensions (partition key semantics,
bulk executor, certain graph-level operations) that TinkerPop Gremlin Server does not implement.

- **Client SDK**: `gremlin-driver` (`org.apache.tinkerpop:gremlin-driver`), connecting via
  WebSocket to port 8182, same as in production.
- **Engine**: `tinkerpop/gremlin-server:3.7.8`.
- **Known gaps**: Cosmos DB `pk` partition key column requirement, `addE`/`addV` Cosmos
  extensions, bulk import API, and multi-region graph consistency guarantees.

---

**🟢 NoSQL / SQL API: very high parity (embedded engine)**

Both NoSQL endpoints are in-process, with no Docker and instant startup:

| Endpoint | Use case | SQL queries | Docker |
|---|---|---|---|
| `{account}-cosmos` | CRUD + SQL, always-on | ✅ Full SQL dialect | No |
| `{account}-cosmos-nosql` | Named engine endpoint, opt-in | ✅ Full SQL dialect | No |

The **embedded NoSQL engine** implements the
[Azure Cosmos DB SQL grammar](https://learn.microsoft.com/en-us/azure/cosmos-db/nosql/query/overview)
in-process:

- `SELECT`, `WHERE`, `ORDER BY`, `GROUP BY`, `OFFSET LIMIT`, `SELECT TOP`, `SELECT DISTINCT`
- Aggregates: `COUNT`, `SUM`, `AVG`, `MIN`, `MAX`
- Predicates: `=`, `!=`, `IN`, `BETWEEN`, `LIKE`, `NOT`, `AND`, `OR`, `IS_DEFINED`, `IS_NULL`,
  `CONTAINS`, `STARTSWITH`, `ENDSWITH`, `STRINGEQUALS`, `REGEXMATCH`, `ARRAY_CONTAINS`
- Conditional: `IIF(condition, trueVal, falseVal)`
- String functions: `LOWER`, `UPPER`, `LENGTH`, `CONCAT`, `SUBSTRING`, `TRIM`, `REPLACE`,
  `REVERSE`, `INDEX_OF`, `LEFT`, `RIGHT`, `TOSTRING`, `STRINGJOIN`, `STRINGSPLIT`
- Math functions: `ABS`, `CEILING`, `FLOOR`, `ROUND`, `SQRT`, `POWER`, `LOG`, `LOG10`,
  `EXP`, `SIGN`, `TRUNC`, `PI`, `RAND`
- Array functions: `ARRAY_LENGTH`, `ARRAY_SLICE`, `ARRAY_CONCAT`
- Type checks: `IS_STRING`, `IS_NUMBER`, `IS_BOOL`, `IS_ARRAY`, `IS_OBJECT`,
  `IS_INTEGER`, `IS_PRIMITIVE`
- Named parameters (`@name`)
- **Client SDK**: `azure-cosmos` Java SDK. Enable TLS (`FLOCI_AZ_TLS_ENABLED=true`) and point to `https://localhost:4577`; fetch the runtime cert from `GET /_floci/tls-cert` and install it into your truststore.
- **Known gaps**: JOIN with nested arrays, full-text / vector search, geospatial,
  multi-region and RU/s governance features.

</details>

## Non-Goals and Constraints

To prevent configuration errors, note what Floci AZ **does not** do:

1. **HTTPS (most services):** All services run on plain HTTP on port `4577` by default. Do not use `DefaultEndpointsProtocol=https` unless you have explicitly enabled TLS. For SDKs that require an `https://` URL (App Configuration, Key Vault), use a `ForceHttp` transport policy to rewrite the request back to HTTP before it is sent.
2. **TLS (optional):** Set `FLOCI_AZ_TLS_ENABLED=true` to enable HTTP+HTTPS on the same port `4577` via a protocol-sniffing proxy. A self-signed certificate is generated at runtime and persisted under `data/tls/`; it regenerates automatically when `FLOCI_AZ_HOSTNAME` or `FLOCI_AZ_BASE_URL` changes. Fetch the active certificate PEM from `GET /_floci/tls-cert` to install it dynamically into your truststore. The **Azure Cosmos DB Java SDK** requires TLS. Enable this when using it.
3. **No Web UI:** There is no dashboard at `4577`. It is an API-only emulator.
4. **Authentication:** In `dev` mode (default), all keys are accepted without validation.
5. **Production Scale:** Designed for dev/test. Not for high-availability storage.

## Community

Join the Floci community on [Slack](https://floci.io/slack) or [GitHub Discussions](https://github.com/orgs/floci-io/discussions). Feature ideas, compatibility questions, design tradeoffs, and rough proposals are welcome.

## Sponsors

Floci is independent open source, funded by the people and companies who use it.
Sponsorship buys gratitude and nothing else: every emulated service is free for
everyone, forever, and no sponsor gets features, priority, or roadmap influence
that the rest of the Flock does not.

### 🥇 Gold

Large logo with top placement in the emulator READMEs and on floci.io, plus a
mention in release notes.

[IceGuard](https://github.com/iceguard) · [Softmax](https://softmax.com/)

### 🥈 Silver

Logo in the emulator READMEs and on floci.io, plus a mention in release notes.

*Your logo here. [Become a sponsor](https://github.com/sponsors/floci-io).*

### 🥉 Community

Name in the emulator READMEs, a sponsor badge on GitHub, and our sincere thanks.

[AutoScout24](https://www.autoscout24.com) · [Nexxion AI](https://nexxion.ai/) · [Rod Jenkins](https://github.com/scriptmonkey) · [RangeWX](https://rangewx.com) · [Kris Monsen](https://github.com/N35N0M)

Every sponsor, including the Friends of the Flock who support Floci outside these
tiers, is listed in [THANKS.md](https://github.com/floci-io/.github/blob/main/THANKS.md).

**[Sponsor Floci](https://github.com/sponsors/floci-io)**

## Star History

<p align="center">
  <a href="https://www.star-history.com/?repos=floci-io%2Ffloci-az&type=date&legend=top-left">
    <picture>
      <source media="(prefers-color-scheme: dark)" srcset="https://api.star-history.com/chart?repos=floci-io/floci-az&type=date&theme=dark&legend=top-left" />
      <source media="(prefers-color-scheme: light)" srcset="https://api.star-history.com/chart?repos=floci-io/floci-az&type=date&legend=top-left" />
      <img width="600" alt="Star History Chart" src="https://api.star-history.com/chart?repos=floci-io/floci-az&type=date&legend=top-left" />
    </picture>
  </a>
</p>

## Contributors

<a href="https://github.com/floci-io/floci-az/graphs/contributors">
  <img src="https://contrib.rocks/image?repo=floci-io/floci-az&max=100&columns=20" alt="Contributors" />
</a>

## License

MIT. Use it however you want.
