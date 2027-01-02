package io.floci.az.services.keyvault;

import io.floci.az.services.keyvault.CertificateFixtures.Issued;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.Extensions;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyUsage;
import org.bouncycastle.openssl.jcajce.JcaPEMKeyConverter;
import org.bouncycastle.pkcs.PKCS10CertificationRequest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.ECGenParameterSpec;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.*;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
@DisplayName("Key Vault certificates: import, and merge of a certificate issued elsewhere")
class KeyVaultCertificateImportTest {

    private static final String PEM_POLICY = "application/x-pem-file";
    private static final Map<String, Object> MANUAL = Map.of("policy", Map.of(
            "issuer", Map.of("name", "Unknown"), "x509_props", Map.of("subject", "CN=manual")));

    private static Issued authority;
    private static Issued site;

    private String vault;

    @BeforeAll
    static void issueCertificates() throws Exception {
        authority = Issued.selfSigned("RSA", "CN=Authority");
        site = authority.issue("CN=site, O=Contoso, ST=WA, C=US");
    }

    @BeforeEach
    void newVault() {
        vault = "/cert" + UUID.randomUUID().toString().replace("-", "") + "-keyvault";
    }

    @Test
    void anImportedPfxIsAlsoASecretAndAKeyOfTheSameVersion() throws Exception {
        Map<String, Object> body = Map.of("value", site.pfx("secret", authority.certificate()), "pwd", "secret",
                "tags", Map.of("team", "web"));
        String id = post("site/import", body).statusCode(200)
                .body("cer", equalTo(base64(site.certificate().getEncoded())))
                .body("x5t", equalTo(Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-1").digest(site.certificate().getEncoded()))))
                .body("attributes.enabled", equalTo(true))
                .body("attributes.exp", equalTo((int) site.certificate().getNotAfter().toInstant().getEpochSecond()))
                .body("tags.team", equalTo("web"))
                .body("$", not(hasKey("preserveCertOrder")))
                .body("$", not(hasKey("pending")))
                .extract().path("id");
        String version = id.substring(id.lastIndexOf('/') + 1);

        String secret = get("/secrets/site/" + version).statusCode(200)
                .body("contentType", equalTo("application/x-pkcs12")).extract().path("value");
        CertificateWithKey exported = CertificateWithKey.fromPkcs12(secret, "");
        assertEquals(site.keys().getPrivate(), exported.privateKey());
        assertEquals(List.of(site.certificate(), authority.certificate()), exported.chain());

        byte[] digest = MessageDigest.getInstance("SHA-256").digest("payload".getBytes(StandardCharsets.UTF_8));
        String signature = request().body(Map.of("alg", "RS256", "value",
                        Base64.getUrlEncoder().withoutPadding().encodeToString(digest)))
                .post(vault + "/keys/site/" + version + "/sign").then().statusCode(200).extract().path("value");
        Signature verifier = Signature.getInstance("SHA256withRSA");
        verifier.initVerify(site.certificate());
        verifier.update("payload".getBytes(StandardCharsets.UTF_8));
        assertTrue(verifier.verify(Base64.getUrlDecoder().decode(signature)));

        get("/certificates").body("value.id", hasSize(1));
        get("/certificates/site/pending").statusCode(404).body("error.code", equalTo("PendingCertificateNotFound"));
    }

    @Test
    void thePolicyOfAnImportComesFromTheCertificate() throws Exception {
        post("site/import", Map.of("value", site.pfx(""))).statusCode(200)
                .body("policy.id", endsWith("/certificates/site/policy"))
                .body("policy.key_props", equalTo(Map.of("exportable", true, "kty", "RSA", "key_size", 2048,
                        "reuse_key", false)))
                .body("policy.secret_props.contentType", equalTo("application/x-pkcs12"))
                .body("policy.x509_props.subject", equalTo("C=US, S=WA, O=Contoso, CN=site"))
                .body("policy.x509_props", not(hasKey("sans")))
                .body("policy.x509_props.ekus", empty())
                .body("policy.x509_props.key_usage", empty())
                .body("policy.x509_props.validity_months", equalTo(13))
                .body("policy.x509_props.basic_constraints.ca", equalTo(false))
                .body("policy.lifetime_actions[0].trigger.lifetime_percentage", equalTo(80))
                .body("policy.lifetime_actions[0].action.action_type", equalTo("EmailContacts"))
                .body("policy.issuer.name", equalTo("Unknown"));
        get("/keys/site").body("key.key_ops", contains("sign", "verify", "wrapKey", "unwrapKey"));
    }

    @Test
    void aPemImportKeepsTheRequestedSecretPolicyAndCanBeRenewedWithIt() throws Exception {
        Issued ec = Issued.selfSigned("EC", "CN=ec, ST=WA");
        Map<String, Object> policy = Map.of("secret_props", Map.of("contentType", PEM_POLICY),
                "key_props", Map.of("exportable", false), "issuer", Map.of("name", "Self"),
                "x509_props", Map.of("subject", "CN=ignored"));
        post("ec/import", Map.of("value", ec.pem(), "policy", policy, "attributes", Map.of("enabled", false)))
                .statusCode(200)
                .body("attributes.enabled", equalTo(false))
                .body("policy.key_props", equalTo(Map.of("exportable", false, "kty", "EC", "key_size", 256,
                        "reuse_key", false, "crv", "P-256")))
                .body("policy.x509_props.subject", equalTo("S=WA, CN=ec"))
                .body("policy.x509_props.basic_constraints.ca", equalTo(true))
                .body("policy.lifetime_actions[0].action.action_type", equalTo("AutoRenew"));
        get("/secrets/ec").statusCode(403);

        post("ec/create", Map.of()).statusCode(202);
        get("/certificates/ec/versions").body("value", hasSize(2));
        assertTrue(certificateOf("ec").getBasicConstraints() >= 0);
        get("/secrets/ec").statusCode(200).body("contentType", equalTo(PEM_POLICY))
                .body("value", allOf(startsWith("-----BEGIN CERTIFICATE-----"), not(containsString("PRIVATE KEY"))));
    }

    @Test
    void aRenewalKeepsTheUriAndIpNamesOfAnImport() throws Exception {
        Map<String, Object> policy = Map.of("issuer", Map.of("name", "Self"), "x509_props", Map.of(
                "subject", "CN=named", "sans", Map.of("uris", List.of("spiffe://contoso/web"),
                        "ipAddresses", List.of("10.0.0.4", "2001:db8:0:0:0:0:0:1"))));
        post("named/create", Map.of("policy", policy)).statusCode(202);
        String pfx = get("/secrets/named").statusCode(200).extract().path("value");

        post("copy/import", Map.of("value", pfx, "policy", Map.of("issuer", Map.of("name", "Self")))).statusCode(200)
                .body("policy.x509_props.sans.uris", contains("spiffe://contoso/web"))
                .body("policy.x509_props.sans.ipAddresses", contains("10.0.0.4", "2001:db8:0:0:0:0:0:1"));
        post("copy/create", Map.of()).statusCode(202);

        X509Certificate renewed = certificateOf("copy");
        assertNotEquals(certificateOf("named"), renewed);
        assertEquals(List.of(List.of(GeneralName.uniformResourceIdentifier, "spiffe://contoso/web"),
                List.of(GeneralName.iPAddress, "10.0.0.4"), List.of(GeneralName.iPAddress, "2001:db8:0:0:0:0:0:1")),
                List.copyOf(renewed.getSubjectAlternativeNames()));
    }

    @Test
    void aCertificateDeletedBeforeItsMergeIsListedOnlyWithIncludePending() {
        post("manual/create", MANUAL).statusCode(202);
        request().delete(vault + "/certificates/manual").then().statusCode(200);
        get("/deletedcertificates").statusCode(200).body("value", empty());
        get("/deletedcertificates?includePending=true").statusCode(200).body("value", hasSize(1));
    }

    @Test
    void preserveCertOrderKeepsTheChainAsGiven() throws Exception {
        String rootFirst = CertificateFixtures.pem(authority.certificate()) + site.pem();
        Map<String, Object> body = new HashMap<>(Map.of("value", rootFirst,
                "policy", Map.of("secret_props", Map.of("contentType", PEM_POLICY))));

        post("default/import", body).statusCode(200).body("cer", equalTo(base64(site.certificate().getEncoded())));
        assertEquals(List.of(site.certificate(), authority.certificate()), chainOfPemSecret("default"));

        body.put("preserveCertOrder", true);
        post("kept/import", body).statusCode(200).body("preserveCertOrder", equalTo(true))
                .body("cer", equalTo(base64(site.certificate().getEncoded())));
        assertEquals(List.of(authority.certificate(), site.certificate()), chainOfPemSecret("kept"));
    }

    @Test
    void anImportThatIsRefusedStoresNothing() throws Exception {
        String pfx = site.pfx("secret");
        refused("site/import", Map.of("value", pfx, "pwd", "wrong"),
                "PKCS#12 X.509 certificate content can not be read");
        refused("site/import", Map.of("value", site.pem()), "PKCS#12 X.509 certificate content can not be read");
        refused("site/import", Map.of("pwd", "secret"), "value is required");
        refused("site/import", Map.of("value", CertificateFixtures.expired().pfx("")), "expired");
        KeyPairGenerator koblitz = KeyPairGenerator.getInstance("EC", "BC");
        koblitz.initialize(new ECGenParameterSpec("secp256k1"));
        refused("site/import", Map.of("value", issuedFor(koblitz.generateKeyPair()).pfx("")), "P-256, P-384 or P-521");
        KeyPair edwards = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        refused("site/import", Map.of("value", issuedFor(edwards).pfx("")), "RSA and EC keys");
        refused("site/import", Map.of("value", pfx, "pwd", "secret", "preserveCertOrder", "yes"), "preserveCertOrder");
        get("/certificates/site").statusCode(404);
        get("/secrets/site").statusCode(404);

        request().body(Map.of("value", "independent")).put(vault + "/secrets/taken").then().statusCode(200);
        post("taken/import", Map.of("value", pfx, "pwd", "secret")).statusCode(409);
    }

    @Test
    void aCertificateIssuedForTheSigningRequestCompletesTheVersion() throws Exception {
        Map<String, Object> create = new HashMap<>(MANUAL);
        create.put("tags", Map.of("team", "web"));
        ValidatableResponse accepted = post("manual/create?api-version=7.6", create).statusCode(202)
                .header("Retry-After", "10")
                .body("issuer.name", equalTo("Unknown")).body("status", equalTo("inProgress"))
                .body("status_details",
                        equalTo("Pending certificate created. Please Perform Merge to complete the request."));
        String requestId = accepted.extract().path("request_id");
        accepted.header("Location",
                endsWith("/certificates/manual/pending?api-version=7.6&request_id=" + requestId));

        get("/certificates").body("value", empty());
        get("/certificates?includePending=true").body("value", hasSize(1));
        get("/certificates/manual").statusCode(200).body("attributes.enabled", equalTo(false))
                .body("pending.id", endsWith("/certificates/manual/pending")).body("$", not(hasKey("cer")));
        get("/secrets/manual").statusCode(404);
        get("/keys/manual").statusCode(404);

        X509Certificate issued = authority.issueFor(publicKeyOf(accepted.extract().path("csr")), "CN=manual");
        String id = post("manual/pending/merge?api-version=7.6", Map.of("x5c",
                List.of(base64(issued.getEncoded()), base64(authority.certificate().getEncoded())))).statusCode(201)
                .header("Location", endsWith("/certificates/manual?api-version=7.6"))
                .body("cer", equalTo(base64(issued.getEncoded()))).body("attributes.enabled", equalTo(true))
                .body("tags.team", equalTo("web"))
                .body("policy.x509_props.subject", equalTo("CN=manual"))
                .body("policy.x509_props.ekus", contains("1.3.6.1.5.5.7.3.1", "1.3.6.1.5.5.7.3.2"))
                .body("policy.x509_props.key_usage", contains("digitalSignature", "keyEncipherment"))
                .body("policy.x509_props.validity_months", equalTo(12))
                .body("pending.id", endsWith("/certificates/manual/pending")).extract().path("id");

        String version = id.substring(id.lastIndexOf('/') + 1);
        String secret = get("/secrets/manual/" + version).statusCode(200).extract().path("value");
        assertEquals(List.of(issued, authority.certificate()), CertificateWithKey.fromPkcs12(secret, "").chain());
        get("/certificates/manual/pending?request_id=" + requestId).statusCode(200)
                .body("status", equalTo("completed")).body("target", endsWith("/certificates/manual"))
                .body("$", not(hasKey("status_details")));
        get("/certificates/manual/pending?request_id=other").statusCode(404);
        post("manual/pending/merge", Map.of("x5c", List.of(base64(issued.getEncoded())))).statusCode(404);
    }

    @Test
    void theSigningRequestCarriesTheExtensionsOfThePolicy() throws Exception {
        String csr = post("manual/create", Map.of("policy", Map.of("key_props", Map.of("kty", "EC", "crv", "P-384"),
                "x509_props", Map.of("subject", "CN=manual", "key_usage", List.of("crlSign", "digitalSignature"),
                        "basic_constraints", Map.of("ca", true),
                        "sans", Map.of("dns_names", List.of("manual.test")))))).statusCode(202)
                .body("issuer.name", equalTo("Unknown")).extract().path("csr");
        Extensions extensions = new PKCS10CertificationRequest(Base64.getDecoder().decode(csr))
                .getRequestedExtensions();
        assertEquals(new GeneralNames(new GeneralName(GeneralName.dNSName, "manual.test")),
                GeneralNames.fromExtensions(extensions, Extension.subjectAlternativeName));
        assertTrue(KeyUsage.fromExtensions(extensions).hasUsages(KeyUsage.cRLSign | KeyUsage.digitalSignature));
        assertEquals(2, ExtendedKeyUsage.fromExtensions(extensions).size());
        assertTrue(BasicConstraints.fromExtensions(extensions).isCA());
    }

    @Test
    void aPendingCertificateBlocksNewVersionsUntilItIsMergedOrDeleted() throws Exception {
        post("manual/create", MANUAL).statusCode(202);
        String conflict = "A new key vault certificate can not be created or imported while a pending key vault "
                + "certificate's status is inProgress.";
        post("manual/create", MANUAL).statusCode(409).body("error.message", equalTo(conflict));
        post("manual/import", Map.of("value", site.pfx(""))).statusCode(409)
                .body("error.code", equalTo("Conflict")).body("error.message", equalTo(conflict));
        refused("manual/pending/merge", Map.of("x5c", List.of(base64(site.certificate().getEncoded()))),
                "does not match the public part of the specified private key");
        get("/certificates/manual/pending").statusCode(200).header("Retry-After", "10")
                .body("status", equalTo("inProgress"));

        request().delete(vault + "/certificates/manual/pending").then().statusCode(200)
                .body("status", equalTo("inProgress"));
        get("/certificates/manual/pending").statusCode(404)
                .body("error.message", equalTo("Pending Certificate not found: manual"));
        get("/certificates/manual").statusCode(200).body("$", not(hasKey("pending")));
        post("manual/import", Map.of("value", site.pfx(""))).statusCode(200);
    }

    @Test
    void aPendingRenewalLeavesTheCurrentVersionInPlaceAndSurvivesADelete() throws Exception {
        String current = post("site/import", Map.of("value", site.pfx(""))).statusCode(200).extract().path("id");
        String csr = post("site/create", MANUAL).statusCode(202).extract().path("csr");
        get("/certificates/site").body("id", equalTo(current));

        request().delete(vault + "/certificates/site").then().statusCode(200);
        request().post(vault + "/deletedcertificates/site/recover").then().statusCode(200);
        X509Certificate issued = authority.issueFor(publicKeyOf(csr), "CN=manual");
        post("site/pending/merge", Map.of("x5c", List.of(base64(issued.getEncoded())))).statusCode(201)
                .body("id", not(equalTo(current)));
        get("/certificates/site/versions").body("value", hasSize(2));
    }

    @Test
    void aMergeWithoutAPendingCertificateIsNotFound() {
        post("none/pending/merge", Map.of("x5c", List.of("dGVzdA=="))).statusCode(404)
                .body("error.code", equalTo("PendingCertificateNotFound"))
                .body("error.message", equalTo("Pending Certificate not found: none"));
    }

    private void refused(String path, Map<String, Object> body, String message) {
        post(path, body).statusCode(400).body("error.code", equalTo("BadParameter"))
                .body("error.message", containsString(message));
    }

    private static Issued issuedFor(KeyPair keys) throws Exception {
        return new Issued(keys, authority.issueFor(keys.getPublic(), "CN=other"));
    }

    private X509Certificate certificateOf(String name) throws Exception {
        String cer = get("/certificates/" + name).statusCode(200).extract().path("cer");
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(Base64.getDecoder().decode(cer)));
    }

    private List<X509Certificate> chainOfPemSecret(String name) {
        String secret = get("/secrets/" + name).statusCode(200).extract().path("value");
        return CertificateWithKey.fromPem(secret).chain();
    }

    private ValidatableResponse post(String path, Map<String, Object> body) {
        return request().body(body).post(vault + "/certificates/" + path).then();
    }

    private ValidatableResponse get(String path) {
        return request().get(vault + path).then();
    }

    private static RequestSpecification request() {
        return given().header("Authorization", "Bearer test").contentType(ContentType.JSON);
    }

    private static PublicKey publicKeyOf(String csr) throws Exception {
        return new JcaPEMKeyConverter().getPublicKey(
                new PKCS10CertificationRequest(Base64.getDecoder().decode(csr)).getSubjectPublicKeyInfo());
    }

    private static String base64(byte[] content) {
        return Base64.getEncoder().encodeToString(content);
    }
}
