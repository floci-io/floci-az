package io.floci.az.core.tls;

import io.floci.core.dns.EmulatorNamesResolver;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayInputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.SSLEngineResult;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.TrustManagerFactory;

import static org.junit.jupiter.api.Assertions.*;

class TlsConfigSourceCertificateGenerationTest {

    @TempDir
    Path tempDir;

    @BeforeEach
    void setup() {
        System.setProperty("floci-az.tls.enabled", "true");
        System.setProperty("floci-az.tls.self-signed", "true");
        System.setProperty("floci-az.storage.persistent-path", tempDir.toString());
    }

    @AfterEach
    void cleanup() {
        System.clearProperty("floci-az.tls.enabled");
        System.clearProperty("floci-az.tls.self-signed");
        System.clearProperty("floci-az.storage.persistent-path");
        System.clearProperty("floci-az.hostname");
        System.clearProperty("floci-az.base-url");
    }

    @Test
    void certificateIncludesFlociAzHostname() throws Exception {
        System.setProperty("floci-az.hostname", "floci-az");

        new TlsConfigSource();

        Path certFile = tempDir.resolve("tls/floci-az-selfsigned.crt");
        assertTrue(Files.exists(certFile), "Certificate file should exist");

        List<String> sans = extractSans(certFile);
        assertTrue(sans.contains("floci-az"), "SANs should include 'floci-az' from floci-az.hostname");
        assertTrue(sans.contains("localhost"), "SANs should include default 'localhost'");
    }

    @Test
    void certificateIncludesBaseUrlHostname() throws Exception {
        System.setProperty("floci-az.base-url", "https://myhost:4577");

        new TlsConfigSource();

        Path certFile = tempDir.resolve("tls/floci-az-selfsigned.crt");
        List<String> sans = extractSans(certFile);
        assertTrue(sans.contains("myhost"), "SANs should include 'myhost' from floci-az.base-url");
        assertTrue(sans.contains("localhost"), "SANs should include default 'localhost'");
    }

    @Test
    void certificateIncludesIpFromBaseUrl() throws Exception {
        System.setProperty("floci-az.base-url", "https://192.168.1.100:4577");

        new TlsConfigSource();

        Path certFile = tempDir.resolve("tls/floci-az-selfsigned.crt");
        List<String> sans = extractSans(certFile);
        assertTrue(sans.contains("192.168.1.100"), "SANs should include the IP from floci-az.base-url");
    }

    @Test
    void certificateWithDefaultConfigHasDefaultSans() throws Exception {
        new TlsConfigSource();

        Path certFile = tempDir.resolve("tls/floci-az-selfsigned.crt");
        assertTrue(Files.exists(certFile));

        List<String> sans = extractSans(certFile);
        assertTrue(sans.contains("localhost"));
        assertTrue(sans.contains("127.0.0.1"));
        assertTrue(sans.contains("0.0.0.0"));
        assertTrue(sans.contains("host.docker.internal"),
            "SANs should include 'host.docker.internal' so function containers can reach floci-az on the host");
        assertTrue(sans.contains("*.managedhsm.azure.net"),
            "SANs should include '*.managedhsm.azure.net' for Managed-HSM-flavored vault URLs");
        assertTrue(sans.contains("*.vault.localhost"),
            "SANs should include '*.vault.localhost', which '*.localhost' does not cover");
        assertTrue(sans.contains("*.managedhsm.localhost"),
            "SANs should include '*.managedhsm.localhost', which '*.localhost' does not cover");
        assertTrue(sans.contains("*.azurecr.io"),
            "SANs should include '*.azurecr.io' so registry clients trust {name}.azurecr.io");
        assertTrue(sans.contains("*.blob.core.windows.net"),
            "SANs should include '*.blob.core.windows.net' so storage clients trust {account}.blob.core.windows.net");
        assertTrue(sans.contains("*.dfs.core.windows.net"),
            "SANs should include '*.dfs.core.windows.net' so ADLS clients trust {account}.dfs.core.windows.net");
        assertTrue(sans.contains("*.queue.core.windows.net"),
            "SANs should include '*.queue.core.windows.net' so queue clients trust {account}.queue.core.windows.net");
        assertTrue(sans.contains("*.table.core.windows.net"),
            "SANs should include '*.table.core.windows.net' so table clients trust {account}.table.core.windows.net");
        assertTrue(sans.contains("*.azure-devices.net"),
            "SANs should include '*.azure-devices.net' so service clients trust {hub}.azure-devices.net");
        assertTrue(sans.contains("*.azure-devices.us"),
            "SANs should include '*.azure-devices.us' for hubs in the US Government cloud");
        assertTrue(sans.contains("*.azurewebsites.net"),
            "SANs should include '*.azurewebsites.net' so clients trust an App Service site's {site}.azurewebsites.net");
        assertTrue(sans.contains("*.azurewebsites.us"),
            "SANs should include '*.azurewebsites.us' for sites in the US Government cloud");
        assertTrue(sans.contains("*.azurewebsites.localhost"),
            "SANs should include '*.azurewebsites.localhost', which '*.localhost' does not cover");
        assertTrue(sans.contains("*.scm.azurewebsites.net"),
            "SANs should include '*.scm.azurewebsites.net' so clients trust a site's Kudu host");
        assertTrue(sans.contains("*.scm.azurewebsites.us"),
            "SANs should include '*.scm.azurewebsites.us' for Kudu hosts in the US Government cloud");
        assertEquals(25, sans.size(),
            "Default cert should have exactly 25 SANs (localhost, 127.0.0.1, 0.0.0.0, *.localhost, localhost.floci.io, *.localhost.floci.io, localhost.floci-az.io, *.localhost.floci-az.io, *.vault.azure.net, *.managedhsm.azure.net, *.vault.localhost, *.managedhsm.localhost, *.azurecr.io, *.blob.core.windows.net, *.dfs.core.windows.net, *.queue.core.windows.net, *.table.core.windows.net, *.azure-devices.net, *.azure-devices.us, *.azurewebsites.net, *.azurewebsites.us, *.scm.azurewebsites.net, *.scm.azurewebsites.us, *.azurewebsites.localhost, host.docker.internal)");
    }

    @Test
    void generatedCertificatePassesStrictHttpsHandshakeForStorageDataPlaneHosts() throws Exception {
        new TlsConfigSource();

        Path certFile = tempDir.resolve("tls/floci-az-selfsigned.crt");
        Path keyFile = tempDir.resolve("tls/floci-az-selfsigned.key");
        Path caFile = tempDir.resolve("tls/floci-az-selfsigned-ca.crt");

        String chainPem = Files.readString(certFile);
        String keyPem = Files.readString(keyFile);
        String caPem = Files.readString(caFile);

        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate ca = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(caPem.getBytes(StandardCharsets.UTF_8)));

        for (String suffix : List.of("blob.core.windows.net", "dfs.core.windows.net",
                "queue.core.windows.net", "table.core.windows.net")) {
            String host = "stsyncrettf10c56e." + suffix;
            assertTrue(CertificateGenerator.permits(ca, host),
                    "Generated CA should permit storage data-plane host " + host);
        }

        Collection<? extends Certificate> chain = cf.generateCertificates(
                new ByteArrayInputStream(chainPem.getBytes(StandardCharsets.UTF_8)));
        PrivateKey leafKey = CertificateGenerator.readAuthority(chainPem, keyPem).privateKey();

        char[] password = "changeit".toCharArray();
        KeyStore serverStore = KeyStore.getInstance(KeyStore.getDefaultType());
        serverStore.load(null, password);
        serverStore.setKeyEntry("server", leafKey, password, chain.toArray(new Certificate[0]));
        KeyManagerFactory kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        kmf.init(serverStore, password);
        SSLContext serverContext = SSLContext.getInstance("TLS");
        serverContext.init(kmf.getKeyManagers(), null, null);

        KeyStore trustStore = KeyStore.getInstance(KeyStore.getDefaultType());
        trustStore.load(null, password);
        trustStore.setCertificateEntry("floci-ca", ca);
        TrustManagerFactory tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        tmf.init(trustStore);
        SSLContext clientContext = SSLContext.getInstance("TLS");
        clientContext.init(null, tmf.getTrustManagers(), null);

        for (String hostname : List.of(
                "stsyncrettf10c56e.blob.core.windows.net",
                "stsyncrettf10c56e.queue.core.windows.net")) {
            SSLEngine client = clientContext.createSSLEngine(hostname, 443);
            client.setUseClientMode(true);
            SSLParameters params = client.getSSLParameters();
            params.setEndpointIdentificationAlgorithm("HTTPS");
            client.setSSLParameters(params);

            SSLEngine server = serverContext.createSSLEngine();
            server.setUseClientMode(false);

            runHandshake(client, server);

            assertTrue(client.getSession().isValid(), "TLS session should be valid for " + hostname);
            assertEquals(hostname, client.getSession().getPeerHost());
        }
    }

    @Test
    void certificateNamesTheDomainTheEmbeddedDnsAnswers() throws Exception {
        new TlsConfigSource();

        String domain = EmulatorNamesResolver.DEFAULT_SUFFIX;
        List<String> sans = extractSans(tempDir.resolve("tls/floci-az-selfsigned.crt"));
        assertTrue(sans.contains(domain), "SANs should name the embedded DNS domain " + domain);
        assertTrue(sans.contains("*." + domain), "SANs should cover every name under " + domain);

        X509Certificate ca = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(
                new ByteArrayInputStream(Files.readAllBytes(tempDir.resolve("tls/floci-az-selfsigned-ca.crt"))));
        assertTrue(CertificateGenerator.permits(ca, "*." + domain),
            "the CA's name constraints must allow it to issue for " + domain);
    }

    @Test
    void certificateStillNamesTheLegacyDomain() throws Exception {
        new TlsConfigSource();

        List<String> sans = extractSans(tempDir.resolve("tls/floci-az-selfsigned.crt"));
        assertTrue(sans.contains("localhost.floci-az.io"),
            "the previous release's domain stays in the certificate for one release");
        assertTrue(sans.contains("*.localhost.floci-az.io"));
    }

    @Test
    void certificateChainHasNonCaLeafSignedByCa() throws Exception {
        new TlsConfigSource();

        Path certFile = tempDir.resolve("tls/floci-az-selfsigned.crt");
        Path caFile   = tempDir.resolve("tls/floci-az-selfsigned-ca.crt");

        // The .crt file is a 2-certificate chain (leaf immediately followed by CA), so parse it
        // with generateCertificates (plural), not generateCertificate.
        String pem = Files.readString(certFile);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        Collection<? extends Certificate> parsed = cf.generateCertificates(
                new ByteArrayInputStream(pem.getBytes()));
        List<X509Certificate> certs = new ArrayList<>();
        for (Certificate c : parsed) {
            certs.add((X509Certificate) c);
        }
        assertEquals(2, certs.size(), "Cert file should contain a leaf+CA chain (2 certificates)");

        X509Certificate leaf = certs.get(0);
        X509Certificate ca   = certs.get(1);

        // Leaf must be a genuine end-entity certificate: strict path validators (e.g.
        // rustls-platform-verifier's CaUsedAsEndEntity check) reject a CA-flagged cert in the
        // leaf position.
        assertEquals(-1, leaf.getBasicConstraints(), "Leaf must not be a CA");
        assertNotEquals(leaf.getIssuerX500Principal(), leaf.getSubjectX500Principal(),
                "Leaf must not be self-signed (issuer != subject)");

        // Second certificate is the signing CA.
        assertTrue(ca.getBasicConstraints() >= 0, "CA must be a CA (getBasicConstraints() >= 0)");
        assertEquals(ca.getSubjectX500Principal(), leaf.getIssuerX500Principal(),
                "Leaf issuer should be the CA's subject");

        // The leaf really is signed by the CA's key.
        leaf.verify(ca.getPublicKey());

        // The standalone CA file matches what GET /_floci/tls-cert serves as the trust anchor.
        assertTrue(Files.exists(caFile), "Standalone CA file should be written alongside the chain");
        assertEquals(Files.readString(caFile), TlsConfigSource.currentCertPem,
                "GET /_floci/tls-cert should serve the CA certificate, not the leaf");
    }

    @Test
    void duplicateHostnamesAreDeduplicatedInCert() throws Exception {
        System.setProperty("floci-az.hostname", "myhost");
        System.setProperty("floci-az.base-url", "http://myhost:4577");

        new TlsConfigSource();

        Path certFile = tempDir.resolve("tls/floci-az-selfsigned.crt");
        List<String> sans = extractSans(certFile);
        long count = sans.stream().filter("myhost"::equals).count();
        assertEquals(1, count, "Duplicate hostnames must appear only once in the cert SANs");
    }

    @Test
    void metadataFileContainsCustomHostnames() throws Exception {
        System.setProperty("floci-az.hostname", "floci-az");
        System.setProperty("floci-az.base-url", "https://myhost:4577");

        new TlsConfigSource();

        Path metadataFile = tempDir.resolve("tls/floci-az-selfsigned.metadata.json");
        assertTrue(Files.exists(metadataFile), "Metadata file should be written after cert generation");

        String json = Files.readString(metadataFile);
        assertTrue(json.contains("floci-az"), "Metadata should contain 'floci-az'");
        assertTrue(json.contains("myhost"), "Metadata should contain 'myhost'");
        assertTrue(json.contains("localhost"), "Metadata should contain default 'localhost'");
    }

    private static void runHandshake(SSLEngine client, SSLEngine server) throws Exception {
        client.beginHandshake();
        server.beginHandshake();

        int packetSize = Math.max(client.getSession().getPacketBufferSize(), server.getSession().getPacketBufferSize());
        int appSize = Math.max(client.getSession().getApplicationBufferSize(), server.getSession().getApplicationBufferSize());

        ByteBuffer clientToServer = ByteBuffer.allocate(packetSize * 2);
        ByteBuffer serverToClient = ByteBuffer.allocate(packetSize * 2);
        ByteBuffer clientApp = ByteBuffer.allocate(appSize);
        ByteBuffer serverApp = ByteBuffer.allocate(appSize);
        ByteBuffer empty = ByteBuffer.allocate(0);

        for (int step = 0; step < 100; step++) {
            SSLEngineResult.HandshakeStatus clientStatus = client.getHandshakeStatus();
            SSLEngineResult.HandshakeStatus serverStatus = server.getHandshakeStatus();
            if (clientStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING
                    && serverStatus == SSLEngineResult.HandshakeStatus.NOT_HANDSHAKING) {
                return;
            }
            if (clientStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                runDelegatedTasks(client);
            } else if (serverStatus == SSLEngineResult.HandshakeStatus.NEED_TASK) {
                runDelegatedTasks(server);
            } else if (clientStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                client.wrap(empty, clientToServer);
            } else if (serverStatus == SSLEngineResult.HandshakeStatus.NEED_WRAP) {
                server.wrap(empty, serverToClient);
            } else if (clientStatus == SSLEngineResult.HandshakeStatus.NEED_UNWRAP
                    && serverToClient.position() > 0) {
                serverToClient.flip();
                client.unwrap(serverToClient, clientApp);
                serverToClient.compact();
            } else if (serverStatus == SSLEngineResult.HandshakeStatus.NEED_UNWRAP
                    && clientToServer.position() > 0) {
                clientToServer.flip();
                server.unwrap(clientToServer, serverApp);
                clientToServer.compact();
            } else {
                fail("TLS handshake stalled: client=" + clientStatus + ", server=" + serverStatus);
            }
        }
        fail("TLS handshake did not complete: client=" + client.getHandshakeStatus()
                + ", server=" + server.getHandshakeStatus());
    }

    private static void runDelegatedTasks(SSLEngine engine) {
        Runnable task;
        while ((task = engine.getDelegatedTask()) != null) {
            task.run();
        }
    }

    private List<String> extractSans(Path certFile) throws Exception {
        String pem = Files.readString(certFile);
        CertificateFactory cf = CertificateFactory.getInstance("X.509");
        X509Certificate cert = (X509Certificate) cf.generateCertificate(
                new ByteArrayInputStream(pem.getBytes()));
        Collection<List<?>> sans = cert.getSubjectAlternativeNames();
        if (sans == null) {
            return List.of();
        }
        return sans.stream()
                .filter(san -> san.size() >= 2)
                .map(san -> san.get(1).toString())
                .toList();
    }
}
