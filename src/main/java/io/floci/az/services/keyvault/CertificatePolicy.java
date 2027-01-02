package io.floci.az.services.keyvault;

import org.bouncycastle.asn1.ASN1ObjectIdentifier;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x500.style.BCStyle;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.ExtensionsGenerator;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.asn1.x509.KeyUsage;

import java.io.IOException;
import java.security.PublicKey;
import java.security.cert.CertificateParsingException;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPublicKey;
import java.security.interfaces.RSAPublicKey;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Translates between a Key Vault certificate policy and X.509: the policy Key Vault answers for a certificate that was
 * imported or is waiting for a merge, and the extensions a policy asks for.
 */
final class CertificatePolicy {

    static final String SELF = "Self";
    static final String UNKNOWN = "Unknown";

    /**
     * The bit of each key usage, and its position in {@link X509Certificate#getKeyUsage()}. The names match in any
     * case, because the .NET SDK sends {@code crlSign}, and sort as Key Vault answers them.
     */
    private enum Usage {
        CRL_SIGN("cRLSign", KeyUsage.cRLSign, 6, "sign", "verify"),
        DATA_ENCIPHERMENT("dataEncipherment", KeyUsage.dataEncipherment, 3, "encrypt", "decrypt"),
        DECIPHER_ONLY("decipherOnly", KeyUsage.decipherOnly, 8, "decrypt"),
        DIGITAL_SIGNATURE("digitalSignature", KeyUsage.digitalSignature, 0, "sign", "verify"),
        ENCIPHER_ONLY("encipherOnly", KeyUsage.encipherOnly, 7, "encrypt"),
        KEY_AGREEMENT("keyAgreement", KeyUsage.keyAgreement, 4),
        KEY_CERT_SIGN("keyCertSign", KeyUsage.keyCertSign, 5, "sign", "verify"),
        KEY_ENCIPHERMENT("keyEncipherment", KeyUsage.keyEncipherment, 2, "wrapKey", "unwrapKey"),
        NON_REPUDIATION("nonRepudiation", KeyUsage.nonRepudiation, 1, "sign", "verify");

        private static final Map<String, Usage> BY_LABEL = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);

        static {
            for (Usage usage : values()) {
                BY_LABEL.put(usage.label, usage);
            }
        }

        private final String label;
        private final int flag;
        private final int position;
        private final List<String> keyOperations;

        Usage(String label, int flag, int position, String... keyOperations) {
            this.label = label;
            this.flag = flag;
            this.position = position;
            this.keyOperations = List.of(keyOperations);
        }

        static Usage of(Object label) {
            Usage usage = BY_LABEL.get(String.valueOf(label));
            if (usage == null) {
                throw new IllegalArgumentException("Unsupported certificate key usage: " + label);
            }
            return usage;
        }
    }

    private static final List<String> DEFAULT_KEY_USAGE = List.of("digitalSignature", "keyEncipherment");
    /** Server and client authentication. */
    private static final List<String> DEFAULT_EKUS = List.of("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2");
    private static final List<String> EC_KEY_OPERATIONS = List.of("sign", "verify");
    private static final String UPN = "1.3.6.1.4.1.311.20.2.3";
    /** The short names Key Vault writes in a subject where the JDK writes an object identifier or another name. */
    private static final Map<String, String> SUBJECT_KEYWORDS = Map.of("1.2.840.113549.1.9.1", "E", "2.5.4.8", "S");
    /** Reads back the {@code S} of {@link #SUBJECT_KEYWORDS}, which BouncyCastle knows only as {@code ST}. */
    private static final BCStyle SUBJECT_STYLE = new BCStyle() {
        @Override
        public ASN1ObjectIdentifier attrNameToOID(String name) {
            return "S".equalsIgnoreCase(name) ? ST : super.attrNameToOID(name);
        }
    };

    private CertificatePolicy() {
    }

    /**
     * The policy of an imported certificate. What the certificate says wins over what the request says, so only the
     * exportable flag, the content type, the lifetime actions and the issuer come from {@code requested}.
     */
    static Map<String, Object> ofImported(String id, Map<String, Object> requested, X509Certificate certificate,
                                          String contentType, long now) throws CertificateParsingException {
        Map<String, Object> x509 = new LinkedHashMap<>();
        x509.put("subject", certificate.getSubjectX500Principal().getName("RFC1779", SUBJECT_KEYWORDS));
        if (certificate.getSubjectAlternativeNames() != null) {
            x509.put("sans", alternativeNames(certificate.getSubjectAlternativeNames()));
        }
        List<String> purposes = certificate.getExtendedKeyUsage();
        x509.put("ekus", purposes == null ? List.of() : purposes);
        x509.put("key_usage", keyUsage(certificate.getKeyUsage()));
        x509.put("validity_months", validityMonths(certificate));
        x509.put("basic_constraints", Map.of("ca", certificate.getBasicConstraints() >= 0));
        return policy(id, requested, certificate.getPublicKey(), contentType, x509, now);
    }

    /** The policy of a certificate that waits for a merge: the request with Key Vault's defaults filled in. */
    static Map<String, Object> ofRequest(String id, Map<String, Object> requested, PublicKey publicKey,
                                         String contentType, long now) {
        Map<String, Object> given = KeyVaultCertificates.map(requested.get("x509_props"));
        Map<String, Object> x509 = new LinkedHashMap<>();
        x509.put("subject", given.get("subject"));
        if (given.get("sans") != null) {
            x509.put("sans", given.get("sans"));
        }
        x509.put("ekus", given.getOrDefault("ekus", DEFAULT_EKUS));
        x509.put("key_usage", given.getOrDefault("key_usage", DEFAULT_KEY_USAGE));
        x509.put("validity_months", given.getOrDefault("validity_months", 12));
        x509.put("basic_constraints", given.getOrDefault("basic_constraints", Map.of("ca", false)));
        return policy(id, requested, publicKey, contentType, x509, now);
    }

    private static Map<String, Object> policy(String id, Map<String, Object> requested, PublicKey publicKey,
                                              String contentType, Map<String, Object> x509, long now) {
        Map<String, Object> issuer = KeyVaultCertificates.map(requested.get("issuer"));
        issuer.putIfAbsent("name", UNKNOWN);
        Map<String, Object> policy = new LinkedHashMap<>();
        policy.put("id", id);
        policy.put("key_props", keyProperties(KeyVaultCertificates.map(requested.get("key_props")), publicKey));
        policy.put("secret_props", Map.of("contentType", contentType));
        policy.put("x509_props", x509);
        policy.put("lifetime_actions", requested.getOrDefault("lifetime_actions", defaultLifetimeActions(issuer)));
        policy.put("issuer", issuer);
        policy.put("attributes", Map.of("enabled", true, "created", now, "updated", now));
        return policy;
    }

    private static Map<String, Object> keyProperties(Map<String, Object> requested, PublicKey publicKey) {
        Map<String, Object> key = new LinkedHashMap<>();
        key.put("exportable", KeyVaultCertificates.bool(requested, "exportable", true));
        boolean reuse = KeyVaultCertificates.bool(requested, "reuse_key", false);
        if (publicKey instanceof ECPublicKey ec) {
            key.put("kty", "EC");
            key.put("key_size", ec.getParams().getCurve().getField().getFieldSize());
            key.put("reuse_key", reuse);
            key.put("crv", KeyVaultCrypto.curveOf(ec));
        } else {
            key.put("kty", "RSA");
            key.put("key_size", ((RSAPublicKey) publicKey).getModulus().bitLength());
            key.put("reuse_key", reuse);
        }
        return key;
    }

    private static List<Map<String, Object>> defaultLifetimeActions(Map<String, Object> issuer) {
        String action = SELF.equalsIgnoreCase(String.valueOf(issuer.get("name"))) ? "AutoRenew" : "EmailContacts";
        return List.of(Map.of("trigger", Map.of("lifetime_percentage", 80), "action", Map.of("action_type", action)));
    }

    /**
     * The operations of the certificate's key, as
     * <a href="https://learn.microsoft.com/en-us/azure/key-vault/certificates/about-certificates">Key Vault maps them
     * from the key usage</a>. An EC key can only sign and verify, whatever the certificate says.
     */
    static List<String> keyOperations(Map<String, Object> policy, PublicKey publicKey) {
        if (publicKey instanceof ECPublicKey) {
            return EC_KEY_OPERATIONS;
        }
        List<?> usages = KeyVaultCertificates.list(KeyVaultCertificates.map(policy.get("x509_props")).get("key_usage"));
        Set<String> operations = new LinkedHashSet<>();
        for (Object usage : usages.isEmpty() ? DEFAULT_KEY_USAGE : usages) {
            operations.addAll(Usage.of(usage).keyOperations);
        }
        return List.copyOf(operations);
    }

    static X500Name subject(String subject) {
        return new X500Name(SUBJECT_STYLE, subject);
    }

    /**
     * The extensions {@code x509_props} asks for, of a certificate or of a signing request. The API reference leaves
     * {@code basic_constraints} out, but <a href="https://github.com/Azure/azure-rest-api-specs/issues/11962">the
     * service honors it</a>.
     */
    static Extensions extensions(Map<String, Object> x509) throws IOException {
        ExtensionsGenerator extensions = new ExtensionsGenerator();
        boolean authority = KeyVaultCertificates.bool(
                KeyVaultCertificates.map(x509.get("basic_constraints")), "ca", false);
        extensions.addExtension(Extension.basicConstraints, true, new BasicConstraints(authority));
        int flags = 0;
        for (Object usage : KeyVaultCertificates.list(x509.get("key_usage"))) {
            flags |= Usage.of(usage).flag;
        }
        if (flags != 0) {
            extensions.addExtension(Extension.keyUsage, true, new KeyUsage(flags));
        }
        List<KeyPurposeId> purposes = new ArrayList<>();
        for (Object eku : KeyVaultCertificates.list(x509.get("ekus"))) {
            purposes.add(KeyPurposeId.getInstance(new ASN1ObjectIdentifier(String.valueOf(eku))));
        }
        if (!purposes.isEmpty()) {
            extensions.addExtension(Extension.extendedKeyUsage, false,
                    new ExtendedKeyUsage(purposes.toArray(KeyPurposeId[]::new)));
        }
        Map<String, Object> sans = KeyVaultCertificates.map(x509.get("sans"));
        if (!KeyVaultCertificates.list(sans.get("upns")).isEmpty()) {
            throw new IllegalArgumentException("UPN subject alternative names are not yet supported");
        }
        List<GeneralName> names = new ArrayList<>();
        addNames(names, GeneralName.dNSName, sans.get("dns_names"));
        addNames(names, GeneralName.rfc822Name, sans.get("emails"));
        addNames(names, GeneralName.uniformResourceIdentifier, sans.get("uris"));
        addNames(names, GeneralName.iPAddress, sans.get("ipAddresses"));
        if (!names.isEmpty()) {
            extensions.addExtension(Extension.subjectAlternativeName, false,
                    new GeneralNames(names.toArray(GeneralName[]::new)));
        }
        return extensions.generate();
    }

    private static void addNames(List<GeneralName> names, int type, Object values) {
        for (Object value : KeyVaultCertificates.list(values)) {
            names.add(new GeneralName(type, String.valueOf(value)));
        }
    }

    private static Map<String, Object> alternativeNames(Collection<List<?>> names) {
        List<Object> emails = new ArrayList<>();
        List<Object> dnsNames = new ArrayList<>();
        List<Object> upns = new ArrayList<>();
        List<Object> uris = new ArrayList<>();
        List<Object> ipAddresses = new ArrayList<>();
        for (List<?> name : names) {
            switch ((Integer) name.get(0)) {
                case GeneralName.rfc822Name -> emails.add(name.get(1));
                case GeneralName.dNSName -> dnsNames.add(name.get(1));
                case GeneralName.uniformResourceIdentifier -> uris.add(name.get(1));
                case GeneralName.iPAddress -> ipAddresses.add(name.get(1));
                case GeneralName.otherName -> {
                    if (name.size() > 3 && UPN.equals(name.get(2))) {
                        upns.add(name.get(3));
                    }
                }
                default -> {
                }
            }
        }
        Map<String, Object> sans = new LinkedHashMap<>();
        sans.put("emails", emails);
        sans.put("dns_names", dnsNames);
        sans.put("upns", upns);
        sans.put("uris", uris);
        sans.put("ipAddresses", ipAddresses);
        return sans;
    }

    private static List<String> keyUsage(boolean[] bits) {
        List<String> usages = new ArrayList<>();
        for (Usage usage : Usage.values()) {
            if (bits != null && bits.length > usage.position && bits[usage.position]) {
                usages.add(usage.label);
            }
        }
        return usages;
    }

    /**
     * Months of 30.5 days, rounded up. Azure documents no rule; this one gives the value of every import in the
     * recordings of the Azure SDK tests, from one year to a hundred.
     */
    private static long validityMonths(X509Certificate certificate) {
        double days = Duration.between(certificate.getNotBefore().toInstant(), certificate.getNotAfter().toInstant())
                .toSeconds() / 86400.0;
        return (long) Math.ceil(days / 30.5);
    }
}
