package io.floci.az.services.keyvault;

import io.floci.az.services.keyvault.CertificateFixtures.Issued;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.KeyStore;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

@DisplayName("CertificateWithKey: PFX, PEM and x5c in, secret value out")
class CertificateWithKeyTest {

    private static final String UNREADABLE_PKCS12 = "The specified PKCS#12 X.509 certificate content can not be read. "
            + "Please check if certificate is in valid PKCS#12 format.";
    private static final String UNREADABLE_PEM = "The specified PEM X.509 certificate content is in an unexpected "
            + "format. Please check if certificate is in valid PEM format.";

    private static Issued root;
    private static Issued intermediate;
    private static Issued leaf;

    @BeforeAll
    static void issueChain() throws Exception {
        root = Issued.selfSigned("EC", "CN=Root");
        intermediate = root.issue("CN=Intermediate");
        leaf = intermediate.issue("CN=leaf");
    }

    @Test
    void readsAPfxWithItsWholeChain() throws Exception {
        CertificateWithKey read = CertificateWithKey.fromPkcs12(
                leaf.pfx("secret", intermediate.certificate(), root.certificate()), "secret");

        assertEquals(leaf.certificate(), read.leaf());
        assertEquals(leaf.keys().getPrivate(), read.privateKey());
        assertEquals(List.of(leaf.certificate(), intermediate.certificate(), root.certificate()), read.chain());
    }

    @Test
    void readsThePfxAnOlderOpenSslWrites() throws Exception {
        try (InputStream fixture = getClass().getResourceAsStream("/keyvault/openssl-legacy-chain.pfx.b64")) {
            CertificateWithKey read = CertificateWithKey.fromPkcs12(
                    new String(fixture.readAllBytes(), StandardCharsets.US_ASCII), "secret");

            assertEquals(List.of("CN=Root", "CN=Intermediate"), read.chain().subList(1, 3).stream()
                    .map(certificate -> certificate.getSubjectX500Principal().getName()).toList());
            assertEquals(read.leaf(), read.chain().getFirst());
        }
    }

    @Test
    void aPfxNeedsItsPasswordAndReadableContent() throws Exception {
        String pfx = leaf.pfx("secret");
        assertRefused(UNREADABLE_PKCS12, () -> CertificateWithKey.fromPkcs12(pfx, "other"));
        assertRefused(UNREADABLE_PKCS12, () -> CertificateWithKey.fromPkcs12(pfx, ""));
        assertRefused(UNREADABLE_PKCS12, () -> CertificateWithKey.fromPkcs12(leaf.pem(), ""));
        assertRefused(UNREADABLE_PKCS12, () -> CertificateWithKey.fromPkcs12("MIIA", ""));
    }

    @Test
    void readsAPemAsTextAndInBase64() throws Exception {
        String pem = leaf.pem();
        String encoded = Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.UTF_8));
        for (String value : List.of(pem, encoded)) {
            CertificateWithKey read = CertificateWithKey.fromPem(value);
            assertEquals(leaf.certificate(), read.leaf());
            assertEquals(leaf.keys().getPrivate(), read.privateKey());
        }
    }

    @Test
    void aPemNeedsACertificateAndItsOwnPkcs8Key() throws Exception {
        String key = CertificateFixtures.pem(new JcaPKCS8Generator(leaf.keys().getPrivate(), null));
        String otherKey = CertificateFixtures.pem(new JcaPKCS8Generator(root.keys().getPrivate(), null));
        String certificate = CertificateFixtures.pem(leaf.certificate());
        String sec1Key = CertificateFixtures.pem(leaf.keys().getPrivate());

        assertRefused(UNREADABLE_PEM, () -> CertificateWithKey.fromPem(key));
        assertRefused(UNREADABLE_PEM, () -> CertificateWithKey.fromPem(sec1Key + certificate));
        assertRefused(UNREADABLE_PEM, () -> CertificateWithKey.fromPem("-----BEGIN PRIVATE KEY-----\nAAAA\n"
                + "-----END PRIVATE KEY-----\n" + certificate));
        assertRefused("Private key is not specified in the specified X.509 PEM certificate content. Please specify "
                + "private key in the X.509 PEM certificate content.", () -> CertificateWithKey.fromPem(certificate));
        assertRefused("The public key of the end-entity certificate in the specified X.509 certificate content does "
                        + "not match the public part of the specified private key. Please check if certificate "
                        + "is valid.",
                () -> CertificateWithKey.fromPem(otherKey + certificate));
    }

    @Test
    void aPfxSecretKeepsTheOrderOfTheChain() throws Exception {
        List<X509Certificate> order = List.of(root.certificate(), intermediate.certificate(), leaf.certificate());
        CertificateWithKey given = CertificateWithKey.of(leaf.keys().getPrivate(), order);

        String kept = given.secretValue("site", CertificateWithKey.PKCS12, true);
        String leafFirst = given.leafFirst().secretValue("site", CertificateWithKey.PKCS12, true);

        assertEquals(given, CertificateWithKey.fromPkcs12(kept, ""));
        assertEquals(List.of(leaf.certificate(), root.certificate(), intermediate.certificate()),
                CertificateWithKey.fromPkcs12(leafFirst, "").chain());
        KeyStore opened = open(leafFirst);
        assertEquals(leaf.keys().getPrivate(), opened.getKey("site", new char[0]));
        assertArrayEquals(new X509Certificate[]{leaf.certificate(), intermediate.certificate(), root.certificate()},
                opened.getCertificateChain("site"));
    }

    @Test
    void aPfxSecretThatIsNotExportableHoldsOnlyCertificates() throws Exception {
        List<X509Certificate> order = List.of(root.certificate(), leaf.certificate());
        KeyStore opened = open(CertificateWithKey.of(leaf.keys().getPrivate(), order)
                .secretValue("site", CertificateWithKey.PKCS12, false));

        assertFalse(opened.isKeyEntry("site"));
        assertEquals(leaf.certificate(), opened.getCertificate("site"));
        assertEquals(order, certificates(opened));
    }

    @Test
    void aPemSecretStartsWithTheKeyUnlessItIsNotExportable() throws Exception {
        CertificateWithKey certificate = CertificateWithKey.of(leaf.keys().getPrivate(),
                List.of(leaf.certificate(), intermediate.certificate()));
        String exported = certificate.secretValue("site", CertificateWithKey.PEM, true);
        String publicOnly = certificate.secretValue("site", CertificateWithKey.PEM, false);

        assertTrue(exported.startsWith("-----BEGIN PRIVATE KEY-----\n"));
        assertEquals(certificate, CertificateWithKey.fromPem(exported));
        assertFalse(publicOnly.contains("PRIVATE KEY"));
        assertTrue(exported.endsWith(publicOnly));
    }

    @Test
    void anX5cEntryIsACertificateAPemACertificateEncodedTwiceOrAPkcs7Chain() throws Exception {
        String der = Base64.getEncoder().encodeToString(leaf.certificate().getEncoded());
        String twice = Base64.getEncoder().encodeToString(der.getBytes(StandardCharsets.US_ASCII));
        String pem = Base64.getEncoder().encodeToString(
                CertificateFixtures.pem(leaf.certificate()).getBytes(StandardCharsets.US_ASCII));
        for (String entry : List.of(der, twice, pem)) {
            assertEquals(List.of(leaf.certificate()), CertificateWithKey.readChain(List.of(entry)));
        }

        List<X509Certificate> chain = List.of(leaf.certificate(), intermediate.certificate(), root.certificate());
        byte[] pkcs7 = CertificateFactory.getInstance("X.509").generateCertPath(chain).getEncoded("PKCS7");
        assertEquals(Set.copyOf(chain),
                Set.copyOf(CertificateWithKey.readChain(List.of(Base64.getEncoder().encodeToString(pkcs7)))));

        assertRefused("The specified X.509 certificate content is invalid.",
                () -> CertificateWithKey.readChain(List.of("dGVzdA==")));
        assertRefused("x5c must hold at least one certificate", () -> CertificateWithKey.readChain(List.of()));
    }

    private static void assertRefused(String message, Executable read) {
        assertEquals(message, assertThrows(IllegalArgumentException.class, read).getMessage());
    }

    private static KeyStore open(String base64) throws Exception {
        KeyStore pfx = KeyStore.getInstance("PKCS12");
        pfx.load(new ByteArrayInputStream(Base64.getDecoder().decode(base64)), new char[0]);
        return pfx;
    }

    private static List<X509Certificate> certificates(KeyStore pfx) throws Exception {
        return Collections.list(pfx.aliases()).stream().map(alias -> {
            try {
                return (X509Certificate) pfx.getCertificate(alias);
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        }).toList();
    }
}
