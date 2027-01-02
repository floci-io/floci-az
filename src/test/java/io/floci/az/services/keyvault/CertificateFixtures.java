package io.floci.az.services.keyvault;

import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

import java.io.ByteArrayOutputStream;
import java.io.StringWriter;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.KeyStore;
import java.security.PublicKey;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.Base64;
import java.util.Date;

/** Keys and certificates a client would bring to Key Vault, made outside the code under test. */
final class CertificateFixtures {

    private CertificateFixtures() {
    }

    /** A certificate with the key pair it was issued for. */
    record Issued(KeyPair keys, X509Certificate certificate) {

        static Issued selfSigned(String algorithm, String subject) throws Exception {
            KeyPair keys = keyPair(algorithm);
            return new Issued(keys, sign(subject, keys.getPublic(), subject, keys, 365));
        }

        Issued issue(String subject) throws Exception {
            KeyPair leaf = keyPair(keys.getPublic().getAlgorithm());
            return new Issued(leaf, issueFor(leaf.getPublic(), subject));
        }

        X509Certificate issueFor(PublicKey publicKey, String subject) throws Exception {
            return sign(subject, publicKey, certificate.getSubjectX500Principal().getName(), keys, 365);
        }

        String pem() throws Exception {
            return CertificateFixtures.pem(new JcaPKCS8Generator(keys.getPrivate(), null), certificate);
        }

        String pfx(String password, Certificate... chain) throws Exception {
            Certificate[] all = new Certificate[chain.length + 1];
            all[0] = certificate;
            System.arraycopy(chain, 0, all, 1, chain.length);
            KeyStore pfx = KeyStore.getInstance("PKCS12");
            pfx.load(null, new char[0]);
            pfx.setKeyEntry("client", keys.getPrivate(), password.toCharArray(), all);
            ByteArrayOutputStream output = new ByteArrayOutputStream();
            pfx.store(output, password.toCharArray());
            return Base64.getEncoder().encodeToString(output.toByteArray());
        }
    }

    static Issued expired() throws Exception {
        KeyPair keys = keyPair("EC");
        return new Issued(keys, sign("CN=expired", keys.getPublic(), "CN=expired", keys, -1));
    }

    static String pem(Object... objects) throws Exception {
        StringWriter text = new StringWriter();
        try (JcaPEMWriter writer = new JcaPEMWriter(text)) {
            for (Object object : objects) {
                writer.writeObject(object);
            }
        }
        return text.toString();
    }

    private static KeyPair keyPair(String algorithm) throws Exception {
        KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
        generator.initialize("RSA".equals(algorithm) ? 2048 : 256);
        return generator.generateKeyPair();
    }

    private static X509Certificate sign(String subject, PublicKey publicKey, String issuer, KeyPair signer, int days)
            throws Exception {
        Instant now = Instant.now();
        String algorithm = "RSA".equals(signer.getPrivate().getAlgorithm()) ? "SHA256withRSA" : "SHA256withECDSA";
        return new JcaX509CertificateConverter().getCertificate(new JcaX509v3CertificateBuilder(new X500Name(issuer),
                BigInteger.valueOf(System.nanoTime()), Date.from(now.minus(10, ChronoUnit.DAYS)),
                Date.from(now.plus(days, ChronoUnit.DAYS)), new X500Name(subject), publicKey)
                .addExtension(Extension.basicConstraints, true, new BasicConstraints(subject.equals(issuer)))
                .build(new JcaContentSignerBuilder(algorithm).build(signer.getPrivate())));
    }
}
