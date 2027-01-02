# Key Vault

Compatible with the `azure-keyvault-secrets` and `azure-keyvault-keys` SDKs (Python, Java, JavaScript, .NET).
Self-signed, imported and merged certificates also support the Key Vault Certificates SDK.

## Features

### Secrets

- **Secrets CRUD**: set, get, delete, list secrets
- **Versioning**: each `set_secret` creates a new immutable version; latest pointer tracks the most recent
- **Soft-delete lifecycle**: delete moves a secret to the deleted namespace; recover or purge it. Writing the name before that, here or through ARM, answers `409 Conflict`
- **Properties update**: update `content_type`, `tags`, `enabled`, `nbf`, `exp` without changing the value
- **Attributes**: `enabled`, `not_before`, `expires_on`; disabled secrets return 403 on get
- **Optional timestamps**: unset `nbf` and `exp` attributes are omitted from responses; supplied values remain numeric Unix timestamps
- **List operations**: list active secrets, deleted secrets, or versions of a specific secret
- **Optional trailing slash**: fixed routes (`/secrets`, `/deletedsecrets`, `/certificates/contacts`) accept a trailing slash, including .NET `AddAzureKeyVault` configuration loading
- **Backup**: backup a secret (base64-encoded blob)
- **32-char hex version IDs**: matches Azure's version ID format

### Keys & Cryptography

- **Keys CRUD**: create/import RSA (`RSA`, `RSA-HSM`), EC (`EC`, `EC-HSM`, P-256/P-384/P-521), and
  oct (`oct`, `oct-HSM`) keys; get/list/list-versions; PATCH attributes
- **Soft-delete lifecycle**: delete → `deletedkeys` namespace → recover or purge
- **Optional timestamps**: unset `nbf` and `exp` attributes are omitted from key responses; supplied values remain numeric Unix timestamps
- **Optional trailing slash**: `/keys` and `/deletedkeys` accept a trailing slash, which the .NET `KeyClient` always sends when listing
- **Backup/restore**: `POST /keys/{name}/backup` and `POST /keys/restore` (see deviations below)
- **Rotation**: `POST /keys/{name}/rotate` and rotation-policy management (`/keys/{name}/rotationpolicy`)
- **Crypto ops**: `encrypt`/`decrypt` (RSA-OAEP, RSA-OAEP-256, RSA1_5; AES-GCM A128/A192/A256),
  `sign`/`verify` (RS256/384/512, PS256/384/512, ES256/384/512), `wrapkey`/`unwrapkey`
- **`/rng`**: random bytes for client-side key material (see deviations)
- **Managed HSM**: the same data plane served under the `/{account}-managedhsm/` suffix

### Certificates

- Self-signed RSA and EC X.509 certificates with configurable subject, validity, key usage, EKUs, DNS, email, URI and IP address SANs,
  and a CA flag (`x509_props.basic_constraints.ca`).
- `POST /certificates/{name}/create` returns a completed issuance operation. The SDK can poll `/pending` and retrieve its target.
- `POST /certificates/{name}/import` stores a PFX (with or without `pwd`) or a PEM with a PKCS#8 key, as text or
  Base64. Set `policy.secret_props.contentType` to `application/x-pem-file` for PEM: without it the value is read as PFX.
  The policy is read from the certificate, and only `exportable`, `contentType`, `issuer` and `lifetime_actions` come
  from the request. Chains are kept, leaf first unless `preserveCertOrder` is `true`.
- Creating with the issuer `Unknown`, or without one, leaves a pending certificate with a `csr`. Sign it with any CA and
  send the result in `x5c` to `POST /certificates/{name}/pending/merge`. Until then a new create or import answers
  `409 Conflict`; `DELETE /certificates/{name}/pending` drops the request.
- Get the current certificate or an immutable version, list certificates and versions, and read the issuance policy.
- Each certificate has matching `kid` and `sid` versions, accessible through the existing Keys and Secrets SDKs.
- Exportable certificates include the private key in a passwordless PKCS12 secret or PEM secret. Non-exportable certificates expose only the public certificate in the secret.
- Delete, recover, and purge preserve the certificate's versions and associated key/secret objects together.

External issuers, cancelling a pending operation with `PATCH`, policy/property updates, scheduled renewal, UPN SANs, and certificate backup/restore are not implemented.
Associated deleted key/secret objects are retained with the deleted certificate, rather than exposed through independent deleted-key/deleted-secret APIs.
Certificate private keys use the configured Key Vault storage backend and are not HSM-protected.
Issuance and deletion reject names containing independently created key/secret versions with `409 Conflict`,
preserving those objects. Rotation policies on certificate-owned keys are retained across renewal and recovery.
Certificate lifecycle changes use atomic storage batches.

For example, with an already configured .NET `CertificateClient` and `SecretClient`:

```csharp
var policy = new CertificatePolicy("Self", "CN=local-signing")
{
    KeyType = CertificateKeyType.Rsa,
    KeySize = 2048,
    Exportable = true,
    ContentType = CertificateContentType.Pkcs12,
    ValidityInMonths = 12
};
var operation = await certificates.StartCreateCertificateAsync("local-signing", policy);
var issued = (await operation.WaitForCompletionAsync()).Value;
var secret = await secrets.GetSecretAsync("local-signing", issued.Properties.Version);
using var signingCertificate = X509CertificateLoader.LoadPkcs12(
    Convert.FromBase64String(secret.Value.Value), "",
    X509KeyStorageFlags.EphemeralKeySet);
```

To import a PFX file with the same client:

```csharp
var options = new ImportCertificateOptions("web", File.ReadAllBytes("web.pfx")) { Password = "secret" };
var imported = (await certificates.ImportCertificateAsync(options)).Value;
```

## Endpoint

```
http://localhost:4577/{accountName}-keyvault
```

Default account: `devstoreaccount1`
Default endpoint: `http://localhost:4577/devstoreaccount1-keyvault`

When TLS is enabled, host-based routing also works: `https://{vault}.vault.azure.net` and
`https://{vault}.managedhsm.azure.net` route to the matching Key Vault / Managed HSM when DNS
resolves those names to floci-az. These portless URLs target port 443, so publish or forward
port 443 as well as 4577 in Docker deployments: the emulator tries to bind 443 by default but
treats a bind failure as non-fatal. Clients that support an explicit endpoint port can instead
use `https://{vault}.vault.azure.net:4577` and `https://{vault}.managedhsm.azure.net:4577`. The
self-signed certificate already carries the `*.vault.azure.net` and `*.managedhsm.azure.net`
SANs, so clients only need to trust the generated CA at
`{persistent-path}/tls/floci-az-selfsigned-ca.crt`.

`https://{vault}.vault.localhost:4577` and `https://{vault}.managedhsm.localhost:4577` work too, without a DNS entry
where the system resolves names under `localhost` to the loopback address. The certificate names both. On such a host
the [challenge](#access-checks) names the host's own parent domain, so the SDK's challenge resource verification can
stay on. The path form above has no vault name in its host, so it still needs that verification turned off. For
`{vault}.vault.{host}` on another host, [bring a certificate](../configuration/endpoints.md#tls-certificate) that
names it.

## Management plane

`Microsoft.KeyVault/vaults` and `Microsoft.KeyVault/managedHSMs` are ARM resources whose `vaultUri` and
`hsmUri` point at this data plane (see [ARM](arm.md)). They persist under the global storage mode, in the
`arm-keyvault` store, so a vault created through ARM survives a restart under `persistent` or `hybrid` as its
secrets and keys do. The data plane does not consult them: it serves any vault name it is addressed by.

A vault PUT stores `sku`, `tags` and the settings `enabledForDeployment`, `enabledForDiskEncryption`,
`enabledForTemplateDeployment`, `enableSoftDelete` (`true` when omitted), `softDeleteRetentionInDays`,
`enableRbacAuthorization`, `enablePurgeProtection`, `networkAcls` and `publicNetworkAccess`, and GET returns them.
`PATCH` merges a partial update over them. They are stored only: nothing enforces them, so `publicNetworkAccess:
Disabled` does not block traffic, and `enablePurgeProtection` can be turned off again.

Deleting a vault with `enableSoftDelete` leaves a deleted vault behind, which `GET
/subscriptions/{sub}/providers/Microsoft.KeyVault/deletedVaults`, `GET
.../locations/{location}/deletedVaults/{name}` and `POST .../locations/{location}/deletedVaults/{name}/purge` serve, so
`terraform destroy` can purge what it deleted. A purge answers `202 Accepted` with `Retry-After: 0` and a `Location`
whose operation has already succeeded: `GET .../locations/{location}/operationResults/{id}` answers `200` with
`status: Succeeded`. A PUT with `createMode: recover` restores it, keeping what the request
does not set. Purging a vault with `enablePurgeProtection` is refused with `409 Conflict`. A deleted vault does not
hold its name and is not purged when `scheduledPurgeDate` passes, and a plain PUT over its name succeeds and discards
it. A vault's secrets, keys and certificates stay for a recover, and are removed when the vault is purged, deleted
with `enableSoftDelete: false`, or discarded. Managed HSMs have no deleted state, so `GET .../deletedManagedHSMs` is always empty.

A vault or managed HSM name is a global DNS name: the first subscription to create it owns it, and another
subscription's create is refused (`409 VaultAlreadyExists` for a vault, `409 Conflict` for a managed HSM) until the
owner deletes it. floci-az serves every vault on `{name}.vault.azure.net` and every HSM on
`{name}.managedhsm.azure.net`, keyed by name, so a name is unique across every configured cloud, not per cloud.
`POST /subscriptions/{sub}/providers/Microsoft.KeyVault/checkNameAvailability` and
`.../checkMhsmNameAvailability` answer from the same ownership. Paths that differ only in case address the same
resource. With `parity-overrides.strict-names` a name outside 3 to 24 letters, digits and hyphens, starting with a
letter, ending with a letter or digit and with no consecutive hyphens is refused with `400 InvalidResourceName` (see
[ARM name syntax](arm.md#name-syntax)).

`PUT .../vaults/{name}/accessPolicies/{add|replace|remove}` (`Vaults_UpdateAccessPolicy`, used by azurerm's
`azurerm_key_vault_access_policy`) updates the vault's `properties.accessPolicies`, which a GET of the vault returns:
`add` merges each entry's permissions into the entry with the same tenant, object and application ID or appends it,
`replace` replaces the permissions of the entry with the same IDs or appends it, leaving the vault's other entries
as they are, and `remove` takes the listed permissions away and drops an entry left with none. The
vault must exist in the request's own subscription and resource group. A vault PUT stores the
`properties.accessPolicies` it carries, and a re-PUT that omits the array keeps the vault's current list. Access policies are recorded, not enforced:
the data plane does not check them.

`PUT .../vaults/{name}/secrets/{secret}`, on its own or in a template or Bicep deployment, writes a new version of the
secret that the data plane serves, and `GET` on it or on `.../secrets` returns its `secretUri`,
`secretUriWithVersion`, `contentType` and `attributes`, never the value. The list pages by `$top` with a `nextLink`.
A body member of the wrong type answers `400` and writes nothing. The vault must exist, or the answer is
`404 ParentResourceNotFound`. `PATCH` is not served, and Azure has no ARM delete for a secret: delete it through the
data plane. Any other path under a vault or managed HSM answers `404`.

## Connection String

The Key Vault SDK enforces HTTPS and uses a challenge-based auth flow. Use the patterns below to connect to the local emulator:

=== "Python"

    ```python
    import re, time
    from azure.core.credentials import AccessToken, TokenCredential
    from azure.core.pipeline.transport import RequestsTransport
    from azure.keyvault.secrets import SecretClient

    class FakeCredential(TokenCredential):
        def get_token(self, *scopes, **kwargs):
            return AccessToken("fake-token", int(time.time()) + 3600)

    class ForceHttpTransport(RequestsTransport):
        def send(self, request, **kwargs):
            request.url = request.url.replace("https://", "http://", 1)
            return super().send(request, **kwargs)

    account   = "devstoreaccount1"
    endpoint  = "http://localhost:4577"
    vault_url = re.sub(r"^http://", "https://", endpoint) + f"/{account}-keyvault"

    client = SecretClient(
        vault_url=vault_url,
        credential=FakeCredential(),
        transport=ForceHttpTransport(),
        verify_challenge_resource=False,
    )
    ```

=== "Java"

    ```java
    import com.azure.core.credential.AccessToken;
    import com.azure.core.credential.TokenCredential;
    import com.azure.core.http.HttpPipelineCallContext;
    import com.azure.core.http.HttpPipelineNextPolicy;
    import com.azure.core.http.HttpResponse;
    import com.azure.core.http.policy.HttpPipelinePolicy;
    import com.azure.security.keyvault.secrets.SecretClient;
    import com.azure.security.keyvault.secrets.SecretClientBuilder;
    import reactor.core.publisher.Mono;
    import java.net.URL;
    import java.time.OffsetDateTime;

    static class FakeCredential implements TokenCredential {
        @Override
        public Mono<AccessToken> getToken(TokenRequestContext req) {
            return Mono.just(new AccessToken("fake-token", OffsetDateTime.now().plusHours(1)));
        }
    }

    static class ForceHttpPolicy implements HttpPipelinePolicy {
        @Override
        public Mono<HttpResponse> process(HttpPipelineCallContext ctx, HttpPipelineNextPolicy next) {
            try {
                URL url = new URL(ctx.getHttpRequest().getUrl().toString());
                ctx.getHttpRequest().setUrl(
                    new URL("http", url.getHost(), url.getPort(), url.getFile()).toString());
            } catch (Exception ignored) {}
            return next.process();
        }
    }

    String account  = "devstoreaccount1";
    String vaultUrl = "https://localhost:4577/" + account + "-keyvault";

    SecretClient client = new SecretClientBuilder()
            .vaultUrl(vaultUrl)
            .credential(new FakeCredential())
            .addPolicy(new ForceHttpPolicy())
            .disableChallengeResourceVerification()
            .buildClient();
    ```

---

## Access checks

By default Key Vault and Managed HSM serve any request that carries a Bearer token, whatever its value: the
`fake-token` credentials above work because nothing reads the token. A request with no `Authorization` header still
gets the `401` challenge, which is how the SDK learns which resource to ask a token for. The challenge names the
vault's own tenant as its authority and, as its `resource`, the audience of the cloud the request addresses
(`https://vault.azure.net`, or `https://vault.azure.cn` under `floci-az.cloud.default: AzureChinaCloud`; the
public cloud's value is unchanged from before). A vault called on an emulator host, `{vault}.vault.{host}`, gets
`https://vault.{host}` with the port of the request, for example `https://vault.localhost:4577`, and a managed HSM on
`{name}.managedhsm.{host}` gets `https://managedhsm.{host}`, because the SDKs refuse a resource that is not a parent
of the host they called.

With `parity-overrides.strict-keyvault-access` (on from `parity: strict`; `entra.validate-tokens` does not turn it
on) every Key Vault and Managed HSM request needs a token the data plane would accept before the operation runs:

| Token | With `parity-overrides.strict-keyvault-access` |
|---|---|
| No `Authorization` header, or one that is not a Bearer token | `401 Unauthorized` with the Bearer challenge |
| Not signed by this emulator's Entra, malformed, or outside its lifetime (with five minutes of clock skew) | `401 Unauthorized` with the Bearer challenge |
| Issued for another audience | `401 Unauthorized`, message `AKV10022: Invalid audience. Expected {resource}, found: {aud}.`, where `{resource}` is the vault resource of the request's cloud (`https://vault.azure.net` in the public cloud) or, on a Managed HSM route, its Managed HSM resource (`https://managedhsm.azure.net` in the public cloud); a sovereign cloud uses its own suffix, and an emulator host the resource its challenge names |
| Issued by a tenant other than the vault's | `401 Unauthorized`, message `AKV10032: Invalid issuer. Expected one of https://sts.windows.net/{tenant}/, found {iss}.` |
| Signed by this Entra, in its lifetime, for the vault's audience and tenant | Served |

Every refusal carries the same `WWW-Authenticate` challenge as the bodiless probe, so an SDK asks its credential for
a token again, retries once, and then surfaces the failure. The error body is Key Vault's:
`{"error":{"code":"Unauthorized","message":"..."}}`.

The accepted audience is `https://vault.azure.net` for a vault and `https://managedhsm.azure.net` for a Managed
HSM in the public cloud, and the Key Vault or Managed HSM suffix of the request's cloud elsewhere (for example
`https://vault.azure.cn` under `AzureChinaCloud`). A vault called on an emulator host accepts the resource its
challenge names as well. Case and one trailing slash are ignored. The vault's
tenant is the `tenantId` of its ARM resource, or the default tenant for a vault that was never created through ARM.

A template deployment's Key Vault parameter reference keeps working: floci-az reads the secret with a vault token of
its own, whatever token the deployment request carried.

Get a token that passes from the emulator's own Entra with a client credentials request, for the vault resource:

```bash
curl -s -X POST http://localhost:4577/00000000-0000-0000-0000-000000000002/oauth2/v2.0/token \
  -d grant_type=client_credentials \
  -d client_id=11111111-1111-1111-1111-111111111111 -d client_secret=floci-az-dev-secret \
  -d scope=https://vault.azure.net/.default
```

The client id and secret above are the development application's; see [Entra ID](entra.md). A real credential class such as
`ClientSecretCredential` or `DefaultAzureCredential` pointed at the emulator's authority gets the same token. A
credential that returns a made-up string, like the samples under [Connection String](#connection-string), is refused
with this override on; give those samples a token from the request above instead.

Only authentication is checked. A valid token still reaches every operation, whatever the vault's access policies or
role assignments say.

---

## Secrets

### Set a secret

=== "Python"

    ```python
    secret = client.set_secret("my-secret", "my-value")
    print(secret.value)           # "my-value"
    print(secret.properties.version)  # 32-char hex version ID
    ```

=== "Java"

    ```java
    KeyVaultSecret secret = client.setSecret("my-secret", "my-value");
    System.out.println(secret.getValue());                   // "my-value"
    System.out.println(secret.getProperties().getVersion()); // 32-char hex
    ```

### Get a secret

=== "Python"

    ```python
    secret = client.get_secret("my-secret")          # latest version
    secret = client.get_secret("my-secret", version) # specific version
    ```

=== "Java"

    ```java
    KeyVaultSecret secret = client.getSecret("my-secret");           // latest
    KeyVaultSecret secret = client.getSecret("my-secret", version);  // specific version
    ```

### Delete a secret (soft-delete)

=== "Python"

    ```python
    poller = client.begin_delete_secret("my-secret")
    deleted = poller.result()
    print(deleted.deleted_date)          # when it was deleted
    print(deleted.scheduled_purge_date)  # after 7 days
    ```

### Recover a deleted secret

=== "Python"

    ```python
    poller = client.begin_recover_deleted_secret("my-secret")
    recovered = poller.result()
    secret = client.get_secret("my-secret")  # back to normal
    ```

### Purge a deleted secret

=== "Python"

    ```python
    client.purge_deleted_secret("my-secret")  # permanently gone
    ```

---

## Versioning

Every `set_secret` call creates a new immutable version. The latest version is always returned by `get_secret(name)`.

=== "Python"

    ```python
    v1 = client.set_secret("db-password", "hunter2")
    v2 = client.set_secret("db-password", "correct-horse-battery-staple")

    # Latest is always v2
    latest = client.get_secret("db-password")
    assert latest.value == "correct-horse-battery-staple"

    # Access v1 by version ID
    old = client.get_secret("db-password", v1.properties.version)
    assert old.value == "hunter2"

    # List all versions
    for props in client.list_properties_of_secret_versions("db-password"):
        print(props.version, props.created_on)
    ```

---

## Properties Update

Update metadata without creating a new version:

=== "Python"

    ```python
    s = client.set_secret("api-key", "abc123", content_type="text/plain")

    client.update_secret_properties(
        "api-key",
        s.properties.version,
        content_type="application/json",
        tags={"env": "prod"},
        enabled=False,
    )
    ```

---

## REST API Reference

All endpoints sit under `/{accountName}-keyvault/` with an `api-version` query parameter.

### Secrets

| Method | Path | Description |
|---|---|---|
| `GET` | `/secrets` | List all secrets (properties only, no values) |
| `GET` | `/secrets/{name}` | Get latest version |
| `PUT` | `/secrets/{name}` | Set a secret (creates new version) |
| `DELETE` | `/secrets/{name}` | Soft-delete a secret |
| `GET` | `/secrets/{name}/{version}` | Get a specific version |
| `PATCH` | `/secrets/{name}/{version}` | Update secret properties |
| `GET` | `/secrets/{name}/versions` | List all versions |
| `POST` | `/secrets/{name}/backup` | Backup a secret |

### Deleted Secrets

| Method | Path | Description |
|---|---|---|
| `GET` | `/deletedsecrets` | List deleted secrets |
| `GET` | `/deletedsecrets/{name}` | Get a deleted secret |
| `DELETE` | `/deletedsecrets/{name}` | Purge (permanently delete) |
| `POST` | `/deletedsecrets/{name}/recover` | Recover a deleted secret |

### Keys

| Method | Path | Description |
|---|---|---|
| `POST` | `/keys/{name}/create` | Create a key (`kty`, `key_size`, `curve`, `key_ops`) |
| `PUT` | `/keys/{name}` | Import a key (`key` JWK) |
| `GET` | `/keys` | List keys |
| `GET` | `/keys/{name}` | Get latest version |
| `GET` | `/keys/{name}/{version}` | Get a specific version |
| `PATCH` | `/keys/{name}/{version}` | Update key attributes (`enabled`, `nbf`, `exp`, `tags`) |
| `DELETE` | `/keys/{name}` | Soft-delete a key |
| `GET` | `/keys/{name}/versions` | List all versions |
| `POST` | `/keys/{name}/backup` | Backup a key |
| `POST` | `/keys/restore` | Restore a key from a backup blob |
| `POST` | `/keys/{name}/rotate` | Rotate (regenerate) a key |
| `GET`/`PUT` | `/keys/{name}/rotationpolicy` | Get/put the key rotation policy |

### Deleted Keys

| Method | Path | Description |
|---|---|---|
| `GET` | `/deletedkeys` | List deleted keys |
| `GET` | `/deletedkeys/{name}` | Get a deleted key |
| `DELETE` | `/deletedkeys/{name}` | Purge (permanently delete) |
| `POST` | `/deletedkeys/{name}/recover` | Recover a deleted key |

### Crypto Operations

| Method | Path | Description |
|---|---|---|
| `POST` | `/keys/{name}[/{version}]/encrypt` | Encrypt (`RSA-OAEP`, `RSA-OAEP-256`, `RSA1_5`, `A128GCM`, `A192GCM`, `A256GCM`) |
| `POST` | `/keys/{name}[/{version}]/decrypt` | Decrypt |
| `POST` | `/keys/{name}[/{version}]/sign` | Sign (`RS256/384/512`, `PS256/384/512`, `ES256/384/512`) |
| `POST` | `/keys/{name}[/{version}]/verify` | Verify a signature |
| `POST` | `/keys/{name}[/{version}]/wrapkey` | Wrap a key (`RSA-OAEP-256` for RSA keys) |
| `POST` | `/keys/{name}[/{version}]/unwrapkey` | Unwrap a key |
| `POST` | `/rng` | Random bytes (`{"count": 1..128}`) |

Operation segments match in any case, as in Azure: the .NET SDK posts `wrapKey` and `unwrapKey`, and
`/keys/{name}/Rotate` or `/deletedkeys/{name}/Recover` route the same as the lowercase forms. Key and
version names keep the case they were sent in.

---

## Intentional deviations

These are deliberate differences from real Azure Key Vault. They are stable, documented behavior, not bugs:

- **Backup blobs are unencrypted plaintext.** Real Azure returns HSM-encrypted opaque blobs that can only be
  restored into the same vault. floci-az emits a readable JSON snapshot (JWK + metadata) so backups are
  portable and inspectable. Do not treat backup blobs as secrets.
- **`/rng` caps at 128 bytes per request.** This matches real Azure (which caps at 128). An earlier draft of the
  plan stated 1024; that was incorrect.
- **Key material is stored in the clear in the storage backend** (memory/persistent), not HSM-encrypted.
- **`key_size` may appear in the returned public JWK** even though it is not part of Azure's `JsonWebKey`
  schema. Azure SDKs tolerate unknown fields; kept for convenience.
- **`nbf`/`exp` must be numeric Unix epoch timestamps.** Whitespace is tolerated and normalized; any other
  form is rejected with `400 BadParameter` at create/import/PATCH/restore time.
- **A token `strict-keyvault-access` refuses for being invalid or expired carries no `AKV` number.** Real Key Vault
  numbers some refusals (`AKV10022` for the audience, `AKV10032` for the issuer, which floci-az reproduces); the
  codes for the others are not verified, so the message is the token validator's own.
- **The Key Vault application id is not accepted as an audience.** Real Azure accepts
  `cfa8b339-82a2-471a-a3c9-0fc0be7a4093` as well as the resource URL; under `strict-keyvault-access` only the
  resource URL of the request's cloud passes.
- **The challenge's login host is `login.microsoftonline.com` in every cloud.** Only its `resource` follows the
  cloud, because the emulator's token endpoints and issuers are still the public cloud's.
- **Access policies and RBAC are not enforced yet.** `strict-keyvault-access` checks who the token says the caller is
  and for what, never what the vault's policies or role assignments allow. This is planned.

---

## Storage Configuration

```yaml
floci-az:
  storage:
    services:
      key-vault:
        # mode: persistent   # override global storage mode
        flush-interval-ms: 5000

  services:
    key-vault:
      enabled: true
```

| Environment Variable | Default | Description |
|---|---|---|
| `FLOCI_AZ_SERVICES_KEY_VAULT_ENABLED` | `true` | Enable/disable the service |
| `FLOCI_AZ_STORAGE_SERVICES_KEY_VAULT_MODE` | _(global)_ | Per-service storage mode |
