# Azure App Service

Floci-AZ serves App Service web apps on the site's own hostname, `{site}.azurewebsites.net`: a site that runs a
container image, or a code site (Node, Python, .NET, Java) running the package last deployed through its Kudu host,
`{site}.scm.azurewebsites.net`. The site, its plan, its configuration and its app settings are created through the
`Microsoft.Web` ARM API (see [Azure Resource Manager](arm.md)); this page covers how a site is deployed and runs.
A site's [deployment slots](#deployment-slots) are sites of their own on `{site}-{slot}.azurewebsites.net`.

Real mode starts the site's container in Docker on the first request to its host. Mocked mode, the default, keeps
the site's ARM state and its deployments, and answers its host with `503` without starting Docker.

## Container sites

A site whose `siteConfig.linuxFxVersion` names an image runs it, as App Service on Linux runs a custom container:

| Site setting | How the container uses it |
|---|---|
| `linuxFxVersion: DOCKER\|<image>` | The image to run, pulled on first use (`DOCKER\|nginx:1.27`, `DOCKER\|mcr.microsoft.com/...`) |
| `appCommandLine` | Appended to the run as the container's command, split on whitespace with shell-style quotes |
| `WEBSITES_PORT` app setting | The port the container serves HTTP on; `80` when unset |
| `WEBSITES_CONTAINER_START_TIME_LIMIT` app setting | Seconds the container has to answer HTTP once started, from 10 to 1800; `start-timeout-seconds` when unset |
| App settings | Environment variables, by name |
| Connection strings | Environment variables named with App Service's prefix for their type, such as `SQLAZURECONNSTR_{name}`, `MYSQLCONNSTR_{name}` or `CUSTOMCONNSTR_{name}` |

The container also gets `WEBSITE_SITE_NAME`, `WEBSITE_HOSTNAME` and `WEBSITE_RESOURCE_GROUP`.

## Code sites

A web app whose `linuxFxVersion` names a code stack runs the stack's official image with its active deployment's
package in `/home/site/wwwroot`. A site is a web app unless its `kind` names a Function App; a site PUT without a
`kind`, as azurerm's `azurerm_linux_web_app` sends, reads back `app,linux`, as in Azure:

| `linuxFxVersion` | Image | Started with, when `appCommandLine` is unset |
|---|---|---|
| `NODE\|20-lts` | `node:20-slim` | `npm start` when `package.json` has a start script, else the first of `server.js`, `app.js` and `index.js` |
| `PYTHON\|3.12` | `python:3.12-slim` | gunicorn on `app:app` or `application:app`, when gunicorn is installed |
| `DOTNETCORE\|8.0` | `mcr.microsoft.com/dotnet/aspnet:8.0` | `dotnet` on the dll of the one `*.runtimeconfig.json` |
| `JAVA\|17-java17` | `eclipse-temurin:17-jre` | `java -jar app.jar`, else the one jar |

The site serves HTTP on its `WEBSITES_PORT` app setting, `8080` when unset, and is told it in `PORT` (and in
`ASPNETCORE_URLS` for .NET, `SERVER_PORT` for Java). `PORT` and `SERVER_PORT` are read-only, as App Service documents
them: an app setting of either name does not change them. Its `appCommandLine` is run by a shell in
`/home/site/wwwroot`. With the app setting `SCM_DO_BUILD_DURING_DEPLOYMENT` set to `true`, a Node site runs
`npm install` and a Python site `pip install -r requirements.txt` before it starts, as App Service's build would;
otherwise the package must carry its dependencies. The build runs each time the container starts and counts against
the start time limit, so a site with a slow install may need `WEBSITES_CONTAINER_START_TIME_LIMIT` raised. App settings and connection strings become environment variables as for a container site.

A code site that nothing was deployed to yet answers `200` with App Service's placeholder page. Other stacks (`PHP|`,
`TOMCAT|`) answer `503`.

A Function App (`kind` `functionapp,linux`) is not served on its hostname: its functions are deployed and invoked
through the [Functions](functions.md) data plane. A code-stack site of any kind still provisions an app there, as
before.

## Deploying through Kudu

Each site answers its Kudu host, `{site}.scm.azurewebsites.net`, with the deployment API that azurerm's
`zip_deploy_file` and `az webapp deploy` use. The site's ARM document lists that host in `hostNameSslStates`
(`hostType: Repository`), where clients find it.

| Request | Answers |
|---|---|
| `POST /api/zipdeploy[?isAsync=true]` | Deploys the zip body: `200`, or `202` with `Location: /api/deployments/latest` when async |
| `POST /api/publish?type=zip[&async=true]` | The same, as OneDeploy |
| `GET /api/deployments`, `GET /deployments` | The site's deployments, newest first |
| `GET /api/deployments/latest`, `GET /api/deployments/{id}` | One deployment: `status` `4` (Success) or `3` (Failed), `complete`, `active` |
| `GET /api/deployments/{id}/log` | The deployment's log |

A request authenticates with Basic auth as the site's publishing user, `$site` and the password that
`POST .../config/publishingcredentials/list` returns, unless the site's `scm` basic publishing credentials policy
sets `allow: false`; any bearer token is also accepted. Anything else answers `401`.

A deployment completes before its response: the zip is checked and stored, so an async deploy's record already reads
`status: 4`. A body that is not a zip, names a path outside `wwwroot`, holds a symlink that leads out of it, or has
an entry that does not decompress records a failed deployment and answers `400`, and the site keeps running its active
one. A symlink inside `wwwroot`, such as `node_modules/.bin`'s, stays a symlink. A second deployment while one is being stored answers `409`. A
Function App's package is refused with `400`: deploy it through the Functions data plane.

Packages are kept under `code-path`, in a directory per site: the active one and the one it replaced, which a
container starting at the moment of the deployment may still be copying. Deleting the site removes them, its
deployments and its container. A state reset removes those site directories, and nothing else under `code-path`.

## Run from package

The app setting `WEBSITE_RUN_FROM_PACKAGE` chooses the package a code site runs, as in Azure:

| Value | The site runs |
|---|---|
| `1` | Its active Kudu deployment, as deployed: `SCM_DO_BUILD_DURING_DEPLOYMENT` is ignored |
| A URL (`https://...`) | The zip at that URL, fetched each time its container starts. It needs no Kudu deployment, and Kudu answers a deployment with `409`, as Kudu does |

A URL that names a blob floci-az serves is read from the Blob service in-process, so it needs no DNS entry: the
account's own host (`https://{account}.blob.core.windows.net/{container}/{blob}?{sas}`, as `primaryEndpoints` and
azurerm write it, or another cloud's blob suffix), the emulator form on floci-az's own hostnames
(`http://{account}.blob.localhost:4577/...`, or `{account}.blob.` before the host of floci-az's base URL or
`hostname`), or a path-style URL on floci-az's address (`http://localhost:4577/{account}/{container}/{blob}`). It is
read as a Get Blob of that URL: a SAS in the query is checked as the Blob service checks it, `snapshot` selects a
snapshot, and a blob written with a customer-provided key is refused, since the URL carries no key. Any other URL is
fetched over HTTP, following redirects, and must finish downloading within 5 minutes.

The URL is read from inside floci-az, so a host-side address that only maps to floci-az's port from outside it, such
as a port Docker published, is fetched over HTTP and does not reach it. The account's own host form works from
anywhere, on any port.

A package that cannot be fetched, or is not a zip, fails the start with `503`; the page names the URL without its
query or user info, so a SAS token or password is not shown. Changing the setting restarts the site on its next
request. A new blob at the same URL is picked up when the site restarts:

```bash
az webapp restart -g web -n mysite
# or: POST /subscriptions/{sub}/resourceGroups/{rg}/providers/Microsoft.Web/sites/{name}/restart
```

A custom container site ignores `WEBSITE_RUN_FROM_PACKAGE`, as in Azure.

## Restarts

A site whose settings change (a site PUT, a `config/web` PUT, new app settings or connection strings) or that gets a
new deployment keeps its running container until its next request, which restarts it. So does a site that is
restarted through `POST .../sites/{name}/restart`, which also stops a Function App's warm containers, so its next
invocation starts a new one. A container that stopped is
started again the same way. Before a request reaches a started container, floci-az waits for it to answer
`GET /robots933456.txt`, App Service's warmup probe, with any status.

A site with `enabled: false` answers `403`, and its next request stops the container it ran.

## Deployment slots

A slot (`sites/{name}/slots/{slot}`) is created, read, listed and deleted through the same ARM API as its site, and
runs as one: a container image or a code stack, with its own `config/{name}` documents (app settings, connection
strings, `config/web` and the rest), publishing credentials (`$site__slot`), basic publishing credentials policies,
`restart` action, container and Kudu host. Its host is `{site}-{slot}.azurewebsites.net`, and its Kudu host
`{site}-{slot}.scm.azurewebsites.net`. That host name is a site name too, so a slot whose host name a site already
has answers App Service's `409` conflict, as does a site named for an existing slot's host. A slot created without a
`kind` or a `location` takes its site's. Deleting a site deletes its slots. A slot cannot be named `production`,
which is how a swap's `targetSlot` names the site.

```bash
az webapp deployment slot create -g web -n mysite --slot staging
az webapp deploy -g web -n mysite --slot staging --src-path app.zip --type zip
az webapp deployment slot swap -g web -n mysite --slot staging --target-slot production
```

A swap (`POST .../sites/{name}/slotsswap`, or `POST .../slots/{slot}/slotsswap` with any `targetSlot`, `production`
included) exchanges the two sides' content and the settings Azure swaps, then restarts both:

| Swapped | Stays in its slot |
|---|---|
| The deployed packages and their Kudu deployment records | Host names, publishing credentials and their policies |
| `siteConfig`, the stack and start command among it | `alwaysOn`, `cors`, IP restrictions, the TLS versions, `vnetRouteAllEnabled`, the HTTP logging switches and `numberOfWorkers` in `siteConfig` |
| App settings, connection strings and storage mounts | The ones the site's `config/slotConfigNames` names, app settings ending in `_EXTENSION_VERSION`, and the log retention settings `WEBSITE_HTTPLOGGING_RETENTION_DAYS` and `DIAGNOSTICS_AZUREBLOBRETENTIONDAYS` |
| | `httpsOnly`, `identity`, `tags`, and the `logs`, `authsettings` and `backup` documents |

The site's `slotSwapStatus` records the last swap: `sourceSlotName` is the slot that came into production through
the site's own `slotsswap`, which is what `azurerm_web_app_active_slot` waits for. A swap answers `409` while a Kudu
deployment to either side is in progress. Slots of a Function App can be created, but a swap of them is refused,
since the code their functions run lives in the Functions data plane. If floci-az stops partway through a swap, the
packages it had moved aside are kept, and the next swap of that site answers `500` naming their directory until they
are moved back.

## Reaching a site

Requests to the site's `defaultHostName`, through port 4577, are proxied to its container with the path, query,
body and headers the client sent, plus `X-Forwarded-For` and `X-Forwarded-Proto`:

```bash
curl -H "Host: mysite.azurewebsites.net" http://localhost:4577/
```

`{site}.azurewebsites.localhost` reaches the same site without a hosts-file entry; it looks the name up in the
public cloud first, then in the other clouds. A site in the US Government cloud answers on `{site}.azurewebsites.us`.
A host that names no site answers App Service's `404 Web Site not found` page. The Kudu host answers only under the
cloud's own suffix (`{site}.scm.azurewebsites.net`), so point it at floci-az with a hosts-file entry or DNS.

A site with `httpsOnly: true` answers a plain HTTP request with a `301` to the same URL over HTTPS when
`floci-az.tls.enabled` is on; with TLS off there is no HTTPS to send it to, so it serves HTTP. The generated TLS
certificate names `*.azurewebsites.net`, `*.azurewebsites.us` and `*.azurewebsites.localhost`, and the Kudu hosts'
`*.scm.azurewebsites.net` and `*.scm.azurewebsites.us`.

| Status | When |
|---|---|
| `301` | `httpsOnly: true` on a plain HTTP request, with TLS on |
| `403` | The site has `enabled: false` |
| `404` | No site owns the hostname |
| `502` | The container stopped answering |
| `503` | Mocked mode, a Function App, a stack floci-az does not run, an invalid `WEBSITES_PORT`, or a container that did not start or did not answer HTTP in time |
| `504` | The container did not answer within `request-timeout-seconds` |

## Example

```bash
SITE=/subscriptions/dev/resourceGroups/web/providers/Microsoft.Web/sites/mysite
curl -X PUT "http://localhost:4577$SITE?api-version=2024-11-01" \
  -H 'Content-Type: application/json' \
  -d '{"location":"eastus","kind":"app,linux,container","properties":{"siteConfig":{
        "linuxFxVersion":"DOCKER|hashicorp/http-echo:latest",
        "appCommandLine":"-listen=:5678 -text=hello",
        "appSettings":[{"name":"WEBSITES_PORT","value":"5678"}]}}}'

curl -H "Host: mysite.azurewebsites.net" http://localhost:4577/
```

A Node web app, deployed through Kudu:

```bash
SITE=/subscriptions/dev/resourceGroups/web/providers/Microsoft.Web/sites/mynode
curl -X PUT "http://localhost:4577$SITE?api-version=2024-11-01" \
  -H 'Content-Type: application/json' \
  -d '{"location":"eastus","kind":"app,linux","properties":{"siteConfig":{"linuxFxVersion":"NODE|20-lts"}}}'
PASSWORD=$(curl -s -X POST "http://localhost:4577$SITE/config/publishingcredentials/list?api-version=2024-11-01" \
  | jq -r .properties.publishingPassword)

curl -u "\$mynode:$PASSWORD" -H "Host: mynode.scm.azurewebsites.net" \
  --data-binary @app.zip http://localhost:4577/api/zipdeploy
curl -H "Host: mynode.azurewebsites.net" http://localhost:4577/
```

## Configuration

```yaml
floci-az:
  services:
    app-service:
      enabled: true
      mocked: true
      start-timeout-seconds: 60
      request-timeout-seconds: 230
      code-path: ${user.home}/.floci-az/appservice
```

| Environment variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_APP_SERVICE_ENABLED` | `true` | Serves sites on their hostnames. The `Microsoft.Web` ARM API answers either way |
| `FLOCI_AZ_SERVICES_APP_SERVICE_MOCKED` | `true` | Keeps site state without starting containers |
| `FLOCI_AZ_SERVICES_APP_SERVICE_START_TIMEOUT_SECONDS` | `60` | How long a started container has to answer HTTP on its port, unless the site sets `WEBSITES_CONTAINER_START_TIME_LIMIT` |
| `FLOCI_AZ_SERVICES_APP_SERVICE_REQUEST_TIMEOUT_SECONDS` | `230` | Timeout for one proxied request, App Service's own front-end limit |
| `FLOCI_AZ_SERVICES_APP_SERVICE_CODE_PATH` | `~/.floci-az/appservice` (`/app/data/appservice` in the Docker images) | Where packages deployed through Kudu are kept |

Set `mocked: false` to run sites, which requires access to the Docker daemon. Containers join
`floci-az.services.docker-network` when it is set, and get floci-az's embedded DNS when it runs, so a site can reach
floci-az's other services by their Azure hostnames.

## Not supported yet

- Kudu beyond deployments: the VFS, command and log-stream APIs, and OneDeploy types other than `zip`
- Function App packages through Kudu or `WEBSITE_RUN_FROM_PACKAGE`, and the legacy `WEBSITE_RUN_FROM_ZIP` and
  `WEBSITE_USE_ZIP` settings
- The ARM deployment APIs (`sites/{name}/deployments`, `deploymentStatus`): deployments are read through Kudu
- `PHP|` and `TOMCAT|` code sites, and Windows sites
- `COMPOSE|` multi-container sites
- Swap with preview (`applySlotConfig`, `resetSlotConfig`), auto swap, and routing a share of traffic to a slot
- The App Service plan tier slots need in Azure (Standard or higher), and the length limit on a site and slot name
  together: a slot works on any plan
- Registry credentials from `DOCKER_REGISTRY_SERVER_USERNAME` and `DOCKER_REGISTRY_SERVER_PASSWORD`: private images
  pull with the credentials in `floci-az.docker.registry-credentials`
- Scaling out: a site runs one container, whatever its plan's worker count
