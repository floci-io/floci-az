package io.floci.az.services.aks;

import com.sun.net.httpserver.HttpServer;
import io.floci.az.core.docker.ContainerLifecycleManager;
import io.floci.az.core.docker.ContainerLifecycleManager.ExecResult;
import io.floci.az.services.aks.AksModels.ManagedCluster;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AksClusterManagerReadinessTest {

    @Test
    void aLiveApiServerIsNotReadyUntilTheDefaultServiceAccountExists() throws IOException {
        ContainerLifecycleManager containers = mock(ContainerLifecycleManager.class);
        when(containers.execInContainerWithin(any(), eq("k3s"), any(String[].class)))
                .thenReturn(new ExecResult(1, "Error from server (NotFound): namespaces \"default\" not found"))
                .thenReturn(new ExecResult(0, "default"));
        AksClusterManager manager = new AksClusterManager(null, containers, null, null, null);
        HttpServer apiServer = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        apiServer.createContext("/livez", exchange -> {
            exchange.sendResponseHeaders(401, -1);
            exchange.close();
        });
        apiServer.start();
        try {
            ManagedCluster cluster = new ManagedCluster();
            cluster.setContainerId("k3s");
            cluster.setEndpoint("http://127.0.0.1:" + apiServer.getAddress().getPort());

            assertFalse(manager.isReady(cluster));
            assertTrue(manager.isReady(cluster));
        } finally {
            apiServer.stop(0);
        }
    }
}
