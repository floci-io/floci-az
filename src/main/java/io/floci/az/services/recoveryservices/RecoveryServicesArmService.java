package io.floci.az.services.recoveryservices;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.AzureRequest;
import io.floci.az.core.RequestUrls;
import io.floci.az.core.arm.ArmErrors;
import io.floci.az.core.arm.ArmJson;
import io.floci.az.core.arm.ArmPaths;
import io.floci.az.core.arm.ArmResourceId;
import io.floci.az.core.arm.ArmResourceStore;
import io.floci.az.core.arm.ArmResources;
import io.floci.az.core.arm.ArmScope;
import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.services.managedidentity.ArmIdentities;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.BackupPolicy;
import io.floci.az.services.recoveryservices.RecoveryServicesModels.Vault;
import io.floci.az.services.vm.VmHandler;
import io.floci.core.storage.StorageFactory;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The {@code Microsoft.RecoveryServices} management plane: vaults (api-version 2025-08-01) and their backup
 * policies (2024-10-01). {@link ProtectedItems} has the machines they protect. Answers follow what Azure was
 * recorded to answer; a comment marks what no recording covers.
 *
 * <p>Nothing runs behind it: no machine is backed up, so a protected one has no recovery point. A write is complete
 * before it is answered. Where Azure answers {@code 202}, so does this, with an operation that has already ended.
 */
@ApplicationScoped
public class RecoveryServicesArmService {

    private static final Logger LOG = Logger.getLogger(RecoveryServicesArmService.class);

    private static final String STORE = "recoveryservices";

    /** 2 to 50 letters, digits and hyphens, starting with a letter and not ending with a hyphen. */
    private static final Pattern VAULT_NAME = Pattern.compile("[A-Za-z][A-Za-z0-9-]{0,48}[A-Za-z0-9]");

    private static final Pattern MANAGEMENT_TYPE_FILTER =
            Pattern.compile("backupManagementType\\s+eq\\s+'([^']*)'", Pattern.CASE_INSENSITIVE);

    private static final Pattern WORKLOAD_TYPE_FILTER =
            Pattern.compile("workloadType\\s+eq\\s+'([^']*)'", Pattern.CASE_INSENSITIVE);

    /** Azure says 60. The operation has ended, so a client need not wait. */
    static final String RETRY_AFTER_SECONDS = "1";
    private static final String SUCCEEDED = "Succeeded";
    private static final String FAILED = "Failed";
    /** The outcome of deleting a vault that protects machines, before their names. */
    private static final String IN_USE = "InUse:";

    /** Seven fraction digits, as .NET writes a time. */
    private static final DateTimeFormatter ETAG_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH'%3A'mm'%3A'ss.SSSSSSS'Z'", Locale.ROOT)
                    .withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter OPERATION_TIME =
            DateTimeFormatter.ofPattern("M/d/yyyy h:mm:ss a", Locale.US).withZone(ZoneOffset.UTC);

    private final ArmResourceStore<Vault> vaults;
    private final ArmResourceStore<BackupPolicy> policies;
    private final ProtectedItems items;
    private final ArmIdentities identities;
    private final EmulatorConfig config;
    /** Held by every request, so a policy is never written under a vault that is being deleted. */
    private final Object lock = new Object();

    @Inject
    public RecoveryServicesArmService(StorageFactory storageFactory, ArmIdentities identities, EmulatorConfig config,
                                      VmHandler machines) {
        this.vaults = ArmResourceStore.create(storageFactory, STORE, RecoveryServicesModels.VAULTS,
                Vault.class, Vault::id, key -> false);
        this.policies = ArmResourceStore.create(storageFactory, STORE, RecoveryServicesModels.BACKUP_POLICIES,
                BackupPolicy.class, BackupPolicy::id, key -> false);
        this.items = new ProtectedItems(storageFactory, STORE, machines, config);
        this.identities = identities;
        this.config = config;
    }

    /** Serves one request under {@code /providers/Microsoft.RecoveryServices/}. */
    public Response handle(AzureRequest req) {
        try {
            synchronized (lock) {
                return route(req);
            }
        } catch (ArmJson.InvalidBodyException e) {
            return RecoveryServicesErrors.unreadable("The request body is not a JSON object.");
        }
    }

    private Response route(AzureRequest req) {
        String method = req.method().toUpperCase(Locale.ROOT);
        List<String> tail = segments(ArmPaths.afterProvider(withoutQuery(req.resourcePath()),
                RecoveryServicesArmSurface.NAMESPACE, ""));
        if (tail.isEmpty() || !tail.getFirst().equalsIgnoreCase("vaults")) {
            return unknownPath(tail);
        }
        if (tail.size() == 1) {
            return "GET".equals(method) ? listVaults(req) : methodNotAllowed();
        }
        Optional<ArmResourceId> id = vaultId(req, tail.get(1));
        if (id.isEmpty()) {
            // Every vault lives in a resource group, so a path that names none addresses none.
            return unknownPath(tail);
        }
        if (tail.size() == 2) {
            return switch (method) {
                case "PUT" -> putVault(req, id.get());
                case "GET" -> vault(id.get()).map(vault -> ok(vault.toArm(apiVersion(req))))
                        .orElseGet(() -> RecoveryServicesErrors.vaultNotFound(id.get()));
                case "PATCH" -> patchVault(req, id.get());
                case "DELETE" -> deleteVault(req, id.get());
                default -> methodNotAllowed();
            };
        }
        String child = tail.get(2).toLowerCase(Locale.ROOT);
        // The operation that deleted a vault can still be read.
        if (tail.size() == 4 && "operationstatus".equals(child)) {
            return "GET".equals(method) ? operationStatus(id.get(), tail.get(3)) : methodNotAllowed();
        }
        if (tail.size() == 4 && "operationresults".equals(child)) {
            return "GET".equals(method) ? operationResult(id.get(), tail.get(3)) : methodNotAllowed();
        }
        Optional<Vault> vault = vault(id.get());
        if (vault.isEmpty()) {
            return RecoveryServicesErrors.vaultNotFound(id.get());
        }
        return switch (child) {
            case "backuppolicies" -> routePolicy(req, method, vault.get(), tail);
            case "backupconfig" -> backupConfig(method, vault.get(), tail);
            case "backupstorageconfig" -> storageConfig(method, vault.get(), tail);
            case "replicationvaultsettings" -> replicationSetting(req, method, vault.get(), tail);
            default -> items.route(req, method, vault.get(), tail, name -> policies.get(ArmResourceId
                    .parse(policyWireId(vault.get(), name)).orElseThrow()).map(ArmResourceStore.Stored::value))
                    .orElseGet(() -> unknownPath(tail));
        };
    }

    // ── Vaults ───────────────────────────────────────────────────────────────

    /**
     * {@code Vaults_CreateOrUpdate}: {@code 201} with an operation for a new vault and for a change of the settings,
     * {@code 200} for any other write. Tags and settings the body leaves out stay. The identity has to be sent again, or Azure refuses the write.
     */
    private Response putVault(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Optional<Response> malformed = malformed(body);
        if (malformed.isPresent()) {
            return malformed.get();
        }
        String location = ArmJson.string(body, "location", "");
        if (location.isBlank()) {
            return ArmErrors.error(400, "LocationRequired",
                    "The location property is required for this definition.");
        }
        Optional<Vault> existing = vault(id);
        if (existing.isPresent() && !sameLocation(req, existing.get().location(), location)) {
            return ArmErrors.error(409, "InvalidResourceLocation", "The resource '" + id.name()
                    + "' already exists in location '" + existing.get().location() + "' in resource group '"
                    + id.resourceGroup() + "'. A resource with the same name cannot be created in location '"
                    + location + "'. Please select a new resource name.");
        }
        Map<String, Object> sent = ArmJson.cast(body.get("properties"));
        Optional<Response> invalid = invalidPut(id, body, sent, existing).or(() -> unknownSettings(req, sent));
        if (invalid.isPresent()) {
            return invalid.get();
        }
        if (existing.isPresent() && VaultProperties.disablesCrossRegionRestore(existing.get().properties(), sent)) {
            return accepted(Response.status(201).entity(existing.get().toArm(apiVersion(req))).type("application/json"),
                    req, existing.get().id(), FAILED, false);
        }
        Vault base = existing.orElseGet(() -> new Vault(id.id(), id.name(), location, null, null, Map.of(),
                VaultProperties.defaults(), null, null));
        Vault stored = vaults.put(new Vault(base.id(), base.name(), base.location(), identity(req, body, base),
                tags(body, base), ArmJson.cast(body.get("sku")), VaultProperties.merged(base.properties(), sent),
                newEtag(), base.vmwareProvider())).value();
        if (existing.isPresent()) {
            LOG.infov("ARM: updated recovery services vault {0}", stored.id());
            return startsOperation(base, stored)
                    ? accepted(Response.status(201).entity(stored.toArm(apiVersion(req))).type("application/json"), req,
                            stored.id(), SUCCEEDED, false)
                    : ok(stored.toArm(apiVersion(req)));
        }
        BackupPolicyRules.defaults(LocalDate.now(ZoneOffset.UTC).plusDays(1)).forEach((name, properties) ->
                policies.put(new BackupPolicy(policyWireId(stored, name), name, properties)));
        LOG.infov("ARM: created recovery services vault {0}", stored.id());
        return accepted(Response.status(201).entity(stored.toArm(apiVersion(req))).type("application/json"), req,
                stored.id(), SUCCEEDED, false);
    }

    /** What the vault API refuses in a PUT. Each was recorded on its own; their order is not. */
    private static Optional<Response> invalidPut(ArmResourceId id, Map<String, Object> body, Map<String, Object> sent,
                                                 Optional<Vault> existing) {
        if (!VAULT_NAME.matcher(id.name()).matches()) {
            return Optional.of(RecoveryServicesErrors.invalidParameter("resourceName"));
        }
        if (body.get("sku") == null) {
            return Optional.of(RecoveryServicesErrors.invalidParameter("properties"));
        }
        if (!validSku(body.get("sku"))) {
            return Optional.of(RecoveryServicesErrors.invalidParameter("sku"));
        }
        if (!VaultProperties.namesNetworkAccess(sent)) {
            return Optional.of(RecoveryServicesErrors.invalidParameter("PublicNetworkAccess"));
        }
        if (existing.isEmpty()) {
            return VaultProperties.invalid(VaultProperties.defaults(), sent);
        }
        if (body.get("identity") == null && hasIdentity(existing.get())) {
            return Optional.of(RecoveryServicesErrors.identityMissing());
        }
        return VaultProperties.invalid(existing.get().properties(), sent);
    }

    private static Optional<Response> unknownSettings(AzureRequest req, Map<String, Object> sent) {
        return VaultProperties.hasUnknownCostManagement(sent, apiVersion(req))
                ? Optional.of(RecoveryServicesErrors.invalidParameter(VaultProperties.COST_MANAGEMENT))
                : Optional.empty();
    }

    /**
     * Whether Azure answers the change of {@code base} to {@code stored} with an operation to poll. That naming the
     * user-assigned identities a vault has is no change is inferred.
     */
    private static boolean startsOperation(Vault base, Vault stored) {
        Map<String, Object> identity = stored.identity();
        return !stored.properties().equals(base.properties())
                || identity != null && identity.containsKey("userAssignedIdentities")
                && !identity.equals(base.identity());
    }

    /**
     * {@code Vaults_Update}: {@code 200} with the vault for its tags and a system-assigned identity, {@code 202} for a
     * change of its settings and a user-assigned one. Settings it already has are no change.
     */
    private Response patchVault(AzureRequest req, ArmResourceId id) {
        Map<String, Object> body = ArmJson.parseBodyStrict(req);
        Optional<Response> malformed = malformed(body);
        if (malformed.isPresent()) {
            return malformed.get();
        }
        Optional<Vault> existing = vault(id);
        if (existing.isEmpty()) {
            return RecoveryServicesErrors.vaultNotFound(id);
        }
        Vault base = existing.get();
        if (body.get("sku") != null && !sku(body.get("sku")).equals(sku(base.sku()))) {
            // Azure answers this text as it is, under a JSON content type.
            return Response.status(400).type("application/json")
                    .entity("PATCH is not allowed for the following attributesPassed sku: " + sku(body.get("sku"))
                            + ", Existing sku: " + sku(base.sku()) + "\n").build();
        }
        Map<String, Object> sent = ArmJson.cast(body.get("properties"));
        Optional<Response> invalid = VaultProperties.invalid(base.properties(), sent)
                .or(() -> unknownSettings(req, sent));
        if (invalid.isPresent()) {
            return invalid.get();
        }
        if (VaultProperties.disablesCrossRegionRestore(base.properties(), sent)) {
            return accepted(Response.status(202), req, base.id(), FAILED, true);
        }
        Vault stored = vaults.put(new Vault(base.id(), base.name(), base.location(), identity(req, body, base),
                tags(body, base), base.sku(), VaultProperties.merged(base.properties(), sent), newEtag(),
                base.vmwareProvider())).value();
        LOG.infov("ARM: updated recovery services vault {0}", stored.id());
        return startsOperation(base, stored)
                ? accepted(Response.status(202), req, stored.id(), SUCCEEDED, true)
                : ok(stored.toArm(apiVersion(req)));
    }

    /**
     * {@code Vaults_Delete}: {@code 202}, or {@code 204} when there is none. Its policies go with it, and the machines
     * it no longer protects. The operation fails while it protects one.
     */
    private Response deleteVault(AzureRequest req, ArmResourceId id) {
        List<String> machines = items.protectedMachines(id);
        if (!machines.isEmpty()) {
            return accepted(Response.status(202), req, id.id(), IN_USE + String.join(", ", machines), true);
        }
        Optional<ArmResourceStore.Stored<Vault>> removed = vaults.delete(id);
        if (removed.isEmpty()) {
            return Response.noContent().build();
        }
        policies.under(id).forEach(policy -> policies.delete(policy.id()));
        items.deleteUnder(id);
        LOG.infov("ARM: deleted recovery services vault {0}", removed.get().value().id());
        return accepted(Response.status(202), req, removed.get().value().id(), SUCCEEDED, true);
    }

    /**
     * The vaults of the request's subscription, or of its resource group when it names one. Azure leaves out their
     * security and redundancy settings here. That it does so for monitoring and encryption is inferred.
     */
    private Response listVaults(AzureRequest req) {
        return list(scope(req).map(scope -> vaults.list(scope).stream()
                .map(stored -> stored.value().toArm(VaultProperties.LISTED)).toList()).orElse(List.of()));
    }

    /** The identity to store. Azure answers type {@code None} once one was sent, and nothing before that. */
    private Map<String, Object> identity(AzureRequest req, Map<String, Object> body, Vault base) {
        if (body.get("identity") == null) {
            return base.identity();
        }
        Map<String, Object> resolved = identities.resolve(body.get("identity"), base.identity(), req.scope());
        if (resolved == null) {
            return Map.of("type", ArmIdentities.NONE);
        }
        if (req.scope() != null && req.scope().tenantId() != null) {
            // Azure names the tenant here with a user-assigned identity alone, too.
            resolved.put("tenantId", req.scope().tenantId());
        }
        return resolved;
    }

    private static boolean hasIdentity(Vault vault) {
        return vault.identity() != null && !ArmIdentities.NONE.equals(vault.identity().get("type"));
    }

    private static Map<String, Object> tags(Map<String, Object> body, Vault base) {
        return body.get("tags") == null ? base.tags() : ArmJson.cast(body.get("tags"));
    }

    /** {@code Standard}, or {@code RS0} with the tier {@code Standard}. */
    private static boolean validSku(Object sent) {
        Object name = VaultProperties.at(sent, "name");
        Object tier = VaultProperties.at(sent, "tier");
        return "Standard".equals(name) && (tier == null || "Standard".equals(tier))
                || "RS0".equals(name) && "Standard".equals(tier);
    }

    /** A SKU as Azure writes it in its refusal to patch one. */
    private static String sku(Object sku) {
        StringBuilder text = new StringBuilder("{");
        for (String part : List.of("name", "tier", "size", "family", "capacity")) {
            Object value = VaultProperties.at(sku, part);
            text.append(text.length() == 1 ? "" : ",").append('"').append(part).append("\":")
                    .append(value instanceof String ? "\"" + value + "\"" : value);
        }
        return text.append('}').toString();
    }

    /** What ARM refuses before it hands a vault to the service: a section that is not of its type. */
    private static Optional<Response> malformed(Map<String, Object> body) {
        for (String section : List.of("properties", "tags", "sku")) {
            Object value = body.get(section);
            if (value != null && !(value instanceof Map<?, ?>)) {
                return Optional.of(RecoveryServicesErrors.unreadable("Error converting value " + value + ". Path '"
                        + section + "'."));
            }
        }
        return ArmIdentities.malformed(body.get("identity"), "a recovery services vault")
                .map(RecoveryServicesErrors::unreadable);
    }

    // ── Operations ───────────────────────────────────────────────────────────

    /**
     * Adds the headers of an operation that ended with {@code outcome}. Its id carries the outcome and the time, so
     * nothing is stored for it and it can be read after its vault is gone, or after a restart.
     */
    private Response accepted(Response.ResponseBuilder response, AzureRequest req, String vaultId, String outcome,
                              boolean withLocation) {
        String operation = Base64.getUrlEncoder().withoutPadding().encodeToString((outcome + ";"
                + Instant.now().getEpochSecond() + ";" + UUID.randomUUID()).getBytes(StandardCharsets.UTF_8));
        String vault = RequestUrls.resolveBaseUrl(req, config) + vaultId;
        String query = "?api-version=" + (apiVersion(req) == null ? "2025-08-01" : apiVersion(req));
        response.header("Azure-AsyncOperation", vault + "/operationStatus/" + operation + query)
                .header("Retry-After", RETRY_AFTER_SECONDS);
        if (withLocation) {
            response.header("Location", vault + "/operationResults/" + operation + query);
        }
        return response.build();
    }

    private Response operationStatus(ArmResourceId vaultId, String operation) {
        Optional<String[]> parts = operation(operation);
        if (parts.isEmpty()) {
            return RecoveryServicesErrors.internalError();
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("id", vaultId.id() + "/operationStatus/" + operation);
        body.put("name", operation);
        String outcome = parts.get()[0];
        body.put("status", SUCCEEDED.equals(outcome) ? SUCCEEDED : FAILED);
        if (!SUCCEEDED.equals(outcome)) {
            String time = OPERATION_TIME.format(Instant.ofEpochSecond(Long.parseLong(parts.get()[1])));
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", failureCode(outcome));
            error.put("message", failureMessage(outcome));
            body.put("startTime", time);
            body.put("endTime", time);
            body.put("error", error);
        }
        return ok(body);
    }

    /**
     * What {@code Location} answers. Recorded for a vault that was written: Azure leaves out most of its settings
     * there. For one that is gone, and for a failed operation, it is inferred.
     */
    private Response operationResult(ArmResourceId vaultId, String operation) {
        Optional<String[]> parts = operation(operation);
        if (parts.isEmpty()) {
            return RecoveryServicesErrors.internalError();
        }
        String outcome = parts.get()[0];
        if (!SUCCEEDED.equals(outcome)) {
            return RecoveryServicesErrors.vaultError(400, failureCode(outcome), failureMessage(outcome));
        }
        return vault(vaultId).map(vault -> ok(vault.toArm(VaultProperties.IN_RESULT)))
                .orElseGet(() -> Response.noContent().build());
    }

    private static String failureCode(String outcome) {
        return outcome.startsWith(IN_USE) ? "BMSUserErrorVaultDeletionNotAllowed"
                : RecoveryServicesErrors.STORAGE_MODEL_CODE;
    }

    /** Recorded for one machine. How Azure writes the names of several is inferred. */
    private static String failureMessage(String outcome) {
        return outcome.startsWith(IN_USE) ? "Recovery Services Vault cannot be deleted as there are existing resources "
                + "within the vault.  : " + outcome.substring(IN_USE.length())
                : RecoveryServicesErrors.STORAGE_MODEL_MESSAGE;
    }

    /** The outcome, time and guid in an operation id this service issued. */
    private static Optional<String[]> operation(String id) {
        try {
            String[] parts = new String(Base64.getUrlDecoder().decode(id), StandardCharsets.UTF_8).split(";");
            return parts.length == 3
                    && (List.of(SUCCEEDED, FAILED).contains(parts[0]) || parts[0].startsWith(IN_USE))
                    && parts[1].matches("\\d{1,11}") ? Optional.of(parts) : Optional.empty();
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }

    // ── Settings of a vault ──────────────────────────────────────────────────

    private Response backupConfig(String method, Vault vault, List<String> tail) {
        if (tail.size() != 4 || !tail.get(3).equalsIgnoreCase("vaultconfig")) {
            return unknownPath(tail);
        }
        return switch (method) {
            case "GET" -> ok(RecoveryServicesModels.childBody(vault.id() + "/backupconfig/vaultconfig",
                    "vaultconfig", RecoveryServicesModels.VAULTS + "/backupconfig",
                    VaultProperties.backupConfig(vault.properties())));
            // Recorded for a PATCH that turns soft delete off and for one that turns it on. A PUT is inferred.
            case "PATCH", "PUT" -> RecoveryServicesErrors.softDeleteThroughVault();
            default -> methodNotAllowed();
        };
    }

    private Response storageConfig(String method, Vault vault, List<String> tail) {
        if (tail.size() != 4 || !tail.get(3).equalsIgnoreCase("vaultstorageconfig")) {
            return unknownPath(tail);
        }
        return "GET".equals(method) ? ok(RecoveryServicesModels.childBody(
                vault.id() + "/backupstorageconfig/vaultstorageconfig", "vaultstorageconfig",
                RecoveryServicesModels.VAULTS + "/backupstorageconfig",
                VaultProperties.storageConfig(vault.properties()))) : methodNotAllowed();
    }

    /** {@code replicationVaultSettings}: the one setting is {@code default}, all null until it is written. */
    private Response replicationSetting(AzureRequest req, String method, Vault vault, List<String> tail) {
        if (tail.size() == 3) {
            if (!"GET".equals(method)) {
                return methodNotAllowed();
            }
            Map<String, Object> page = new LinkedHashMap<>();
            page.put("value", vault.vmwareProvider() == null ? List.of()
                    : List.of(replicationSettingBody(vault, vault.vmwareProvider())));
            page.put("nextLink", null);
            return ok(page);
        }
        if (tail.size() != 4 || !tail.get(3).equalsIgnoreCase("default")) {
            return unknownPath(tail);
        }
        return switch (method) {
            case "GET" -> ok(vault.vmwareProvider() == null
                    ? RecoveryServicesModels.childBody(null, null, null, null)
                    : replicationSettingBody(vault, vault.vmwareProvider()));
            case "PUT" -> {
                Object provider = VaultProperties.at(ArmJson.parseBodyStrict(req), "properties",
                        "vmwareToAzureProviderType");
                if (!(provider instanceof String name) || name.isBlank()) {
                    // Not recorded.
                    yield RecoveryServicesErrors.invalidParameter("vmwareToAzureProviderType");
                }
                vaults.put(vault.withVmwareProvider(name));
                yield ok(replicationSettingBody(vault, name));
            }
            default -> methodNotAllowed();
        };
    }

    private static Map<String, Object> replicationSettingBody(Vault vault, String provider) {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("migrationSolutionId", null);
        properties.put("vmwareToAzureProviderType", provider);
        return RecoveryServicesModels.childBody(vault.id() + "/replicationVaultSettings/default", "default",
                RecoveryServicesModels.VAULTS + "/replicationVaultSettings", properties);
    }

    // ── Backup policies ──────────────────────────────────────────────────────

    private Response routePolicy(AzureRequest req, String method, Vault vault, List<String> tail) {
        if (tail.size() == 3) {
            return "GET".equals(method) ? listPolicies(req, vault) : methodNotAllowed();
        }
        if (tail.size() != 4) {
            return unknownPath(tail);
        }
        ArmResourceId id = ArmResourceId.parse(policyWireId(vault, tail.get(3))).orElseThrow();
        Optional<BackupPolicy> stored = policies.get(id).map(ArmResourceStore.Stored::value);
        return switch (method) {
            case "GET" -> stored.map(policy -> ok(answered(vault, policy)))
                    .orElseGet(() -> Response.status(404).entity(Map.of()).type("application/json").build());
            case "PUT" -> putPolicy(req, vault, id, stored);
            case "DELETE" -> deletePolicy(vault, id, stored);
            // Recorded for a POST: 404 without a body.
            default -> Response.status(404).build();
        };
    }

    private Response deletePolicy(Vault vault, ArmResourceId id, Optional<BackupPolicy> stored) {
        if (stored.isEmpty()) {
            return RecoveryServicesErrors.policyToDeleteNotFound();
        }
        if (items.protectedBy(vault, stored.get().name()) > 0) {
            return RecoveryServicesErrors.policyInUse();
        }
        policies.delete(id);
        return Response.ok().build();
    }

    private Response putPolicy(AzureRequest req, Vault vault, ArmResourceId id, Optional<BackupPolicy> stored) {
        Map<String, Object> body = ArmJson.cast(ArmJson.parseBodyStrict(req).get("properties"));
        Map<String, Object> sent = BackupPolicyRules.read(body, stored, LocalDate.now(ZoneOffset.UTC));
        Object managementType = sent.get(BackupPolicyRules.MANAGEMENT_TYPE);
        if (!(managementType instanceof String type) || !BackupPolicyRules.MANAGEMENT_TYPES.contains(type)) {
            return RecoveryServicesErrors.invalidRequestParameter();
        }
        boolean workload = BackupPolicyRules.WORKLOAD.equals(type);
        if (!workload && !BackupPolicyRules.VM.equals(type)) {
            return ArmErrors.error(501, "NotImplemented", "floci-az serves backup policies for virtual machines and "
                    + "the databases in them, not for " + type + ".");
        }
        boolean immutable = VaultProperties.immutable(vault.properties());
        Optional<Map<String, Object>> before = stored.map(BackupPolicy::properties);
        Optional<Response> refused = (workload
                ? WorkloadPolicyRules.invalid(sent).or(() -> BackupPolicyRules.invalidName(id.name()))
                : BackupPolicyRules.invalid(id.name(), sent, body.get(BackupPolicyRules.INSTANT_RP_DAYS)))
                .or(() -> before.filter(old -> !type.equals(old.get(BackupPolicyRules.MANAGEMENT_TYPE)))
                        .map(old -> RecoveryServicesErrors.policyOfAnotherWorkload()))
                .or(() -> before.flatMap(old -> workload
                        ? WorkloadPolicyRules.invalidChange(old, sent, immutable)
                        : BackupPolicyRules.invalidChange(old, sent, immutable)));
        if (refused.isPresent()) {
            return refused.get();
        }
        BackupPolicy written = policies.put(new BackupPolicy(stored.map(BackupPolicy::id).orElse(id.id()),
                stored.map(BackupPolicy::name).orElse(id.name()), workload
                        ? WorkloadPolicyRules.toStore(sent, before) : BackupPolicyRules.toStore(sent, stored))).value();
        return ok(answered(vault, written));
    }

    private Map<String, Object> answered(Vault vault, BackupPolicy policy) {
        return policy.toArm(items.protectedBy(vault, policy.name()));
    }

    /** The policies of the vault, or those of the management and workload type a {@code $filter} names. */
    private Response listPolicies(AzureRequest req, Vault vault) {
        String filter = req.queryParams() == null ? null : req.queryParams().get("$filter");
        String type = null;
        if (filter != null && !filter.isBlank()) {
            Matcher matcher = MANAGEMENT_TYPE_FILTER.matcher(filter);
            if (!matcher.find() || !BackupPolicyRules.MANAGEMENT_TYPES.contains(matcher.group(1))) {
                return RecoveryServicesErrors.invalidManagementType();
            }
            type = matcher.group(1);
        }
        String wanted = type;
        Matcher workload = WORKLOAD_TYPE_FILTER.matcher(filter == null ? "" : filter);
        String wantedWorkload = workload.find() ? workload.group(1) : null;
        return list(policies.under(ArmResourceId.parse(vault.id()).orElseThrow()).stream()
                .map(ArmResourceStore.Stored::value)
                .filter(policy -> wanted == null
                        || wanted.equals(policy.properties().get(BackupPolicyRules.MANAGEMENT_TYPE)))
                .filter(policy -> wantedWorkload == null || !BackupPolicyRules.WORKLOAD.equals(wanted)
                        || wantedWorkload.equals(policy.properties().get(WorkloadPolicyRules.WORKLOAD_TYPE)))
                .map(policy -> answered(vault, policy)).toList());
    }

    private static String policyWireId(Vault vault, String name) {
        return vault.id() + "/backupPolicies/" + name;
    }

    // ── State ────────────────────────────────────────────────────────────────

    /** The generic {@code /resources} entries of the vaults in {@code scope}. */
    public List<Map<String, Object>> indexEntries(ArmScope scope) {
        return vaults.list(scope).stream().map(stored -> ArmResources.indexEntry(stored.value().toArm(VaultProperties.LISTED))).toList();
    }

    public void clear() {
        synchronized (lock) {
            items.clear();
            policies.clear();
            vaults.clear();
        }
    }

    private Optional<Vault> vault(ArmResourceId id) {
        return vaults.get(id).map(ArmResourceStore.Stored::value);
    }

    private static String newEtag() {
        return "W/\"datetime'" + ETAG_TIME.format(Instant.now()) + "'\"";
    }

    static boolean sameLocation(AzureRequest req, String stored, String sent) {
        CloudProfile cloud = req.scope() == null ? CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD)
                : req.scope().cloud();
        return CloudCatalog.normalizeLocation(cloud, stored)
                .equalsIgnoreCase(CloudCatalog.normalizeLocation(cloud, sent));
    }

    // ── Paths ────────────────────────────────────────────────────────────────

    private static Optional<ArmScope> scope(AzureRequest req) {
        if (req.scope() == null || req.scope().subscriptionId() == null) {
            return Optional.empty();
        }
        return Optional.of(new ArmScope(req.scope().subscriptionId(), req.scope().resourceGroup()));
    }

    /** The id of the vault {@code name}, spelled as Azure spells the type; empty without a resource group. */
    private static Optional<ArmResourceId> vaultId(AzureRequest req, String name) {
        return scope(req)
                .filter(scope -> scope.resourceGroup() != null)
                .flatMap(scope -> ArmResourceId.parse("/subscriptions/" + scope.subscription() + "/resourceGroups/"
                        + scope.resourceGroup() + "/providers/" + RecoveryServicesModels.VAULTS + "/" + name));
    }

    static String apiVersion(AzureRequest req) {
        return req.queryParams() == null ? null : req.queryParams().get("api-version");
    }

    private static List<String> segments(String tail) {
        List<String> segments = new ArrayList<>();
        for (String segment : tail.split("/")) {
            if (!segment.isEmpty()) {
                segments.add(segment);
            }
        }
        return segments;
    }

    private static String withoutQuery(String path) {
        int query = path.indexOf('?');
        return query < 0 ? path : path.substring(0, query);
    }

    // ── Responses ────────────────────────────────────────────────────────────

    static Response ok(Object body) {
        return Response.ok(body).type("application/json").build();
    }

    static Response list(List<Map<String, Object>> value) {
        return ok(Map.of("value", value));
    }

    private static Response unknownPath(List<String> tail) {
        return ArmErrors.notFound("Unknown Microsoft.RecoveryServices path: " + String.join("/", tail));
    }

    static Response methodNotAllowed() {
        return Response.status(405).build();
    }
}
