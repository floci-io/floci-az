# Azure Database for PostgreSQL (Flexible Server)

Compatible with the `pgjdbc` (JDBC), `psycopg`, `Npgsql`, and any libpq-speaking client.

> **Requires Docker**: each logical flexible server maps to one `postgres` container.
> The data plane (port 5432) goes **directly** to the container; floci-az only handles
> the management plane (ARM REST API). Unlike Azure SQL there is **no EULA**: the
> `postgres` image is PostgreSQL-licensed.

---

## Features

- **Flexible servers**: create, get, list, update (PATCH), delete; one Docker container per logical server. Changing `administratorLoginPassword` through PUT or PATCH runs `ALTER ROLE` in the running container, so the new password works immediately; in mocked mode it is only stored
- **Entra-only servers**: a create with `authConfig.passwordAuth: Disabled` needs no `administratorLogin`, as on
  Azure, and the server reads back its `authConfig` with no `administratorLogin`. The container still needs a
  superuser, so floci-az generates one (`flociadmin` with a random password), which only the `/connect` endpoint
  returns. Entra tokens are not accepted as database passwords. Turning password sign-in on later (azurerm's
  `createMode: Update` PUT, or `az postgres flexible-server update --password-auth Enabled`) needs an
  `administratorLogin` and a password the first time, as on Azure: floci-az creates that login as a superuser role in
  the container, and the server reads it back from then on. A `PATCH` merges `authConfig` field by field
- **Microsoft Entra administrators**: `.../administrators/{objectId}` keeps the principal's name, type and tenant;
  `PUT` answers `202`, `GET` `200`, and `DELETE` `204` whether or not there was one. They are stored, not applied:
  no database role is created for the principal
- **Databases**: create, get, list, delete; created and dropped in the server (see [Databases](#databases))
- **Firewall rules**: full CRUD; metadata-only (no actual IP filtering in dev mode)
- **Configurations**: get, list, put (server parameters stored as metadata)
- **Name availability check**: `POST .../checkNameAvailability`. A server name is a global DNS name: the first
  subscription to create it owns it, and another subscription's or resource group's create is
  `409 ServerNameAlreadyExists` until the owner deletes it. floci-az names each server's container after the server,
  so a name is unique across every configured cloud, not per cloud. Paths that differ only in case address the same
  server. With `parity-overrides.strict-names` a name outside Azure's rule is refused with `400 InvalidResourceName`
  (see [ARM name syntax](arm.md#name-syntax))
- **TLS (opt-in)**: with `FLOCI_AZ_SERVICES_POSTGRES_TLS_ENABLED=true` servers accept `sslmode=require` and
  `verify-full` (see [TLS](#tls))
- **Connection strings**: convenience endpoint returns JDBC, libpq URI, `psql`, and Npgsql strings
- **Mocked mode**: management plane only, no Docker, for fast `plan`/CI

---

## TLS

Azure Database for PostgreSQL Flexible Server **enforces TLS** in the cloud
(`require_secure_transport=ON`, TLS 1.2+). In floci-az TLS is opt-in: by default a server accepts plain
connections only, and the connection strings floci-az returns use **`sslmode=disable`**. Enable TLS with:

```bash
FLOCI_AZ_SERVICES_POSTGRES_TLS_ENABLED=true
```

or `floci-az.services.postgres.tls-enabled: true` in `application.yml`. Then:

- Every server accepts TLS 1.2 and 1.3 on its usual port, so a connection string with `sslmode=require` works
  unchanged, and `/connect` returns strings with `sslmode=require`.
- Plain connections (`sslmode=disable`) still work. floci-az does not enforce `require_secure_transport`, which is
  stored as metadata like every server parameter.
- When floci-az runs in Docker on a user-defined network, the server also answers there to its Azure host name
  (`{name}.postgres.database.azure.com`, or the suffix of the subscription's cloud), and `fullyQualifiedDomainName`
  and `/connect` report that name instead of the container's. With `floci-az.docker.resource-namespace` set, the
  namespace goes after the server name.
- On Docker's default bridge, which resolves no names, they report the container's name, as without TLS. The
  certificate does not carry that name, so `verify-full` needs a user-defined network or
  `FLOCI_AZ_DOCKER_ENDPOINT_MODE=published`.

`sslmode=require` encrypts the connection without checking who the server is, with one exception: `psql` and other
libpq clients [check the certificate chain](https://www.postgresql.org/docs/current/libpq-ssl.html#LIBQ-SSL-CERTIFICATES)
when a root certificate file exists (`~/.postgresql/root.crt`, or the one `sslrootcert` or `PGSSLROOTCERT` names), so
that file has to hold the CA below. The Npgsql string from `/connect` also has `Trust Server Certificate=true`, which
Npgsql 6 and 7 need with `SSL Mode=Require` and later versions ignore.

To check the certificate with `sslmode=verify-full` (`SSL Mode=VerifyFull` in Npgsql), trust the CA that issued it:

- **floci-az TLS on** (`FLOCI_AZ_TLS_ENABLED=true`): the CA that `GET /_floci/tls-cert` serves, as for the HTTPS
  endpoint. The CA covers PostgreSQL names only while this option is on, so turning the option on, or off again,
  replaces the CA at the next start and clients have to trust the new one. Set the option with the environment variable
  in this case: the CA is created before `application.yml` is read. With a CA or a certificate of your own, nothing is
  replaced and servers use it as [Redis caches do](redis.md#tls).

    ```bash
    curl -s http://localhost:4577/_floci/tls-cert -o floci-az-ca.crt
    ```

- **floci-az TLS off** (the default): a CA kept in memory, which changes on every restart. Copy it out of the server's
  container:

    ```bash
    docker cp floci-az-pg-myserver:/tls/ca.crt floci-az-ca.crt
    ```

```bash
psql "host=localhost port=54983 dbname=postgres user=psqladmin sslmode=verify-full sslrootcert=floci-az-ca.crt"
```

The certificate names the server's Azure host name, `localhost`, `127.0.0.1` and `host.docker.internal`.

---

## Databases

Creating a `Microsoft.DBforPostgreSQL/flexibleServers/databases` resource runs `CREATE DATABASE` inside the
server's container, so the database accepts connections as soon as the `PUT` completes, as on Azure. Deleting it
runs `DROP DATABASE ... WITH (FORCE)`, which closes its open connections first. `charset` and `collation` are kept
as sent and read back, while the database itself takes the server's defaults. A server restored from persistent
storage starts a fresh container on its first `/connect` or server `PUT`, and its databases are created again in
it, empty. The default
`postgres` database is always available. With `mocked: true` there is no container, so databases are metadata
only.

---

## Endpoints

### ARM path (used by Azure SDKs / Terraform)

```
/subscriptions/{subscriptionId}/resourceGroups/{resourceGroup}/providers/Microsoft.DBforPostgreSQL/flexibleServers/{serverName}
/subscriptions/{subscriptionId}/resourceGroups/{resourceGroup}/providers/Microsoft.DBforPostgreSQL/flexibleServers/{serverName}/databases/{dbName}
```

### Convenience path (quick testing)

```
/{account}-postgres/flexibleServers/{serverName}
/{account}-postgres/flexibleServers/{serverName}/connect
```

The `/connect` endpoint is a **floci-az addition**: it returns all connection string formats in one call.

---

## Quickstart

### 1: Create a server

```bash
curl -s -X PUT \
  "http://localhost:4577/subscriptions/my-sub/resourceGroups/my-rg/providers/Microsoft.DBforPostgreSQL/flexibleServers/myserver?api-version=2025-08-01" \
  -H "Content-Type: application/json" \
  -d '{
    "location": "eastus",
    "sku": { "name": "Standard_B1ms", "tier": "Burstable" },
    "properties": {
      "administratorLogin": "psqladmin",
      "administratorLoginPassword": "FlociAz_Strong123!",
      "version": "16",
      "storage": { "storageSizeGB": 32 }
    }
  }'
```

> First call starts the container and waits for PostgreSQL to accept connections
> (a few seconds with a cached image, longer on the first pull of `postgres:17-alpine`).

### 2: Get connection strings

```bash
curl -s "http://localhost:4577/devstoreaccount1-postgres/flexibleServers/myserver/connect"
```

Response:

```json
{
  "server": "myserver",
  "host": "localhost",
  "port": 54983,
  "jdbcUrl": "jdbc:postgresql://localhost:54983/postgres?user=psqladmin&password=FlociAz_Strong123!&sslmode=disable",
  "uri": "postgresql://psqladmin:FlociAz_Strong123!@localhost:54983/postgres?sslmode=disable",
  "psql": "psql \"host=localhost port=54983 dbname=postgres user=psqladmin password=FlociAz_Strong123! sslmode=disable\"",
  "dotNet": "Host=localhost;Port=54983;Database=postgres;Username=psqladmin;Password=FlociAz_Strong123!;SSL Mode=Disable;"
}
```

### 3: Connect via psql

```bash
psql "host=localhost port=54983 dbname=postgres user=psqladmin password=FlociAz_Strong123! sslmode=disable"
```

---

## SDK Connection

=== "Java (JDBC)"

    ```java
    String jdbcUrl = "jdbc:postgresql://localhost:54983/postgres"
                   + "?user=psqladmin&password=FlociAz_Strong123!&sslmode=disable";

    try (Connection conn = DriverManager.getConnection(jdbcUrl)) {
        // use conn
    }
    ```

=== "Python (psycopg)"

    ```python
    import psycopg

    conn = psycopg.connect(
        "host=localhost port=54983 dbname=postgres "
        "user=psqladmin password=FlociAz_Strong123! sslmode=disable"
    )
    ```

=== ".NET (Npgsql)"

    ```csharp
    var connStr = "Host=localhost;Port=54983;Database=postgres;"
                + "Username=psqladmin;Password=FlociAz_Strong123!;SSL Mode=Disable;";

    using var conn = new NpgsqlConnection(connStr);
    conn.Open();
    ```

---

## Terraform / OpenTofu

```hcl
resource "azurerm_postgresql_flexible_server" "pg" {
  name                          = "myserver"
  resource_group_name           = azurerm_resource_group.rg.name
  location                      = azurerm_resource_group.rg.location
  version                       = "16"
  administrator_login           = "psqladmin"
  administrator_password        = "FlociAz_Strong123!"
  storage_mb                    = 32768
  sku_name                      = "B_Standard_B1ms"
  public_network_access_enabled = true
}

resource "azurerm_postgresql_flexible_server_database" "db" {
  name      = "appdb"
  server_id = azurerm_postgresql_flexible_server.pg.id
  charset   = "UTF8"
  collation = "en_US.utf8"
}
```

---

## REST API Reference

### Flexible servers

| Method | Path | Description |
|---|---|---|
| `PUT` | `.../flexibleServers/{name}` | Create or update a server |
| `GET` | `.../flexibleServers/{name}` | Get server properties |
| `PATCH` | `.../flexibleServers/{name}` | Update server metadata (no container restart); a new `administratorLoginPassword` is applied to the running server |
| `DELETE` | `.../flexibleServers/{name}` | Delete server and stop its container |
| `GET` | `.../flexibleServers` | List all servers in the resource group |
| `POST` | `.../locations/{loc}/checkNameAvailability` | Check if a server name is available |

### Databases

| Method | Path | Description |
|---|---|---|
| `PUT` | `.../flexibleServers/{name}/databases/{db}` | Create or update a database (metadata) |
| `GET` | `.../flexibleServers/{name}/databases/{db}` | Get database properties |
| `DELETE` | `.../flexibleServers/{name}/databases/{db}` | Delete database (metadata) |
| `GET` | `.../flexibleServers/{name}/databases` | List all databases |

### Firewall rules

| Method | Path | Description |
|---|---|---|
| `PUT` | `.../flexibleServers/{name}/firewallRules/{rule}` | Create or update a firewall rule |
| `GET` | `.../flexibleServers/{name}/firewallRules/{rule}` | Get a firewall rule |
| `DELETE` | `.../flexibleServers/{name}/firewallRules/{rule}` | Delete a firewall rule |
| `GET` | `.../flexibleServers/{name}/firewallRules` | List all firewall rules |

### Microsoft Entra administrators

| Method | Path | Description |
|---|---|---|
| `PUT` | `.../flexibleServers/{name}/administrators/{objectId}` | Create or update an Entra administrator |
| `GET` | `.../flexibleServers/{name}/administrators/{objectId}` | Get an Entra administrator |
| `DELETE` | `.../flexibleServers/{name}/administrators/{objectId}` | Delete an Entra administrator |
| `GET` | `.../flexibleServers/{name}/administrators` | List the Entra administrators |

### Configurations

| Method | Path | Description |
|---|---|---|
| `GET` | `.../flexibleServers/{name}/configurations/{cfg}` | Get a server parameter |
| `PUT` | `.../flexibleServers/{name}/configurations/{cfg}` | Set a server parameter (metadata) |
| `GET` | `.../flexibleServers/{name}/configurations` | List server parameters |

### Convenience (floci-az only)

| Method | Path | Description |
|---|---|---|
| `GET` | `/{account}-postgres/flexibleServers/{name}/connect` | All connection strings for the server |

---

## Configuration

```yaml
floci-az:
  services:
    postgres:
      enabled: true
      mocked: false                 # false (default) = real postgres container. true = management plane only, no Docker
      tls-enabled: false            # true = servers accept TLS next to plain connections
      image: "postgres:17-alpine"
      startup-timeout-seconds: 60
```

In **mocked** mode (`mocked: true`) servers are created in state and report
`state=Ready` / `provisioningState=Succeeded` with no container: useful for management-plane
testing without Docker. The data plane is unavailable (no live endpoint), so the `/connect`
endpoint returns no usable port.

| Environment Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_POSTGRES_ENABLED` | `true` | Enable or disable the PostgreSQL service |
| `FLOCI_AZ_SERVICES_POSTGRES_MOCKED` | `false` | Mocked mode (management plane only, no Docker) |
| `FLOCI_AZ_SERVICES_POSTGRES_TLS_ENABLED` | `false` | Accept TLS connections (see [TLS](#tls)) |
| `FLOCI_AZ_SERVICES_POSTGRES_IMAGE` | `postgres:17-alpine` | Docker image to use for PostgreSQL containers |
| `FLOCI_AZ_SERVICES_POSTGRES_STARTUP_TIMEOUT_SECONDS` | `60` | Seconds to wait for PostgreSQL to become ready |

---

## Docker Compose

```yaml
services:
  floci-az:
    image: floci/floci-az:latest
    ports:
      - "4577:4577"
    volumes:
      - /var/run/docker.sock:/var/run/docker.sock   # required for PostgreSQL containers
```

> **Sidecar ports:** PostgreSQL containers bind a host port directly via the Docker daemon;
> these ports are **not** published on the `floci-az` service. With
> `FLOCI_AZ_SERVICES_POSTGRES_DEFAULT_PORT=0` (the default) the OS assigns one per server.
> Set it to a specific port and the **first** server to start binds exactly that port; any
> further server, or a start when the port is already taken, falls back to an OS-assigned port
> with a warning in the log. Availability is judged when the server starts, so a port that
> something else grabs in the same instant fails the create like any other bind conflict. Read the real port from `properties.localPort` or
> `/connect` rather than assuming. When floci-az itself runs in a container, the fixed port is
> bound on the Docker host, while clients on the shared network still reach the sidecar by
> container name on 5432.

---

## Architecture

```
┌──────────────────────────────────────────────────────────────┐
│  Your App                                                    │
│                                                              │
│  ARM REST calls ──────► floci-az :4577 ──► PostgresHandler   │
│  (create server,                          (state, routing)   │
│   create database,                                           │
│   get conn strings)                                          │
│                                                              │
│  libpq / JDBC ────────────────────────────────────────────►  │
│  (SQL queries, DDL)          PostgreSQL container :54983     │
└──────────────────────────────────────────────────────────────┘
```

The management plane (ARM API) goes through floci-az on port 4577.
The data plane (PostgreSQL wire protocol) connects **directly** to the container on its dynamic port: floci-az is not in the data path.
