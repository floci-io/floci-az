# Azure App Service

Floci-AZ serves App Service sites that run a container image on the site's own hostname,
`{site}.azurewebsites.net`. The site, its plan, its configuration and its app settings are created through the
`Microsoft.Web` ARM API (see [Azure Resource Manager](arm.md)); this page covers how a site runs.

Real mode starts the site's image in Docker on the first request to its host. Mocked mode, the default, keeps the
site's ARM state and answers its host with `503` without starting Docker.

## What runs

A site runs when its `siteConfig.linuxFxVersion` names an image, as App Service on Linux runs a custom container:

| Site setting | How the container uses it |
|---|---|
| `linuxFxVersion: DOCKER\|<image>` | The image to run, pulled on first use (`DOCKER\|nginx:1.27`, `DOCKER\|mcr.microsoft.com/...`) |
| `appCommandLine` | Appended to the run as the container's command, split on whitespace with shell-style quotes |
| `WEBSITES_PORT` app setting | The port the container serves HTTP on; `80` when unset |
| App settings | Environment variables, by name |
| Connection strings | Environment variables named with App Service's prefix for their type, such as `SQLAZURECONNSTR_{name}`, `MYSQLCONNSTR_{name}` or `CUSTOMCONNSTR_{name}` |

The container also gets `WEBSITE_SITE_NAME`, `WEBSITE_HOSTNAME` and `WEBSITE_RESOURCE_GROUP`.

A site whose settings change (a site PUT, a `config/web` PUT, new app settings or connection strings) keeps its
running container until its next request, which restarts it with the new settings. A container that stopped is
started again the same way. Deleting the site stops and removes its container.

A site with `enabled: false` answers `403`, and its next request stops the container it ran. A site whose
`linuxFxVersion` is a code stack (`PYTHON|3.12`,
`NODE|20-lts` and the like) answers `503`: deploying code to a site is not supported yet. A code stack on a Function
App still provisions the app in the [Functions](functions.md) data plane, as before.

## Reaching a site

Requests to the site's `defaultHostName`, through port 4577, are proxied to its container with the path, query,
body and headers the client sent, plus `X-Forwarded-For` and `X-Forwarded-Proto`:

```bash
curl -H "Host: mysite.azurewebsites.net" http://localhost:4577/
```

`{site}.azurewebsites.localhost` reaches the same site without a hosts-file entry; it looks the name up in the
public cloud first, then in the other clouds. A site in the US Government cloud answers on `{site}.azurewebsites.us`. A host that names no site answers App Service's `404 Web Site not found`
page; so does a site's Kudu host, `{site}.scm.azurewebsites.net`, which is not served yet.

A site with `httpsOnly: true` answers a plain HTTP request with a `301` to the same URL over HTTPS when
`floci-az.tls.enabled` is on; with TLS off there is no HTTPS to send it to, so it serves HTTP. The generated TLS
certificate names `*.azurewebsites.net`, `*.azurewebsites.us` and `*.azurewebsites.localhost`.

| Status | When |
|---|---|
| `301` | `httpsOnly: true` on a plain HTTP request, with TLS on |
| `403` | The site has `enabled: false` |
| `404` | No site owns the hostname |
| `502` | The container stopped answering |
| `503` | Mocked mode, a code-stack site, an invalid `WEBSITES_PORT`, or a container that did not start or did not accept connections in time |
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

## Configuration

```yaml
floci-az:
  services:
    app-service:
      enabled: true
      mocked: true
      start-timeout-seconds: 60
      request-timeout-seconds: 230
```

| Environment variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_APP_SERVICE_ENABLED` | `true` | Serves sites on their hostnames. The `Microsoft.Web` ARM API answers either way |
| `FLOCI_AZ_SERVICES_APP_SERVICE_MOCKED` | `true` | Keeps site state without starting containers |
| `FLOCI_AZ_SERVICES_APP_SERVICE_START_TIMEOUT_SECONDS` | `60` | How long a started container has to accept connections on its port |
| `FLOCI_AZ_SERVICES_APP_SERVICE_REQUEST_TIMEOUT_SECONDS` | `230` | Timeout for one proxied request, App Service's own front-end limit |

Set `mocked: false` to run sites, which requires access to the Docker daemon. Containers join
`floci-az.services.docker-network` when it is set, and get floci-az's embedded DNS when it runs, so a site can reach
floci-az's other services by their Azure hostnames.

## Not supported yet

- Deploying code: Kudu (`{site}.scm.azurewebsites.net`), zip deploy, OneDeploy and `WEBSITE_RUN_FROM_PACKAGE`
- Code-stack sites (`PYTHON|`, `NODE|`, `DOTNETCORE|`, `JAVA|`, `PHP|`) and Windows sites
- `COMPOSE|` multi-container sites
- Deployment slots
- Registry credentials from `DOCKER_REGISTRY_SERVER_USERNAME` and `DOCKER_REGISTRY_SERVER_PASSWORD`: private images
  pull with the credentials in `floci-az.docker.registry-credentials`
- Scaling out: a site runs one container, whatever its plan's worker count
