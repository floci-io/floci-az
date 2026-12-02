# Emulator Endpoints

Besides the Azure APIs, floci-az serves a few endpoints of its own on the main port (`4577`). They
are not part of any Azure contract: use them for health probes, test isolation and TLS setup.

| Method | Path | Response |
|---|---|---|
| `GET` | `/_floci/health` | `200` with the health body below, or `503` when a service reports a problem |
| `GET` | `/health` | Same as `/_floci/health` |
| `GET` | `/ready` | `200` `{"status": "UP"}` once startup has finished, `503` `{"status": "DOWN"}` before |
| `GET` | `/_floci/info` | `200` with the [emulator manifest](#emulator-manifest) |
| `GET` | `/_floci/ui` | Starts the [web console](../ui/index.md) and serves the page that waits for it |
| `GET` | `/_floci/ui/status` | `200` `{"ready", "url", "error"}`: the console's state, polled by that page |
| `GET` | `/_floci/tls-cert` | `200` with the TLS certificate (`application/x-pem-file`), or `404` with a JSON explanation when TLS is off |
| `GET` | `/_floci/ca.pem` | Same PEM as `/_floci/tls-cert`, as `text/plain`, with the same JSON `404` when there is no certificate |
| `GET` | `/_floci/init` | `200` with the [init status](#init-status) |
| `POST` | `/_floci/state/reset` | `200` `{"status": "OK"}`, after clearing the state of every service |
| `POST` | `/_admin/reset` | **Deprecated.** `204`, after the same reset. Use `/_floci/state/reset` |
| `GET`, `DELETE` | `/_admin/policy/evaluations` | **Deprecated.** The policy effects that fired. Read them from the [Activity Log](../services/policy.md#inspecting-what-fired) |
| any | any other `/_floci/...` path | `404` `{"error": "NotFound", "path": "<path>"}` |

The `/_floci` paths are the control-plane contract every Floci emulator serves (floci-aws, floci-gcp, floci-oci
and floci-az), so one client can probe, wait for and reset any of them the same way. `/health` and `/ready` are
kept as aliases. A request for a `/_floci` path is never routed to a storage account, whatever
its `Host` header names.

## Deprecated `/_admin` paths

The `/_admin` prefix is deprecated and will be removed once the Floci clients (floci-cli, floci-ui and the
Testcontainers modules) have released on `/_floci`. Until then its remaining paths answer as before, and the
first call to each logs one warning that names the replacement:

| Deprecated path | Use instead |
|---|---|
| `POST /_admin/reset` (`204`) | `POST /_floci/state/reset` (`200` `{"status": "OK"}`), the same reset |
| `GET`, `DELETE /_admin/policy/evaluations` | The subscription [Activity Log](../services/policy.md#inspecting-what-fired), filtered on `category eq 'Policy'` |
| `GET /_admin/accounts`, `DELETE /_admin/accounts/{name}` | Removed; they now answer the JSON `404`. List storage accounts with ARM `Microsoft.Storage/storageAccounts` |

## Health

`GET /_floci/health` answers as soon as the HTTP server is up:

```json
{"status": "UP", "cloud": "az", "version": "0.14.0", "edition": "floci-az-always-free",
 "services": {"appconfig": "running", "blob": "running", "cosmos-mongo": "available", "...": "..."}}
```

| Field | Meaning |
|---|---|
| `status` | `UP`, or `DOWN` with a `503` and a `problems` map when a service reports a problem |
| `cloud` | Always `az`, the same emulator id as the [emulator manifest](#emulator-manifest) |
| `version` | The floci-az release the image was built from (`FLOCI_AZ_VERSION`), or `dev` for a local build |
| `edition` | Always `floci-az-always-free` |
| `services` | Every service, `running` when it is enabled and `available` when it is not. The same services as the [emulator manifest](#emulator-manifest) |

The image's `HEALTHCHECK` (`/usr/local/bin/healthcheck.sh`) probes this path. `/health` is an alias
with the same body. See [Health Check](docker-compose.md#health-check) for using it from Docker Compose.

## Emulator manifest

`GET /_floci/info` describes the running emulator: its endpoint, every service and whether it is enabled, the
default subscription, tenant, location and storage account, and the web console settings. A console started
by floci-az reads it; scripts can too:

```bash
curl -s http://localhost:4577/_floci/info | jq '.services | map_values(select(. == "enabled")) | keys'
```

The fields are specified in [Console Contract v2](../ui/console-contract.md#the-manifest).

## Web console

`GET /_floci/ui` starts the [web console](../ui/index.md) the first time it is called and serves a page that
redirects to it once it is ready. `GET /_floci/ui/status` is what that page polls: `ready` is true once the
console reaches floci-az, `url` is set as soon as the console has started, and `error` says why it could not
start.

A browser opening `/` gets floci-az's dashboard page. Only a `GET` or `HEAD` at `/` whose `Accept` header
asks for `text/html` gets it, so SDKs and `curl` still get the Cosmos DB account at `/`.

## Readiness

`GET /ready` answers `503` with `{"status": "DOWN"}` until every service has finished its startup work (for
example Service Bus `start-on-boot` or eager Cosmos engines) and again once shutdown begins. In between it
answers `200` with `{"status": "UP"}`, or `503` when a service reports a problem. `/health` does not wait for
startup to finish.

## Init status

`GET /_floci/init` reports the startup stages in the shape every Floci emulator shares. floci-az runs no init
scripts, so every `scripts` list is empty:

```json
{"completed": {"boot": true, "start": true, "ready": true, "shutdown": false},
 "scripts": {"boot": [], "start": [], "ready": [], "shutdown": []}}
```

`completed.ready` follows [readiness](#readiness): it is `false` until startup has finished and again once shutdown
begins, when `completed.shutdown` turns `true`. Wait on it, or on `/ready`, before sending work.

## TLS certificate

When `FLOCI_AZ_TLS_ENABLED=true`, `GET /_floci/tls-cert` returns the certificate clients should trust:
the generated CA certificate by default, your own CA when `FLOCI_AZ_TLS_CA_CERT_PATH` is set, or the
supplied certificate file when `FLOCI_AZ_TLS_CERT_PATH` is set.
With TLS off, or before the certificate exists, it answers
`404` with a JSON body (`tlsEnabled`, `error`, `message`) that says which. A successful answer is plain PEM, so
`curl -o` output goes straight into a trust store. See
[Trust the certificate](../terraform.md#2-trust-the-certificate) for the per-OS commands.

`GET /_floci/ca.pem` serves the same PEM as `text/plain`, and answers the same JSON `404` when there is no
certificate. It is part of the Floci control-plane contract (floci-aws serves the same path), so a client can
build its trust store from one URL whatever the cloud:

```bash
curl -s -o floci-ca.pem http://localhost:4577/_floci/ca.pem
```

### Wildcard domain

The generated certificate names `localhost.floci.io` and `*.localhost.floci.io`, the domain every Floci emulator
uses. When floci-az runs in Docker, its [embedded DNS](../services/functions.md#embedded-dns-docker-in-docker)
resolves the same names to floci-az, so a container can reach it as, for example,
`https://mystorageaccount.localhost.floci.io:4577` and validate the certificate.

Earlier releases named `localhost.floci-az.io` instead, which the embedded DNS never answered. The certificate still
carries `localhost.floci-az.io` and `*.localhost.floci-az.io` for this release so clients configured with them keep
validating; move them to `localhost.floci.io`, as the old names will be dropped. Upgrading changes the certificate's
names, so floci-az issues a new certificate and, when the stored CA may not sign the new domain, a new CA that clients
must trust again.

### Azure's own hosts

A client such as azd has no custom-cloud support: it always calls `management.azure.com` and
`login.microsoftonline.com`. `FLOCI_AZ_TLS_PUBLIC_HOSTS=true` (`floci-az.tls.public-hosts`, off by default) adds
`management.azure.com`, `management.core.windows.net`, `login.microsoftonline.com` and `graph.microsoft.com` to the
self-signed certificate and to the embedded DNS. floci-az already routes these by path, so a client only needs to resolve
them to floci-az and trust its certificate.

Turning this on or off changes the certificate's names, so the certificate is regenerated and clients must trust it
again.

Set it as an environment variable or a system property, like the other TLS settings: the certificate is made before
the configuration files load, so a value in `application.yml` is ignored.

!!! warning
    A client that trusts this CA will accept floci-az as Azure for these names. Trust it only in an environment where
    those calls should reach the emulator, never on a machine that also talks to real Azure with the same trust store.

## Reset

`POST /_floci/state/reset` wipes all emulator state across every service and returns `200` with
`{"status": "OK"}`. Call it between test suites to start from a clean emulator without restarting the container:

```bash
curl -X POST http://localhost:4577/_floci/state/reset
```

`POST /_admin/reset` performs the same reset and keeps answering `204 No Content`, but it is deprecated
and will be removed in a future release: use `POST /_floci/state/reset`.

`POST /_floci/state/nuke`, a former alias of `/_floci/state/reset`, was removed and now answers the JSON `404`
like any unknown `/_floci` path. Use `POST /_floci/state/reset`.

The reset is best effort: a service whose reset fails is logged and skipped, and the others are still
cleared.

Clearing a service's state does not always stop the containers behind it. SQL, PostgreSQL, MySQL,
MariaDB, Event Hubs, Container Instances and Container Apps stop their containers as part of the
reset. Redis, Container Registry, Virtual Machines, AKS, Service Bus and Functions clear their
records only, and containers they started keep running.
