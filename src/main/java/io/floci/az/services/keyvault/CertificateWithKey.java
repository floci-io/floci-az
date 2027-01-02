package io.floci.az.services.keyvault;

import io.floci.az.core.tls.CertificateGenerator.CertificateAuthority;
import org.bouncycastle.asn1.ASN1Encodable;
import org.bouncycastle.asn1.ASN1Encoding;
import org.bouncycastle.asn1.ASN1OctetString;
import org.bouncycastle.asn1.ASN1Sequence;
import org.bouncycastle.asn1.DERSequence;
import org.bouncycastle.asn1.pkcs.AuthenticatedSafe;
import org.bouncycastle.asn1.pkcs.CertBag;
import org.bouncycastle.asn1.pkcs.ContentInfo;
import org.bouncycastle.asn1.pkcs.EncryptedData;
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers;
import org.bouncycastle.asn1.pkcs.Pfx;
import org.bouncycastle.asn1.pkcs.PrivateKeyInfo;
import org.bouncycastle.asn1.pkcs.SafeBag;
import org.bouncycastle.util.io.pem.PemObject;
import org.bouncycastle.util.io.pem.PemReader;

import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.interfaces.ECPrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;

/**
 * A private key with its certificate and the rest of the chain: read from what a client imports or merges, and written
 * as the secret of a Key Vault certificate.
 *
 * @param privateKey the key of {@code leaf}
 * @param leaf       the certificate issued for the key
 * @param chain      every certificate, the leaf included, in the order the secret lists them
 */
record CertificateWithKey(PrivateKey privateKey, X509Certificate leaf, List<X509Certificate> chain) {

    static final String PKCS12 = "application/x-pkcs12";
    static final String PEM = "application/x-pem-file";

    private static final String UNREADABLE_PKCS12 = "The specified PKCS#12 X.509 certificate content can not be read. "
            + "Please check if certificate is in valid PKCS#12 format.";
    private static final String UNREADABLE_PEM = "The specified PEM X.509 certificate content is in an unexpected "
            + "format. Please check if certificate is in valid PEM format.";
    private static final String PEM_WITHOUT_KEY = "Private key is not specified in the specified X.509 PEM certificate "
            + "content. Please specify private key in the X.509 PEM certificate content.";
    private static final String OTHER_KEY = "The public key of the end-entity certificate in the specified X.509 "
            + "certificate content does not match the public part of the specified private key. "
            + "Please check if certificate is valid.";
    /** A certificate is an ASN.1 sequence, whose first byte makes its Base64 text start with this letter. */
    private static final char BASE64_OF_A_CERTIFICATE = 'M';
    private static final char[] NO_PASSWORD = new char[0];

    /** Finds the certificate of the key in {@code chain}, which keeps its order. */
    static CertificateWithKey of(PrivateKey privateKey, List<X509Certificate> chain) {
        requireSupported(privateKey);
        for (X509Certificate certificate : chain) {
            if (new CertificateAuthority(certificate, privateKey).keyMatchesCertificate()) {
                return new CertificateWithKey(privateKey, certificate, List.copyOf(chain));
            }
        }
        throw new IllegalArgumentException(OTHER_KEY);
    }

    /** Reads a PFX. The key store checks the password and the integrity of the file, but it loses the order. */
    static CertificateWithKey fromPkcs12(String base64, String password) {
        try {
            byte[] content = decoded(base64, UNREADABLE_PKCS12);
            char[] secret = password.toCharArray();
            KeyStore pfx = KeyStore.getInstance("PKCS12");
            pfx.load(new ByteArrayInputStream(content), secret);
            for (String alias : Collections.list(pfx.aliases())) {
                if (pfx.getKey(alias, secret) instanceof PrivateKey key) {
                    return of(key, certificatesInOrder(content, secret));
                }
            }
        } catch (IOException | GeneralSecurityException | IllegalStateException e) {
            throw new IllegalArgumentException(UNREADABLE_PKCS12, e);
        }
        throw new IllegalArgumentException(UNREADABLE_PKCS12);
    }

    /** Reads a PEM file, as text or in Base64: the .NET SDK sends the text, the Python SDK and the CLI encode it. */
    static CertificateWithKey fromPem(String value) {
        List<X509Certificate> chain = new ArrayList<>();
        PrivateKey key = null;
        try (PemReader reader = new PemReader(new StringReader(pemText(value)))) {
            for (PemObject block = reader.readPemObject(); block != null; block = reader.readPemObject()) {
                switch (block.getType()) {
                    case "CERTIFICATE" -> chain.add(certificate(block.getContent()));
                    case "PRIVATE KEY" -> key = pkcs8(block.getContent());
                    default -> throw new IllegalArgumentException(UNREADABLE_PEM);
                }
            }
        } catch (IOException | GeneralSecurityException | IllegalStateException e) {
            throw new IllegalArgumentException(UNREADABLE_PEM, e);
        }
        if (chain.isEmpty()) {
            throw new IllegalArgumentException(UNREADABLE_PEM);
        }
        if (key == null) {
            throw new IllegalArgumentException(PEM_WITHOUT_KEY);
        }
        return of(key, chain);
    }

    /**
     * Reads the {@code x5c} of a merge. An entry holds one certificate or a PKCS#7 chain. The JavaScript SDK sends the
     * Base64 text of a certificate, so that entry is encoded twice.
     */
    static List<X509Certificate> readChain(List<?> x5c) {
        List<X509Certificate> chain = new ArrayList<>();
        try {
            for (Object entry : x5c) {
                byte[] content = Base64.getMimeDecoder().decode(String.valueOf(entry));
                if (content.length > 0 && content[0] == BASE64_OF_A_CERTIFICATE) {
                    content = Base64.getMimeDecoder().decode(content);
                }
                for (Certificate certificate : CertificateFactory.getInstance("X.509")
                        .generateCertificates(new ByteArrayInputStream(content))) {
                    chain.add((X509Certificate) certificate);
                }
            }
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("The specified X.509 certificate content is invalid.", e);
        }
        if (chain.isEmpty()) {
            throw new IllegalArgumentException("x5c must hold at least one certificate");
        }
        return chain;
    }

    CertificateWithKey leafFirst() {
        List<X509Certificate> ordered = new ArrayList<>(chain);
        ordered.remove(leaf);
        ordered.addFirst(leaf);
        return new CertificateWithKey(privateKey, leaf, List.copyOf(ordered));
    }

    /** The value of the certificate's secret, without the private key when it is not exportable. */
    String secretValue(String name, String contentType, boolean exportable) throws Exception {
        return PKCS12.equals(contentType) ? pkcs12(name, exportable) : pem(exportable);
    }

    private String pem(boolean exportable) throws GeneralSecurityException {
        StringBuilder pem = new StringBuilder(exportable ? pemBlock("PRIVATE KEY", privateKey.getEncoded()) : "");
        for (X509Certificate certificate : chain) {
            pem.append(pemBlock("CERTIFICATE", certificate.getEncoded()));
        }
        return pem.toString();
    }

    /** Each certificate is an entry of its own: a key entry holds its chain only in the order of the issuers. */
    private String pkcs12(String name, boolean exportable) throws IOException, GeneralSecurityException {
        KeyStore pfx = KeyStore.getInstance("PKCS12");
        pfx.load(null, NO_PASSWORD);
        for (int i = 0; i < chain.size(); i++) {
            X509Certificate certificate = chain.get(i);
            if (!certificate.equals(leaf)) {
                pfx.setCertificateEntry(name + "-chain-" + i, certificate);
            } else if (exportable) {
                pfx.setKeyEntry(name, privateKey, NO_PASSWORD, new Certificate[]{certificate});
            } else {
                pfx.setCertificateEntry(name, certificate);
            }
        }
        ByteArrayOutputStream output = new ByteArrayOutputStream();
        pfx.store(output, NO_PASSWORD);
        return Base64.getEncoder().encodeToString(output.toByteArray());
    }

    private static void requireSupported(PrivateKey privateKey) {
        if (privateKey instanceof ECPrivateKey ec) {
            KeyVaultCrypto.curveOf(ec);
        } else if (!"RSA".equals(privateKey.getAlgorithm())) {
            throw new IllegalArgumentException("Certificates support RSA and EC keys");
        }
    }

    private static String pemText(String value) {
        return value.contains("-----BEGIN") ? value
                : new String(decoded(value, UNREADABLE_PEM), StandardCharsets.UTF_8);
    }

    private static byte[] decoded(String base64, String unreadable) {
        try {
            return Base64.getMimeDecoder().decode(base64);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(unreadable, e);
        }
    }

    private static String pemBlock(String type, byte[] content) {
        return "-----BEGIN " + type + "-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'}).encodeToString(content)
                + "\n-----END " + type + "-----\n";
    }

    private static List<X509Certificate> certificatesInOrder(byte[] pfx, char[] password)
            throws IOException, GeneralSecurityException {
        List<X509Certificate> certificates = new ArrayList<>();
        ASN1Encodable safe = Pfx.getInstance(pfx).getAuthSafe().getContent();
        for (ContentInfo content : AuthenticatedSafe.getInstance(ASN1OctetString.getInstance(safe).getOctets())
                .getContentInfo()) {
            byte[] bags = PKCSObjectIdentifiers.encryptedData.equals(content.getContentType())
                    ? decrypt(EncryptedData.getInstance(content.getContent()), password)
                    : ASN1OctetString.getInstance(content.getContent()).getOctets();
            for (ASN1Encodable element : ASN1Sequence.getInstance(bags)) {
                SafeBag bag = SafeBag.getInstance(element);
                if (PKCSObjectIdentifiers.certBag.equals(bag.getBagId())) {
                    ASN1Encodable value = CertBag.getInstance(bag.getBagValue()).getCertValue();
                    certificates.add(certificate(ASN1OctetString.getInstance(value).getOctets()));
                }
            }
        }
        return certificates;
    }

    /** Certificates and keys of a PFX are encrypted the same way, and the JDK reads the algorithm only for a key. */
    private static byte[] decrypt(EncryptedData data, char[] password) throws IOException, GeneralSecurityException {
        EncryptedPrivateKeyInfo encrypted = new EncryptedPrivateKeyInfo(new DERSequence(
                new ASN1Encodable[]{data.getEncryptionAlgorithm(), data.getContent()}).getEncoded(ASN1Encoding.DER));
        Cipher cipher = Cipher.getInstance(encrypted.getAlgName());
        cipher.init(Cipher.DECRYPT_MODE, SecretKeyFactory.getInstance(encrypted.getAlgName())
                .generateSecret(new PBEKeySpec(password)), encrypted.getAlgParameters());
        return cipher.doFinal(encrypted.getEncryptedData());
    }

    private static X509Certificate certificate(byte[] der) throws GeneralSecurityException {
        return (X509Certificate) CertificateFactory.getInstance("X.509")
                .generateCertificate(new ByteArrayInputStream(der));
    }

    private static PrivateKey pkcs8(byte[] der) throws GeneralSecurityException {
        try {
            String algorithm = PrivateKeyInfo.getInstance(der).getPrivateKeyAlgorithm().getAlgorithm().getId();
            return KeyFactory.getInstance(algorithm).generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(UNREADABLE_PEM, e);
        }
    }
}
