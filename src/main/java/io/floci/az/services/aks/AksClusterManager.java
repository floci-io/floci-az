package io.floci.az.services.aks;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.async.ResultCallback;
import com.github.dockerjava.api.command.ExecCreateCmdResponse;
import com.github.dockerjava.api.model.Frame;
import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import io.floci.az.core.docker.PortAllocator;
import io.floci.az.services.aks.AksModels.ManagedCluster;
import io.floci.core.docker.ContainerDetector;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;
import java.net.HttpURLConnection;
import java.net.MalformedURLException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * Manages the Docker lifecycle of k3s containers backing AKS clusters.
 * Not used when {@code floci-az.services.aks.mocked=true}.
 */
@ApplicationScoped
public class AksClusterManager {

    private static final Logger LOG = Logger.getLogger(AksClusterManager.class);
    private static final int K3S_API_SERVER_PORT = 6443;
    private static final String K3S_KUBECONFIG = "/etc/rancher/k3s/k3s.yaml";
    /** One thread polls every cluster, so a slow answer from one must not hold the others back. */
    private static final Duration READINESS_EXEC_WAIT = Duration.ofSeconds(5);

    private static final String SIGNING_KEY = "/etc/floci/aks-oidc.pem";
    @Inject AksOidcKeyProvider oidcKeys;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final ContainerDetector containerDetector;
    private final PortAllocator portAllocator;
    private final EmulatorConfig config;

    // Host port each running container was given by the allocator, keyed by container id, so it
    // goes back to the pool when the container is removed. Without it the range drains over the
    // process lifetime.
    private final Map<String, Integer> hostPorts = new ConcurrentHashMap<>();

    @Inject
    public AksClusterManager(ContainerBuilder containerBuilder,
                              ContainerLifecycleManager lifecycleManager,
                              ContainerDetector containerDetector,
                              PortAllocator portAllocator,
                              EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.containerDetector = containerDetector;
        this.portAllocator = portAllocator;
        this.config = config;
    }

    /**
     * Starts a k3s container for the given cluster. Sets containerId and endpoint on the cluster.
     * Status remains "Creating" until {@link #isReady} returns true and {@link #finalizeCluster} is called.
     */
    public void startCluster(ManagedCluster cluster) {
        String image = config.services().aks().defaultImage();
        String containerName = containerName(cluster);

        LOG.infov("Starting k3s container for AKS cluster: {0} using image {1}", cluster.getName(), image);

        releaseHostPort(cluster.getContainerId());
        int hostPort = portAllocator.allocate(
                config.services().aks().apiServerBasePort(),
                config.services().aks().apiServerMaxPort());

        // Named volume for k3s data — prevents macOS APFS chmod(EINVAL) that crashes kine.
        // Created explicitly (not implicitly by the mount) so it carries the emulator labels.
        String volumeName = containerName;
        boolean volumeCreatedByThisStart = false;
        ContainerLifecycleManager.ContainerInfo info;
        try {
            // Everything after the allocation runs inside this block, so a failure in the
            // stale-container cleanup or the volume setup also gives the port back.
            lifecycleManager.removeIfExists(containerName);
            volumeCreatedByThisStart = !lifecycleManager.volumeExists(volumeName);
            lifecycleManager.ensureVolume(volumeName);
            ContainerSpec spec = containerBuilder.newContainer(image)
                    .withName(containerName)
                    .withLabels(ContainerStorageHelper.resourceIdentityLabels("aks", cluster.getName(),
                            cluster.getSubscriptionId(), cluster.getResourceGroup(), cluster.getLocation()))
                    .withCmd(k3sServerArgs(containerName, cluster.issuerUrl()))
                    .withEnv("K3S_KUBECONFIG_MODE", "644")
                    .withPortBinding(K3S_API_SERVER_PORT, hostPort)
                    .withNamedVolume(volumeName, "/var/lib/rancher/k3s")
                    .withDockerNetwork(config.docker().network())
                    .withPrivileged(true)
                    .withLogRotation()
                    .build();
            if (cluster.issuerUrl() == null) {
                info = lifecycleManager.createAndStart(spec);
            } else {
                String id = lifecycleManager.create(spec);
                lifecycleManager.copyFileToContainer(id, oidcKeys.pem(), SIGNING_KEY);
                info = lifecycleManager.startCreated(id, spec);
            }
        } catch (RuntimeException e) {
            // Dispose whatever this start managed to create. The container is removed first:
            // a container that started but failed post-start inspection would otherwise keep
            // running and pin the volume. The volume is only removed when THIS start created
            // it — a pre-existing one may hold a previous cluster's k3s state and must
            // survive a transient start failure. The port is released even if that cleanup
            // fails, and a cleanup failure never hides the original cause.
            try {
                lifecycleManager.removeIfExists(containerName);
                if (volumeCreatedByThisStart) {
                    lifecycleManager.removeVolume(volumeName);
                }
            } catch (RuntimeException cleanupFailure) {
                e.addSuppressed(cleanupFailure);
            } finally {
                portAllocator.release(hostPort);
            }
            throw e;
        }
        hostPorts.put(info.containerId(), hostPort);
        cluster.setContainerId(info.containerId());

        if (lifecycleManager.publishedEndpoints()) {
            cluster.setEndpoint("https://" + lifecycleManager.daemonHost() + ":" + hostPort);
            // floci-az reaches the API server where getEndpoint says: the published address, or the container network
            // when floci-az runs in a container against a local Docker socket.
            ContainerLifecycleManager.EndpointInfo ep = info.getEndpoint(K3S_API_SERVER_PORT);
            cluster.setInternalEndpoint(lifecycleManager.connectsAtPublishedPorts() || ep == null
                    ? cluster.getEndpoint()
                    : "https://" + ep.host() + ":" + ep.port());
        } else if (containerDetector.isRunningInContainer()) {
            cluster.setEndpoint("https://" + containerName + ":" + K3S_API_SERVER_PORT);
            ContainerLifecycleManager.EndpointInfo ep = info.getEndpoint(K3S_API_SERVER_PORT);
            cluster.setInternalEndpoint(ep != null
                    ? "https://" + ep.host() + ":" + ep.port()
                    : cluster.getEndpoint());
        } else {
            cluster.setEndpoint("https://localhost:" + hostPort);
            cluster.setInternalEndpoint(cluster.getEndpoint());
        }

        // FQDN reflects the actual API server endpoint for kubectl to use
        cluster.setFqdn(cluster.getEndpoint().replace("https://", ""));

        LOG.infov("k3s container {0} started for cluster {1} on port {2} (internal: {3})",
                info.containerId(), cluster.getName(), hostPort, cluster.getInternalEndpoint());
    }

    /**
     * Whether the cluster takes workloads: k3s answers /livez, and its controllers have created the default service
     * account, and with it the default namespace. They run after /livez first answers.
     */
    public boolean isReady(ManagedCluster cluster) {
        String endpoint = cluster.getInternalEndpoint() != null
                ? cluster.getInternalEndpoint()
                : cluster.getEndpoint();
        if (endpoint == null || cluster.getContainerId() == null) {
            return false;
        }
        String livezUrl = endpoint + "/livez";
        try {
            HttpURLConnection conn = (HttpURLConnection) URI.create(livezUrl).toURL().openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(2000);
            if (conn instanceof HttpsURLConnection https) {
                disableSslVerification(https);
            }
            int code = conn.getResponseCode();
            return (code == 200 || code == 401 || code == 403) && hasDefaultServiceAccount(cluster.getContainerId());
        } catch (MalformedURLException e) {
            // Not "still starting": the probe itself cannot run, so the cluster would stay Creating forever.
            LOG.warnv("Cannot probe {0} for AKS cluster {1}: {2}", livezUrl, cluster.getName(), e.getMessage());
            return false;
        } catch (Exception e) {
            LOG.debugv("AKS cluster {0} not ready at {1}: {2}", cluster.getName(), livezUrl, e.toString());
            return false;
        }
    }

    private boolean hasDefaultServiceAccount(String containerId) {
        return lifecycleManager.execInContainerWithin(READINESS_EXEC_WAIT, containerId,
                "kubectl", "--kubeconfig", K3S_KUBECONFIG, "--request-timeout=2s",
                "get", "serviceaccount", "default", "--namespace", "default").exitCode() == 0;
    }

    /**
     * Extracts the kubeconfig from the running k3s container,
     * storing it base64-encoded on the cluster and updating the CA data.
     */
    public void finalizeCluster(ManagedCluster cluster) {
        String containerId = cluster.getContainerId();
        if (containerId == null) {
            return;
        }
        try {
            String kubeconfigYaml = execInContainer(containerId,
                    new String[]{"cat", K3S_KUBECONFIG});

            // Rewrite the server URL to the public endpoint
            String publicEndpoint = cluster.getEndpoint();
            String rewritten = kubeconfigYaml.replaceAll(
                    "server: https://[^\\n]+",
                    "server: " + publicEndpoint);

            cluster.setKubeconfig(Base64.getEncoder().encodeToString(
                    rewritten.getBytes(StandardCharsets.UTF_8)));

            String caData = extractYamlField(kubeconfigYaml, "certificate-authority-data");
            if (caData != null) {
                cluster.setCaData(caData.trim());
            }

            LOG.infov("Finalized AKS cluster {0} with kubeconfig and CA data", cluster.getName());
        } catch (Exception e) {
            LOG.warnv("Could not extract kubeconfig for cluster {0}: {1}",
                    cluster.getName(), e.getMessage());
        }
    }

    /**
     * Stops and removes the k3s container for the given cluster at emulator shutdown, unless
     * {@code keepRunningOnShutdown} asks to leave it running. An explicit delete uses {@link #removeCluster}.
     */
    public void stopCluster(ManagedCluster cluster) {
        if (cluster.getContainerId() == null) {
            return;
        }
        if (config.services().aks().keepRunningOnShutdown()) {
            LOG.infov("Leaving k3s container for AKS cluster {0} running", cluster.getName());
            return;
        }
        removeCluster(cluster);
    }

    /**
     * Stops and removes the k3s container and its data volume whatever {@code keepRunningOnShutdown} says. For a record
     * that is being dropped for good, whose container nothing could reach again once the record is gone.
     */
    public void removeCluster(ManagedCluster cluster) {
        if (cluster.getContainerId() == null) {
            return;
        }
        lifecycleManager.stopAndRemove(cluster.getContainerId(), null);
        lifecycleManager.removeVolume(containerName(cluster));
        releaseHostPort(cluster.getContainerId());
        LOG.infov("Stopped k3s container for AKS cluster {0}", cluster.getName());
    }

    private void releaseHostPort(String containerId) {
        if (containerId == null) {
            return;
        }
        Integer hostPort = hostPorts.remove(containerId);
        if (hostPort != null) {
            portAllocator.release(hostPort);
        }
    }

    String containerName(ManagedCluster cluster) {
        return ContainerStorageHelper.dockerName(config, "aks-" + cluster.getInstanceId());
    }

    private String execInContainer(String containerId, String[] cmd) throws Exception {
        DockerClient dockerClient = lifecycleManager.getDockerClient();
        ExecCreateCmdResponse exec = dockerClient
                .execCreateCmd(containerId)
                .withCmd(cmd)
                .withAttachStdout(true)
                .withAttachStderr(true)
                .exec();

        StringBuilder output = new StringBuilder();
        boolean completed = dockerClient.execStartCmd(exec.getId())
                .exec(new ResultCallback.Adapter<Frame>() {
                    @Override
                    public void onNext(Frame frame) {
                        output.append(new String(frame.getPayload(), StandardCharsets.UTF_8));
                    }
                })
                .awaitCompletion(10, TimeUnit.SECONDS);

        if (!completed) {
            throw new RuntimeException("exec timed out in container " + containerId);
        }
        return output.toString();
    }

    private static String extractYamlField(String yaml, String fieldName) {
        for (String line : yaml.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith(fieldName + ":")) {
                return trimmed.substring(fieldName.length() + 1).trim();
            }
        }
        return null;
    }

    @SuppressWarnings("java:S4830")
    private void disableSslVerification(HttpsURLConnection conn) {
        try {
            TrustManager[] trustAll = new TrustManager[]{
                new X509TrustManager() {
                    public X509Certificate[] getAcceptedIssuers() { return null; }
                    public void checkClientTrusted(X509Certificate[] c, String a) {}
                    public void checkServerTrusted(X509Certificate[] c, String a) {}
                }
            };
            SSLContext sc = SSLContext.getInstance("TLS");
            sc.init(null, trustAll, new SecureRandom());
            conn.setSSLSocketFactory(sc.getSocketFactory());
            conn.setHostnameVerifier((h, s) -> true);
        } catch (Exception e) {
            LOG.debugv("Could not disable SSL verification: {0}", e.getMessage());
        }
    }

    /**
     * k3s server arguments. The API certificate must be valid for every host the cluster is
     * addressed by: {@code localhost} always, the container's name (the kubeconfig server when
     * floci-az runs in a container, for clients on the same Docker network), plus the Docker
     * daemon's host in published mode.
     */
    List<String> k3sServerArgs(String containerName, String issuer) {
        List<String> args = new ArrayList<>(List.of("server", "--disable=traefik", "--tls-san=localhost",
                "--tls-san=" + containerName));
        if (lifecycleManager.publishedEndpoints() && !"localhost".equals(lifecycleManager.daemonAddress())) {
            // a SAN takes the bare address, not the bracketed URL form of an IPv6 literal
            args.add("--tls-san=" + lifecycleManager.daemonAddress());
        }
        if (issuer != null) {
            String prefix = "--kube-apiserver-arg=";
            args.add(prefix + "service-account-issuer=" + issuer);
            args.add(prefix + "service-account-signing-key-file=" + SIGNING_KEY);
            args.add(prefix + "service-account-key-file=" + SIGNING_KEY);
            // Keep the in-cluster API and k3s audiences when overriding the issuer. The workload-identity
            // exchange audience is not one of them: kubectl can still mint a token for it, and the
            // apiserver must not accept that token as a caller.
            args.add(prefix + "api-audiences=https://kubernetes.default.svc.cluster.local,k3s," + issuer);
        }
        return args;
    }
}
