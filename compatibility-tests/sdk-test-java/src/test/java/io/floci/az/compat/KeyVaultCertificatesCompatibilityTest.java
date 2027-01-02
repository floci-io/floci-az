package io.floci.az.compat;

import com.azure.core.credential.AccessToken;
import com.azure.security.keyvault.certificates.CertificateClient;
import com.azure.security.keyvault.certificates.CertificateClientBuilder;
import com.azure.security.keyvault.certificates.models.CertificatePolicy;
import com.azure.security.keyvault.certificates.models.ImportCertificateOptions;
import com.azure.security.keyvault.certificates.models.KeyVaultCertificateWithPolicy;
import com.azure.security.keyvault.certificates.models.MergeCertificateOptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import reactor.core.publisher.Mono;

import java.io.ByteArrayInputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.*;

class KeyVaultCertificatesCompatibilityTest {
    private static final String PASSWORD = "secret";

    @TempDir
    Path directory;

    @Test
    void selfSignedCertificateExportsMatchingPrivateKey() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        var client = certificateClient();
        String name = "cert-" + UUID.randomUUID();
        client.beginCreateCertificate(name, new CertificatePolicy("Self", "CN=SDK compatibility")).waitForCompletion();
        var certificate = client.getCertificate(name);
        var secret = EmulatorConfig.buildKeyVaultClient().getSecret(name, certificate.getProperties().getVersion());
        var pfx = KeyStore.getInstance("PKCS12");
        pfx.load(new ByteArrayInputStream(Base64.getDecoder().decode(secret.getValue())), new char[0]);
        String alias = pfx.aliases().nextElement();
        assertTrue(pfx.isKeyEntry(alias));
        assertArrayEquals(certificate.getCer(), pfx.getCertificate(alias).getEncoded());
        assertEquals(1, client.listPropertiesOfCertificateVersions(name).stream().count());
        client.beginDeleteCertificate(name).waitForCompletion();
        client.beginRecoverDeletedCertificate(name).waitForCompletion();
        assertEquals(certificate.getProperties().getVersion(), client.getCertificate(name).getProperties().getVersion());
        client.beginDeleteCertificate(name).waitForCompletion();
        client.purgeDeletedCertificate(name);
    }

    @Test
    void importedPfxIsReadableAsCertificateAndSecret() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        CertificateClient client = certificateClient();
        Path store = selfSignedStore("imported", "CN=imported.test");
        String name = "import-" + UUID.randomUUID();

        KeyVaultCertificateWithPolicy imported = client.importCertificate(
                new ImportCertificateOptions(name, Files.readAllBytes(store)).setPassword(PASSWORD)
                        .setTags(Map.of("team", "web")));

        Certificate expected = load(Files.readAllBytes(store), PASSWORD).getCertificate("imported");
        assertArrayEquals(expected.getEncoded(), imported.getCer());
        assertEquals("CN=imported.test", imported.getPolicy().getSubject());
        assertEquals("web", imported.getProperties().getTags().get("team"));
        assertArrayEquals(expected.getEncoded(), certificateOfSecret(name, imported).getEncoded());
        client.beginDeleteCertificate(name).waitForCompletion();
        client.purgeDeletedCertificate(name);
    }

    @Test
    void certificateSignedByAnotherAuthorityIsMerged() throws Exception {
        EmulatorConfig.assumeEmulatorRunning();
        CertificateClient client = certificateClient();
        Path authority = selfSignedStore("authority", "CN=authority.test");
        String name = "merge-" + UUID.randomUUID();
        byte[] csr = client.beginCreateCertificate(name, new CertificatePolicy("Unknown", "CN=merged.test"))
                .poll().getValue().getCsr();
        assertEquals("inProgress", client.getCertificateOperation(name).poll().getValue().getStatus());

        String request = "-----BEGIN CERTIFICATE REQUEST-----\n" + Base64.getMimeEncoder().encodeToString(csr)
                + "\n-----END CERTIFICATE REQUEST-----\n";
        byte[] issued = keytool(request, "-gencert", "-alias", "authority", "-keystore", authority.toString(),
                "-storepass", PASSWORD);
        KeyVaultCertificateWithPolicy merged = client.mergeCertificate(
                new MergeCertificateOptions(name, List.of(issued)));

        assertArrayEquals(issued, merged.getCer());
        assertArrayEquals(issued, certificateOfSecret(name, merged).getEncoded());
        client.beginDeleteCertificate(name).waitForCompletion();
        client.purgeDeletedCertificate(name);
    }

    private static CertificateClient certificateClient() {
        return new CertificateClientBuilder()
                .vaultUrl(EmulatorConfig.httpBase().replace("http://", "https://") + "/" + EmulatorConfig.ACCOUNT + "-keyvault")
                .credential(request -> Mono.just(new AccessToken("fake-token", OffsetDateTime.now().plusHours(1))))
                .addPolicy(new EmulatorConfig.ForceHttpPolicy())
                .disableChallengeResourceVerification().buildClient();
    }

    private static Certificate certificateOfSecret(String name, KeyVaultCertificateWithPolicy certificate)
            throws Exception {
        String version = certificate.getProperties().getVersion();
        String secret = EmulatorConfig.buildKeyVaultClient().getSecret(name, version).getValue();
        KeyStore pfx = load(Base64.getDecoder().decode(secret), "");
        for (String alias : Collections.list(pfx.aliases())) {
            if (pfx.isKeyEntry(alias)) {
                return pfx.getCertificate(alias);
            }
        }
        return fail("The secret has no private key");
    }

    private static KeyStore load(byte[] content, String password) throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(new ByteArrayInputStream(content), password.toCharArray());
        return store;
    }

    private Path selfSignedStore(String alias, String subject) throws Exception {
        Path store = directory.resolve(alias + ".pfx");
        keytool("", "-genkeypair", "-alias", alias, "-dname", subject, "-keyalg", "RSA", "-keysize", "2048",
                "-validity", "365", "-storetype", "PKCS12", "-keystore", store.toString(), "-storepass", PASSWORD);
        return store;
    }

    private static byte[] keytool(String input, String... arguments) throws Exception {
        List<String> command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "keytool")
                .toString()));
        command.addAll(List.of(arguments));
        Process process = new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start();
        try (OutputStream stdin = process.getOutputStream()) {
            stdin.write(input.getBytes(StandardCharsets.US_ASCII));
        }
        byte[] output = process.getInputStream().readAllBytes();
        assertEquals(0, process.waitFor(), () -> new String(output, StandardCharsets.UTF_8));
        return output;
    }
}
