package io.floci.az.services.keyvault;

import io.floci.az.core.AzureRequest;
import io.floci.az.core.StoredObject;
import io.floci.core.json.CoreJackson;
import io.floci.core.storage.StorageBackend;
import io.floci.core.storage.StorageBatch;
import jakarta.ws.rs.core.Response;
import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.OperatorCreationException;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;
import org.bouncycastle.pkcs.jcajce.JcaPKCS10CertificationRequestBuilder;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.cert.X509Certificate;
import java.security.interfaces.RSAPublicKey;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * Certificate lifecycle, with addressable matching keys and secrets. A certificate is self-signed here, imported with
 * its key, or issued elsewhere for a signing request made here and then merged.
 */
final class KeyVaultCertificates {
    private static final Logger LOG = Logger.getLogger(KeyVaultCertificates.class);
    private static final ObjectMapper JSON = CoreJackson.jsonMapper();
    private static final String IN_PROGRESS = "inProgress";
    private static final String PRESERVE_ORDER = "preserveCertOrder";
    private final StorageBackend<String, StoredObject> store;

    KeyVaultCertificates(StorageBackend<String, StoredObject> store) {
        this.store = store;
    }

    synchronized Response handle(AzureRequest request) {
        try {
            String[] parts = request.resourcePath().replaceAll("/+$", "").split("/");
            String account = request.accountName();
            String method = request.method();
            boolean deleted = "deletedcertificates".equals(parts[0]);
            if (parts.length == 1) {
                return "GET".equals(method) ? list(request, account, deleted)
                        : error(405, "MethodNotAllowed", "Method not allowed");
            }
            String name = parts[1];
            if (!name.matches("[a-zA-Z0-9-]{1,127}")) {
                return error(400, "BadParameter", "Invalid certificate name");
            }
            if (deleted) {
                return deleted(account, name, parts, method);
            }
            if (parts.length == 3 && "create".equalsIgnoreCase(parts[2]) && "POST".equals(method)) {
                return create(request, account, name);
            }
            if (parts.length == 3 && "import".equalsIgnoreCase(parts[2]) && "POST".equals(method)) {
                return importCertificate(request, account, name);
            }
            if (parts.length == 3 && "pending".equalsIgnoreCase(parts[2])) {
                return pending(request, account, name, method);
            }
            if (parts.length == 4 && "pending".equalsIgnoreCase(parts[2]) && "merge".equalsIgnoreCase(parts[3])
                    && "POST".equals(method)) {
                return merge(request, account, name);
            }
            if (parts.length > 3) {
                return missing(name);
            }
            StoredObject current = store.get(base(account, "certificates", name)).orElse(null);
            if (current == null) {
                return missing(name);
            }
            if (parts.length == 2 && "DELETE".equals(method)) {
                return delete(account, name, current);
            }
            String operation = parts.length == 3 ? parts[2] : "";
            if ("GET".equals(method)) {
                return switch (operation.toLowerCase(Locale.ROOT)) {
                    case "" -> ok(read(current));
                    case "versions" -> ok(Map.of("value", versions(account, name).stream()
                            .map(value -> item(read(value))).toList()));
                    case "policy" -> ok(read(current).get("policy"));
                    default -> store.get(base(account, "certificates", name) + "/versions/" + operation)
                            .map(value -> ok(read(value))).orElseGet(() -> missing(name));
                };
            }
            return error(405, "MethodNotAllowed", "Method not allowed");
        } catch (IllegalArgumentException | KeyVaultCrypto.CryptoException e) {
            return error(400, "BadParameter", e.getMessage());
        } catch (Exception e) {
            LOG.error("Certificate operation failed", e);
            return error(500, "InternalServerError", "Certificate operation failed");
        }
    }

    private Response create(AzureRequest request, String account, String name) throws Exception {
        Optional<Response> refusal = refusalOfNewVersion(account, name);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        Map<String, Object> body = body(request);
        Map<String, Object> policy = map(body.get("policy"));
        if (policy.isEmpty()) {
            Optional<StoredObject> previous = store.get(base(account, "certificates", name));
            if (previous.isEmpty()) {
                throw new IllegalArgumentException("policy is required for the first certificate version");
            }
            policy = map(read(previous.get()).get("policy"));
        }
        String issuer = String.valueOf(map(policy.get("issuer")).getOrDefault("name", CertificatePolicy.UNKNOWN));
        boolean self = CertificatePolicy.SELF.equalsIgnoreCase(issuer);
        if (!self && !CertificatePolicy.UNKNOWN.equalsIgnoreCase(issuer)) {
            throw new IllegalArgumentException(
                    "Only the Self and Unknown issuers are supported; external certificate issuance is not emulated");
        }
        if (String.valueOf(map(policy.get("x509_props")).getOrDefault("subject", "")).isBlank()) {
            throw new IllegalArgumentException("x509_props.subject is required");
        }
        contentType(policy);
        Map<String, Object> jwk = certificateKey(account, name, policy);
        return self ? selfSign(account, name, body, policy, jwk) : request(request, account, name, body, policy, jwk);
    }

    private Response selfSign(String account, String name, Map<String, Object> body, Map<String, Object> policy,
                              Map<String, Object> jwk) throws Exception {
        Map<String, Object> x509 = map(policy.get("x509_props"));
        int months = integer(x509.getOrDefault("validity_months", 12), "validity_months");
        if (months < 1 || months > 1200) {
            throw new IllegalArgumentException("validity_months must be between 1 and 1200");
        }
        PrivateKey privateKey = privateKey(jwk);
        PublicKey publicKey = publicKey(jwk);
        Instant now = Instant.now();
        Instant expires = now.atZone(ZoneOffset.UTC).plusMonths(months).toInstant();
        X500Name distinguishedName = CertificatePolicy.subject(String.valueOf(x509.get("subject")));
        JcaX509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(distinguishedName,
                new BigInteger(UUID.randomUUID().toString().replace("-", ""), 16),
                Date.from(now.minusSeconds(60)), Date.from(expires), distinguishedName, publicKey);
        Extensions extensions = CertificatePolicy.extensions(x509);
        for (ASN1ObjectIdentifier extension : extensions.getExtensionOIDs()) {
            builder.addExtension(extensions.getExtension(extension));
        }
        X509Certificate certificate = new JcaX509CertificateConverter()
                .getCertificate(builder.build(signer(privateKey)));
        certificate.verify(publicKey);
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        Map<String, Object> bundle = putVersion(puts, account, name, new NewVersion(
                CertificateWithKey.of(privateKey, List.of(certificate)), jwk, policy, enabled(body),
                map(body.get("tags")), null, false), now);
        Map<String, Object> operation = operation(account, name, bundle);
        putOperation(puts, account, name, Map.of("operation", operation));
        store.apply(StorageBatch.puts(puts));
        return Response.status(202).entity(operation).build();
    }

    /**
     * Starts a certificate that another authority issues: the key stays here and the client gets the signing request.
     * A first version is listed only with {@code includePending} and has no key or secret until the merge.
     */
    private Response request(AzureRequest request, String account, String name, Map<String, Object> body,
                             Map<String, Object> requested, Map<String, Object> jwk) throws Exception {
        long now = Instant.now().getEpochSecond();
        PublicKey publicKey = publicKey(jwk);
        Map<String, Object> policy = CertificatePolicy.ofRequest(id(account, "certificates", name, "policy"), requested,
                publicKey, contentType(requested), now);
        jwk.put("key_ops", CertificatePolicy.keyOperations(policy, publicKey));
        Map<String, Object> x509 = map(policy.get("x509_props"));
        byte[] signingRequest = new JcaPKCS10CertificationRequestBuilder(
                CertificatePolicy.subject(String.valueOf(x509.get("subject"))), publicKey)
                .addAttribute(PKCSObjectIdentifiers.pkcs_9_at_extensionRequest, CertificatePolicy.extensions(x509))
                .build(signer(privateKey(jwk))).getEncoded();

        Map<String, Object> operation = new LinkedHashMap<>();
        operation.put("id", id(account, "certificates", name, "pending"));
        operation.put("issuer", Map.of("name", CertificatePolicy.UNKNOWN));
        operation.put("csr", Base64.getEncoder().encodeToString(signingRequest));
        operation.put("cancellation_requested", false);
        operation.put("status", IN_PROGRESS);
        operation.put("status_details", "Pending certificate created. Please Perform Merge to complete the request.");
        if (body.containsKey(PRESERVE_ORDER)) {
            operation.put(PRESERVE_ORDER, bool(body, PRESERVE_ORDER, false));
        }
        operation.put("request_id", newVersion());

        Map<String, Object> tags = map(body.get("tags"));
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        putOperation(puts, account, name, Map.of("operation", operation, "key", jwk, "policy", policy,
                "enabled", enabled(body), "tags", tags));
        if (store.get(base(account, "certificates", name)).filter(KeyVaultCertificates::isIssued).isEmpty()) {
            Map<String, Object> unissued = new LinkedHashMap<>();
            unissued.put("id", id(account, "certificates", name, newVersion()));
            unissued.put("attributes", attributes(false, now));
            unissued.put("tags", tags);
            unissued.put("policy", policy);
            unissued.put("pending", Map.of("id", operation.get("id")));
            String root = base(account, "certificates", name);
            puts.put(root, stored(root, unissued, Map.of("issued", "false")));
        }
        store.apply(StorageBatch.puts(puts));
        return Response.status(202).entity(operation)
                .header("Location", location(request, String.valueOf(operation.get("id")), operation.get("request_id")))
                .header("Retry-After", 10).build();
    }

    private Response pending(AzureRequest request, String account, String name, String method) throws Exception {
        String key = pendingKey(account, name);
        Optional<Map<String, Object>> operation = store.get(key).map(value -> map(read(value).get("operation")));
        String requestId = request.queryParams() == null ? null : request.queryParams().get("request_id");
        if (operation.isEmpty() || (requestId != null && !requestId.equals(operation.get().get("request_id")))) {
            return pendingMissing(name);
        }
        if ("GET".equals(method)) {
            Response.ResponseBuilder response = Response.ok(operation.get());
            return (isInProgress(operation.get()) ? response.header("Retry-After", 10) : response).build();
        }
        if (!"DELETE".equals(method)) {
            return error(405, "MethodNotAllowed", "Method not allowed");
        }
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        StoredObject current = store.get(base(account, "certificates", name)).orElseThrow();
        if (!isIssued(current)) {
            Map<String, Object> unissued = read(current);
            unissued.remove("pending");
            puts.put(current.key(), stored(current.key(), unissued, current.metadata()));
        }
        store.apply(StorageBatch.of(puts, Set.of(key)));
        return ok(operation.get());
    }

    /**
     * Completes a pending certificate with what the authority issued. As in the recordings of the Azure SDK tests, the
     * certificate keeps the policy and the enabled flag of its create request, not those of the merge.
     */
    private Response merge(AzureRequest request, String account, String name) throws Exception {
        Map<String, Object> pending = store.get(pendingKey(account, name)).map(KeyVaultCertificates::read)
                .orElse(Map.of());
        Map<String, Object> operation = map(pending.get("operation"));
        if (!isInProgress(operation)) {
            return pendingMissing(name);
        }
        if (hasIndependentBackingObjects(account, name)) {
            return independentObjects();
        }
        Map<String, Object> body = body(request);
        Map<String, Object> jwk = map(pending.get("key"));
        CertificateWithKey certificate = CertificateWithKey.of(privateKey(jwk),
                CertificateWithKey.readChain(list(body.get("x5c"))));
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        Map<String, Object> bundle = putVersion(puts, account, name, new NewVersion(certificate, jwk,
                map(pending.get("policy")), bool(pending, "enabled", true),
                map(body.getOrDefault("tags", pending.get("tags"))), (Boolean) operation.get(PRESERVE_ORDER), true),
                Instant.now());
        operation.put("status", "completed");
        operation.remove("status_details");
        operation.put("target", id(account, "certificates", name, ""));
        putOperation(puts, account, name, Map.of("operation", operation));
        store.apply(StorageBatch.puts(puts));
        return Response.status(201).entity(bundle)
                .header("Location", location(request, id(account, "certificates", name, ""), null)).build();
    }

    private Response importCertificate(AzureRequest request, String account, String name) throws Exception {
        Optional<Response> refusal = refusalOfNewVersion(account, name);
        if (refusal.isPresent()) {
            return refusal.get();
        }
        Map<String, Object> body = body(request);
        Map<String, Object> requested = map(body.get("policy"));
        String contentType = contentType(requested);
        if (!(body.get("value") instanceof String value) || value.isBlank()) {
            throw new IllegalArgumentException("value is required");
        }
        CertificateWithKey certificate = CertificateWithKey.PEM.equals(contentType)
                ? CertificateWithKey.fromPem(value)
                : CertificateWithKey.fromPkcs12(value, body.get("pwd") instanceof String password ? password : "");
        Instant now = Instant.now();
        if (certificate.leaf().getNotAfter().toInstant().isBefore(now)) {
            throw new IllegalArgumentException("The specified X.509 certificate is expired");
        }
        PublicKey publicKey = certificate.leaf().getPublicKey();
        Map<String, Object> policy = CertificatePolicy.ofImported(id(account, "certificates", name, "policy"),
                requested, certificate.leaf(), contentType, now.getEpochSecond());
        Map<String, Object> jwk = KeyVaultCrypto.jwkOf(publicKey, certificate.privateKey(),
                CertificatePolicy.keyOperations(policy, publicKey));
        Boolean preserveOrder = body.containsKey(PRESERVE_ORDER) ? bool(body, PRESERVE_ORDER, false) : null;
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        Map<String, Object> bundle = putVersion(puts, account, name, new NewVersion(certificate, jwk, policy,
                enabled(body), map(body.get("tags")), preserveOrder, false), now);
        store.apply(StorageBatch.of(puts, Set.of(pendingKey(account, name))));
        return ok(bundle);
    }

    /** Why the name cannot take a new version now, or empty when it can. */
    private Optional<Response> refusalOfNewVersion(String account, String name) {
        if (store.get(base(account, "deletedcertificates", name)).isPresent()
                || store.get(base(account, "deletedkeys", name)).isPresent()
                || store.get(base(account, "deletedsecrets", name)).isPresent()) {
            return Optional.of(error(409, "Conflict",
                    "Recover or purge the deleted certificate, key, or secret first"));
        }
        if (store.get(pendingKey(account, name))
                .filter(value -> isInProgress(map(read(value).get("operation")))).isPresent()) {
            return Optional.of(error(409, "Conflict", "A new key vault certificate can not be created or imported "
                    + "while a pending key vault certificate's status is inProgress."));
        }
        return hasIndependentBackingObjects(account, name) ? Optional.of(independentObjects()) : Optional.empty();
    }

    /** The key pair for the next version: a new one, or the current one when the policy reuses it. */
    private Map<String, Object> certificateKey(String account, String name, Map<String, Object> policy) {
        Map<String, Object> keyPolicy = map(policy.get("key_props"));
        String type = String.valueOf(keyPolicy.getOrDefault("kty", "RSA"));
        if (!Set.of("RSA", "EC").contains(type)) {
            throw new IllegalArgumentException("Certificates support RSA and EC keys");
        }
        bool(keyPolicy, "exportable", true);
        Optional<StoredObject> previousKey = store.get(base(account, "keys", name));
        if (!bool(keyPolicy, "reuse_key", false) || previousKey.isEmpty()) {
            return KeyVaultCrypto.generateJwk(type, integer(keyPolicy.getOrDefault("key_size", 2048), "key_size"),
                    String.valueOf(keyPolicy.getOrDefault("crv", "P-256")), List.of("sign", "verify"));
        }
        Map<String, Object> jwk = read(previousKey.get());
        if (!type.equals(jwk.get("kty"))) {
            throw new IllegalArgumentException("Cannot reuse a key of a different type");
        }
        if ("RSA".equals(type) && keyPolicy.containsKey("key_size")
                && ((RSAPublicKey) publicKey(jwk)).getModulus().bitLength()
                != integer(keyPolicy.get("key_size"), "key_size")) {
            throw new IllegalArgumentException("Cannot reuse an RSA key with a different size");
        }
        if ("EC".equals(type) && keyPolicy.containsKey("crv") && !keyPolicy.get("crv").equals(jwk.get("crv"))) {
            throw new IllegalArgumentException("Cannot reuse an EC key with a different curve");
        }
        return jwk;
    }

    /**
     * What a new certificate version is made of.
     *
     * @param preserveOrder whether the secret keeps the order of the chain; null when the client did not say, which
     *                      puts the certificate first and leaves the field out of the answer
     * @param merged        whether the version completes a pending operation, which the certificate then links to
     */
    private record NewVersion(CertificateWithKey certificate, Map<String, Object> jwk, Map<String, Object> policy,
                              boolean enabled, Map<String, Object> tags, Boolean preserveOrder, boolean merged) {}

    /** Adds the certificate, its key and its secret under one new version, and returns the certificate. */
    private static Map<String, Object> putVersion(Map<String, StoredObject> puts, String account, String name,
                                                  NewVersion next, Instant now) throws Exception {
        String version = newVersion();
        X509Certificate leaf = next.certificate().leaf();
        byte[] der = leaf.getEncoded();
        Map<String, Object> attributes = attributes(next.enabled(), now.getEpochSecond());
        attributes.put("nbf", leaf.getNotBefore().toInstant().getEpochSecond());
        attributes.put("exp", leaf.getNotAfter().toInstant().getEpochSecond());
        Map<String, Object> bundle = new LinkedHashMap<>();
        bundle.put("id", id(account, "certificates", name, version));
        bundle.put("kid", id(account, "keys", name, version));
        bundle.put("sid", id(account, "secrets", name, version));
        bundle.put("cer", Base64.getEncoder().encodeToString(der));
        bundle.put("x5t", KeyVaultCrypto.b64Url(MessageDigest.getInstance("SHA-1").digest(der)));
        bundle.put("attributes", attributes);
        bundle.put("tags", next.tags());
        bundle.put("policy", next.policy());
        if (next.merged()) {
            bundle.put("pending", Map.of("id", id(account, "certificates", name, "pending")));
        }
        if (next.preserveOrder() != null) {
            bundle.put(PRESERVE_ORDER, next.preserveOrder());
        }
        Map<String, String> metadata = new HashMap<>();
        attributes.forEach((key, value) -> metadata.put(key, String.valueOf(value)));
        metadata.put("version", version);
        metadata.put("latestVersion", version);
        next.jwk().put("tags", next.tags());
        CertificateWithKey ordered = Boolean.TRUE.equals(next.preserveOrder())
                ? next.certificate() : next.certificate().leafFirst();
        String contentType = contentType(next.policy());
        boolean exportable = bool(map(next.policy().get("key_props")), "exportable", true);
        String secret = ordered.secretValue(name, contentType, exportable);
        addVersion(puts, account, "keys", name, version, next.jwk(), metadata);
        addVersion(puts, account, "secrets", name, version,
                Map.of("value", secret, "contentType", contentType, "tags", next.tags()), metadata);
        addVersion(puts, account, "certificates", name, version, bundle, metadata);
        return bundle;
    }

    private static Map<String, Object> attributes(boolean enabled, long now) {
        return new LinkedHashMap<>(Map.of("enabled", enabled, "created", now, "updated", now,
                "recoveryLevel", "Purgeable", "recoverableDays", 7));
    }

    private static ContentSigner signer(PrivateKey privateKey) throws OperatorCreationException {
        String algorithm = "RSA".equals(privateKey.getAlgorithm()) ? "SHA256WithRSA" : "SHA256withECDSA";
        return new JcaContentSignerBuilder(algorithm).build(privateKey);
    }

    private static PrivateKey privateKey(Map<String, Object> jwk) {
        return "RSA".equals(jwk.get("kty")) ? KeyVaultCrypto.reconstructRsaPrivate(jwk)
                : KeyVaultCrypto.reconstructEcPrivate(jwk);
    }

    private static PublicKey publicKey(Map<String, Object> jwk) {
        return "RSA".equals(jwk.get("kty")) ? KeyVaultCrypto.reconstructRsaPublic(jwk)
                : KeyVaultCrypto.reconstructEcPublic(jwk);
    }

    private static Map<String, Object> body(AzureRequest request) {
        try {
            Map<String, Object> body = JSON.readValue(request.bodyStream(), new TypeReference<>() {});
            if (body == null) {
                throw new IllegalArgumentException("Certificate request must be a JSON object");
            }
            return body;
        } catch (Exception e) {
            throw new IllegalArgumentException("Certificate request must be a JSON object", e);
        }
    }

    private static String contentType(Map<String, Object> policy) {
        String contentType = String.valueOf(map(policy.get("secret_props"))
                .getOrDefault("contentType", CertificateWithKey.PKCS12));
        if (!Set.of(CertificateWithKey.PKCS12, CertificateWithKey.PEM).contains(contentType)) {
            throw new IllegalArgumentException("Unsupported certificate secret contentType");
        }
        return contentType;
    }

    private static boolean enabled(Map<String, Object> body) {
        return bool(map(body.get("attributes")), "enabled", true);
    }

    private static boolean isInProgress(Map<String, Object> operation) {
        return IN_PROGRESS.equals(operation.get("status"));
    }

    private static boolean isIssued(StoredObject certificate) {
        return !"false".equals(certificate.metadata().get("issued"));
    }

    private static void putOperation(Map<String, StoredObject> puts, String account, String name,
                                     Map<String, Object> pending) throws Exception {
        String key = pendingKey(account, name);
        puts.put(key, stored(key, pending, Map.of()));
    }

    private static String pendingKey(String account, String name) {
        return base(account, "certificates", name) + "/pending";
    }

    private static String newVersion() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    private static String location(AzureRequest request, String url, Object requestId) {
        String version = request.queryParams() == null ? null : request.queryParams().get("api-version");
        String query = (version == null ? "" : "&api-version=" + version)
                + (requestId == null ? "" : "&request_id=" + requestId);
        return query.isEmpty() ? url : url + "?" + query.substring(1);
    }

    private Response list(AzureRequest request, String account, boolean deleted) {
        String prefix = account + (deleted ? "/deletedcertificates/" : "/certificates/");
        boolean includePending = request.queryParams() != null
                && "true".equalsIgnoreCase(request.queryParams().get("includePending"));
        return ok(Map.of("value", store.scan(key -> key.startsWith(prefix) && !key.substring(prefix.length()).contains("/"))
                .stream().filter(value -> includePending || isIssued(value))
                .map(value -> deleted ? read(value) : item(read(value))).toList()));
    }

    private Response delete(String account, String name, StoredObject current) throws Exception {
        if (hasIndependentBackingObjects(account, name)) {
            return independentObjects();
        }
        Map<String, Object> deleted = read(current);
        deleted.put("recoveryId", id(account, "deletedcertificates", name, ""));
        deleted.put("deletedDate", Instant.now().getEpochSecond());
        deleted.put("scheduledPurgeDate", Instant.now().plusSeconds(7 * 86400).getEpochSecond());
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        Set<String> deletes = new HashSet<>();
        String deletedKey = base(account, "deletedcertificates", name);
        puts.put(deletedKey, stored(deletedKey, deleted, current.metadata()));
        for (String kind : List.of("certificates", "keys", "secrets")) {
            String root = base(account, kind, name);
            for (StoredObject object : store.scan(key -> key.equals(root) || key.startsWith(root + "/"))) {
                String tombstone = base(account, "deletedcertificates", name) + "/objects/" + object.key();
                puts.put(tombstone, new StoredObject(tombstone, object.data(), object.metadata(), object.lastModified(), object.etag()));
                deletes.add(object.key());
            }
        }
        store.apply(StorageBatch.of(puts, deletes));
        return ok(deleted);
    }

    private Response deleted(String account, String name, String[] parts, String method) throws Exception {
        String root = base(account, "deletedcertificates", name);
        Optional<StoredObject> deleted = store.get(root);
        if (deleted.isEmpty()) {
            return missing(name);
        }
        if (parts.length == 2 && "GET".equals(method)) {
            return ok(read(deleted.get()));
        }
        boolean recover = parts.length == 3 && "recover".equalsIgnoreCase(parts[2]) && "POST".equals(method);
        if (!recover && !(parts.length == 2 && "DELETE".equals(method))) {
            return error(405, "MethodNotAllowed", "Method not allowed");
        }
        if (recover && (store.get(base(account, "keys", name)).isPresent()
                || store.get(base(account, "secrets", name)).isPresent())) {
            return error(409, "Conflict", "A key or secret with this name already exists");
        }
        Map<String, StoredObject> puts = new LinkedHashMap<>();
        Set<String> deletes = new HashSet<>();
        for (String key : store.keys()) {
            if (key.startsWith(root + "/objects/")) {
                if (recover) {
                    StoredObject object = store.get(key).orElseThrow();
                    String originalKey = key.substring((root + "/objects/").length());
                    puts.put(originalKey, new StoredObject(originalKey, object.data(), object.metadata(), object.lastModified(), object.etag()));
                }
                deletes.add(key);
            }
        }
        deletes.add(root);
        store.apply(StorageBatch.of(puts, deletes));
        return recover ? ok(read(store.get(base(account, "certificates", name)).orElseThrow())) : Response.noContent().build();
    }

    private List<StoredObject> versions(String account, String name) {
        String prefix = base(account, "certificates", name) + "/versions/";
        return store.scan(key -> key.startsWith(prefix));
    }

    private static Map<String, Object> item(Map<String, Object> certificate) {
        LinkedHashMap<String, Object> item = new LinkedHashMap<String, Object>();
        for (String key : List.of("id", "x5t", "attributes", "tags")) {
            if (certificate.containsKey(key)) {
                item.put(key, certificate.get(key));
            }
        }
        return item;
    }

    private static Map<String, Object> operation(String account, String name, Map<String, Object> certificate) {
        return Map.of("id", id(account, "certificates", name, "pending"), "status", "completed",
                "status_details", "Certificate created", "target", certificate.get("id"),
                "issuer", Map.of("name", "Self"), "cancellation_requested", false);
    }

    private boolean hasIndependentBackingObjects(String account, String name) {
        Set<String> ownedVersions = new HashSet<>();
        versions(account, name).forEach(value -> ownedVersions.add(value.metadata().get("version")));
        for (String kind : List.of("keys", "secrets")) {
            String root = base(account, kind, name);
            for (StoredObject object : store.scan(key -> key.equals(root) || key.startsWith(root + "/"))) {
                if (kind.equals("keys") && !ownedVersions.isEmpty() && object.key().equals(root + "/rotationpolicy")) {
                    continue;
                }
                String version = object.metadata().get("version");
                if (!ownedVersions.contains(version) || !(object.key().equals(root) || object.key().equals(root + "/versions/" + version))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static void addVersion(Map<String, StoredObject> puts, String account, String kind, String name, String version,
                                   Map<String, Object> body, Map<String, String> metadata) throws Exception {
        String root = base(account, kind, name);
        puts.put(root, stored(root, body, metadata));
        puts.put(root + "/versions/" + version, stored(root + "/versions/" + version, body, metadata));
    }

    private static StoredObject stored(String key, Map<String, Object> body, Map<String, String> metadata) throws Exception {
        return new StoredObject(key, JSON.writeValueAsBytes(body), metadata, Instant.now(), UUID.randomUUID().toString());
    }

    private static Map<String, Object> read(StoredObject object) {
        try {
            return JSON.readValue(object.data(), new TypeReference<>() {});
        } catch (Exception e) {
            throw new IllegalStateException("Stored certificate is invalid", e);
        }
    }

    static Map<String, Object> map(Object value) {
        if (value == null) {
            return new LinkedHashMap<>();
        }
        if (!(value instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("Expected a JSON object");
        }
        LinkedHashMap<String, Object> result = new LinkedHashMap<String, Object>();
        map.forEach((key, item) -> result.put(String.valueOf(key), item));
        return result;
    }

    static List<?> list(Object value) {
        if (value == null) {
            return List.of();
        }
        if (value instanceof List<?> list) {
            return list;
        }
        throw new IllegalArgumentException("Expected a JSON array");
    }

    static boolean bool(Map<String, Object> values, String key, boolean fallback) {
        Object value = values.getOrDefault(key, fallback);
        if (value instanceof Boolean flag) {
            return flag;
        }
        throw new IllegalArgumentException(key + " must be boolean");
    }

    private static int integer(Object value, String name) {
        if (value instanceof Number number && number.doubleValue() == number.intValue()) {
            return number.intValue();
        }
        throw new IllegalArgumentException(name + " must be an integer");
    }

    private static String base(String account, String kind, String name) { return account + "/" + kind + "/" + name; }
    private static String id(String account, String kind, String name, String version) {
        return "https://" + account + ".vault.azure.net/" + kind + "/" + name + (version.isEmpty() ? "" : "/" + version);
    }
    private static Response ok(Object value) { return Response.ok(value).build(); }
    private static Response missing(String name) { return error(404, "CertificateNotFound", "Certificate not found: " + name); }
    private static Response pendingMissing(String name) {
        return error(404, "PendingCertificateNotFound", "Pending Certificate not found: " + name);
    }
    private static Response independentObjects() {
        return error(409, "Conflict", "An independently created key or secret uses this certificate name");
    }
    private static Response error(int status, String code, String message) {
        return Response.status(status).entity(Map.of("error", Map.of("code", code, "message", message))).build();
    }
}
