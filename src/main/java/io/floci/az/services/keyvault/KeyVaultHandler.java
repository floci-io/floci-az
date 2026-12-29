package io.floci.az.services.keyvault;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.AzureServiceHandler;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.ServiceRoutes;
import io.floci.az.core.StoredObject;
import io.floci.az.core.arm.ArmJson;
import io.floci.core.json.CoreJackson;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.security.SecureRandom;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Collectors;

@ApplicationScoped
public class KeyVaultHandler implements AzureServiceHandler, Resettable {

    private static final Logger LOG = Logger.getLogger(KeyVaultHandler.class);
    private static final ObjectMapper MAPPER = CoreJackson.jsonMapper();
    private static final String RECOVERY_LEVEL = "Purgeable";
    // Soft-delete retention (7 days in seconds)
    private static final long PURGE_RETENTION_SECONDS = 7L * 24 * 3600;

    private final StorageBackend<String, StoredObject> store;
    private final EmulatorConfig config;
    private final KeyVaultKeys keys;
    private final KeyVaultCertificates certificates;
    private final KeyVaultAccessGate accessGate;

    @Inject
    public KeyVaultHandler(StorageFactory factory, EmulatorConfig config, KeyVaultAccessGate accessGate) {
        this.store = factory.create("keyvault");
        this.config = config;
        this.accessGate = accessGate;
        this.keys = new KeyVaultKeys(store);
        this.certificates = new KeyVaultCertificates(store);
    }

    @Override
    public String getServiceType() {
        return "keyvault";
    }

    @Override
    public boolean enabled(String serviceType) {
        return config.services().keyVault().enabled();
    }


    @Override

    public ServiceRoutes routes() {
        return ServiceRoutes.builder()
                .host(".vault.azure.net")
                .host(".managedhsm.azure.net")
                .account("-keyvault", "keyvault")
                .account("-managedhsm", "keyvault")
                .build();

    }

    @Override
    public Response handle(AzureRequest req) {
        // Certificate ownership checks and mutation must exclude independent key/secret writes.
        synchronized (store) {
            return handleStoredRequest(req);
        }
    }

    private Response handleStoredRequest(AzureRequest req) {
        String path = req.resourcePath();
        // Normalize fixed-route comparisons only; preserve the original path for resource parsing.
        String routePath = path.endsWith("/") ? path.substring(0, path.length() - 1) : path;
        String method = req.method().toUpperCase();
        String account = req.accountName();

        LOG.debugf("KeyVault %s /%s", method, path);

        // Managed HSM flavor: strip the port and lowercase (DNS labels are case-insensitive, RFC 4343)
        // so {account}.managedhsm.azure.net:4577 still matches in any casing.
        String host = RequestUrls.resolveAuthority(req);
        String hostWithoutPort = host != null
                ? (host.contains(":") ? host.substring(0, host.indexOf(':')) : host).toLowerCase(Locale.ROOT)
                : null;
        String accountSuffix = req.headers().getHeaderString("x-floci-account-suffix");
        // Two host forms reach this handler: the Azure one, {account}.managedhsm.azure.net, and the
        // emulator's host-service-marker form, {account}.managedhsm.{whatever-resolves-here}. The
        // marker route does not set the account-suffix header, so matching the marker label itself is
        // what makes both forms carry the flavor.
        boolean hsm = (hostWithoutPort != null && hostWithoutPort.contains(".managedhsm."))
                || (hostWithoutPort != null && hostWithoutPort.endsWith(".managedhsm"))
                || "-managedhsm".equals(accountSuffix);

        // The Azure SDK challenge_auth_policy sends a bodiless probe to elicit a challenge, then
        // retries with the real body. Return 401 with a Bearer challenge so the SDK caches it and
        // sends subsequent requests with the Authorization header and their original bodies. The
        // authorization URL names the routed vault's (or managed HSM's) own tenant, the authority
        // the SDK then requests its token from, rather than Azure's pan-tenant "common" alias.
        String auth = req.headers().getHeaderString("Authorization");
        if (auth == null || auth.isEmpty()) {
            return Response.status(401)
                    .header("WWW-Authenticate", accessGate.challenge(req, account, hsm))
                    .build();
        }
        Optional<Response> refusal = accessGate.refusal(req, account, hsm);
        if (refusal.isPresent()) {
            return refusal.get();
        }

        // Root probe — azurerm provider polls this to confirm the vault is reachable.
        if (routePath.isEmpty()) {
            String probeType = hsm ? "Microsoft.KeyVault/managedHSMs" : "Microsoft.KeyVault/vaults";
            String probeId = "https://" + account + (hsm ? ".managedhsm.azure.net/" : ".vault.azure.net/");
            return Response.ok(Map.of("type", probeType, "id", probeId)).build();
        }

        // Managed HSM serves Keys, Administration and SecurityDomain only. Secrets and certificates
        // are vault-only surfaces, and the storage keys behind them carry no flavor, so without this
        // guard {account}-managedhsm/secrets/x and {account}-keyvault/secrets/x are one object.
        if (hsm && isVaultOnlySurface(routePath, path)) {
            return kvError(404, "NotFound",
                    "Managed HSM does not support this resource type: " + routePath.split("/")[0]);
        }

        if ("secrets".equals(routePath)) {
            return "GET".equals(method) ? listSecrets(account) : methodNotAllowed();
        }
        if (path.startsWith("secrets/")) {
            return handleSecrets(req, method, account, path.substring("secrets/".length()));
        }
        if ("deletedsecrets".equals(routePath)) {
            return "GET".equals(method) ? listDeletedSecrets(account) : methodNotAllowed();
        }
        if (path.startsWith("deletedsecrets/")) {
            return handleDeletedSecrets(req, method, account, path.substring("deletedsecrets/".length()));
        }

        // Keys data plane
        if ("keys".equals(routePath)) {
            return "GET".equals(method) ? keys.listKeys(account, hsm) : methodNotAllowed();
        }
        if (path.startsWith("keys/")) {
            return handleKeys(req, method, account, path.substring("keys/".length()), hsm);
        }
        if ("deletedkeys".equals(routePath)) {
            return "GET".equals(method) ? keys.listDeletedKeys(account, hsm) : methodNotAllowed();
        }
        if (path.startsWith("deletedkeys/")) {
            return handleDeletedKeys(req, method, account, path.substring("deletedkeys/".length()), hsm);
        }
        if ("rng".equals(path)) {
            return "POST".equals(method) ? handleRng(req) : methodNotAllowed();
        }

        // Certificate contacts — azurerm provider reads this after key vault creation.
        // Return an empty contacts list so the provider sees no contacts configured.
        if ("certificates/contacts".equals(routePath)) {
            if ("GET".equals(method)) {
                return Response.ok(Map.of(
                    "id", "https://" + account + ".vault.azure.net/certificates/contacts",
                    "contacts", List.of()
                )).build();
            }
            return methodNotAllowed();
        }

        if (routePath.equals("certificates") || path.startsWith("certificates/")
                || routePath.equals("deletedcertificates") || path.startsWith("deletedcertificates/")) {
            return certificates.handle(req);
        }

        return kvError(404, "KeyNotFound", "Resource not found: " + path);
    }

    /**
     * Secrets and certificates are served by a key vault, never by a Managed HSM, whose data plane is
     * Keys, Administration and SecurityDomain. The two flavors share one account name and one set of
     * unflavored secret storage keys, so the HSM route has to be refused rather than namespaced.
     */
    private static boolean isVaultOnlySurface(String routePath, String path) {
        return routePath.equals("secrets") || path.startsWith("secrets/")
                || routePath.equals("deletedsecrets") || path.startsWith("deletedsecrets/")
                || routePath.equals("certificates") || path.startsWith("certificates/")
                || routePath.equals("deletedcertificates") || path.startsWith("deletedcertificates/");
    }

    // -------------------------------------------------------------------------
    // Sub-routers
    // -------------------------------------------------------------------------

    private Response handleSecrets(AzureRequest req, String method, String account, String rest) {
        // /secrets/{name}/backup
        int backupIdx = indexOfIgnoreCase(rest, "/backup");
        if (backupIdx != -1) {
            String name = rest.substring(0, backupIdx);
            return "POST".equals(method) ? backupSecret(account, name) : methodNotAllowed();
        }

        // /secrets/{name}/versions[/{version}]
        int versionsIdx = indexOfIgnoreCase(rest, "/versions");
        if (versionsIdx != -1) {
            String name = rest.substring(0, versionsIdx);
            String afterVersions = rest.substring(versionsIdx + "/versions".length());
            if (afterVersions.isEmpty() || "/".equals(afterVersions)) {
                return "GET".equals(method) ? listSecretVersions(account, name) : methodNotAllowed();
            }
            // /secrets/{name}/versions/{version} — same as /secrets/{name}/{version}
            String version = afterVersions.startsWith("/") ? afterVersions.substring(1) : afterVersions;
            return switch (method) {
                case "GET"   -> getSecretVersion(account, name, version);
                case "PATCH" -> updateSecretProperties(req, account, name, version);
                default      -> methodNotAllowed();
            };
        }

        // /secrets/{name}/{version} or /secrets/{name}/ (trailing slash → treat as latest)
        int slash = rest.indexOf('/');
        if (slash != -1) {
            String name    = rest.substring(0, slash);
            String version = rest.substring(slash + 1);
            if (version.isEmpty()) {
                return switch (method) {
                    case "GET"    -> getSecret(account, name);
                    case "PUT"    -> setSecret(req, account, name);
                    case "DELETE" -> deleteSecret(account, name);
                    // update_secret_properties / az keyvault secret set-attributes without a
                    // version PATCH the latest version with an empty version segment.
                    case "PATCH"  -> updateSecretPropertiesLatest(req, account, name);
                    default       -> methodNotAllowed();
                };
            }
            return switch (method) {
                case "GET"   -> getSecretVersion(account, name, version);
                case "PATCH" -> updateSecretProperties(req, account, name, version);
                default      -> methodNotAllowed();
            };
        }

        // /secrets/{name} (latest)
        return switch (method) {
            case "GET"    -> getSecret(account, rest);
            case "PUT"    -> setSecret(req, account, rest);
            case "DELETE" -> deleteSecret(account, rest);
            case "PATCH"  -> updateSecretPropertiesLatest(req, account, rest);
            default       -> methodNotAllowed();
        };
    }

    private Response handleDeletedSecrets(AzureRequest req, String method, String account, String rest) {
        int recoverIdx = indexOfIgnoreCase(rest, "/recover");
        if (recoverIdx != -1) {
            String name = rest.substring(0, recoverIdx);
            return "POST".equals(method) ? recoverDeletedSecret(account, name) : methodNotAllowed();
        }
        return switch (method) {
            case "GET"    -> getDeletedSecret(account, rest);
            case "DELETE" -> purgeDeletedSecret(account, rest);
            default       -> methodNotAllowed();
        };
    }

    // -------------------------------------------------------------------------
    // Keys sub-routers
    // -------------------------------------------------------------------------

    private Response handleKeys(AzureRequest req, String method, String account, String rest, boolean hsm) {
        // /keys/{name}/backup
        int backupIdx = indexOfIgnoreCase(rest, "/backup");
        if (backupIdx != -1) {
            String name = rest.substring(0, backupIdx);
            return "POST".equals(method) ? keys.backupKey(account, name, hsm) : methodNotAllowed();
        }

        // /keys/restore — POST restores; any other verb treats "restore" as a key name.
        if ("restore".equalsIgnoreCase(rest) && "POST".equals(method)) {
            return keys.restoreKey(req, account, hsm);
        }

        // /keys/{name}/create (POST; a PUT /keys/{name} is an import)
        int createIdx = indexOfIgnoreCase(rest, "/create");
        if (createIdx != -1) {
            String name = rest.substring(0, createIdx);
            return "POST".equals(method) ? keys.createKey(req, account, name, hsm) : methodNotAllowed();
        }

        // /keys/{name}/versions[/{version}]
        int versionsIdx = indexOfIgnoreCase(rest, "/versions");
        if (versionsIdx != -1) {
            String name = rest.substring(0, versionsIdx);
            String afterVersions = rest.substring(versionsIdx + "/versions".length());
            if (afterVersions.isEmpty() || "/".equals(afterVersions)) {
                return "GET".equals(method) ? keys.listKeyVersions(account, name, hsm) : methodNotAllowed();
            }
            String version = afterVersions.startsWith("/") ? afterVersions.substring(1) : afterVersions;
            return switch (method) {
                case "GET"   -> keys.getKeyVersion(account, name, version, hsm);
                case "PATCH" -> keys.updateKeyProperties(req, account, name, version, hsm);
                default      -> methodNotAllowed();
            };
        }

        // /keys/{name}/rotationpolicy
        int rotationIdx = indexOfIgnoreCase(rest, "/rotationpolicy");
        if (rotationIdx != -1) {
            String name = rest.substring(0, rotationIdx);
            return switch (method) {
                case "GET" -> keys.getRotationPolicy(account, name, hsm);
                case "PUT" -> keys.putRotationPolicy(req, account, name, hsm);
                default    -> methodNotAllowed();
            };
        }

        // /keys/{name}/rotate
        int rotateIdx = indexOfIgnoreCase(rest, "/rotate");
        if (rotateIdx != -1) {
            String name = rest.substring(0, rotateIdx);
            return "POST".equals(method) ? keys.rotateKey(account, name, hsm) : methodNotAllowed();
        }

        // /keys/{name}/{version}[/{op}] or /keys/{name}/{op} (empty/omitted version)
        int slash = rest.indexOf('/');
        if (slash != -1) {
            String name = rest.substring(0, slash);
            String remainder = rest.substring(slash + 1);
            int slash2 = remainder.indexOf('/');
            if (slash2 != -1) {
                String version = remainder.substring(0, slash2);
                // Azure matches operation names in any case: the .NET SDK sends wrapKey/unwrapKey,
                // the REST spec spells them wrapkey/unwrapkey. Only the operation segment is folded.
                String op = remainder.substring(slash2 + 1).toLowerCase(Locale.ROOT);
                if (isCryptoOp(op)) {
                    return "POST".equals(method) ? keys.cryptoOp(req, account, name, version, op, hsm)
                            : methodNotAllowed();
                }
                return kvError(404, "KeyNotFound", "Resource not found: " + pathLabel(name, remainder));
            }
            String versionlessOp = remainder.toLowerCase(Locale.ROOT);
            if (isCryptoOp(versionlessOp)) {
                return "POST".equals(method) ? keys.cryptoOp(req, account, name, "", versionlessOp, hsm)
                        : methodNotAllowed();
            }
            if (remainder.isEmpty()) {
                return switch (method) {
                    case "GET"    -> keys.getKey(account, name, hsm);
                    case "PUT"    -> keys.importKey(req, account, name, hsm);
                    case "DELETE" -> keys.deleteKey(account, name, hsm);
                    // az keyvault key set-attributes PATCHes the latest version with an empty
                    // version segment (/keys/{name}/).
                    case "PATCH"  -> keys.updateKeyPropertiesLatest(req, account, name, hsm);
                    default       -> methodNotAllowed();
                };
            }
            String version = remainder;
            return switch (method) {
                case "GET"   -> keys.getKeyVersion(account, name, version, hsm);
                case "PATCH" -> keys.updateKeyProperties(req, account, name, version, hsm);
                default      -> methodNotAllowed();
            };
        }

        // /keys/{name} (latest)
        return switch (method) {
            case "GET"    -> keys.getKey(account, rest, hsm);
            case "PUT"    -> keys.importKey(req, account, rest, hsm);
            case "DELETE" -> keys.deleteKey(account, rest, hsm);
            case "PATCH"  -> keys.updateKeyPropertiesLatest(req, account, rest, hsm);
            default       -> methodNotAllowed();
        };
    }

    private Response handleDeletedKeys(AzureRequest req, String method, String account, String rest, boolean hsm) {
        int recoverIdx = indexOfIgnoreCase(rest, "/recover");
        if (recoverIdx != -1) {
            String name = rest.substring(0, recoverIdx);
            return "POST".equals(method) ? keys.recoverDeletedKey(account, name, hsm) : methodNotAllowed();
        }
        return switch (method) {
            case "GET"    -> keys.getDeletedKey(account, rest, hsm);
            case "DELETE" -> keys.purgeDeletedKey(account, rest, hsm);
            default       -> methodNotAllowed();
        };
    }

    private Response handleRng(AzureRequest req) {
        Map<String, Object> body = parseBody(req);
        int count = 32;
        if (body.get("count") instanceof Number n) {
            count = n.intValue();
        }
        if (count < 1 || count > 128) {
            return kvError(400, "BadParameter", "The count parameter must be between 1 and 128.");
        }
        byte[] bytes = new byte[count];
        new SecureRandom().nextBytes(bytes);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("value", Base64.getUrlEncoder().withoutPadding().encodeToString(bytes));
        return Response.ok(toJson(response), "application/json").build();
    }

    private static boolean isCryptoOp(String op) {
        return op.equals("encrypt") || op.equals("decrypt") || op.equals("wrapkey")
                || op.equals("unwrapkey") || op.equals("sign") || op.equals("verify");
    }

    /**
     * {@code s.indexOf(needle)} ignoring case, for the fixed operation segments ({@code /backup},
     * {@code /versions}, ...), which Azure matches in any case. Searching {@code s} itself rather than a
     * lowercased copy keeps the returned index valid for slicing the original path.
     */
    private static int indexOfIgnoreCase(String s, String needle) {
        int last = s.length() - needle.length();
        for (int i = 0; i <= last; i++) {
            if (s.regionMatches(true, i, needle, 0, needle.length())) {
                return i;
            }
        }
        return -1;
    }

    private static String pathLabel(String name, String remainder) {
        return "keys/" + name + "/" + remainder;
    }

    // -------------------------------------------------------------------------
    // Secret CRUD
    // -------------------------------------------------------------------------

    /** A secret just written: its data-plane bundle, and whether the vault had no such secret before. */
    record SecretWrite(Map<String, Object> bundle, boolean created) {
    }

    private Response setSecret(AzureRequest req, String account, String name) {
        return storeSecret(account, name, parseBody(req))
                .map(write -> Response.ok(toJson(write.bundle()), "application/json").build())
                .orElseGet(() -> kvError(409, "Conflict", deletedNameMessage(name)));
    }

    /**
     * Writes a new version of a secret from a {@code SecretSetParameters} body, for this data plane and for ARM. Empty,
     * and nothing written, while a deleted secret holds the name.
     */
    Optional<SecretWrite> storeSecret(String account, String name, Map<String, Object> body) {
        synchronized (store) {
            return store.get(deletedSecretKey(account, name)).isPresent()
                    ? Optional.empty() : Optional.of(writeSecretVersion(account, name, body));
        }
    }

    static String deletedNameMessage(String name) {
        return "A secret with (name/id) " + name + " was recently deleted and must be recovered or purged first.";
    }

    private SecretWrite writeSecretVersion(String account, String name, Map<String, Object> body) {
        String value = (String) body.getOrDefault("value", "");
        String contentType = (String) body.getOrDefault("contentType", "");
        @SuppressWarnings("unchecked")
        Map<String, String> tags = body.containsKey("tags")
                ? (Map<String, String>) body.get("tags")
                : new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, Object> attrs = body.containsKey("attributes")
                ? (Map<String, Object>) body.get("attributes")
                : new LinkedHashMap<>();

        Object enabledValue = attrs.get("enabled");
        boolean enabled = enabledValue == null || Boolean.parseBoolean(String.valueOf(enabledValue));
        Long nbf = toEpochSeconds(attrs.get("nbf"));
        Long exp = toEpochSeconds(attrs.get("exp"));

        long now = Instant.now().getEpochSecond();
        // Preserve original created time if updating an existing secret
        Optional<StoredObject> previous = store.get(secretLatestKey(account, name));
        long created = previous
                .map(o -> parseLong(o.metadata().get("created"), now))
                .orElse(now);

        String versionId = newVersionId();
        StoredObject versionObj = buildSecretObject(secretVersionKey(account, name, versionId),
                value, contentType, tags, enabled, nbf, exp, created, now, versionId);
        store.put(versionObj.key(), versionObj);

        // Update the latest pointer
        Map<String, String> latestMeta = new HashMap<>(versionObj.metadata());
        latestMeta.put("latestVersion", versionId);
        String latestKey = secretLatestKey(account, name);
        store.put(latestKey, new StoredObject(latestKey, versionObj.data(), latestMeta,
                versionObj.lastModified(), versionObj.etag()));

        return new SecretWrite(secretBundle(account, name, versionId, versionObj), previous.isEmpty());
    }

    /** The bundle of a secret's current version, disabled or not, or empty when the vault has no such secret. */
    Optional<Map<String, Object>> currentSecret(String account, String name) {
        synchronized (store) {
            return store.get(secretLatestKey(account, name))
                    .map(latest -> secretBundle(account, name, latest.metadata()
                            .getOrDefault("latestVersion", latest.metadata().get("version")), latest));
        }
    }

    /** The names of a vault's secrets, without the deleted ones. */
    List<String> secretNames(String account) {
        String prefix = account + "/secrets/";
        synchronized (store) {
            return store.scan(k -> k.startsWith(prefix)).stream()
                    .map(latest -> latest.key().substring(prefix.length()))
                    .filter(name -> !name.contains("/"))
                    .sorted()
                    .toList();
        }
    }

    /**
     * The value of a secret another service references by its vault URL (a Container App secret's
     * {@code keyVaultUrl}), or empty when the secret, or that version, does not exist, is deleted or is disabled.
     * Read under the store lock, as a request is.
     *
     * @param version the secret's version, or null for the current one
     */
    public Optional<String> secretValue(String vault, String name, String version) {
        synchronized (store) {
            // A deleted secret keeps its version entries until purged, but none of them resolves.
            if (store.get(secretLatestKey(vault, name)).isEmpty()) {
                return Optional.empty();
            }
            Optional<StoredObject> stored = store.get(version == null
                    ? secretLatestKey(vault, name) : secretVersionKey(vault, name, version));
            if (stored.isEmpty() || "false".equals(stored.get().metadata().get("enabled"))) {
                return Optional.empty();
            }
            Object value = parseStoredData(stored.get()).get("value");
            return value == null ? Optional.empty() : Optional.of(String.valueOf(value));
        }
    }

    private Response getSecret(String account, String name) {
        Optional<StoredObject> opt = store.get(secretLatestKey(account, name));
        if (opt.isEmpty()) return secretNotFound(name);

        StoredObject obj = opt.get();
        if (!"true".equals(obj.metadata().get("enabled"))) {
            return kvError(403, "Forbidden", "The secret " + name + " is disabled.");
        }
        String versionId = obj.metadata().getOrDefault("latestVersion", obj.metadata().get("version"));
        return Response.ok(toJson(secretBundle(account, name, versionId, obj)), "application/json").build();
    }

    private Response getSecretVersion(String account, String name, String version) {
        Optional<StoredObject> opt = store.get(secretVersionKey(account, name, version));
        if (opt.isEmpty()) return secretNotFound(name + "/" + version);
        return Response.ok(toJson(secretBundle(account, name, version, opt.get())), "application/json").build();
    }

    private Response deleteSecret(String account, String name) {
        String latestKey = secretLatestKey(account, name);
        Optional<StoredObject> opt = store.get(latestKey);
        if (opt.isEmpty()) return secretNotFound(name);

        StoredObject obj = opt.get();
        long now  = Instant.now().getEpochSecond();
        long purge = now + PURGE_RETENTION_SECONDS;

        // Move to deleted namespace
        Map<String, String> deletedMeta = new HashMap<>(obj.metadata());
        deletedMeta.put("deletedDate", String.valueOf(now));
        deletedMeta.put("scheduledPurgeDate", String.valueOf(purge));
        String deletedKey = deletedSecretKey(account, name);
        store.put(deletedKey, new StoredObject(deletedKey, obj.data(), deletedMeta,
                obj.lastModified(), obj.etag()));

        store.delete(latestKey);

        String versionId = obj.metadata().getOrDefault("latestVersion", obj.metadata().get("version"));
        return Response.ok(toJson(deletedSecretBundle(account, name, versionId,
                store.get(deletedKey).get(), now, purge)), "application/json").build();
    }

    private Response updateSecretPropertiesLatest(AzureRequest req, String account, String name) {
        Optional<StoredObject> opt = store.get(secretLatestKey(account, name));
        if (opt.isEmpty()) return secretNotFound(name);
        String version = opt.get().metadata().getOrDefault("latestVersion", opt.get().metadata().get("version"));
        return updateSecretProperties(req, account, name, version);
    }

    private Response updateSecretProperties(AzureRequest req, String account, String name, String version) {
        String versionKey = secretVersionKey(account, name, version);
        Optional<StoredObject> opt = store.get(versionKey);
        if (opt.isEmpty()) return secretNotFound(name + "/" + version);

        StoredObject existing = opt.get();
        Map<String, Object> body = parseBody(req);
        @SuppressWarnings("unchecked")
        Map<String, Object> attrs = body.containsKey("attributes")
                ? (Map<String, Object>) body.get("attributes")
                : new LinkedHashMap<>();

        Map<String, Object> data = parseStoredData(existing);
        if (body.containsKey("contentType")) data.put("contentType", body.get("contentType"));
        if (body.containsKey("tags"))        data.put("tags", body.get("tags"));

        Map<String, String> meta = new HashMap<>(existing.metadata());
        if (attrs.containsKey("enabled")) meta.put("enabled", String.valueOf(attrs.get("enabled")));
        if (attrs.containsKey("nbf"))     meta.put("nbf", String.valueOf(toEpochSeconds(attrs.get("nbf"))));
        if (attrs.containsKey("exp"))     meta.put("exp", String.valueOf(toEpochSeconds(attrs.get("exp"))));
        long now = Instant.now().getEpochSecond();
        meta.put("updated", String.valueOf(now));

        Instant updatedAt = Instant.now();
        String newEtag = newVersionId().substring(0, 16);
        StoredObject updated = new StoredObject(versionKey, toBytes(data), meta, updatedAt, newEtag);
        store.put(versionKey, updated);

        // Sync to latest pointer if this is still the current version
        String latestKey = secretLatestKey(account, name);
        store.get(latestKey).ifPresent(latest -> {
            if (version.equals(latest.metadata().get("latestVersion"))) {
                Map<String, String> latestMeta = new HashMap<>(meta);
                latestMeta.put("latestVersion", version);
                store.put(latestKey, new StoredObject(latestKey, updated.data(), latestMeta, updatedAt, newEtag));
            }
        });

        return Response.ok(toJson(secretBundle(account, name, version, updated)), "application/json").build();
    }

    // -------------------------------------------------------------------------
    // List operations
    // -------------------------------------------------------------------------

    private Response listSecrets(String account) {
        String prefix = account + "/secrets/";
        List<Map<String, Object>> items = store.scan(k -> k.startsWith(prefix))
                .stream()
                // Only top-level keys — the latest pointers (no slash after prefix)
                .filter(obj -> !obj.key().substring(prefix.length()).contains("/"))
                .map(obj -> {
                    String name = obj.key().substring(prefix.length());
                    return secretItem(account, name, obj, false);
                })
                .collect(Collectors.toCollection(ArrayList::new));

        return jsonList(items);
    }

    private Response listSecretVersions(String account, String name) {
        String prefix = account + "/secrets/" + name + "/versions/";
        List<Map<String, Object>> items = store.scan(k -> k.startsWith(prefix))
                .stream()
                .map(obj -> {
                    String version = obj.key().substring(prefix.length());
                    return secretItem(account, name + "/" + version, obj, true);
                })
                .collect(Collectors.toCollection(ArrayList::new));

        return jsonList(items);
    }

    // -------------------------------------------------------------------------
    // Deleted secret operations
    // -------------------------------------------------------------------------

    private Response getDeletedSecret(String account, String name) {
        Optional<StoredObject> opt = store.get(deletedSecretKey(account, name));
        if (opt.isEmpty()) return deletedSecretNotFound(name);

        StoredObject obj = opt.get();
        String versionId = obj.metadata().getOrDefault("latestVersion", obj.metadata().get("version"));
        long deletedDate = parseLong(obj.metadata().get("deletedDate"), 0L);
        long purgeDate   = parseLong(obj.metadata().get("scheduledPurgeDate"), 0L);
        return Response.ok(toJson(deletedSecretBundle(account, name, versionId, obj, deletedDate, purgeDate)),
                "application/json").build();
    }

    private Response listDeletedSecrets(String account) {
        String prefix = account + "/deletedsecrets/";
        List<Map<String, Object>> items = store.scan(k -> k.startsWith(prefix))
                .stream()
                .map(obj -> {
                    String name      = obj.key().substring(prefix.length());
                    String versionId = obj.metadata().getOrDefault("latestVersion", obj.metadata().get("version"));
                    long deleted     = parseLong(obj.metadata().get("deletedDate"), 0L);
                    long purge       = parseLong(obj.metadata().get("scheduledPurgeDate"), 0L);
                    return deletedSecretItem(account, name, versionId, obj, deleted, purge);
                })
                .collect(Collectors.toCollection(ArrayList::new));

        return jsonList(items);
    }

    private Response recoverDeletedSecret(String account, String name) {
        String deletedKey = deletedSecretKey(account, name);
        Optional<StoredObject> opt = store.get(deletedKey);
        if (opt.isEmpty()) return deletedSecretNotFound(name);

        StoredObject obj = opt.get();

        // Restore latest pointer (strip deleted-specific metadata)
        Map<String, String> restoredMeta = new HashMap<>(obj.metadata());
        restoredMeta.remove("deletedDate");
        restoredMeta.remove("scheduledPurgeDate");

        String latestKey = secretLatestKey(account, name);
        store.put(latestKey, new StoredObject(latestKey, obj.data(), restoredMeta,
                obj.lastModified(), obj.etag()));

        // Restore version if it was purged
        String versionId = restoredMeta.getOrDefault("latestVersion", restoredMeta.get("version"));
        String versionKey = secretVersionKey(account, name, versionId);
        if (store.get(versionKey).isEmpty()) {
            Map<String, String> versionMeta = new HashMap<>(restoredMeta);
            versionMeta.remove("latestVersion");
            store.put(versionKey, new StoredObject(versionKey, obj.data(), versionMeta,
                    obj.lastModified(), obj.etag()));
        }

        store.delete(deletedKey);

        return Response.ok(toJson(secretBundle(account, name, versionId,
                store.get(latestKey).get())), "application/json").build();
    }

    private Response purgeDeletedSecret(String account, String name) {
        String deletedKey = deletedSecretKey(account, name);
        if (store.get(deletedKey).isEmpty()) return deletedSecretNotFound(name);

        store.delete(deletedKey);
        // Purge all versions too
        String versionPrefix = account + "/secrets/" + name + "/versions/";
        store.scan(k -> k.startsWith(versionPrefix)).forEach(obj -> store.delete(obj.key()));

        return Response.noContent().build();
    }

    // -------------------------------------------------------------------------
    // Backup (stub — no restore in v1)
    // -------------------------------------------------------------------------

    private Response backupSecret(String account, String name) {
        Optional<StoredObject> opt = store.get(secretLatestKey(account, name));
        if (opt.isEmpty()) return secretNotFound(name);

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("value", Base64.getUrlEncoder().withoutPadding()
                .encodeToString(opt.get().data()));
        return Response.ok(toJson(response), "application/json").build();
    }

    // -------------------------------------------------------------------------
    // Response builders
    // -------------------------------------------------------------------------

    private Map<String, Object> secretBundle(String account, String name, String version, StoredObject obj) {
        Map<String, Object> data = parseStoredData(obj);
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("value", data.get("value"));
        bundle.put("id", secretVersionId(account, name, version));
        bundle.put("attributes", buildAttributes(obj.metadata()));
        bundle.put("contentType", data.getOrDefault("contentType", ""));
        bundle.put("tags", data.getOrDefault("tags", new LinkedHashMap<>()));
        return bundle;
    }

    private Map<String, Object> deletedSecretBundle(String account, String name, String version,
            StoredObject obj, long deletedDate, long purgeDate) {
        Map<String, Object> bundle = secretBundle(account, name, version, obj);
        bundle.put("recoveryId", recoveryId(account, name));
        bundle.put("deletedDate", deletedDate);
        bundle.put("scheduledPurgeDate", purgeDate);
        return bundle;
    }

    /** Secret list item — no value field. */
    private Map<String, Object> secretItem(String account, String idPath, StoredObject obj, boolean includeVersion) {
        Map<String, Object> data = parseStoredData(obj);
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", includeVersion ? secretVersionIdFromPath(account, idPath) : secretBaseId(account, idPath));
        item.put("attributes", buildAttributes(obj.metadata()));
        item.put("contentType", data.getOrDefault("contentType", ""));
        item.put("tags", data.getOrDefault("tags", new LinkedHashMap<>()));
        return item;
    }

    private Map<String, Object> deletedSecretItem(String account, String name, String version,
            StoredObject obj, long deletedDate, long purgeDate) {
        Map<String, Object> item = secretItem(account, name, obj, false);
        item.put("recoveryId", recoveryId(account, name));
        item.put("deletedDate", deletedDate);
        item.put("scheduledPurgeDate", purgeDate);
        return item;
    }

    private Map<String, Object> buildAttributes(Map<String, String> meta) {
        Map<String, Object> attrs = new LinkedHashMap<>();
        attrs.put("enabled", Boolean.parseBoolean(meta.getOrDefault("enabled", "true")));
        String nbf = meta.get("nbf");
        if (nbf != null && !nbf.isEmpty() && !"null".equals(nbf)) {
            attrs.put("nbf", parseLong(nbf, 0L));
        }
        String exp = meta.get("exp");
        if (exp != null && !exp.isEmpty() && !"null".equals(exp)) {
            attrs.put("exp", parseLong(exp, 0L));
        }
        attrs.put("created", parseLong(meta.get("created"), 0L));
        attrs.put("updated", parseLong(meta.get("updated"), 0L));
        attrs.put("recoveryLevel", RECOVERY_LEVEL);
        attrs.put("recoverableDays", 7);
        return attrs;
    }

    private Response jsonList(List<Map<String, Object>> items) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("value", items);
        result.put("nextLink", null);
        return Response.ok(toJson(result), "application/json").build();
    }

    // -------------------------------------------------------------------------
    // Storage helpers
    // -------------------------------------------------------------------------

    private StoredObject buildSecretObject(String key, String value, String contentType,
            Map<String, String> tags, boolean enabled, Long nbf, Long exp,
            long created, long updated, String versionId) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("value", value);
        data.put("contentType", contentType != null ? contentType : "");
        data.put("tags", tags);

        Map<String, String> meta = new HashMap<>();
        meta.put("version", versionId);
        meta.put("enabled", String.valueOf(enabled));
        meta.put("nbf", nbf != null ? String.valueOf(nbf) : "");
        meta.put("exp", exp != null ? String.valueOf(exp) : "");
        meta.put("created", String.valueOf(created));
        meta.put("updated", String.valueOf(updated));

        return new StoredObject(key, toBytes(data), meta, Instant.now(),
                newVersionId().substring(0, 16));
    }

    private String secretLatestKey(String account, String name) {
        return account + "/secrets/" + name;
    }

    private String secretVersionKey(String account, String name, String version) {
        return account + "/secrets/" + name + "/versions/" + version;
    }

    private String deletedSecretKey(String account, String name) {
        return account + "/deletedsecrets/" + name;
    }

    // -------------------------------------------------------------------------
    // URL builders
    //
    // The Key Vault SDK's parse_key_vault_id() requires the path to have
    // exactly 2–3 segments ("secrets/{name}" or "secrets/{name}/{version}").
    // Our path-based routing embeds the account in the URL path which would
    // add an extra segment.  We therefore encode the vault identity in the
    // hostname ("https://{account}-keyvault/…") so the path stays at 3
    // segments and the SDK's URL parser succeeds.
    // -------------------------------------------------------------------------

    private String vaultHost(String account) {
        return "https://" + account + ".vault.azure.net";
    }

    private String secretVersionId(String account, String name, String version) {
        return vaultHost(account) + "/secrets/" + name + "/" + version;
    }

    private String secretVersionIdFromPath(String account, String path) {
        return vaultHost(account) + "/secrets/" + path;
    }

    private String secretBaseId(String account, String name) {
        return vaultHost(account) + "/secrets/" + name;
    }

    private String recoveryId(String account, String name) {
        return vaultHost(account) + "/deletedsecrets/" + name;
    }

    // -------------------------------------------------------------------------
    // Error responses
    // -------------------------------------------------------------------------

    private Response secretNotFound(String name) {
        return kvError(404, "SecretNotFound",
                "A secret with (name/id) " + name + " was not found in this key vault. "
                + "If you recently deleted this secret, it may still be recoverable. "
                + "For more information, see https://docs.microsoft.com/en-us/rest/api/keyvault/getsecret.");
    }

    private Response deletedSecretNotFound(String name) {
        return kvError(404, "SecretNotFound",
                "A deleted secret with (name/id) " + name + " was not found in this key vault.");
    }

    private Response methodNotAllowed() {
        return Response.status(405).build();
    }

    private Response kvError(int status, String code, String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        Map<String, Object> detail = new LinkedHashMap<>();
        detail.put("code", code);
        detail.put("message", message);
        body.put("error", detail);
        return Response.status(status).entity(toJson(body)).type("application/json").build();
    }

    // -------------------------------------------------------------------------
    // Utilities
    // -------------------------------------------------------------------------

    private String newVersionId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseStoredData(StoredObject obj) {
        try {
            return MAPPER.readValue(obj.data(), new TypeReference<>() {});
        } catch (JacksonException e) {
            return new LinkedHashMap<>();
        }
    }

    private Map<String, Object> parseBody(AzureRequest req) {
        return ArmJson.parseBodyMutable(req);
    }

    private byte[] toBytes(Object obj) {
        try {
            return MAPPER.writeValueAsBytes(obj);
        } catch (JacksonException e) {
            return new byte[0];
        }
    }

    private String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (JacksonException e) {
            return "{}";
        }
    }

    private long parseLong(String val, long fallback) {
        if (val == null || val.isEmpty()) return fallback;
        try {
            return Long.parseLong(val);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private Long toEpochSeconds(Object value) {
        if (value == null) return null;
        try {
            return ((Number) value).longValue();
        } catch (ClassCastException e) {
            return null;
        }
    }

    /** Removes everything a vault holds, deleted objects included. A managed HSM of the same name keeps its keys. */
    void forgetVault(String account) {
        String prefix = account + "/";
        synchronized (store) {
            store.scan(key -> key.regionMatches(true, 0, prefix, 0, prefix.length())
                            && !key.startsWith("hsm/", prefix.length()))
                    .forEach(object -> store.delete(object.key()));
        }
    }

    /** Wipes all Key Vault data — used by {@code POST /_floci/state/reset}. */
    public void clear() {
        store.clear();
    }
}
