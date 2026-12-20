package io.floci.az.services.aks;

import io.floci.az.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.KeyFactory;
import java.security.KeyPairGenerator;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.interfaces.RSAPrivateCrtKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.RSAPublicKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Map;

/** One persistent service-account signing key shared by the emulator's AKS clusters. */
@ApplicationScoped
public class AksOidcKeyProvider {
    private static final Base64.Encoder URL = Base64.getUrlEncoder().withoutPadding();
    private final PrivateKey privateKey;
    private final RSAPublicKey publicKey;
    private final String kid;

    @Inject
    public AksOidcKeyProvider(EmulatorConfig config) {
        Path file = Path.of(config.storage().persistentPath(), "aks", "oidc-key.pkcs8");
        try {
            KeyFactory rsa = KeyFactory.getInstance("RSA");
            privateKey = loadOrCreate(file, rsa);
            RSAPrivateCrtKey key = (RSAPrivateCrtKey) privateKey;
            publicKey = (RSAPublicKey) rsa.generatePublic(new RSAPublicKeySpec(key.getModulus(), key.getPublicExponent()));
            // Kubernetes uses the full SHA-256 digest of SubjectPublicKeyInfo.
            kid = URL.encodeToString(MessageDigest.getInstance("SHA-256").digest(publicKey.getEncoded()));
        } catch (Exception e) {
            throw new IllegalStateException("Cannot initialize AKS OIDC key", e);
        }
    }

    // File locks coordinate processes but overlapping locks in one JVM throw instead of waiting.
    private static synchronized PrivateKey loadOrCreate(Path file, KeyFactory rsa) throws Exception {
        Files.createDirectories(file.getParent());
        try (FileChannel channel = FileChannel.open(file.resolveSibling("oidc-key.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE);
             FileLock ignored = channel.lock()) {
            if (Files.exists(file)) {
                return rsa.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(file)));
            }
            KeyPairGenerator generator = KeyPairGenerator.getInstance("RSA");
            generator.initialize(2048);
            PrivateKey generated = generator.generateKeyPair().getPrivate();
            Path temp = Files.createTempFile(file.getParent(), "oidc-", ".tmp");
            try {
                Files.write(temp, generated.getEncoded());
                Files.move(temp, file);
                return generated;
            } finally {
                Files.deleteIfExists(temp);
            }
        }
    }

    public PrivateKey privateKey() { return privateKey; }
    public RSAPublicKey publicKey() { return publicKey; }

    String pem() {
        return "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, new byte[]{'\n'})
                .encodeToString(privateKey.getEncoded()) + "\n-----END PRIVATE KEY-----\n";
    }

    public Map<String, Object> jwks() {
        return Map.of("keys", List.of(Map.of("kty", "RSA", "alg", "RS256", "use", "sig", "kid", kid,
                "n", unsigned(publicKey.getModulus()), "e", unsigned(publicKey.getPublicExponent()))));
    }

    private static String unsigned(BigInteger value) {
        byte[] bytes = value.toByteArray();
        return URL.encodeToString(bytes[0] == 0 ? Arrays.copyOfRange(bytes, 1, bytes.length) : bytes);
    }
}
