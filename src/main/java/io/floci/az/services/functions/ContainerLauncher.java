package io.floci.az.services.functions;

import io.floci.az.config.EmulatorConfig;
import io.floci.az.core.docker.ContainerBuilder;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ContainerInfo;
import io.floci.az.core.docker.ContainerLifecycleManager.EndpointInfo;
import io.floci.az.core.docker.ContainerSpec;
import io.floci.az.core.docker.ContainerStorageHelper;
import io.floci.az.services.functions.FunctionModels.FunctionDefinition;
import io.floci.core.docker.DockerHostResolver;
import io.floci.core.docker.RetryingTarCopier;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.apache.commons.compress.archivers.tar.TarArchiveEntry;
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Creates and destroys Docker containers for Azure Functions execution.
 *
 * Launch sequence:
 *   1. Build the container spec ({@link ContainerBuilder}; image pull handled by the core layer)
 *   2. Create container, binding port 80 → random host port
 *   3. Inject host.json and code via TAR stream to /home/site/wwwroot (works even inside Docker)
 *   4. Start container
 *   5. Poll /admin/host/status until the Functions host reports ready
 *   6. Return ContainerHandle with resolved host:port
 */
@ApplicationScoped
public class ContainerLauncher {

    private static final Logger LOG = Logger.getLogger(ContainerLauncher.class);

    private static final String WWWROOT = "/home/site/wwwroot";
    private static final int FUNCTIONS_PORT = 80;

    private final ContainerBuilder containerBuilder;
    private final ContainerLifecycleManager lifecycleManager;
    private final DockerHostResolver hostResolver;
    private final EmulatorConfig config;
    private final HttpClient httpClient;

    @Inject
    public ContainerLauncher(ContainerBuilder containerBuilder,
                             ContainerLifecycleManager lifecycleManager,
                             DockerHostResolver hostResolver,
                             EmulatorConfig config) {
        this.containerBuilder = containerBuilder;
        this.lifecycleManager = lifecycleManager;
        this.hostResolver    = hostResolver;
        this.config          = config;
        this.httpClient      = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(2))
                .build();
    }

    /**
     * Launches a single container for an entire function app.
     * All deployed functions in {@code appDefs} have their code injected into
     * the container under {@code /home/site/wwwroot/{funcName}/} so the
     * Azure Functions host discovers and loads them all at startup.
     */
    public ContainerHandle launch(List<FunctionDefinition> appDefs) {
        FunctionDefinition primary = appDefs.get(0);
        LOG.infov("Launching app container for: {0} ({1} function(s))",
                primary.appName(), appDefs.size());

        String image = FunctionRuntime.resolveImage(primary.runtime(), primary.linuxFxVersion());
        List<String> env = buildEnv(primary);

        String shortId = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        String containerName = ContainerStorageHelper.dockerName(config,
                "fn-" + primary.appName() + "-" + shortId);

        ContainerSpec spec = containerBuilder.newContainer(image)
                .withName(containerName)
                .withLabels(ContainerStorageHelper.resourceIdentityLabels(
                        "functions", primary.appName(), null, null, null))
                .withDynamicPort(FUNCTIONS_PORT)
                .withDockerNetwork(config.docker().network())
                .withEnv(env)
                .withHostDockerInternalOnLinux()
                .withEmbeddedDns()
                .withLogRotation()
                .build();

        String containerId = lifecycleManager.create(spec);
        LOG.infov("Created container {0} ({1})", containerName, containerId.substring(0, 12));

        try {
            boolean hasRootLayout = appDefs.stream().anyMatch(FunctionDefinition::packageRootLayout);
            if (!hasRootLayout) {
                // The v1 layout has no app-level host.json in the stored package.
                lifecycleManager.copyFileToContainer(containerId, "{\"version\":\"2.0\"}", WWWROOT + "/host.json");
            }

            for (FunctionDefinition fn : appDefs) {
                if (fn.codeLocalPath() != null && Files.exists(Path.of(fn.codeLocalPath()))) {
                    copyCode(containerId, fn);
                }
            }

            ContainerInfo info = lifecycleManager.startCreated(containerId, spec);
            EndpointInfo endpoint = info.getEndpoint(FUNCTIONS_PORT);

            LOG.infov("Container {0} listening on {1}", containerId.substring(0, 12), endpoint);

            waitForReady(endpoint.host(), endpoint.port(), 60);

            return new ContainerHandle(containerId, primary.appKey(), endpoint.host(), endpoint.port());
        } catch (RuntimeException e) {
            lifecycleManager.stopAndRemove(containerId, null);
            throw e;
        }
    }

    public void stop(ContainerHandle handle) {
        LOG.infov("Stopping container {0}", handle.containerId().substring(0, 12));
        handle.setState(ContainerHandle.State.STOPPED);
        lifecycleManager.stopAndRemove(handle.containerId(), null);
    }

    // ── Private helpers ───────────────────────────────────────────────────────

    private List<String> buildEnv(FunctionDefinition def) {
        String flociHost = hostResolver.resolve();
        int flociPort    = config.port();
        String connStr   = "DefaultEndpointsProtocol=http;AccountName=devstoreaccount1;"
                + "AccountKey=Eby8vdM02xNOcqFlqUwJPLlmEtlCDXJ1OUzFT50uSRZ6IFsuFq2UVErCz4I6tq/K1SZFPTOtr/KBHBeksoGMGw==;"
                + "BlobEndpoint=http://" + flociHost + ":" + flociPort + "/devstoreaccount1;";

        List<String> env = new ArrayList<>();
        env.add("FUNCTIONS_WORKER_RUNTIME=" + def.runtime());
        env.add("FUNCTIONS_EXTENSION_VERSION=~4");
        env.add("AzureWebJobsStorage=" + connStr);
        env.add("WEBSITE_HOSTNAME=localhost");
        env.add("AzureWebJobsSecretStorageType=files");
        env.add("AZURE_FUNCTIONS_ENVIRONMENT=Development");

        if (def.packageRootLayout()) {
            env.add("AzureWebJobsScriptRoot=" + WWWROOT);
            env.add("PYTHONPATH=" + WWWROOT + "/.python_packages/lib/site-packages:" + WWWROOT);
        }

        if (def.environment() != null) {
            def.environment().forEach((k, v) -> env.add(k + "=" + v));
        }
        return env;
    }

    /**
     * Copies a function's code to {@code /home/site/wwwroot/{funcName}/}, where the Azure Functions host discovers
     * every function of the app from one container. A Python v2 package is the app root itself.
     */
    private void copyCode(String containerId, FunctionDefinition fn) {
        Path codeDir = Path.of(fn.codeLocalPath());
        String target = fn.packageRootLayout() ? WWWROOT : WWWROOT + "/" + fn.funcName();
        lifecycleManager.copyArchiveToContainer(containerId, "the code of function " + fn.functionKey(),
                out -> writeTar(codeDir, out, target.substring(1) + "/"));
    }

    private static void writeTar(Path sourceDir, OutputStream out, String prefix) throws IOException {
        try (TarArchiveOutputStream tar = RetryingTarCopier.newTarStream(out);
             Stream<Path> stream = Files.walk(sourceDir)) {
            for (Path path : (Iterable<Path>) stream::iterator) {
                if (Files.isDirectory(path)) {
                    continue;
                }
                TarArchiveEntry entry = new TarArchiveEntry(prefix + sourceDir.relativize(path));
                entry.setSize(Files.size(path));
                entry.setMode(0755);
                tar.putArchiveEntry(entry);
                Files.copy(path, tar);
                tar.closeArchiveEntry();
            }
        }
    }

    private void waitForReady(String targetHost, int targetPort, int timeoutSeconds) {
        String url = "http://" + targetHost + ":" + targetPort + "/admin/host/status";
        long deadline = System.currentTimeMillis() + (timeoutSeconds * 1000L);
        LOG.infov("Waiting for Azure Functions host on {0}...", url);

        while (System.currentTimeMillis() < deadline) {
            try {
                HttpResponse<Void> resp = httpClient.send(
                        HttpRequest.newBuilder(URI.create(url))
                                .GET()
                                .timeout(Duration.ofSeconds(2))
                                .build(),
                        HttpResponse.BodyHandlers.discarding());
                if (resp.statusCode() < 500) {
                    LOG.infov("Azure Functions host ready on {0} (status {1})", url, resp.statusCode());
                    return;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted waiting for container", e);
            } catch (Exception ignored) {}

            try { Thread.sleep(500); } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("Interrupted waiting for container", e);
            }
        }
        throw new RuntimeException(
                "Azure Functions container did not become ready within " + timeoutSeconds + "s on " + url);
    }
}
