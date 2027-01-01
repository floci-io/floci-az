package io.floci.az.core.tls;

import io.floci.az.core.cloud.CloudCatalog;
import io.floci.az.core.cloud.CloudProfile;
import io.floci.az.core.cloud.CloudSuffix;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.DockerClientProducer;
import io.floci.core.config.PreCdiConfig;
import io.floci.core.dns.EmulatorNamesResolver;
import io.floci.core.json.CoreJackson;
import io.floci.core.tls.CertificateMetadata;
import io.smallrye.config.SmallRyeConfigBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.eclipse.microprofile.config.spi.ConfigSource;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URI;
import java.net.URISyntaxException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.Security;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * A MicroProfile {@link ConfigSource} that dynamically provides Quarkus TLS/SSL
 * configuration when {@code floci-az.tls.enabled=true}.
 *
 * <p>This runs <em>before</em> the Quarkus HTTP server starts, which is critical
 * because Quarkus reads {@code quarkus.http.ssl.*} properties during server
 * initialization. A CDI {@code @Startup} bean or {@code StartupEvent} observer
 * would be too late.
 *
 * <p>When TLS is enabled with self-signed mode, a certificate is generated using
 * {@link CertificateGenerator} and persisted under {@code {storage.persistent-path}/tls/}
 * for reuse across restarts, next to the CA that issued it and that CA's key. Clients trust the
 * CA, so the CA outlives the server certificate: a hostname change (via {@code floci-az.hostname}
 * or {@code floci-az.base-url}) or an expiring certificate gets a new server certificate from the
 * same CA. The CA carries name constraints, so its key can only sign for the names floci-az
 * serves. It is replaced, and must be trusted again, only when it cannot issue the next server
 * certificate: a new name falls outside its constraints, its key is missing or not its own, or it
 * expires first.
 *
 * <p>With {@code floci-az.tls.ca-cert-path} and {@code ca-key-path} set, the server certificate is
 * issued from that CA instead (mkcert's root, say), reissued at every start, and the CA itself is
 * the trust anchor. Its key is only read, never copied, and no constraints are added to it.
 *
 * <p>Both HTTP and HTTPS are served on the same public port via a
 * {@link TlsProxyServer} that detects the protocol from the first byte of each
 * incoming connection.
 *
 * <p>Shared code: other Floci emulators have their own copy. Replace this one when floci-core has it, see
 * <a href="https://github.com/floci-io/floci-core/issues/48">floci-core#48</a>.
 */
public class TlsConfigSource implements ConfigSource {

    /** The public cloud, whose hosts and data-plane suffixes the certificate names. */
    private static final CloudProfile PUBLIC_PROFILE = CloudCatalog.forNameOrPublic(CloudCatalog.PUBLIC_CLOUD);

    /**
     * Azure's public-cloud hosts a client that cannot be pointed at a custom cloud calls, served when
     * {@code floci-az.tls.public-hosts} is on. floci-az routes these by path, so only the certificate and DNS need them.
     */
    public static final List<String> PUBLIC_HOSTS = publicHosts(PUBLIC_PROFILE);

    /**
     * The public cloud's DNS suffix for {@code suffix}, without a leading dot: the data-plane names the
     * certificate carries and its CA may issue for. The bundled catalog settles every suffix asked for here.
     */
    private static String publicSuffix(CloudSuffix suffix) {
        return PUBLIC_PROFILE.suffix(suffix).orElseThrow(() ->
                new IllegalStateException("TLS: the cloud catalog names no " + suffix + " suffix for the public cloud"));
    }

    /**
     * Whether {@code floci-az.tls.public-hosts} is on. Like every TLS setting it is read from a system property or the
     * environment, as this source runs before the configuration files load; the embedded DNS asks here too, so the
     * certificate and DNS never disagree.
     */
    public static boolean publicHostsEnabled() {
        return Boolean.parseBoolean(resolveProperty("floci-az.tls.public-hosts", "false"));
    }

    /** The ARM and management, sign-in and Graph hosts of {@code cloud}, as the cloud catalog names them. */
    static List<String> publicHosts(CloudProfile cloud) {
        Set<String> hosts = new LinkedHashSet<>();
        hosts.add(URI.create(cloud.endpoints().resourceManager()).getHost());
        cloud.audiences().forEach(audience -> hosts.add(URI.create(audience).getHost()));
        hosts.addAll(cloud.endpoints().authorityHosts());
        hosts.add(URI.create(cloud.endpoints().microsoftGraph()).getHost());
        return List.copyOf(hosts);
    }

    private static final Logger LOG = Logger.getLogger(TlsConfigSource.class);

    static final String SELF_SIGNED_CERT_NAME     = "floci-az-selfsigned.crt";
    static final String SELF_SIGNED_CA_NAME       = "floci-az-selfsigned-ca.crt";
    static final String SELF_SIGNED_CA_KEY_NAME   = "floci-az-selfsigned-ca.key";
    static final String SELF_SIGNED_KEY_NAME      = "floci-az-selfsigned.key";
    static final String SELF_SIGNED_METADATA_NAME = "floci-az-selfsigned.metadata.json";
    /** The server certificate issued from a CA the user brings, and its key (floci-az's own, not the CA's). */
    static final String USER_CA_ISSUED_CERT_NAME = "floci-az-user-ca-issued.crt";
    static final String USER_CA_ISSUED_KEY_NAME  = "floci-az-user-ca-issued.key";
    private static final String TLS_DIR = "tls";

    /** A server certificate this close to expiry is reissued at startup. */
    static final Duration RENEW_BEFORE_EXPIRY = Duration.ofDays(30);

    /**
     * The DNS subtrees the self-signed CA may issue for besides the custom hostnames: every name
     * {@link #buildSanList} and the sidecar certificates carry, each covering its subdomains.
     */
    static final List<String> PERMITTED_DNS = permittedDns();

    /**
     * The wildcard domain the embedded DNS server answers ({@link EmulatorNamesResolver#DEFAULT_SUFFIX}), shared
     * by every Floci emulator. The certificate names it and every name under it.
     */
    static final String WILDCARD_DOMAIN = EmulatorNamesResolver.DEFAULT_SUFFIX;

    /**
     * The wildcard domain earlier releases put in the certificate. Still named, next to {@link #WILDCARD_DOMAIN},
     * so clients configured with it keep validating; drop it in the release after the switch.
     */
    static final String LEGACY_WILDCARD_DOMAIN = "localhost.floci-az.io";

    private static List<String> permittedDns() {
        List<String> dns = new ArrayList<>(List.of("localhost", WILDCARD_DOMAIN, "floci-az.io",
                publicSuffix(CloudSuffix.KEYVAULT), publicSuffix(CloudSuffix.MHSM), publicSuffix(CloudSuffix.ACR),
                publicSuffix(CloudSuffix.BLOB), publicSuffix(CloudSuffix.DFS),
                publicSuffix(CloudSuffix.QUEUE), publicSuffix(CloudSuffix.TABLE)));
        // A Redis cache and an IoT hub are named in their own cloud (ContainerStorageHelper.azureHostName, a hub's
        // hostName), so the CA covers every cloud's suffix the catalog settles for them.
        CloudCatalog.all().forEach(cloud -> cloud.suffix(CloudSuffix.REDIS).ifPresent(dns::add));
        iotHubSuffixes().forEach(dns::add);
        dns.add("host.docker.internal");
        return List.copyOf(dns);
    }

    /** Loopback, unspecified and private ranges: where floci-az and its sidecars can be reached. */
    static final List<String> PERMITTED_IP_RANGES = List.of("127.0.0.0/8", "::1/128", "0.0.0.0/32",
            "10.0.0.0/8", "172.16.0.0/12", "192.168.0.0/16");

    private static final ObjectMapper OBJECT_MAPPER = CoreJackson.jsonMapper();

    // Internal ports used when TLS proxy is active
    static final int HTTP_INTERNAL_PORT  = 4570;
    static final int HTTPS_INTERNAL_PORT = 4571;

    /** PEM content of the active TLS certificate, or {@code null} when TLS is disabled. */
    public static volatile String currentCertPem = null;

    private final Map<String, String> properties = new HashMap<>();

    public TlsConfigSource() {
        String enabled = resolveProperty("floci-az.tls.enabled", "false");
        if (!"true".equalsIgnoreCase(enabled)) {
            LOG.debug("TLS disabled — TlsConfigSource inactive");
            return;
        }

        // BouncyCastle may not be registered yet — this ConfigSource runs before CDI
        // (@Startup beans such as BouncyCastleInitializer). Register it up front so every
        // certificate operation below works, whichever branch is taken.
        ensureBouncyCastleRegistered();

        String certPath       = resolveProperty("floci-az.tls.cert-path", "");
        String keyPath        = resolveProperty("floci-az.tls.key-path", "");
        String caCertPath     = resolveProperty("floci-az.tls.ca-cert-path", "");
        String caKeyPath      = resolveProperty("floci-az.tls.ca-key-path", "");
        String selfSigned     = resolveProperty("floci-az.tls.self-signed", "true");
        String persistentPath = resolveProperty("floci-az.storage.persistent-path", "./data");

        // The PEM served at GET /_floci/tls-cert (the client trust anchor): the generated CA in
        // self-signed mode, the user's CA, or the user-provided cert file itself.
        String anchorPath = null;

        if (!certPath.isBlank() && !keyPath.isBlank()) {
            validateFileExists(certPath, "TLS certificate");
            validateFileExists(keyPath, "TLS private key");
            anchorPath = certPath;
            LOG.infov("TLS: using user-provided certificate: {0}", certPath);
            if (!caCertPath.isBlank() || !caKeyPath.isBlank()) {
                LOG.warnv("TLS: FLOCI_AZ_TLS_CERT_PATH is set, so the CA in FLOCI_AZ_TLS_CA_CERT_PATH ({0}) is ignored",
                        caCertPath);
            }
        } else if (!caCertPath.isBlank() || !caKeyPath.isBlank()) {
            Path tlsDir = selfSignedDir(persistentPath);
            Path certFile = tlsDir.resolve(USER_CA_ISSUED_CERT_NAME);
            Path keyFile = tlsDir.resolve(USER_CA_ISSUED_KEY_NAME);
            CertificateGenerator.CertificateAuthority authority = userAuthority(caCertPath, caKeyPath);
            List<String> sans = buildSanList(extractCustomHostnames());
            issueFromUserCa(tlsDir, certFile, keyFile, authority, sans);
            LOG.infov("TLS: issued the server certificate from your CA {0}", caCertPath);
            certPath = certFile.toAbsolutePath().toString();
            keyPath = keyFile.toAbsolutePath().toString();
            anchorPath = caCertPath;
        } else if ("true".equalsIgnoreCase(selfSigned)) {
            Path tlsDir   = selfSignedDir(persistentPath);
            Path certFile = tlsDir.resolve(SELF_SIGNED_CERT_NAME);
            Path caFile   = tlsDir.resolve(SELF_SIGNED_CA_NAME);
            Path keyFile  = tlsDir.resolve(SELF_SIGNED_KEY_NAME);

            List<String> customHostnames = extractCustomHostnames();
            List<String> allSans = buildSanList(customHostnames);
            List<String> requiredNames = requiredNames(allSans);
            Path caKeyFile = tlsDir.resolve(SELF_SIGNED_CA_KEY_NAME);

            // A CA written by an older floci-az has no key next to it: it cannot issue, but clients
            // may trust it, so its certificate is kept until it has to be replaced anyway. PostgreSQL
            // servers with TLS need a certificate with their own name, which only a CA with a key issues.
            boolean keylessCa = Files.exists(caFile) && !Files.exists(caKeyFile) && !postgresTlsEnabled();
            Optional<CertificateGenerator.CertificateAuthority> authority = keylessCa
                    ? Optional.empty() : reusableAuthority(caFile, caKeyFile, requiredNames);

            if (Files.exists(certFile) && Files.exists(keyFile) && Files.exists(caFile)
                    && (keylessCa || authority.isPresent())
                    && !hostnameConfigChanged(tlsDir, allSans) && !expiresSoon(certFile)) {
                LOG.infov("TLS: reusing existing self-signed certificate: {0}", certFile);
            } else {
                generateSelfSignedCert(tlsDir, certFile, caFile, keyFile, allSans,
                        authority, permittedNames(requiredNames));
            }

            certPath = certFile.toAbsolutePath().toString();
            keyPath  = keyFile.toAbsolutePath().toString();
            anchorPath = caFile.toAbsolutePath().toString();
        } else {
            throw new IllegalStateException(
                    "TLS enabled but no certificate provided and self-signed generation disabled. "
                            + "Set FLOCI_AZ_TLS_CERT_PATH + FLOCI_AZ_TLS_KEY_PATH, FLOCI_AZ_TLS_CA_CERT_PATH + "
                            + "FLOCI_AZ_TLS_CA_KEY_PATH, or enable FLOCI_AZ_TLS_SELF_SIGNED.");
        }

        properties.put("quarkus.http.ssl.certificate.files", toConfigPath(certPath));
        properties.put("quarkus.http.ssl.certificate.key-files", toConfigPath(keyPath));
        // When TLS is enabled, Quarkus HTTP and HTTPS run on internal ports.
        // TlsProxyServer listens on the public floci-az port and routes by protocol.
        properties.put("quarkus.http.insecure-requests", "enabled");
        properties.put("quarkus.http.host", "127.0.0.1");
        // The loopback bind above makes Quarkus auto-install HostValidationFilter, which
        // 400s every Host header outside {localhost,127.0.0.1,[::1]} — including this
        // emulator's own {account}.vault.azure.net host routing. Opt out explicitly.
        properties.put("quarkus.http.host-validation.require-localhost", "false");
        properties.put("quarkus.http.port", String.valueOf(HTTP_INTERNAL_PORT));
        properties.put("quarkus.http.ssl-port", String.valueOf(HTTPS_INTERNAL_PORT));

        try {
            currentCertPem = Files.readString(Path.of(anchorPath));
        } catch (IOException e) {
            LOG.warnv("TLS: could not read cert PEM for /_floci/tls-cert endpoint: {0}", e.getMessage());
        }

        LOG.infov("TLS: HTTPS enabled — proxy will listen on port {0} (HTTP+HTTPS), cert={1}",
                resolveProperty("floci-az.port", "4577"), certPath);
    }

    /** Where the self-signed certificate, its CA and their keys are kept. */
    static Path selfSignedDir(String persistentPath) {
        return Path.of(persistentPath, TLS_DIR);
    }

    @Override
    public int getOrdinal() {
        // Higher than application.yml (250) so TLS properties take precedence
        return 300;
    }

    @Override
    public Set<String> getPropertyNames() {
        return properties.keySet();
    }

    @Override
    public String getValue(String propertyName) {
        return properties.get(propertyName);
    }

    @Override
    public String getName() {
        return "FlociAzTlsConfigSource";
    }

    /**
     * Converts a filesystem path to a form that survives config processing.
     *
     * <p>SmallRye Config treats backslashes in property values as escape
     * characters, so a Windows path such as {@code D:\data\tls\cert.crt}
     * reaches the Quarkus HTTP server as {@code D:datatlscert.crt} and TLS
     * startup fails with {@code NoSuchFileException}. The Windows file APIs
     * accept forward slashes, so the separators are swapped. On platforms
     * whose separator is {@code /} a backslash is a legal filename character,
     * so the path is left untouched.</p>
     */
    static String toConfigPath(String path) {
        return toConfigPath(path, File.separatorChar);
    }

    static String toConfigPath(String path, char separatorChar) {
        return separatorChar == '\\' ? path.replace('\\', '/') : path;
    }

    /**
     * Resolves a {@code floci-az.*} key before CDI starts: system property, then environment variable, then a legacy
     * key floci-az still accepts for it ({@link PreCdiConfig}). A blank value counts as unset.
     */
    static String resolveProperty(String key, String defaultValue) {
        PreCdiConfig config = PreCdiConfig.current();
        return config.get(key.substring(config.name("").length()), defaultValue);
    }

    /** Every cloud's IoT Hub suffix the catalog settles, public first. */
    private static List<String> iotHubSuffixes() {
        return suffixes(CloudSuffix.IOTHUB);
    }

    /** Every cloud's {@code suffix} the catalog settles, public first. */
    private static List<String> suffixes(CloudSuffix suffix) {
        return CloudCatalog.all().stream()
                .flatMap(cloud -> cloud.suffix(suffix).stream())
                .distinct()
                .toList();
    }

    private static List<String> buildSanList(List<String> customHostnames) {
        List<String> all = new ArrayList<>();
        // host.docker.internal: how function containers reach floci-az when it runs on the host
        // (not in a container).
        all.addAll(List.of("localhost", "127.0.0.1", "0.0.0.0", "*.localhost",
                WILDCARD_DOMAIN, "*." + WILDCARD_DOMAIN,
                LEGACY_WILDCARD_DOMAIN, "*." + LEGACY_WILDCARD_DOMAIN,
                "*." + publicSuffix(CloudSuffix.KEYVAULT), "*." + publicSuffix(CloudSuffix.MHSM),
                "*." + publicSuffix(CloudSuffix.ACR),
                "*." + publicSuffix(CloudSuffix.BLOB), "*." + publicSuffix(CloudSuffix.DFS),
                "*." + publicSuffix(CloudSuffix.QUEUE), "*." + publicSuffix(CloudSuffix.TABLE)));
        // {account}.vault.localhost is one label deeper than *.localhost, and the Key Vault SDKs only call HTTPS.
        all.addAll(List.of("*.vault.localhost", "*.managedhsm.localhost"));
        // A hub's service API answers on the hostName its own cloud gives it.
        iotHubSuffixes().forEach(suffix -> all.add("*." + suffix));
        // An App Service site answers on its own cloud's defaultHostName, and on {site}.azurewebsites.localhost,
        // which *.localhost does not cover: a wildcard matches one label. Its Kudu host, {site}.scm.{suffix}, is one
        // label deeper, so it needs a wildcard of its own. Clients find that host in the site's hostNameSslStates,
        // which name it under the cloud's suffix only.
        suffixes(CloudSuffix.WEB).forEach(suffix -> all.add("*." + suffix));
        suffixes(CloudSuffix.WEB).forEach(suffix -> all.add("*.scm." + suffix));
        all.add("*.azurewebsites.localhost");
        all.add("host.docker.internal");
        all.addAll(customHostnames);
        return all;
    }

    private List<String> extractCustomHostnames() {
        Set<String> hostnames = new LinkedHashSet<>();

        if (publicHostsEnabled()) {
            hostnames.addAll(PUBLIC_HOSTS);
            LOG.warnv("TLS: floci-az.tls.public-hosts is on: the certificate names Azure's own hosts {0}. Trust its CA "
                + "only where clients should reach floci-az instead of Azure.", PUBLIC_HOSTS);
        }

        String hostname = resolveProperty("floci-az.hostname", "");
        if (!hostname.isBlank() && !isDefaultHostname(hostname)) {
            hostnames.add(hostname);
            LOG.debugv("TLS: extracted hostname from floci-az.hostname: {0}", hostname);
        }

        String baseUrl = resolveProperty("floci-az.base-url", "http://localhost:4577");
        try {
            URI uri = new URI(baseUrl);
            String host = uri.getHost();
            if (host != null && !isDefaultHostname(host)) {
                hostnames.add(host);
                LOG.debugv("TLS: extracted hostname from floci-az.base-url: {0}", host);
            }
        } catch (URISyntaxException e) {
            LOG.warnv("TLS: failed to parse base URL for hostname extraction: {0}", baseUrl);
        }

        List<String> result = new ArrayList<>(hostnames);
        if (!result.isEmpty()) {
            LOG.infov("TLS: detected custom hostnames: {0}", result);
        }
        return result;
    }

    private boolean isDefaultHostname(String hostname) {
        return hostname.equals("localhost")
                || hostname.equals("127.0.0.1")
                || hostname.equals("0.0.0.0");
    }

    private static void ensureBouncyCastleRegistered() {
        if (Security.getProvider(BouncyCastleProvider.PROVIDER_NAME) == null) {
            Security.addProvider(new BouncyCastleProvider());
        }
    }

    private void generateSelfSignedCert(Path tlsDir, Path certFile, Path caFile, Path keyFile, List<String> sans,
                                        Optional<CertificateGenerator.CertificateAuthority> existing,
                                        CertificateGenerator.PermittedNames permitted) {
        try {
            Files.createDirectories(tlsDir);
            ensureBouncyCastleRegistered();

            CertificateGenerator generator = new CertificateGenerator();
            boolean replacing = Files.exists(caFile);
            CertificateGenerator.CertificateAuthority authority =
                    existing.orElseGet(() -> generator.generateAuthority(permitted));
            CertificateGenerator.GeneratedCertificate generated = generator.issue(authority, sans);

            // certFile holds the leaf+CA chain (same filename as before); caFile holds the CA alone.
            Files.writeString(certFile, generated.chainPem());
            Files.writeString(keyFile, generated.privateKeyPem());
            if (existing.isEmpty()) {
                Files.writeString(caFile, generated.caPem());
                // Kept so later server certificates, and those of sidecars serving TLS (Redis), chain
                // to the CA clients already trust. The name constraints bound what it can sign.
                writeOwnerOnly(tlsDir.resolve(SELF_SIGNED_CA_KEY_NAME), CertificateGenerator.privateKeyPem(authority));
                if (replacing) {
                    LOG.warnv("TLS: generated a new self-signed CA in {0}; clients that trusted the previous one "
                            + "must download it from GET /_floci/tls-cert and trust it again", caFile);
                } else {
                    LOG.infov("TLS: generated a self-signed CA in {0}; clients trust it from GET /_floci/tls-cert",
                            caFile);
                }
            }

            LOG.infov("TLS: issued self-signed certificate {0}", certFile);
            persistMetadata(tlsDir, sans);
        } catch (IOException | JacksonException e) {
            throw new IllegalStateException("Failed to write self-signed TLS certificate", e);
        }
    }

    /**
     * The CA the user brings, read and checked up front: a CA that cannot issue a certificate clients
     * accept is a configuration error, so startup fails with what to fix rather than serving one.
     */
    static CertificateGenerator.CertificateAuthority userAuthority(String caCertPath, String caKeyPath) {
        if (caCertPath.isBlank() || caKeyPath.isBlank()) {
            throw new IllegalStateException("TLS: set both FLOCI_AZ_TLS_CA_CERT_PATH and FLOCI_AZ_TLS_CA_KEY_PATH "
                    + "to issue the server certificate from your CA (only one is set)");
        }
        validateFileExists(caCertPath, "TLS CA certificate");
        validateFileExists(caKeyPath, "TLS CA private key");
        CertificateGenerator.CertificateAuthority authority;
        try {
            authority = CertificateGenerator.readAuthority(Files.readString(Path.of(caCertPath)),
                    Files.readString(Path.of(caKeyPath)));
        } catch (IOException | IllegalStateException e) {
            throw new IllegalStateException("TLS: could not read the CA in " + caCertPath + " and " + caKeyPath
                    + ": " + e.getMessage(), e);
        }
        X509Certificate ca = authority.certificate();
        if (ca.getBasicConstraints() < 0) {
            throw new IllegalStateException("TLS: " + caCertPath + " is not a CA certificate (no CA basic "
                    + "constraint); point FLOCI_AZ_TLS_CA_CERT_PATH at the root, such as mkcert's rootCA.pem");
        }
        if (!authority.keyMatchesCertificate()) {
            throw new IllegalStateException("TLS: " + caKeyPath + " is not the private key of " + caCertPath);
        }
        if (ca.getNotAfter().toInstant().isBefore(Instant.now())) {
            throw new IllegalStateException("TLS: the CA in " + caCertPath + " expired on "
                    + ca.getNotAfter().toInstant());
        }
        return authority;
    }

    /** Issues the server certificate from the user's CA; a name its own constraints exclude is only warned about. */
    private static void issueFromUserCa(Path tlsDir, Path certFile, Path keyFile,
                                        CertificateGenerator.CertificateAuthority authority, List<String> sans) {
        List<String> outside = sans.stream()
                .filter(san -> !CertificateGenerator.permits(authority.certificate(), san))
                .toList();
        if (!outside.isEmpty()) {
            LOG.warnv("TLS: your CA''s name constraints exclude {0}; clients that enforce them reject the "
                    + "certificate for those names", outside);
        }
        try {
            Files.createDirectories(tlsDir);
            CertificateGenerator.GeneratedCertificate generated = new CertificateGenerator().issue(authority, sans);
            Files.writeString(certFile, generated.chainPem());
            writeOwnerOnly(keyFile, generated.privateKeyPem());
        } catch (IOException e) {
            throw new IllegalStateException("Failed to write the TLS certificate issued from your CA", e);
        }
    }

    /**
     * The CA on disk, when it can issue the next server certificate: its key is there and belongs to
     * it, it carries name constraints that admit every required name and no name floci-az no longer
     * serves, and it outlives a new leaf.
     * Anything else means a new CA, which clients have to trust again; the reason is logged.
     */
    private static Optional<CertificateGenerator.CertificateAuthority> reusableAuthority(
            Path caFile, Path caKeyFile, List<String> requiredNames) {
        if (!Files.isReadable(caFile) || !Files.isReadable(caKeyFile)) {
            return Optional.empty();
        }
        CertificateGenerator.CertificateAuthority authority;
        try {
            authority = CertificateGenerator.readAuthority(Files.readString(caFile), Files.readString(caKeyFile));
        } catch (IOException | IllegalStateException e) {
            LOG.warnv("TLS: could not read the CA in {0} ({1}), so it is replaced", caFile, e.getMessage());
            return Optional.empty();
        }
        X509Certificate ca = authority.certificate();
        if (!authority.keyMatchesCertificate()) {
            LOG.warnv("TLS: {0} is not the key of {1}, so the CA is replaced", caKeyFile, caFile);
            return Optional.empty();
        }
        if (!CertificateGenerator.hasNameConstraints(ca)) {
            LOG.infov("TLS: the CA in {0} has no name constraints, so it is replaced by one that has", caFile);
            return Optional.empty();
        }
        List<String> outside = requiredNames.stream().filter(name -> !CertificateGenerator.permits(ca, name)).toList();
        if (!outside.isEmpty()) {
            LOG.infov("TLS: the CA in {0} may not issue for {1}, so it is replaced", caFile, outside);
            return Optional.empty();
        }
        List<String> beyond = CertificateGenerator.subtreesBeyond(ca, permittedNames(requiredNames));
        if (!beyond.isEmpty()) {
            LOG.infov("TLS: the CA in {0} may also issue for {1}, which floci-az no longer serves, so it is replaced",
                    caFile, beyond);
            return Optional.empty();
        }
        if (ca.getNotAfter().toInstant().isBefore(Instant.now().plus(CertificateGenerator.LEAF_VALIDITY))) {
            LOG.infov("TLS: the CA in {0} expires before a new certificate would, so it is replaced", caFile);
            return Optional.empty();
        }
        return Optional.of(authority);
    }

    /** Whether the server certificate (the first one in {@code certFile}) is due for renewal, or unreadable. */
    private static boolean expiresSoon(Path certFile) {
        try (ByteArrayInputStream in = new ByteArrayInputStream(Files.readAllBytes(certFile))) {
            X509Certificate leaf = (X509Certificate) CertificateFactory.getInstance("X.509").generateCertificate(in);
            if (leaf.getNotAfter().toInstant().isBefore(Instant.now().plus(RENEW_BEFORE_EXPIRY))) {
                LOG.infov("TLS: {0} expires on {1}, so it is reissued", certFile, leaf.getNotAfter().toInstant());
                return true;
            }
            return false;
        } catch (IOException | CertificateException e) {
            LOG.warnv("TLS: could not read {0} ({1}), so it is reissued", certFile, e.getMessage());
            return true;
        }
    }

    /**
     * Every name a certificate under the CA carries: the server SANs, the Docker host when it is a name and, with
     * PostgreSQL TLS on, each cloud's PostgreSQL suffix. With it off the CA must not vouch for those names, so
     * turning the option on or off replaces the CA.
     */
    private static List<String> requiredNames(List<String> sans) {
        Set<String> names = new LinkedHashSet<>(sans);
        String dockerHost = ContainerLifecycleManager.daemonHostname(DockerClientProducer.resolveEffectiveDockerHost(
                resolveProperty("floci-az.docker.docker-host", "unix:///var/run/docker.sock"),
                System.getenv("DOCKER_HOST")));
        names.add(CertificateGenerator.bareAddress(dockerHost));
        if (postgresTlsEnabled()) {
            names.addAll(suffixes(CloudSuffix.POSTGRES));
        }
        return new ArrayList<>(names);
    }

    /** Converted as the config mapping does, which takes {@code on}, {@code yes} and {@code 1} for true as well. */
    private static boolean postgresTlsEnabled() {
        String value = resolveProperty("floci-az.services.postgres.tls-enabled", "false");
        return Boolean.TRUE.equals(
                new SmallRyeConfigBuilder().build().requireConverter(Boolean.class).convert(value));
    }

    /** The fixed subtrees plus each required name they do not already cover, as its own subtree or /32 (/128). */
    static CertificateGenerator.PermittedNames permittedNames(List<String> requiredNames) {
        List<String> dns = new ArrayList<>(PERMITTED_DNS);
        List<String> ips = new ArrayList<>(PERMITTED_IP_RANGES);
        for (String name : requiredNames) {
            if (!CertificateGenerator.isIpAddress(name)) {
                String subtree = name.startsWith("*.") ? name.substring(2) : name;
                if (dns.stream().noneMatch(base -> subtree.equals(base) || subtree.endsWith("." + base))) {
                    dns.add(subtree);
                }
            } else {
                String address = CertificateGenerator.bareAddress(name);
                if (PERMITTED_IP_RANGES.stream().noneMatch(range -> CertificateGenerator.ipInRange(address, range))) {
                    ips.add(address + (address.contains(":") ? "/128" : "/32"));
                }
            }
        }
        return new CertificateGenerator.PermittedNames(dns, ips);
    }

    /** Writes a secret so that it never exists with wider permissions than its owner's. */
    private static void writeOwnerOnly(Path file, String content) throws IOException {
        Files.deleteIfExists(file);
        try {
            // Created empty and already restricted: writing first and restricting after would leave
            // the key readable under the default permissions in between.
            Files.createFile(file, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (UnsupportedOperationException e) {
            LOG.debugv("TLS: {0} keeps the default permissions on this file system", file);
        }
        Files.writeString(file, content);
    }

    private void persistMetadata(Path tlsDir, List<String> hostnames) {
        Path metadataFile = tlsDir.resolve(SELF_SIGNED_METADATA_NAME);
        try {
            String version = System.getenv("FLOCI_AZ_VERSION");
            if (version == null || version.isBlank()) {
                version = "dev";
            }
            CertificateMetadata metadata = CertificateMetadata.create(hostnames, version);
            String json = OBJECT_MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(metadata);
            Files.writeString(metadataFile, json);
            LOG.debugv("TLS: persisted certificate metadata: {0}", metadataFile);
        } catch (JacksonException | IOException e) {
            LOG.warnv("TLS: failed to write certificate metadata (will regenerate on next restart): {0}", e.getMessage());
        }
    }

    private boolean hostnameConfigChanged(Path tlsDir, List<String> currentSans) {
        Path metadataFile = tlsDir.resolve(SELF_SIGNED_METADATA_NAME);
        if (!Files.exists(metadataFile)) {
            LOG.infov("TLS: metadata file missing, regenerating certificate");
            return true;
        }
        try {
            String json = Files.readString(metadataFile);
            CertificateMetadata metadata = OBJECT_MAPPER.readValue(json, CertificateMetadata.class);
            List<String> previousSans = metadata.getHostnames();
            if (previousSans == null) {
                LOG.warnv("TLS: metadata file has no hostnames field, regenerating certificate");
                return true;
            }
            if (!new LinkedHashSet<>(previousSans).equals(new LinkedHashSet<>(currentSans))) {
                LOG.infov("TLS: hostname configuration changed, regenerating certificate");
                return true;
            }
            LOG.debugv("TLS: hostname configuration unchanged, reusing certificate");
            return false;
        } catch (JacksonException | IOException e) {
            LOG.warnv("TLS: failed to read metadata file (will regenerate certificate): {0}", e.getMessage());
            return true;
        }
    }

    private static void validateFileExists(String path, String description) {
        if (!Files.isReadable(Path.of(path))) {
            throw new IllegalStateException(
                    description + " file not found or not readable: " + path);
        }
    }
}
