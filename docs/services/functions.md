# Azure Functions

Floci-AZ emulates Azure Functions by spawning real Azure Functions runtime Docker containers
on demand and proxying HTTP invocations to them.

## Requirements

- Docker daemon reachable at `/var/run/docker.sock` (bind-mounted into the floci-az container)
- Internet access on first use to pull the runtime images

## Supported Runtimes

| Runtime | Image |
|---|---|
| `node` | `mcr.microsoft.com/azure-functions/node:4` |
| `python` | `mcr.microsoft.com/azure-functions/python:4` |
| `java` | `mcr.microsoft.com/azure-functions/java:4` |
| `dotnet` | `mcr.microsoft.com/azure-functions/dotnet-isolated:4` |

## Endpoint

```
http://localhost:4577/{accountName}-functions
```

Default account: `devstoreaccount1`

---

## Management API

### Apps

| Method | Path | Description |
|---|---|---|
| `PUT` | `/admin/apps/{appName}` | Create or update a function app |
| `GET` | `/admin/apps/{appName}` | Get a function app |
| `GET` | `/admin/apps` | List all function apps |
| `DELETE` | `/admin/apps/{appName}` | Delete a function app and all its functions |

**Create app request body:**
```json
{
  "runtime": "python",
  "linuxFxVersion": "Python|3.12",
  "environment": {
    "MY_VAR": "hello"
  }
}
```

`linuxFxVersion` is optional. When set, floci-az selects the matching Azure Functions
Linux image, such as `mcr.microsoft.com/azure-functions/python:4-python3.12`, or
`mcr.microsoft.com/azure-functions/dotnet-isolated:4-dotnet-isolated10.0` for `DOTNET-ISOLATED|10.0`.
An in-process `DOTNET|<version>` stack keeps the default `dotnet-isolated:4` image.
The ARM-compatible `Microsoft.Web/sites` and `Microsoft.Web/sites/{name}/config/web`
paths accept the same setting under `properties.siteConfig.linuxFxVersion` and
`properties.linuxFxVersion`, respectively.

The sites persist under the global storage mode, in the `arm-web` store, and `GET
/subscriptions/{sub}/providers/Microsoft.Web/sites` lists a subscription's sites. A site name is a global DNS name
(`{name}.azurewebsites.net`): the first subscription to create it owns it, and a create from another subscription or
resource group is refused with `409` in App Service's error shape (`Code: Conflict`, `ErrorEntity.ExtendedCode:
54001`) until the owner deletes it. `POST /subscriptions/{sub}/providers/Microsoft.Web/checknameavailability`
answers from the same ownership for a `Site` or `Microsoft.Web/sites` name. Paths that differ only in case address
the same site. With `parity-overrides.strict-names` a name outside 2 to 60 letters, digits and hyphens, or starting
or ending with a hyphen, is refused with `400 InvalidResourceName` (see [ARM name syntax](arm.md#name-syntax)).

A site PUT replaces the site whole, as in Azure, and reads back the `kind`, `tags` and `properties` it sent
(`serverFarmId`, `httpsOnly`, `virtualNetworkSubnetId` and the rest), with `state: Running` and
`defaultHostName: {name}.azurewebsites.net` (the App Service suffix of the subscription's cloud). A `SystemAssigned` identity gets a `principalId` and `tenantId`, kept
across re-PUTs so role assignments to it stay valid. A `PUT` of `config/web` replaces the stored `siteConfig` whole
and keeps the rest of the site. The `appSettings` and `connectionStrings` lists a site PUT or a `config/web` PUT sends
are kept as the site's `config/appsettings` and `config/connectionstrings`, where azurerm reads them back, and left out
of the stored `siteConfig`, as in Azure; a PUT that leaves a list out keeps what is stored.

A site's other config documents (`sites/{name}/config/{configName}`: `appsettings`, `authsettings`,
`authsettingsV2`, `azurestorageaccounts`, `backup`, `connectionstrings`, `logs`, `metadata`, `pushsettings` and
`slotConfigNames`) are stored ARM documents with no runtime behind them, served with the methods the App Service
REST API defines for each: `PUT` replaces a config's `properties` whole; `logs`, `slotConfigNames` and
`authsettingsV2` also answer `GET`; the configs that carry secrets read back only through their `.../list` action
(`POST`, or `GET` for `authsettingsV2`); `backup` also answers `DELETE`. Another method answers `405`. A config never
written reads back with empty `properties`, except `backup`, which answers `404` until one is set, as Azure does
for a site without a backup. Config names match ignoring case and read back as
the API spells them; a name the API does not define, or a site that does not exist, answers `404`. Deleting a site
deletes its configs. Only `config/web` reaches the Function App runtime. `POST .../config/publishingcredentials/list`
returns the site's `$sitename` deployment user and a password generated on the first call and kept until the site
is deleted. `sites/{name}/basicPublishingCredentialsPolicies/{ftp|scm}` answer `GET` and `PUT` for
whether FTP and SCM basic auth are allowed: a policy never written reads back `allow: true`, Azure's default for a
new site, and the collection lists both.

App Service plans (`Microsoft.Web/serverFarms`) are stored ARM documents in the same `arm-web` store, with no
runtime behind them: `PUT` creates or replaces a plan, `PATCH` changes only the `sku`, `kind`, `tags` and
`properties` it sends, and `GET` lists them per resource group or across a subscription. The `sku`, `kind` and
`properties` (including `reserved` for Linux) read back as written. A plan name is unique within its resource group
only, so it claims no global name. Paths under a plan (`.../serverFarms/{name}/virtualNetworkConnections` and the
like) answer `404`, and `numberOfSites` stays `0`: a plan does not count the sites that reference it.

### Functions

| Method | Path | Description |
|---|---|---|
| `PUT` | `/admin/apps/{appName}/functions/{funcName}` | Deploy a function (ZIP upload) |
| `GET` | `/admin/apps/{appName}/functions/{funcName}` | Get function details |
| `GET` | `/admin/apps/{appName}/functions` | List functions in an app |
| `DELETE` | `/admin/apps/{appName}/functions/{funcName}` | Delete a function |

**Deploy function request body:**
```json
{
  "handler": "index.handler",
  "timeoutSeconds": 60,
  "zipBase64": "<base64-encoded ZIP>"
}
```

For the Node.js and Python v1 model, the ZIP must contain your function code in
the Azure Functions v4 layout:
```
host.json
{funcName}/function.json
{funcName}/index.js   (or handler file for the runtime)
```

Python v2 model packages are also supported. A Python v2 ZIP is identified by
`function_app.py` at its root and is extracted to the application root:
```
host.json
function_app.py
.python_packages/lib/site-packages/   (optional)
```
The package's `host.json` is preserved. Its `extensions.http.routePrefix`
controls the internal worker route; when omitted, the default is `/api`.
The emulator's public invocation URL remains `/api/{appName}/{funcName}`.

### Invocation

| Method | Path | Description |
|---|---|---|
| `GET` / `POST` | `/api/{appName}/{funcName}[?...]` | Invoke an HTTP-triggered function |

---

## Warm Container Pool

By default, floci-az keeps function containers warm after first use (LIFO pool, one per function).
Containers are evicted after `FLOCI_AZ_SERVICES_FUNCTIONS_CONTAINER_IDLE_TIMEOUT_SECONDS` seconds of inactivity (default 300 s / 5 minutes).

To disable warm reuse and get a fresh container per invocation:

```yaml
environment:
  FLOCI_AZ_SERVICES_FUNCTIONS_EPHEMERAL: "true"
```

---

## Mocked Mode

Set `mocked: true` (default `false`) to run the Functions service without Docker:

```yaml
environment:
  FLOCI_AZ_SERVICES_FUNCTIONS_MOCKED: "true"
```

In mocked mode the management plane (create app, deploy/list/get/delete
function) works entirely from state and no runtime container is ever launched.
Because user code cannot execute without the runtime container, invocations
(`POST api/{app}/{func}`) return a synthetic `200` stub instead of running the
function. Useful for tests and CI environments without a Docker daemon.

| Environment Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_FUNCTIONS_MOCKED` | `false` | Mocked mode (management plane only, no Docker; invocations return a synthetic 200 stub) |

---

## Embedded DNS (Docker-in-Docker)

When floci-az is itself running inside Docker, it starts an embedded UDP/53 DNS server and
injects it into every spawned function container. This lets function containers resolve
`localhost.floci.io` and every name under it, plus custom hostnames (configured via
`floci-az.hostname` or `floci-az.dns.extra-suffixes`), to floci-az's Docker-network IP: useful when functions connect to Blob Storage using a
hostname-based endpoint rather than a raw IP.

On the host, no DNS setup is needed; the embedded server is a no-op.

---

## Linux Native Docker: Firewall Note

On native Linux Docker (not Docker Desktop), function containers reach the host via
`host.docker.internal` (automatically mapped to `host-gateway`). If you run UFW with the
default `INPUT DROP` policy, invocations will time out. Fix:

```bash
sudo ufw allow in on docker0
```

This is not needed on Docker Desktop (macOS/Windows) or when floci-az runs inside Docker.
